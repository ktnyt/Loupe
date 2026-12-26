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
    Bitmap shot = test.getUiAutomation().takeScreenshot();
    try (var out =
        new FileOutputStream(new File(test.getTargetContext().getCacheDir(), "viewer-exif.png"))) {
      if (!shot.compress(Bitmap.CompressFormat.PNG, 100, out))
        throw new AssertionError("EXIF capture");
    } finally {
      shot.recycle();
    }
    TagDetailChecks.ui(
        test,
        () -> {
          if (!dialog.get().findViewById(android.R.id.button1).performClick())
            throw new AssertionError("Close EXIF dialog");
        });
    test.waitForIdleSync();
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
