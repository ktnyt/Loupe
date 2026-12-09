package jp.nano.rawgallery.camera;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.PhotoStorage;
import jp.nano.rawgallery.camera.SdUsbReprobe.AutomaticMountCycle;
import jp.nano.rawgallery.camera.SdUsbReprobe.Snapshot;
import jp.nano.rawgallery.camera.SdUsbReprobe.State;
import jp.nano.rawgallery.camera.SdUsbReprobeController.AndroidUsb;

/** Performs a single USB handoff within the automatic import worker's preparation lease. */
final class CameraAutomaticSdRecovery {
  private static final long REMOUNT_WAIT_MS = 12_000;
  private static final AtomicReference<MountAttempt> ownMounts = new AtomicReference<>();

  private CameraAutomaticSdRecovery() {}

  static boolean canPrepare(Context context, String source, String destination) {
    if (!eligibleFirmware()) return false;
    try {
      String sourceUuid = SdSourceRegistrations.normalizeVolumeUuid(source);
      String targetUuid = SdSourceRegistrations.normalizeVolumeUuid(destination);
      var usb = new AndroidUsb(context.getApplicationContext());
      return eligibleSnapshot(usb.snapshot(), sourceUuid, targetUuid);
    } catch (RuntimeException unavailable) {
      return false;
    }
  }

  static long recover(
      Context context,
      Uri tree,
      String source,
      String destination,
      long generation,
      BooleanSupplier stopped) {
    if (!CameraImportGate.lock.isHeldByCurrentThread()
        || !CameraImportGate.isPreparationReserved()
        || stopped.getAsBoolean()
        || !eligibleFirmware()) return -1;
    String sourceUuid = SdSourceRegistrations.normalizeVolumeUuid(source);
    String targetUuid = SdSourceRegistrations.normalizeVolumeUuid(destination);
    if (sourceUuid == null
        || targetUuid == null
        || sourceUuid.equals(targetUuid)
        || !sourceUuid.equals(SdSourceRegistrations.volumeUuid(tree))) return -1;

    Context app = context.getApplicationContext();
    var usb = new AndroidUsb(app);
    var connectionChanged = new AtomicBoolean();
    var connectionObserver =
        new BroadcastReceiver() {
          @Override
          public void onReceive(Context ignored, Intent event) {
            connectionChanged.set(true);
          }
        };
    var filter = new IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED);
    filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
    var claiming = new AtomicReference<MountAttempt>();
    boolean verifiedRestoration = false;
    Runnable removeMedia = null, removeSelection = null;
    Runnable removeUsb = null;
    try {
      if (Build.VERSION.SDK_INT >= 33) {
        app.registerReceiver(connectionObserver, filter, Context.RECEIVER_NOT_EXPORTED);
      } else {
        app.registerReceiver(connectionObserver, filter);
      }
      removeUsb = () -> app.unregisterReceiver(connectionObserver);
      removeSelection = PhotoStorage.observeSelection(app, () -> connectionChanged.set(true));
      var detachSnapshot = new AtomicReference<Snapshot>();
      removeMedia =
          MountedCameraCard.observeMounts(
              app,
              change -> {
                var attempt = claiming.get();
                if (attempt != null
                    && change.detached()
                    && (change.volumeUuid() == null || sourceUuid.equals(change.volumeUuid()))) {
                  Snapshot current = usb.snapshot();
                  if (attempt.cycle.initial.sameConnection(current)
                      && current.sourceUnavailable(sourceUuid)) {
                    detachSnapshot.compareAndSet(null, current);
                  }
                }
              });
      if (removeMedia == null) return -1;

      Thread owner = Thread.currentThread();
      // The bounded provider query runs on a child thread. Its caller checks the worker's
      // reservation and cancels the query when that reservation or the import is stopped.
      BooleanSupplier cancelled =
          () ->
              Thread.currentThread().isInterrupted()
                  || connectionChanged.get()
                  || !MountedCameraCard.isObserving()
                  || (Thread.currentThread() == owner
                      && (stopped.getAsBoolean() || !CameraImportGate.isPreparationReserved()));
      long mediaGeneration = MountedCameraCard.mediaGeneration();
      Snapshot initial = usb.snapshot();
      if (cancelled.getAsBoolean()
          || generation != MountedCameraCard.detachGeneration()
          || !eligibleSnapshot(initial, sourceUuid, targetUuid)
          || repeatClaimBlocked(ownMounts.get(), initial, sourceUuid)
          || !bindingMatches(app, tree, source, destination)) return -1;

      var restoration = new AtomicReference<Restoration>();
      State result =
          SdUsbReprobe.run(
              initial,
              usb,
              CameraImportGate.lock,
              cancelled,
              SystemClock::elapsedRealtime,
              REMOUNT_WAIT_MS,
              new SdUsbReprobe.Observer() {
                @Override
                public boolean startingClaim() {
                  if (cancelled.getAsBoolean()
                      || mediaGeneration != MountedCameraCard.mediaGeneration()
                      || !usb.destinationWritable(targetUuid)
                      || !bindingMatches(app, tree, source, destination)) return false;
                  var attempt = new MountAttempt(usb, initial, sourceUuid);
                  var previous = ownMounts.get();
                  Snapshot current = usb.snapshot();
                  if (!initial.sameAdmission(current)
                      || !current.permitted()
                      || cancelled.getAsBoolean()
                      || mediaGeneration != MountedCameraCard.mediaGeneration()
                      || repeatClaimBlocked(previous, current, sourceUuid)
                      || !ownMounts.compareAndSet(previous, attempt)) return false;
                  claiming.set(attempt);
                  return true;
                }

                @Override
                public void waiting() {}

                @Override
                public Snapshot snapshotOnSourceDetach() {
                  return detachSnapshot.get();
                }

                @Override
                public long detachGeneration() {
                  return MountedCameraCard.detachGeneration();
                }

                @Override
                public void restored(Snapshot current, long currentGeneration) {
                  restoration.set(new Restoration(current, currentGeneration));
                }
              });
      Restoration restored = restoration.get();
      if (result != State.READY || restored == null) return -1;
      long freshGeneration = restored.generation();
      if (freshGeneration < 0
          || freshGeneration == generation
          || !sourceUuid.equals(SdUsbReprobe.readableSource(restored.snapshot()))
          || !bindingMatches(app, tree, source, destination)
          || !usb.destinationWritable(targetUuid)
          || cancelled.getAsBoolean()
          || freshGeneration != MountedCameraCard.detachGeneration()) {
        return -1;
      }
      Snapshot current = usb.snapshot();
      if (!restored.snapshot().sameAdmission(current)
          || !current.permitted()
          || cancelled.getAsBoolean()
          || freshGeneration != MountedCameraCard.detachGeneration()) {
        return -1;
      }
      verifiedRestoration = true;
      return freshGeneration;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return -1;
    } catch (RuntimeException unavailable) {
      return -1;
    } finally {
      removeObserver(removeMedia);
      removeObserver(removeSelection);
      removeObserver(removeUsb);
      var attempt = claiming.get();
      if (attempt != null) attempt.cycle.finish(SystemClock.elapsedRealtime(), verifiedRestoration);
    }
  }

  private static boolean eligibleFirmware() {
    return SdUsbReprobe.supportsAndroid17Refresh(
        Build.DEVICE, Build.VERSION.SDK_INT, Build.FINGERPRINT);
  }

  private static boolean eligibleSnapshot(Snapshot snapshot, String source, String destination) {
    return source != null
        && destination != null
        && snapshot.admission() == State.REDETECTING
        && destination.equals(snapshot.destination())
        && source.equals(SdUsbReprobe.readableSource(snapshot));
  }

  private static boolean bindingMatches(Context app, Uri tree, String source, String destination) {
    return destination.equals(PhotoStorage.selected(app))
        && source.equals(MountedCameraCard.mountedSourceVolume(app, tree))
        && SdSourceRegistrations.isUnambiguousSource(app, tree, destination)
        && SdSourceRegistrations.hasReadGrant(app, tree);
  }

  private static void removeObserver(Runnable remove) {
    if (remove == null) return;
    try {
      remove.run();
    } catch (RuntimeException unavailable) {
      android.util.Log.w("LoupeSdReprobe", "Could not unregister an automatic refresh observer");
    }
  }

  private static boolean repeatClaimBlocked(MountAttempt attempt, Snapshot current, String source) {
    return attempt != null
        && attempt.cycle.blocksClaim(current, source, SystemClock.elapsedRealtime());
  }

  static boolean suppressesMount(String source) {
    var attempt = ownMounts.get();
    if (attempt == null || !attempt.cycle.source.equals(source)) return false;
    long now = SystemClock.elapsedRealtime();
    if (attempt.cycle.inGrace(now)) return true;
    if (attempt.readerGone()) {
      ownMounts.compareAndSet(attempt, null);
      return false;
    }
    attempt.cycle.observeMounted(attempt.snapshot(), now);
    return attempt.cycle.echoActive(now);
  }

  static void observeMountChange(MountedCameraCard.MountChange change) {
    var attempt = ownMounts.get();
    if (attempt == null
        || !change.detached()
        || (change.volumeUuid() != null && !attempt.cycle.source.equals(change.volumeUuid())))
      return;
    long now = SystemClock.elapsedRealtime();
    if (attempt.cycle.inGrace(now)) {
      long recheckAt = attempt.cycle.scheduleGraceLossCheck(attempt.snapshot(), now);
      if (recheckAt >= 0) {
        new Handler(attempt.usb.app.getMainLooper())
            .postDelayed(() -> recheckGraceLoss(attempt), recheckAt - now + 1);
      }
    } else if (attempt.readerGone() || attempt.cycle.observeLoss(attempt.snapshot(), now)) {
      ownMounts.compareAndSet(attempt, null);
    }
  }

  private static void recheckGraceLoss(MountAttempt attempt) {
    if (ownMounts.get() == attempt
        && (attempt.readerGone()
            || attempt.cycle.confirmGraceLoss(attempt.snapshot(), SystemClock.elapsedRealtime()))) {
      ownMounts.compareAndSet(attempt, null);
    }
  }

  private record Restoration(Snapshot snapshot, long generation) {}

  private static final class MountAttempt {
    final AndroidUsb usb;
    final AutomaticMountCycle cycle;

    MountAttempt(AndroidUsb usb, Snapshot initial, String source) {
      this.usb = usb;
      this.cycle = new AutomaticMountCycle(initial, source);
    }

    Snapshot snapshot() {
      return usb.snapshotForDestination(cycle.initial.destination());
    }

    boolean readerGone() {
      try {
        // Mount notifications carry the source UUID, not the selected destination.
        var reader = cycle.initial.reader();
        var current = CameraUsb.devices(usb.app).get(reader.name());
        return current == null || !reader.equals(AndroidUsb.reader(current));
      } catch (RuntimeException unavailable) {
        return false;
      }
    }
  }
}
