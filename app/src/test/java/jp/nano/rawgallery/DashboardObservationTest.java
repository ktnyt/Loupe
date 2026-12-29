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

  @Test
  void reportsOnlyMeasuredChangesAndRatesFromTheSameRun() {
    var running = JobState.observed(JobState.Kind.RUNNING, 1, true, 42, 100, 0);
    var current = new DashboardObservation(running, false, true, false, 12, 120000);
    assertEquals("今回 +12枚　6.0枚/分", current.progress());
    assertEquals("前回 +12枚　6.0枚/分", current.unreadable().progress());
    assertEquals("", new DashboardObservation(running, false).progress());
    assertEquals("", new DashboardObservation(running, false, true, false, 43, 1000).progress());
    assertEquals(
        "今回 +0枚", new DashboardObservation(running, false, true, false, 0, 5000).progress());
    assertEquals("今回 +1枚", new DashboardObservation(running, false, true, false, 1, 0).progress());
    assertEquals(
        current.stateKey(),
        new DashboardObservation(running, false, true, false, 13, 120000).stateKey());
  }

  @Test
  void distinguishesConditionsFromTheLastCompletedResult() {
    var waiting = JobState.observed(JobState.Kind.WAITING, 1, true, 42, 100, 0);
    assertEquals(
        "充電待ち", new DashboardObservation(waiting, false, false, false, 12, 120000).status());
    assertEquals(
        "取り込み・転送中のため一時停止",
        new DashboardObservation(waiting, false, true, true, 12, 120000).status());
    var done = JobState.observed(JobState.Kind.COMPLETE, 1, true, 100, 100, 0);
    var previous = new DashboardObservation(done, false, false, false, 12, 120000);
    assertEquals("準備完了", previous.status());
    assertEquals("前回 +12枚　6.0枚/分", previous.progress());
    assertTrue(previous.jobDescription().contains("1分あたり6.0枚"));
  }
}
