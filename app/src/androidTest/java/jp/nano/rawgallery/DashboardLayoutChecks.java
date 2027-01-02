package jp.nano.rawgallery;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.text.format.Formatter;
import android.util.DisplayMetrics;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.lang.reflect.*;
import java.util.List;

/**
 * Synthetic display captures. Overrides only this process's resources, restores them in finally.
 */
final class DashboardLayoutChecks {
  static String run(Instrumentation t) throws Exception {
    String file = "dashboard-layout-" + java.util.UUID.randomUUID();
    SharedPreferences p = t.getTargetContext().getSharedPreferences(file, 0);
    DashboardActivity a =
        (DashboardActivity)
            t.startActivitySync(
                new Intent(t.getTargetContext(), DashboardActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    Configuration original = new Configuration(a.getResources().getConfiguration());
    DisplayMetrics originalMetrics = new DisplayMetrics();
    originalMetrics.setTo(a.getResources().getDisplayMetrics());
    File output = new File(a.getCacheDir(), "dashboard-checks");
    output.mkdirs();
    int captures = 0;
    StringBuilder measured = new StringBuilder();
    try {
      onMain(
          t,
          () -> {
            a.onPause();
            a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
          });
      String[] cases = {
        "unknown",
        "running",
        "stages",
        "inventory",
        "unavailable",
        "thermal",
        "space",
        "lost",
        "waiting",
        "transfer",
        "paused",
        "partial",
        "complete",
        "zero",
        "failed",
        "unmeasured-failed",
        "read-fail-prior",
        "read-fail-first"
      };
      for (int width : new int[] {320, 400})
        for (float scale : new float[] {1f, 1.3f}) {
          onMain(
              t,
              () -> {
                configure(a, (View) get(a, "root"), original, originalMetrics, width, scale);
                ((TextView) get(a, "heading"))
                    .setTextSize(
                        android.util.TypedValue.COMPLEX_UNIT_PX,
                        android.util.TypedValue.applyDimension(
                            android.util.TypedValue.COMPLEX_UNIT_SP,
                            22,
                            a.getResources().getDisplayMetrics()));
                measured
                    .append(width)
                    .append("/")
                    .append(scale)
                    .append(" headingPx=")
                    .append(((TextView) get(a, "heading")).getTextSize())
                    .append("; ");
              });
          for (String kind : cases) {
            DashboardObservation value = sample(p, kind);
            onMain(
                t,
                () -> {
                  var scan = new GalleryProgress.Run(GalleryProgress.Stage.FOLDERS);
                  scan.update(GalleryProgress.Stage.FOLDERS, 19857, -1);
                  if (kind.equals("unavailable")) {
                    scan.incomplete();
                    scan.close();
                  }
                  a.scanSource =
                      () -> kind.equals("running") || kind.equals("unavailable") ? scan : null;
                  var verification = new GalleryProgress.Run(GalleryProgress.Stage.RECOVERY);
                  verification.recovered(12, 3);
                  a.recoverySource =
                      () -> kind.equals("complete") || kind.equals("running") ? verification : null;
                  var preview = new GalleryProgress.Run(GalleryProgress.Stage.INVENTORY);
                  preview.update(
                      kind.equals("inventory")
                          ? GalleryProgress.Stage.INVENTORY
                          : GalleryProgress.Stage.PREPARING,
                      kind.equals("inventory") ? 1245 : 7,
                      1378);
                  a.previewSource =
                      () -> kind.equals("inventory") || kind.equals("stages") ? preview : null;
                  a.modelStatus = () -> kind.equals("stages") ? "鳥の検出モデルのダウンロード待ち" : "";
                  set(a, "observation", value);
                  set(a, "detail", -1);
                  invoke(a, "screen");
                  ((ScrollView) get(a, "scroll")).scrollTo(0, 0);
                });
            t.waitForIdleSync();
            Thread.sleep(120);
            onMain(
                t,
                () -> {
                  View content = (View) get(a, "content");
                  checkBounds(content);
                  checkStatus(content, kind);
                });
            capture(t, output, width + "-" + scale + "-" + kind + ".png");
            captures++;
            if (kind.equals("stages")) {
              ScrollView scroll = (ScrollView) get(a, "scroll");
              for (int index : new int[] {0, 2}) {
                View card = ((View[]) get(a, "cards"))[index];
                onMain(t, () -> scroll.scrollTo(0, card.getTop()));
                t.waitForIdleSync();
                Thread.sleep(100);
                onMain(
                    t,
                    () -> {
                      StringBuilder visible = new StringBuilder();
                      collectText(card, visible);
                      if (index == 2
                          && (!visible.toString().contains(a.modelStatus.get())
                              || !card.getContentDescription()
                                  .toString()
                                  .contains(a.modelStatus.get())))
                        throw new AssertionError("model status missing");
                      if (index == 2) {
                        if (visible.toString().contains("残り約")
                            || card.getContentDescription().toString().contains("残り約"))
                          throw new AssertionError("model wait with ETA");
                      } else if (!visible.toString().contains("再試行の時間は未定")
                          || !card.getContentDescription().toString().contains("再試行の時間は未定")
                          || visible.toString().contains("枚/分")
                          || !visible.toString().contains("残り約")
                          || !card.getContentDescription().toString().contains("残り約"))
                        throw new AssertionError(
                            "stage ETA missing from display or accessible description");
                    });
                capture(t, output, width + "-" + scale + "-stage" + index + ".png");
                captures++;
              }
            }
            if (kind.equals("running")) {
              var scroll = (ScrollView) get(a, "scroll");
              onMain(t, () -> scroll.scrollTo(0, scroll.getChildAt(0).getHeight()));
              t.waitForIdleSync();
              onMain(
                  t,
                  () -> {
                    var diagnostic = AlbumTagEntryChecks.button(scroll, "診断記録");
                    var bounds = new android.graphics.Rect();
                    if (diagnostic == null
                        || !diagnostic.getGlobalVisibleRect(bounds)
                        || bounds.height() != diagnostic.getHeight()
                        || bounds.width() != diagnostic.getWidth())
                      throw new AssertionError(
                          "diagnostic button not fully visible after scrolling");
                  });
            }
          }
          for (int detail = 0; detail < 3; detail++) {
            final int index = detail;
            DashboardObservation value = sample(p, "stages");
            onMain(
                t,
                () -> {
                  a.previewSource = () -> null;
                  set(a, "observation", value);
                  set(a, "detail", index);
                  invoke(a, "screen");
                  ((ScrollView) get(a, "scroll")).scrollTo(0, 0);
                });
            t.waitForIdleSync();
            Thread.sleep(120);
            onMain(t, () -> checkBounds((View) get(a, "content")));
            capture(t, output, width + "-" + scale + "-detail" + detail + ".png");
            captures++;
          }
        }
      onMain(
          t,
          () -> {
            a.getResources().updateConfiguration(original, originalMetrics);
            set(a, "detail", -1);
            invoke(a, "screen");
          });
      if (!StorageUsage.read(t.getTargetContext(), () -> false).device().known())
        throw new AssertionError("internal storage capacity unavailable");
      captures += storageCaptures(t, a, output, original, originalMetrics, 400, 1f);
      captures += storageCaptures(t, a, output, original, originalMetrics, 320, 1.3f);
      return "PASS "
          + measured
          + captures
          + " synthetic real-device captures: 18 list states + 2 stage captures + 3 details at 320/400dp and font 1/1.3, plus connected and disconnected storage at 400/1.0 and 320/1.3 and photo review waiting, results, filter choices, filtered and dense grids, zoom, groups and comparison at normal and narrow widths. Child horizontal bounds checked. Visual and TalkBack review separate. Output "
          + output
          + "\n";
    } finally {
      onMain(
          t,
          () -> {
            a.getResources().updateConfiguration(original, originalMetrics);
            a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            a.finish();
          });
      p.edit().clear().commit();
      t.getTargetContext().deleteSharedPreferences(file);
    }
  }

  private static void configure(
      Activity a,
      View root,
      Configuration original,
      DisplayMetrics originalMetrics,
      int width,
      float scale) {
    Configuration configuration = new Configuration(original);
    configuration.fontScale = scale;
    configuration.screenWidthDp = width;
    DisplayMetrics metrics = new DisplayMetrics();
    metrics.setTo(originalMetrics);
    metrics.scaledDensity = metrics.density * scale;
    a.getResources().updateConfiguration(configuration, metrics);
    ViewGroup.LayoutParams params = root.getLayoutParams();
    params.width = GalleryUi.dp(a, width);
    root.setLayoutParams(params);
  }

  private static int storageCaptures(
      Instrumentation t,
      DashboardActivity dashboard,
      File output,
      Configuration original,
      DisplayMetrics metrics,
      int width,
      float scale)
      throws Exception {
    var monitor = t.addMonitor(StorageUsageActivity.class.getName(), null, false);
    StorageUsageActivity opened = null;
    try {
      onMain(
          t,
          () -> {
            Button entry =
                AlbumTagEntryChecks.button(dashboard.getWindow().getDecorView(), "ストレージ");
            if (entry == null || !entry.performClick()) throw new AssertionError("storage entry");
          });
      opened = (StorageUsageActivity) t.waitForMonitorWithTimeout(monitor, 6000);
      if (opened == null) throw new AssertionError("storage screen did not open");
      StorageUsageActivity screen = opened;
      AlbumTagEntryChecks.waitFor(t, "storage window focus", screen::hasWindowFocus);
      ViewGroup content = screen.findViewById(android.R.id.content);
      ScrollView scroll = (ScrollView) ((ViewGroup) content.getChildAt(0)).getChildAt(0);
      onMain(
          t,
          () -> {
            // The heading, status and reload action are inflated before the first refresh.
            float previousDensity = screen.getResources().getDisplayMetrics().scaledDensity;
            configure(screen, content.getChildAt(0), original, metrics, width, scale);
            ViewGroup column = (ViewGroup) scroll.getChildAt(0);
            for (int i = 0; i < column.getChildCount(); i++) {
              if (column.getChildAt(i) instanceof TextView text)
                text.setTextSize(text.getTextSize() / previousDensity);
            }
            screen.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
          });
      int captures = 0;
      for (boolean connected : new boolean[] {true, false}) {
        StorageUsage sample = storageSample(connected);
        onMain(
            t,
            () -> {
              scroll.scrollTo(0, 0);
              screen.source = stopped -> sample;
              if (connected) screen.refresh();
              else {
                Button reload = AlbumTagEntryChecks.button(content, "再読み込み");
                if (reload == null || !reload.performClick())
                  throw new AssertionError("storage reload");
              }
            });
        String state = connected ? "connected" : "disconnected";
        AlbumTagEntryChecks.waitFor(
            t,
            "storage render " + state,
            () -> {
              View marker = SyncControlChecks.find(content, connected ? "2026年12月" : "未接続");
              return screen.hasWindowFocus() && marker != null && marker.isLaidOut();
            });
        onMain(t, () -> checkStorage(content, sample));
        String name = width + "-" + scale + "-storage-" + state;
        storageFrame(t, scroll, false);
        capture(t, output, name + ".png");
        if (connected) {
          storageFrame(t, scroll, false, true);
          capture(t, output, name + "-middle.png");
        }
        storageFrame(t, scroll, true);
        capture(t, output, name + "-bottom.png");
        captures += connected ? 3 : 2;
        if (connected && width == 400) {
          storageFrame(t, scroll, false);
          PhotoReviewChecks.run(t, screen, output);
          captures += 10;
        }
        if (connected) {
          spaceReview(t, screen, output, original, metrics, width, scale);
          captures += width == 400 ? 9 : 6;
        }
      }
      return captures;
    } finally {
      t.removeMonitor(monitor);
      StorageUsageActivity screen = opened;
      onMain(
          t,
          () -> {
            if (screen != null) {
              screen.getResources().updateConfiguration(original, metrics);
              screen.finish();
            }
          });
      if (screen != null)
        AlbumTagEntryChecks.waitFor(t, "return to dashboard", dashboard::hasWindowFocus);
    }
  }

  private static void spaceReview(
      Instrumentation t,
      StorageUsageActivity parent,
      File output,
      Configuration original,
      DisplayMetrics metrics,
      int width,
      float scale)
      throws Exception {
    var monitor = t.addMonitor(E2SpaceActivity.class.getName(), null, false);
    E2SpaceActivity opened = null;
    try {
      onMain(t, () -> parent.startActivity(new Intent(parent, E2SpaceActivity.class)));
      opened = (E2SpaceActivity) t.waitForMonitorWithTimeout(monitor, 6000);
      if (opened == null) throw new AssertionError("release review did not open");
      var screen = opened;
      var root = screen.getWindow().getDecorView();
      AlbumTagEntryChecks.waitFor(
          t,
          "empty review",
          () -> screen.hasWindowFocus() && AlbumTagEntryChecks.button(root, "もう一度確認") != null);
      var items = new java.util.ArrayList<E2Space.Item>();
      var photos = new java.util.ArrayList<E2Space.Verified>();
      for (int i = 0; i < 6; i++) {
        var source = new File(output, "day-test-" + i + ".jpg");
        try (var input =
            t.getContext()
                .getAssets()
                .open(i % 2 == 0 ? "bird-review/bird.jpg" : "bird-review/empty.jpg")) {
          java.nio.file.Files.copy(
              input, source.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        long date = 1700000000000L + i * 60000L;
        var photo =
            new PhotoRepository.Photo(
                android.net.Uri.fromFile(source),
                "P108000" + (i == 3 ? 1 : i) + ".JPG",
                i == 3 ? "Pictures/CardB/" : "Pictures/CameraSync/",
                source.length(),
                source.lastModified() / 1000,
                date);
        photos.add(new E2Space.Verified(photo, java.nio.file.Files.readAllBytes(source.toPath())));
        items.add(new E2Space.Item(null, photo, "fixture" + i, date));
      }
      var work = new E2Space(screen, "abcd-1234", "sample-photos", false);
      if (width == 400) {
        onMain(
            t,
            () -> {
              screen.showList(work, items);
              var all = AlbumTagEntryChecks.button(root, "古い順に6枚選ぶ");
              if (all == null || !all.performClick())
                throw new AssertionError("choose oldest photos");
            });
        ConsistencyLayoutChecks.frame(t, root);
        capture(t, output, "e2-space-choice.png");
        onMain(
            t,
            () -> {
              if (AlbumTagEntryChecks.button(root, "選んだ写真を照合") == null)
                throw new AssertionError("selection failed");
              var omitted =
                  new PhotoRepository.Photo(
                      android.net.Uri.EMPTY, "P1080006.JPG", "Pictures/CameraSync/", 1000, 1, 1);
              screen.showVerified(work, photos, List.of(omitted));
            });
        ConsistencyLayoutChecks.frame(t, root);
        onMain(
            t,
            () -> {
              ListView rows = ExpressiveUiChecks.find(root, ListView.class);
              if (rows == null || rows.getChildCount() == 0)
                throw new AssertionError("verified list missing");
              rows.performItemClick(rows.getChildAt(0), 0, 0);
            });
        capture(t, output, "e2-space-verified.png");
        onMain(t, () -> AlbumTagEntryChecks.button(root, "対象外の写真を確認").performClick());
        AlbumTagEntryChecks.waitFor(t, "omitted photos", () -> !screen.hasWindowFocus());
        t.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        AlbumTagEntryChecks.waitFor(t, "close omitted photos", screen::hasWindowFocus);
        onMain(t, () -> AlbumTagEntryChecks.button(root, "解放の確認へ").performClick());
        AlbumTagEntryChecks.waitFor(t, "manual confirmation", () -> !screen.hasWindowFocus());
        t.waitForIdleSync();
        android.os.SystemClock.sleep(300);
        capture(t, output, "e2-space-confirm.png");
        t.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        AlbumTagEntryChecks.waitFor(t, "cancel manual confirmation", screen::hasWindowFocus);
        if (work.removed != 0) throw new AssertionError("cancel removed photos");
        onMain(
            t,
            () -> {
              screen.showVerified(work, List.of(), List.of(photos.get(0).photo()));
              if (AlbumTagEntryChecks.button(root, "解放の確認へ") != null
                  || !AlbumTagEntryChecks.button(root, "対象外の写真を確認").performClick())
                throw new AssertionError("all omitted must only allow review");
            });
        AlbumTagEntryChecks.waitFor(t, "all photos omitted", () -> !screen.hasWindowFocus());
        t.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        AlbumTagEntryChecks.waitFor(
            t,
            "close all omitted photos",
            () -> screen.hasWindowFocus() && get(screen, "dialog") == null);
      }
      ViewGroup content = screen.findViewById(android.R.id.content);
      var day = new E2Space(screen, "abcd-1234", "sample-photos", true);
      String prefix = "e2-day-" + width + "-";
      onMain(
          t,
          () -> {
            ViewGroup column = (ViewGroup) content.getChildAt(0);
            float previous = screen.getResources().getDisplayMetrics().scaledDensity;
            configure(screen, column, original, metrics, width, scale);
            for (int n = 0; n < column.getChildCount(); n++) {
              if (column.getChildAt(n) instanceof TextView text)
                text.setTextSize(text.getTextSize() / previous);
            }
            screen.showList(work, List.of());
            if (AlbumTagEntryChecks.button(root, "最も古い撮影日から確認") == null)
              throw new AssertionError("missing explicit day entry");
          });
      ConsistencyLayoutChecks.frame(t, root);
      capture(t, output, prefix + "entry.png");
      onMain(
          t,
          () -> {
            screen.showList(day, items);
            var rows = ExpressiveUiChecks.find(root, ListView.class);
            if (!rows.getItemAtPosition(1).toString().contains("CameraSync/")
                || !rows.getItemAtPosition(3).toString().contains("CardB/"))
              throw new AssertionError("same-name originals need a folder");
            if (AlbumTagEntryChecks.button(root, "通常の候補に戻る") == null)
              throw new AssertionError("missing normal mode entry");
          });
      ConsistencyLayoutChecks.frame(t, root);
      awaitPhoto(t, root);
      capture(t, output, prefix + "list.png");
      onMain(
          t,
          () -> {
            if (!AlbumTagEntryChecks.button(root, "古い順に6枚選ぶ").performClick()
                || AlbumTagEntryChecks.button(root, "選んだ写真を照合") == null)
              throw new AssertionError("day selection");
          });
      ConsistencyLayoutChecks.frame(t, root);
      capture(t, output, prefix + "choice.png");
      onMain(t, () -> screen.showVerified(day, photos, List.of()));
      ConsistencyLayoutChecks.frame(t, root);
      awaitPhoto(t, root);
      capture(t, output, prefix + "verified.png");
      onMain(t, () -> AlbumTagEntryChecks.button(root, "解放の確認へ").performClick());
      AlbumTagEntryChecks.waitFor(t, "day confirmation", () -> !screen.hasWindowFocus());
      t.waitForIdleSync();
      android.os.SystemClock.sleep(300);
      capture(t, output, prefix + "confirm.png");
      t.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
      AlbumTagEntryChecks.waitFor(
          t,
          "cancel day confirmation and drop the batch dialog",
          () -> screen.hasWindowFocus() && get(screen, "dialog") == null);
      if (day.removed != 0) throw new AssertionError("cancel removed photos");
      onMain(
          t,
          () -> {
            day.removed = 6;
            day.freed = photos.stream().mapToLong(row -> row.photo().size).sum();
            screen.complete(day);
            if (AlbumTagEntryChecks.button(root, "次の候補を確認") == null
                || AlbumTagEntryChecks.button(root, "解放の確認へ") != null)
              throw new AssertionError("next batch requires review");
          });
      ConsistencyLayoutChecks.frame(t, root);
      capture(t, output, prefix + "complete.png");
    } finally {
      t.removeMonitor(monitor);
      if (opened != null) {
        var closing = opened;
        onMain(
            t,
            () -> {
              closing.getResources().updateConfiguration(original, metrics);
              closing.finish();
            });
      }
      AlbumTagEntryChecks.waitFor(t, "back from space review", parent::hasWindowFocus);
    }
  }

  private static void awaitPhoto(Instrumentation t, View root) throws Exception {
    AlbumTagEntryChecks.waitFor(
        t,
        "first storage preview",
        () -> {
          var list = ExpressiveUiChecks.find(root, ListView.class);
          return list != null
              && list.getChildCount() > 0
              && list.getChildAt(0) instanceof TextView row
              && row.getCompoundDrawablesRelative()[0]
                  instanceof android.graphics.drawable.InsetDrawable;
        });
  }

  private static void storageFrame(Instrumentation t, ScrollView scroll, boolean bottom)
      throws Exception {
    storageFrame(t, scroll, bottom, false);
  }

  private static void storageFrame(
      Instrumentation t, ScrollView scroll, boolean bottom, boolean middle) throws Exception {
    var committed = new java.util.concurrent.CountDownLatch(1);
    onMain(
        t,
        () -> {
          scroll.scrollTo(
              0,
              middle
                  ? Math.max(0, scroll.getChildAt(0).getHeight() - scroll.getHeight()) / 2
                  : bottom ? scroll.getChildAt(0).getHeight() : 0);
          if (scroll.isHardwareAccelerated()) {
            scroll.getViewTreeObserver().registerFrameCommitCallback(committed::countDown);
          } else {
            scroll.postOnAnimation(() -> scroll.postOnAnimation(committed::countDown));
          }
          scroll.invalidate();
        });
    if (!committed.await(5, java.util.concurrent.TimeUnit.SECONDS))
      throw new AssertionError("storage frame not drawn");
    t.waitForIdleSync();
    onMain(
        t,
        () -> {
          int end = Math.max(0, scroll.getChildAt(0).getHeight() - scroll.getHeight());
          if (scroll.getScrollY() != (middle ? end / 2 : bottom ? end : 0))
            throw new AssertionError("storage scroll position");
          if (bottom) {
            var reload = AlbumTagEntryChecks.button(scroll, "再読み込み");
            var visible = new android.graphics.Rect();
            if (reload == null
                || !reload.getGlobalVisibleRect(visible)
                || visible.height() != reload.getHeight())
              throw new AssertionError("reload not fully visible");
          }
        });
    var presented = new java.util.concurrent.CountDownLatch(1);
    onMain(t, () -> scroll.postOnAnimation(() -> scroll.postOnAnimation(presented::countDown)));
    if (!presented.await(5, java.util.concurrent.TimeUnit.SECONDS))
      throw new AssertionError("storage frame not presented");
  }

  private static void checkStorage(View content, StorageUsage sample) {
    checkBounds(content);
    StringBuilder visible = new StringBuilder();
    collectText(content, visible);
    String labels = visible.toString();
    for (String expected :
        new String[] {
          "ストレージ",
          "保存先　SDカード",
          "内部ストレージ",
          "保存先の写真",
          "端末のプレビュー",
          Formatter.formatFileSize(content.getContext(), sample.previews()),
          "空き " + Formatter.formatFileSize(content.getContext(), sample.device().free())
        }) if (!labels.contains(expected)) throw new AssertionError("missing " + expected);
    if (sample.card() == null) {
      if (!labels.contains("未接続")
          || labels.contains("2026年12月")
          || SyncControlChecks.find(content, "セレクト") != null)
        throw new AssertionError("stale storage breakdown after disconnect");
    } else {
      for (String expected :
          new String[] {
            "解放できる容量",
            "未確認",
            "うちサイズ不明 2枚",
            "1,284枚　判明分 約",
            "2枚　未計測",
            "判定できず",
            "一致なし",
            "セレクト",
            "12枚　",
            "未セレクト",
            "1,272枚　",
            "撮影月別",
            "2026年12月",
            "クラウドへの保管記録",
            Formatter.formatFileSize(
                content.getContext(), sample.photos().receipts().unselected().bytes()),
            "空き " + Formatter.formatFileSize(content.getContext(), sample.card().free())
          }) if (!labels.contains(expected)) throw new AssertionError("missing " + expected);
      if (labels.contains("未接続")) throw new AssertionError("connected storage marked disconnected");
    }
  }

  private static StorageUsage storageSample(boolean connected) {
    long gib = 1L << 30;
    return new StorageUsage(
        "SDカード",
        new StorageUsage.Space(128 * gib, 24 * gib),
        connected ? new StorageUsage.Space(512 * gib, 190 * gib) : null,
        3 * gib,
        connected
            ? new StoragePhotos.Summary(
                new StoragePhotos.Amount(1284, 40 * gib, 2),
                new StoragePhotos.Amount(12, gib, 0),
                new StoragePhotos.Amount(1272, 39 * gib, 2),
                List.of(
                    new StoragePhotos.Group(
                        "2026年12月", new StoragePhotos.Amount(1282, 40 * gib, 0)),
                    new StoragePhotos.Group("2026年11月", new StoragePhotos.Amount(2, 0, 2))),
                new StoragePhotos.Receipts(
                    new StoragePhotos.Amount(212, 6 * gib, 0),
                    new StoragePhotos.Amount(200, 5 * gib, 0),
                    1050,
                    22),
                3,
                2)
            : null,
        false);
  }

  static DashboardObservation sample(SharedPreferences p, String name) {
    p.edit().clear().commit();
    if (name.equals("unknown") || name.equals("read-fail-first")) {
      DashboardObservation empty =
          new DashboardObservation(JobState.read(p, "p", false, true), true);
      return name.equals("unknown") ? empty : empty.unreadable();
    }
    boolean inventory = name.equals("inventory");
    boolean running = name.equals("stages") || inventory;
    if (running || name.equals("unavailable") || name.equals("thermal") || name.equals("space")) {
      JobState.write(
              p.edit(),
              "p",
              running ? JobState.Kind.RUNNING : JobState.Kind.PAUSED,
              System.currentTimeMillis())
          .putBoolean("pCountsKnown", true)
          .putInt("total", 1284)
          .putInt("ready", 902)
          .putInt("added", 12)
          .putInt("placeholderReady", 1004)
          .putInt("placeholderAdded", 20)
          .putInt("analysisReady", 120)
          .putInt("analysisTotal", 830)
          .putInt("analysisAdded", 10)
          .putLong("periodStart", System.currentTimeMillis() - 300000)
          .putLong("periodActiveMs", 120000)
          .putInt("periodPreviews", 890)
          .putInt("periodPlaceholders", 984)
          .putInt("periodAnalyses", 110)
          .putInt("failed", name.equals("stages") ? 1 : 0)
          .putBoolean("sourceUnavailable", name.equals("unavailable"))
          .putBoolean("lowSpace", name.equals("space"))
          .commit();
      return new DashboardObservation(
          JobState.read(p, "p", true, true),
          false,
          true,
          false,
          name.equals("thermal"),
          p,
          inventory);
    }
    JobState.Kind kind =
        name.equals("running") || name.equals("lost")
            ? JobState.Kind.RUNNING
            : name.equals("waiting") || name.equals("transfer")
                ? JobState.Kind.WAITING
                : name.equals("paused")
                    ? JobState.Kind.PAUSED
                    : name.equals("partial")
                        ? JobState.Kind.PARTIAL
                        : name.contains("failed") ? JobState.Kind.FAILED : JobState.Kind.COMPLETE;
    JobState.write(p.edit(), "p", kind, 1792978920000L)
        .putBoolean("pCountsKnown", !name.equals("unmeasured-failed"))
        .putInt(
            "ready",
            name.equals("zero")
                ? 0
                : kind == JobState.Kind.WAITING || name.equals("running") ? 902 : 1284)
        .putInt("total", name.equals("zero") ? 0 : 1284)
        .putInt(
            "failed",
            name.equals("partial")
                    || name.equals("failed")
                    || name.equals("lost")
                    || name.equals("read-fail-prior")
                ? 3
                : 0)
        .commit();
    DashboardObservation value =
        new DashboardObservation(
            JobState.read(p, "p", !name.equals("lost"), true),
            false,
            !name.equals("waiting"),
            name.equals("transfer"),
            name.equals("zero") || name.equals("unmeasured-failed") ? -1 : 12,
            1792978620000L,
            120_000);
    return name.equals("read-fail-prior") ? value.unreadable() : value;
  }

  private static void checkStatus(View content, String kind) {
    String expected =
        switch (kind) {
          case "running", "stages" -> "準備中";
          case "inventory" -> "対象の写真を確認中";
          case "thermal" -> "発熱のため一時停止";
          case "unavailable" -> "原本を開けず一時停止";
          case "space" -> "空き容量不足で一時停止";
          case "waiting" -> "充電待ち";
          case "paused" -> "停止理由と再開時刻は不明";
          case "transfer" -> "取り込み・転送中のため一時停止";
          case "complete" -> "準備完了";
          default -> null;
        };
    if (expected == null) return;
    View status = content.findViewWithTag("stage-1");
    android.graphics.Rect bounds = new android.graphics.Rect();
    if (status == null
        || !status.getGlobalVisibleRect(bounds)
        || bounds.width() != status.getWidth()
        || bounds.height() != status.getHeight())
      throw new AssertionError("preparation status outside the captured viewport: " + kind);
    StringBuilder visible = new StringBuilder();
    collectText(status, visible);
    String spoken = String.valueOf(status.getContentDescription());
    if (!visible.toString().contains(expected) || !spoken.contains(expected))
      throw new AssertionError("missing visual or accessible status: " + kind);
    if (kind.equals("unavailable")) {
      StringBuilder scan = new StringBuilder();
      collectText(content.findViewWithTag("progress-scan"), scan);
      if (!scan.toString().contains("更新を保留中")
          || !scan.toString().contains("保存先の接続")
          || scan.toString().contains("が完了"))
        throw new AssertionError("missing incomplete scan notice");
    }
    if (kind.equals("stages") && visible.toString().contains("7 / 1,378"))
      throw new AssertionError("queue cursor presented as progress");
    if (kind.equals("inventory")) {
      if (!visible.toString().contains("1,245 / 1,378件を確認"))
        throw new AssertionError("missing inventory progress");
      if (!visible.toString().contains("902 / 1,284枚")
          || !visible.toString().contains("前回の記録")
          || !spoken.contains("前回の観測値"))
        throw new AssertionError("inventory totals must be identified as previous");
      for (int index = 0; index < 3; index++) {
        View card = content.findViewWithTag("stage-" + index);
        StringBuilder text = new StringBuilder();
        collectText(card, text);
        String description = card.getContentDescription().toString();
        if (!text.toString().contains("前回の記録")
            || !description.contains("前回の観測値")
            || text.toString().contains("残り")
            || description.contains("残り"))
          throw new AssertionError("stale inventory progress: " + index);
      }
    }
    if (kind.equals("running") || kind.equals("stages")) {
      StringBuilder stages = new StringBuilder();
      for (String tag : new String[] {"stage-0", "stage-1", "stage-2"})
        collectText(content.findViewWithTag(tag), stages);
      if (!stages.toString().contains("12枚処理")
          || stages.toString().contains("枚/分")
          || !visible.toString().contains("計測 ")
          || !visible.toString().contains("〜")
          || !visible.toString().contains("902 / 1,284枚"))
        throw new AssertionError("missing current progress, rate or update time");
      if (kind.equals("stages")) {
        for (String label :
            new String[] {"1,004", "902", "120", "830", "残り約28分", "残り約64分", "鳥の検出モデルのダウンロード待ち"})
          if (!stages.toString().contains(label)) throw new AssertionError("missing " + label);
      }
    }
  }

  private static void collectText(View v, StringBuilder visible) {
    if (v.getVisibility() != View.VISIBLE) return;
    if (v instanceof TextView text) {
      visible.append(text.getText()).append('\n');
      android.text.Layout layout = text.getLayout();
      if (layout == null || layout.getHeight() > text.getHeight())
        throw new AssertionError("clipped status text");
      for (int line = 0; line < layout.getLineCount(); line++)
        if (layout.getEllipsisCount(line) != 0) throw new AssertionError("ellipsized status text");
    } else if (v instanceof ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++) collectText(group.getChildAt(i), visible);
    }
  }

  private static void checkBounds(View v) {
    if (v instanceof ViewGroup) {
      ViewGroup g = (ViewGroup) v;
      for (int i = 0; i < g.getChildCount(); i++) {
        View child = g.getChildAt(i);
        if (child.getVisibility() != View.VISIBLE) continue;
        if (child.getLeft() < 0 || child.getRight() > g.getWidth() + 1)
          throw new AssertionError("horizontal overflow " + child.getClass().getSimpleName());
        checkBounds(child);
      }
    }
  }

  static void capture(Instrumentation t, File dir, String name) throws Exception {
    Bitmap image = t.getUiAutomation().takeScreenshot();
    if (image == null) throw new AssertionError("capture unavailable");
    try (FileOutputStream out = new FileOutputStream(new File(dir, name))) {
      image.compress(Bitmap.CompressFormat.PNG, 100, out);
    } finally {
      image.recycle();
    }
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

  private static void set(Object o, String name, Object value) {
    try {
      Field f = o.getClass().getDeclaredField(name);
      f.setAccessible(true);
      f.set(o, value);
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private static void invoke(Object o, String name) {
    try {
      Method m = o.getClass().getDeclaredMethod(name);
      m.setAccessible(true);
      m.invoke(o);
    } catch (Exception e) {
      throw new AssertionError(e);
    }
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
