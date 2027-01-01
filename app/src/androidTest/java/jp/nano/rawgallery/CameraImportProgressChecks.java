package jp.nano.rawgallery;

import android.app.ActivityManager;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.SystemClock;
import android.view.View;
import android.widget.TextView;
import androidx.core.view.ViewCompat;
import androidx.lifecycle.Lifecycle;
import java.io.File;
import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.camera.ImportProgress;
import jp.nano.rawgallery.camera.SdFileProgress;

/** Synthetic progress only: no import service, source reads, photo or profile writes. */
final class CameraImportProgressChecks {
  static String run(Instrumentation t) throws Exception {
    ImportProgress p = ImportProgress.INSTANCE;
    require(!p.getActive(), "requires no live import");
    var before = new LinkedHashMap<Field, Object>();
    for (String name :
        new String[] {
          "photo",
          "active",
          "model",
          "done",
          "total",
          "lastMessage",
          "waiting",
          "status",
          "stopRequested"
        }) {
      Field field = ImportProgress.class.getDeclaredField(name);
      field.setAccessible(true);
      before.put(field, field.get(null));
    }
    CameraImportActivity screen = null;
    try {
      screen =
          (CameraImportActivity)
              t.startActivitySync(
                  new Intent(t.getTargetContext(), CameraImportActivity.class)
                      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      final CameraImportActivity activity = screen;
      var render = CameraImportActivity.class.getDeclaredMethod("renderStatus");
      render.setAccessible(true);
      File dir = new File(screen.getCacheDir(), "consistency-checks");
      dir.mkdirs();
      String size =
          screen.getResources().getConfiguration().screenWidthDp
              + "-"
              + screen.getResources().getConfiguration().fontScale;
      Runnable refresh =
          () -> {
            try {
              render.invoke(activity);
            } catch (Exception e) {
              throw new AssertionError(e);
            }
          };
      TagDetailChecks.ui(
          t,
          () -> {
            p.connecting("接続中");
            p.begin("Synthetic SD");
            p.photoListing(317, -1);
            refresh.run();
            require(
                ImportProgressPresentation.current().text().contains("総数を確認中"),
                "unknown total is explicit");
            require(
                !ImportProgressPresentation.current().text().contains("新規保存"),
                "listing is not save planning");
          });
      capture(t, screen, dir, size + "-listing");
      TagDetailChecks.ui(
          t,
          () -> {
            p.photoHistory(4800, 4800, 4800);
            p.update(4800, 4800);
            refresh.run();
            require(
                p.getPhoto().getStage() == ImportProgress.PhotoStage.HISTORY,
                "legacy callback preserves rich phase");
            String text = ImportProgressPresentation.current().text();
            require(
                text.contains("履歴を確認中")
                    && text.contains("保存済み 4800件")
                    && !text.contains("新規保存 4800"),
                "known count is history");
            LibraryTabs tabs =
                new LibraryTabs(activity, false, true, ignored -> {}, () -> {}, () -> {});
            tabs.setCameraState(
                true,
                "Synthetic SD",
                true,
                4800,
                4800,
                false,
                ImportProgressPresentation.current());
            require(
                ViewCompat.getStateDescription(tabs.destinationView(2))
                    .toString()
                    .contains("履歴を確認中"),
                "tab AX shares phase");
            require(!tabs.getBadge(3).hasNumber(), "history is not numbered save badge");
            tabs.setEnabled(false);
            require(!tabs.destinationView(2).performLongClick(), "selection blocks quick import");
          });
      capture(t, screen, dir, size + "-history-4800");
      TagDetailChecks.ui(
          t,
          () -> {
            p.photoContent(0, 0, 0, 0, 0, 0);
            p.photoTerminal("complete", "完了");
            refresh.run();
            String text = ImportProgressPresentation.current().text();
            require(
                text.contains("新規保存 0件") && text.contains("保存済み 4800件") && text.contains("読取 0 B"),
                "4800 known, no reads and no new saves are distinct");
          });
      capture(t, screen, dir, size + "-known-4800-zero-saved");
      TagDetailChecks.ui(
          t,
          () -> {
            p.begin("Synthetic SD");
            p.photoHistory(4802, 4802, 4800);
            p.photoContent(0, 2, 0, 0, -1, -1);
            refresh.run();
            String text = ImportProgressPresentation.current().text();
            require(
                text.contains("確認・取り込み中")
                    && text.contains("要確認 0 / 2件")
                    && text.contains("新規保存 0件"),
                "two candidates not planned new saves");
            require(!text.contains("読取"), "unknown bytes not zero");
          });
      capture(t, screen, dir, size + "-content-two");
      checkPhotoProgress(t, activity, dir, refresh);
      try (var file = new SdFileProgress(SdFileProgress.Phase.VIDEO, 4L << 30, 1)) {
        file.advance(1L << 30);
        TagDetailChecks.ui(
            t,
            () -> {
              refresh.run();
              var summary = ImportProgressPresentation.current();
              require(
                  summary.filePercent == 25
                      && summary.secondary.contains("1件目")
                      && summary.primary.contains("動画を転送中")
                      && summary.primary.contains("25%")
                      && summary.secondary.contains("1024.0 MiB / 4096.0 MiB")
                      && summary.done == 0
                      && summary.total == 2,
                  "video advances independently of file count");
            });
        capture(t, screen, dir, "video-copy");
        var updated = new AtomicBoolean();
        Runnable observer =
            () -> {
              var progress = ImportProgressPresentation.current();
              updated.set(
                  progress.done == 0 && progress.total == 2 && progress.primary.contains("50%"));
            };
        p.addListener(observer);
        try {
          file.advance(1L << 30);
          p.fileProgressChanged();
          require(updated.get(), "gallery observes file progress without item completion");
        } finally {
          p.removeListener(observer);
        }
      }
      try (var file = new SdFileProgress(SdFileProgress.Phase.VERIFY, 4L << 30, 1)) {
        TagDetailChecks.ui(
            t,
            () -> {
              refresh.run();
              require(
                  ImportProgressPresentation.current().accessibility().contains("転送した動画を照合中　0%"),
                  "verification starts at zero");
            });
        file.advance(3L << 30);
        TagDetailChecks.ui(t, refresh);
        TagDetailChecks.ui(
            t,
            () -> {
              android.widget.ProgressBar bar =
                  activity.getWindow().getDecorView().findViewWithTag("sd-file-progress");
              require(bar.isShown() && bar.getProgress() == 75, "verification progress bar");
            });
        capture(t, screen, dir, "video-verify");
      }
      require(SdFileProgress.current() == null, "no stale file after scope exits");
      TagDetailChecks.ui(
          t,
          () -> {
            p.photoContent(1, 20, 1, 0, 4096, 4096);
            refresh.run();
          });
      capture(t, screen, dir, size + "-stable-content");
      TagDetailChecks.ui(
          t,
          () -> {
            p.photoSaving(1);
            refresh.run();
          });
      capture(t, screen, dir, size + "-stable-saving");
      checkReturn(t, activity, p);
      TagDetailChecks.ui(
          t,
          () -> {
            for (int i = 1; i <= 20; i++) {
              p.photoContent(i, 20, i, 0, i * 4096L, i * 4096L);
              refresh.run();
              var content = ImportProgressPresentation.current();
              p.photoSaving(i);
              refresh.run();
              var saving = ImportProgressPresentation.current();
              require(
                  content.primary.equals(saving.primary),
                  "per-photo saving must not replace processing heading");
              require(
                  content.secondary.equals(saving.secondary),
                  "per-photo saving must retain counter fields");
              require(
                  saving.done == content.done && saving.total == 20,
                  "per-photo saving retains progress denominator");
              var bar = (android.widget.ProgressBar) control(activity, "progress");
              require(
                  !bar.isIndeterminate() && bar.getMax() == 20 && bar.getProgress() == i,
                  "per-photo saving must not toggle progress mode");
            }
          });
      TagDetailChecks.ui(
          t,
          () -> {
            p.photoContent(2, 2, 0, 2, 4096, 0);
            p.photoTerminal("complete", "完了");
            p.finish("完了");
            refresh.run();
            require(
                ImportProgressPresentation.current().text().contains("新規保存 0件"),
                "unchanged import saves zero");
            require(
                ImportProgressPresentation.current().text().contains("保存済み 4802件"),
                "known and content matches retained");
          });
      capture(t, screen, dir, size + "-zero-saved");
      TagDetailChecks.ui(
          t,
          () -> {
            p.begin("Synthetic SD");
            require(p.getPhoto() == null, "begin resets rich snapshot");
            p.photoContent(1, 2, 1, 0, 4096, 4096);
            p.requestStop();
            p.finish("中止");
            refresh.run();
            require(
                p.getPhoto().getStage() == ImportProgress.PhotoStage.CANCELLED,
                "finish cannot turn cancel into completion");
            require(
                ImportProgressPresentation.current().text().contains("新規保存 1件"),
                "cancel retains actual saves");
          });
      capture(t, screen, dir, size + "-cancelled");
      TagDetailChecks.ui(
          t,
          () -> {
            p.connecting("接続中");
            p.begin("Synthetic SD");
            p.photoContent(1, 2, 0, 0, 4096, -1);
            p.photoTerminal("failed", "合成エラー");
            p.finish("合成エラー");
            refresh.run();
            require(
                p.getPhoto().getStage() == ImportProgress.PhotoStage.FAILED,
                "finish retains failure");
            require(
                ((TextView)
                        activity.getWindow().getDecorView().findViewWithTag("camera-import-stage"))
                    .getText()
                    .toString()
                    .contains("失敗"),
                "failure visible");
          });
      capture(t, screen, dir, size + "-failed");
      TagDetailChecks.ui(
          t,
          () -> {
            String guidance = "Androidで写真の登録を確認できません。カードを接続したまま少し待って、もう一度取り込んでください";
            p.connecting("接続中");
            p.begin("Synthetic SD");
            p.photoContent(0, 2, 0, 0, 0, 0);
            p.photoTerminal("failed", "");
            p.finish(guidance);
            refresh.run();
            var stage =
                (TextView)
                    activity.getWindow().getDecorView().findViewWithTag("camera-import-stage");
            String rendered = stage.getText().toString();
            require(
                stage.isShown() && rendered.contains(guidance),
                "Index registration guidance is fully present in the visible stage");
            require(
                !rendered.contains("選び直"),
                "Index registration guidance does not ask to reselect the folder");
          });
      capture(t, screen, dir, size + "-index-pending");
      TagDetailChecks.ui(
          t,
          () -> {
            String guidance = "SDカードに写真がありますが、一覧を確認できません。取り込み元のカードを接続し直してください。";
            p.connecting("接続中");
            p.begin("Synthetic SD");
            p.photoListing(0, -1);
            p.photoTerminal("failed", "");
            p.finish(guidance);
            refresh.run();
            var stage =
                (TextView)
                    activity.getWindow().getDecorView().findViewWithTag("camera-import-stage");
            String rendered = stage.getText().toString();
            require(
                stage.isShown()
                    && rendered.contains(guidance)
                    && !rendered.contains("取り込める写真がありません"),
                "contradicted listing gives source reconnect guidance without confirming zero");
          });
      capture(t, screen, dir, size + "-inconsistent-sd-list");
      TagDetailChecks.ui(
          t,
          () -> {
            String guidance = "SDカードを接続したまま、Androidへの登録を待ってから、もう一度取り込んでください。";
            p.begin("Synthetic SD");
            p.photoHistory(1299, 1299, 327);
            p.photoContent(971, 972, 971, 0, 4096, 4096, 1);
            p.photoTerminal("index_pending", guidance);
            p.finish(guidance);
            refresh.run();
            var stage =
                (TextView)
                    activity.getWindow().getDecorView().findViewWithTag("camera-import-stage");
            var counts =
                (TextView)
                    activity.getWindow().getDecorView().findViewWithTag("camera-import-counts");
            String rendered = counts.getText().toString();
            require(
                stage.isShown()
                    && "Androidへの登録待ち".contentEquals(stage.getText())
                    && counts.isShown()
                    && rendered.contains(guidance),
                "partial completion explains Android registration and retry");
            require(
                rendered.contains("新規保存 971件")
                    && rendered.contains("保存済み 327件")
                    && rendered.contains("登録待ち 1件"),
                "three distinct partial outcomes");
            require(!p.getActive(), "partial result can be retried");
          });
      capture(t, screen, dir, size + "-partial-index-pending");
      TagDetailChecks.ui(
          t,
          () -> {
            p.begin("Synthetic SD");
            p.photoHistory(1299, 1299, 1297, true);
            p.photoContent(2, 2, 1, 1, 4096, 4096, 0);
            p.photoTerminal("complete", "1枚追加");
            refresh.run();
            var counts =
                (TextView)
                    activity.getWindow().getDecorView().findViewWithTag("camera-import-counts");
            String rendered = counts.getText().toString();
            require(
                counts.isShown()
                    && rendered.contains("取り込み履歴あり 1297件")
                    && rendered.contains("内容一致 1件")
                    && rendered.contains("新規保存 1件"),
                "historical matches, verified content matches and new writes stay separate on screen");
          });
      capture(t, screen, dir, size + "-sd-history-matches");
      TagDetailChecks.ui(
          t,
          () -> {
            p.connecting("接続中");
            p.begin("Synthetic SD");
            p.photoHistory(4802, 4802, 4800);
            p.photoContent(1, 2, 1, 0, 4096, 4096);
            p.photoTerminal("failed", "試行の合成エラー");
            p.waiting("カメラの再接続を待っています");
            refresh.run();
            require(
                p.getActive() && p.getWaiting() && !p.getStopRequested(),
                "retry retains active cancellable operation");
            var presentation = ImportProgressPresentation.current();
            require(
                presentation.primary.equals("カメラの再接続を待っています"),
                "retry message supersedes prior failed rich phase");
            require(
                presentation.secondary.contains("新規保存 1件")
                    && !presentation.secondary.contains("新規保存 0件"),
                "retry retains published actual saves");
            require(
                presentation.total < 0,
                "retry uses indeterminate progress instead of prior failed attempt total");
            require(
                control(activity, "stop").getVisibility() == View.VISIBLE
                    && control(activity, "stop").isEnabled(),
                "retry exposes enabled stop");
            require(
                control(activity, "run").getVisibility() == View.GONE,
                "retry cannot start a second operation");
            p.attempting("カメラに再接続しています");
            refresh.run();
            require(
                ImportProgressPresentation.current().primary.equals("カメラに再接続しています"),
                "attempt message supersedes prior snapshot");
          });
      capture(t, screen, dir, size + "-retry-wait");
      TagDetailChecks.ui(
          t,
          () -> {
            // The service republishes operation-wide counters after a retry starts scanning.
            p.begin("Synthetic SD");
            p.photoHistory(4802, 4802, 4800);
            p.photoContent(2, 2, 2, 0, 8192, 8192);
            p.photoTerminal("complete", "完了");
            refresh.run();
            require(
                ImportProgressPresentation.current().text().contains("新規保存 2件"),
                "retry success displays cumulative actual saves");
            require(!p.getActive() && !p.getWaiting(), "overall success ends retry ownership");
          });
      capture(t, screen, dir, size + "-retry-success");
      TagDetailChecks.ui(
          t,
          () -> {
            p.connecting("接続中");
            p.begin("Synthetic SD");
            p.photoContent(1, 2, 1, 0, 4096, 4096);
            p.requestStop();
            p.waiting("再接続待ち");
            p.attempting("再接続中");
            refresh.run();
            require(p.getStopRequested(), "retry never clears concurrent stop");
            require(
                ImportProgressPresentation.current().primary.contains("中止しています"),
                "concurrent stop remains visible");
            require(
                !control(activity, "stop").isEnabled()
                    && control(activity, "run").getVisibility() == View.GONE,
                "stopping operation blocks duplicate start");
            p.photoTerminal("cancelled", "中止");
            p.waiting("再接続待ち");
            p.attempting("再接続中");
            require(
                !p.getActive() && !p.getWaiting(), "stopped terminal operation is never revived");
            p.connecting("接続中");
            p.begin("Synthetic SD");
            p.photoTerminal("cancelled", "中止");
            p.waiting("再接続待ち");
            require(
                !p.getActive(), "explicit cancelled result cannot be revived without stop flag");
          });
      return "PASS synthetic listing unknown total, 4800 known history, two content candidates, zero actual saves, bytes unknown, cancel/failure, index registration guidance, failed attempt/retry/cumulative success and concurrent stop, 20 alternating content/save events keep heading/counters/progress stable, shared tab AX and selection lock; native captures "
          + size
          + ". No physical USB/TalkBack verification.";
    } finally {
      if (screen != null) {
        CameraImportActivity activity = screen;
        t.runOnMainSync(activity::finish);
        t.waitForIdleSync();
      }
      t.runOnMainSync(
          () -> {
            for (var entry : before.entrySet())
              try {
                entry.getKey().set(null, entry.getValue());
              } catch (Exception e) {
                throw new AssertionError(e);
              }
          });
    }
  }

  private static void checkPhotoProgress(
      Instrumentation t, CameraImportActivity activity, File dir, Runnable refresh)
      throws Exception {
    var root = activity.getWindow().getDecorView();
    android.widget.ProgressBar bar = root.findViewWithTag("sd-file-progress");
    var stop = control(activity, "stop");
    var baseline = ImportProgressPresentation.current();
    int stopTop = stop.getTop();
    try (var photo = new SdFileProgress(SdFileProgress.Phase.PHOTO, 4L << 20, 1)) {
      photo.advance(1L << 20);
      // Pass the previous 500 ms cutoff before sampling the short transfer.
      SystemClock.sleep(650);
      TagDetailChecks.ui(
          t,
          () -> {
            refresh.run();
            require(
                bar.getVisibility() == View.INVISIBLE
                    && ImportProgressPresentation.current().text().equals(baseline.text()),
                "quick photo keeps batch presentation and reserves the bar");
          });
      capture(t, activity, dir, "photo-quick");
      awaitUi(t, () -> SdFileProgress.current() != null, "long photo detail available");
      TagDetailChecks.ui(t, refresh);
      capture(t, activity, dir, "photo-long");
      TagDetailChecks.ui(
          t,
          () -> {
            var shown = ImportProgressPresentation.current();
            require(
                shown.primary.equals(baseline.primary)
                    && shown.accessibility().contains("1件目 · 25% · 1.0 MiB / 4.0 MiB")
                    && bar.isShown()
                    && bar.getProgress() == 25
                    && stop.getTop() == stopTop,
                "slow photo shows bytes and percent without moving controls");
          });
    }
    try (var next = new SdFileProgress(SdFileProgress.Phase.PHOTO, 4L << 20, 2)) {
      next.advance(1024);
      TagDetailChecks.ui(t, refresh);
      capture(t, activity, dir, "photo-next");
      TagDetailChecks.ui(
          t,
          () -> {
            require(
                bar.getVisibility() == View.INVISIBLE
                    && stop.getTop() == stopTop
                    && baseline
                        .accessibility()
                        .contentEquals(control(activity, "progress").getContentDescription()),
                "next photo clears stale progress and keeps the stop button in place");
          });
    }
  }

  private static void checkReturn(
      Instrumentation t, CameraImportActivity activity, ImportProgress p) {
    var task =
        activity.getSystemService(ActivityManager.class).getAppTasks().stream()
            .filter(item -> item.getTaskInfo().taskId == activity.getTaskId())
            .findFirst()
            .orElseThrow();
    t.runOnMainSync(() -> require(activity.moveTaskToBack(true), "background import task"));
    awaitUi(
        t,
        () -> activity.getLifecycle().getCurrentState() == Lifecycle.State.CREATED,
        "import screen stopped");
    p.photoContent(2, 20, 2, 0, 8192, 8192);
    task.moveToFront();
    awaitCount(t, activity, p, 2);
    p.photoContent(3, 20, 3, 0, 12288, 12288);
    awaitCount(t, activity, p, 3);
  }

  private static void awaitCount(
      Instrumentation t, CameraImportActivity activity, ImportProgress p, int count) {
    awaitUi(
        t,
        () -> {
          TextView counts =
              activity.getWindow().getDecorView().findViewWithTag("camera-import-counts");
          return activity.getLifecycle().getCurrentState() == Lifecycle.State.RESUMED
              && p.getActive()
              && !p.getStopRequested()
              && counts != null
              && counts.isShown()
              && counts.getText().toString().contains("新規保存 " + count + "件");
        },
        "automatic progress after return: " + count);
  }

  private static void awaitUi(Instrumentation t, BooleanSupplier condition, String message) {
    long deadline = SystemClock.elapsedRealtime() + 10000;
    var ready = new AtomicBoolean();
    do {
      t.runOnMainSync(() -> ready.set(condition.getAsBoolean()));
      if (ready.get()) return;
      SystemClock.sleep(50);
    } while (SystemClock.elapsedRealtime() < deadline);
    throw new AssertionError(message);
  }

  private static void capture(Instrumentation t, CameraImportActivity screen, File dir, String name)
      throws Exception {
    ConsistencyLayoutChecks.captureHardware(
        t, screen, screen.getWindow().getDecorView(), dir, "import-progress-" + name);
    if (name.endsWith("-stable-content")
        || name.endsWith("-stable-saving")
        || name.endsWith("-index-pending")) {
      android.graphics.Bitmap full = t.getUiAutomation().takeScreenshot();
      require(full != null, "composed full display capture available");
      try (java.io.FileOutputStream out =
          new java.io.FileOutputStream(new File(dir, "import-progress-" + name + "-full.png"))) {
        full.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out);
      } finally {
        full.recycle();
      }
    }
  }

  private static View control(CameraImportActivity activity, String name) {
    try {
      Field field = CameraImportActivity.class.getDeclaredField(name);
      field.setAccessible(true);
      return (View) field.get(activity);
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private static void require(boolean value, String message) {
    if (!value) throw new AssertionError(message);
  }
}
