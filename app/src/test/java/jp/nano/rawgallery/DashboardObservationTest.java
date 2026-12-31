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
    var running = JobState.observed(JobState.Kind.RUNNING, 180000, true, 42, 100, 0);
    var current = new DashboardObservation(running, false, true, false, 12, 60000, 120000);
    assertTrue(current.stageProgress(1).endsWith("\n12枚処理　6.0枚/分　残り時間は未定"));
    assertTrue(current.stageProgress(1).contains("〜"));
    assertFalse(current.stageProgress(1).contains("今回"));
    assertTrue(current.unreadable().stageProgress(1).endsWith("\n12枚処理　6.0枚/分"));
    assertEquals("処理枚数は未計測", new DashboardObservation(running, false).stageProgress(1));
    assertEquals(
        "処理枚数は未計測",
        new DashboardObservation(running, false, true, false, 43, 60000, 1000).stageProgress(1));
    assertTrue(
        new DashboardObservation(running, false, true, false, 0, 60000, 5000)
            .stageProgress(1)
            .endsWith("0枚処理　残り時間は未定"));
    assertTrue(
        new DashboardObservation(running, false, true, false, 1, 60000, 0)
            .stageProgress(1)
            .endsWith("1枚処理　残り時間は未定"));
    assertEquals(
        current.stateKey(),
        new DashboardObservation(running, false, true, false, 13, 60000, 120000).stateKey());
  }

  @Test
  void estimatesOnlyWithRecentSamplesAndRemainingWork() {
    long now = System.currentTimeMillis();
    var active = JobState.observed(JobState.Kind.RUNNING, now, true, 42, 100, 0);
    var running = new DashboardObservation(active, false, true, false, 12, now - 180000, 120000);
    assertTrue(running.stageProgress(1).endsWith("\n12枚処理　6.0枚/分　残り約10分"));
    assertTrue(running.spokenProgress(1).contains("まで、12枚処理"));
    assertFalse(running.unreadable().stageProgress(1).contains("残り約"));
    assertFalse(
        new DashboardObservation(active, false, false, false, 12, now - 180000, 120000)
            .stageProgress(1)
            .contains("残り約"));
    assertFalse(
        new DashboardObservation(active, false, true, false, 2, now - 180000, 120000)
            .stageProgress(1)
            .contains("残り約"));
    var failed = JobState.observed(JobState.Kind.RUNNING, now, true, 42, 100, 1);
    var partial = new DashboardObservation(failed, false, true, false, 12, now - 180000, 120000);
    assertTrue(partial.stageProgress(1).contains("残り約10分（再試行の時間は未定）"));
    assertTrue(partial.cardDescription(1, "表示用プレビュー").contains("再試行の時間は未定"));
    assertFalse(partial.unreadable().stageProgress(1).contains("残り約"));
    assertEquals(DashboardObservation.Stage.UNKNOWN, new DashboardObservation.Stage(5, 4, 1));
    assertEquals(-1, new DashboardObservation.Stage(4, 5, 5).added());
    assertEquals(0, new DashboardObservation.Stage(0, 5, 0).ready());
  }

  @Test
  void rejectsBrokenPeriodsAndDoesNotCountTimeBetweenPasses() {
    var period = new PreparationPeriod(1000, 12000, 8, 7, 2);
    assertTrue(period.continuesAt(13000, 900000, 10, 12, 3));
    assertFalse(period.continuesAt(12999, 900000, 10, 12, 3));
    assertFalse(period.continuesAt(13000, 12999, 10, 12, 3));
    assertFalse(period.continuesAt(13000, 900000, 10, 6, 3));
    var now = System.currentTimeMillis();
    var state = JobState.observed(JobState.Kind.RUNNING, now, true, 42, 100, 0);
    assertEquals(
        "計測期間は不明",
        new DashboardObservation(state, false, true, false, 12, now + 1, 120000).stageProgress(1));
    var paused = new DashboardObservation(state, false, false, false, 12, now - 900000, 120000);
    assertTrue(paused.stageProgress(1).endsWith("12枚処理　6.0枚/分　残り時間は未定"));
  }

  @Test
  void distinguishesConditionsFromTheLastCompletedResult() {
    var waiting = JobState.observed(JobState.Kind.WAITING, 1, true, 42, 100, 0);
    assertEquals(
        "充電待ち", new DashboardObservation(waiting, false, false, false, 12, 60000, 120000).status());
    assertEquals(
        "取り込み・転送中のため一時停止",
        new DashboardObservation(waiting, false, true, true, 12, 60000, 120000).status());
    var done = JobState.observed(JobState.Kind.COMPLETE, 180000, true, 100, 100, 0);
    var previous = new DashboardObservation(done, false, false, false, 12, 60000, 120000);
    assertEquals("準備完了", previous.status());
    assertTrue(previous.stageProgress(1).endsWith("\n12枚処理　6.0枚/分"));
    assertTrue(previous.cardDescription(1, "表示用プレビュー").contains("6.0枚毎分"));
  }
}
