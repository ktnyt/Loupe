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
  void missingOriginalsPauseAtTheFirstFailureEvenAcrossCachedWorkAndIndexWrap() {
    var failures = new PreparationFailures();
    int size = 12613;
    int start = size - 2;
    for (int i = 0; i < size && !failures.sourceUnavailable(); i++) {
      failures.previewFailed(PreviewResume.position(start, i, size), new FileNotFoundException());
      // Analysis of a cached photo and placeholder failures do not read a missing original.
      failures.add(PreparationFailures.Stage.PLACEHOLDER, new IOException());
      assertEquals(start, failures.resumePosition(i + 1));
      assertEquals(i + 1 == 8, failures.sourceUnavailable());
    }
    assertEquals(16, failures.total());
    assertEquals(start, PreviewResume.position(failures.resumePosition(0), 0, size));
    failures.previewReady();
    assertFalse(failures.sourceUnavailable());
    assertEquals(12, failures.resumePosition(12));
  }

  @Test
  void separateUnreadableFilesDoNotPauseAHealthyPass() {
    var failures = new PreparationFailures();
    for (int i = 0; i < 50; i++) {
      failures.previewFailed(i, new FileNotFoundException());
      if (i % 2 == 0) failures.previewReady();
      else failures.previewFailed(i + 1, new IOException());
      assertFalse(failures.sourceUnavailable());
      assertEquals(i + 2, failures.resumePosition(i + 2));
    }
    for (int i = 0; i < 8; i++) failures.previewFailed(100 + i, new SecurityException());
    assertTrue(failures.sourceUnavailable());
    assertEquals(100, failures.resumePosition(108));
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
