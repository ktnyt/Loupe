package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inspector.WindowInspector;
import android.widget.TextView;
import androidx.exifinterface.media.ExifInterface;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

final class ViewerExifChecks {
  static void seed(File file) throws IOException {
    var exif = new ExifInterface(file);
    exif.setAttribute(ExifInterface.TAG_MAKE, "Canon");
    exif.setAttribute(ExifInterface.TAG_MODEL, "Canon EOS R5");
    exif.setAttribute(ExifInterface.TAG_LENS_MODEL, "RF50mm F1.8 STM");
    exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "50/1");
    exif.setAttribute(ExifInterface.TAG_F_NUMBER, "2.8");
    exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, "400");
    exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, "0.004");
    exif.setAttribute(ExifInterface.TAG_EXPOSURE_BIAS_VALUE, "1/3");
    exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:12:26 14:03:02");
    exif.saveAttributes();
  }

  static void longPress(Instrumentation test, ZoomImageView image) throws Exception {
    TagDetailChecks.ui(
        test,
        () -> {
          var actions = image.createAccessibilityNodeInfo().getActionList();
          if (actions.stream()
              .noneMatch(
                  a ->
                      a.getId()
                              == android.view.accessibility.AccessibilityNodeInfo.ACTION_LONG_CLICK
                          && "撮影情報を表示".equals(a.getLabel())))
            throw new AssertionError("Named viewer long press");
        });
    long first = SystemClock.uptimeMillis();
    touch(test, image, first, MotionEvent.ACTION_DOWN);
    touch(test, image, first, MotionEvent.ACTION_UP);
    SystemClock.sleep(80);
    long second = SystemClock.uptimeMillis();
    touch(test, image, second, MotionEvent.ACTION_DOWN);
    SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 100);
    touch(test, image, second, MotionEvent.ACTION_UP);
    TagDetailChecks.ui(
        test,
        () -> {
          if (!image.isZoomed()
              || WindowInspector.getGlobalWindowViews().stream()
                  .anyMatch(root -> root.findViewWithTag("photo-exif") != null))
            throw new AssertionError("Holding the second tap must only zoom");
          PhotoViewerUi viewer = (PhotoViewerUi) image.getParent().getParent();
          if (viewer.actionButton("拡大") != null
              || viewer.actionButton("編集") != viewer.dock.getChildAt(0)
              || viewer.actionButton("共有") != viewer.dock.getChildAt(1)
              || viewer.actionButton("1位") != viewer.dock.getChildAt(2)
              || viewer.actionButton("Nano Banana") == null
              || viewer.paging.getChildCount() != 2)
            throw new AssertionError("Zoomed photo keeps all select controls");
        });
    capture(test, "viewer-exif-controls.png");
    TagDetailChecks.ui(
        test,
        () -> {
          image.toggleZoom();
        });
    SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout() + 50);
    capture(test, "viewer-exif-before.png");
    long start = SystemClock.uptimeMillis();
    touch(test, image, start, MotionEvent.ACTION_DOWN);
    SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 250);
    touch(test, image, start, MotionEvent.ACTION_UP);
    var dialog = new AtomicReference<View>();
    do {
      TagDetailChecks.ui(
          test,
          () -> {
            for (View root : WindowInspector.getGlobalWindowViews()) {
              View fields = root.findViewWithTag("photo-exif");
              if (fields != null && fields.isShown() && contains(fields, "1/250 秒")) {
                for (String value :
                    List.of(
                        "Canon EOS R5",
                        "RF50mm F1.8 STM",
                        "50 mm",
                        "F2.8",
                        "400",
                        "2026/12/26 14:03:02"))
                  if (!contains(fields, value))
                    throw new AssertionError("Missing synthetic field " + value);
                dialog.set(root);
              }
            }
          });
      if (dialog.get() != null) break;
      SystemClock.sleep(50);
    } while (SystemClock.uptimeMillis() - start < 8000);
    if (dialog.get() == null) throw new AssertionError("EXIF dialog after holding viewer photo");
    test.waitForIdleSync();
    SystemClock.sleep(300);
    capture(test, "viewer-exif.png");
    TagDetailChecks.ui(
        test,
        () -> {
          var fields = (android.widget.LinearLayout) dialog.get().findViewWithTag("photo-exif");
          var scroll = (android.widget.ScrollView) fields.getParent();
          if (scroll.canScrollVertically(1)) {
            scroll.scrollTo(0, fields.getHeight());
            if (scroll.getScrollY() <= 0) throw new AssertionError("Reach last EXIF row");
          }
        });
    TagDetailChecks.ui(
        test,
        () -> {
          if (!dialog.get().findViewById(android.R.id.button1).performClick())
            throw new AssertionError("Close EXIF dialog");
        });
    test.waitForIdleSync();
  }

  private static boolean emulator() {
    return List.of("ranchu", "goldfish").contains(android.os.Build.HARDWARE);
  }

  private static void capture(Instrumentation test, String name) throws IOException {
    if (!emulator()) return;
    Bitmap shot = test.getUiAutomation().takeScreenshot();
    try (var out = new FileOutputStream(new File(test.getTargetContext().getCacheDir(), name))) {
      if (!shot.compress(Bitmap.CompressFormat.PNG, 100, out))
        throw new AssertionError("EXIF capture");
    } finally {
      shot.recycle();
    }
  }

  // The disposable CI emulator copies the synthetic viewer fixture as the shell user.
  static void checkExternal(Instrumentation test) throws Exception {
    if (!emulator()) throw new AssertionError("External fixture requires a disposable emulator");
    var context = test.getTargetContext();
    var config = context.getResources().getConfiguration();
    if (config.screenWidthDp != 320 || Math.abs(config.fontScale - 1.3f) > .01f)
      throw new AssertionError(
          "Expected 320dp at 1.3 font scale, got "
              + config.screenWidthDp
              + " at "
              + config.fontScale);
    if (context.checkSelfPermission(android.Manifest.permission.ACCESS_MEDIA_LOCATION)
        == android.content.pm.PackageManager.PERMISSION_GRANTED)
      throw new AssertionError("Location access must be absent");
    var scanned = new java.util.concurrent.CompletableFuture<android.net.Uri>();
    android.media.MediaScannerConnection.scanFile(
        context,
        new String[] {"/sdcard/Pictures/LoupeViewerSynthetic.jpg"},
        new String[] {"image/jpeg"},
        (path, uri) -> scanned.complete(uri));
    var uri = scanned.get(10, java.util.concurrent.TimeUnit.SECONDS);
    if (uri == null) throw new AssertionError("Missing external fixture");
    try (var row =
        context
            .getContentResolver()
            .query(
                uri,
                new String[] {android.provider.MediaStore.MediaColumns.OWNER_PACKAGE_NAME},
                null,
                null,
                null)) {
      if (row == null || !row.moveToFirst() || context.getPackageName().equals(row.getString(0)))
        throw new AssertionError("Require a non-owned photo");
    }
    var photo = new PhotoRepository.Photo(uri, "LoupeViewerSynthetic.jpg", "Pictures/", 0, 0, 0);
    if (!new PhotoRepository(context)
        .shootingInfo(photo)
        .contains(new PhotoExif.Field("シャッター速度", "1/250 秒")))
      throw new AssertionError("Read shooting metadata without location access");
  }

  private static boolean contains(View view, String value) {
    if (view instanceof TextView text) return value.contentEquals(text.getText());
    if (view instanceof android.view.ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++)
        if (contains(group.getChildAt(i), value)) return true;
    }
    return false;
  }

  private static void touch(Instrumentation test, View image, long down, int action) {
    TagDetailChecks.ui(
        test,
        () -> {
          MotionEvent event =
              MotionEvent.obtain(
                  down,
                  SystemClock.uptimeMillis(),
                  action,
                  image.getWidth() / 2f,
                  image.getHeight() / 2f,
                  0);
          try {
            image.dispatchTouchEvent(event);
          } finally {
            event.recycle();
          }
        });
  }
}
