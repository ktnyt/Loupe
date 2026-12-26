package jp.nano.rawgallery.camera;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Only the tested dual-slot reader is eligible for this USB interface handoff. */
final class SdUsbReprobe {
  static final int VENDOR = 8644;
  static final int PRODUCT = 45152;
  private static final String ANDROID_16_FINGERPRINT =
      "Xiaomi/dada_global/dada:16/BP2A.250605.031.A3/OS3.0.304.0.WOCMIXM:user/release-keys";
  private static final String ANDROID_17_FINGERPRINT =
      "Xiaomi/dada_global/dada:17/CP2A.260605.016/OS4.0.1.0.XOCMIXM:user/release-keys";

  /** The firmware allowlist for background destination refresh. */
  static boolean supportedPhone(String device, int sdk, String fingerprint) {
    return "dada".equals(device) && sdk == 36 && ANDROID_16_FINGERPRINT.equals(fingerprint);
  }

  static boolean supportsForegroundRefresh(String device, int sdk, String fingerprint) {
    return supportedPhone(device, sdk, fingerprint)
        || ("dada".equals(device) && sdk == 37 && ANDROID_17_FINGERPRINT.equals(fingerprint));
  }

  enum UnsupportedReason {
    PLATFORM,
    FIRMWARE,
    DESTINATION_UNSELECTED,
    NO_READER,
    MULTIPLE_DEVICES,
    READER,
    LAYOUT,
    DESTINATION_MISSING,
    DESTINATION_NOT_WRITABLE,
    SOURCE_NOT_READABLE
  }

  static UnsupportedReason foregroundExclusion(String device, int sdk, String fingerprint) {
    if (supportsForegroundRefresh(device, sdk, fingerprint)) return null;
    return "dada".equals(device) && (sdk == 36 || sdk == 37)
        ? UnsupportedReason.FIRMWARE
        : UnsupportedReason.PLATFORM;
  }

  // Only a stock global release number may leave the device. Never log a build fingerprint.
  private static final Pattern STOCK_RELEASE =
      Pattern.compile(
          "Xiaomi/dada_global/dada:(?:16|17)/[A-Z0-9.]{1,32}/"
              + "(OS[34]\\.[0-9]\\.[0-9]{1,3}\\.[0-9]\\.[WX]OCMIXM):user/release-keys");

  static String firmwareRelease(String fingerprint) {
    if (fingerprint == null) return null;
    var match = STOCK_RELEASE.matcher(fingerprint);
    return match.matches() ? match.group(1) : null;
  }

  record VisibleVolume(
      String uuid, String state, boolean primary, boolean emulated, boolean removable) {}

  static List<Volume> portableLayout(List<VisibleVolume> visible) {
    List<Volume> portable = new ArrayList<>();
    Set<String> uuids = new HashSet<>();
    boolean primary = false;
    for (VisibleVolume volume : visible) {
      if (volume.primary && volume.emulated && !volume.removable && volume.uuid == null) {
        if (primary || !"mounted".equals(volume.state)) return null;
        primary = true;
      } else if (volume.primary
          || volume.emulated
          || !volume.removable
          || volume.uuid == null
          || !uuids.add(volume.uuid)
          || uuids.size() > 2) {
        return null;
      } else {
        portable.add(new Volume(volume.uuid, volume.state));
      }
    }
    return primary ? portable : null;
  }

  enum State {
    UNSUPPORTED,
    UNAVAILABLE,
    OBSERVER_UNAVAILABLE,
    PERMISSION,
    REDETECTING,
    WAITING,
    SOURCE_REQUIRED,
    READY,
    BUSY,
    CHANGED,
    DENIED,
    TIMEOUT,
    FAILED,
    CANCELLED
  }

  static final class ClaimAuthorization {
    private enum Phase {
      PENDING,
      STARTED,
      INVALIDATED,
      CANCELLED
    }

    private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.PENDING);

    boolean tryStart(BooleanSupplier stillValid) {
      return stillValid.getAsBoolean() && phase.compareAndSet(Phase.PENDING, Phase.STARTED);
    }

    void invalidateBeforeClaim() {
      phase.compareAndSet(Phase.PENDING, Phase.INVALIDATED);
    }

    void cancel() {
      phase.set(Phase.CANCELLED);
    }

    boolean wasInvalidated() {
      return phase.get() == Phase.INVALIDATED;
    }

    boolean cancelled() {
      Phase current = phase.get();
      return current == Phase.CANCELLED || current == Phase.INVALIDATED;
    }
  }

  record Reader(String name, int deviceId, int vendor, int product, int interfaceId) {
    boolean supported() {
      return name != null && vendor == VENDOR && product == PRODUCT && interfaceId >= 0;
    }
  }

  record Volume(String uuid, String state) {}

  private static boolean readable(String state) {
    return "mounted".equals(state) || "mounted_ro".equals(state);
  }

  enum Observation {
    COMPLETE,
    CONNECTION_ONLY,
    CONNECTION_UNKNOWN
  }

  record Snapshot(
      Reader reader,
      String destination,
      List<Volume> volumes,
      boolean permitted,
      Observation observation,
      UnsupportedReason exclusion) {
    Snapshot {
      volumes = List.copyOf(volumes);
    }

    Snapshot(Reader reader, String destination, List<Volume> volumes, boolean permitted) {
      this(reader, destination, volumes, permitted, Observation.COMPLETE, null);
    }

    static Snapshot excluded(String destination, UnsupportedReason reason) {
      return new Snapshot(null, destination, List.of(), false, Observation.COMPLETE, reason);
    }

    static Snapshot fromVisibleVolumes(
        Reader reader, String destination, List<VisibleVolume> visible, boolean permitted) {
      var portable = portableLayout(visible);
      if (portable == null) {
        return new Snapshot(
            reader,
            destination,
            List.of(),
            permitted,
            Observation.COMPLETE,
            UnsupportedReason.LAYOUT);
      }
      return new Snapshot(reader, destination, portable, permitted);
    }

    static Snapshot unobserved(String destination) {
      return new Snapshot(
          null, destination, List.of(), false, Observation.CONNECTION_UNKNOWN, null);
    }

    static Snapshot connectionOnly(Reader reader, String destination) {
      return new Snapshot(reader, destination, List.of(), false, Observation.CONNECTION_ONLY, null);
    }

    static Snapshot observe(Supplier<Snapshot> query, Snapshot onError) {
      try {
        return query.get();
      } catch (RuntimeException unavailable) {
        return onError;
      }
    }

    boolean complete() {
      return observation == Observation.COMPLETE;
    }

    State admission() {
      if (!complete()) return State.UNAVAILABLE;
      if (unsupportedReason() != null) return State.UNSUPPORTED;
      return permitted ? State.REDETECTING : State.PERMISSION;
    }

    UnsupportedReason unsupportedReason() {
      if (exclusion != null) return exclusion;
      if (reader == null || !reader.supported()) return UnsupportedReason.READER;
      if (destination == null) return UnsupportedReason.DESTINATION_UNSELECTED;
      if (volumes.size() > 2) return UnsupportedReason.LAYOUT;
      Set<String> seen = new HashSet<>();
      for (Volume volume : volumes) {
        if (volume.uuid == null || !seen.add(volume.uuid)) return UnsupportedReason.LAYOUT;
        if (destination.equals(volume.uuid)) {
          if (!"mounted".equals(volume.state)) return UnsupportedReason.DESTINATION_NOT_WRITABLE;
        } else if (!readable(volume.state)) return UnsupportedReason.SOURCE_NOT_READABLE;
      }
      return seen.contains(destination) ? null : UnsupportedReason.DESTINATION_MISSING;
    }

    boolean sameConnection(Snapshot current) {
      return reader != null
          && reader.equals(current.reader)
          && destination != null
          && destination.equals(current.destination);
    }

    boolean sameAdmission(Snapshot current) {
      return complete()
          && current.complete()
          && sameConnection(current)
          && Set.copyOf(volumes).equals(Set.copyOf(current.volumes));
    }

    boolean sourceUnavailable(String source) {
      if (!complete() || source == null) return false;
      for (Volume volume : volumes) {
        if (source.equals(volume.uuid)) {
          return volume.state != null && !readable(volume.state);
        }
      }
      // An empty or invalid inventory can also mean Android's query failed.
      return volumes.equals(List.of(new Volume(destination, "mounted")));
    }
  }

  /** Attributes automatic mounts to a handoff within its foreground or staged lifetime. */
  static final class MountCycle {
    private record StagedSource(String expected, LongSupplier now) {}

    private final Snapshot initial;
    private final StagedSource staged;
    private volatile String restoredSource;
    private volatile boolean verifiedTargetOnly;
    private volatile long stagedUntil;

    MountCycle(Snapshot initial) {
      this(initial, null, 0);
    }

    MountCycle(Snapshot initial, String expectedSource, LongSupplier now, long stagedUntil) {
      this(initial, new StagedSource(expectedSource, now), stagedUntil);
    }

    private MountCycle(Snapshot initial, StagedSource staged, long stagedUntil) {
      this.initial = initial;
      this.staged = staged;
      this.stagedUntil = stagedUntil;
    }

    void finishStaged(Snapshot restored, long graceUntil) {
      finish(restored);
      stagedUntil = Math.min(stagedUntil, graceUntil);
    }

    void finish(Snapshot restored) {
      if (restored == null) return;
      restoredSource = readableSource(restored);
      verifiedTargetOnly =
          restored.complete()
              && restored.volumes.equals(List.of(new Volume(initial.destination, "mounted")));
    }

    boolean matchesDestination(String destination) {
      return initial.destination.equals(destination);
    }

    private boolean connectionChanged(Snapshot current) {
      if (current.observation == Observation.CONNECTION_UNKNOWN)
        return current.destination != null && !matchesDestination(current.destination);
      return !initial.sameConnection(current);
    }

    private boolean stagedGraceExpired() {
      return staged != null && staged.now().getAsLong() >= stagedUntil;
    }

    boolean suppresses(String notifiedSource, Snapshot current) {
      if (connectionChanged(current) || stagedGraceExpired()) return false;
      String source = restoredSource;
      if (staged == null) {
        return !current.complete() || source == null || source.equals(notifiedSource);
      }
      if (source != null && source.equals(notifiedSource)) return true;
      if (matchesDestination(notifiedSource)) return true;
      return source == null
          && (staged.expected() == null
              ? !verifiedTargetOnly
              : staged.expected().equals(notifiedSource));
    }

    boolean expired(Snapshot current, boolean detachObserved, String detachedSource) {
      if (connectionChanged(current) || stagedGraceExpired()) return true;
      String source = restoredSource;
      // When restoration is unverified, a detach on this connection can still be our own
      // delayed handoff. A new explicit refresh or a connection change can replace the cycle.
      return detachObserved
          && source != null
          && (detachedSource == null || source.equals(detachedSource))
          && current.sourceUnavailable(source);
    }
  }

  interface Session extends AutoCloseable {
    boolean claim();

    boolean release();

    @Override
    void close();
  }

  interface Platform {
    Snapshot snapshot();

    Session open(Reader reader);

    boolean destinationWritable(String destination);

    boolean sourceReachable(String source, String destination, BooleanSupplier cancelled);
  }

  interface Observer {
    boolean startingClaim();

    default void claimResult(Boolean claimed) {}

    default void releaseResult(Boolean released) {}

    void waiting();

    Snapshot snapshotOnSourceDetach();

    long detachGeneration();

    void restored(Snapshot current, long detachGeneration);
  }

  static State run(
      Snapshot initial,
      Platform platform,
      Lock lock,
      BooleanSupplier cancelled,
      LongSupplier now,
      long waitMillis,
      Observer observer)
      throws InterruptedException {
    if (!lock.tryLock()) return State.BUSY;
    try {
      if (cancelled.getAsBoolean()) return State.CANCELLED;
      State admission = initial.admission();
      if (admission == State.PERMISSION) return State.DENIED;
      if (admission != State.REDETECTING) return admission;
      Snapshot current = platform.snapshot();
      if (!initial.sameAdmission(current)) return State.CHANGED;
      if (!current.permitted()) return State.DENIED;
      try (Session usb = platform.open(initial.reader)) {
        if (usb == null) return State.FAILED;
        if (cancelled.getAsBoolean()) return State.CANCELLED;
        current = platform.snapshot();
        if (!initial.sameAdmission(current)) return State.CHANGED;
        if (!current.permitted()) return State.DENIED;
        if (cancelled.getAsBoolean()) return State.CANCELLED;
        if (!observer.startingClaim()) return State.CANCELLED;
        if (!claimAndRelease(usb, observer)) return State.FAILED;
      }
      observer.waiting();
      long deadline = now.getAsLong() + waitMillis;
      String previousSource = readableSource(initial);
      boolean sourceDisappeared = false;
      while (!cancelled.getAsBoolean()) {
        long generation = observer.detachGeneration();
        current = platform.snapshot();
        if (!initial.sameConnection(current)) return State.CHANGED;
        if (current.complete() && !current.permitted()) return State.DENIED;
        Snapshot observed = observer.snapshotOnSourceDetach();
        sourceDisappeared |=
            current.sourceUnavailable(previousSource)
                || (observed != null
                    && initial.sameConnection(observed)
                    && observed.sourceUnavailable(previousSource));
        String source = readableSource(current);
        // The pre-claim UUID and mounted state can both be stale after a card swap.
        if (source != null
            && (!source.equals(previousSource) || sourceDisappeared)
            && platform.destinationWritable(current.destination)) {
          boolean reachable = platform.sourceReachable(source, current.destination, cancelled);
          if (cancelled.getAsBoolean()) return State.CANCELLED;
          Snapshot verified = platform.snapshot();
          if (!initial.sameConnection(verified)) return State.CHANGED;
          if (verified.complete() && !verified.permitted()) return State.DENIED;
          if (current.sameAdmission(verified)
              && generation == observer.detachGeneration()
              && platform.destinationWritable(verified.destination)) {
            observer.restored(verified, generation);
            return reachable ? State.READY : State.SOURCE_REQUIRED;
          }
        }
        long remaining = deadline - now.getAsLong();
        if (remaining <= 0) return State.TIMEOUT;
        Thread.sleep(Math.min(remaining, 200));
      }
      return State.CANCELLED;
    } catch (RuntimeException unavailable) {
      return cancelled.getAsBoolean() ? State.CANCELLED : State.FAILED;
    } finally {
      lock.unlock();
    }
  }

  static String readableSource(Snapshot current) {
    if (current.volumes.size() != 2) return null;
    boolean writableTarget = false;
    String source = null;
    for (Volume volume : current.volumes) {
      if (volume.uuid == null) return null;
      if (volume.uuid.equals(current.destination)) {
        writableTarget = "mounted".equals(volume.state);
      } else if (readable(volume.state)) {
        source = volume.uuid;
      }
    }
    return writableTarget ? source : null;
  }

  private static boolean claimAndRelease(Session usb, Observer observer) {
    Boolean claimed = null;
    Boolean released = null;
    try {
      claimed = usb.claim();
    } finally {
      try {
        observer.claimResult(claimed);
      } finally {
        try {
          released = usb.release();
        } finally {
          observer.releaseResult(released);
        }
      }
    }
    return claimed && released;
  }

  private SdUsbReprobe() {}
}
