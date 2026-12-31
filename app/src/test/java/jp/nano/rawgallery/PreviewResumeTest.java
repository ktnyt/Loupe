package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import android.os.BatteryManager;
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
