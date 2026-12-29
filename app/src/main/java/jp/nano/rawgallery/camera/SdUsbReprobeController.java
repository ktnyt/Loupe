package jp.nano.rawgallery.camera;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.UserManager;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import java.io.Closeable;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import jp.nano.rawgallery.GalleryRemount;
import jp.nano.rawgallery.PhotoStorage;
import jp.nano.rawgallery.StagedPhotoTransfer;
import jp.nano.rawgallery.StorageDiagnostics.Reprobe;
import jp.nano.rawgallery.camera.SdUsbReprobe.Reader;
import jp.nano.rawgallery.camera.SdUsbReprobe.Snapshot;
import jp.nano.rawgallery.camera.SdUsbReprobe.State;
import jp.nano.rawgallery.camera.SdUsbReprobe.UnsupportedReason;

/** Coordinates a single foreground refresh with USB permission, transfer exclusion and cleanup. */
public final class SdUsbReprobeController {
  public static final String REOPEN_IMPORT = "SDカードを確認できませんでした。取り込み画面を開き直してください。";
  private static final String LOG = "LoupeSdReprobe";
  private static final long REMOUNT_WAIT_MS = 25_000;
  private static final long PERMISSION_WAIT_MS = 60_000;
  private static final Handler MAIN = new Handler(Looper.getMainLooper());

  static SdUsbReprobe.MountCycle attributeStagedClaim(
      Context app, Snapshot initial, String source, LongSupplier now, long unresolvedUntil) {
    var platform = new AndroidUsb(app);
    var cycle = new SdUsbReprobe.MountCycle(initial, source, now, unresolvedUntil);
    String pinned = initial.destination();
    SdMountAttribution.track(
        () -> Snapshot.observe(() -> platform.observeReader(pinned), Snapshot.unobserved(pinned)),
        cycle,
        true);
    return cycle;
  }

  // Main thread only. Opening the tab again can create a new Activity.
  private static SdUsbReprobe.VerifiedMount recentMount;

  private final Activity activity;
  private final Platform platform;
  private final BooleanSupplier idle;
  private final Consumer<Display> render;
  private final Runnable discardSourceStatus;
  private final LongSupplier now;
  private final Executor worker;
  private final BroadcastReceiver usbReceiver;
  private final Runnable expirePermission = () -> cancelPending(State.DENIED);
  private volatile boolean foreground;
  private boolean destroyed;
  private boolean observingUsb;
  private Runnable removeMediaObserver;
  private Runnable removeSelectionObserver;
  private Snapshot positive;
  private boolean permissionRequired;

  public boolean permissionRequired() {
    return permissionRequired;
  }

  private Consumer<Restoration> onRestored;
  private Request pending;
  private Run running;
  private Reprobe importOpen;

  interface Platform extends SdUsbReprobe.Platform {
    boolean transferPending();

    Closeable requestPermission(Activity activity, Reader reader, Consumer<Boolean> callback)
        throws IOException;
  }

  private static final class Request {
    final boolean explicitRetry;
    final Snapshot snapshot;
    final CameraImportGate.Reservation reservation;
    final Reprobe diagnostic;
    final long mediaGeneration = MountedCameraCard.mediaGeneration();
    Closeable registration;
    Boolean granted;
    Runnable onMediaChanged;

    Request(
        Snapshot snapshot,
        CameraImportGate.Reservation reservation,
        Reprobe diagnostic,
        boolean explicitRetry) {
      this.explicitRetry = explicitRetry;
      this.snapshot = snapshot;
      this.reservation = reservation;
      this.diagnostic = diagnostic;
    }
  }

  public record Display(String message, boolean busy) {}

  public record Restoration(
      String destination, String sourceUuid, long detachGeneration, boolean sourceRequired) {}

  public SdUsbReprobeController(
      Activity activity,
      BooleanSupplier idle,
      Consumer<Display> render,
      Runnable discardSourceStatus) {
    this(
        activity,
        new AndroidUsb(activity.getApplicationContext()),
        idle,
        render,
        discardSourceStatus,
        SystemClock::elapsedRealtime,
        work -> new Thread(work, "sd-usb-reprobe").start());
  }

  SdUsbReprobeController(
      Activity activity,
      Platform platform,
      BooleanSupplier idle,
      Consumer<Display> render,
      Runnable discardSourceStatus,
      LongSupplier now,
      Executor worker) {
    this.activity = activity;
    this.platform = platform;
    this.idle = idle;
    this.render = render;
    this.discardSourceStatus = discardSourceStatus;
    this.now = now;
    this.worker = worker;
    usbReceiver =
        new BroadcastReceiver() {
          @Override
          public void onReceive(Context ignored, Intent event) {
            connectionChanged();
          }
        };
  }

  public void importOpened() {
    importOpen = Reprobe.open(activity);
  }

  public boolean busy() {
    return pending != null || running != null;
  }

  public void clearVerifiedStatus() {
    recentMount = null;
    if (positive != null) show(null);
  }

  public boolean observersReady() {
    return observingUsb && removeSelectionObserver != null && removeMediaObserver != null;
  }

  public void saveState(android.os.Bundle state) {
    state.putBoolean("sd_reader_permission_required", permissionRequired);
  }

  public void restoreState(android.os.Bundle state) {
    permissionRequired = state.getBoolean("sd_reader_permission_required");
  }

  private void recheckPermission() {
    if (!permissionRequired || busy() || !foreground) return;
    State admission;
    try {
      admission = platform.snapshot().admission();
    } catch (RuntimeException unavailable) {
      admission = State.UNAVAILABLE;
    }
    permissionRequired = admission == State.PERMISSION || admission == State.UNAVAILABLE;
    if (permissionRequired) discardSourceStatus.run();
    show(permissionRequired ? admission : null);
  }

  public void resume(boolean activityObserverAvailable) {
    if (destroyed) return;
    foreground = true;
    if (activityObserverAvailable && removeMediaObserver == null) {
      try {
        var filter = new IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
          activity.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
          activity.registerReceiver(usbReceiver, filter);
        }
        observingUsb = true;
        removeSelectionObserver = PhotoStorage.observeSelection(activity, this::connectionChanged);
        removeMediaObserver = MountedCameraCard.observeMounts(activity, this::mediaChanged);
      } catch (RuntimeException unavailable) {
        // Never claim without the connection and inventory observers.
      } finally {
        if (!observersReady()) stopObserving();
      }
    }
    recheckPermission();
    continuePermission();
  }

  public void pause() {
    foreground = false;
    if (running != null) running.authorization.cancel();
  }

  public void stop() {
    pause();
    cancelPending(State.CANCELLED);
    stopObserving();
    if (positive != null) show(null);
  }

  private void stopObserving() {
    var media = removeMediaObserver;
    var selection = removeSelectionObserver;
    boolean usb = observingUsb;
    removeMediaObserver = null;
    removeSelectionObserver = null;
    observingUsb = false;
    removeObserver(media);
    removeObserver(selection);
    if (usb) removeObserver(() -> activity.unregisterReceiver(usbReceiver));
  }

  private static void removeObserver(Runnable remove) {
    if (remove == null) return;
    try {
      remove.run();
    } catch (RuntimeException unavailable) {
      android.util.Log.w(LOG, "Could not unregister a refresh observer");
    }
  }

  public void destroy() {
    destroyed = true;
    stop();
  }

  /** Returns false when the normal import route should handle this entry. */
  public boolean request(
      boolean explicitRetry,
      boolean usbObserved,
      boolean activityObserverAvailable,
      Consumer<Restoration> restored) {
    return request(explicitRetry, () -> usbObserved, activityObserverAvailable, restored);
  }

  public boolean request(
      boolean explicitRetry,
      BooleanSupplier usbObserved,
      boolean activityObserverAvailable,
      Consumer<Restoration> restored) {
    return request(
        explicitRetry, true, usbObserved, activityObserverAvailable, restored, null, null);
  }

  public boolean requestOnOpen(
      boolean automatic,
      BooleanSupplier usbObserved,
      boolean activityObserverAvailable,
      Consumer<Restoration> restored,
      Runnable onMediaChanged,
      Runnable onRecentMount) {
    return request(
        false,
        !automatic,
        usbObserved,
        activityObserverAvailable,
        restored,
        onMediaChanged,
        onRecentMount);
  }

  private boolean request(
      boolean explicitRetry,
      boolean requestPermission,
      BooleanSupplier usbObserved,
      boolean activityObserverAvailable,
      Consumer<Restoration> restored,
      Runnable onMediaChanged,
      Runnable onRecentMount) {
    if (importOpen == null) importOpened();
    Reprobe diagnostic =
        importOpen.request(
            explicitRetry
                ? Reprobe.Mode.retry
                : requestPermission ? Reprobe.Mode.manual : Reprobe.Mode.automatic);
    if (!foreground || destroyed) {
      diagnostic.finish(State.CANCELLED.name());
      return true;
    }
    if (busy()) {
      diagnostic.finish(State.BUSY.name());
      return true;
    }
    if (!activityObserverAvailable) {
      discardSourceStatus.run();
      diagnostic.finish(State.OBSERVER_UNAVAILABLE.name());
      show(State.OBSERVER_UNAVAILABLE);
      return true;
    }
    if (!idle.getAsBoolean()) {
      diagnostic.finish(State.BUSY.name());
      show(State.BUSY);
      return true;
    }
    // The published count is only an early veto. The worker checks durable state under lock.
    if (!explicitRetry && StagedPhotoTransfer.state(activity).pending() > 0) {
      diagnostic.finish(State.BUSY.name());
      show(State.BUSY);
      return true;
    }
    var reservation = CameraImportGate.tryReservePreparation(explicitRetry);
    if (reservation == null) {
      diagnostic.finish(State.BUSY.name());
      show(State.BUSY);
      return true;
    }
    Snapshot snapshot;
    try {
      if (!usbObserved.getAsBoolean()) {
        reservation.close();
        discardSourceStatus.run();
        State outcome = observersReady() ? State.UNAVAILABLE : State.OBSERVER_UNAVAILABLE;
        diagnostic.finish(outcome.name());
        show(outcome);
        return true;
      }
      snapshot = platform.snapshot();
    } catch (RuntimeException unavailable) {
      reservation.close();
      discardSourceStatus.run();
      diagnostic.finish(State.UNAVAILABLE.name());
      show(State.UNAVAILABLE);
      return true;
    }
    if (onRecentMount != null
        && !CameraDifferentialService.sdReaderRecheckRequired()
        && recentMount != null
        && recentMount.covers(snapshot, MountedCameraCard.mediaGeneration(), now.getAsLong())
        && observersReady()) {
      reservation.close();
      diagnostic.finish(State.RECENT_READY.name());
      positive = snapshot;
      show(State.RECENT_READY);
      onRecentMount.run();
      return true;
    }
    recentMount = null;
    State admission = snapshot.admission();
    if (admission == State.UNSUPPORTED) {
      if (permissionRequired) {
        permissionRequired = false;
        show(null);
      }
      reservation.close();
      diagnostic.unsupported(snapshot.unsupportedReason().name());
      if (explicitRetry) show(State.UNSUPPORTED);
      return explicitRetry;
    }
    if (admission == State.PERMISSION && !requestPermission) {
      reservation.close();
      discardSourceStatus.run();
      permissionRequired = true;
      diagnostic.finish("PERMISSION_REQUIRED");
      show(State.PERMISSION);
      return true;
    }
    if (admission == State.UNAVAILABLE || !observersReady()) {
      reservation.close();
      discardSourceStatus.run();
      State outcome = observersReady() ? State.UNAVAILABLE : State.OBSERVER_UNAVAILABLE;
      diagnostic.finish(outcome.name());
      show(outcome);
      return true;
    }
    permissionRequired = admission == State.PERMISSION;
    Request request = new Request(snapshot, reservation, diagnostic, explicitRetry);
    request.onMediaChanged = onMediaChanged;
    pending = request;
    onRestored = restored;
    discardSourceStatus.run();
    if (admission == State.PERMISSION) {
      show(State.PERMISSION);
      MAIN.postDelayed(expirePermission, PERMISSION_WAIT_MS);
      try {
        request.registration =
            platform.requestPermission(
                activity,
                snapshot.reader(),
                granted ->
                    MAIN.post(
                        () -> {
                          if (pending != request) return;
                          request.granted = granted;
                          continuePermission();
                        }));
      } catch (IOException | RuntimeException unavailable) {
        cancelPending(State.DENIED);
      }
    } else {
      request.granted = true;
      continuePermission();
    }
    return true;
  }

  private void connectionChanged() {
    recheckPermission();
    recentMount = null;
    SdMountAttribution.observeMountCycle(false, null);
    cancelPending(State.CHANGED);
    if (running != null) {
      running.invalidateBeforeClaim();
      running.connectionChanged = true;
    }
    if (positive != null) show(null);
  }

  void mediaChanged(MountedCameraCard.MountChange change) {
    cancelPending(State.CHANGED);
    if (running != null) {
      running.invalidateBeforeClaim();
      if (change.detached()) {
        running.observeSourceDetach(change.volumeUuid());
        running.observePreclaimRemoval(change);
      }
    }
    if (positive != null && (change.detached() || !positive.sameAdmission(platform.snapshot()))) {
      show(null);
    }
  }

  private void continuePermission() {
    if (!foreground || pending == null || pending.granted == null) return;
    Request request = pending;
    Snapshot current = platform.snapshot();
    if (!request.snapshot.sameAdmission(current)
        || request.mediaGeneration != MountedCameraCard.mediaGeneration()) {
      cancelPending(State.CHANGED);
    } else if (!request.granted || !current.permitted()) {
      cancelPending(State.DENIED);
    } else if (!idle.getAsBoolean()) {
      cancelPending(State.BUSY);
    } else {
      endPermission();
      var reservation = request.reservation.handoffToWorker();
      if (reservation == null) {
        request.diagnostic.finish(State.BUSY.name());
        onRestored = null;
        show(State.BUSY);
        return;
      }
      permissionRequired = false;
      Run attempt =
          new Run(
              platform,
              new WeakReference<>(this),
              current,
              request.mediaGeneration,
              reservation,
              now,
              request.explicitRetry,
              request.onMediaChanged,
              request.diagnostic);
      running = attempt;
      show(State.REDETECTING);
      try {
        worker.execute(attempt);
      } catch (RuntimeException failure) {
        request.diagnostic.finish(State.FAILED.name());
        reservation.close();
        running = null;
        onRestored = null;
        show(State.FAILED);
      }
    }
  }

  private void cancelPending(State outcome) {
    if (pending == null) return;
    Request request = pending;
    endPermission();
    request.reservation.close();
    request.diagnostic.finish(outcome.name());
    onRestored = null;
    show(outcome);
  }

  private void endPermission() {
    var registration = pending.registration;
    pending = null;
    MAIN.removeCallbacks(expirePermission);
    if (registration == null) return;
    try {
      registration.close();
    } catch (IOException | RuntimeException ignored) {
      // A permission registration does not authorize USB access by itself.
    }
  }

  private void show(State next) {
    if (next != State.READY && next != State.RECENT_READY && next != State.SOURCE_REQUIRED)
      positive = null;
    if (destroyed) return;
    String message =
        next == null
            ? ""
            : switch (next) {
              case UNSUPPORTED -> "Androidでカードを安全に取り出してから、リーダーを挿し直してください。";
              case UNAVAILABLE -> "カードの状態を確認できませんでした。「SDカードを再認識」でやり直してください。";
              case OBSERVER_UNAVAILABLE -> REOPEN_IMPORT;
              case PERMISSION ->
                  busy() ? "USBの使用許可を確認しています。" : "カードを確認できません。「SDカードを再認識」を押してUSBの使用を許可してください。";
              case REDETECTING -> "SDカードを再認識しています…";
              case WAITING -> "Androidがカードを認識するのを待っています…";
              case SOURCE_REQUIRED -> "取り込み元のフォルダを選んでください。";
              case RECENT_READY -> "カードを交換した場合は「SDカードを再認識」を押してください。";
              case READY -> "取り込み元と保存先を確認しました。";
              case BUSY -> "処理が終わってから、もう一度お試しください。";
              case CHANGED -> "カードの接続または保存先が変わりました。接続を確認してください。";
              case DENIED -> "USBの使用許可を確認できません。もう一度お試しください。";
              case TIMEOUT, FAILED -> "カードを再認識できませんでした。Androidで安全に取り出してから、リーダーを挿し直してください。";
              case CANCELLED -> "SDカードの再認識を中止しました。";
            };
    render.accept(new Display(message, busy()));
  }

  private static final class Run implements Runnable {
    private final boolean explicitRetry;
    private final Platform platform;
    private final WeakReference<SdUsbReprobeController> owner;
    private final Snapshot admitted;
    private final long mediaGeneration;
    private long fallbackGeneration = MountedCameraCard.detachGeneration();
    private boolean fallbackInvalidated;
    private final Runnable onMediaChanged;
    private final CameraImportGate.Reservation reservation;
    private final LongSupplier now;
    private final SdUsbReprobe.ClaimAuthorization authorization =
        new SdUsbReprobe.ClaimAuthorization();
    private final String previousSource;
    private final Reprobe diagnostic;
    private volatile boolean claimStarted, connectionChanged;
    private volatile Snapshot snapshotOnSourceDetach;
    private SdUsbReprobe.MountCycle mountCycle;
    private Snapshot restored;
    private long restoredGeneration;

    void observePreclaimRemoval(MountedCameraCard.MountChange change) {
      if (claimStarted || onMediaChanged == null || fallbackInvalidated) return;
      // Checking an insertion invalidates USB admission, but no earlier source was selected.
      if (previousSource == null && Environment.MEDIA_CHECKING.equals(change.state()))
        fallbackGeneration = MountedCameraCard.detachGeneration();
      else fallbackInvalidated = true;
    }

    void observeSourceDetach(String uuid) {
      if (!claimStarted
          || previousSource == null
          || (uuid != null && !previousSource.equals(uuid))
          || snapshotOnSourceDetach != null) return;
      Snapshot current = platform.snapshot();
      if (admitted.sameConnection(current) && current.sourceUnavailable(previousSource)) {
        snapshotOnSourceDetach = current;
      }
    }

    void invalidateBeforeClaim() {
      authorization.invalidateBeforeClaim();
    }

    Run(
        Platform platform,
        WeakReference<SdUsbReprobeController> owner,
        Snapshot admitted,
        long mediaGeneration,
        CameraImportGate.Reservation reservation,
        LongSupplier now,
        boolean explicitRetry,
        Runnable onMediaChanged,
        Reprobe diagnostic) {
      this.platform = platform;
      this.owner = owner;
      this.explicitRetry = explicitRetry;
      this.admitted = admitted;
      this.previousSource = SdUsbReprobe.readableSource(admitted);
      this.mediaGeneration = mediaGeneration;
      this.reservation = reservation;
      this.now = now;
      this.onMediaChanged = onMediaChanged;
      this.diagnostic = diagnostic;
    }

    private boolean stopped() {
      return Thread.currentThread().isInterrupted()
          || authorization.cancelled()
          || connectionChanged
          || !reservation.isOpen();
    }

    @Override
    public void run() {
      State result;
      boolean acquired = false;
      try {
        acquired = CameraImportGate.tryLockAfterBackground(this::stopped);
        if (!acquired) {
          result = stopped() ? State.CANCELLED : State.BUSY;
        } else if (!explicitRetry && platform.transferPending()) {
          // Claiming the reader disconnects the destination too. The ledger survives
          // process restarts and pauses, unlike the last published progress banner.
          result = State.BUSY;
        } else {
          result =
              SdUsbReprobe.run(
                  admitted,
                  platform,
                  CameraImportGate.lock,
                  this::stopped,
                  now,
                  REMOUNT_WAIT_MS,
                  new SdUsbReprobe.Observer() {
                    @Override
                    public boolean startingClaim() {
                      var controller = owner.get();
                      if (!authorization.tryStart(
                          () ->
                              controller != null
                                  && controller.foreground
                                  && reservation.isOpen()
                                  && mediaGeneration == MountedCameraCard.mediaGeneration())) {
                        return false;
                      }
                      if (platform instanceof AndroidUsb android) {
                        mountCycle = new SdUsbReprobe.MountCycle(admitted);
                        SdMountAttribution.track(android::snapshot, mountCycle, false);
                      }
                      claimStarted = true;
                      var expectedVolumes = new HashSet<String>();
                      for (var volume : admitted.volumes()) expectedVolumes.add(volume.uuid());
                      diagnostic.claimStart(expectedVolumes);
                      if (platform instanceof AndroidUsb) GalleryRemount.begin(expectedVolumes);
                      return true;
                    }

                    @Override
                    public void claimResult(Boolean claimed) {
                      diagnostic.claimResult(operationResult(claimed));
                    }

                    @Override
                    public void releaseResult(Boolean released) {
                      diagnostic.release(operationResult(released));
                    }

                    @Override
                    public void waiting() {
                      MAIN.post(
                          () -> {
                            var controller = owner.get();
                            if (controller != null
                                && controller.foreground
                                && controller.running == Run.this) controller.show(State.WAITING);
                          });
                    }

                    @Override
                    public Snapshot snapshotOnSourceDetach() {
                      return snapshotOnSourceDetach;
                    }

                    @Override
                    public long detachGeneration() {
                      return MountedCameraCard.detachGeneration();
                    }

                    @Override
                    public void restored(Snapshot current, long generation) {
                      restored = current;
                      restoredGeneration = generation;
                    }
                  });
        }
      } catch (InterruptedException stopped) {
        Thread.currentThread().interrupt();
        result = State.CANCELLED;
      } finally {
        try {
          if (mountCycle != null) mountCycle.finish(restored);
        } finally {
          if (acquired) CameraImportGate.lock.unlock();
          reservation.close();
        }
      }
      State terminal = result;
      diagnostic.finish(terminal.name());
      android.util.Log.i(LOG, "outcome=" + terminal.name());
      MAIN.post(() -> finish(terminal));
    }

    private static Reprobe.Result operationResult(Boolean result) {
      if (result == null) return Reprobe.Result.failed;
      return result ? Reprobe.Result.accepted : Reprobe.Result.rejected;
    }

    private void finish(State terminal) {
      var controller = owner.get();
      if (controller == null || controller.destroyed || controller.running != this) return;
      controller.running = null;
      Consumer<Restoration> onRestored = controller.onRestored;
      controller.onRestored = null;
      if (connectionChanged) {
        controller.show(State.CHANGED);
      } else if (controller.foreground
          && onMediaChanged != null
          && !claimStarted
          && authorization.wasInvalidated()
          && mediaGeneration != MountedCameraCard.mediaGeneration()
          && !fallbackInvalidated
          && fallbackGeneration == MountedCameraCard.detachGeneration()
          && admitted.sameConnection(platform.snapshot())) {
        controller.show(null);
        onMediaChanged.run();
      } else if (!controller.foreground || authorization.cancelled()) {
        controller.show(State.CANCELLED);
      } else if (restored != null) {
        Snapshot current = platform.snapshot();
        if (restored.sameAdmission(current)
            && current.permitted()
            && restoredGeneration == MountedCameraCard.detachGeneration()) {
          if (terminal == State.READY) {
            CameraDifferentialService.clearSdReaderRecheck();
            recentMount =
                new SdUsbReprobe.VerifiedMount(
                    restored, MountedCameraCard.mediaGeneration(), now.getAsLong());
          }
          controller.positive = restored;
          controller.show(terminal);
          onRestored.accept(
              new Restoration(
                  current.destination(),
                  SdUsbReprobe.readableSource(restored),
                  restoredGeneration,
                  terminal == State.SOURCE_REQUIRED));
        } else {
          controller.show(State.CHANGED);
        }
      } else {
        controller.show(terminal);
      }
    }
  }

  static SdUsbReprobe.VisibleVolume visible(StorageVolume volume) {
    String uuid =
        volume.isPrimary()
            ? volume.getUuid()
            : SdSourceRegistrations.normalizeVolumeUuid(volume.getUuid());
    return new SdUsbReprobe.VisibleVolume(
        uuid, volume.getState(), volume.isPrimary(), volume.isEmulated(), volume.isRemovable());
  }

  static final class AndroidUsb implements Platform {
    final Context app;

    AndroidUsb(Context app) {
      this.app = app;
    }

    @Override
    public boolean transferPending() {
      try {
        var ledger = CameraImportLedger.get(app);
        return ledger.stagedCounts().pending() > 0 || ledger.hasStagedPublication();
      } catch (RuntimeException unavailable) {
        return true;
      }
    }

    @Override
    public Snapshot snapshot() {
      return Snapshot.observe(this::observeDestination, Snapshot.unobserved(null));
    }

    private Snapshot observeDestination() {
      if (!SdUsbReprobe.supportsForegroundRefresh(
          Build.DEVICE, Build.VERSION.SDK_INT, Build.FINGERPRINT))
        return Snapshot.excluded(null, UnsupportedReason.PLATFORM);
      String destination = SdSourceRegistrations.normalizeVolumeUuid(PhotoStorage.selected(app));
      if (destination == null)
        return Snapshot.excluded(null, UnsupportedReason.DESTINATION_UNSELECTED);
      return Snapshot.observe(() -> observeReader(destination), Snapshot.unobserved(destination));
    }

    private Snapshot observeReader(String destination) {
      UserManager users = app.getSystemService(UserManager.class);
      if (users == null || !users.isUserUnlocked()) return Snapshot.unobserved(destination);
      var devices = CameraUsb.devices(app);
      if (devices.isEmpty()) return Snapshot.excluded(destination, UnsupportedReason.NO_READER);
      if (devices.size() > 1)
        return Snapshot.excluded(destination, UnsupportedReason.MULTIPLE_DEVICES);
      UsbDevice device = devices.values().iterator().next();
      Reader reader = reader(device);
      if (reader == null) return Snapshot.excluded(destination, UnsupportedReason.READER);
      Snapshot connection = Snapshot.connectionOnly(reader, destination);
      return Snapshot.observe(
          () ->
              Snapshot.fromVisibleVolumes(
                  reader, destination, visibleVolumes(), CameraUsb.hasPermission(app, device)),
          connection);
    }

    private List<SdUsbReprobe.VisibleVolume> visibleVolumes() {
      StorageManager storage = app.getSystemService(StorageManager.class);
      var visible = new ArrayList<SdUsbReprobe.VisibleVolume>();
      for (StorageVolume volume : storage.getStorageVolumes()) visible.add(visible(volume));
      return visible;
    }

    static Reader reader(UsbDevice device) {
      if (device.getVendorId() != SdUsbReprobe.VENDOR
          || device.getProductId() != SdUsbReprobe.PRODUCT
          || device.getConfigurationCount() != 1
          || device.getInterfaceCount() != 1) return null;
      UsbInterface endpoint = device.getInterface(0);
      if (endpoint.getInterfaceClass() != UsbConstants.USB_CLASS_MASS_STORAGE
          || endpoint.getInterfaceSubclass() != 6
          || endpoint.getInterfaceProtocol() != 80
          || endpoint.getAlternateSetting() != 0) return null;
      return new Reader(
          device.getDeviceName(),
          device.getDeviceId(),
          device.getVendorId(),
          device.getProductId(),
          endpoint.getId());
    }

    @Override
    public Closeable requestPermission(
        Activity activity, Reader expected, Consumer<Boolean> callback) throws IOException {
      UsbDevice device = device(expected);
      if (device == null) throw new IOException("USB device changed");
      return CameraUsb.request(activity, device, callback);
    }

    UsbDevice device(Reader expected) {
      if (expected == null) return null;
      var devices = CameraUsb.devices(app);
      if (devices.size() != 1) return null;
      UsbDevice current = devices.get(expected.name());
      return current != null && expected.equals(reader(current)) ? current : null;
    }

    @Override
    public SdUsbReprobe.Session open(Reader expected) {
      UsbDevice device = device(expected);
      if (device == null || !CameraUsb.hasPermission(app, device)) return null;
      UsbInterface endpoint = device.getInterface(0);
      UsbManager usb = app.getSystemService(UsbManager.class);
      if (usb == null) return null;
      UsbDeviceConnection connection = usb.openDevice(device);
      if (connection == null) return null;
      return new SdUsbReprobe.Session() {
        @Override
        public boolean claim() {
          boolean claimed = connection.claimInterface(endpoint, true);
          android.util.Log.i(LOG, "claim=" + claimed);
          return claimed;
        }

        @Override
        public boolean release() {
          boolean released = connection.releaseInterface(endpoint);
          android.util.Log.i(LOG, "release=" + released);
          return released;
        }

        @Override
        public void close() {
          connection.close();
          android.util.Log.i(LOG, "close=true");
        }
      };
    }

    @Override
    public boolean destinationWritable(String expected) {
      try {
        String selected = PhotoStorage.selected(app);
        if (expected == null
            || !Objects.equals(expected, SdSourceRegistrations.normalizeVolumeUuid(selected)))
          return false;
        PhotoStorage.requireWritable(app, selected);
        return true;
      } catch (PhotoStorage.Unavailable | RuntimeException unavailable) {
        return false;
      }
    }

    @Override
    public boolean sourceReachable(String source, String destination, BooleanSupplier stopped) {
      try {
        long generation = MountedCameraCard.detachGeneration();
        String selected = PhotoStorage.selected(app);
        if (!destination.equals(SdSourceRegistrations.normalizeVolumeUuid(selected))) return false;
        var tree = SdSourceRegistrations.forVolume(app, source);
        if (tree == null || !SdSourceRegistrations.isUnambiguousSource(app, tree, selected))
          return false;
        String mounted =
            MountedCameraCard.requireDistinctSource(
                app, tree, selected, PhotoStorage.selected(app), true, stopped);
        MountedCameraCard.requireGeneration(generation);
        return source.equals(SdSourceRegistrations.normalizeVolumeUuid(mounted))
            && destinationWritable(destination)
            && SdSourceRegistrations.isUnambiguousSource(app, tree, selected)
            && SdSourceRegistrations.hasReadGrant(app, tree);
      } catch (IOException | RuntimeException unavailable) {
        return false;
      }
    }
  }
}
