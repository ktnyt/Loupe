package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import android.os.BatteryManager;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.BitSet;
import org.junit.jupiter.api.Test;

class PreviewResumeTest {
  @Test
  void stopOnLowStorageEvenWhileCharging() {
    assertTrue(PreviewResume.canPrepare(true, false));
    assertFalse(PreviewResume.canPrepare(true, true));
    assertFalse(PreviewResume.canPrepare(false, false));
    assertTrue(PreviewResume.canPrepare(true, false));
  }

  @Test
  void rejectsHandoffEvenIfSchedulerFinishedBeforeWorkerStarted() {
    assertTrue(PreviewResume.stillPending(7, 7, 0));
    assertFalse(PreviewResume.stillPending(7, 7, 1));
    assertFalse(PreviewResume.stillPending(7, 8, 0));
  }

  @Test
  void onlyPipelinesOnACoolIdleDeviceWithCapacity() {
    assertEquals(3, PreviewResume.window(false, 0, false, 4));
    assertEquals(2, PreviewResume.window(true, 0, false, 8));
    assertEquals(1, PreviewResume.window(true, 2, false, 8));
    assertEquals(1, PreviewResume.window(false, 2, false, 8));
    assertEquals(1, PreviewResume.window(false, 0, true, 8));
    assertEquals(1, PreviewResume.window(false, 0, false, 2));
    assertEquals(0, PreviewResume.window(false, 3, false, 8));
    assertEquals(0, PreviewResume.window(true, 5, true, 2));
  }

  @Test
  void independentFailuresDoNotEraseMeasuredProgress() {
    assertTrue(JobState.observed(JobState.Kind.PARTIAL, 1, true, 1, 1, 2, true).countsKnown);
    assertFalse(JobState.observed(JobState.Kind.PARTIAL, 1, true, 1, 1, 3, true).countsKnown);
    assertFalse(JobState.observed(JobState.Kind.PARTIAL, 1, true, 1, 1, 2).countsKnown);
  }

  @Test
  void pluggedAloneIsNotEnough() {
    assertFalse(PreviewResume.powered(0, BatteryManager.BATTERY_STATUS_CHARGING));
    assertFalse(PreviewResume.powered(1, BatteryManager.BATTERY_STATUS_NOT_CHARGING));
    assertFalse(PreviewResume.powered(1, BatteryManager.BATTERY_STATUS_DISCHARGING));
    assertTrue(PreviewResume.powered(1, BatteryManager.BATTERY_STATUS_CHARGING));
    assertTrue(PreviewResume.powered(4, BatteryManager.BATTERY_STATUS_FULL));
  }

  @Test
  void missingSourceDoesNotBlockOtherVolumesOrLaterPhotos() {
    var failures = new PreparationFailures();
    for (int i = 0; i < 8; i++) {
      assertFalse(failures.defer("card", i, false));
      failures.previewFailed("card", i, new FileNotFoundException());
      failures.add(PreparationFailures.Stage.PLACEHOLDER, new IOException());
    }
    assertEquals(16, failures.total());
    assertTrue(failures.sourceUnavailable());
    assertTrue(failures.defer("card", 8, false));
    assertFalse(failures.defer("internal", 9, false));
    failures.previewReady("internal");
    assertFalse(failures.defer("card", 10, false));
    failures.previewFailed("card", 10, new FileNotFoundException());
    assertFalse(failures.defer("card", 11, true));
    failures.previewReady("card");
    assertFalse(failures.defer("card", 12, false));
    assertEquals(8, failures.retryPosition());
    assertEquals(1, failures.deferred);
  }

  @Test
  void resumeProcessesHealthyPhotosBetweenMissingRanges() {
    int start = 0;
    var ready = new java.util.BitSet();
    for (int pass = 0; pass < 2; pass++) {
      var failures = new PreparationFailures();
      for (int n = 0; n < 13; n++) {
        int i = PreviewResume.position(start, n, 13);
        if (ready.get(i) || failures.defer("card", i, n == 12)) continue;
        if (i >= 8 && i < 12) {
          failures.previewReady("card");
          ready.set(i);
        } else failures.previewFailed("card", i, new FileNotFoundException());
      }
      start = failures.retryPosition();
      if (pass == 0) {
        assertEquals(8, start);
        assertEquals(3, ready.cardinality());
      }
    }
    assertEquals(4, ready.cardinality());
  }

  @Test
  void disconnectedVolumeHasBoundedReadsAndRotatingRetries() {
    var failures = new PreparationFailures();
    int size = 37382;
    for (int n = 0; n < size; n++) {
      int i = PreviewResume.position(size - 2, n, size);
      if (!failures.defer("sd", i, n == size - 1))
        failures.previewFailed("sd", i, new SecurityException());
    }
    assertEquals(6, failures.retryPosition());
    assertTrue(failures.probes > 0 && failures.total() < 60);
    assertEquals(size, failures.total() + failures.deferred);
  }

  @Test
  void separateUnreadableFilesDoNotPauseAHealthyPass() {
    var failures = new PreparationFailures();
    for (int i = 0; i < 50; i++) {
      failures.previewFailed("sd", i, new FileNotFoundException());
      if (i % 2 == 0) failures.previewReady("sd");
      else failures.previewFailed("sd", i + 1, new IOException());
      assertFalse(failures.sourceUnavailable());
    }
  }

  @Test
  void onlyDeferAutomaticRetriesWithinTheSavedInterval() {
    long now = 1_000_000_000;
    long retry = now + PreviewResume.SOURCE_RETRY_MS;
    assertEquals(30 * 60_000, PreviewResume.retryDelay(retry, now));
    assertEquals(1, PreviewResume.retryDelay(retry, retry - 1));
    assertEquals(0, PreviewResume.retryDelay(retry, retry));
    assertEquals(0, PreviewResume.retryDelay(retry, retry + 1));
    assertEquals(0, PreviewResume.retryDelay(0, now));
    assertEquals(0, PreviewResume.retryDelay(retry, now - 60_000));
  }

  @Test
  void rotatesWithoutSkippingAfterIndexChanges() {
    for (int size : new int[] {1, 17, 26585})
      for (int start : new int[] {0, 3185, 26585, Integer.MAX_VALUE}) {
        var seen = new BitSet();
        for (int i = 0; i < size; i++) seen.set(PreviewResume.position(start, i, size));
        assertEquals(size, seen.cardinality());
        assertEquals(size, seen.length());
      }
    assertEquals(3185, PreviewResume.position(3185, 0, 26585));
    assertEquals(0, PreviewResume.position(3185, 23400, 26585));
  }
}
