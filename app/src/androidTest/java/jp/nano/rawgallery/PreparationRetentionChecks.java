package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;

/** Uses the real recorder and ZIP exporter in an isolated private directory. */
final class PreparationRetentionChecks {
  private static final String PRIVATE = "fixture-secret-content://photo/path.jpg";
  private static final String FILL = "f".repeat(48 * 1024);
  private static final int ROTATION_LINES =
      4 * (DiagnosticExport.EVENT_FILE_LIMIT / FILL.length() + 2);
  private static final long MARKER = 193_601;

  static String run(Instrumentation test) throws Exception {
    Context context = test.getTargetContext();
    require("ranchu".equals(Build.HARDWARE), "dedicated emulator only");
    File root =
        Files.createTempDirectory(context.getCacheDir().toPath(), "preparation-retention").toFile();
    String checkPrefs = root.getName(), callerPrefs = root.getName() + "-caller";
    Context isolated = fixtureContext(context, root, checkPrefs);
    try {
      withIsolatedRecorder(
          context,
          isolated,
          () -> {
            checkPreferenceRestoration(
                fixtureContext(context, new File(root, "caller"), callerPrefs), isolated);
            checkRetention(isolated, root.toPath().resolve("diagnostics"));
          });
      return "PASS retained preparation: rotation, saturated queue, late exit, opt-out preferences,"
          + " ZIP validation and isolated write failure";
    } finally {
      context.deleteSharedPreferences(checkPrefs);
      context.deleteSharedPreferences(callerPrefs);
      try (var children = Files.walk(root.toPath())) {
        for (Path path :
            children
                .sorted(Comparator.reverseOrder())
                .collect(java.util.stream.Collectors.toList())) Files.deleteIfExists(path);
      }
    }
  }

  private static Context fixtureContext(Context context, File root, String prefsName) {
    return new ContextWrapper(context) {
      @Override
      public File getFilesDir() {
        return root;
      }

      @Override
      public SharedPreferences getSharedPreferences(String name, int mode) {
        return context.getSharedPreferences(prefsName, mode);
      }
    };
  }

  @FunctionalInterface
  private interface Checks {
    void run() throws Exception;
  }

  private static SharedPreferences settings(Context context) {
    return context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE);
  }

  private static void withIsolatedRecorder(Context caller, Context isolated, Checks checks)
      throws Exception {
    var original = DiagnosticLog.currentRecorder();
    SharedPreferences callerSettings = settings(caller);
    boolean hadSetting = callerSettings.contains("record");
    boolean recorded = callerSettings.getBoolean("record", false);
    try {
      // The isolated preference is used for stopping the process-wide recorder too.
      if (original != null)
        require(DiagnosticLog.stopRecording(isolated, original), "stop caller recorder");
      checks.run();
    } finally {
      var active = DiagnosticLog.currentRecorder();
      if (active != null && active != original)
        require(DiagnosticLog.stopRecording(isolated, active), "stop isolated recorder");
      if (original != null && DiagnosticLog.currentRecorder() == null) {
        Context restore =
            new ContextWrapper(caller) {
              @Override
              public SharedPreferences getSharedPreferences(String name, int mode) {
                return settings(isolated);
              }
            };
        require(DiagnosticLog.startRecording(restore), "restore caller recorder");
      }
      require(
          (DiagnosticLog.currentRecorder() != null) == (original != null),
          "caller recorder state changed");
      require(
          callerSettings.contains("record") == hadSetting
              && callerSettings.getBoolean("record", false) == recorded,
          "caller opt-in setting changed");
    }
  }

  private static void checkPreferenceRestoration(Context caller, Context isolated)
      throws Exception {
    SharedPreferences prefs = settings(caller);
    for (int i = 0; i < 3; i++) {
      boolean active = i != 1;
      if (active) require(DiagnosticLog.startRecording(caller), "start caller control");
      if (i == 0) require(prefs.edit().remove("record").commit(), "seed missing opt-in");
      else require(prefs.edit().putBoolean("record", active).commit(), "seed explicit opt-in");
      try {
        withIsolatedRecorder(
            caller,
            isolated,
            () -> {
              require(DiagnosticLog.currentRecorder() == null, "caller recorder still attached");
              require(DiagnosticLog.startRecording(isolated), "start isolated control");
            });
      } finally {
        var restored = DiagnosticLog.currentRecorder();
        if (restored != null)
          require(DiagnosticLog.stopRecording(isolated, restored), "stop caller control");
      }
    }
  }

  private static void checkRetention(Context isolated, Path folder) throws Exception {
    Path file = folder.resolve(PreparationRetention.FILE);
    require(DiagnosticLog.startRecording(isolated), "start isolated writer");
    var recording = DiagnosticLog.currentRecorder();
    PreparationTrace first = new PreparationTrace();
    first.phase(PreparationTrace.Stage.WORKER_SETUP);
    first.pruneProgress(21);
    first.phase(PreparationTrace.Stage.PRUNE);
    first.stop(first.stage, -1);
    await(isolated, "stopped", first.request, "unknown");

    PreparationTrace second = new PreparationTrace();
    second.phase(PreparationTrace.Stage.WORKER_SETUP);
    first.exit();
    JSONObject late = await(isolated, "stopped", first.request, "observed");
    require(request(late.getJSONObject("latest")) == second.request, "late exit changed latest");
    JSONObject firstStopped = late.getJSONObject("stopped");
    require(firstStopped.getJSONObject("stop").getInt("stop_reason") == -1, "stop reason");
    require(firstStopped.getJSONObject("exit").getInt("prune_checked") == 21, "late exit count");
    require(firstStopped.getJSONObject("observation").getString("stage").equals("PRUNE"), "stage");

    // Retain an exit that arrived before the OS callback, even after the next acceptance.
    second.phase(PreparationTrace.Stage.FINISH);
    second.exit();
    PreparationTrace third = new PreparationTrace();
    second.stop(second.stage, 3);
    first.exit();
    JSONObject reverse = await(isolated, "stopped", second.request, "observed");
    require(
        request(reverse.getJSONObject("latest")) == third.request, "reverse order changed latest");
    JSONObject stopped = reverse.getJSONObject("stopped");
    require(
        stopped.getJSONObject("exit").getLong("seq") < stopped.getJSONObject("stop").getLong("seq"),
        "exit-before-stop ordering");
    require(stopped.getJSONObject("stop").getInt("stop_reason") == 3, "new stop reason");

    awaitGenericPreparation(isolated, first.request, second.request);

    // More than three complete file fills. Rotate out the fixture attempts from both files.
    for (int i = 0; i < ROTATION_LINES; i++) {
      DiagnosticLog.event("video.prepared", MARKER, "fixture", FILL);
    }
    // A newer generic preparation event can survive without changing the retained attempts.
    long unrelated = DiagnosticLog.id();
    DiagnosticLog.event(
        recording,
        "preparation.stop",
        unrelated,
        "stage",
        "QUEUED",
        "queued_ns",
        SystemClock.elapsedRealtimeNanos(),
        "worker_started_ns",
        0,
        "stop_reason",
        -1);
    long lastMarker = DiagnosticLog.id();
    DiagnosticLog.event(recording, "video.prepared", lastMarker, "elapsed_ms", 1);
    require(DiagnosticLog.stopRecording(isolated, recording), "drain isolated writer");
    Path previous = folder.resolve("previous.jsonl");
    require(Files.isRegularFile(previous) && Files.size(previous) > 0, "writer did not rotate");
    Map<String, String> rotated = DiagnosticExportChecks.unzip(DiagnosticExport.capture(isolated));
    Set<Long> fixtureRequests = Set.of(first.request, second.request, third.request);
    List<JSONObject> current = genericRows(rotated, "events.jsonl");
    List<JSONObject> previousRows = genericRows(rotated, "previous.jsonl");
    for (String name : new String[] {"previous.jsonl", "events.jsonl"}) {
      require(
          Files.size(folder.resolve(name)) <= DiagnosticExport.EVENT_FILE_LIMIT,
          "rotated event file exceeds export limit: " + name);
      for (String line : Files.readAllLines(folder.resolve(name), StandardCharsets.UTF_8)) {
        JSONObject row = new JSONObject(line);
        require(
            !row.getString("event").startsWith("preparation.")
                || !fixtureRequests.contains(row.getLong("request")),
            "old fixture preparation row survived rotation in " + name);
      }
    }
    require(
        findEvent(current, "preparation.stop", unrelated) != null
            || findEvent(previousRows, "preparation.stop", unrelated) != null,
        "unrelated generic preparation row missing after rotation");
    JSONObject marker = findEvent(current, "video.prepared", lastMarker);
    require(marker != null && marker.getInt("elapsed_ms") == 1, "last generic marker missing");
    JSONObject persisted = new JSONObject(rotated.get(PreparationRetention.FILE));
    require(request(persisted.getJSONObject("latest")) == third.request, "latest lost to rotation");
    JSONObject persistedStop = persisted.getJSONObject("stopped");
    require(request(persistedStop) == second.request, "stop lost to rotation");
    require(
        persistedStop.getJSONObject("exit").getLong("seq")
            == stopped.getJSONObject("exit").getLong("seq"),
        "exit lost to rotation");
    require(
        persistedStop.getJSONObject("stop").getInt("session") == marker.getInt("session"),
        "ZIP session mismatch");
    require(Files.size(file) <= PreparationRetention.LIMIT, "retained size");

    byte[] before = Files.readAllBytes(file);
    third.exit();
    require(
        java.util.Arrays.equals(before, Files.readAllBytes(file)),
        "opt-out late exit modified file");
    require(DiagnosticLog.startRecording(isolated), "restart isolated writer");
    PreparationTrace restarted = new PreparationTrace();
    third.stop(third.stage, 3);
    JSONObject across = await(isolated, "latest", restarted.request, "unknown");
    require(
        request(across.getJSONObject("stopped")) == second.request,
        "restart lost stop or accepted old callbacks");
    require(
        DiagnosticLog.stopRecording(isolated, DiagnosticLog.currentRecorder()),
        "stop restarted writer");

    checkCorruptInput(isolated, file);
    checkWriterFailure(isolated, folder);
    checkQueueSaturation(isolated);
    checkDuplicateRoleCorruption(isolated, file);
  }

  private static void awaitGenericPreparation(Context isolated, long first, long second)
      throws Exception {
    long deadline = SystemClock.elapsedRealtime() + 5000;
    do {
      Map<String, String> archive =
          DiagnosticExportChecks.unzip(DiagnosticExport.capture(isolated));
      List<JSONObject> rows = genericRows(archive, "previous.jsonl");
      rows.addAll(genericRows(archive, "events.jsonl"));
      if (findEvent(rows, "preparation.stop", first) != null
          && findEvent(rows, "preparation.exit", first) != null
          && findEvent(rows, "preparation.stop", second) != null
          && findEvent(rows, "preparation.exit", second) != null) return;
      SystemClock.sleep(10);
    } while (SystemClock.elapsedRealtime() < deadline);
    throw new AssertionError("fixture stop and exit rows missing before rotation");
  }

  private static List<JSONObject> genericRows(Map<String, String> archive, String name)
      throws Exception {
    List<JSONObject> rows = new ArrayList<>();
    for (String line : archive.getOrDefault(name, "").split("\n")) {
      if (!line.isEmpty()) rows.add(new JSONObject(line));
    }
    return rows;
  }

  private static JSONObject findEvent(List<JSONObject> rows, String event, long request)
      throws Exception {
    for (JSONObject row : rows) {
      if (event.equals(row.getString("event")) && request == row.getLong("request")) return row;
    }
    return null;
  }

  private static void checkCorruptInput(Context isolated, Path file) throws Exception {
    String original = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    JSONObject raw = new JSONObject(original);
    JSONObject stopped = raw.getJSONObject("stopped");
    JSONObject accepted = stopped.getJSONObject("accepted");
    String rawSession = accepted.getString("session");
    accepted.put("photo", PRIVATE);
    stopped.getJSONObject("stop").put("file_uri", PRIVATE);
    stopped
        .getJSONObject("exit")
        .put("request", stopped.getJSONObject("exit").getLong("request") + 1);
    raw.put("arbitrary", PRIVATE);
    Files.write(file, raw.toString().getBytes(StandardCharsets.UTF_8));
    String text =
        DiagnosticExportChecks.unzip(DiagnosticExport.capture(isolated))
            .get(PreparationRetention.FILE);
    require(
        !text.contains(PRIVATE) && !text.contains(rawSession),
        "retained ZIP exposed private fields");
    JSONObject safe = new JSONObject(text).getJSONObject("stopped");
    require(
        !safe.has("exit") && safe.getString("exit_state").equals("unknown"),
        "invalid exit attributed");

    JSONObject pristine = new JSONObject(original);
    JSONObject pristineStop = pristine.getJSONObject("stopped");
    JSONObject badExit = pristineStop.getJSONObject("exit");
    badExit.put("stage", "QUEUED").put("worker_started_ns", 0);
    safe = exportRetained(isolated, file, pristine);
    JSONObject queuedExit = safe.getJSONObject("stopped");
    require(
        queuedExit.has("observation")
            && queuedExit.has("stop")
            && !queuedExit.has("exit")
            && "unknown".equals(queuedExit.getString("exit_state")),
        "queued exit accepted or removed valid stopped rows");

    pristine = new JSONObject(original);
    pristineStop = pristine.getJSONObject("stopped");
    JSONObject stop = pristineStop.getJSONObject("stop");
    long queued = stop.getLong("queued_ns");
    // Preserve a legitimate queued stop and all other fields while corrupting the exit anchor.
    stop.put("stage", "QUEUED").put("worker_started_ns", 0);
    badExit = pristineStop.getJSONObject("exit");
    long started = badExit.getLong("worker_started_ns");
    long different = started > queued ? queued : started + 1;
    require(different <= badExit.getLong("ns"), "fixture lacks distinct anchor");
    badExit.put("worker_started_ns", different);
    safe = exportRetained(isolated, file, pristine);
    JSONObject ambiguous = safe.getJSONObject("stopped");
    require(
        !ambiguous.has("observation")
            && !ambiguous.has("exit")
            && ambiguous.getJSONObject("stop").getLong("worker_started_ns") == 0
            && "unknown".equals(ambiguous.getString("exit_state"))
            && safe.has("latest"),
        "conflicting worker anchors accepted or independent rows removed");

    pristine = new JSONObject(original);
    badExit = pristine.getJSONObject("stopped").getJSONObject("exit");
    badExit.put("worker_started_ns", different);
    safe = exportRetained(isolated, file, pristine);
    require(!safe.has("stopped") && safe.has("latest"), "conflicting positive stop retained");

    checkNumericBounds(isolated, file, original);

    for (byte[] invalid :
        new byte[][] {
          new byte[PreparationRetention.LIMIT + 1], "{bad".getBytes(StandardCharsets.UTF_8)
        }) {
      Files.write(file, invalid);
      Map<String, String> output = DiagnosticExportChecks.unzip(DiagnosticExport.capture(isolated));
      require(
          !output.containsKey(PreparationRetention.FILE) && output.containsKey("events.jsonl"),
          "invalid retained file affected ZIP");
    }
    Path target =
        Files.write(
            file.resolveSibling("fixture-target"), raw.toString().getBytes(StandardCharsets.UTF_8));
    Files.delete(file);
    Files.createSymbolicLink(file, target);
    Map<String, String> output = DiagnosticExportChecks.unzip(DiagnosticExport.capture(isolated));
    require(
        !output.containsKey(PreparationRetention.FILE) && output.containsKey("events.jsonl"),
        "retained export followed symlink");
    Files.delete(file);
  }

  private static void checkNumericBounds(Context isolated, Path file, String original)
      throws Exception {
    JSONObject snapshot = new JSONObject(original);
    JSONObject stopped = snapshot.getJSONObject("stopped");
    JSONObject stop = stopped.getJSONObject("stop");
    JSONObject exit = stopped.getJSONObject("exit");
    String validExit = exit.toString();
    long started = exit.getLong("worker_started_ns");
    long elapsed = exit.getLong("ns") - started;
    long hugeElapsed = Long.MAX_VALUE - started;
    require(elapsed > 0 && hugeElapsed > Long.MAX_VALUE / 2, "fixture lacks timer bounds");

    JSONObject[] invalidExits = {
      new JSONObject(validExit).put("prune_checked", (long) Integer.MAX_VALUE + 1),
      new JSONObject(validExit).put("preview_ns", elapsed + 1),
      new JSONObject(validExit).put("preview_ns", elapsed).put("placeholder_ns", 1),
      new JSONObject(validExit)
          .put("ns", Long.MAX_VALUE)
          .put("preview_ns", hugeElapsed)
          .put("placeholder_ns", hugeElapsed)
    };
    for (JSONObject invalid : invalidExits) {
      stopped.put("exit", invalid);
      JSONObject safe = exportRetained(isolated, file, snapshot).getJSONObject("stopped");
      require(
          "unknown".equals(safe.getString("exit_state"))
              && !safe.has("exit")
              && safe.getJSONObject("stop").getLong("seq") == stop.getLong("seq")
              && safe.getJSONObject("stop").getInt("stop_reason") == stop.getInt("stop_reason"),
          "invalid metrics were accepted or erased the valid stop");
    }

    for (long preview : new long[] {0, elapsed / 2, elapsed}) {
      long placeholder = elapsed - preview;
      exit.put("prune_checked", Integer.MAX_VALUE)
          .put("preview_ns", preview)
          .put("placeholder_ns", placeholder);
      stopped.put("exit", exit);
      JSONObject safe = exportRetained(isolated, file, snapshot).getJSONObject("stopped");
      JSONObject valid = safe.getJSONObject("exit");
      require(
          "observed".equals(safe.getString("exit_state"))
              && valid.getInt("prune_checked") == Integer.MAX_VALUE
              && valid.getLong("preview_ns") == preview
              && valid.getLong("placeholder_ns") == placeholder,
          "exact metric bounds rejected");
    }
  }

  private static JSONObject exportRetained(Context isolated, Path file, JSONObject raw)
      throws Exception {
    Files.write(file, raw.toString().getBytes(StandardCharsets.UTF_8));
    return new JSONObject(
        DiagnosticExportChecks.unzip(DiagnosticExport.capture(isolated))
            .get(PreparationRetention.FILE));
  }

  private static void checkDuplicateRoleCorruption(Context isolated, Path file) throws Exception {
    String original = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    JSONObject pristine = new JSONObject(original);
    JSONObject latest = pristine.getJSONObject("latest");
    JSONObject stopped = pristine.getJSONObject("stopped");
    long exitSeq = latest.getJSONObject("exit").getLong("seq");
    require(
        request(latest) == request(stopped)
            && stopped.getJSONObject("exit").getLong("seq") == exitSeq,
        "duplicate role fixture does not share the exit");

    for (boolean missing : new boolean[] {true, false}) {
      JSONObject damaged = new JSONObject(original);
      JSONObject damagedStop = damaged.getJSONObject("stopped");
      if (missing) damagedStop.remove("exit");
      else damagedStop.getJSONObject("exit").put("stage", "QUEUED");
      JSONObject exported = exportRetained(isolated, file, damaged);
      JSONObject keptLatest = exported.getJSONObject("latest");
      JSONObject keptStopped = exported.getJSONObject("stopped");
      require(
          "observed".equals(keptLatest.getString("exit_state"))
              && keptLatest.getJSONObject("exit").getLong("seq") == exitSeq
              && "unknown".equals(keptStopped.getString("exit_state"))
              && !keptStopped.has("exit")
              && keptStopped.getJSONObject("stop").getInt("stop_reason") == -1
              && keptLatest.getJSONObject("accepted").getInt("session")
                  == keptStopped.getJSONObject("accepted").getInt("session"),
          "damaged stopped copy removed independently valid latest exit");
    }

    // Both copies can be locally consistent and still disagree on this attempt's start.
    JSONObject observation = stopped.getJSONObject("observation");
    long queued = observation.getLong("queued_ns");
    long started = observation.getLong("worker_started_ns");
    long conflictingStart = started > queued ? queued : started + 1;
    require(conflictingStart <= observation.getLong("ns"), "fixture lacks distinct anchor");
    observation.put("worker_started_ns", conflictingStart);
    stopped.getJSONObject("exit").put("worker_started_ns", conflictingStart);
    JSONObject exported = exportRetained(isolated, file, pristine);
    for (String role : new String[] {"latest", "stopped"}) {
      JSONObject attempt = exported.getJSONObject(role);
      require(
          attempt.has("accepted")
              && attempt.getJSONObject("stop").getLong("worker_started_ns") == 0
              && !attempt.has("observation")
              && !attempt.has("exit")
              && "unknown".equals(attempt.getString("exit_state")),
          "two copies attributed conflicting positive starts");
    }
  }

  private static void checkQueueSaturation(Context isolated) throws Exception {
    require(DiagnosticLog.startRecording(isolated), "start queue saturation writer");
    var recorder = DiagnosticLog.currentRecorder();
    PreparationTrace baseline = new PreparationTrace();
    JSONObject initial = await(isolated, "latest", baseline.request, "unknown");
    long dropped = initial.getJSONObject("latest").getJSONObject("accepted").getLong("dropped");

    PreparationTrace saturated;
    synchronized (DiagnosticLog.FILES) {
      // The writer can take at most one row before it waits on this lock. Fill the generic queue
      // before creating the new attempt and terminal rows.
      for (int i = 0; i < 2_100; i++) {
        DiagnosticLog.event("video.prepared", MARKER, "elapsed_ms", 3);
      }
      saturated = new PreparationTrace();
      saturated.stop(saturated.stage, -1);
      saturated.phase(PreparationTrace.Stage.WORKER_SETUP);
      saturated.phase(PreparationTrace.Stage.FINISH);
      saturated.exit();
    }
    require(DiagnosticLog.stopRecording(isolated, recorder), "drain saturated recorder");
    Map<String, String> output = DiagnosticExportChecks.unzip(DiagnosticExport.capture(isolated));
    JSONObject retained = new JSONObject(output.get(PreparationRetention.FILE));
    JSONObject latest = retained.getJSONObject("latest");
    JSONObject stopped = retained.getJSONObject("stopped");
    JSONObject stop = stopped.getJSONObject("stop");
    JSONObject exit = stopped.getJSONObject("exit");
    require(
        request(latest) == saturated.request && request(stopped) == saturated.request,
        "enqueue saturation lost the new attempt");
    require(
        stop.getLong("dropped") > dropped && exit.getLong("dropped") > stop.getLong("dropped"),
        "generic queue did not drop terminal rows");
    require(
        "QUEUED".equals(stop.getString("stage"))
            && stop.getLong("worker_started_ns") == 0
            && "observed".equals(stopped.getString("exit_state"))
            && exit.getLong("worker_started_ns") > 0,
        "queued stop and later worker exit not retained");
    for (String name : new String[] {"previous.jsonl", "events.jsonl"}) {
      for (String line : output.getOrDefault(name, "").split("\n")) {
        if (!line.isEmpty())
          require(
              new JSONObject(line).getLong("request") != saturated.request,
              "queue saturation did not exclude the ordinary attempt rows");
      }
    }
  }

  private static void checkWriterFailure(Context isolated, Path folder) throws Exception {
    Path blocked = Files.createDirectory(folder.resolve(PreparationRetention.FILE + ".tmp"));
    Path child = Files.write(blocked.resolve("fixture"), PRIVATE.getBytes(StandardCharsets.UTF_8));
    require(DiagnosticLog.startRecording(isolated), "start writer with blocked retained path");
    var active = DiagnosticLog.currentRecorder();
    new PreparationTrace();
    DiagnosticLog.event("video.prepared", MARKER, "elapsed_ms", 2);
    require(
        DiagnosticLog.stopRecording(isolated, active), "retained failure stopped regular writer");
    Map<String, String> output = DiagnosticExportChecks.unzip(DiagnosticExport.capture(isolated));
    require(
        !output.containsKey(PreparationRetention.FILE)
            && output.get("events.jsonl").contains("\"elapsed_ms\":2"),
        "generic write lost to retained write failure");
    Files.delete(child);
    Files.delete(blocked);
  }

  private static JSONObject await(Context context, String role, long request, String exitState)
      throws Exception {
    long deadline = SystemClock.elapsedRealtime() + 5000;
    do {
      String source =
          DiagnosticExportChecks.unzip(DiagnosticExport.capture(context))
              .get(PreparationRetention.FILE);
      if (source != null) {
        JSONObject snapshot = new JSONObject(source);
        JSONObject attempt = snapshot.optJSONObject(role);
        if (attempt != null
            && request(attempt) == request
            && exitState.equals(attempt.getString("exit_state"))) {
          return snapshot;
        }
      }
      SystemClock.sleep(10);
    } while (SystemClock.elapsedRealtime() < deadline);
    throw new AssertionError("retained " + role + " did not reach " + exitState);
  }

  private static long request(JSONObject attempt) throws Exception {
    return attempt.getJSONObject("accepted").getLong("request");
  }

  private static void require(boolean success, String failure) {
    if (!success) throw new AssertionError(failure);
  }
}
