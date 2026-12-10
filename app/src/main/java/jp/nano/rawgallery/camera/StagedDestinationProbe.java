package jp.nano.rawgallery.camera;

import android.app.Activity;
import android.content.Context;
import android.os.SystemClock;
import java.io.Closeable;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import jp.nano.rawgallery.PhotoStorage;

/** Finds a queue's pinned removable destination while the caller owns idle preparation. */
public final class StagedDestinationProbe implements AutoCloseable {
  private static final long MOUNT_WAIT_MS = 12_000;
  private static final long POLL_MS = 200;
  private static final long DELAYED_MOUNT_GRACE_MS = 2_000;

  public enum State {
    READY,
    WAITING,
    PERMISSION_NEEDED,
    WRONG_DEVICE,
    CANCELLED,
    RETRYABLE
  }

  public final class Result {
    private final State state;
    private final Proof proof;

    private Result(State state, Proof proof) {
      this.state = state;
      this.proof = proof;
    }

    public State state() {
      return state;
    }

    private boolean belongsTo(StagedDestinationProbe probe) {
      return StagedDestinationProbe.this == probe;
    }
  }

  record UsbDeviceId(String name, int id, int vendor, int product) {}

  record Snapshot(
      List<SdUsbReprobe.VisibleVolume> visible,
      Set<String> indexed,
      Set<UsbDeviceId> devices,
      SdUsbReprobe.Reader reader,
      boolean permitted,
      String writableDirectory,
      long mediaGeneration,
      long usbGeneration) {
    Snapshot {
      visible = List.copyOf(visible);
      if (indexed != null) indexed = Set.copyOf(indexed);
      devices = Set.copyOf(devices);
    }

    boolean sameConnection(Snapshot other) {
      return usbGeneration == other.usbGeneration
          && devices.equals(other.devices)
          && Objects.equals(reader, other.reader);
    }

    Proof proof(String pinned) {
      if (writableDirectory == null || indexed == null || !indexed.contains(pinned)) return null;
      var matching =
          visible.stream()
              .filter(volume -> pinned.equals(volume.uuid()))
              .collect(java.util.stream.Collectors.toList());
      if (matching.size() != 1) return null;
      var target = matching.get(0);
      if (target.primary()
          || target.emulated()
          || !target.removable()
          || !"mounted".equals(target.state())) return null;
      return new Proof(pinned, writableDirectory, devices, mediaGeneration, usbGeneration);
    }

    boolean hasSettlingDestination(String pinned, String source) {
      var portable = SdUsbReprobe.portableLayout(visible);
      return portable != null
          && !hasWrongCard(portable, pinned, source)
          && portable.stream()
              .anyMatch(
                  volume ->
                      pinned.equals(volume.uuid())
                          && ("checking".equals(volume.state())
                              || "mounted".equals(volume.state())));
    }

    List<SdUsbReprobe.Volume> coherentPortable() {
      var portable = SdUsbReprobe.portableLayout(visible);
      if (portable == null || indexed == null) return null;
      var mounted = new HashSet<String>();
      mounted.add(PhotoStorage.PRIMARY);
      for (var volume : portable) {
        if (readable(volume.state())) mounted.add(volume.uuid());
      }
      return mounted.equals(indexed) ? portable : null;
    }

    SdUsbReprobe.Snapshot attribution(String pinned, List<SdUsbReprobe.Volume> portable) {
      return new SdUsbReprobe.Snapshot(reader, pinned, portable, permitted);
    }
  }

  private record Proof(
      String pinned,
      String directory,
      Set<UsbDeviceId> devices,
      long mediaGeneration,
      long usbGeneration) {}

  interface Platform extends AutoCloseable {
    boolean active();

    Snapshot snapshot(String pinned);

    boolean sameGeneration(long media, long usb);

    SdUsbReprobe.Session open(SdUsbReprobe.Reader expected);

    SdUsbReprobe.MountCycle attribute(
        SdUsbReprobe.Snapshot initial, String source, LongSupplier now, long unresolvedUntil);

    @Override
    void close();
  }

  interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }

  private final Platform platform;
  private final LongSupplier now;
  private final Sleeper sleeper;
  private volatile boolean closed;

  public StagedDestinationProbe(Context context) {
    this(
        new AndroidStagedDestinationPlatform(context), SystemClock::elapsedRealtime, Thread::sleep);
  }

  StagedDestinationProbe(Platform platform, LongSupplier now, Sleeper sleeper) {
    this.platform = platform;
    this.now = now;
    this.sleeper = sleeper;
  }

  public Result find(
      String pinnedVolume,
      String knownSourceVolume,
      CameraImportGate.Reservation reservation,
      BooleanSupplier cancelled) {
    if (reservation == null) return outcome(State.RETRYABLE);
    var lock = CameraImportGate.lock;
    if (!lock.tryLock()) return outcome(State.RETRYABLE);
    try {
      return find(
          pinnedVolume,
          knownSourceVolume,
          () -> cancelled.getAsBoolean() || !reservation.isOpen() || reservation.shouldYield());
    } finally {
      lock.unlock();
    }
  }

  Result find(String pinnedVolume, String knownSourceVolume, BooleanSupplier cancelled) {
    String pinned = SdSourceRegistrations.normalizeVolumeUuid(pinnedVolume);
    String source = SdSourceRegistrations.normalizeVolumeUuid(knownSourceVolume);
    if (pinned == null || pinned.equals(source)) return outcome(State.WRONG_DEVICE);
    if (stopped(cancelled)) return outcome(State.CANCELLED);
    if (!platform.active()) return outcome(State.RETRYABLE);

    try {
      Snapshot initial = platform.snapshot(pinned);
      if (initial == null) return outcome(State.RETRYABLE);
      if (stopped(cancelled)) return outcome(State.CANCELLED);

      Proof mounted = initial.proof(pinned);
      boolean canWait = initial.hasSettlingDestination(pinned, source);
      if (mounted != null || canWait)
        return awaitIndexedDestination(pinned, source, initial, mounted, canWait, cancelled);

      List<SdUsbReprobe.Volume> portable = initial.coherentPortable();
      if (portable == null) return outcome(State.WAITING);
      if (hasWrongCard(portable, pinned, source)) return outcome(State.WRONG_DEVICE);
      if (initial.reader() == null
          || !initial.reader().supported()
          || !canRefresh(portable, pinned, source)) return outcome(State.WAITING);
      if (!initial.permitted()) return outcome(State.PERMISSION_NEEDED);
      return refresh(pinned, source, initial, portable, cancelled);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return outcome(State.CANCELLED);
    } catch (RuntimeException unavailable) {
      return outcome(stopped(cancelled) ? State.CANCELLED : State.RETRYABLE);
    }
  }

  private Result awaitIndexedDestination(
      String pinned,
      String source,
      Snapshot initial,
      Proof mounted,
      boolean canWait,
      BooleanSupplier cancelled)
      throws InterruptedException {
    // A mount notification can arrive before MediaStore exposes the same destination.
    long deadline = now.getAsLong() + MOUNT_WAIT_MS;
    while (!stopped(cancelled)) {
      if (mounted != null) {
        Snapshot verified = platform.snapshot(pinned);
        if (stopped(cancelled)) return outcome(State.CANCELLED);
        if (verified != null) {
          if (!initial.sameConnection(verified)) return outcome(State.RETRYABLE);
          if (canWait && !verified.hasSettlingDestination(pinned, source))
            return outcome(State.WAITING);
          if (mounted.equals(verified.proof(pinned)) && sameGeneration(mounted))
            return new Result(State.READY, mounted);
        }
        // Media notifications can invalidate a pair. Retry with two fresh observations.
        mounted = null;
      }
      if (!canWait) return outcome(State.RETRYABLE);

      long remaining = deadline - now.getAsLong();
      if (remaining <= 0) return outcome(State.WAITING);
      sleeper.sleep(Math.min(POLL_MS, remaining));
      if (stopped(cancelled)) return outcome(State.CANCELLED);

      Snapshot current = platform.snapshot(pinned);
      if (stopped(cancelled)) return outcome(State.CANCELLED);
      if (current == null) continue;
      if (!initial.sameConnection(current)) return outcome(State.RETRYABLE);
      if (!current.hasSettlingDestination(pinned, source)) return outcome(State.WAITING);
      mounted = current.proof(pinned);
    }
    return outcome(State.CANCELLED);
  }

  private Result refresh(
      String pinned,
      String source,
      Snapshot initial,
      List<SdUsbReprobe.Volume> portable,
      BooleanSupplier cancelled)
      throws InterruptedException {
    State recheck = beforeClaim(pinned, initial, cancelled);
    if (recheck != null) return outcome(recheck);

    SdUsbReprobe.MountCycle cycle = null;
    SdUsbReprobe.Snapshot restored = null;
    try {
      try (SdUsbReprobe.Session usb = platform.open(initial.reader())) {
        if (usb == null) {
          recheck = beforeClaim(pinned, initial, cancelled);
          return outcome(recheck == null ? State.RETRYABLE : recheck);
        }
        recheck = beforeClaim(pinned, initial, cancelled);
        if (recheck != null) return outcome(recheck);

        cycle =
            platform.attribute(
                initial.attribution(pinned, portable),
                source,
                now,
                now.getAsLong() + MOUNT_WAIT_MS + DELAYED_MOUNT_GRACE_MS);
        if (stopped(cancelled)) return outcome(State.CANCELLED);
        if (!platform.sameGeneration(initial.mediaGeneration(), initial.usbGeneration())) {
          return outcome(State.RETRYABLE);
        }
        if (stopped(cancelled)) return outcome(State.CANCELLED);
        boolean claimed;
        boolean released;
        try {
          claimed = usb.claim();
        } finally {
          released = usb.release();
        }
        if (stopped(cancelled)) return outcome(State.CANCELLED);
        if (!claimed || !released) return outcome(State.RETRYABLE);
      }

      long deadline = now.getAsLong() + MOUNT_WAIT_MS;
      while (!stopped(cancelled)) {
        Snapshot current = platform.snapshot(pinned);
        if (current != null) {
          State connection = connectionState(initial, current);
          if (connection != null) return outcome(connection);
          var currentPortable = current.coherentPortable();
          if (currentPortable != null) {
            if (hasWrongCard(currentPortable, pinned, source)) return outcome(State.WRONG_DEVICE);
            Proof mounted = current.proof(pinned);
            if (mounted != null) {
              Snapshot verified = platform.snapshot(pinned);
              if (stopped(cancelled)) return outcome(State.CANCELLED);
              if (verified != null) {
                connection = connectionState(initial, verified);
                if (connection != null) return outcome(connection);
                var verifiedPortable = verified.coherentPortable();
                if (verifiedPortable != null
                    && currentPortable.equals(verifiedPortable)
                    && mounted.equals(verified.proof(pinned))
                    && sameGeneration(mounted)) {
                  restored = verified.attribution(pinned, verifiedPortable);
                  return new Result(State.READY, mounted);
                }
              }
            }
          }
        }
        long remaining = deadline - now.getAsLong();
        if (remaining <= 0) return outcome(State.WAITING);
        sleeper.sleep(Math.min(POLL_MS, remaining));
      }
      return outcome(State.CANCELLED);
    } finally {
      if (cycle != null) cycle.finishStaged(restored, now.getAsLong() + DELAYED_MOUNT_GRACE_MS);
    }
  }

  private State beforeClaim(String pinned, Snapshot initial, BooleanSupplier cancelled) {
    if (stopped(cancelled)) return State.CANCELLED;
    Snapshot current = platform.snapshot(pinned);
    if (stopped(cancelled)) return State.CANCELLED;
    if (current == null) return State.RETRYABLE;
    State connection = connectionState(initial, current);
    if (connection != null) return connection;
    // Snapshot equality revalidates both storage inventories, including just before the claim.
    return initial.equals(current) ? null : State.RETRYABLE;
  }

  private static State connectionState(Snapshot initial, Snapshot current) {
    if (!initial.sameConnection(current)) return State.RETRYABLE;
    return current.permitted() ? null : State.PERMISSION_NEEDED;
  }

  private static boolean readable(String state) {
    return "mounted".equals(state) || "mounted_ro".equals(state);
  }

  private static boolean hasWrongCard(
      List<SdUsbReprobe.Volume> portable, String pinned, String source) {
    return portable.stream()
        .anyMatch(
            volume ->
                !pinned.equals(volume.uuid())
                    && !volume.uuid().equals(source)
                    && readable(volume.state()));
  }

  private static boolean canRefresh(
      List<SdUsbReprobe.Volume> portable, String pinned, String source) {
    for (var volume : portable) {
      String state = volume.state();
      if (volume.uuid().equals(source) && readable(state)) {
        continue;
      }
      if ((!pinned.equals(volume.uuid()) && !volume.uuid().equals(source))
          || !("unmounted".equals(state) || "removed".equals(state))) return false;
    }
    return true;
  }

  /** Cheap cancellation check only. Use stillWritable before publication or deletion. */
  public boolean proofCurrent(Result result) {
    return result != null
        && result.belongsTo(this)
        && result.proof != null
        && sameGeneration(result.proof);
  }

  /**
   * Revalidates pinned mounted eligibility. The caller still verifies the actual MediaStore row.
   */
  public boolean stillWritable(Result result) {
    if (!proofCurrent(result)) return false;
    try {
      Snapshot current = platform.snapshot(result.proof.pinned());
      return current != null
          && result.proof.equals(current.proof(result.proof.pinned()))
          && sameGeneration(result.proof);
    } catch (RuntimeException unavailable) {
      return false;
    }
  }

  private boolean sameGeneration(Proof proof) {
    return !closed
        && platform.active()
        && platform.sameGeneration(proof.mediaGeneration(), proof.usbGeneration());
  }

  private boolean stopped(BooleanSupplier cancelled) {
    return closed || Thread.currentThread().isInterrupted() || cancelled.getAsBoolean();
  }

  private Result outcome(State state) {
    return new Result(state, null);
  }

  /**
   * For an explicit action in the visible Activity. A background probe never requests permission.
   */
  public static Closeable requestPermission(Activity activity, Consumer<Boolean> callback)
      throws IOException {
    return AndroidStagedDestinationPlatform.requestPermission(activity, callback);
  }

  @Override
  public void close() {
    closed = true;
    platform.close();
  }
}
