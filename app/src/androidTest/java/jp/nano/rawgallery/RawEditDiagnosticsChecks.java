package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.widget.TextView;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;

/** Exercises the real RAW editor and diagnostic ZIP on a disposable non-debuggable target. */
final class RawEditDiagnosticsChecks implements AutoCloseable {
  private static final String PRIVATE_VALUE = "synthetic-name-uri-prompt-should-not-export";
  private static final Set<String> BASE_FIELDS = Set.of("event", "session", "seq", "ns", "request");
  private final Instrumentation test;
  private final Context target;
  private final Context isolated;
  private final Path folder;
  private final String preference;
  private final Path raw;
  private final Uri good;
  private final Uri invalid = Uri.parse("content://jp.nano.rawgallery.share/" + PRIVATE_VALUE);
  private DiagnosticLog.Recorder recorder;

  static String run(Instrumentation test, boolean disposable) throws Exception {
    Context target = test.getTargetContext();
    require(disposable && "ranchu".equals(Build.HARDWARE), "disposable AVD required");
    require(
        (target.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0,
        "non-debuggable target required");
    require(
        DiagnosticLog.currentRecorder() == null
            && !target.getSharedPreferences("diagnostics", Context.MODE_PRIVATE).contains("record"),
        "fresh release diagnostic settings required");
    try (var fixture = new RawEditDiagnosticsChecks(test, target)) {
      fixture.verify();
    }
    return "PASS RAW editor diagnostics: release defaults, disabled files and IDs, preview,"
        + " fixed failure, cancellation, recorder replacement, ZIP privacy";
  }

  private RawEditDiagnosticsChecks(Instrumentation test, Context target) throws Exception {
    this.test = test;
    this.target = target;
    byte[] input = PairedRawEditorChecks.source(test);
    String name = UUID.randomUUID().toString();
    preference = "raw_diagnostics_" + name;
    Path shares = Files.createDirectories(target.getCacheDir().toPath().resolve("shares"));
    raw = shares.resolve(name + ".dng");
    good = Uri.parse("content://jp.nano.rawgallery.share/" + raw.getFileName());
    folder = Files.createTempDirectory(target.getCacheDir().toPath(), "raw-diagnostic-");
    isolated =
        new ContextWrapper(target) {
          @Override
          public File getFilesDir() {
            return folder.toFile();
          }

          @Override
          public SharedPreferences getSharedPreferences(String name, int mode) {
            require("diagnostics".equals(name), "unexpected preference access");
            return super.getSharedPreferences(preference, mode);
          }
        };
    try {
      Files.write(raw, input);
    } catch (Exception failure) {
      Files.deleteIfExists(raw);
      Files.deleteIfExists(folder);
      throw failure;
    }
  }

  private void verify() throws Exception {
    Path diagnosticFolder = target.getFilesDir().toPath().resolve("diagnostics");
    exercise(good, true);
    exercise(invalid, false);
    Map<String, String> baseline = DiagnosticExportChecks.unzip(DiagnosticExport.capture(target));
    require(
        DiagnosticLog.currentRecorder() == null,
        "disabled RAW loads started the detailed recorder");
    for (String name : List.of("events.jsonl", "previous.jsonl")) {
      require(
          !baseline.containsKey(name)
              && Files.notExists(diagnosticFolder.resolve(name), LinkOption.NOFOLLOW_LINKS),
          "disabled RAW loads wrote detailed events");
    }
    var operations =
        new JSONObject(baseline.get("recent-operations.json")).getJSONArray("current_process");
    var outcomes = new java.util.HashSet<String>();
    for (int i = 0; i < operations.length(); i++) {
      JSONObject row = operations.getJSONObject(i);
      if (row.getString("phase").equals("RAW_LOAD")) outcomes.add(row.getString("result"));
    }
    require(
        outcomes.containsAll(Set.of("STARTED", "SUCCEEDED", "IO")),
        "baseline RAW outcomes missing");
    for (String value : baseline.values())
      require(
          !value.contains(PRIVATE_VALUE) && !value.contains(raw.getFileName().toString()),
          "baseline RAW output contains a private value");

    verifyDisabledHook();

    try (var gate = new LoadGate();
        var inFlight = launch(good)) {
      start();
      gate.release();
      inFlight.await(true);
    }
    stop();
    start();
    exercise(good, true);
    exercise(invalid, false);
    try (var gate = new LoadGate();
        var cancelled = launch(good)) {
      // Resource close stops the Activity while the accepted load is still queued.
    }
    try (var gate = new LoadGate();
        var inFlight = launch(good)) {
      var old = recorder;
      stop();
      start();
      require(recorder != old, "recorder did not change");
      gate.release();
      inFlight.await(true);
    }
    stop();

    Map<String, String> zip = DiagnosticExportChecks.unzip(DiagnosticExport.capture(isolated));
    String events = zip.getOrDefault("events.jsonl", "");
    String stored =
        new String(
            Files.readAllBytes(folder.resolve("diagnostics/events.jsonl")), StandardCharsets.UTF_8);
    require(
        !events.contains(PRIVATE_VALUE)
            && !events.contains(raw.getFileName().toString())
            && !stored.contains(PRIVATE_VALUE)
            && !stored.contains(raw.getFileName().toString()),
        "private RAW URI or file name reached diagnostics");
    var rows = rows(events);
    require(rows.size() == 7, "unexpected count of accepted loads or outcomes");
    pair(rows, 0, RawEditLoadTrace.Outcome.PREVIEW_APPLIED);
    pair(rows, 2, RawEditLoadTrace.Outcome.IO);
    pair(rows, 4, RawEditLoadTrace.Outcome.CANCELLED);
    require(
        rows.get(6).getString("event").equals(RawEditLoadTrace.START),
        "retired recorder's load recorded an outcome");
    long previous = 0;
    for (JSONObject row : rows) {
      boolean terminal = row.getString("event").equals(RawEditLoadTrace.END);
      require(
          row.length() == BASE_FIELDS.size() + (terminal ? 1 : 0)
              && BASE_FIELDS.stream().allMatch(row::has)
              && row.getLong("seq") > previous,
          "unexpected RAW ZIP field or sequence");
      previous = row.getLong("seq");
    }
    verifySanitizer(rows(stored).get(1));
  }

  private void verifyDisabledHook() throws Exception {
    var field = DiagnosticLog.class.getDeclaredField("IDS");
    field.setAccessible(true);
    var ids = (AtomicLong) field.get(null);
    var host = (RawEditLoadTrace.Host) target.getApplicationContext();
    // Measure only the hook before launching an Activity, whose other operations can assign IDs.
    PairedRawEditorChecks.onMain(
        test::runOnMainSync,
        () -> {
          require(DiagnosticLog.currentRecorder() == null, "recorder active during disabled check");
          long before = ids.get();
          RawEditLoadTrace trace = host.beginRawEditLoad();
          require(
              trace != null && trace == host.beginRawEditLoad() && ids.get() == before,
              "disabled RAW hook allocated a per-load trace or ID");
        });
  }

  private static void pair(List<JSONObject> rows, int at, RawEditLoadTrace.Outcome outcome)
      throws Exception {
    JSONObject start = rows.get(at);
    JSONObject end = rows.get(at + 1);
    require(
        start.getString("event").equals(RawEditLoadTrace.START)
            && end.getString("event").equals(RawEditLoadTrace.END)
            && end.getLong("request") == start.getLong("request")
            && end.getLong("ns") >= start.getLong("ns")
            && end.getString("outcome").equals(outcome.name()),
        "RAW load boundaries did not match " + outcome);
  }

  private static void verifySanitizer(JSONObject realEnd) throws Exception {
    var extra = new JSONObject(realEnd.toString()).put("path", PRIVATE_VALUE).put("width", 123);
    var badOutcome = new JSONObject(realEnd.toString()).put("outcome", PRIVATE_VALUE);
    byte[] seed = (extra + "\n" + badOutcome + "\n").getBytes(StandardCharsets.UTF_8);
    String events =
        DiagnosticExportChecks.unzip(DiagnosticExport.archive(Map.of("events.jsonl", seed)))
            .getOrDefault("events.jsonl", "");
    var rows = rows(events);
    require(
        rows.size() == 1
            && rows.get(0).length() == BASE_FIELDS.size() + 1
            && !events.contains(PRIVATE_VALUE)
            && !rows.get(0).has("width"),
        "RAW ZIP accepted a private field or unsupported outcome");
  }

  private static List<JSONObject> rows(String events) throws Exception {
    var rows = new ArrayList<JSONObject>();
    for (String line : events.split("\n")) {
      if (line.isEmpty()) continue;
      JSONObject row = new JSONObject(line);
      String key = row.getString("event");
      if (key.equals(RawEditLoadTrace.START) || key.equals(RawEditLoadTrace.END)) rows.add(row);
    }
    return rows;
  }

  private void start() {
    require(DiagnosticLog.currentRecorder() == null, "another recorder is active");
    require(DiagnosticLog.startRecording(isolated), "could not start RAW fixture recorder");
    recorder = DiagnosticLog.currentRecorder();
    require(recorder != null, "RAW fixture recorder missing");
  }

  private void stop() {
    if (recorder == null) return;
    require(
        DiagnosticLog.stopRecording(isolated, recorder), "could not drain RAW fixture recorder");
    recorder = null;
    require(DiagnosticLog.currentRecorder() == null, "unexpected recorder after stop");
  }

  private void exercise(Uri input, boolean success) throws Exception {
    try (var editor = launch(input)) {
      editor.await(success);
    }
  }

  private Editor launch(Uri input) {
    return new Editor(
        (RawEditActivity)
            test.startActivitySync(
                new Intent(target, RawEditActivity.class)
                    .setData(input)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
  }

  private final class Editor implements AutoCloseable {
    private final RawEditActivity activity;

    Editor(RawEditActivity activity) {
      this.activity = activity;
    }

    void await(boolean success) throws Exception {
      DiagnosticChecks.waitFor(
          test,
          () -> {
            TextView status = (TextView) field(activity, "status");
            if (!success) return status.getText().toString().startsWith("読み込めませんでした");
            Object view = field(activity, "image");
            Bitmap frame = (Bitmap) field(view, "image");
            return status.getText().length() == 0 && frame != null && !frame.isRecycled();
          });
    }

    @Override
    public void close() throws Exception {
      test.runOnMainSync(activity::finish);
      DiagnosticChecks.waitFor(test, activity::isDestroyed);
    }
  }

  /** Keeps a real accepted load queued until the fixture stops the Activity or recorder. */
  private static final class LoadGate implements AutoCloseable {
    private final CountDownLatch proceed = new CountDownLatch(1);
    private final Future<?> blocker =
        RawEditFullSession.initial(
            () -> {
              try {
                require(proceed.await(20, TimeUnit.SECONDS), "RAW fixture queue timeout");
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("RAW fixture queue interrupted", interrupted);
              }
            });

    void release() {
      proceed.countDown();
    }

    @Override
    public void close() throws Exception {
      release();
      blocker.get(5, TimeUnit.SECONDS);
    }
  }

  private static Object field(Object owner, String name) {
    try {
      var member = owner.getClass().getDeclaredField(name);
      member.setAccessible(true);
      return member.get(owner);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError("RAW editor state unavailable", error);
    }
  }

  private static void require(boolean condition, String detail) {
    if (!condition) throw new AssertionError(detail);
  }

  @Override
  public void close() throws Exception {
    stop();
    target.deleteSharedPreferences(preference);
    Files.deleteIfExists(raw);
    try (var contents = Files.walk(folder)) {
      var ordered = contents.sorted(Comparator.reverseOrder()).iterator();
      while (ordered.hasNext()) Files.delete(ordered.next());
    }
  }
}
