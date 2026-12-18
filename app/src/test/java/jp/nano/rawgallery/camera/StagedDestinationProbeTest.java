package jp.nano.rawgallery.camera;

import static jp.nano.rawgallery.StagedTransferState.DestinationState.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import jp.nano.rawgallery.PhotoStorage;
import org.junit.jupiter.api.Test;

class StagedDestinationProbeTest {
  private static final String TARGET = "aa00-bb11";
  private static final String SOURCE = "cc22-dd33";
  private static final String WRONG = "ee44-ff55";
  private static final SdUsbReprobe.Reader READER =
      new SdUsbReprobe.Reader("reader1", 1, SdUsbReprobe.VENDOR, SdUsbReprobe.PRODUCT, 0);
  private static final SdUsbReprobe.VisibleVolume PRIMARY =
      new SdUsbReprobe.VisibleVolume(null, "mounted", true, true, false);

  @Test
  void alreadyWritableNeedsNeitherReaderPermissionNorForce() {
    var platform = new FakePlatform();
    platform.permitted = false;
    platform.writable = true;
    platform.reader = null;
    platform.visible = List.of(PRIMARY, removable(TARGET, "mounted"));
    try (var probe = platform.probe()) {
      var result = probe.find(TARGET.toUpperCase(java.util.Locale.ROOT), SOURCE, () -> false);
      assertEquals(READY, result.state());
      assertTrue(probe.proofCurrent(result));
      assertTrue(probe.stillWritable(result));
      assertEquals(0, platform.clock);
      assertEquals(List.of(), platform.usbCalls);
    }
    assertFalse(platform.active);
  }

  @Test
  void waitsPassivelyForMountedDestinationToBecomeIndexedAndWritable() {
    var platform = new FakePlatform();
    platform.visible = List.of(PRIMARY, removable(TARGET, "mounted"));
    platform.indexedVolumes =
        () ->
            platform.clock >= 200
                ? Set.of(PhotoStorage.PRIMARY, TARGET)
                : Set.of(PhotoStorage.PRIMARY);
    platform.onSleep = () -> platform.writable = platform.clock >= 400;
    try (var probe = platform.probe()) {
      var result = probe.find(TARGET, SOURCE, () -> false);
      assertEquals(READY, result.state());
      assertTrue(probe.stillWritable(result));
      assertEquals(400, platform.clock);
      assertEquals(List.of(), platform.usbCalls);
    }
  }

  @Test
  void waitsForCheckingDestinationAndRequiresFreshProofAfterMountEvents() {
    var platform = new FakePlatform();
    platform.visible = List.of(PRIMARY, removable(TARGET, "checking"));
    platform.indexedVolumes =
        () ->
            platform.clock >= 2_000
                ? Set.of(PhotoStorage.PRIMARY, TARGET)
                : Set.of(PhotoStorage.PRIMARY);
    platform.onSleep =
        () -> {
          if (platform.clock == 1_600) platform.mountTarget();
          if (platform.clock == 1_800) platform.mediaGeneration++;
        };
    try (var probe = platform.probe()) {
      var result = probe.find(TARGET, SOURCE, () -> false);
      assertEquals(READY, result.state());
      assertTrue(probe.stillWritable(result));
      assertEquals(2_000, platform.clock);
      assertEquals(List.of(), platform.usbCalls);
    }
  }

  @Test
  void passiveWaitUsesBoundedMountWindowWithoutOpeningReader() {
    var platform = new FakePlatform();
    platform.visible = List.of(PRIMARY, removable(TARGET, "mounted"));
    try (var probe = platform.probe()) {
      assertEquals(WAITING, probe.find(TARGET, SOURCE, () -> false).state());
      assertEquals(12_000, platform.clock);
      assertEquals(List.of(), platform.usbCalls);
    }
  }

  @Test
  void passiveWaitCannotAuthorizeChangedConnectionOrCancellation() {
    var changed = new FakePlatform();
    changed.visible = List.of(PRIMARY, removable(TARGET, "mounted"));
    changed.onSleep =
        () -> {
          changed.mountTarget();
          changed.usbGeneration++;
        };
    try (var probe = changed.probe()) {
      assertEquals(RETRYABLE, probe.find(TARGET, SOURCE, () -> false).state());
      assertEquals(200, changed.clock);
      assertEquals(List.of(), changed.usbCalls);
    }

    var cancelled = new AtomicBoolean();
    var interrupted = new FakePlatform();
    interrupted.visible = List.of(PRIMARY, removable(TARGET, "mounted"));
    interrupted.onSleep = () -> cancelled.set(true);
    try (var probe = interrupted.probe()) {
      assertEquals(CANCELLED, probe.find(TARGET, SOURCE, cancelled::get).state());
      assertEquals(200, interrupted.clock);
      assertEquals(List.of(), interrupted.usbCalls);
    }
  }

  @Test
  void passiveWaitYieldsWhenForegroundTakesPreparationPriority() {
    var platform = new FakePlatform();
    platform.visible = List.of(PRIMARY, removable(TARGET, "mounted"));
    var foreground = new AtomicReference<CameraImportGate.Reservation>();
    platform.onSleep = () -> foreground.set(CameraImportGate.tryReservePreparation());
    try (var background = CameraImportGate.tryReserveBackgroundPreparation();
        var probe = platform.probe()) {
      assertNotNull(background);
      assertEquals(CANCELLED, probe.find(TARGET, SOURCE, background, () -> false).state());
      assertNotNull(foreground.get());
      assertTrue(background.shouldYield());
      assertEquals(200, platform.clock);
      assertEquals(List.of(), platform.usbCalls);
    } finally {
      if (foreground.get() != null) foreground.get().close();
    }
  }

  @Test
  void passiveWaitStopsWhenDestinationDisappearsWithoutOpeningReader() {
    var platform = new FakePlatform();
    platform.visible = List.of(PRIMARY, removable(TARGET, "checking"));
    platform.onSleep = () -> platform.visible = List.of(PRIMARY);
    try (var probe = platform.probe()) {
      assertEquals(WAITING, probe.find(TARGET, SOURCE, () -> false).state());
      assertEquals(200, platform.clock);
      assertEquals(List.of(), platform.usbCalls);
    }
  }

  @Test
  void passiveWaitRetriesAnUnavailableSnapshot() {
    for (int unavailableSample : List.of(2, 3)) {
      var platform = new FakePlatform();
      platform.visible = List.of(PRIMARY, removable(TARGET, "mounted"));
      platform.onSleep = () -> platform.writable = true;
      platform.unavailableSnapshot = unavailableSample;
      try (var probe = platform.probe()) {
        var result = probe.find(TARGET, SOURCE, () -> false);
        assertEquals(READY, result.state());
        assertTrue(probe.stillWritable(result));
        assertEquals(400, platform.clock);
        assertEquals(List.of(), platform.usbCalls);
      }
    }
  }

  @Test
  void passiveWaitRetriesWithTwoFreshSnapshotsAfterMediaGenerationChanges() {
    var platform = new FakePlatform();
    platform.visible = List.of(PRIMARY, removable(TARGET, "mounted"));
    platform.onSleep = () -> platform.writable = true;
    platform.onSnapshot =
        () -> {
          if (platform.snapshotCount == 3) platform.mediaGeneration++;
        };
    try (var probe = platform.probe()) {
      var result = probe.find(TARGET, SOURCE, () -> false);
      assertEquals(READY, result.state());
      assertEquals(5, platform.snapshotCount);
      assertTrue(probe.stillWritable(result));
      assertEquals(400, platform.clock);
      assertEquals(List.of(), platform.usbCalls);
    }
  }

  @Test
  void passiveWaitExpiresWithoutProofIfMediaGenerationNeverStabilizes() {
    var platform = new FakePlatform();
    platform.visible = List.of(PRIMARY, removable(TARGET, "mounted"));
    platform.onSleep = () -> platform.writable = true;
    platform.onSnapshot = () -> platform.mediaGeneration++;
    try (var probe = platform.probe()) {
      var result = probe.find(TARGET, SOURCE, () -> false);
      assertEquals(WAITING, result.state());
      assertFalse(probe.proofCurrent(result));
      assertEquals(12_000, platform.clock);
      assertEquals(List.of(), platform.usbCalls);
    }
  }

  @Test
  void passiveWaitAbortsIfUsbChangesDuringProof() {
    var platform = new FakePlatform();
    platform.visible = List.of(PRIMARY, removable(TARGET, "mounted"));
    platform.onSleep = () -> platform.writable = true;
    platform.onSnapshot =
        () -> {
          if (platform.snapshotCount == 3) platform.usbGeneration++;
        };
    try (var probe = platform.probe()) {
      var result = probe.find(TARGET, SOURCE, () -> false);
      assertEquals(RETRYABLE, result.state());
      assertFalse(probe.proofCurrent(result));
      assertEquals(200, platform.clock);
      assertEquals(List.of(), platform.usbCalls);
    }
  }

  @Test
  void passiveWaitStopsIfDestinationDisappearsDuringProof() {
    var platform = new FakePlatform();
    platform.visible = List.of(PRIMARY, removable(TARGET, "mounted"));
    platform.onSleep = () -> platform.writable = true;
    platform.onSnapshot =
        () -> {
          if (platform.snapshotCount == 3) platform.visible = List.of(PRIMARY);
        };
    try (var probe = platform.probe()) {
      var result = probe.find(TARGET, SOURCE, () -> false);
      assertEquals(WAITING, result.state());
      assertFalse(probe.proofCurrent(result));
      assertEquals(200, platform.clock);
      assertEquals(List.of(), platform.usbCalls);
    }
  }

  @Test
  void unavailableInitialSnapshotCannotEstablishPassiveWait() {
    var platform = new FakePlatform();
    platform.unavailableSnapshot = 1;
    try (var probe = platform.probe()) {
      assertEquals(RETRYABLE, probe.find(TARGET, SOURCE, () -> false).state());
      assertEquals(0, platform.clock);
      assertEquals(List.of(), platform.usbCalls);
    }
  }

  @Test
  void passiveWaitDoesNotDelayAbsentReadOnlyOrWrongCardResults() {
    var platform = new FakePlatform();
    platform.reader = null;
    try (var probe = platform.probe()) {
      assertEquals(WAITING, probe.find(TARGET, SOURCE, () -> false).state());
      platform.visible = List.of(PRIMARY, removable(TARGET, "mounted_ro"));
      assertEquals(WAITING, probe.find(TARGET, SOURCE, () -> false).state());
      platform.visible =
          List.of(PRIMARY, removable(TARGET, "mounted"), removable(WRONG, "mounted"));
      assertEquals(WRONG_DEVICE, probe.find(TARGET, SOURCE, () -> false).state());
      assertEquals(0, platform.clock);
      assertEquals(List.of(), platform.usbCalls);
    }
  }

  @Test
  void missingDestinationIsRemountedWithNoSourceCard() {
    var platform = new FakePlatform();
    platform.onSleep = () -> platform.mountTarget();
    try (var probe = platform.probe()) {
      var result = probe.find(TARGET, SOURCE, () -> false);
      assertEquals(READY, result.state());
      assertTrue(probe.stillWritable(result));
      assertEquals(List.of("open", "claim", "release", "close"), platform.usbCalls);
      assertEquals(200, platform.clock);
    }
  }

  @Test
  void knownSourceCanRemainMountedWhileTargetIsMissing() {
    var platform = new FakePlatform();
    platform.visible = List.of(PRIMARY, removable(SOURCE, "mounted_ro"));
    platform.onSleep = () -> platform.mountTarget(removable(SOURCE, "mounted_ro"));
    try (var probe = platform.probe()) {
      assertEquals(READY, probe.find(TARGET, SOURCE, () -> false).state());
      assertEquals(List.of("open", "claim", "release", "close"), platform.usbCalls);
    }
  }

  @Test
  void malformedPortableInventoryNeverAuthorizesClaim() {
    for (List<SdUsbReprobe.VisibleVolume> inventory :
        List.of(
            List.<SdUsbReprobe.VisibleVolume>of(),
            List.of(removable(TARGET, "unmounted")),
            List.of(PRIMARY, removable(null, "unmounted")),
            List.of(PRIMARY, removable(SOURCE, "mounted"), removable(SOURCE, "mounted")),
            List.of(PRIMARY, removable(WRONG, "unmounted")))) {
      var platform = new FakePlatform();
      platform.visible = inventory;
      try (var probe = platform.probe()) {
        assertEquals(
            WAITING, probe.find(TARGET, SOURCE, () -> false).state(), inventory.toString());
        assertEquals(List.of(), platform.usbCalls);
      }
    }
  }

  @Test
  void inconsistentIndexedVolumesCannotAuthorizeOpeningReader() {
    for (Set<String> inconsistent :
        List.of(
            Set.<String>of(),
            Set.of(TARGET),
            Set.of(PhotoStorage.PRIMARY, TARGET),
            Set.of(PhotoStorage.PRIMARY, WRONG))) {
      var initial = new FakePlatform();
      initial.indexedVolumes = () -> inconsistent;
      try (var probe = initial.probe()) {
        assertEquals(WAITING, probe.find(TARGET, SOURCE, () -> false).state());
        assertEquals(List.of(), initial.usbCalls);
      }
      var preOpen = new FakePlatform();
      preOpen.onSnapshot =
          () -> {
            if (preOpen.snapshotCount == 2) preOpen.indexedVolumes = () -> inconsistent;
          };
      try (var probe = preOpen.probe()) {
        assertEquals(RETRYABLE, probe.find(TARGET, SOURCE, () -> false).state());
        assertEquals(List.of(), preOpen.usbCalls);
      }
    }

    var unindexedSource = new FakePlatform();
    unindexedSource.visible = List.of(PRIMARY, removable(SOURCE, "mounted_ro"));
    unindexedSource.indexedVolumes = () -> Set.of(PhotoStorage.PRIMARY);
    try (var probe = unindexedSource.probe()) {
      assertEquals(WAITING, probe.find(TARGET, SOURCE, () -> false).state());
      assertEquals(List.of(), unindexedSource.usbCalls);
    }

    var staleTarget = new FakePlatform();
    staleTarget.visible = List.of(PRIMARY, removable(TARGET, "unmounted"));
    staleTarget.indexedVolumes = () -> Set.of(PhotoStorage.PRIMARY, TARGET);
    try (var probe = staleTarget.probe()) {
      assertEquals(WAITING, probe.find(TARGET, SOURCE, () -> false).state());
      assertEquals(List.of(), staleTarget.usbCalls);
    }
  }

  @Test
  void unavailableIndexedInventoryNeverOpensReader() {
    for (int failedSample : List.of(1, 2)) {
      var unavailable = new FakePlatform();
      unavailable.onSnapshot =
          () -> {
            if (unavailable.snapshotCount == failedSample) {
              unavailable.indexedVolumes =
                  () -> {
                    throw new IllegalStateException("index unavailable");
                  };
            }
          };
      try (var probe = unavailable.probe()) {
        assertEquals(RETRYABLE, probe.find(TARGET, SOURCE, () -> false).state());
        assertEquals(List.of(), unavailable.usbCalls);
      }
    }
  }

  @Test
  void lastPreClaimSnapshotRefusesChangedOrUnavailableIndexAndClosesUnclaimedSession() {
    List<Supplier<Set<String>>> changed =
        List.of(
            () -> Set.of(PhotoStorage.PRIMARY, TARGET),
            () -> Set.of(PhotoStorage.PRIMARY, WRONG),
            () -> Set.of(),
            () -> {
              throw new IllegalStateException("index unavailable");
            });
    for (var indexed : changed) {
      var platform = new FakePlatform();
      platform.onOpen = () -> platform.indexedVolumes = indexed;
      try (var probe = platform.probe()) {
        assertEquals(RETRYABLE, probe.find(TARGET, SOURCE, () -> false).state());
        assertEquals(List.of("open", "close"), platform.usbCalls);
        assertNull(platform.cycle, "No attribution cycle was armed without full evidence");
      }
    }
  }

  @Test
  void missingPermissionAndWrongCardHaveTheirOwnWaitingOutcomes() {
    var platform = new FakePlatform();
    platform.permitted = false;
    try (var probe = platform.probe()) {
      assertEquals(PERMISSION_NEEDED, probe.find(TARGET, SOURCE, () -> false).state());
      platform.visible = List.of(PRIMARY, removable(WRONG, "mounted"));
      assertEquals(WRONG_DEVICE, probe.find(TARGET, SOURCE, () -> false).state());
      assertEquals(List.of(), platform.usbCalls);
    }
  }

  @Test
  void partialOrFailedUsbHandoffReleasesAndCloses() {
    var platform = new FakePlatform();
    platform.claimed = false;
    try (var probe = platform.probe()) {
      assertEquals(RETRYABLE, probe.find(TARGET, SOURCE, () -> false).state());
      assertEquals(List.of("open", "claim", "release", "close"), platform.usbCalls);
    }

    platform = new FakePlatform();
    platform.onClaim =
        () -> {
          throw new IllegalStateException("claim interrupted");
        };
    try (var probe = platform.probe()) {
      assertEquals(RETRYABLE, probe.find(TARGET, SOURCE, () -> false).state());
      assertEquals(List.of("open", "claim", "release", "close"), platform.usbCalls);
    }

    platform = new FakePlatform();
    platform.released = false;
    try (var probe = platform.probe()) {
      assertEquals(RETRYABLE, probe.find(TARGET, SOURCE, () -> false).state());
      assertEquals(List.of("open", "claim", "release", "close"), platform.usbCalls);
    }
  }

  @Test
  void cancellationAndDetachDuringWaitCannotReturnAProof() {
    var cancelled = new AtomicBoolean();
    var first = new FakePlatform();
    first.onSleep =
        () -> {
          first.mountTarget();
          cancelled.set(true);
        };
    try (var probe = first.probe()) {
      assertEquals(CANCELLED, probe.find(TARGET, SOURCE, cancelled::get).state());
      assertEquals(List.of("open", "claim", "release", "close"), first.usbCalls);
    }

    var second = new FakePlatform();
    second.onSleep =
        () -> {
          second.mountTarget();
          second.usbGeneration++;
        };
    try (var probe = second.probe()) {
      assertEquals(RETRYABLE, probe.find(TARGET, SOURCE, () -> false).state());
      assertEquals(List.of("open", "claim", "release", "close"), second.usbCalls);
    }
  }

  @Test
  void rechecksReservationConnectionAndPermissionAfterOpen() {
    var revoked = new AtomicBoolean();
    var first = new FakePlatform();
    first.onOpen = () -> revoked.set(true);
    try (var probe = first.probe()) {
      assertEquals(CANCELLED, probe.find(TARGET, SOURCE, revoked::get).state());
      assertEquals(List.of("open", "close"), first.usbCalls);
    }

    var second = new FakePlatform();
    second.onOpen = () -> second.permitted = false;
    try (var probe = second.probe()) {
      assertEquals(PERMISSION_NEEDED, probe.find(TARGET, SOURCE, () -> false).state());
      assertEquals(List.of("open", "close"), second.usbCalls);
    }

    var third = new FakePlatform();
    third.onOpen =
        () -> {
          third.visible = List.of(PRIMARY, removable(WRONG, "mounted"));
          third.mediaGeneration++;
        };
    try (var probe = third.probe()) {
      assertEquals(RETRYABLE, probe.find(TARGET, SOURCE, () -> false).state());
      assertEquals(List.of("open", "close"), third.usbCalls);
    }
  }

  @Test
  void foregroundPriorityReservationRevokesBackgroundProbeBeforeClaim() {
    var platform = new FakePlatform();
    var foreground = new AtomicReference<CameraImportGate.Reservation>();
    platform.onOpen = () -> foreground.set(CameraImportGate.tryReservePreparation());
    try (var background = CameraImportGate.tryReserveBackgroundPreparation();
        var probe = platform.probe()) {
      assertNotNull(background);
      assertEquals(CANCELLED, probe.find(TARGET, SOURCE, background, () -> false).state());
      assertNotNull(foreground.get());
      assertTrue(background.shouldYield());
      assertEquals(List.of("open", "close"), platform.usbCalls);
    } finally {
      if (foreground.get() != null) foreground.get().close();
    }
    try (var next = CameraImportGate.tryReserveBackgroundPreparation()) {
      assertNotNull(next, "no leaked foreground or background admission");
    }
  }

  @Test
  void aReplacedReaderIsDetectedBeforeItsDelayedUsbBroadcast() {
    var platform = new FakePlatform();
    platform.onSleep =
        () -> {
          platform.mountTarget();
          platform.reader =
              new SdUsbReprobe.Reader("reader2", 2, SdUsbReprobe.VENDOR, SdUsbReprobe.PRODUCT, 0);
        };
    try (var probe = platform.probe()) {
      assertEquals(RETRYABLE, probe.find(TARGET, SOURCE, () -> false).state());
      assertEquals(List.of("open", "claim", "release", "close"), platform.usbCalls);
    }
  }

  @Test
  void wrongCardAfterForcedHandoffDoesNotBecomeDestination() {
    var platform = new FakePlatform();
    platform.onSleep =
        () -> {
          platform.visible = List.of(PRIMARY, removable(WRONG, "mounted"));
          platform.mediaGeneration++;
        };
    try (var probe = platform.probe()) {
      assertEquals(WRONG_DEVICE, probe.find(TARGET, SOURCE, () -> false).state());
      assertEquals(List.of("open", "claim", "release", "close"), platform.usbCalls);
    }
  }

  @Test
  void staleMountedRowsDoNotAuthorizeForceOrKeepAnOldProof() {
    var platform = new FakePlatform();
    platform.visible = List.of(PRIMARY, removable(TARGET, "mounted"));
    try (var probe = platform.probe()) {
      assertEquals(WAITING, probe.find(TARGET, SOURCE, () -> false).state());

      platform.writable = true;
      var result = probe.find(TARGET, SOURCE, () -> false);
      assertEquals(READY, result.state());
      platform.writable = false;
      assertFalse(probe.stillWritable(result), "MediaStore loss invalidates a stable epoch");
      platform.mountTarget();
      assertFalse(probe.proofCurrent(result), "identical remount needs fresh proof");
      assertFalse(probe.stillWritable(result));
      assertEquals(List.of(), platform.usbCalls);
    }
  }

  @Test
  void initiallyWritableDestinationRetriesAnUnstableConfirmationWithFreshProof() {
    for (boolean missingConfirmation : List.of(false, true)) {
      var platform = new FakePlatform();
      platform.mountTarget();
      if (missingConfirmation) platform.unavailableSnapshot = 2;
      platform.onSnapshot =
          () -> {
            if (platform.snapshotCount == 2) platform.mediaGeneration++;
          };
      try (var probe = platform.probe()) {
        var result = probe.find(TARGET, SOURCE, () -> false);
        assertEquals(READY, result.state());
        assertEquals(4, platform.snapshotCount);
        assertTrue(probe.stillWritable(result));
        assertEquals(200, platform.clock);
        assertEquals(List.of(), platform.usbCalls);
      }
    }
  }

  @Test
  void targetOnlySuccessSuppressesOwnCallbackButAllowsLaterRealSource() {
    var platform = new FakePlatform();
    platform.onSleep = () -> platform.mountTarget();
    try (var probe = platform.probe()) {
      assertEquals(READY, probe.find(TARGET, SOURCE, () -> false).state());
      var current = platform.current(TARGET);
      assertTrue(platform.cycle.suppresses(SOURCE, current));
      assertTrue(platform.cycle.suppresses(TARGET, current));
      assertFalse(platform.cycle.suppresses(WRONG, current));

      platform.clock = 2_200;
      platform.mountTarget(removable(SOURCE, "mounted"));
      current = platform.current(TARGET);
      assertTrue(platform.cycle.expired(current, false, null));
      assertFalse(platform.cycle.suppresses(SOURCE, current));
    }
  }

  @Test
  void timeoutIsBoundedAndDoesNotPauseLaterSourceInsertionOnTheSameReader() {
    var platform = new FakePlatform();
    try (var probe = platform.probe()) {
      assertEquals(WAITING, probe.find(TARGET, null, () -> false).state());
      assertEquals(12_000, platform.clock);
      assertEquals(List.of("open", "claim", "release", "close"), platform.usbCalls);
      var current = platform.current(TARGET);
      assertTrue(platform.cycle.suppresses(SOURCE, current));

      platform.clock = 14_000;
      platform.mountTarget(removable(SOURCE, "mounted"));
      current = platform.current(TARGET);
      assertTrue(platform.cycle.expired(current, false, null));
      assertFalse(platform.cycle.suppresses(SOURCE, current));
    }
  }

  private static SdUsbReprobe.VisibleVolume removable(String uuid, String state) {
    return new SdUsbReprobe.VisibleVolume(uuid, state, false, false, true);
  }

  private static final class FakePlatform implements StagedDestinationProbe.Platform {
    boolean active = true;
    boolean permitted = true;
    boolean writable;
    boolean claimed = true;
    boolean released = true;
    long clock;
    long mediaGeneration;
    long usbGeneration;
    int snapshotCount;
    int unavailableSnapshot;
    List<SdUsbReprobe.VisibleVolume> visible = List.of(PRIMARY);
    SdUsbReprobe.Reader reader = READER;
    SdUsbReprobe.MountCycle cycle;
    final List<String> usbCalls = new ArrayList<>();
    Runnable onSleep = () -> {};
    Runnable onOpen = () -> {};
    Runnable onClaim = () -> {};
    Runnable onSnapshot = () -> {};
    Supplier<Set<String>> indexedVolumes = this::indexedFromVisible;

    private Set<String> indexedFromVisible() {
      var names = new HashSet<String>();
      for (var volume : visible) {
        if ("mounted".equals(volume.state()) || "mounted_ro".equals(volume.state())) {
          if (volume.primary()) names.add(PhotoStorage.PRIMARY);
          else if (volume.uuid() != null) names.add(volume.uuid());
        }
      }
      return names;
    }

    StagedDestinationProbe probe() {
      return new StagedDestinationProbe(
          this,
          () -> clock,
          millis -> {
            clock += millis;
            onSleep.run();
          });
    }

    void mountTarget(SdUsbReprobe.VisibleVolume... others) {
      var volumes = new ArrayList<>(List.of(PRIMARY, removable(TARGET, "mounted")));
      volumes.addAll(List.of(others));
      visible = volumes;
      writable = true;
      mediaGeneration++;
    }

    SdUsbReprobe.Snapshot current(String pinned) {
      return SdUsbReprobe.Snapshot.fromVisibleVolumes(reader, pinned, visible, permitted);
    }

    @Override
    public boolean active() {
      return active;
    }

    @Override
    public StagedDestinationProbe.Snapshot snapshot(String pinned) {
      snapshotCount++;
      onSnapshot.run();
      if (snapshotCount == unavailableSnapshot) return null;
      var devices =
          reader == null
              ? Set.<StagedDestinationProbe.UsbDeviceId>of()
              : Set.of(
                  new StagedDestinationProbe.UsbDeviceId(
                      reader.name(), reader.deviceId(), reader.vendor(), reader.product()));
      return new StagedDestinationProbe.Snapshot(
          visible,
          indexedVolumes.get(),
          devices,
          reader,
          permitted,
          writable ? "/storage/" + TARGET : null,
          mediaGeneration,
          usbGeneration);
    }

    @Override
    public boolean sameGeneration(long media, long usb) {
      return media == mediaGeneration && usb == usbGeneration;
    }

    @Override
    public SdUsbReprobe.Session open(SdUsbReprobe.Reader expected) {
      assertEquals(reader, expected);
      usbCalls.add("open");
      onOpen.run();
      return new SdUsbReprobe.Session() {
        @Override
        public boolean claim() {
          usbCalls.add("claim");
          onClaim.run();
          return claimed;
        }

        @Override
        public boolean release() {
          usbCalls.add("release");
          return released;
        }

        @Override
        public void close() {
          usbCalls.add("close");
        }
      };
    }

    @Override
    public SdUsbReprobe.MountCycle attribute(
        SdUsbReprobe.Snapshot initial, String source, LongSupplier now, long unresolvedUntil) {
      cycle = new SdUsbReprobe.MountCycle(initial, source, now, unresolvedUntil);
      return cycle;
    }

    @Override
    public void close() {
      active = false;
    }
  }
}
