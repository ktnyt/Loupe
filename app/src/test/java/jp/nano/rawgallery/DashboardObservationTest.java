package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class DashboardObservationTest {
  @Test
  void distinguishesMissingZeroAndEarlierCounts() {
    var missing = DashboardObservation.empty();
    assertEquals("未計測", missing.spokenValue(1, 0));
    var current =
        new DashboardObservation(JobState.observed(JobState.Kind.RUNNING, 1, true, 0, 2, 0), false);
    assertEquals("0", current.spokenValue(1, 0));
    assertEquals("未計測", current.spokenValue(0, 0));
    assertEquals("2、前回の観測値", current.unreadable().spokenValue(1, 1));
    assertTrue(current.unreadable().cardDescription(1, "表示用プレビュー").contains("準備済み、0、前回の観測値。"));
    assertFalse(JobState.observed(JobState.Kind.COMPLETE, 1, true, 3, 2, 0).countsKnown);
  }
}
