package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;

/** Uses isolated preferences and injected observations; never modifies real progress. */
final class DashboardChecks {
  static String run(Instrumentation t) throws Exception {
    StorageUsageChecks.run(t.getTargetContext());
    StorageBackupChecks.run(t.getTargetContext());
    String file = "dashboard-test-" + java.util.UUID.randomUUID();
    SharedPreferences p = t.getTargetContext().getSharedPreferences(file, 0);
    DashboardActivity a = null;
    try {
      var job = PreviewPreparationJob.job(t.getTargetContext());
      require(
          job.getBackoffPolicy() == android.app.job.JobInfo.BACKOFF_POLICY_LINEAR
              && job.isRequireCharging()
              && job.isRequireStorageNotLow()
              && job.isPersisted(),
          "persisted preparation job requires charging and adequate storage");
      for (boolean charging : new boolean[] {false, true})
        for (boolean browsing : new boolean[] {false, true})
          for (boolean transferring : new boolean[] {false, true})
            require(
                PreviewPreparationJob.allowed(charging, browsing, transferring)
                    == (charging && !browsing && !transferring),
                "charging=" + charging + " browsing=" + browsing + " transfer=" + transferring);
      checkPeriod(p);
      p.edit().clear().commit();
      DashboardObservation empty =
          new DashboardObservation(JobState.read(p, "p", false, true), true);
      require(empty.count(0).equals("—") && empty.time().equals("—"), "unknown isn't zero");
      require(
          empty.unreadable().readFailed && !empty.unreadable().known && empty.unreadable().at == 0,
          "first read failure");
      JobState.write(p.edit(), "p", JobState.Kind.COMPLETE, 123456)
          .putBoolean("pCountsKnown", true)
          .putInt("ready", 0)
          .putInt("total", 0)
          .putInt("failed", 0)
          .commit();
      DashboardObservation zero =
          new DashboardObservation(JobState.read(p, "p", false, true), true);
      require(zero.count(0).equals("0") && !zero.old(), "measured zero");
      JobState.write(p.edit(), "p", JobState.Kind.RUNNING, 123456)
          .putInt("ready", 12)
          .putInt("total", 12)
          .putInt("failed", 3)
          .commit();
      DashboardObservation lost =
          new DashboardObservation(JobState.read(p, "p", false, true), true);
      require(
          lost.kind == JobState.Kind.UNKNOWN && lost.old() && lost.ready == 12 && lost.failed == 3,
          "lost runner retains overlapping counts");
      DashboardObservation live =
          new DashboardObservation(
              JobState.read(p, "p", true, true), false, true, false, 12, 3456, 120_000);
      require(
          DashboardObservation.restore(live.save()).jobDescription().equals(live.jobDescription()),
          "restore current preparation conditions and rate");
      DashboardObservation measured = DashboardLayoutChecks.sample(p, "stages");
      DashboardObservation restoredStages = DashboardObservation.restore(measured.save());
      require(
          restoredStages.stage(0).ready() == 1004
              && restoredStages.stage(1).ready() == 902
              && restoredStages.stage(2).ready() == 120
              && restoredStages.stage(2).total() == 830,
          "independent saved counts after recreation");
      require(
          restoredStages.unreadable().spokenValue(2, 0).equals("120、前回の観測値"),
          "analysis read failure preserves history");
      require(
          restoredStages.periodStart == measured.periodStart
              && restoredStages.stageProgress(1).equals(measured.stageProgress(1)),
          "measurement interval survives recreation");
      DashboardObservation checking =
          new DashboardObservation(
              JobState.read(p, "p", true, true), false, true, false, false, p, true);
      DashboardObservation recreatedCheck = DashboardObservation.restore(checking.save());
      require(
          recreatedCheck.old()
              && recreatedCheck.status().equals("対象の写真を確認中")
              && recreatedCheck.at == measured.at
              && recreatedCheck.jobDescription().equals(checking.jobDescription()),
          "inventory preserves the last measurement after recreation");
      for (int index = 0; index < 3; index++) {
        require(
            recreatedCheck.stage(index).equals(measured.stage(index))
                && recreatedCheck.stageStatus(index).equals("前回の記録")
                && recreatedCheck.stageProgress(index).contains("〜")
                && !recreatedCheck.stageProgress(index).contains("残り")
                && recreatedCheck.cardDescription(index, "検証").contains("前回の観測時刻"),
            "inventory keeps the previous stage without a current ETA: " + index);
      }
      DashboardObservation first =
          new DashboardObservation(
              JobState.observed(JobState.Kind.UNKNOWN, 0, false, 0, 0, 0),
              false,
              true,
              false,
              false,
              p,
              true);
      require(
          first.status().equals("対象の写真を確認中")
              && first.jobDescription().contains("枚数は未計測")
              && first.stageProgress(1).isEmpty()
              && first.spokenValue(1, 0).equals("未計測"),
          "inventory without a previous measurement");
      DashboardObservation failure = live.unreadable();
      require(
          failure.kind == JobState.Kind.RUNNING
              && failure.readFailed
              && failure.old()
              && failure.at == 123456
              && failure.ready == 12,
          "read failure preserves observation, not FAILED");
      DashboardObservation restored = DashboardObservation.restore(failure.save());
      require(
          restored.readFailed && restored.ready == 12 && restored.at == 123456,
          "restore previous observation");
      p.edit().putString("pStateCode", "future").commit();
      require(
          !new DashboardObservation(JobState.read(p, "p", true, true), true).known, "unknown code");
      a =
          (DashboardActivity)
              t.startActivitySync(
                  new Intent(t.getTargetContext(), DashboardActivity.class)
                      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      DashboardActivity screen = a;
      var liveScan = new GalleryProgress.Run(GalleryProgress.Stage.MEDIA);
      liveScan.update(GalleryProgress.Stage.FOLDERS, 1234, -1);
      AtomicInteger reads = new AtomicInteger();
      onMain(
          t,
          () -> {
            screen.onPause();
            screen.scanSource = () -> liveScan;
            screen.source =
                () -> {
                  reads.incrementAndGet();
                  return live;
                };
            screen.onResume();
          });
      Thread.sleep(700);
      t.waitForIdleSync();
      require(reads.get() == 1, "initial read");
      onMain(
          t,
          () -> {
            require(current(screen).ready == 12, "injected rendered observation");
            var box = (ViewGroup) ((View) get(screen, "content")).findViewWithTag("progress-scan");
            require(
                box.isShown()
                    && ((android.widget.TextView) box.getChildAt(1))
                        .getText()
                        .toString()
                        .equals("1,234件を確認"),
                "live folder count without fabricated total");
            liveScan.update(GalleryProgress.Stage.METADATA, 7, 100);
          });
      Thread.sleep(1100);
      onMain(
          t,
          () -> {
            var box = (ViewGroup) ((View) get(screen, "content")).findViewWithTag("progress-scan");
            require(
                ((android.widget.TextView) box.getChildAt(1))
                    .getText()
                    .toString()
                    .equals("7 / 100件を確認"),
                "new stage visible without a dashboard reload");
            liveScan.complete(100);
            liveScan.close();
            require(
                liveScan.snapshot().state() == GalleryProgress.State.COMPLETE,
                "completed scan survives close");
            screen.scanSource = () -> null;
            var recovery = new GalleryProgress.Run(GalleryProgress.Stage.RECOVERY);
            recovery.update(GalleryProgress.Stage.RECOVERY, 2, -1);
            require(
                recovery.snapshot().title().equals("写真の内容を確認中")
                    && recovery.snapshot().detail().equals("2枚を確認"),
                "content check in progress");
            recovery.recovered(3, 4);
            require(
                recovery.snapshot().title().equals("写真の内容確認（直近の結果）")
                    && recovery.snapshot().detail().equals("確認済み 3枚\n確認できず 4枚"),
                "separate verified and unverified counts");
            var interrupted = new GalleryProgress.Run(GalleryProgress.Stage.MEDIA);
            interrupted.close();
            interrupted.complete(1);
            require(
                interrupted.snapshot().state() == GalleryProgress.State.INTERRUPTED,
                "interrupted scan never reports success");
          });
      Thread.sleep(4000);
      require(reads.get() == 2, "five second refresh");
      var preview = new GalleryProgress.Run(GalleryProgress.Stage.INVENTORY);
      onMain(t, () -> screen.previewSource = () -> preview);
      Thread.sleep(850);
      require(reads.get() >= 3, "refresh on preview start before next saved snapshot timer");
      preview.update(GalleryProgress.Stage.INVENTORY, 123, 456);
      Thread.sleep(800);
      onMain(
          t,
          () -> {
            View card = ((View[]) get(screen, "cards"))[1];
            require(
                card.getContentDescription().toString().contains("123 / 456件を確認"),
                "accessible live inventory");
            preview.update(GalleryProgress.Stage.PREPARING, 2, 456);
          });
      Thread.sleep(800);
      onMain(
          t,
          () -> {
            View card = ((View[]) get(screen, "cards"))[1];
            var text = card.getContentDescription().toString();
            require(
                !text.contains("件を確認") && text.contains("経過"),
                "queue position must not replace cumulative progress");
            require(
                ((View) get(screen, "announcement"))
                    .getContentDescription()
                    .toString()
                    .equals("表示用の画像を準備中"),
                "announce stage changes");
          });
      int activeReads = reads.get();
      preview.close();
      Thread.sleep(850);
      require(reads.get() > activeReads, "refresh on preview stop");
      onMain(t, screen::onPause);
      int stopped = reads.get();
      Thread.sleep(5200);
      require(reads.get() == stopped, "no reads while paused");
      onMain(
          t,
          () -> {
            screen.source =
                () -> {
                  throw new IllegalStateException("synthetic read failure");
                };
            screen.onResume();
          });
      Thread.sleep(700);
      t.waitForIdleSync();
      onMain(
          t,
          () -> {
            require(
                current(screen).readFailed && current(screen).ready == 12,
                "screen retains values on read failure");
            ScrollView scroll = (ScrollView) get(screen, "scroll");
            // Restrict viewport to exercise actual scrolling without changing device settings.
            ViewGroup.LayoutParams params = scroll.getLayoutParams();
            params.height = GalleryUi.dp(screen, 240);
            if (params instanceof android.widget.LinearLayout.LayoutParams)
              ((android.widget.LinearLayout.LayoutParams) params).weight = 0;
            scroll.setLayoutParams(params);
          });
      t.waitForIdleSync();
      onMain(t, () -> ((ScrollView) get(screen, "scroll")).scrollTo(0, 120));
      t.waitForIdleSync();
      final int[] expectedY = {120};
      onMain(
          t,
          () -> require(((View[]) get(screen, "cards")).length == 3, "three preparation stages"));
      for (int i = 0; i < 3; i++) {
        final int index = i;
        onMain(
            t,
            () -> {
              View card =
                  find(
                      screen.getWindow().getDecorView(),
                      new String[] {"読み込み中の仮画像", "表示用プレビュー", "写真の解析"}[index]);
              require(card != null, "card " + index);
              card.setFocusableInTouchMode(true);
              card.requestFocus();
              expectedY[0] = ((ScrollView) get(screen, "scroll")).getScrollY();
              card.performClick();
              require((int) get(screen, "detail") == index, "detail navigation");
              screen.onBackPressed();
            });
        t.waitForIdleSync();
        onMain(
            t,
            () -> {
              require(
                  ((ScrollView) get(screen, "scroll")).getScrollY() == expectedY[0],
                  "back restores position");
              require(
                  ((View[]) get(screen, "cards"))[index].hasFocus(),
                  "back restores selected card focus");
            });
      }
      onMain(
          t,
          () -> {
            Bundle saved = new Bundle();
            screen.onSaveInstanceState(saved);
            require(saved.getInt("listY") == expectedY[0], "saved list position");
            require(
                DashboardObservation.restore(saved.getBundle("observation")).readFailed,
                "saved last observation");
          });
      onMain(
          t,
          () -> {
            View card = find(screen.getWindow().getDecorView(), "表示用プレビュー");
            expectedY[0] = ((ScrollView) get(screen, "scroll")).getScrollY();
            card.performClick();
          });
      Instrumentation.ActivityMonitor monitor =
          t.addMonitor(DashboardActivity.class.getName(), null, false);
      onMain(t, screen::recreate);
      DashboardActivity recreated = (DashboardActivity) t.waitForMonitorWithTimeout(monitor, 5000);
      t.removeMonitor(monitor);
      require(recreated != null, "actual recreation completed");
      a = recreated;
      t.waitForIdleSync();
      onMain(
          t,
          () -> {
            require((int) get(recreated, "detail") == 1, "recreated detail retained");
            ScrollView recreatedScroll = (ScrollView) get(recreated, "scroll");
            android.widget.LinearLayout.LayoutParams viewport =
                (android.widget.LinearLayout.LayoutParams) recreatedScroll.getLayoutParams();
            viewport.height = GalleryUi.dp(recreated, 240);
            viewport.weight = 0;
            recreatedScroll.setLayoutParams(viewport);
            recreated.onBackPressed();
          });
      t.waitForIdleSync();
      onMain(
          t,
          () ->
              require(
                  ((ScrollView) get(recreated, "scroll")).getScrollY() == expectedY[0],
                  "recreated back position"));
      return "PASS dashboard: charging, browsing and transfer gates; unknown vs measured zero; stale runner; overlapping ready/fail; read failure retains prior data; snapshot Bundle; initial and 5s refresh; paused refresh removed; 3 detail transitions, selected card keyboard focus, actual Back scroll restoration and Activity recreation. No original or production preference writes.\n";
    } finally {
      if (a != null) {
        DashboardActivity screen = a;
        onMain(t, screen::finish);
      }
      p.edit().clear().commit();
      t.getTargetContext().deleteSharedPreferences(file);
    }
  }

  private static void checkPeriod(SharedPreferences prefs) {
    var pass = PreparationPeriod.begin(prefs, 1000, 100, 80, 5, 4, 2);
    var edit = JobState.write(prefs.edit(), "preparation", JobState.Kind.PAUSED, 9000);
    pass.write(edit, 3000);
    pass.write(edit, 8000);
    edit.putBoolean("preparationCountsKnown", true)
        .putInt("total", 100)
        .putInt("analysisTotal", 80)
        .putInt("placeholderReady", 8)
        .putInt("ready", 6)
        .putInt("analysisReady", 3)
        .putInt("failed", 0)
        .commit();
    var resumed = PreparationPeriod.begin(prefs, 61000, 100, 80, 8, 6, 3);
    require(
        resumed.start() == 1000 && resumed.activeMs() == 8000,
        "repeated publications and paused time must not accumulate");
    edit = JobState.write(prefs.edit(), "preparation", JobState.Kind.RUNNING, 65000);
    resumed.write(edit, 4000);
    edit.putInt("placeholderReady", 10).putInt("ready", 10).putInt("analysisReady", 6).commit();
    var saved =
        new DashboardObservation(
            JobState.read(prefs, "preparation", true, true), false, true, false, false, prefs);
    require(
        saved.stage(0).added() == 5
            && saved.stage(1).added() == 6
            && saved.stage(2).added() == 4
            && saved.stageProgress(1).contains("30.0枚/分")
            && saved.elapsedMs == 12000,
        "all three stages continue across passes using active time");
    require(
        PreparationPeriod.begin(prefs, 66000, 101, 80, 10, 10, 6).start() == 66000
            && PreparationPeriod.begin(prefs, 66000, 100, 80, 10, 9, 6).start() == 66000,
        "changed inventory or lost progress starts a new measurement");
  }

  private static DashboardObservation current(DashboardActivity a) {
    return (DashboardObservation) get(a, "observation");
  }

  private static Object get(Object o, String name) {
    try {
      Field f = o.getClass().getDeclaredField(name);
      f.setAccessible(true);
      return f.get(o);
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private static View find(View v, String prefix) {
    if (v.isClickable()
        && v.getContentDescription() != null
        && v.getContentDescription().toString().startsWith(prefix)) return v;
    if (v instanceof ViewGroup) {
      ViewGroup g = (ViewGroup) v;
      for (int i = 0; i < g.getChildCount(); i++) {
        View found = find(g.getChildAt(i), prefix);
        if (found != null) return found;
      }
    }
    return null;
  }

  private static void require(boolean value, String message) {
    if (!value) throw new AssertionError(message);
  }

  private static void onMain(Instrumentation t, Runnable action) {
    final Throwable[] failure = {null};
    t.runOnMainSync(
        () -> {
          try {
            action.run();
          } catch (Throwable e) {
            failure[0] = e;
          }
        });
    if (failure[0] != null) throw new AssertionError(failure[0]);
  }
}
