package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.view.View;
import android.view.inspector.WindowInspector;
import android.widget.ImageView;
import android.widget.ListView;
import java.io.File;
import java.util.List;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.PhotoRepository.Photo;

/** Exercises the storage entry, candidate list and viewer using only generated previews. */
final class PhotoReviewChecks {
  static void run(Instrumentation t, StorageUsageActivity storage, File output) throws Exception {
    try (var model = ReviewModelFixture.install(t)) {
      checkPreparedPreview(t);
      checkReview(t, storage, output);
    }
  }

  private static void checkReview(Instrumentation t, StorageUsageActivity storage, File output)
      throws Exception {
    var monitor = t.addMonitor(PhotoReviewActivity.class.getName(), null, false);
    PhotoReviewActivity opened = null;
    try {
      TagDetailChecks.ui(t, () -> click(storage.getWindow().getDecorView(), "写真を見直す"));
      opened = (PhotoReviewActivity) t.waitForMonitorWithTimeout(monitor, 6000);
      if (opened == null) throw new AssertionError("photo review did not open");
      PhotoReviewActivity screen = opened;
      var samples = new Samples();
      AlbumTagEntryChecks.waitFor(t, "photo review window focus", screen::hasWindowFocus);
      checkWaiting(t, screen, samples, output);
      AlbumTagEntryChecks.waitFor(
          t,
          "three photo review reasons and loaded previews",
          () -> {
            var list = screen.list;
            if (list.getCount() != 3 || list.getChildCount() != 3 || !loaded(screen)) return false;
            return SyncControlChecks.find(
                        screen.getWindow().getDecorView(),
                        screen.getString(R.string.photo_review_candidates, 4, 3))
                    != null
                && describes(list.getChildAt(0), "dark.jpg", "暗すぎる")
                && describes(list.getChildAt(1), "bright.jpg", "明るすぎる")
                && describes(list.getChildAt(2), "soft.jpg", "ブレ・ピンボケの疑い");
          });
      ConsistencyLayoutChecks.frame(t, screen.list);
      DashboardLayoutChecks.capture(t, output, "photo-review-results.png");
      chooseFilter(t, screen, "ブレ・ピンボケの疑い", 1, output);
      AlbumTagEntryChecks.waitFor(
          t,
          "only soft.jpg after filtering",
          () ->
              screen.list.getCount() == 1
                  && screen.list.getChildCount() == 1
                  && describes(screen.list.getChildAt(0), "soft.jpg", "ブレ・ピンボケの疑い")
                  && loaded(screen));
      ConsistencyLayoutChecks.frame(t, screen.list);
      DashboardLayoutChecks.capture(t, output, "photo-review-filtered.png");
      TagDetailChecks.ui(
          t,
          () -> {
            var list = screen.list;
            if (!list.performItemClick(list.getChildAt(0), 0, list.getItemIdAtPosition(0)))
              throw new AssertionError("open filtered candidate");
          });
      View[] dialog = {null};
      AlbumTagEntryChecks.waitFor(
          t,
          "loaded review zoom dialog",
          () -> {
            for (View root : WindowInspector.getGlobalWindowViews()) {
              if (!root.hasWindowFocus()) continue;
              ZoomImageView image = ViewerScreenChecks.image(root);
              if (image != null
                  && image.isLaidOut()
                  && image.photoBounds() != null
                  && SyncControlChecks.find(root, "soft.jpg") != null) {
                dialog[0] = root;
                return true;
              }
            }
            return false;
          });
      ConsistencyLayoutChecks.frame(t, dialog[0]);
      DashboardLayoutChecks.capture(t, output, "photo-review-zoom.png");
      TagDetailChecks.ui(t, () -> click(dialog[0], "閉じる"));
      AlbumTagEntryChecks.waitFor(
          t,
          "return to filtered results",
          () -> screen.hasWindowFocus() && screen.list.getCount() == 1);
      int scans = samples.scans;
      samples.allowRestore = true;
      TagDetailChecks.ui(
          t,
          () -> {
            screen.leaveResults();
            if (screen.list.getCount() != 0)
              throw new AssertionError("hidden results retained by grid");
            screen.restorePrevious();
            // Leave again before the worker can deliver its result on the main thread.
            screen.leaveResults();
            screen.restorePrevious();
          });
      AlbumTagEntryChecks.waitFor(
          t,
          "previous filter restored without a new scan",
          () ->
              screen.list.getCount() == 1
                  && loaded(screen)
                  && describes(screen.list.getChildAt(0), "soft.jpg", "ブレ・ピンボケの疑い")
                  && samples.scans == scans);
      chooseFilter(t, screen, "すべて", 3, null);
      AlbumTagEntryChecks.waitFor(
          t,
          "restore all reasons",
          () -> screen.list.getCount() == 3 && screen.list.getChildCount() == 3);
      samples.available = false;
      TagDetailChecks.ui(
          t,
          () -> {
            var list = screen.list;
            if (!list.performItemClick(list.getChildAt(0), 0, list.getItemIdAtPosition(0)))
              throw new AssertionError("recheck candidate");
          });
      AlbumTagEntryChecks.waitFor(
          t,
          "unavailable zoom clears results",
          () -> screen.hasWindowFocus() && screen.list.getCount() == 0);
      samples.available = true;
      TagDetailChecks.ui(t, () -> click(screen.getWindow().getDecorView(), "もう一度確認"));
      AlbumTagEntryChecks.waitFor(t, "scan after invalidation", () -> screen.list.getCount() == 3);
      samples.valid = false;
      AlbumTagEntryChecks.waitFor(
          t, "changed history clears candidates", () -> screen.list.getCount() == 0);
      checkComparison(t, screen, output);
    } finally {
      t.removeMonitor(monitor);
      if (opened != null) {
        TagDetailChecks.ui(t, opened::finish);
        AlbumTagEntryChecks.waitFor(t, "return to storage", storage::hasWindowFocus);
      }
    }
  }

  private static boolean describes(View tile, String name, String reason) {
    String description = String.valueOf(tile.getContentDescription());
    return description.contains(name) && description.contains(reason);
  }

  private static boolean loaded(PhotoReviewActivity screen) {
    var grid = screen.list;
    if (grid.getNumColumns() < 2 || grid.getChildCount() == 0 || grid.isLayoutRequested())
      return false;
    for (int i = 0; i < grid.getChildCount(); i++) {
      View tile = grid.getChildAt(i);
      ImageView image = ExpressiveUiChecks.find(tile, ImageView.class);
      if (image == null || !image.isShown() || !image.isLaidOut() || image.getDrawable() == null)
        return false;
    }
    return true;
  }

  private static void chooseFilter(
      Instrumentation t, PhotoReviewActivity screen, String reason, int count, File menuCapture)
      throws Exception {
    View root = screen.getWindow().getDecorView();
    String option = screen.getString(R.string.review_filter_count, reason, count);
    TagDetailChecks.ui(
        t,
        () -> {
          View filter = root.findViewWithTag("review-filter");
          if (filter == null || !filter.isShown() || !filter.performClick())
            throw new AssertionError("open reason filter");
        });
    ListView[] choices = {null};
    AlbumTagEntryChecks.waitFor(
        t,
        "filter choice " + option,
        () -> {
          for (View view : WindowInspector.getGlobalWindowViews()) {
            if (view == root || !view.hasWindowFocus()) continue;
            var list = ExpressiveUiChecks.find(view, ListView.class);
            if (list != null && SyncControlChecks.find(list, option) != null) {
              choices[0] = list;
              return true;
            }
          }
          return false;
        });
    var list = choices[0];
    ConsistencyLayoutChecks.frame(t, list);
    if (menuCapture != null)
      DashboardLayoutChecks.capture(t, menuCapture, "photo-review-filter.png");
    TagDetailChecks.ui(
        t,
        () -> {
          View row = SyncControlChecks.find(list, option);
          int position = list.getPositionForView(row);
          if (!list.performItemClick(row, position, list.getItemIdAtPosition(position)))
            throw new AssertionError("select " + option);
        });
    AlbumTagEntryChecks.waitFor(
        t,
        "applied " + option,
        () ->
            screen.hasWindowFocus()
                && screen.list.getCount() == count
                && ((android.widget.TextView) root.findViewWithTag("review-filter"))
                    .getText()
                    .toString()
                    .contains(option));
  }

  private static Bitmap fixture(Instrumentation t, String name) throws java.io.IOException {
    try (var stream = t.getContext().getAssets().open("bird-review/" + name + ".jpg")) {
      return android.graphics.BitmapFactory.decodeStream(stream);
    }
  }

  private static float[] detect(ReviewBirdDetector detector, Bitmap original) {
    int w = 384, h = original.getHeight() * w / original.getWidth();
    Bitmap image = Bitmap.createScaledBitmap(original, w, h, true);
    int[] pixels = new int[w * h];
    image.getPixels(pixels, 0, w, 0, 0, w, h);
    image.recycle();
    return detector.detect(pixels, w, h);
  }

  private static void checkComparison(Instrumentation t, PhotoReviewActivity screen, File output)
      throws Exception {
    var bird = fixture(t, "bird");
    var empty = fixture(t, "empty");
    try (var detector = new ReviewBirdDetector(t.getTargetContext())) {
      var box = detect(detector, bird);
      if (box == null || box.length != 5 || !(box[0] < .60f && box[2] > .60f))
        throw new AssertionError("expected one kingfisher " + java.util.Arrays.toString(box));
      float[] absent = detect(detector, empty);
      if (absent != null && absent.length > 0)
        throw new AssertionError("unexpected bird in control");
      var samples =
          new Samples() {
            @Override
            public List<Photo> eligible(BooleanSupplier stopped) {
              return List.of(photo("bird-01"), photo("bird-02"), photo("dark"));
            }

            @Override
            public boolean adjacent(Photo a, Photo b) {
              return a.name.startsWith("bird") && b.name.startsWith("bird");
            }

            @Override
            public float[] bird(int[] pixels, int w, int h) {
              return detector.detect(pixels, w, h);
            }

            @Override
            public Bitmap read(Photo p, int edge) {
              if (!p.name.startsWith("bird")) return super.read(p, edge);
              int w = Math.min(edge, 720);
              return Bitmap.createScaledBitmap(bird, w, w * 2 / 3, true);
            }
          };
      View root = screen.getWindow().getDecorView();
      TagDetailChecks.ui(
          t,
          () -> {
            screen.source = samples;
            click(root, "もう一度確認");
          });
      AlbumTagEntryChecks.waitFor(
          t,
          "comparison and single result",
          () ->
              screen.list.getCount() == 2
                  && SyncControlChecks.find(root, screen.getString(R.string.review_groups, 3, 1, 1))
                      != null
                  && screen.list.getChildCount() == 2
                  && ExpressiveUiChecks.find(screen.list.getChildAt(0), ImageView.class)
                          .getDrawable()
                      != null);
      ConsistencyLayoutChecks.frame(t, screen.list);
      DashboardLayoutChecks.capture(t, output, "photo-review-groups.png");
      chooseFilter(t, screen, "気になる点あり", 1, null);
      AlbumTagEntryChecks.waitFor(
          t,
          "only dark.jpg among concerns",
          () ->
              screen.list.getCount() == 1
                  && screen.list.getChildCount() == 1
                  && describes(screen.list.getChildAt(0), "dark.jpg", "暗すぎる"));
      chooseFilter(t, screen, "すべて", 2, null);
      AlbumTagEntryChecks.waitFor(
          t,
          "comparison visible",
          () ->
              screen.list.getCount() == 2
                  && screen.list.getChildCount() == 2
                  && describes(screen.list.getChildAt(0), "bird-01.jpg", "似た構図"));
      TagDetailChecks.ui(t, () -> screen.list.performItemClick(screen.list.getChildAt(0), 0, 0));
      View first = awaitFrame(t, "bird-01.jpg");
      ConsistencyLayoutChecks.frame(t, first);
      DashboardLayoutChecks.capture(t, output, "photo-review-compare.png");
      checkNarrowComparison(t, first, output);
      TagDetailChecks.ui(t, () -> click(first, "次の写真"));
      View second = awaitFrame(t, "bird-02.jpg");
      TagDetailChecks.ui(t, () -> click(second, "前の写真"));
      View returned = awaitFrame(t, "bird-01.jpg");
      TagDetailChecks.ui(t, () -> click(returned, "閉じる"));
      AlbumTagEntryChecks.waitFor(t, "back to comparison list", screen::hasWindowFocus);
      checkMissingBird(t, screen, bird);
      checkMany(t, screen, output, bird, empty, box);
    } finally {
      bird.recycle();
      empty.recycle();
    }
  }

  private static void checkMissingBird(Instrumentation t, PhotoReviewActivity screen, Bitmap bird)
      throws Exception {
    var burst =
        new Samples() {
          int frame;

          @Override
          public List<Photo> eligible(BooleanSupplier stopped) {
            return List.of(photo("seen"), photo("absent-1"), photo("absent-2"));
          }

          @Override
          public boolean adjacent(Photo a, Photo b) {
            return true;
          }

          @Override
          public float[] bird(int[] pixels, int w, int h) {
            return frame++ == 0 ? new float[] {.2f, .2f, .6f, .6f, .9f} : new float[0];
          }

          @Override
          public Bitmap read(Photo p, int edge) {
            // Hold composition constant so this case isolates detector results from scene grouping.
            return Bitmap.createScaledBitmap(bird, edge, edge * 2 / 3, true);
          }
        };
    TagDetailChecks.ui(
        t,
        () -> {
          screen.source = burst;
          click(screen.getWindow().getDecorView(), "もう一度確認");
        });
    var grid = screen.list;
    AlbumTagEntryChecks.waitFor(
        t,
        "one burst with two missing birds",
        () -> grid.getCount() == 1 && grid.getChildCount() == 1 && loaded(screen));
    String reason = "鳥が見当たらない";
    chooseFilter(t, screen, reason, 2, null);
    AlbumTagEntryChecks.waitFor(
        t,
        "one tile per absent frame",
        () ->
            grid.getChildCount() == 2
                && loaded(screen)
                && describes(grid.getChildAt(0), "absent-1.jpg", reason)
                && describes(grid.getChildAt(1), "absent-2.jpg", reason)
                && ((PhotoReviewScan.Candidate) grid.getItemAtPosition(1))
                    .photo()
                    .name
                    .equals("absent-2.jpg"));
    TagDetailChecks.ui(
        t, () -> grid.performItemClick(grid.getChildAt(1), 1, grid.getItemIdAtPosition(1)));
    View second = awaitFrame(t, "absent-2.jpg");
    TagDetailChecks.ui(t, () -> click(second, "閉じる"));
    AlbumTagEntryChecks.waitFor(t, "return to missing bird results", screen::hasWindowFocus);
    chooseFilter(t, screen, "すべて", 1, null);
  }

  private static void checkMany(
      Instrumentation t,
      PhotoReviewActivity screen,
      File output,
      Bitmap bird,
      Bitmap empty,
      float[] box)
      throws Exception {
    int groups = 32;
    var pairs =
        new Samples() {
          @Override
          public List<Photo> eligible(BooleanSupplier stopped) {
            var photos = new java.util.ArrayList<Photo>();
            for (int i = 0; i < groups; i++) {
              String prefix = (i % 3 == 1 ? "empty" : "bird") + i;
              photos.add(photo(prefix + "-a"));
              photos.add(photo(prefix + "-b"));
            }
            return photos;
          }

          @Override
          public boolean adjacent(Photo a, Photo b) {
            return a.name.endsWith("-a.jpg") && b.name.endsWith("-b.jpg");
          }

          @Override
          public float[] bird(int[] pixels, int w, int h) {
            return box;
          }

          @Override
          public Bitmap read(Photo p, int edge) {
            Bitmap original = p.name.startsWith("bird") ? bird : empty;
            return Bitmap.createScaledBitmap(original, edge, edge * 2 / 3, true);
          }
        };
    TagDetailChecks.ui(
        t,
        () -> {
          screen.source = pairs;
          click(screen.getWindow().getDecorView(), "もう一度確認");
        });
    var grid = screen.list;
    AlbumTagEntryChecks.waitFor(
        t,
        "many comparison tiles",
        () -> grid.getCount() == groups && grid.getChildCount() >= 4 && loaded(screen));
    ConsistencyLayoutChecks.frame(t, grid);
    DashboardLayoutChecks.capture(t, output, "photo-review-many.png");
    TagDetailChecks.ui(
        t,
        () -> {
          View column = (View) grid.getParent();
          var params = column.getLayoutParams();
          params.width = GalleryUi.dp(screen, 320);
          column.setLayoutParams(params);
          enlargeText(column);
        });
    ConsistencyLayoutChecks.frame(t, grid);
    TagDetailChecks.ui(t, () -> grid.smoothScrollToPosition(groups - 1));
    AlbumTagEntryChecks.waitFor(
        t,
        "last comparison after scrolling the narrow grid",
        () -> grid.getLastVisiblePosition() == groups - 1);
    AlbumTagEntryChecks.waitFor(t, "narrow grid previews loaded", () -> loaded(screen));
    AlbumTagEntryChecks.waitFor(
        t,
        "last comparison filename and reason",
        () ->
            grid.getLastVisiblePosition() == groups - 1
                && loaded(screen)
                && describes(grid.getChildAt(grid.getChildCount() - 1), "empty31-a.jpg", "似た構図"));
    DashboardLayoutChecks.capture(t, output, "photo-review-grid-narrow.png");
  }

  private static void checkNarrowComparison(Instrumentation t, View root, File output)
      throws Exception {
    var next = AlbumTagEntryChecks.button(root, "次の写真");
    var previous = AlbumTagEntryChecks.button(root, "前の写真");
    // Allow 20dp at each side of a 320dp screen for the dialog margin.
    var column = (android.view.ViewGroup) ViewerScreenChecks.image(root).getParent();
    TagDetailChecks.ui(
        t,
        () -> {
          var params = column.getLayoutParams();
          params.width = GalleryUi.dp(root.getContext(), 280);
          column.setLayoutParams(params);
          enlargeText(column);
          next.requestRectangleOnScreen(
              new android.graphics.Rect(0, 0, next.getWidth(), next.getHeight()), true);
        });
    ConsistencyLayoutChecks.frame(t, root);
    TagDetailChecks.ui(
        t,
        () -> {
          for (var button : List.of(previous, next)) {
            var bounds = new android.graphics.Rect();
            if (!button.getGlobalVisibleRect(bounds)
                || bounds.width() != button.getWidth()
                || bounds.height() < GalleryUi.dp(root.getContext(), 48)
                || button.getLineCount() != 1
                || button.getLayout().getEllipsisCount(button.getLineCount() - 1) != 0)
              throw new AssertionError(
                  "narrow comparison button " + button.getText() + " " + bounds);
          }
        });
    DashboardLayoutChecks.capture(t, output, "photo-review-compare-narrow.png");
  }

  private static void enlargeText(View view) {
    if (view instanceof android.widget.TextView text)
      text.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, text.getTextSize() * 1.3f);
    if (view instanceof android.view.ViewGroup group)
      for (int i = 0; i < group.getChildCount(); i++) enlargeText(group.getChildAt(i));
  }

  private static View awaitFrame(Instrumentation t, String name) throws Exception {
    View[] found = {null};
    AlbumTagEntryChecks.waitFor(
        t,
        "comparison " + name,
        () -> {
          for (View v : WindowInspector.getGlobalWindowViews()) {
            if (!v.hasWindowFocus() || SyncControlChecks.find(v, name) == null) continue;
            var zoom = ViewerScreenChecks.image(v);
            if (zoom != null && zoom.photoBounds() != null) {
              found[0] = v;
              return true;
            }
          }
          return false;
        });
    return found[0];
  }

  private static void checkWaiting(
      Instrumentation t, PhotoReviewActivity screen, Samples samples, File output)
      throws Exception {
    View root = screen.getWindow().getDecorView();
    String importing = "写真を取り込み中です。残り12件";
    var estimate = new PhotoReviewBlocker.Estimate();
    estimate.sample("外部ストレージに転送中", 29, 100, 0);
    String moving = estimate.sample("外部ストレージに転送中", 30, 100, 1500);
    TagDetailChecks.ui(
        t,
        () -> {
          if (screen.list.getCount() != 0) throw new AssertionError("expected idle review");
          screen.source = samples;
          samples.blocker = importing;
          click(root, "確認を始める");
        });
    waitForReason(t, root, importing);
    samples.blocker = moving;
    waitForReason(t, root, moving);
    ConsistencyLayoutChecks.frame(t, root);
    DashboardLayoutChecks.capture(t, output, "photo-review-waiting.png");
    TagDetailChecks.ui(
        t,
        () -> {
          click(root, "中止");
          samples.blocker = null;
        });
    // Let the pending one-second recheck run before asserting cancellation.
    long afterRecheck = android.os.SystemClock.uptimeMillis() + 1500;
    AlbumTagEntryChecks.waitFor(
        t, "cancelled review recheck", () -> android.os.SystemClock.uptimeMillis() >= afterRecheck);
    TagDetailChecks.ui(
        t,
        () -> {
          if (samples.scans != 0 || screen.list.getCount() != 0)
            throw new AssertionError("review ran while waiting or after cancellation");
          samples.blocker = importing;
          click(root, "もう一度確認");
        });
    waitForReason(t, root, importing);
    samples.blocker = "クラウド保管済みの写真を端末で整理中 2 / 10件";
    TagDetailChecks.ui(t, () -> screen.mediaChanges.onChange(false));
    waitForReason(t, root, samples.blocker);
    samples.blocker = null;
    AlbumTagEntryChecks.waitFor(t, "first scan after cleanup", () -> samples.scans > 0);
    TagDetailChecks.ui(t, () -> screen.mediaChanges.onChange(false));
    samples.hold = false;
    AlbumTagEntryChecks.waitFor(
        t, "restart after delayed cleanup notification", () -> samples.scans >= 2);
  }

  private static void waitForReason(Instrumentation t, View root, String reason) throws Exception {
    AlbumTagEntryChecks.waitFor(
        t,
        "waiting for " + reason,
        () -> {
          View detail = SyncControlChecks.find(root, reason);
          return detail != null && detail.isShown();
        });
  }

  private static void checkPreparedPreview(Instrumentation test) throws Exception {
    var context = test.getTargetContext();
    var local = new PhotoReviewScan.Local(context);
    var photo = new Samples().photo(java.util.UUID.randomUUID().toString());
    String key = PhotoRepository.previewKey(photo);
    var directory = new File(context.getFilesDir(), "prepared-previews");
    File image = new File(directory, key + ".webp");
    File meta = new File(directory, key + ".webp.json");
    if (local.read(photo, 384) != null || image.exists() || meta.exists())
      throw new AssertionError("missing preview should not be generated");
    try {
      try (var out = new java.io.FileOutputStream(image)) {
        Bitmap sample = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888);
        sample.eraseColor(Color.WHITE);
        if (!sample.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, out))
          throw new AssertionError("preview encode");
        sample.recycle();
      }
      var info =
          new org.json.JSONObject().put("model", "sample").put("width", 640).put("height", 480);
      java.nio.file.Files.write(
          meta.toPath(), info.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
      Bitmap preview = local.read(photo, 384);
      if (preview == null || preview.getWidth() > 384 || preview.getPixel(0, 0) != Color.WHITE)
        throw new AssertionError("prepared preview read");
      preview.recycle();
      try (var worker = new ReviewPreparation(context)) {
        if (worker.ready(photo, false)
            || !worker.prepare(photo, false)
            || worker.ready(photo, true)
            || worker.decoded() != 1) throw new AssertionError("quality-only preparation");
      }
      try (var manual = new ReviewPreparation(local)) {
        var hit = manual.inspect(photo, false);
        if (hit == null || hit.quality() != PhotoQuality.Reason.BRIGHT || manual.decoded() != 0)
          throw new AssertionError("manual review did not reuse prepared quality");
        if (manual.inspect(photo, true) == null
            || !manual.ready(photo, true)
            || manual.decoded() != 1) throw new AssertionError("missing burst measurements");
        manual.forget(photo);
        if (manual.ready(photo, false)) throw new AssertionError("review cache cleanup");
        var replacement = new File(directory, key + ".replacement");
        try {
          java.nio.file.Files.copy(image.toPath(), replacement.toPath());
          if (!manual.prepare(photo, false)) throw new AssertionError("quality cache setup");
          java.nio.file.Files.move(
              replacement.toPath(),
              image.toPath(),
              java.nio.file.StandardCopyOption.REPLACE_EXISTING);
          if (manual.ready(photo, false)) throw new AssertionError("same-size replacement reused");
        } finally {
          java.nio.file.Files.deleteIfExists(replacement.toPath());
        }
      }
      info.put("stagedVerifiedSha", "not-published");
      java.nio.file.Files.write(
          meta.toPath(), info.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
      if (local.read(photo, 384) != null || !image.isFile())
        throw new AssertionError("staged preview read or modified");
    } finally {
      java.nio.file.Files.deleteIfExists(meta.toPath());
      java.nio.file.Files.deleteIfExists(image.toPath());
    }
  }

  private static void click(View root, String label) {
    var button = AlbumTagEntryChecks.button(root, label);
    if (button == null || !button.isShown() || !button.isEnabled() || !button.performClick())
      throw new AssertionError("photo review action: " + label);
  }

  private static class Samples implements PhotoReviewActivity.Source {
    volatile boolean valid = true, available = true, hold = true;
    volatile String blocker;
    volatile int scans;
    volatile boolean allowRestore;

    @Override
    public Object stamp() {
      return "synthetic";
    }

    @Override
    public boolean resume(Object stamp) {
      return allowRestore && valid && "synthetic".equals(stamp);
    }

    @Override
    public boolean unchanged() {
      return valid;
    }

    @Override
    public boolean busy() {
      return blocker != null;
    }

    @Override
    public String blocker() {
      return blocker;
    }

    @Override
    public List<Photo> eligible(BooleanSupplier stopped) {
      scans++;
      while (hold && !stopped.getAsBoolean()) android.os.SystemClock.sleep(10);
      return List.of(
          photo("dark"),
          photo("bright"),
          photo("soft"),
          photo("sharp"),
          photo("missing"),
          photo("changed"));
    }

    Photo photo(String name) {
      return new Photo(
          Uri.parse("content://synthetic/" + name),
          name + ".jpg",
          "DCIM/",
          1024,
          1,
          1792978920000L);
    }

    @Override
    public boolean current(Photo photo) {
      return available && !photo.name.equals("changed.jpg");
    }

    @Override
    public Bitmap read(Photo photo, int edge) {
      if (photo.name.equals("missing.jpg")) return null;
      int width = Math.min(384, edge);
      Bitmap image = Bitmap.createBitmap(width, width * 2 / 3, Bitmap.Config.ARGB_8888);
      if (photo.name.equals("dark.jpg") || photo.name.equals("changed.jpg"))
        image.eraseColor(Color.BLACK);
      else if (photo.name.equals("bright.jpg")) image.eraseColor(Color.WHITE);
      else {
        boolean soft = photo.name.equals("soft.jpg");
        int[] pixels = new int[width * image.getHeight()];
        for (int x = 0; x < width; x++) {
          int value = soft ? 128 + (int) (100 * Math.sin(x / 8.0)) : (x / 8 % 2 == 0 ? 32 : 224);
          int color = Color.rgb(value, value, value);
          for (int y = 0; y < image.getHeight(); y++) pixels[y * width + x] = color;
        }
        image.setPixels(pixels, 0, width, 0, 0, width, image.getHeight());
      }
      return image;
    }
  }
}
