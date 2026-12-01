package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import java.io.File;
import java.nio.file.Files;

/** Uses actual ListView input, hardware commits and MediaStore on a dedicated emulator. */
final class ScrollMeasurementChecks {
  private ScrollMeasurementChecks() {}

  static String run(Instrumentation test) throws Exception {
    Context context = test.getTargetContext();
    try (var fixture = new LibraryMediaFixture(context)) {
      fixture.seed();
      DiagnosticLog.init(context);
      if (!DiagnosticLog.startRecording(context)) throw new AssertionError("Start diagnostics");
      var recorder = DiagnosticLog.currentRecorder();
      try {
        MainActivity activity =
            (MainActivity)
                test.startActivitySync(
                    new Intent(context, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
          GalleryScreenChecks.finishInitialIndex(test, activity);
          scroll(test, activity, false);
          scroll(test, activity, true);
        } finally {
          TagDetailChecks.ui(test, activity::finish);
        }
      } finally {
        if (!DiagnosticLog.stopRecording(context, recorder))
          throw new AssertionError("Drain diagnostics");
      }
      byte[] report = DiagnosticExport.capture(context);
      if (report.length == 0) throw new AssertionError("No diagnostic export");
      Files.write(new File(context.getCacheDir(), "scroll-measurement.zip").toPath(), report);
    }
    return "PASS gallery and album swipes; inspect scroll-measurement.zip for causal endpoints";
  }

  private static void scroll(Instrumentation test, MainActivity activity, boolean albums)
      throws Exception {
    TagDetailChecks.ui(
        test,
        () -> {
          LibraryTabs tabs =
              ExpressiveUiChecks.find(activity.getWindow().getDecorView(), LibraryTabs.class);
          if (tabs == null || !tabs.destinationView(albums ? 1 : 0).performClick())
            throw new AssertionError("Open library tab");
        });
    GalleryScreenChecks.settle(test, activity);
    ScrollingGrid grid =
        (ScrollingGrid) RankingResultChecks.get(activity, albums ? "albumGridView" : "grid");
    Rect viewport = new Rect();
    int[] before = {-1};
    TagDetailChecks.ui(
        test,
        () -> {
          if (grid == null || !grid.getGlobalVisibleRect(viewport) || !grid.canScrollVertically(1))
            throw new AssertionError("Scrollable library grid");
          before[0] = grid.firstCellPosition();
        });
    swipe(test, viewport);
    GalleryScreenChecks.settle(test, activity);
    TagDetailChecks.ui(
        test,
        () -> {
          if (grid.firstCellPosition() <= before[0])
            throw new AssertionError("Gesture scrolled grid");
        });
  }

  private static void swipe(Instrumentation test, Rect viewport) {
    var input = test.getUiAutomation();
    long down = SystemClock.uptimeMillis();
    int steps = 18;
    for (int i = 0; i <= steps; i++) {
      int action =
          i == 0
              ? MotionEvent.ACTION_DOWN
              : i == steps ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
      float y = viewport.top + viewport.height() * (0.84f - 0.65f * i / steps);
      MotionEvent event =
          MotionEvent.obtain(
              down, SystemClock.uptimeMillis(), action, viewport.exactCenterX(), y, 0);
      try {
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        if (!input.injectInputEvent(event, true))
          throw new AssertionError("Android accepted swipe");
      } finally {
        event.recycle();
      }
      SystemClock.sleep(i < steps - 2 ? 24 : 90);
    }
  }
}
