package jp.nano.rawgallery;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.widget.FrameLayout;
import java.io.File;
import java.io.InterruptedIOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

/** Uses the real view traversal and retains selected callbacks to control delivery races. */
final class ViewerTraceChecks {
  private static final long FIXTURE_REQUEST = 3701;
  private static final String SECRET = "synthetic-secret-URI-path-exception";
  private static final String SESSION = "abcdef01-23ab-45cd-67ef-0123456789ab";

  private record SessionRequest(int session, long request) {}

  static final class AdmissionFailure extends AssertionError {
    final String detail;

    AdmissionFailure(boolean interrupted, List<JSONObject> rows) {
      StringBuilder state =
          new StringBuilder(interrupted ? " expected=interrupted" : " expected=cancelled");
      state.append(" count=").append(rows.size());
      for (JSONObject row : rows.subList(0, Math.min(rows.size(), 6))) {
        String role =
            switch (row.optString("event")) {
              case "repository.admission_start" -> "start";
              case "repository.admission_end" -> "end";
              case "repository.admission_bypass" -> "bypass";
              default -> "unknown";
            };
        String outcome =
            switch (row.optString("outcome")) {
              case "acquired" -> "acquired";
              case "cancelled" -> "cancelled";
              case "interrupted" -> "interrupted";
              default -> "unknown";
            };
        state
            .append(" [session=")
            .append(row.optInt("session"))
            .append(" role=")
            .append(role)
            .append(" wait_ns=")
            .append(row.optLong("wait_ns", -1))
            .append(" outcome=")
            .append(outcome)
            .append(']');
      }
      detail = state.toString();
    }
  }

  static String run(Instrumentation test) throws Exception {
    Context context = test.getTargetContext();
    DiagnosticLog.init(context);
    boolean restoreRecording = DiagnosticLog.currentRecorder() != null;
    MainActivity activity = null;
    Activity recreated = null;
    try {
      stop(context);
      require(ViewerTrace.open(ViewerTrace.GRID) == null, "disabled open has no trace");
      checkAdmissionSessionIsolation();
      checkSerialAdmission(context);
      require(DiagnosticLog.startRecording(context), "start viewer recording");
      require(
          ViewerPhotoLoadChecks.run(test, null).startsWith("PASS "), "ordinary gallery and viewer");
      activity =
          (MainActivity)
              test.startActivitySync(
                  new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      MainActivity host = activity;
      GalleryScreenChecks.finishInitialIndex(test, host);
      ViewerTrace grid = openGridOriginal(test, host);
      FrameLayout shell = new FrameLayout(host);
      Bitmap preview = bitmap(24), original = bitmap(48);
      ZoomImageView[] views = new ZoomImageView[1];
      ui(
          test,
          () -> {
            views[0] = new ZoomImageView(host);
            shell.addView(views[0]);
            host.setContentView(shell);
          });
      ZoomImageView image = views[0];
      ConsistencyLayoutChecks.frame(test, shell);

      ViewerTrace complete = trace();
      ui(test, () -> bind(image, complete, ViewerTrace.PREVIEW, preview));
      await(test, () -> !complete.pending(ViewerTrace.PREVIEW), "natural controlled preview frame");
      ui(test, () -> bind(image, complete, ViewerTrace.ORIGINAL, original));
      await(
          test, () -> !complete.pending(ViewerTrace.ORIGINAL), "natural controlled original frame");

      ViewerTrace early = trace();
      ui(
          test,
          () -> {
            bind(image, early, ViewerTrace.PREVIEW, preview);
            bind(image, early, ViewerTrace.ORIGINAL, original);
          });
      ConsistencyLayoutChecks.frame(test, shell);

      ViewerTrace delayed = trace();
      Runnable delayedPreview = holdDrawnFrame(test, shell, image, delayed, preview);
      ui(
          test,
          () -> {
            drawInSoftware(image);
            bind(image, delayed, ViewerTrace.ORIGINAL, original);
            delayedPreview.run();
            delayedPreview.run();
          });
      ConsistencyLayoutChecks.frame(test, shell);

      ViewerTrace previous = trace(), next = trace();
      Runnable oldPhoto = holdDrawnFrame(test, shell, image, previous, preview);
      ui(
          test,
          () -> {
            bind(image, next, ViewerTrace.ORIGINAL, original);
            oldPhoto.run();
          });
      ConsistencyLayoutChecks.frame(test, shell);

      ViewerTrace stale = trace();
      AtomicBoolean current = new AtomicBoolean(true);
      Runnable obsoleteGeneration =
          holdDrawnFrame(
              test,
              shell,
              image,
              () -> {
                stale.started(ViewerTrace.PREVIEW);
                stale.decoded(ViewerTrace.PREVIEW, preview);
                image.setViewerBitmap(preview, false, stale, ViewerTrace.PREVIEW, current::get);
              });
      ui(
          test,
          () -> {
            current.set(false);
            obsoleteGeneration.run();
          });

      ViewerTrace detached = trace();
      Runnable left = holdDrawnFrame(test, shell, image, detached, preview);
      ui(
          test,
          () -> {
            shell.removeView(image);
            left.run();
            shell.addView(image);
          });
      ConsistencyLayoutChecks.frame(test, shell);

      ViewerTrace partialPreview = trace(), partialOriginal = trace();
      ui(
          test,
          () -> {
            fail(partialPreview, ViewerTrace.PREVIEW);
            bind(image, partialPreview, ViewerTrace.ORIGINAL, original);
          });
      ConsistencyLayoutChecks.frame(test, shell);
      ui(
          test,
          () -> {
            bind(image, partialOriginal, ViewerTrace.PREVIEW, preview);
            fail(partialOriginal, ViewerTrace.ORIGINAL);
          });
      ConsistencyLayoutChecks.frame(test, shell);

      ViewerTrace software = trace(), undrawn = trace();
      ui(
          test,
          () -> {
            bind(image, software, ViewerTrace.PREVIEW, preview);
            drawInSoftware(image);
          });
      await(
          test,
          () -> !software.pending(ViewerTrace.PREVIEW),
          "natural draw after software snapshot");
      ui(
          test,
          () -> {
            image.setVisibility(View.INVISIBLE);
            bind(image, undrawn, ViewerTrace.PREVIEW, preview);
          });
      ConsistencyLayoutChecks.frame(test, shell);
      ui(test, () -> image.setVisibility(View.VISIBLE));
      ConsistencyLayoutChecks.frame(test, shell);
      ViewerTrace nonHardware = softwareWindow(test, host, preview);

      ViewerTrace oldRecorder = trace();
      Runnable oldRecording = holdDrawnFrame(test, shell, image, oldRecorder, preview);
      stop(context);
      require(DiagnosticLog.startRecording(context), "restart viewer recording");
      ui(test, oldRecording);
      ViewerTrace newRecorder = trace();
      ui(test, () -> bind(image, newRecorder, ViewerTrace.PREVIEW, preview));
      ConsistencyLayoutChecks.frame(test, shell);

      ViewerTrace recreatedTrace = trace();
      Runnable oldActivity = holdDrawnFrame(test, shell, image, recreatedTrace, preview);
      Instrumentation.ActivityMonitor monitor =
          test.addMonitor(MainActivity.class.getName(), null, false);
      try {
        ui(test, host::recreate);
        recreated = test.waitForMonitorWithTimeout(monitor, 15000);
        require(recreated != null && recreated != host, "activity recreated");
      } finally {
        test.removeMonitor(monitor);
      }
      test.waitForIdleSync();
      ui(
          test,
          () -> {
            require(
                host.isDestroyed() && !image.isAttachedToWindow(),
                "old viewer detached on recreate");
            oldActivity.run();
          });

      stop(context);
      ui(
          test,
          () -> {
            ViewerTrace off = ViewerTrace.open(ViewerTrace.OTHER);
            require(off == null, "disabled bind has no trace");
            image.setViewerBitmap(original, true, off, ViewerTrace.ORIGINAL, () -> true);
            require(
                field(image, "viewerBind") == null && field(image, "bitmap") == original,
                "disabled bind preserves ordinary ownership without an observer");
          });

      List<JSONObject> rows =
          events(DiagnosticExportChecks.unzip(DiagnosticExport.capture(context)));
      gridOriginal(rows, grid);
      checkViewerCancellation(test, context);
      success(rows, complete, "preview", preview);
      success(rows, complete, "original", original);
      ended(rows, early, "preview", ViewerTrace.SUPERSEDED, false);
      success(rows, early, "original", original);
      ended(rows, delayed, "preview", ViewerTrace.SUPERSEDED, true);
      success(rows, delayed, "original", original);
      ended(rows, previous, "preview", ViewerTrace.SUPERSEDED, true);
      success(rows, next, "original", original);
      ended(rows, stale, "preview", ViewerTrace.STALE, true);
      ended(rows, detached, "preview", ViewerTrace.DETACHED, true);
      ended(rows, partialPreview, "preview", ViewerTrace.FAILED, false);
      success(rows, partialPreview, "original", original);
      success(rows, partialOriginal, "preview", preview);
      ended(rows, partialOriginal, "original", ViewerTrace.FAILED, false);
      success(rows, software, "preview", preview);
      ended(rows, nonHardware, "preview", ViewerTrace.UNAVAILABLE, true);
      require(
          stage(rows, nonHardware, "preview").stream()
              .anyMatch(
                  e -> "viewer.draw".equals(e.optString("event")) && !e.optBoolean("hardware")),
          "software window records its draw without a hardware submission");
      ended(rows, undrawn, "preview", ViewerTrace.UNAVAILABLE, false);
      require(
          names(stage(rows, oldRecorder, "preview"))
              .equals(List.of("viewer.start", "viewer.decoded", "viewer.bind", "viewer.draw")),
          "stale callback never wrote to restarted recorder");
      success(rows, newRecorder, "preview", preview);
      ended(rows, recreatedTrace, "preview", ViewerTrace.DETACHED, true);
      checkExport();
      return "PASS viewer frame trace: grid opening, hardware preview/original, replacement and "
          + "detachment, recreation, recorder isolation, partial failure, software/undrawn, serial admission and export";
    } finally {
      try {
        stop(context);
      } finally {
        MainActivity old = activity;
        Activity fresh = recreated;
        ui(
            test,
            () -> {
              if (old != null && !old.isDestroyed()) old.finish();
              if (fresh != null && !fresh.isDestroyed()) fresh.finish();
            });
        test.waitForIdleSync();
        if (restoreRecording) require(DiagnosticLog.startRecording(context), "restore recording");
      }
    }
  }

  private static void checkSerialAdmission(Context context) throws Exception {
    File root =
        Files.createTempDirectory(context.getCacheDir().toPath(), "viewer-admission-").toFile();
    Context isolated = admissionContext(context, root);
    try {
      var repository = new PhotoRepository(isolated);
      Object lock = field(repository, "processingLock");
      // Keep fixture owners apart from the process-local request sequence in retained logs.
      long owner = ((1L << 62) | SystemClock.elapsedRealtimeNanos()) & ~7L;
      long off = owner, on = owner + 1;
      var disabled = admissionPhoto(root, "disabled.jpg");
      long previous = DiagnosticLog.use(off);
      try {
        require(repository.previewForViewer(disabled, () -> false).file.isFile(), "OFF preview");
      } finally {
        DiagnosticLog.use(previous);
      }
      require(DiagnosticLog.startRecording(context), "start admission diagnostics");
      var cold = admissionPhoto(root, "cold.jpg");
      previous = DiagnosticLog.use(on);
      try {
        require(
            repository.previewForViewer(cold, () -> false).file.isFile(), "cold serial preview");
        require(repository.previewForViewer(cold, () -> false).file.isFile(), "prepared hit");
        require(
            repository.withFullPreviewForViewer(
                cold, () -> false, preview -> preview.file.isFile()),
            "full JPEG bypasses the serial monitor");
      } finally {
        DiagnosticLog.use(previous);
      }
      long cancelled = owner + 2, interrupted = owner + 3, restarted = owner + 4;
      waitAndAbort(
          context,
          repository,
          lock,
          admissionPhoto(root, "cancelled.jpg"),
          cancelled,
          false,
          false);
      waitAndAbort(
          context,
          repository,
          lock,
          admissionPhoto(root, "interrupted.jpg"),
          interrupted,
          true,
          false);
      waitAndAbort(
          context, repository, lock, admissionPhoto(root, "restarted.jpg"), restarted, false, true);
      stop(context);
      List<JSONObject> rows =
          events(DiagnosticExportChecks.unzip(DiagnosticExport.capture(context)));
      require(
          rows.stream().noneMatch(row -> row.optLong("parent") == off),
          "OFF adds no admission rows");
      var onRows = admissions(rows, on);
      require(
          onRows.stream().anyMatch(row -> "acquired".equals(row.optString("outcome")))
              && onRows.stream().anyMatch(row -> "prepared_hit".equals(row.optString("reason")))
              && onRows.stream().anyMatch(row -> "jpeg_full".equals(row.optString("reason"))),
          "serial acquisition and both bypasses exported");
      for (long request : new long[] {cancelled, interrupted}) {
        var attempts = admissions(rows, request);
        boolean interruptExpected = request == interrupted;
        if (!names(attempts)
                .equals(List.of("repository.admission_start", "repository.admission_end"))
            || attempts.get(1).optLong("wait_ns") <= 0
            || !(interruptExpected ? "interrupted" : "cancelled")
                .equals(attempts.get(1).optString("outcome")))
          throw new AdmissionFailure(interruptExpected, attempts);
      }
      require(
          names(admissions(rows, restarted)).equals(List.of("repository.admission_start")),
          "restart never receives the old admission result");
    } finally {
      try {
        stop(context);
      } finally {
        try (var paths = Files.walk(root.toPath())) {
          for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList())
            Files.delete(path);
        }
      }
    }
  }

  private static Context admissionContext(Context context, File root) {
    return new ContextWrapper(context) {
      @Override
      public Context getApplicationContext() {
        return this;
      }

      @Override
      public File getCacheDir() {
        return root;
      }

      @Override
      public File getFilesDir() {
        return root;
      }
    };
  }

  private static void checkViewerCancellation(Instrumentation test, Context context)
      throws Exception {
    File root =
        Files.createTempDirectory(context.getCacheDir().toPath(), "viewer-cancel-").toFile();
    Context isolated = admissionContext(context, root);
    var repository = new PhotoRepository(isolated);
    var lock = field(repository, "processingLock");
    var main = new Handler(Looper.getMainLooper());
    try {
      require(DiagnosticLog.startRecording(context), "start viewer cancellation diagnostics");
      var jpeg = admissionPhoto(root, "payload.jpg");
      for (int variant = 0; variant < 3; variant++) {
        boolean original = variant != 0;
        boolean detached = variant == 2;
        File input = new File(root, "cancelled-" + variant + ".tiff");
        Files.write(
            input.toPath(),
            ExifParityData.embedded(1, Files.readAllBytes(new File(jpeg.uri.getPath()).toPath())));
        var photo =
            new PhotoRepository.Photo(
                Uri.fromFile(input), input.getName(), root.getPath(), input.length(), 0, 0);
        if (original)
          require(repository.preview(photo).file.isFile(), "prepare cancellation fixture");
        var trace = ViewerTrace.open(ViewerTrace.OTHER);
        require(trace != null, "viewer cancellation trace");
        var current = new AtomicBoolean(true);
        var delivered = new AtomicInteger();
        var failures = new AtomicInteger();
        var display = countingDisplay(delivered, failures);
        long owner = ((1L << 62) | SystemClock.elapsedRealtimeNanos()) & ~7L;
        var result =
            new FutureTask<Void>(
                () -> {
                  long previous = DiagnosticLog.use(owner);
                  try {
                    ViewerPhotoLoad.read(
                        isolated, repository, photo, main, current::get, display, trace);
                  } finally {
                    DiagnosticLog.use(previous);
                  }
                  return null;
                });
        Thread worker = new Thread(result, "viewer-load-cancellation-fixture");
        int stage = original ? ViewerTrace.ORIGINAL : ViewerTrace.PREVIEW;
        int before;
        try {
          synchronized (lock) {
            worker.start();
            awaitAdmission(context, owner, worker, result);
            test.waitForIdleSync();
            before = delivered.get();
            require(before == (original ? 1 : 0), "only the prepared preview can be delivered");
            if (detached) trace.endAll(ViewerTrace.DETACHED);
            if (original) worker.interrupt();
            else current.set(false);
            require(!result.isDone(), "serial monitor still holds the obsolete stage");
          }
          result.get(5, TimeUnit.SECONDS);
        } finally {
          worker.interrupt();
          worker.join(5000);
          require(!worker.isAlive(), "cancelled viewer worker stopped");
        }
        if (!detached) trace.endAll(ViewerTrace.DETACHED);
        test.waitForIdleSync();
        require(
            delivered.get() == before && failures.get() == 0,
            "cancelled stage delivered neither an obsolete bitmap nor a failure");
        // Flushing keeps the cancellation assertion independent of scheduler/queue timing.
        stop(context);
        List<JSONObject> rows =
            events(DiagnosticExportChecks.unzip(DiagnosticExport.capture(context)));
        ended(
            rows,
            trace,
            stage == ViewerTrace.PREVIEW ? "preview" : "original",
            detached ? ViewerTrace.DETACHED : ViewerTrace.STALE,
            false);
        require(DiagnosticLog.startRecording(context), "restart viewer cancellation diagnostics");
      }

      var failedTrace = ViewerTrace.open(ViewerTrace.OTHER);
      var delivered = new AtomicInteger();
      var failures = new AtomicInteger();
      File absent = new File(root, "absent.jpg");
      var missing =
          new PhotoRepository.Photo(
              Uri.fromFile(absent), absent.getName(), root.getPath(), 100, 0, 0);
      ViewerPhotoLoad.read(
          isolated,
          repository,
          missing,
          main,
          () -> true,
          countingDisplay(delivered, failures),
          failedTrace);
      test.waitForIdleSync();
      require(delivered.get() == 0 && failures.get() == 2, "real read failure still reported");
      stop(context);
      List<JSONObject> rows =
          events(DiagnosticExportChecks.unzip(DiagnosticExport.capture(context)));
      ended(rows, failedTrace, "preview", ViewerTrace.FAILED, false);
      ended(rows, failedTrace, "original", ViewerTrace.FAILED, false);
    } finally {
      try {
        stop(context);
      } finally {
        try (var paths = Files.walk(root.toPath())) {
          for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList())
            Files.delete(path);
        }
      }
    }
  }

  private static ViewerPhotoLoad.Display countingDisplay(
      AtomicInteger delivered, AtomicInteger failures) {
    return new ViewerPhotoLoad.Display() {
      @Override
      public void preview(PhotoRepository.Preview source, Bitmap bitmap) {
        delivered.incrementAndGet();
        bitmap.recycle();
      }

      @Override
      public void original(PhotoRepository.Preview source, Bitmap bitmap) {
        delivered.incrementAndGet();
        bitmap.recycle();
      }

      @Override
      public void previewUnavailable() {
        failures.incrementAndGet();
      }

      @Override
      public void originalUnavailable(boolean legacy) {
        failures.incrementAndGet();
      }
    };
  }

  private static PhotoRepository.Photo admissionPhoto(File root, String name) throws Exception {
    File file = new File(root, name);
    Bitmap pixels = bitmap(16);
    try (var output = Files.newOutputStream(file.toPath())) {
      require(pixels.compress(Bitmap.CompressFormat.JPEG, 85, output), "synthetic admission JPEG");
    } finally {
      pixels.recycle();
    }
    return new PhotoRepository.Photo(Uri.fromFile(file), name, root.getPath(), file.length(), 0, 0);
  }

  private static void waitAndAbort(
      Context context,
      PhotoRepository repository,
      Object lock,
      PhotoRepository.Photo photo,
      long request,
      boolean interrupt,
      boolean restart)
      throws Exception {
    AtomicBoolean cancelled = new AtomicBoolean();
    AtomicBoolean preserved = new AtomicBoolean();
    FutureTask<PhotoRepository.Preview> result =
        new FutureTask<>(
            () -> {
              long previous = DiagnosticLog.use(request);
              try {
                return repository.previewForViewer(photo, cancelled::get);
              } finally {
                preserved.set(Thread.currentThread().isInterrupted());
                DiagnosticLog.use(previous);
              }
            });
    Thread worker = new Thread(result, "viewer-serial-admission-fixture");
    try {
      synchronized (lock) {
        worker.start();
        awaitAdmission(context, request, worker, result);
        if (restart) {
          stop(context);
          require(DiagnosticLog.startRecording(context), "restart recorder during serial wait");
        }
        if (interrupt) worker.interrupt();
        else cancelled.set(true);
        require(!result.isDone(), "serial cancellation is observed after monitor acquisition");
      }
      try {
        result.get(5, TimeUnit.SECONDS);
        throw new AssertionError("obsolete serial wait produced a preview");
      } catch (ExecutionException expected) {
        require(expected.getCause() instanceof InterruptedIOException, "serial wait abort type");
        require(preserved.get() == interrupt, "interrupt flag retained");
      }
    } finally {
      worker.interrupt();
      worker.join(5000);
      require(!worker.isAlive(), "serial admission test worker stopped");
    }
  }

  private static void awaitAdmission(
      Context context, long request, Thread worker, FutureTask<?> result) throws Exception {
    long deadline = SystemClock.uptimeMillis() + 5000;
    while (!result.isDone() && SystemClock.uptimeMillis() < deadline) {
      if (worker.getState() == Thread.State.BLOCKED) {
        var rows = events(DiagnosticExportChecks.unzip(DiagnosticExport.capture(context)));
        var attempts = admissions(rows, request);
        if (attempts.stream()
            .anyMatch(row -> "repository.admission_start".equals(row.optString("event")))) return;
      }
      Thread.sleep(16);
    }
    throw new AssertionError("viewer waits for the existing serial monitor");
  }

  private static List<JSONObject> admissions(List<JSONObject> rows, long owner) {
    List<SessionRequest> scopes =
        rows.stream()
            .filter(
                row ->
                    row.optLong("parent") == owner
                        && ("repository.preview.start".equals(row.optString("event"))
                            || "repository.sourcePreview.start".equals(row.optString("event"))))
            .map(row -> new SessionRequest(row.optInt("session"), row.optLong("request")))
            .toList();
    return rows.stream()
        .filter(
            row ->
                row.optString("event").startsWith("repository.admission_")
                    && (scopes.contains(
                            new SessionRequest(row.optInt("session"), row.optLong("parent")))
                        || (row.optLong("parent") == owner
                            && scopes.stream()
                                .anyMatch(scope -> scope.session() == row.optInt("session")))))
        .toList();
  }

  private static ViewerTrace openGridOriginal(Instrumentation test, MainActivity host)
      throws Exception {
    File file = File.createTempFile("viewer-frame-grid-", ".jpg", host.getCacheDir());
    try {
      Bitmap pixels = bitmap(76);
      try (var output = Files.newOutputStream(file.toPath())) {
        require(pixels.compress(Bitmap.CompressFormat.JPEG, 85, output), "synthetic grid JPEG");
      } finally {
        pixels.recycle();
      }
      PhotoRepository.Photo photo =
          new PhotoRepository.Photo(
              Uri.fromFile(file), file.getName(), file.getParent(), file.length(), 0, 0);
      ui(
          test,
          () -> {
            RankingResultChecks.set(host, "photos", List.of(photo));
            RankingResultChecks.set(host, "bundles", List.of(List.of(0)));
            RankingResultChecks.set(host, "albumFolder", file.getParent());
            RankingResultChecks.set(host, "filter", "すべて");
            RankingResultChecks.set(host, "rankFilter", 0);
            RankingResultChecks.set(host, "burstMembers", null);
            RankingResultChecks.set(host, "pendingRestore", null);
            RankingResultChecks.call(host, "gallery");
          });
      await(test, () -> gridCell(host) != null, "single-photo gallery cell laid out");
      ViewerTrace[] selected = {null};
      ui(
          test,
          () -> {
            require(gridCell(host).performClick(), "accept ordinary grid selection");
            selected[0] = (ViewerTrace) field(host, "viewerTrace");
            require(selected[0] != null, "grid selection has a trace");
          });
      await(
          test,
          () -> !selected[0].pending(ViewerTrace.ORIGINAL),
          "natural original frame from grid");
      ui(test, host::onBackPressed);
      return selected[0];
    } finally {
      Files.deleteIfExists(file.toPath());
    }
  }

  private static ThumbnailCell gridCell(MainActivity host) {
    return GalleryScreenChecks.firstPhoto((View) RankingResultChecks.get(host, "grid"));
  }

  private static ViewerTrace softwareWindow(Instrumentation test, MainActivity host, Bitmap bitmap)
      throws Exception {
    WindowManager[] panels = {null};
    ZoomImageView[] image = {null};
    boolean[] attached = {false};
    ViewerTrace trace = trace();
    try {
      ui(
          test,
          () -> {
            // The dialog's local manager avoids inheriting the activity window's renderer flag.
            var window = new Dialog(host).getWindow();
            window.clearFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
            panels[0] = window.getWindowManager();
            var params =
                new WindowManager.LayoutParams(
                    140,
                    140,
                    WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.OPAQUE);
            params.token = host.getWindow().getDecorView().getWindowToken();
            image[0] = new ZoomImageView(host);
            panels[0].addView(image[0], params);
            attached[0] = true;
          });
      await(
          test,
          () ->
              image[0].isAttachedToWindow() && image[0].getWidth() > 0 && image[0].getHeight() > 0,
          "software-only window laid out");
      ui(
          test,
          () -> {
            require(!image[0].isHardwareAccelerated(), "fixture has a software-only window");
            bind(image[0], trace, ViewerTrace.PREVIEW, bitmap);
          });
      await(test, () -> !trace.pending(ViewerTrace.PREVIEW), "software window terminal");
      return trace;
    } finally {
      ui(
          test,
          () -> {
            if (attached[0]) panels[0].removeViewImmediate(image[0]);
          });
    }
  }

  private static void await(Instrumentation test, BooleanSupplier ready, String description)
      throws InterruptedException {
    long deadline = SystemClock.uptimeMillis() + 5000;
    boolean[] done = {false};
    do {
      ui(test, () -> done[0] = ready.getAsBoolean());
      if (done[0]) return;
      Thread.sleep(16);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("Timed out: " + description);
  }

  private static void gridOriginal(List<JSONObject> rows, ViewerTrace trace) {
    JSONObject open = open(rows, trace);
    require("grid".equals(open.optString("origin")), "actual click opens a grid trace");
    List<JSONObject> original = stage(rows, trace, "original");
    require(
        names(original)
            .equals(
                List.of(
                    "viewer.start",
                    "viewer.decoded",
                    "viewer.bind",
                    "viewer.draw",
                    "viewer.frame_commit")),
        "same grid request follows the real original pipeline: " + names(original));
    long action = original.get(0).optLong("parent");
    int session = open.optInt("session");
    List<JSONObject> run = rows.stream().filter(row -> row.optInt("session") == session).toList();
    JSONObject taskStart = one(run, "task.start", action);
    JSONObject taskEnd = one(run, "task.end", action);
    var preview = stage(rows, trace, "preview");
    JSONObject previewStart = mark(preview, "viewer.start");
    JSONObject previewDecoded = mark(preview, "viewer.decoded");
    require(
        action > 0
            && "MainActivity.actions".equals(taskStart.optString("pool"))
            && "MainActivity.actions".equals(taskEnd.optString("pool"))
            && previewStart.optLong("parent") == action
            && ordered(
                taskStart, previewStart, previewDecoded, original.get(0), original.get(1), taskEnd),
        "both grid stages belong to one real actions task in the same session");
    var previewScopes =
        run.stream()
            .filter(
                row ->
                    "repository.preview.start".equals(row.optString("event"))
                        && row.optLong("parent") == action
                        && ordered(previewStart, row, previewDecoded))
            .toList();
    require(previewScopes.size() == 1, "grid preview has one repository scope");
    JSONObject scopeStart = previewScopes.get(0);
    long scope = scopeStart.optLong("request");
    JSONObject scopeEnd = one(run, "repository.preview.end", scope);
    require(
        ordered(previewStart, scopeStart, scopeEnd, previewDecoded),
        "grid preview repository scope ends before decode completes");
    List<JSONObject> previewAdmission =
        run.stream()
            .filter(
                row ->
                    row.optLong("parent") == scope
                        && row.optString("event").startsWith("repository.admission_")
                        && ordered(scopeStart, row, scopeEnd))
            .toList();
    require(
        (previewAdmission.size() == 1
                && "repository.admission_bypass".equals(previewAdmission.get(0).optString("event"))
                && "prepared_hit".equals(previewAdmission.get(0).optString("reason")))
            || (previewAdmission.size() == 2
                && names(previewAdmission)
                    .equals(List.of("repository.admission_start", "repository.admission_end"))
                && previewAdmission.get(0).optLong("request")
                    == previewAdmission.get(1).optLong("request")
                && "acquired".equals(previewAdmission.get(1).optString("outcome"))),
        "grid preview uses the viewer admission or prepared-hit path");
    require(
        run.stream()
                .filter(
                    row ->
                        row.optLong("parent") == action
                            && "repository.admission_bypass".equals(row.optString("event"))
                            && "jpeg_full".equals(row.optString("reason"))
                            && ordered(original.get(0), row, original.get(1)))
                .count()
            == 1,
        "grid original uses the viewer JPEG-full bypass");
    require(
        original.get(0).optLong("ns") >= open.optLong("ns")
            && original.get(1).optInt("width") == 76
            && original.get(1).optInt("height") == 76
            && original.get(3).optBoolean("hardware"),
        "grid original metrics and hardware draw");
  }

  private static JSONObject one(List<JSONObject> rows, String event, long request) {
    return mark(rows.stream().filter(row -> row.optLong("request") == request).toList(), event);
  }

  private static JSONObject mark(List<JSONObject> rows, String event) {
    var matches = rows.stream().filter(row -> event.equals(row.optString("event"))).toList();
    require(matches.size() == 1, "one " + event + " record");
    return matches.get(0);
  }

  private static boolean ordered(JSONObject... rows) {
    for (int i = 1; i < rows.length; i++) {
      long before = rows[i - 1].optLong("ns"), after = rows[i].optLong("ns");
      if (before > after
          || (before == after && rows[i - 1].optLong("seq") >= rows[i].optLong("seq")))
        return false;
    }
    return true;
  }

  private static void checkAdmissionSessionIsolation() throws Exception {
    var retainedStart =
        synthetic("repository.admission_start", 1).put("session", 1).put("parent", 42);
    var retainedEnd = synthetic("repository.admission_end", 2).put("session", 1).put("parent", 42);
    var scope =
        synthetic("repository.preview.start", 3)
            .put("session", 2)
            .put("parent", 100)
            .put("request", 42);
    var start = synthetic("repository.admission_start", 4).put("session", 2).put("parent", 42);
    var end = synthetic("repository.admission_end", 5).put("session", 2).put("parent", 42);
    var direct = synthetic("repository.admission_bypass", 6).put("session", 2).put("parent", 100);
    var rows = List.of(retainedStart, retainedEnd, scope, start, end, direct);
    require(
        admissions(rows, 100).equals(List.of(start, end, direct)),
        "retained sessions cannot duplicate the fixture's admission rows");
  }

  private static void checkExport() throws Exception {
    String source =
        String.join(
            "\n",
            synthetic("viewer.open", 1).put("origin", "grid").toString(),
            synthetic("viewer.decoded", 2)
                .put("stage", "preview")
                .put("width", 2)
                .put("height", 3)
                .put("allocation_bytes", 24)
                .toString(),
            synthetic("viewer.draw", 3).put("stage", "original").put("hardware", true).toString(),
            synthetic("viewer.end", 4)
                .put("stage", "original")
                .put("reason", "detached")
                .toString(),
            synthetic("viewer.end", 5).put("stage", "preview").put("reason", SECRET).toString(),
            synthetic("viewer.bind", 6).put("stage", SECRET).toString(),
            synthetic("viewer.open", 7).put("origin", SECRET).toString(),
            synthetic("viewer.decoded", 8)
                .put("stage", "preview")
                .put("width", -3)
                .put("height", 3)
                .put("allocation_bytes", 24)
                .toString(),
            synthetic("viewer.draw", 9).put("stage", "preview").put("hardware", "true").toString(),
            synthetic("viewer.secret", 10).toString(),
            synthetic("viewer.start", 11).put("stage", "preview").put("parent", 42).toString(),
            synthetic("viewer.start", 12).put("stage", "preview").put("parent", -2).toString(),
            synthetic("viewer.bind", 13).put("stage", "preview").put("parent", 42).toString(),
            synthetic("repository.admission_start", 14)
                .put("parent", 42)
                .put("lane", "serial")
                .toString(),
            synthetic("repository.admission_end", 15)
                .put("parent", 42)
                .put("lane", "serial")
                .put("outcome", "interrupted")
                .put("dropped", 3)
                .put("wait_ns", 100)
                .toString(),
            synthetic("repository.admission_end", 16)
                .put("parent", 42)
                .put("lane", "serial")
                .put("outcome", SECRET)
                .put("wait_ns", 100)
                .toString(),
            synthetic("repository.admission_end", 17)
                .put("parent", 42)
                .put("lane", "serial")
                .put("outcome", "acquired")
                .put("wait_ns", "100")
                .toString(),
            synthetic("repository.admission_bypass", 18)
                .put("parent", 42)
                .put("reason", "jpeg_full")
                .toString(),
            synthetic("task.start", 19).put("pool", "MainActivity.actions").toString(),
            synthetic("task.end", 20).put("pool", SECRET).toString());
    Map<String, String> exported =
        DiagnosticExportChecks.unzip(
            DiagnosticExport.archive(
                Map.of("events.jsonl", source.getBytes(StandardCharsets.UTF_8))));
    List<JSONObject> rows = events(exported);
    require(
        !exported.get("events.jsonl").contains(SECRET) && rows.size() == 12,
        "viewer export strips forbidden fields and rejects invalid rows");
    require(
        "grid".equals(rows.get(0).getString("origin"))
            && rows.get(1).getInt("allocation_bytes") == 24
            && rows.get(2).getBoolean("hardware")
            && "detached".equals(rows.get(3).getString("reason"))
            && !rows.get(1).has("position")
            && rows.get(4).getLong("parent") == 42
            && !rows.get(5).has("parent")
            && !rows.get(6).has("parent")
            && !rows.get(7).has("position")
            && rows.get(8).getLong("wait_ns") == 100
            && rows.get(8).getLong("dropped") == 3
            && "jpeg_full".equals(rows.get(9).getString("reason"))
            && "MainActivity.actions".equals(rows.get(10).getString("pool"))
            && !rows.get(11).has("pool"),
        "viewer and admission export keeps only event-specific fields");
  }

  private static JSONObject synthetic(String event, int seq) throws Exception {
    return new JSONObject()
        .put("event", event)
        .put("seq", seq)
        .put("ns", seq * 100)
        .put("request", FIXTURE_REQUEST)
        .put("session", SESSION)
        .put("position", 8253)
        .put("uri", SECRET)
        .put("path", SECRET)
        .put("exception", SECRET)
        .put("name", SECRET);
  }

  private static List<JSONObject> events(Map<String, String> entries) throws Exception {
    List<JSONObject> events = new ArrayList<>();
    for (String entry : List.of("previous.jsonl", "events.jsonl"))
      for (String line : entries.getOrDefault(entry, "").split("\n"))
        if (!line.isEmpty()) events.add(new JSONObject(line));
    return events;
  }

  private static Runnable holdDrawnFrame(
      Instrumentation test, View shell, ZoomImageView view, ViewerTrace trace, Bitmap bitmap)
      throws Exception {
    return holdDrawnFrame(test, shell, view, () -> bind(view, trace, ViewerTrace.PREVIEW, bitmap));
  }

  private static Runnable holdDrawnFrame(
      Instrumentation test, View shell, ZoomImageView view, Runnable bind) throws Exception {
    Runnable[] held = {null};
    ui(
        test,
        () -> {
          bind.run();
          ViewTreeObserver observer = view.getViewTreeObserver();
          observer.addOnPreDrawListener(
              new ViewTreeObserver.OnPreDrawListener() {
                @Override
                public boolean onPreDraw() {
                  Object binding = field(view, "viewerBind");
                  if (binding == null) return true;
                  Runnable frame = (Runnable) field(binding, "frame");
                  if (frame != null && observer.unregisterFrameCommitCallback(frame)) {
                    held[0] = frame;
                    observer.removeOnPreDrawListener(this);
                  }
                  return true;
                }
              });
        });
    ConsistencyLayoutChecks.frame(test, shell);
    ui(
        test,
        () ->
            require(
                held[0] != null && (boolean) field(held[0], "drawn"),
                "held callback belongs to a natural hardware draw"));
    return held[0];
  }

  private static void success(
      List<JSONObject> rows, ViewerTrace trace, String stage, Bitmap bitmap) {
    List<JSONObject> actual = stage(rows, trace, stage);
    require(
        names(actual)
            .equals(
                List.of(
                    "viewer.start",
                    "viewer.decoded",
                    "viewer.bind",
                    "viewer.draw",
                    "viewer.frame_commit")),
        "complete " + stage + " sequence: " + names(actual));
    JSONObject decode = actual.get(1);
    require(
        decode.optInt("width") == bitmap.getWidth()
            && decode.optInt("height") == bitmap.getHeight()
            && decode.optInt("allocation_bytes") == bitmap.getAllocationByteCount()
            && actual.get(3).optBoolean("hardware"),
        "decoded bitmap metrics and hardware draw");
  }

  private static void ended(
      List<JSONObject> rows, ViewerTrace trace, String stage, String reason, boolean drew) {
    List<JSONObject> actual = stage(rows, trace, stage);
    require(
        actual.stream().filter(ViewerTraceChecks::terminal).count() == 1
            && "viewer.end".equals(actual.get(actual.size() - 1).optString("event"))
            && reason.equals(actual.get(actual.size() - 1).optString("reason"))
            && names(actual).stream().filter("viewer.draw"::equals).count() == (drew ? 1 : 0),
        "terminated " + stage + " once without a commit: " + reason + " " + names(actual));
  }

  private static JSONObject open(List<JSONObject> rows, ViewerTrace trace) {
    long request = (long) field(trace, "request");
    for (int i = rows.size() - 1; i >= 0; i--) {
      JSONObject row = rows.get(i);
      if (row.optLong("request") == request && "viewer.open".equals(row.optString("event")))
        return row;
    }
    throw new AssertionError("Viewer request did not retain its open event");
  }

  private static List<JSONObject> stage(List<JSONObject> rows, ViewerTrace trace, String stage) {
    JSONObject open = open(rows, trace);
    return rows.stream()
        .filter(
            e ->
                e.optLong("request") == open.optLong("request")
                    && e.optInt("session") == open.optInt("session")
                    && stage.equals(e.optString("stage")))
        .toList();
  }

  private static List<String> names(List<JSONObject> rows) {
    return rows.stream().map(e -> e.optString("event")).toList();
  }

  private static boolean terminal(JSONObject row) {
    return "viewer.end".equals(row.optString("event"))
        || "viewer.frame_commit".equals(row.optString("event"));
  }

  private static void bind(ZoomImageView image, ViewerTrace trace, int stage, Bitmap bitmap) {
    trace.started(stage);
    trace.decoded(stage, bitmap);
    image.setViewerBitmap(bitmap, false, trace, stage, () -> true);
  }

  private static void fail(ViewerTrace trace, int stage) {
    trace.started(stage);
    trace.end(stage, ViewerTrace.FAILED);
  }

  private static void drawInSoftware(ZoomImageView image) {
    Bitmap target =
        Bitmap.createBitmap(image.getWidth(), image.getHeight(), Bitmap.Config.ARGB_8888);
    try {
      image.draw(new Canvas(target));
    } finally {
      target.recycle();
    }
  }

  private static Bitmap bitmap(int size) {
    Bitmap image = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
    image.eraseColor(size == 24 ? 0xffc47130 : 0xff36a25a);
    return image;
  }

  private static ViewerTrace trace() {
    ViewerTrace trace = ViewerTrace.open(ViewerTrace.OTHER);
    require(trace != null, "recorder produced a trace");
    return trace;
  }

  private static Object field(Object receiver, String name) {
    try {
      Field field = receiver.getClass().getDeclaredField(name);
      field.setAccessible(true);
      return field.get(receiver);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError(error);
    }
  }

  private static void stop(Context context) {
    DiagnosticLog.Recorder recorder = DiagnosticLog.currentRecorder();
    if (recorder != null)
      require(DiagnosticLog.stopRecording(context, recorder), "stop viewer recording");
  }

  private static void ui(Instrumentation test, Runnable action) {
    TagDetailChecks.ui(test, action);
  }

  private static void require(boolean value, String message) {
    if (!value) throw new AssertionError(message);
  }
}
