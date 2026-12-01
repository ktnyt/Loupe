package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.content.Context;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;
import org.json.JSONObject;

/** Runs the actual job on a dedicated emulator, using one synthetic derived cache file. */
final class PreparationDiagnosticsChecks {
  static String run(Instrumentation test) throws Exception {
    require("ranchu".equals(Build.HARDWARE) && Build.VERSION.SDK_INT >= 31, "API 31+ emulator");
    DiagnosticExportChecks.checkPreparationTelemetry();
    Context context = test.getTargetContext();
    require(DiagnosticLog.currentRecorder() != null, "diagnostic recording is active");
    JobScheduler scheduler = context.getSystemService(JobScheduler.class);
    String target = " -u current " + context.getPackageName() + " 7013";
    var field = PhotoRepository.class.getDeclaredField("PUBLISH_LOCK");
    field.setAccessible(true);
    File cache = new File(context.getFilesDir(), "prepared-previews");
    require(cache.isDirectory() || cache.mkdir(), "derived cache directory");
    File orphan = Files.createTempFile(cache.toPath(), "fixture-", ".webp").toFile();
    scheduler.cancel(7013);
    try {
      long marker = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
      DiagnosticLog.event("input.back", marker);
      JSONObject boundary = await(context, null, "input.back", marker, null);
      Window current = new Window(marker, boundary.getLong("seq"), boundary.getLong("ns"));
      long request;
      JSONObject stop;
      synchronized (field.get(null)) {
        PreviewPreparationJob.schedule(context);
        String start = shell(test, "cmd jobscheduler run -f" + target);
        require(start.contains("Running job"), "start 7013: " + start);
        JSONObject prune = await(context, current, "preparation.phase", 0, "PRUNE");
        request = prune.getLong("request");
        long deadline = SystemClock.elapsedRealtime() + 5_000;
        while (!pruneWaiting() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20);
        require(pruneWaiting(), "worker is waiting at the prune lock");
        String timeout = shell(test, "cmd jobscheduler timeout" + target);
        require(!timeout.contains("Error") && !timeout.contains("Exception"), timeout);
        stop = await(context, current, "preparation.stop", request, "PRUNE");
        require(stop.getInt("stop_reason") == JobParameters.STOP_REASON_TIMEOUT, "OS timeout");
        require(
            find(context, current, row("preparation.exit", request, null)) == null,
            "stop arrives while worker is still blocked");
      }
      JSONObject exit = await(context, current, "preparation.exit", request, null);
      require(exit.getLong("ns") >= stop.getLong("ns"), "worker exits after OS timeout");
      require(orphan.isFile(), "cancellation preserves the derived fixture");
      JSONObject enqueued =
          find(
              context,
              current,
              candidate ->
                  row("task.enqueue", 0, null).test(candidate)
                      && candidate.optLong("parent") == request
                      && "PreviewPreparation.worker".equals(candidate.optString("pool")));
      require(enqueued != null, "export contains correlated queue boundary");
      long task = enqueued.getLong("request");
      JSONObject started = await(context, current, "task.start", task, null);
      JSONObject ended = await(context, current, "task.end", task, null);
      require(
          enqueued.getLong("dropped") == stop.getLong("dropped")
              && stop.getLong("dropped") == exit.getLong("dropped"),
          "no diagnostics dropped while the job ran");
      require(
          enqueued.getLong("ns") <= started.getLong("ns")
              && started.getLong("ns") <= stop.getLong("ns")
              && exit.getLong("ns") <= ended.getLong("ns"),
          "actual worker boundaries");
      return "PASS preparation diagnostics: exported phases, OS timeout during prune, worker exit";
    } finally {
      scheduler.cancel(7013);
      Files.deleteIfExists(orphan.toPath());
    }
  }

  private static boolean pruneWaiting() {
    return Thread.getAllStackTraces().entrySet().stream()
        .anyMatch(
            thread ->
                thread.getKey().getState() == Thread.State.BLOCKED
                    && java.util.Arrays.stream(thread.getValue())
                        .anyMatch(
                            frame ->
                                PhotoRepository.class.getName().equals(frame.getClassName())
                                    && "prunePrepared".equals(frame.getMethodName())));
  }

  private static String shell(Instrumentation test, String command) throws Exception {
    try (var out =
        new ParcelFileDescriptor.AutoCloseInputStream(
            test.getUiAutomation().executeShellCommand(command))) {
      return new String(out.readAllBytes(), StandardCharsets.UTF_8).trim();
    }
  }

  private static Predicate<JSONObject> row(String event, long request, String stage) {
    return candidate ->
        event.equals(candidate.optString("event"))
            && (request == 0 || request == candidate.optLong("request"))
            && (stage == null || stage.equals(candidate.optString("stage")));
  }

  private static JSONObject await(
      Context context, Window current, String event, long request, String stage) throws Exception {
    long deadline = SystemClock.elapsedRealtime() + 5_000;
    do {
      var found = find(context, current, row(event, request, stage));
      if (found != null) return found;
      SystemClock.sleep(40);
    } while (SystemClock.elapsedRealtime() < deadline);
    throw new AssertionError("missing exported " + event + " " + stage);
  }

  private static JSONObject find(Context context, Window current, Predicate<JSONObject> accept)
      throws Exception {
    var files = DiagnosticExportChecks.unzip(DiagnosticExport.capture(context));
    int session = 0;
    for (String file : new String[] {"previous.jsonl", "events.jsonl"}) {
      for (String line : files.getOrDefault(file, "").split("\n")) {
        if (line.isEmpty()) continue;
        JSONObject row = new JSONObject(line);
        if (current != null) {
          // The ZIP renumbers sessions when an older recording rotates out.
          if (current.matchesMarker(row)) session = row.getInt("session");
          if (session == 0
              || row.getInt("session") != session
              || row.getLong("seq") <= current.seq()) continue;
        }
        if (accept.test(row)) return row;
      }
    }
    return null;
  }

  private record Window(long request, long seq, long ns) {
    boolean matchesMarker(JSONObject row) throws Exception {
      return "input.back".equals(row.getString("event"))
          && row.getLong("request") == request
          && row.getLong("seq") == seq
          && row.getLong("ns") == ns;
    }
  }

  private static void require(boolean pass, String message) {
    if (!pass) throw new AssertionError(message);
  }
}
