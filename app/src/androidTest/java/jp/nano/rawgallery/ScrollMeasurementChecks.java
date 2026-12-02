package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;

/** Uses actual ListView input, hardware commits and MediaStore on a dedicated emulator. */
final class ScrollMeasurementChecks {
  private ScrollMeasurementChecks() {}

  static String run(Instrumentation test) throws Exception {
    Context context = test.getTargetContext();
    try (var fixture = new LibraryMediaFixture(context)) {
      fixture.seed();
      DiagnosticExportChecks.checkScrollTelemetry();
      requireCurrentWindow();
      DiagnosticLog.init(context);
      var prefs = context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE);
      boolean hadSetting = prefs.contains("record");
      boolean previous = prefs.getBoolean("record", false);
      var original = DiagnosticLog.currentRecorder();
      if (original == null && !DiagnosticLog.startRecording(context))
        throw new AssertionError("Start owned diagnostics");
      var active = DiagnosticLog.currentRecorder();
      long marker = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
      try {
        DiagnosticLog.event(active, "input.back", marker);
        MainActivity activity =
            (MainActivity)
                test.startActivitySync(
                    new Intent(context, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
          GalleryScreenChecks.finishInitialIndex(test, activity);
          scroll(test, activity, false, marker);
          scroll(test, activity, true, marker);
          requireCancelledTraversal(test, activity, marker);
        } finally {
          TagDetailChecks.ui(test, activity::finish);
          test.waitForIdleSync();
        }
        byte[] report = DiagnosticExport.capture(context);
        List<JSONObject> events = currentEvents(events(report), marker);
        requireMeasurement(events, 1);
        requireMeasurement(events, 2);
        if (events.stream()
            .noneMatch(
                row ->
                    row.optString("event").equals("thumbnail.call") && row.optInt("outcome") == 1))
          throw new AssertionError("No successful ContentResolver.loadThumbnail sample");
        Files.write(new File(context.getCacheDir(), "scroll-measurement.zip").toPath(), report);
      } finally {
        if (original == null) {
          try {
            if (!DiagnosticLog.stopRecording(context, active))
              throw new AssertionError("Drain owned diagnostics");
          } finally {
            var restore = prefs.edit();
            if (hadSetting) restore.putBoolean("record", previous);
            else restore.remove("record");
            if (!restore.commit()) throw new AssertionError("Restore diagnostics setting");
          }
        }
        if (DiagnosticLog.currentRecorder() != original
            || prefs.contains("record") != hadSetting
            || prefs.getBoolean("record", false) != previous)
          throw new AssertionError("Preserve original diagnostic state");
      }
      return "PASS gallery and album swipes with post-stop hardware commits; cancelled traversal and rebind; recorder="
          + (original == null ? "inactive-restored" : "active-preserved")
          + " marker="
          + marker;
    }
  }

  private static void scroll(
      Instrumentation test, MainActivity activity, boolean albums, long marker) throws Exception {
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
    // Let the real list stop with uncached visible requests still queued. These times are
    // evidence of the measurement path; the artificial wait is excluded from performance claims.
    var workers = (ThreadPoolExecutor) RankingResultChecks.get(activity, "images");
    var occupied = new CountDownLatch(workers.getCorePoolSize());
    var release = new CountDownLatch(1);
    for (int i = 0; i < workers.getCorePoolSize(); i++)
      workers.execute(
          () -> {
            occupied.countDown();
            try {
              release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
            }
          });
    try {
      if (!occupied.await(5, TimeUnit.SECONDS)) throw new AssertionError("Hold thumbnail workers");
      long moving = SystemClock.elapsedRealtimeNanos();
      swipe(test, viewport);
      awaitStop(activity, moving, albums ? 2 : 1, marker);
    } finally {
      release.countDown();
    }
    GalleryScreenChecks.settle(test, activity);
    TagDetailChecks.ui(
        test,
        () -> {
          if (grid.firstCellPosition() <= before[0])
            throw new AssertionError("Gesture scrolled grid");
        });
  }

  private static void requireCancelledTraversal(
      Instrumentation test, MainActivity activity, long marker) throws Exception {
    long replaced = DiagnosticLog.id();
    long live = DiagnosticLog.id();
    var softwareDrawn = new AtomicLong();
    var image = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888);
    var software = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
    DiagnosticImageView[] view = {null};
    try {
      TagDetailChecks.ui(
          test,
          () -> {
            var sample = new DiagnosticImageView(activity);
            view[0] = sample;
            activity.addContentView(sample, new FrameLayout.LayoutParams(64, 64));
            sample.loading(replaced, true);
            sample.bound(replaced);
            sample.loading(live, true);
            sample.bound(live);
            sample.setImageBitmap(image);
            var observer = sample.getViewTreeObserver();
            observer.addOnPreDrawListener(
                new ViewTreeObserver.OnPreDrawListener() {
                  @Override
                  public boolean onPreDraw() {
                    if (softwareDrawn.get() != 0) {
                      observer.removeOnPreDrawListener(this);
                      return true;
                    }
                    sample.draw(new Canvas(software));
                    softwareDrawn.set(SystemClock.elapsedRealtimeNanos());
                    sample.invalidate();
                    return false;
                  }
                });
          });
      long deadline = SystemClock.uptimeMillis() + 5000;
      while (SystemClock.uptimeMillis() < deadline) {
        var rows = currentEvents(events(DiagnosticExport.capture(activity)), marker);
        var commits =
            rows.stream()
                .filter(
                    row ->
                        "scroll.frame_commit".equals(row.optString("event"))
                            && row.optLong("request") == live)
                .toList();
        if (commits.isEmpty()) {
          SystemClock.sleep(30);
          continue;
        }
        long softwareNs = softwareDrawn.get();
        long realDraws =
            rows.stream()
                .filter(
                    row ->
                        row.optLong("request") == live
                            && "image.draw".equals(row.optString("event"))
                            && row.optLong("ns") > softwareNs
                            && row.optBoolean("hardware"))
                .count();
        boolean falseEvidence =
            rows.stream()
                .anyMatch(
                    row ->
                        (row.optLong("request") == replaced
                                && ("image.draw".equals(row.optString("event"))
                                    || "scroll.frame_commit".equals(row.optString("event"))))
                            || (row.optLong("request") == live
                                && "image.draw".equals(row.optString("event"))
                                && row.optLong("ns") <= softwareNs));
        if (softwareNs == 0
            || realDraws != 1
            || commits.size() != 1
            || falseEvidence
            || commits.get(0).optLong("commit_ns") <= softwareNs)
          throw new AssertionError(
              "Only the live request from the actual hardware pass can commit");
        return;
      }
      throw new AssertionError("Post-cancellation hardware draw and commit");
    } finally {
      TagDetailChecks.ui(
          test,
          () -> {
            if (view[0] != null && view[0].getParent() instanceof ViewGroup parent)
              parent.removeView(view[0]);
          });
      image.recycle();
      software.recycle();
    }
  }

  private static void awaitStop(Context context, long fromNs, int surface, long marker)
      throws Exception {
    long deadline = SystemClock.uptimeMillis() + 5000;
    while (SystemClock.uptimeMillis() < deadline) {
      if (findStop(
              currentEvents(events(DiagnosticExport.capture(context)), marker), fromNs, surface)
          != null) return;
      SystemClock.sleep(30);
    }
    throw new AssertionError("Real list idle snapshot");
  }

  private static JSONObject findStop(List<JSONObject> events, long fromNs, int surface) {
    return events.stream()
        .filter(
            row ->
                "scroll.stop".equals(row.optString("event"))
                    && row.optInt("surface") == surface
                    && row.optLong("stop_ns") >= fromNs
                    && row.optInt("count") > 0)
        .findFirst()
        .orElse(null);
  }

  private static void requireMeasurement(List<JSONObject> events, int surface) {
    JSONObject stop = findStop(events, 0, surface);
    if (stop == null) throw new AssertionError("Missing in-run stop for surface " + surface);
    long stoppedNs = stop.optLong("stop_ns");
    long stopId = stop.optLong("request");
    long gridId = stop.optLong("grid");
    long cutoff = stoppedNs + TimeUnit.SECONDS.toNanos(2);
    var requests = new HashSet<Long>();
    for (JSONObject row : events) {
      long id = row.optLong("request");
      switch (row.optString("event")) {
        case "scroll.cell" -> {
          if (id == stopId) requests.add(row.optLong("image_request"));
        }
        case "scroll.end" -> {
          if (id == stopId) cutoff = Math.min(cutoff, row.optLong("end_ns"));
        }
        case "scroll.motion" -> {
          long motion = row.optLong("motion_ns");
          if (id == gridId && motion > stoppedNs) cutoff = Math.min(cutoff, motion);
        }
        default -> {}
      }
    }
    if (requests.size() != stop.optInt("count"))
      throw new AssertionError("Incomplete current stop cells for surface " + surface);
    for (JSONObject row : events) {
      long id = row.optLong("request");
      long committed = row.optLong("commit_ns");
      if (!"scroll.frame_commit".equals(row.optString("event"))
          || committed <= stoppedNs
          || committed >= cutoff
          || !requests.contains(id)) continue;
      boolean released =
          events.stream()
              .anyMatch(
                  event ->
                      "scroll.release".equals(event.optString("event"))
                          && event.optLong("request") == id
                          && event.optLong("ns") <= committed);
      if (!released) return;
    }
    throw new AssertionError("No current post-stop hardware commit " + surface);
  }

  private static List<JSONObject> currentEvents(List<JSONObject> events, long marker) {
    JSONObject boundary = null;
    for (JSONObject row : events) {
      if (!"input.back".equals(row.optString("event")) || row.optLong("request") != marker)
        continue;
      if (boundary != null) throw new AssertionError("Duplicate fixture marker");
      boundary = row;
    }
    if (boundary == null) return List.of();
    int session = boundary.optInt("session");
    long seq = boundary.optLong("seq");
    return events.stream()
        .filter(row -> row.optInt("session") == session && row.optLong("seq") > seq)
        .toList();
  }

  private static void requireCurrentWindow() throws Exception {
    long marker = 99991;
    JSONObject old =
        new JSONObject()
            .put("event", "scroll.stop")
            .put("session", 3)
            .put("seq", 13)
            .put("request", 8)
            .put("surface", 1)
            .put("count", 1)
            .put("stop_ns", 80000);
    JSONObject boundary =
        new JSONObject()
            .put("event", "input.back")
            .put("session", 7)
            .put("seq", 1)
            .put("request", marker);
    JSONObject current = new JSONObject(old.toString()).put("session", 7).put("stop_ns", 900);
    if (!currentEvents(List.of(old), marker).isEmpty()
        || findStop(currentEvents(List.of(old, boundary, current), marker), 0, 1) != current)
      throw new AssertionError(
          "Fixture selects current session despite duplicate earlier-boot IDs");
  }

  private static List<JSONObject> events(byte[] report) throws Exception {
    List<JSONObject> rows = new ArrayList<>();
    var files = DiagnosticExportChecks.unzip(report);
    for (String name : List.of("previous.jsonl", "events.jsonl")) {
      for (String line : files.getOrDefault(name, "").split("\n")) {
        if (!line.isEmpty()) rows.add(new JSONObject(line));
      }
    }
    return rows;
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
