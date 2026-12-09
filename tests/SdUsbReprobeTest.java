package jp.nano.rawgallery.camera;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.camera.SdUsbReprobe.Reader;
import jp.nano.rawgallery.camera.SdUsbReprobe.Snapshot;
import jp.nano.rawgallery.camera.SdUsbReprobe.State;
import jp.nano.rawgallery.camera.SdUsbReprobe.Volume;

public final class SdUsbReprobeTest {
  private static final String TARGET = "3066-3064";
  private static final String SOURCE = "1234-5678";
  private static final Reader READER = new Reader("usb-test", 14, 8644, 45152, 0);
  private static final Snapshot MOUNTED = snapshot("mounted", "mounted");
  private static final Snapshot EJECTED = snapshot("unmounted", "unmounted");
  private static final Snapshot TARGET_ONLY =
      new Snapshot(READER, TARGET, List.of(new Volume(TARGET, "mounted")), true);

  public static void main(String[] args) throws Exception {
    admission();
    claimAuthorization();
    runPaths();
    transitionalInventoryKeepsPermission();
    mountCycleAttribution();
    automaticMountCycleAttribution();
    automaticMountLossDuringGrace();
    stagedMountCycleExpiresAfterAmbiguousDetach();
    unavailableObservation();
    phoneCompatibility();
    topology();
    System.out.println("SdUsbReprobeTest passed");
  }

  private static Snapshot snapshot(String target, String source) {
    return new Snapshot(
        READER, TARGET, List.of(new Volume(TARGET, target), new Volume(SOURCE, source)), true);
  }

  private static void admission() {
    require(MOUNTED.admission() == State.REDETECTING, "Manual refresh admits mounted cards");
    require(
        snapshot("mounted", "mounted_ro").admission() == State.REDETECTING,
        "A registered source can be read-only");
    require(
        new Snapshot(READER, TARGET, MOUNTED.volumes(), false).admission() == State.PERMISSION,
        "Permission is requested for the same admitted inventory");
    require(
        new Snapshot(READER, TARGET, List.of(new Volume(TARGET, "mounted")), true).admission()
            == State.REDETECTING,
        "The source may be absent during a stale card swap");
    for (String state :
        List.of("checking", "ejecting", "removed", "unmounted", "bad_removal", "unmountable")) {
      require(
          snapshot("mounted", state).admission() == State.UNSUPPORTED
              && snapshot(state, "mounted").admission() == State.UNSUPPORTED,
          "Transitional or ambiguous volume state is unsupported: " + state);
    }
    for (List<Volume> volumes :
        List.of(
            List.of(new Volume(SOURCE, "mounted")),
            List.of(new Volume(TARGET, "mounted"), new Volume(TARGET, "mounted")),
            List.of(new Volume(TARGET, "mounted"), new Volume(null, "mounted")),
            List.of(
                new Volume(TARGET, "mounted"),
                new Volume(SOURCE, "mounted"),
                new Volume("2345-abcd", "mounted")))) {
      require(
          new Snapshot(READER, TARGET, volumes, true).admission() == State.UNSUPPORTED,
          "Reject missing, duplicate or extra volumes");
    }
    require(
        new Snapshot(null, TARGET, MOUNTED.volumes(), true).admission() == State.UNSUPPORTED,
        "Invalid or extra USB topology is rejected");
  }

  private static void claimAuthorization() {
    var backgrounded = new SdUsbReprobe.ClaimAuthorization();
    boolean claim =
        backgrounded.tryStart(
            () -> {
              // Activity pauses after the worker's last check but before it can start claiming.
              backgrounded.cancel();
              return true;
            });
    require(!claim && backgrounded.cancelled(), "Pause wins before claim starts");

    var started = new SdUsbReprobe.ClaimAuthorization();
    require(started.tryStart(() -> true), "An active authorization starts once");
    require(!started.tryStart(() -> true), "A request cannot claim twice");
    started.invalidateBeforeClaim();
    require(!started.cancelled(), "Own remount notifications do not cancel a started claim");
    started.cancel();
    require(started.cancelled(), "Pause still stops remount polling after claim starts");
  }

  private static void runPaths() throws Exception {
    Fake fake = new Fake();
    require(
        run(fake, new ReentrantLock(), () -> false, 0) == State.READY
            && fake.calls.equals(
                List.of("open", "claim", "release", "close", "waiting", "source", "restored")),
        "Mounted manual admission still validates a remount and both volumes after cleanup");

    fake = new Fake();
    fake.beforeClaim = EJECTED;
    require(
        run(fake, new ReentrantLock(), () -> false, 0) == State.CHANGED
            && fake.calls.equals(List.of("open", "close")),
        "A remount before claim closes the handle without claiming");

    fake = new Fake();
    fake.beforeClaim = new Snapshot(READER, TARGET, MOUNTED.volumes(), false);
    require(
        run(fake, new ReentrantLock(), () -> false, 0) == State.DENIED
            && fake.calls.equals(List.of("open", "close")),
        "Permission is checked again immediately before claim");

    fake = new Fake();
    fake.beforeClaim = new Snapshot(READER, SOURCE, MOUNTED.volumes(), true);
    require(
        run(fake, new ReentrantLock(), () -> false, 0) == State.CHANGED
            && fake.calls.equals(List.of("open", "close")),
        "Selected destination cannot change");

    fake = new Fake();
    fake.beforeClaim =
        new Snapshot(
            new Reader(READER.name(), 15, 8644, 45152, 0), TARGET, MOUNTED.volumes(), true);
    require(
        run(fake, new ReentrantLock(), () -> false, 0) == State.CHANGED
            && fake.calls.equals(List.of("open", "close")),
        "A replacement reader with an identical model cannot be claimed");

    fake = new Fake();
    fake.shouldClaim = false;
    require(
        run(fake, new ReentrantLock(), () -> false, 0) == State.CANCELLED
            && fake.calls.equals(List.of("open", "close")),
        "An invalidated foreground request cannot claim an already opened connection");

    for (String failure : List.of("claim", "claim_false", "release", "release_false", "close")) {
      fake = new Fake();
      fake.failure = failure;
      require(
          run(fake, new ReentrantLock(), () -> false, 0) == State.FAILED
              && fake.calls.equals(List.of("open", "claim", "release", "close")),
          "Always release and close when claim was attempted: " + failure);
    }
    fake = new Fake();
    fake.failure = "open";
    require(
        run(fake, new ReentrantLock(), () -> false, 0) == State.FAILED
            && fake.calls.equals(List.of("open")),
        "Open failure leaves no USB handle");

    fake = new Fake();
    AtomicBoolean cancel = fake.cancel;
    fake.failure = "cancel_at_claim";
    require(
        run(fake, new ReentrantLock(), cancel::get, 0) == State.CANCELLED
            && fake.calls.equals(List.of("open", "claim", "release", "close", "waiting")),
        "Lifecycle cancellation during claim still releases and closes");

    fake = new Fake();
    fake.restored = EJECTED;
    require(
        run(fake, new ReentrantLock(), () -> false, 0) == State.TIMEOUT,
        "Claim success alone is never ready");

    fake = new Fake();
    fake.snapshotOnSourceDetach = null;
    require(
        run(fake, new ReentrantLock(), () -> false, 0) == State.TIMEOUT
            && !fake.calls.contains("source"),
        "An unchanged mounted snapshot without a new cycle is not recovery");

    fake = new Fake();
    fake.snapshotOnSourceDetach = MOUNTED;
    require(
        run(fake, new ReentrantLock(), () -> false, 2) == State.TIMEOUT
            && !fake.calls.contains("source"),
        "A late named detach with the source continuously mounted is not remount evidence");

    fake = new Fake();
    fake.snapshotOnSourceDetach = null;
    fake.postRelease.add(TARGET_ONLY);
    require(
        run(fake, new ReentrantLock(), () -> false, 2) == State.READY
            && fake.calls.contains("source"),
        "A trusted target-only snapshot then same source return proves disappearance");

    fake = new Fake();
    fake.snapshotOnSourceDetach = null;
    fake.postRelease.add(new Snapshot(READER, TARGET, List.of(), true));
    require(
        run(fake, new ReentrantLock(), () -> false, 2) == State.TIMEOUT,
        "A failed or empty inventory is not a trustworthy source disappearance");

    fake = new Fake();
    fake.grant = false;
    require(
        run(fake, new ReentrantLock(), () -> false, 0) == State.SOURCE_REQUIRED,
        "Unreachable or ungranted source requests selection");
    fake = new Fake();
    fake.snapshotOnSourceDetach = null;
    fake.expectedSource = "2345-abcd";
    fake.restored =
        new Snapshot(
            READER,
            TARGET,
            List.of(new Volume(TARGET, "mounted"), new Volume(fake.expectedSource, "mounted")),
            true);
    require(
        run(fake, new ReentrantLock(), () -> false, 0) == State.READY
            && fake.calls.contains("source"),
        "A changed source can be ready only after checking the current registration");

    fake = new Fake();
    Snapshot pending = new Snapshot(READER, TARGET, List.of(), true);
    fake.postRelease.add(pending);
    fake.postRelease.add(
        new Snapshot(
            READER,
            TARGET,
            List.of(new Volume(TARGET, "mounted"), new Volume(null, "unmounted")),
            true));
    require(
        run(fake, new ReentrantLock(), () -> false, 5) == State.READY,
        "Missing and partial inventories after release are retried while the known connection"
            + " remains");
    fake = new Fake();
    fake.restored = pending;
    require(
        run(fake, new ReentrantLock(), () -> false, 0) == State.TIMEOUT,
        "A persistently unavailable inventory cannot become ready before timeout");
    fake = new Fake();
    fake.restored = new Snapshot(READER, SOURCE, List.of(), true);
    require(
        run(fake, new ReentrantLock(), () -> false, 0) == State.CHANGED,
        "A changed selected destination fails even while inventory is pending");

    var busy = new ReentrantLock();
    var acquired = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    Thread other =
        new Thread(
            () -> {
              busy.lock();
              try {
                acquired.countDown();
                release.await();
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
              } finally {
                busy.unlock();
              }
            });
    other.start();
    acquired.await();
    try {
      fake = new Fake();
      require(
          run(fake, busy, () -> false, 0) == State.BUSY && fake.calls.isEmpty(),
          "No USB or MediaStore work while an import or move owns the gate");
    } finally {
      release.countDown();
      other.join();
    }
  }

  private static void transitionalInventoryKeepsPermission() throws Exception {
    var primary = new SdUsbReprobe.VisibleVolume(null, "mounted", true, true, false);
    var target = new SdUsbReprobe.VisibleVolume(TARGET, "mounted", false, false, true);
    var unidentified = new SdUsbReprobe.VisibleVolume(null, "unmounted", false, false, true);
    var transitionalVolumes = List.of(primary, target, unidentified);
    Snapshot transitional = Snapshot.fromVisibleVolumes(READER, TARGET, transitionalVolumes, true);
    require(
        transitional.admission() == State.UNSUPPORTED
            && transitional.permitted()
            && !transitional.sourceUnavailable(SOURCE),
        "A transitional null UUID neither admits a claim nor invents permission loss or source"
            + " removal");

    String remountedSource = "7400-d209";
    var source = new SdUsbReprobe.VisibleVolume(remountedSource, "mounted", false, false, true);
    var ready = new Fake();
    ready.snapshotOnSourceDetach = null;
    ready.expectedSource = remountedSource;
    ready.postRelease.add(transitional);
    ready.restored =
        Snapshot.fromVisibleVolumes(READER, TARGET, List.of(primary, target, source), true);
    require(
        run(ready, new ReentrantLock(), () -> false, 2) == State.READY
            && ready.calls.equals(
                List.of("open", "claim", "release", "close", "waiting", "source", "restored")),
        "The same reader can finish restoration after Android assigns the source UUID");

    var denied = new Fake();
    denied.postRelease.add(Snapshot.fromVisibleVolumes(READER, TARGET, transitionalVolumes, false));
    require(
        run(denied, new ReentrantLock(), () -> false, 2) == State.DENIED
            && denied.calls.equals(List.of("open", "claim", "release", "close", "waiting")),
        "Actual loss of USB permission still ends the attempt during transitional discovery");
  }

  private static void mountCycleAttribution() throws Exception {
    var cycle = new SdUsbReprobe.MountCycle(MOUNTED);
    String different = "ABCD-1234";
    Snapshot newSource =
        new Snapshot(
            READER,
            TARGET,
            List.of(new Volume(TARGET, "mounted"), new Volume(different, "mounted")),
            true);
    require(cycle.suppresses(different, newSource), "Own mount during the handoff is suppressed");
    cycle.finish(newSource);
    require(
        cycle.suppresses(different, newSource) && cycle.suppresses(different, newSource),
        "Even a late or repeated broadcast for the restored cycle cannot start auto-import");
    require(
        !cycle.expired(newSource, true, different),
        "A queued detach cannot clear attribution while Android still reports the source mounted");
    require(
        !cycle.suppresses(SOURCE, MOUNTED),
        "A genuinely different currently mounted source preserves automatic import");
    require(
        cycle.expired(TARGET_ONLY, true, different),
        "Recognized removal of the restored source ends attribution");
    require(
        !cycle.expired(TARGET_ONLY, false, null),
        "Ordinary polling is not an anonymous detach notification");
    require(
        !cycle.expired(new Snapshot(READER, TARGET, List.of(), true), true, null),
        "An anonymous detach needs a trustworthy inventory");
    require(
        cycle.expired(TARGET_ONLY, true, null),
        "After verified restoration, an anonymous detach and target-only inventory allow"
            + " reinsertion");
    require(
        cycle.expired(new Snapshot(null, null, List.of(), false), false, null),
        "A different connection ends attribution");

    var cancelled = new Fake();
    cancelled.failure = "cancel_while_waiting";
    require(
        run(cancelled, new ReentrantLock(), cancelled.cancel::get, 0) == State.CANCELLED
            && cancelled.calls.equals(List.of("open", "claim", "release", "close", "waiting")),
        "Foreground cancellation during remount reconciliation follows a clean USB handoff");
    cycle = new SdUsbReprobe.MountCycle(MOUNTED);
    cycle.finish(null);
    require(
        !cycle.expired(TARGET_ONLY, true, SOURCE) && cycle.suppresses(SOURCE, MOUNTED),
        "When cancellation leaves restoration unverified, own delayed unmount and remount are"
            + " suppressed");
    require(
        !cycle.expired(TARGET_ONLY, true, null) && cycle.suppresses(different, newSource),
        "A timeout or uncertain claim with no verified restoration also preserves attribution");
    require(
        !cycle.suppresses(
            SOURCE,
            new Snapshot(
                new Reader(READER.name(), 15, 8644, 45152, 0), TARGET, MOUNTED.volumes(), true)),
        "Unverified attribution cannot suppress another reader/target connection");
  }

  private static void stagedMountCycleExpiresAfterAmbiguousDetach() {
    var now = new AtomicLong();
    var initial = new Snapshot(READER, TARGET, List.of(new Volume(SOURCE, "mounted")), true);
    var cycle = new SdUsbReprobe.MountCycle(initial, SOURCE, now::get, 14_000);
    cycle.finishStaged(MOUNTED, 2_000);
    var connectionOnly = Snapshot.connectionOnly(READER, TARGET);
    now.set(1_999);
    require(
        !cycle.expired(connectionOnly, true, SOURCE) && cycle.suppresses(SOURCE, MOUNTED),
        "An ambiguous detach during the brief grace can still be part of the staged handoff");
    now.set(90_000);
    require(
        cycle.expired(connectionOnly, true, SOURCE),
        "An ambiguous detach cannot keep staged attribution after its grace");
    require(
        cycle.expired(MOUNTED, false, null) && !cycle.suppresses(SOURCE, MOUNTED),
        "The genuine same-reader reinsertion must be eligible for automatic import");
  }

  private static void unavailableObservation() {
    Snapshot usbUnavailable =
        Snapshot.observe(
            () -> {
              throw new IllegalStateException("USB enumeration failed");
            },
            Snapshot.unobserved(TARGET));
    Snapshot permissionUnavailable =
        Snapshot.observe(
            () -> {
              throw new SecurityException("USB permission query failed");
            },
            Snapshot.connectionOnly(READER, TARGET));
    Snapshot storageUnavailable =
        Snapshot.observe(
            () -> {
              throw new IllegalStateException("Storage inventory failed");
            },
            Snapshot.connectionOnly(READER, TARGET));
    Snapshot knownUnsupportedLayout = new Snapshot(READER, TARGET, List.of(), false);
    require(
        knownUnsupportedLayout.admission() == State.UNSUPPORTED
            && MOUNTED.sameConnection(knownUnsupportedLayout),
        "Successfully enumerated unsupported layout retains the connection and ordinary routing");
    var waiting = new SdUsbReprobe.MountCycle(MOUNTED);
    var restored = new SdUsbReprobe.MountCycle(MOUNTED);
    restored.finish(MOUNTED);
    for (Snapshot failure : List.of(usbUnavailable, permissionUnavailable, storageUnavailable)) {
      require(
          failure.admission() == State.UNAVAILABLE && !MOUNTED.sameAdmission(failure),
          "An unknown observation cannot authorize a claim");
      require(
          !waiting.expired(failure, true, SOURCE) && waiting.suppresses(SOURCE, failure),
          "A failed observation cannot expire pending attribution or let an own mount through");
      require(
          !restored.expired(failure, true, null) && restored.suppresses("2233-4455", failure),
          "A failed observation cannot attest an independent source or detach after restoration");
    }
    require(
        waiting.suppresses(SOURCE, MOUNTED) && restored.suppresses(SOURCE, MOUNTED),
        "A later reliable observation of the same cycle keeps delayed mounts suppressed");
    require(
        waiting.expired(new Snapshot(null, TARGET, List.of(), false), false, null),
        "A successfully queried empty USB inventory confirms the reader went away");
    require(
        waiting.expired(Snapshot.unobserved(SOURCE), false, null)
            && !waiting.matchesDestination(SOURCE),
        "A confirmed destination change retires attribution even if the USB query fails");
    var newReader = new Reader(READER.name(), 15, 8644, 45152, 0);
    require(
        waiting.expired(Snapshot.connectionOnly(newReader, TARGET), false, null),
        "A known replacement reader retires attribution despite an unavailable permission query");
  }

  private static void phoneCompatibility() {
    String android16 =
        "Xiaomi/dada_global/dada:16/BP2A.250605.031.A3/OS3.0.304.0.WOCMIXM:user/release-keys";
    String android17 =
        "Xiaomi/dada_global/dada:17/CP2A.260605.016/OS4.0.1.0.XOCMIXM:user/release-keys";
    require(
        SdUsbReprobe.supportedPhone("dada", 36, android16)
            && SdUsbReprobe.supportsForegroundRefresh("dada", 36, android16),
        "The existing Android 16 build remains eligible for both refresh paths");
    require(
        SdUsbReprobe.supportsForegroundRefresh("dada", 37, android17)
            && SdUsbReprobe.supportsAndroid17Refresh("dada", 37, android17)
            && !SdUsbReprobe.supportsAndroid17Refresh("dada", 36, android16)
            && !SdUsbReprobe.supportedPhone("dada", 37, android17),
        "The exact Android 17 build allows foreground and automatic source refresh, with staged"
            + " destination refresh limited to Android 16");
    require(
        !SdUsbReprobe.supportedPhone("other", 36, android16)
            && !SdUsbReprobe.supportedPhone("dada", 35, android16)
            && !SdUsbReprobe.supportedPhone("dada", 36, android16.replace("304", "305")),
        "A different phone, Android version or release is rejected for background destination"
            + " refresh");
    require(
        !SdUsbReprobe.supportsForegroundRefresh("other", 37, android17)
            && !SdUsbReprobe.supportsForegroundRefresh("dada", 36, android17)
            && !SdUsbReprobe.supportsForegroundRefresh("dada", 37, android16)
            && !SdUsbReprobe.supportsForegroundRefresh(
                "dada", 37, android17.replace("4.0.1.0", "4.0.2.0")),
        "Foreground refresh requires the exact device, SDK and firmware together");
    require(
        !SdUsbReprobe.supportsAndroid17Refresh("other", 37, android17)
            && !SdUsbReprobe.supportsAndroid17Refresh("dada", 36, android17)
            && !SdUsbReprobe.supportsAndroid17Refresh("dada", 37, android16)
            && !SdUsbReprobe.supportsAndroid17Refresh(
                "dada", 37, android17.replace("4.0.1.0", "4.0.2.0")),
        "Automatic source refresh requires the exact Android 17 device, SDK and firmware");
  }

  private static void automaticMountCycleAttribution() {
    var cycle = new SdUsbReprobe.AutomaticMountCycle(MOUNTED, SOURCE);
    String newTarget = "9234-5678";
    var changedDestination =
        new Snapshot(
            READER,
            newTarget,
            List.of(new Volume(newTarget, "mounted"), new Volume(SOURCE, "mounted")),
            true);
    require(cycle.echoActive(10_000), "An in-flight claim keeps its mount echo suppressed");
    cycle.finish(10_000, false);
    require(
        cycle.echoActive(11_999) && cycle.blocksClaim(changedDestination, SOURCE, 11_999),
        "Changing the destination keeps the old mount echo suppressed");
    require(
        !cycle.echoActive(12_000) && !cycle.blocksClaim(changedDestination, SOURCE, 12_000),
        "Ordinary mount events and a genuinely different destination are allowed after grace");
    require(
        cycle.blocksClaim(MOUNTED, SOURCE, 12_000),
        "A delayed mount cannot authorize a new claim on the same failed source");
    var replacement = new Reader(READER.name(), 99, 8644, 45152, 0);
    var newConnection = new Snapshot(replacement, TARGET, MOUNTED.volumes(), true);
    require(
        !cycle.blocksClaim(newConnection, SOURCE, 11_999),
        "A verified replacement reader starts a distinct episode");
    require(
        !cycle.observeLoss(TARGET_ONLY, 12_001), "Loss without a stable mount remains ambiguous");
    cycle.observeMounted(MOUNTED, 13_000);
    require(!cycle.observeLoss(TARGET_ONLY, 14_999), "A short transient is not a new episode");
    cycle.observeMounted(MOUNTED, 15_000);
    require(cycle.observeLoss(TARGET_ONLY, 17_000), "A later removal after a stable mount is new");

    var successful = new SdUsbReprobe.AutomaticMountCycle(MOUNTED, SOURCE);
    successful.finish(10_000, true);
    require(
        successful.echoActive(20_000) && successful.blocksClaim(changedDestination, SOURCE, 20_000),
        "A late notification after verified recovery stays suppressed across destination changes");
    require(
        !successful.blocksClaim(MOUNTED, "2345-6789", 20_000),
        "Verified recovery does not block a different source on the reader");
    require(
        !successful.observeLoss(changedDestination, 20_000),
        "Changing the selected destination cannot prove a physical source loss");
    require(
        successful.observeLoss(TARGET_ONLY, 20_001),
        "A later verified source loss ends successful attribution and permits a new episode");
  }

  private static void automaticMountLossDuringGrace() {
    var attempt = new SdUsbReprobe.AutomaticMountCycle(MOUNTED, SOURCE);
    require(
        attempt.scheduleGraceLossCheck(TARGET_ONLY, 9_000) < 0,
        "A still-running claim cannot schedule a grace check");
    attempt.finish(10_000, true);
    require(
        attempt.scheduleGraceLossCheck(MOUNTED, 10_500) < 0,
        "A detach notification while the source is mounted cannot schedule a check");
    require(
        attempt.scheduleGraceLossCheck(TARGET_ONLY, 10_500) == 12_000
            && attempt.scheduleGraceLossCheck(TARGET_ONLY, 10_600) < 0,
        "Verified source loss schedules one check at the end of grace");
    require(
        !attempt.confirmGraceLoss(TARGET_ONLY, 11_999),
        "Absence still within grace cannot expire the attribution");
    require(
        !attempt.confirmGraceLoss(MOUNTED, 12_000),
        "Removal and remount entirely within grace leave attribution intact");
    require(
        attempt.confirmGraceLoss(TARGET_ONLY, 12_000),
        "Source still absent at the end of grace allows a new episode");

    var failed = new SdUsbReprobe.AutomaticMountCycle(MOUNTED, SOURCE);
    failed.finish(10_000, false);
    require(
        failed.scheduleGraceLossCheck(TARGET_ONLY, 10_500) < 0
            && !failed.confirmGraceLoss(TARGET_ONLY, 12_000),
        "A failed claim cannot use a grace check to authorize a repeat claim");
  }

  private static void topology() {
    var primary = new SdUsbReprobe.VisibleVolume(null, "mounted", true, true, false);
    var target = new SdUsbReprobe.VisibleVolume(TARGET, "mounted", false, false, true);
    var source = new SdUsbReprobe.VisibleVolume(SOURCE, "mounted", false, false, true);
    require(
        SdUsbReprobe.portableLayout(List.of(primary, target, source)).size() == 2,
        "One internal primary and two identifiable portable volumes");
    require(
        SdUsbReprobe.portableLayout(List.of(primary, target)).size() == 1,
        "The source may not yet be visible on the tested hardware");
    for (var refused :
        List.of(
            new SdUsbReprobe.VisibleVolume("2233-4455", "mounted", false, true, false),
            new SdUsbReprobe.VisibleVolume(null, "mounted", false, false, true),
            new SdUsbReprobe.VisibleVolume("2233-4455", "mounted", false, false, false),
            primary,
            target)) {
      require(
          SdUsbReprobe.portableLayout(List.of(primary, target, refused)) == null,
          "Unexpected layout cannot authorize a handoff");
    }
    require(
        SdUsbReprobe.portableLayout(List.of(target, source)) == null,
        "Missing internal primary is uncertain");
    var extra = new SdUsbReprobe.VisibleVolume("2233-4455", "mounted", false, false, true);
    require(
        SdUsbReprobe.portableLayout(List.of(primary, target, source, extra)) == null,
        "An extra portable volume is not an allowed topology");
  }

  private static State run(Fake fake, ReentrantLock gate, BooleanSupplier cancelled, long timeout)
      throws InterruptedException {
    return SdUsbReprobe.run(
        MOUNTED,
        fake,
        gate,
        cancelled,
        new AtomicLong()::getAndIncrement,
        timeout,
        new SdUsbReprobe.Observer() {
          @Override
          public boolean startingClaim() {
            return fake.shouldClaim;
          }

          @Override
          public void waiting() {
            fake.calls.add("waiting");
            if (fake.failure.equals("cancel_while_waiting")) fake.cancel.set(true);
          }

          @Override
          public Snapshot snapshotOnSourceDetach() {
            return fake.snapshotOnSourceDetach;
          }

          @Override
          public long detachGeneration() {
            return 0;
          }

          @Override
          public void restored(Snapshot current, long generation) {
            fake.calls.add("restored");
          }
        });
  }

  private static final class Fake implements SdUsbReprobe.Platform, SdUsbReprobe.Session {
    final List<String> calls = new ArrayList<>();
    final ArrayDeque<Snapshot> postRelease = new ArrayDeque<>();
    final AtomicBoolean cancel = new AtomicBoolean();
    Snapshot beforeClaim = MOUNTED;
    Snapshot restored = MOUNTED;
    boolean grant = true;
    boolean shouldClaim = true;
    Snapshot snapshotOnSourceDetach = TARGET_ONLY;
    String expectedSource = SOURCE;
    String failure = "";

    @Override
    public Snapshot snapshot() {
      if (calls.contains("close")) return postRelease.isEmpty() ? restored : postRelease.remove();
      return calls.contains("open") ? beforeClaim : MOUNTED;
    }

    @Override
    public SdUsbReprobe.Session open(Reader reader) {
      calls.add("open");
      return failure.equals("open") ? null : this;
    }

    @Override
    public boolean destinationWritable(String destination) {
      return restored.volumes().stream()
          .anyMatch(volume -> TARGET.equals(volume.uuid()) && "mounted".equals(volume.state()));
    }

    @Override
    public boolean sourceReachable(String source, String destination, BooleanSupplier stopped) {
      require(
          expectedSource.equals(source) && TARGET.equals(destination),
          "Check the current distinct source UUID");
      calls.add("source");
      return grant;
    }

    @Override
    public boolean claim() {
      calls.add("claim");
      if (failure.equals("claim")) throw new IllegalStateException();
      if (failure.equals("cancel_at_claim")) cancel.set(true);
      return !failure.equals("claim_false");
    }

    @Override
    public boolean release() {
      calls.add("release");
      if (failure.equals("release")) throw new IllegalStateException();
      return !failure.equals("release_false");
    }

    @Override
    public void close() {
      calls.add("close");
      if (failure.equals("close")) throw new IllegalStateException();
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }
}
