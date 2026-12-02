package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.json.JSONObject;

/** Runs the actual job on a dedicated emulator, using one synthetic derived cache file. */
final class PreparationDiagnosticsChecks {
  static String run(Instrumentation test, String expectedRecorder) throws Exception {
    require("ranchu".equals(Build.HARDWARE) && Build.VERSION.SDK_INT >= 31, "API 31+ emulator");
    DiagnosticExportChecks.checkPreparationTelemetry();
    Context context = test.getTargetContext();
    try (var recording = new FixtureRecording(test, context)) {
      recording.start(expectedRecorder);
      runJob(test, context, recording.exportContext);
      recording.newPrep = "updated";
      require(
          DiagnosticLog.currentRecorder() == recording.recorder(),
          "preparation recorder detached during the job");
    }
    return "PASS preparation diagnostics: exported phases, OS timeout during prune, retained worker exit and recorder state";
  }

  private static void runJob(Instrumentation test, Context context, Context logging)
      throws Exception {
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
      JSONObject boundary = await(logging, null, "input.back", marker, null);
      Window current = new Window(marker, boundary.getLong("seq"), boundary.getLong("ns"));
      long request;
      JSONObject stop;
      synchronized (field.get(null)) {
        PreviewPreparationJob.schedule(context);
        String start = shell(test, "cmd jobscheduler run -f" + target);
        require(start.contains("Running job"), "start 7013: " + start);
        JSONObject prune = await(logging, current, "preparation.phase", 0, "PRUNE");
        request = prune.getLong("request");
        long deadline = SystemClock.elapsedRealtime() + 5_000;
        while (!pruneWaiting() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20);
        require(pruneWaiting(), "worker is waiting at the prune lock");
        String timeout = shell(test, "cmd jobscheduler timeout" + target);
        require(!timeout.contains("Error") && !timeout.contains("Exception"), timeout);
        stop = await(logging, current, "preparation.stop", request, "PRUNE");
        require(stop.getInt("stop_reason") == JobParameters.STOP_REASON_TIMEOUT, "OS timeout");
        require(
            find(logging, current, row("preparation.exit", request, null)) == null,
            "stop arrives while worker is still blocked");
      }
      JSONObject exit = await(logging, current, "preparation.exit", request, null);
      require(exit.getLong("ns") >= stop.getLong("ns"), "worker exits after OS timeout");
      require(orphan.isFile(), "cancellation preserves the derived fixture");
      JSONObject enqueued =
          find(
              logging,
              current,
              candidate ->
                  row("task.enqueue", 0, null).test(candidate)
                      && candidate.optLong("parent") == request
                      && "PreviewPreparation.worker".equals(candidate.optString("pool")));
      require(enqueued != null, "export contains correlated queue boundary");
      long task = enqueued.getLong("request");
      JSONObject started = await(logging, current, "task.start", task, null);
      JSONObject ended = await(logging, current, "task.end", task, null);
      require(
          enqueued.getLong("dropped") == stop.getLong("dropped")
              && stop.getLong("dropped") == exit.getLong("dropped"),
          "no diagnostics dropped while the job ran");
      require(
          enqueued.getLong("ns") <= started.getLong("ns")
              && started.getLong("ns") <= stop.getLong("ns")
              && exit.getLong("ns") <= ended.getLong("ns"),
          "actual worker boundaries");
      awaitRetainedExit(logging, request, stop, exit);
    } finally {
      scheduler.cancel(7013);
      Files.deleteIfExists(orphan.toPath());
    }
  }

  private static final class FixtureRecording implements AutoCloseable {
    final Instrumentation test;
    final Context caller;
    final DiagnosticLog.Recorder original;
    final SharedPreferences settings;
    final Map<String, ?> initialSettings;
    final String preferenceState;
    final boolean debug;
    Context exportContext;
    Path root;
    DiagnosticLog.Recorder owned;
    String fixtureStart = "not_attempted";
    String priorPrep = "not_checked";
    String newPrep = "not_observed";
    String sdPreserved = "not_checked";
    String callerPrepPreserved = "not_checked";
    byte[] callerSd;
    byte[] callerPrep;
    Path priorBackup;
    byte[] backupBytes;

    FixtureRecording(Instrumentation test, Context caller) {
      this.test = test;
      this.caller = caller;
      original = DiagnosticLog.currentRecorder();
      settings = caller.getSharedPreferences("diagnostics", Context.MODE_PRIVATE);
      initialSettings = Map.copyOf(settings.getAll());
      preferenceState =
          !settings.contains("record")
              ? "unset"
              : settings.getBoolean("record", false) ? "on" : "off";
      debug = (caller.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    void start(String expected) throws Exception {
      try {
        if (expected != null) {
          require(
              debug
                  && !caller.getPackageName().equals("jp.nano.rawgallery")
                  && (expected.equals("caller")
                      || expected.equals("fixture")
                      || expected.equals("caller_with_prior")),
              "recorder calibration requires a dedicated clone and a valid source");
          String expectedSource = expected.equals("caller_with_prior") ? "caller" : expected;
          require(expectedSource.equals(source()), "unexpected calibration recorder source");
        }
        // startRecording also returns true for an existing recorder. Recheck and bind ownership
        // while holding the same lock as the production start/stop operations.
        var field = DiagnosticLog.class.getDeclaredField("CONFIG");
        field.setAccessible(true);
        synchronized (field.get(null)) {
          require(
              DiagnosticLog.currentRecorder() == original,
              "caller recorder changed before preparation fixture acquisition");
          if (original == null) startOwned();
          else {
            exportContext = caller;
            fixtureStart = "not_needed";
          }
        }
        snapshotCaller();
        if (original != null) backupPrior();
        else priorPrep = "left_in_place";
        if ("caller_with_prior".equals(expected))
          require("backed_up".equals(priorPrep), "calibration requires prior preparation evidence");
      } finally {
        status("start", "not_checked");
      }
    }

    private void startOwned() throws Exception {
      fixtureStart = "failed";
      root = Files.createTempDirectory(caller.getCacheDir().toPath(), "preparation-job");
      String preferences = root.getFileName().toString();
      exportContext =
          new ContextWrapper(caller) {
            @Override
            public File getFilesDir() {
              return root.toFile();
            }

            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
              return "diagnostics".equals(name)
                  ? caller.getSharedPreferences(preferences, mode)
                  : super.getSharedPreferences(name, mode);
            }
          };
      boolean started;
      try {
        started = DiagnosticLog.startRecording(exportContext);
      } finally {
        owned = DiagnosticLog.currentRecorder();
      }
      require(started && owned != null, "preparation fixture writer did not stay active");
      fixtureStart = "started";
    }

    private void snapshotCaller() throws Exception {
      var directory = new File(caller.getFilesDir(), "diagnostics");
      synchronized (DiagnosticLog.FILES) {
        callerSd = DiagnosticExport.read(directory, SdImportLatency.FILE, SdImportLatency.LIMIT);
        callerPrep =
            DiagnosticExport.read(directory, PreparationRetention.FILE, PreparationRetention.LIMIT);
      }
    }

    private void backupPrior() throws Exception {
      priorPrep = "backup_failed";
      JSONObject prior = DiagnosticExport.retainedPreparation(callerPrep, new HashMap<>());
      if (prior.length() == 0) {
        priorPrep = "absent";
        return;
      }
      // Keep the sanitized prior snapshot in a separate durable, app-private test directory.
      // Do not restore it into the caller's live slot or remove it during fixture teardown.
      backupBytes = prior.toString().getBytes(StandardCharsets.UTF_8);
      priorBackup =
          Files.createTempDirectory(caller.getFilesDir().toPath(), "preparation-prior-")
              .resolve(PreparationRetention.FILE);
      try (var out = new FileOutputStream(priorBackup.toFile())) {
        out.write(backupBytes);
        out.getFD().sync();
      }
      require(
          Arrays.equals(backupBytes, Files.readAllBytes(priorBackup)),
          "prior snapshot backup did not verify");
      priorPrep = "backed_up";
    }

    DiagnosticLog.Recorder recorder() {
      return original == null ? owned : original;
    }

    private String source() {
      return original == null ? "fixture" : "caller";
    }

    private void status(String phase, String preserved) {
      var values = new Bundle();
      values.putString(
          "loupePreparationRecorder",
          "phase="
              + phase
              + " initialActive="
              + (original != null)
              + " prefState="
              + preferenceState
              + " debug="
              + debug
              + " recorderSource="
              + source()
              + " fixtureStart="
              + fixtureStart
              + " callerIdentityPrefsPreserved="
              + preserved
              + " sdRetainedPreserved="
              + sdPreserved
              + " callerPrepPreserved="
              + callerPrepPreserved
              + " priorPrep="
              + priorPrep
              + " newPrep="
              + newPrep);
      test.sendStatus(0, values);
    }

    @Override
    public void close() throws Exception {
      boolean preserved;
      try {
        if (owned != null)
          require(
              DiagnosticLog.stopRecording(exportContext, owned),
              "preparation fixture writer did not stop cleanly");
        if (root != null) {
          require(
              caller.deleteSharedPreferences(root.getFileName().toString()),
              "could not remove the preparation fixture preferences");
          try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).collect(Collectors.toList()))
              Files.delete(path);
          }
        }
        verifyRetainedState();
      } finally {
        preserved =
            DiagnosticLog.currentRecorder() == original
                && initialSettings.equals(settings.getAll());
        status("finish", preserved ? "true" : "false");
      }
      require(preserved, "preparation fixture changed the caller recorder or preferences");
    }

    private void verifyRetainedState() throws Exception {
      var directory = new File(caller.getFilesDir(), "diagnostics");
      synchronized (DiagnosticLog.FILES) {
        if (callerSd != null) {
          boolean same =
              Arrays.equals(
                  callerSd,
                  DiagnosticExport.read(directory, SdImportLatency.FILE, SdImportLatency.LIMIT));
          sdPreserved = Boolean.toString(same);
          require(same, "preparation fixture changed the caller's retained SD record");
        }
        if (callerPrep != null && original == null) {
          boolean same =
              Arrays.equals(
                  callerPrep,
                  DiagnosticExport.read(
                      directory, PreparationRetention.FILE, PreparationRetention.LIMIT));
          callerPrepPreserved = Boolean.toString(same);
          require(same, "owned preparation fixture changed caller preparation evidence");
        }
      }
      if ("backed_up".equals(priorPrep)) {
        priorPrep = "backup_failed";
        require(
            Arrays.equals(backupBytes, Files.readAllBytes(priorBackup)),
            "previous preparation backup did not survive the fixture");
        priorPrep = "backed_up";
      }
    }
  }

  private static void awaitRetainedExit(
      Context logging, long request, JSONObject stop, JSONObject exit) throws Exception {
    long deadline = SystemClock.elapsedRealtime() + 5_000;
    do {
      String retained =
          DiagnosticExportChecks.unzip(DiagnosticExport.capture(logging))
              .get(PreparationRetention.FILE);
      if (retained != null) {
        var stopped = new JSONObject(retained).optJSONObject("stopped");
        if (stopped != null
            && stopped.getJSONObject("accepted").getLong("request") == request
            && "observed".equals(stopped.getString("exit_state"))) {
          require(
              stopped.getJSONObject("stop").getLong("ns") == stop.getLong("ns")
                  && stopped.getJSONObject("exit").getLong("ns") == exit.getLong("ns"),
              "retained preparation boundaries differ from the exported job events");
          return;
        }
      }
      SystemClock.sleep(40);
    } while (SystemClock.elapsedRealtime() < deadline);
    throw new AssertionError("missing durable preparation stop and worker exit");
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
