package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.view.View;
import android.view.inspector.WindowInspector;
import android.widget.ImageView;
import java.io.File;
import java.util.List;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.PhotoRepository.Photo;

/** Exercises the storage entry, candidate list and viewer using only generated previews. */
final class PhotoReviewChecks {
  static void run(Instrumentation t, StorageUsageActivity storage, File output) throws Exception {
    checkPreparedPreview(t);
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
            if (list.getCount() != 3 || list.getChildCount() != 3) return false;
            for (int i = 0; i < 3; i++) {
              View row = list.getChildAt(i);
              ImageView image = ExpressiveUiChecks.find(row, ImageView.class);
              if (image == null
                  || !image.isShown()
                  || !image.isLaidOut()
                  || !(image.getDrawable() instanceof BitmapDrawable)) return false;
            }
            return SyncControlChecks.find(
                        screen.getWindow().getDecorView(),
                        screen.getString(R.string.photo_review_candidates, 4, 3))
                    != null
                && SyncControlChecks.find(list, "暗すぎる") != null
                && SyncControlChecks.find(list, "明るすぎる") != null
                && SyncControlChecks.find(list, "ブレ・ピンボケの疑い") != null;
          });
      ConsistencyLayoutChecks.frame(t, screen.list);
      DashboardLayoutChecks.capture(t, output, "photo-review-results.png");
      TagDetailChecks.ui(
          t,
          () -> {
            var list = screen.list;
            int position = list.getPositionForView(SyncControlChecks.find(list, "ブレ・ピンボケの疑い"));
            View row = list.getChildAt(position - list.getFirstVisiblePosition());
            if (!list.performItemClick(row, position, list.getItemIdAtPosition(position)))
              throw new AssertionError("open photo review candidate");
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
          t, "return to results", () -> screen.hasWindowFocus() && screen.list.getCount() == 3);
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
    } finally {
      t.removeMonitor(monitor);
      if (opened != null) {
        TagDetailChecks.ui(t, opened::finish);
        AlbumTagEntryChecks.waitFor(t, "return to storage", storage::hasWindowFocus);
      }
    }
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

  private static final class Samples implements PhotoReviewActivity.Source {
    volatile boolean valid = true, available = true, hold = true;
    volatile String blocker;
    volatile int scans;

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

    private Photo photo(String name) {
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
