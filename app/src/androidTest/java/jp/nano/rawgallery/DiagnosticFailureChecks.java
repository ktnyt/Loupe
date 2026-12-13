package jp.nano.rawgallery;

import android.app.Activity;
import android.app.ApplicationExitInfo;
import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import com.google.protobuf.CodedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import jp.nano.rawgallery.camera.ImportLog;
import jp.nano.rawgallery.camera.MountedCameraCard;
import jp.nano.rawgallery.camera.SdSourceRegistrations;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Synthetic crashes, credentials and provider concurrency. Never starts an import or network call.
 */
final class DiagnosticFailureChecks {
  private static final String SENTINEL = "content://example/synthetic-private-photo.jpg";
  private static final String BUSY = "確認処理が混み合っています。少し待ってからやり直してください。";
  private static final String IMPORT_NOT_STARTED = "確認処理が混み合っています。取り込みは始まっていません。少し待ってからやり直してください。";

  private static final String SD_REGISTRATION_NOT_SAVED =
      "混雑のため登録できませんでした。少し待って、SDカード取り込み設定からフォルダを選び直してください。";

  static String run(Instrumentation test) throws Exception {
    Context context = test.getTargetContext();
    processExitHistory(context);
    sanitizedExitTraces();
    long fixture = SystemClock.elapsedRealtimeNanos();
    try (FixtureRecording recording = new FixtureRecording(context)) {
      require(
          DiagnosticLog.startRecording(context), "start diagnostic recording in the test process");
      DiagnosticLog.event("fixture.diagnostics_begin", 0, "fixture", fixture);
      crashAndPrivacy(context, fixture);
      crashBounds(context);
      wrappedCrash(context);
      crashSummaryBudget();
      partialCrashSummaries(context);
      unsupportedPrimaryCrash(context);
      simultaneousCrashes(context);
      credentialConcurrency(context);
      sourceConcurrency(test);
      recording.drain();
      checkPrivacy(context, fixture);
    }
    return "PASS bounded crash and OS exit summaries, simultaneous delegation and storage error,"
        + " log privacy, generated image without a path, Nano Banana preferences and"
        + " credential messages, SD registration and SD/Wi-Fi source rejection and retry";
  }

  private static void sanitizedExitTraces() throws Exception {
    byte[] anr =
        ("----- pid 991 at 2026-12-13 00:00:00 -----\n"
                + "Cmd line: "
                + SENTINEL
                + "\n"
                + "\"main\" prio=5 tid=1 Waiting\n"
                + "  at android.app.Activity.onCreate(Activity.java:47)\n"
                + "  at jp.nano.rawgallery.DiagnosticFailureChecks.sanitizedExitTraces("
                + SENTINEL
                + ")\n"
                + "\"custom worker \u2603\" prio=5 tid=2 Waiting\n"
                + "  at java.lang.String.length(String.java:48)\n")
            .getBytes(StandardCharsets.UTF_8);
    var javaFrames = DiagnosticExitTrace.anrFrames(anr, 991);
    require(
        javaFrames.length() == 1
            && javaFrames.getJSONObject(0).getInt("line") == 47
            && !javaFrames.toString().contains(SENTINEL)
            && DiagnosticExitTrace.anrFrames(anr, 992).length() == 0,
        "ANR output carries only verified Java locations from the expected process main thread");

    byte[] nativeFrame =
        proto(
            output -> {
              output.writeUInt64(1, 4096);
              output.writeUInt64(2, 0x5eeeeeeeeL);
              output.writeString(
                  6, "/data/app/synthetic-private/base.apk!/lib/arm64-v8a/libloupe_raw.so");
              output.writeString(8, "abcd0123456789ff");
            });
    byte[] thread = proto(output -> output.writeByteArray(4, nativeFrame));
    byte[] entry =
        proto(
            output -> {
              output.writeUInt32(1, 999);
              output.writeByteArray(2, thread);
            });
    byte[] tombstone =
        proto(
            output -> {
              output.writeUInt32(5, 991);
              output.writeUInt32(6, 999);
              output.writeString(14, SENTINEL);
              output.writeByteArray(16, entry);
            });
    var nativeFrames = DiagnosticExitTrace.nativeFrames(tombstone, 991);
    JSONObject frame = nativeFrames.getJSONObject(0);
    require(
        nativeFrames.length() == 1
            && frame.length() == 3
            && frame.getString("library").equals("libloupe_raw.so")
            && frame.getLong("relative_pc") == 4096
            && frame.getString("build_id").equals("abcd0123456789ff")
            && DiagnosticExitTrace.nativeFrames(tombstone, 992).length() == 0,
        "native output carries only a fixed library name, relative PC and ELF build ID");
  }

  private interface ProtoWriter {
    void write(CodedOutputStream output) throws IOException;
  }

  private static byte[] proto(ProtoWriter writer) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    CodedOutputStream output = CodedOutputStream.newInstance(bytes);
    writer.write(output);
    output.flush();
    return bytes.toByteArray();
  }

  private static void processExitHistory(Context context) throws Exception {
    final long timestamp = 1_789_000_000_000L;
    require(
        "unavailable".equals(DiagnosticProcessExit.report(null, timestamp).getString("status"))
            && "no_history"
                .equals(DiagnosticProcessExit.report(List.of(), timestamp).getString("status")),
        "missing OS service and empty history are distinct");
    DiagnosticBuild oldBuild = new DiagnosticBuild(123, 30, 3);
    JSONObject nativeCrash =
        DiagnosticProcessExit.row(
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            timestamp,
            0,
            100,
            1234,
            4567,
            DiagnosticProcessExit.encodeBuild(oldBuild));
    require(
        nativeCrash.getString("reason").equals("native_crash")
            && nativeCrash.getInt("version_code") == 123
            && nativeCrash.getInt("sdk_int") == 30
            && nativeCrash.getString("preferred_abi").equals("arm64-v8a")
            && nativeCrash.getLong("timestamp_ms") == timestamp
            && nativeCrash.getLong("last_sampled_pss_kb") == 1234
            && nativeCrash.getLong("last_sampled_rss_kb") == 4567,
        "historical build and supported platform fields stay associated with their exit");
    JSONObject legacyAnr =
        DiagnosticProcessExit.row(ApplicationExitInfo.REASON_ANR, timestamp, 0, 0, 0, 0, null);
    JSONObject lowMemory =
        DiagnosticProcessExit.row(
            ApplicationExitInfo.REASON_LOW_MEMORY,
            timestamp,
            0,
            0,
            0,
            0,
            SENTINEL.getBytes(StandardCharsets.UTF_8));
    require(
        legacyAnr.getString("reason").equals("anr")
            && lowMemory.getString("reason").equals("low_memory")
            && legacyAnr.length() == 3
            && lowMemory.length() == 3,
        "historical records without recognized build data omit version and private metadata");

    JSONObject fixture =
        new JSONObject()
            .put("version_code", 123)
            .put("exception", "java.lang.IllegalStateException")
            .put("sdk_int", 30)
            .put("timestamp_ms", timestamp)
            .put("thread", "main")
            .put("preferred_abi", SENTINEL)
            .put("last_activity", SENTINEL);
    String crashFile = "last-crash.json";
    var archive =
        DiagnosticExportChecks.unzip(
            DiagnosticExport.archive(
                Map.of(
                    crashFile,
                    fixture.toString().getBytes(StandardCharsets.UTF_8),
                    DiagnosticProcessExit.FILE,
                    SENTINEL.getBytes(StandardCharsets.UTF_8))));
    JSONObject crash = new JSONObject(archive.get(crashFile));
    require(
        archive.keySet().equals(Set.of(crashFile))
            && crash.getInt("version_code") == 123
            && crash.getLong("timestamp_ms") == timestamp
            && crash.getInt("sdk_int") == 30
            && crash.getString("thread").equals("main")
            && !crash.has("last_activity")
            && !crash.has("preferred_abi"),
        "archive revalidates crash metadata and discards a file impersonating OS exit history");

    File isolated =
        Files.createTempDirectory(context.getCacheDir().toPath(), "process-exits").toFile();
    try {
      Context filesMissing =
          new ContextWrapper(context) {
            @Override
            public File getFilesDir() {
              return isolated;
            }
          };
      var files = DiagnosticExportChecks.unzip(DiagnosticExport.capture(filesMissing));
      require(
          files.containsKey(DiagnosticProcessExit.FILE), "OS data without diagnostic directory");
      require(
          !files.containsKey("events.jsonl") && !files.containsKey("last-crash.json"),
          "no other diagnostic files in the fixture");
      String report = files.get(DiagnosticProcessExit.FILE);
      JSONObject exits = new JSONObject(report);
      require(
          Set.of("available", "no_history", "unavailable").contains(exits.getString("status"))
              && exits.getJSONArray("records").length() <= DiagnosticProcessExit.MAX_RECORDS
              && exits.getLong("captured_at_ms") > 0
              && !report.contains("description")
              && !report.contains("process_name")
              && !new File(isolated, "diagnostics").exists(),
          "OS-only export is bounded and does not write diagnostic storage");
    } finally {
      Files.deleteIfExists(isolated.toPath());
    }
  }

  private static final class FixtureRecording implements AutoCloseable {
    private final Context context;
    private final SharedPreferences settings;
    private final boolean settingExisted;
    private final boolean settingEnabled;
    private final boolean wasRecording;

    FixtureRecording(Context context) {
      this.context = context;
      settings = context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE);
      settingExisted = settings.contains("record");
      settingEnabled = settings.getBoolean("record", false);
      wasRecording = DiagnosticLog.currentRecorder() != null;
    }

    void drain() {
      var recorder = DiagnosticLog.currentRecorder();
      require(
          recorder != null && DiagnosticLog.stopRecording(context, recorder),
          "drain the diagnostic recorder before checking its files");
    }

    @Override
    public void close() {
      try {
        var recorder = DiagnosticLog.currentRecorder();
        if (wasRecording && recorder == null) {
          require(DiagnosticLog.startRecording(context), "restore the running recorder");
        } else if (!wasRecording && recorder != null) {
          require(DiagnosticLog.stopRecording(context, recorder), "stop the fixture recorder");
        }
      } finally {
        SharedPreferences.Editor restore = settings.edit();
        if (settingExisted) restore.putBoolean("record", settingEnabled);
        else restore.remove("record");
        require(restore.commit(), "restore the original diagnostic setting");
      }
    }
  }

  private static void crashAndPrivacy(Context context, long fixture) throws Exception {
    require(
        Thread.getDefaultUncaughtExceptionHandler() instanceof DiagnosticCrashHandler,
        "crash handler installed");
    File directory =
        Files.createTempDirectory(context.getCacheDir().toPath(), "crash-summary").toFile();
    File file = new File(directory, "last-crash.json");
    File unavailable = new File(directory, "unavailable");
    require(unavailable.createNewFile(), "storage error fixture");
    Throwable cause = new IOException("private cause " + SENTINEL);
    Throwable failure = new IllegalStateException("private failure " + SENTINEL, cause);
    cause.initCause(failure);
    StackTraceElement[] stack = new StackTraceElement[20];
    Arrays.fill(
        stack, new StackTraceElement("java.lang.String", "length", "private-photo.jpg", 15));
    stack[0] = new StackTraceElement("android.app.Activity", "onCreate", SENTINEL, 42);
    stack[12] = new StackTraceElement(DiagnosticCrashHandler.class.getName(), "save", SENTINEL, 17);
    stack[16] =
        new StackTraceElement(
            DiagnosticCrashHandler.class.getName(), "uncaughtException", SENTINEL, 23);
    failure.setStackTrace(stack);
    Thread thread = Thread.currentThread();
    AtomicInteger delegates = new AtomicInteger();
    Thread.UncaughtExceptionHandler previous =
        (originalThread, error) -> {
          require(originalThread == thread && error == failure, "original arguments delegated");
          delegates.incrementAndGet();
        };
    try {
      new DiagnosticCrashHandler(directory, 777, previous).uncaughtException(thread, failure);
      new DiagnosticCrashHandler(unavailable, 888, previous).uncaughtException(thread, failure);
      require(delegates.get() == 2, "delegate even when note cannot be written");
      String content = read(file);
      JSONObject note = new JSONObject(content);
      JSONObject frame = note.getJSONObject("frame");
      var frames = note.getJSONArray("frames");
      JSONObject appFrame = note.getJSONObject("app_frame");
      var causes = note.getJSONArray("causes");
      require(
          note.getInt("version_code") == 777
              && note.getInt("sdk_int") == Build.VERSION.SDK_INT
              && note.getLong("timestamp_ms") > 0
              && note.getString("thread").equals("background")
              && note.getString("exception").equals(IllegalStateException.class.getName()),
          "summary metadata");
      require(
          frame.length() == 3
              && frame.getString("class").equals("android.app.Activity")
              && frame.getString("method").equals("onCreate")
              && frame.getInt("line") == 42
              && frames.length() == 8
              && frames.getJSONObject(0).toString().equals(frame.toString())
              && frames.getJSONObject(7).getString("class").equals("java.lang.String"),
          "legacy frame and eight top frames in order");
      require(
          appFrame.length() == 3
              && appFrame.getString("class").equals(DiagnosticCrashHandler.class.getName())
              && appFrame.getString("method").equals("save")
              && appFrame.getInt("line") == 17,
          "first app frame beyond the top eight frames");
      require(
          causes.length() == 1 && causes.getString(0).equals(IOException.class.getName()),
          "cause traversal stops at identity cycle");
      require(
          !content.contains(SENTINEL)
              && !content.contains("private-photo.jpg")
              && !content.contains("private cause")
              && !content.contains("private failure"),
          "no private crash detail");
    } finally {
      Files.deleteIfExists(file.toPath());
      Files.deleteIfExists(unavailable.toPath());
      Files.deleteIfExists(directory.toPath());
    }

    DiagnosticLog.exception("fixture.diagnostics", "failed", failure);
    ImportLog.INSTANCE.init(context);
    ImportLog.INSTANCE.w("ImportLogFixture", "fixture.import " + fixture, failure);
  }

  private static void crashBounds(Context context) throws Exception {
    File directory =
        Files.createTempDirectory(context.getCacheDir().toPath(), "bounded-crash").toFile();
    File file = new File(directory, "last-crash.json");
    Throwable cause = new Error("past cause limit");
    cause.setStackTrace(
        new StackTraceElement[] {
          new StackTraceElement(DiagnosticCrashHandler.class.getName(), "save", null, 65)
        });
    StackTraceElement[] nestedStack =
        new StackTraceElement[DiagnosticCrashHandler.MAX_SCANNED_CAUSE_FRAMES + 1];
    Arrays.fill(nestedStack, new StackTraceElement("android.app.Activity", "onCreate", null, 42));
    nestedStack[nestedStack.length - 1] =
        new StackTraceElement(DiagnosticCrashHandler.class.getName(), "save", null, 66);
    for (int index = 0; index < 16; index++) {
      cause = new IllegalArgumentException("private cause", cause);
      cause.setStackTrace(nestedStack);
    }
    Throwable failure = new IllegalStateException("private failure", cause);
    StackTraceElement[] stack =
        new StackTraceElement[DiagnosticCrashHandler.MAX_SCANNED_FRAMES + 1];
    Arrays.fill(stack, new StackTraceElement("android.app.Activity", "onCreate", null, 42));
    stack[stack.length - 1] =
        new StackTraceElement(DiagnosticCrashHandler.class.getName(), "save", null, 60);
    failure.setStackTrace(stack);
    try {
      new DiagnosticCrashHandler(directory, 777, null)
          .uncaughtException(Thread.currentThread(), failure);
      JSONObject note = new JSONObject(read(file));
      var causes = note.getJSONArray("causes");
      require(
          note.getJSONArray("frames").length() == 8 && !note.has("app_frame"),
          "primary and cause stack traversal stop before the frames past their scan limits");
      require(
          causes.length() == 8
              && causes.getString(7).equals(IllegalArgumentException.class.getName()),
          "cause traversal stops after eight entries");
    } finally {
      Files.deleteIfExists(file.toPath());
      Files.deleteIfExists(directory.toPath());
    }
  }

  private static void wrappedCrash(Context context) throws Exception {
    StorageDiagnostics.foreground(context);
    Throwable appFailure = new IllegalStateException(SENTINEL);
    appFailure.setStackTrace(
        new StackTraceElement[] {
          new StackTraceElement("jp.nano.rawgallery.HiddenFixture", "privateMethod", null, 18),
          new StackTraceElement(DiagnosticCrashHandler.class.getName(), "save", SENTINEL, 251)
        });
    Throwable intermediate = new IOException(SENTINEL, appFailure);
    intermediate.setStackTrace(new StackTraceElement[0]);
    Throwable wrapper = new RuntimeException(SENTINEL, intermediate);
    wrapper.setStackTrace(
        new StackTraceElement[] {
          new StackTraceElement("android.app.Activity", "onCreate", null, 7)
        });
    JSONObject raw = checkPartialCrash(context, wrapper);
    JSONObject storage = raw.getJSONObject("last_storage");
    require(storage.getString("phase").equals("foreground"), "last completed storage observation");
    storage.put("synthetic_device_identity", SENTINEL);
    String name = "last-crash.json";
    String exported =
        DiagnosticExportChecks.unzip(
                DiagnosticExport.archive(
                    Map.of(name, raw.toString().getBytes(StandardCharsets.UTF_8))))
            .get(name);
    JSONObject crash = new JSONObject(exported);
    require(
        crash.getJSONObject("frame").getInt("line") == 7
            && crash
                .getJSONArray("causes")
                .getString(1)
                .equals(IllegalStateException.class.getName())
            && crash
                .getJSONObject("app_frame")
                .getString("class")
                .equals(DiagnosticCrashHandler.class.getName())
            && crash.getJSONObject("app_frame").getInt("line") == 251
            && crash.getInt("app_frame_cause_depth") == 2
            && crash.getJSONObject("last_storage").has("usb_device_count")
            && !crash.getJSONObject("last_storage").has("synthetic_device_identity")
            && !exported.contains(SENTINEL)
            && !exported.contains("HiddenFixture"),
        "the verified application frame from a wrapped cause survives archive sanitation");
  }

  private static void crashSummaryBudget() throws Exception {
    // Upper-bound the size of even long verified code labels, independently of current symbols.
    String label = "X".repeat(DiagnosticCrashHandler.MAX_CODE_LABEL_LENGTH);
    JSONObject frame =
        new JSONObject().put("class", label).put("method", label).put("line", Integer.MIN_VALUE);
    JSONArray frames = new JSONArray();
    JSONArray causes = new JSONArray();
    for (int i = 0; i < DiagnosticCrashHandler.MAX_FRAMES; i++) frames.put(frame);
    for (int i = 0; i < DiagnosticCrashHandler.MAX_CAUSES; i++) causes.put(label);
    String phase =
        Arrays.stream(OperationBreadcrumbs.Phase.values())
            .map(Enum::name)
            .max(Comparator.comparingInt(String::length))
            .orElseThrow();
    String result =
        Arrays.stream(OperationBreadcrumbs.Result.values())
            .map(Enum::name)
            .max(Comparator.comparingInt(String::length))
            .orElseThrow();
    JSONArray operations = new JSONArray();
    for (int i = 0; i < OperationBreadcrumbs.MAX_ROWS; i++)
      operations.put(
          new JSONObject().put("phase", phase).put("result", result).put("age_ms", 1_800_000L));
    JSONObject summary =
        new JSONObject()
            .put("version_code", Integer.MAX_VALUE)
            .put("timestamp_ms", Long.MAX_VALUE)
            .put("sdk_int", 10_000)
            .put("preferred_abi", "armeabi-v7a")
            .put("thread", "background")
            .put("last_activity", "PhotoStorageInventoryActivity")
            .put("exception", label)
            .put("frame", frame)
            .put("frames", frames)
            .put("app_frame", frame)
            .put("app_frame_cause_depth", DiagnosticCrashHandler.MAX_CAUSES)
            .put("causes", causes)
            .put("operations", operations)
            .put(
                "last_storage",
                new JSONObject()
                    .put("phase", "scan_before")
                    .put("wall_ms", Long.MAX_VALUE)
                    .put("usb_outcome", "generation_changed")
                    .put("mounts_outcome", "generation_changed")
                    .put("usb_device_count", Integer.MAX_VALUE)
                    .put("usb_mass_storage_count", Integer.MAX_VALUE)
                    .put("removable_count", Integer.MAX_VALUE));
    byte[] complete = DiagnosticCrashHandler.summaryBytes(summary);
    JSONObject completeSummary = new JSONObject(new String(complete, StandardCharsets.UTF_8));
    require(
        complete.length <= DiagnosticExport.CRASH_FILE_LIMIT
            && completeSummary.getJSONArray("operations").length() == OperationBreadcrumbs.MAX_ROWS
            && completeSummary.has("last_storage"),
        "maximal crash stack, breadcrumbs, and storage evidence fit the shared archive budget");
    summary.put("operations", new JSONArray().put("X".repeat(DiagnosticExport.CRASH_FILE_LIMIT)));
    JSONObject reduced =
        new JSONObject(
            new String(DiagnosticCrashHandler.summaryBytes(summary), StandardCharsets.UTF_8));
    require(
        !reduced.has("operations")
            && reduced.has("last_storage")
            && reduced.getJSONArray("frames").length() == DiagnosticCrashHandler.MAX_FRAMES,
        "supplemental data cannot push the app frame and exception out of the archive budget");
  }

  private static void partialCrashSummaries(Context context) throws Exception {
    StackTraceElement first = new StackTraceElement("android.app.Activity", "onCreate", null, 42);
    StackTraceElement appFrame =
        new StackTraceElement(DiagnosticCrashHandler.class.getName(), "save", SENTINEL, 17);
    Throwable missingFrame =
        new IllegalStateException(SENTINEL) {
          @Override
          public StackTraceElement[] getStackTrace() {
            return new StackTraceElement[] {first, null, appFrame};
          }
        };
    JSONObject partialStack = checkPartialCrash(context, missingFrame);
    require(
        partialStack.getJSONObject("frame").getInt("line") == 42
            && partialStack.getJSONArray("frames").length() == 2
            && partialStack.getJSONArray("frames").getJSONObject(1).getInt("line") == 17
            && partialStack.getJSONObject("app_frame").getInt("line") == 17,
        "skip the null stack slot and keep later frames");

    Throwable cause = new IOException(SENTINEL);
    cause.setStackTrace(new StackTraceElement[0]);
    checkUnavailableStack(
        context,
        new IllegalStateException(SENTINEL, cause) {
          @Override
          public StackTraceElement[] getStackTrace() {
            return null;
          }
        });
    checkUnavailableStack(
        context,
        new IllegalStateException(SENTINEL, cause) {
          @Override
          public StackTraceElement[] getStackTrace() {
            throw new IllegalStateException(SENTINEL);
          }
        });
    checkUnavailableStack(
        context,
        new IllegalStateException(SENTINEL, cause) {
          @Override
          public StackTraceElement[] getStackTrace() {
            throw new AssertionError(SENTINEL);
          }
        });

    checkBrokenCause(
        context,
        first,
        appFrame,
        new IOException(SENTINEL) {
          @Override
          public Throwable getCause() {
            throw new IllegalStateException(SENTINEL);
          }
        });
    checkBrokenCause(
        context,
        first,
        appFrame,
        new IOException(SENTINEL) {
          @Override
          public Throwable getCause() {
            throw new AssertionError(SENTINEL);
          }
        });
  }

  private static void checkUnavailableStack(Context context, Throwable failure) throws Exception {
    JSONObject summary = checkPartialCrash(context, failure);
    var causes = summary.getJSONArray("causes");
    require(
        !summary.has("frame")
            && !summary.has("app_frame")
            && summary.getJSONArray("frames").length() == 0
            && causes.length() == 1
            && causes.getString(0).equals(IOException.class.getName()),
        "unavailable stack leaves metadata and the readable cause");
  }

  private static void checkBrokenCause(
      Context context, StackTraceElement first, StackTraceElement appFrame, Throwable brokenCause)
      throws Exception {
    Throwable missingCause = new IllegalArgumentException(SENTINEL, brokenCause);
    missingCause.setStackTrace(new StackTraceElement[] {first, appFrame});
    JSONObject partialCause = checkPartialCrash(context, missingCause);
    require(
        partialCause.getJSONObject("frame").getInt("line") == 42
            && partialCause.getJSONArray("frames").length() == 2
            && partialCause.getJSONObject("app_frame").getInt("line") == 17
            && partialCause.getJSONArray("causes").length() == 1
            && partialCause
                .getJSONArray("causes")
                .getString(0)
                .equals(brokenCause.getClass().getName()),
        "stop at a failing cause accessor and keep collected details");
  }

  private static JSONObject checkPartialCrash(Context context, Throwable failure) throws Exception {
    // Instrumentation-only exception classes depend on the target process's class loader.
    String verified = DiagnosticExport.knownPrimaryException(failure.getClass().getName());
    return checkPartialCrash(context, failure, verified == null ? "unknown" : verified);
  }

  private static void unsupportedPrimaryCrash(Context context) throws Exception {
    JSONException failure = new JSONException(SENTINEL);
    failure.initCause(new IOException(SENTINEL));
    failure.setStackTrace(
        new StackTraceElement[] {
          new StackTraceElement(DiagnosticCrashHandler.class.getName(), "save", SENTINEL, -2)
        });
    JSONObject summary = checkPartialCrash(context, failure, "unknown");
    require(
        summary.getJSONObject("frame").getInt("line") == -2
            && summary.getJSONArray("frames").length() == 1
            && summary.getJSONObject("app_frame").getString("method").equals("save")
            && summary.getJSONArray("causes").length() == 1
            && summary.getJSONArray("causes").getString(0).equals(IOException.class.getName())
            && !summary.toString().contains(JSONException.class.getName()),
        "unsupported primary class preserves the safe local crash details");
  }

  private static JSONObject checkPartialCrash(
      Context context, Throwable failure, String expectedException) throws Exception {
    File directory =
        Files.createTempDirectory(context.getCacheDir().toPath(), "partial-crash").toFile();
    File file = new File(directory, "last-crash.json");
    Thread thread = Thread.currentThread();
    AtomicInteger delegates = new AtomicInteger();
    try {
      new DiagnosticCrashHandler(
              directory,
              777,
              (originalThread, error) -> {
                require(
                    originalThread == thread && error == failure, "original crash is delegated");
                delegates.incrementAndGet();
              })
          .uncaughtException(thread, failure);
      require(delegates.get() == 1, "delegate once after partial collection");
      String content = read(file);
      JSONObject note = new JSONObject(content);
      require(
          note.getInt("version_code") == 777
              && note.getString("exception").equals(expectedException)
              && !content.contains(SENTINEL),
          "partial crash retains version and exception without private details");
      return note;
    } finally {
      Files.deleteIfExists(file.toPath());
      Files.deleteIfExists(directory.toPath());
    }
  }

  private static void simultaneousCrashes(Context context) throws Exception {
    File directory =
        Files.createTempDirectory(context.getCacheDir().toPath(), "parallel-crash").toFile();
    File summary = new File(directory, "last-crash.json");
    CountDownLatch saving = new CountDownLatch(1), allowWrite = new CountDownLatch(1);
    CountDownLatch secondEntered = new CountDownLatch(1), secondDelegated = new CountDownLatch(1);
    CountDownLatch firstDelegated = new CountDownLatch(1),
        allowFirstToReturn = new CountDownLatch(1);
    AtomicInteger delegatedWithSummary = new AtomicInteger();
    Throwable firstFailure =
        new IllegalStateException() {
          @Override
          public StackTraceElement[] getStackTrace() {
            saving.countDown();
            waitForLatch(allowWrite);
            return new StackTraceElement[] {
              new StackTraceElement("android.app.Activity", "onCreate", null, 4)
            };
          }
        };
    Throwable secondFailure = new IllegalArgumentException();
    DiagnosticCrashHandler handler =
        new DiagnosticCrashHandler(
            directory,
            123,
            (thread, failure) -> {
              if (summary.isFile()) delegatedWithSummary.incrementAndGet();
              if (failure == firstFailure) {
                firstDelegated.countDown();
                waitForLatch(allowFirstToReturn);
              } else if (failure == secondFailure) {
                secondDelegated.countDown();
              }
            });
    Thread first =
        new Thread(
            () -> handler.uncaughtException(Thread.currentThread(), firstFailure), "first-crash");
    Thread second =
        new Thread(
            () -> {
              secondEntered.countDown();
              handler.uncaughtException(Thread.currentThread(), secondFailure);
            },
            "second-crash");
    try {
      first.start();
      require(saving.await(3, TimeUnit.SECONDS), "first crash is recording");
      second.start();
      require(secondEntered.await(3, TimeUnit.SECONDS), "second crash has entered");
      long waitingDeadline = SystemClock.elapsedRealtime() + 3000;
      while (second.getState() != Thread.State.BLOCKED
          && secondDelegated.getCount() != 0
          && SystemClock.elapsedRealtime() < waitingDeadline) SystemClock.sleep(10);
      require(
          second.getState() == Thread.State.BLOCKED && secondDelegated.getCount() == 1,
          "second crash cannot end the process while saving");
      allowWrite.countDown();
      require(firstDelegated.await(3, TimeUnit.SECONDS), "first crash delegated");
      require(secondDelegated.await(3, TimeUnit.SECONDS), "delegation does not hold save lock");
      require(delegatedWithSummary.get() == 2, "both delegates observe the saved summary");
      require(
          new JSONObject(read(summary))
              .getJSONObject("frame")
              .getString("class")
              .equals("android.app.Activity"),
          "second crash does not overwrite first summary");
    } finally {
      allowWrite.countDown();
      allowFirstToReturn.countDown();
      first.join(3000);
      second.join(3000);
      Files.deleteIfExists(summary.toPath());
      Files.deleteIfExists(directory.toPath());
    }
  }

  private static void waitForLatch(CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void credentialConcurrency(Context context) throws Exception {
    String namespace = "nano-bananafailure-fixture";
    SharedPreferences prefs = context.getSharedPreferences(namespace, Context.MODE_PRIVATE);
    NanoBananaStore writer = new NanoBananaStore(context, namespace);
    NanoBananaStore reader = new NanoBananaStore(context, namespace);
    try {
      writer.setKey("synthetic-fixture-api-key");
      require(
          "synthetic-fixture-api-key".equals(reader.apiKey()),
          "encrypted key readable from another store");
      writer.setE2("fixture-bucket", "A".repeat(20), "B".repeat(40));
      writer.job(new JSONObject().put("stage", "cleanup"));
      expectIo(
          () -> reader.setE2("another-bucket", "A".repeat(20), "B".repeat(40)), "バケットは変更できません");
      reader.setE2("fixture-bucket", "C".repeat(20), "D".repeat(40));
      expectIo(() -> reader.setE2("", "", ""), "バケット名、キー、シークレット");
      NanoBananaJob.BUSY.set(true);
      try {
        expectIo(() -> reader.setE2("fixture-bucket", "E".repeat(20), "F".repeat(40)), "実行が終わってから");
        expectIo(reader::deleteKey, "進行中の処理を終了");
      } finally {
        NanoBananaJob.BUSY.set(false);
      }

      CountDownLatch entering = new CountDownLatch(1), finished = new CountDownLatch(1);
      AtomicReference<Throwable> error = new AtomicReference<>();
      Thread blocked =
          new Thread(
              () -> {
                entering.countDown();
                try {
                  reader.job(new JSONObject().put("stage", "pending"));
                } catch (Exception failure) {
                  error.set(failure);
                } finally {
                  finished.countDown();
                }
              },
              "store-contention-fixture");
      synchronized (NanoBananaStore.LOCK) {
        blocked.start();
        require(entering.await(3, TimeUnit.SECONDS), "job writer has started");
        require(!finished.await(100, TimeUnit.MILLISECONDS), "independent store uses shared lock");
        expectIo(reader::deleteE2, "進行中の処理を終了");
      }
      require(
          finished.await(3, TimeUnit.SECONDS)
              && error.get() == null
              && "pending".equals(writer.job().getString("stage")),
          "serialized write visible to both stores");
      writer.job(null);
      expectIo(() -> failNextCommit(prefs).setKey("different-fixture-key"), "APIキーを保存できません");
      expectIo(failNextCommit(prefs)::deleteKey, "APIキーを削除できません");
      require(
          reader.hasKey() && reader.apiKey().equals("synthetic-fixture-api-key"),
          "failed API edits preserve key");
      String priorE2 = prefs.getString("e2", null);
      expectIo(
          () -> failNextCommit(prefs).setE2("another-bucket", "A".repeat(20), "B".repeat(40)),
          "IDrive e2の設定を保存できません");
      expectIo(failNextCommit(prefs)::deleteE2, "設定を削除できません");
      require(
          reader.hasE2() && priorE2.equals(prefs.getString("e2", null)),
          "failed e2 edits preserve ciphertext");
      reader.e2();
      writer.deleteE2();
      expectIo(reader::e2, "IDrive e2の設定を読み込めません");
      writer.deleteKey();
      expectIo(reader::apiKey, "APIキーを登録し直してください");
    } finally {
      context.deleteSharedPreferences(namespace);
    }
  }

  private static NanoBananaStore failNextCommit(SharedPreferences prefs) {
    AtomicBoolean fail = new AtomicBoolean(true);
    SharedPreferences failing =
        (SharedPreferences)
            Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[] {SharedPreferences.class},
                (unused, method, args) -> {
                  Object result = method.invoke(prefs, args);
                  if (!(result instanceof SharedPreferences.Editor editor)) return result;
                  return Proxy.newProxyInstance(
                      SharedPreferences.Editor.class.getClassLoader(),
                      new Class<?>[] {SharedPreferences.Editor.class},
                      (proxy, edit, values) -> {
                        Object edited = edit.invoke(editor, values);
                        // The first commit mutates memory, but reports failure. The rollback is
                        // allowed.
                        if (edit.getName().equals("commit") && fail.getAndSet(false)) return false;
                        return edited == editor ? proxy : edited;
                      });
                });
    return new NanoBananaStore(failing);
  }

  private static void sourceConcurrency(Instrumentation test) throws Exception {
    Context context = test.getTargetContext();
    SharedPreferences registration =
        context.getSharedPreferences("camera_import", Context.MODE_PRIVATE);
    String volumeKey = "sd_tree_uri_volume_2301-1220", latestKey = "sd_tree_uri";
    String oldVolume = registration.getString(volumeKey, null);
    String oldLatest = registration.getString(latestKey, null);
    Uri previousTree =
        Uri.parse("content://com.android.externalstorage.documents/tree/2301-1220%3ADCIM");
    require(
        registration
            .edit()
            .putString(latestKey, previousTree.toString())
            .putString(volumeKey, previousTree.toString())
            .commit(),
        "previous registration fixture");
    try {
      verifyBusyOperations(test, previousTree);
    } finally {
      require(
          registration
              .edit()
              .putString(latestKey, oldLatest)
              .putString(volumeKey, oldVolume)
              .commit(),
          "restore previous registration fixture");
    }
  }

  private static void verifyBusyOperations(Instrumentation test, Uri previousTree)
      throws Exception {
    Context context = test.getTargetContext();
    MainActivity gallery =
        (MainActivity)
            test.startActivitySync(
                new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(MainActivity.GENERATED_IMAGE, "content://media"));
    test.runOnMainSync(gallery::finish);
    CameraImportActivity screen =
        (CameraImportActivity)
            test.startActivitySync(
                new Intent(context, CameraImportActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    try {
      DiagnosticChecks.waitFor(test, screen::hasWindowFocus);
      DiagnosticChecks.waitFor(
          test,
          () ->
              field(screen, "wifiCancellation") == null
                  && field(screen, "sdStatusCancellation") == null);
      Executor requests = (Executor) field(null, "SOURCE_IO");
      Executor status = (Executor) field(null, "SOURCE_STATUS_IO");
      CountDownLatch entered = new CountDownLatch(4), release = new CountDownLatch(1);
      Runnable hold =
          () -> {
            entered.countDown();
            try {
              release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
            }
          };
      try {
        for (int i = 0; i < 2; i++) {
          requests.execute(hold);
          status.execute(hold);
        }
        require(entered.await(3, TimeUnit.SECONDS), "both executors saturated");
        Method discover =
            CameraImportActivity.class.getDeclaredMethod("discoverQuickSource", boolean.class);
        Method statusRefresh = CameraImportActivity.class.getDeclaredMethod("refreshSdSource");
        Method loadWifi = CameraImportActivity.class.getDeclaredMethod("loadWifiProfiles");
        Method verify =
            CameraImportActivity.class.getDeclaredMethod(
                "verifySdSourceAsync",
                CameraImportActivity.SdStart.class,
                CameraImportActivity.SdStartMode.class,
                boolean.class,
                java.util.function.Consumer.class);
        Method confirmPicked =
            CameraImportActivity.class.getDeclaredMethod(
                "confirmPickedSubmission", CameraImportActivity.SdStart.class, boolean.class);
        CameraImportActivity.SdStart picked =
            new CameraImportActivity.SdStart(
                Uri.parse("content://com.android.externalstorage.documents/tree/ABCD-1234%3ADCIM"),
                null,
                PhotoStorage.selected(context),
                "JPEG",
                MountedCameraCard.detachGeneration(),
                true,
                SdSourceRegistrations.latest(context));
        AtomicInteger verified = new AtomicInteger();
        java.util.function.Consumer<CameraImportActivity.SdLocation> callback =
            ignored -> verified.incrementAndGet();
        test.runOnMainSync(
            () -> {
              invoke(discover, screen, true);
              require(
                  IMPORT_NOT_STARTED.equals(field(screen, "connectionFailure"))
                      && !((CameraSourceCheck) field(screen, "sourceCheck")).isPending()
                      && !((boolean) field(screen, "starting")),
                  "lookup rejected visibly");
              invoke(verify, screen, picked, null, false, callback);
              require(
                  IMPORT_NOT_STARTED.equals(field(screen, "connectionFailure"))
                      && !((CameraSourceCheck) field(screen, "sourceCheck")).isPending(),
                  "verification rejected visibly");
              screen.confirmSdSource(picked, true);
              require(
                  SD_REGISTRATION_NOT_SAVED.equals(field(screen, "connectionFailure"))
                      && field(screen, "sdConfirmation") == null,
                  "register-only preflight reports unsaved registration");
              invoke(confirmPicked, screen, picked, true);
              require(
                  SD_REGISTRATION_NOT_SAVED.equals(field(screen, "connectionFailure"))
                      && field(screen, "submittedSd") == null,
                  "register-only confirmation reports unsaved registration");
              invoke(verify, screen, picked, null, false, callback);
              invoke(statusRefresh, screen);
              require(
                  BUSY.contentEquals(((TextView) field(screen, "sdStatus")).getText())
                      && field(screen, "sdStatusCancellation") == null,
                  "SD status busy");
              screen.wifiProfileLoader = (owner, cancellation) -> List.of();
              invoke(loadWifi, screen);
              require(
                  BUSY.contentEquals(((TextView) field(screen, "wifiStatus")).getText())
                      && field(screen, "wifiCancellation") == null,
                  "Wi-Fi status busy");
            });
        capture(test, screen, "diagnostics-source-busy.png");
        test.runOnMainSync(
            () -> {
              View retry = (View) field(screen, "sdStart");
              require(
                  retry.isEnabled() && retry.performClick(),
                  "SD retry action handles click while busy");
              require(
                  IMPORT_NOT_STARTED.equals(field(screen, "connectionFailure")),
                  "retry still reports no import");
            });
        // The production failure handler first scrolls the updated status into view.
        test.waitForIdleSync();
        test.runOnMainSync(
            () -> {
              View retry = (View) field(screen, "sdStart");
              retry.requestRectangleOnScreen(
                  new Rect(0, 0, retry.getWidth(), retry.getHeight()), true);
            });
        DiagnosticChecks.waitFor(
            test,
            () -> {
              View retry = (View) field(screen, "sdStart");
              Rect visible = new Rect();
              return retry.getGlobalVisibleRect(visible)
                  && visible.height() == retry.getHeight()
                  && visible.width() == retry.getWidth()
                  && retry.isEnabled();
            });
        capture(test, screen, "diagnostics-sd-retry-busy.png");
        test.runOnMainSync(() -> screen.confirmSdSource(picked, true));
        capture(test, screen, "diagnostics-sd-registration-busy.png");
        verifyRegistrationRetry(test, screen);
        require(
            previousTree.toString().equals(SdSourceRegistrations.latest(context))
                && previousTree.equals(SdSourceRegistrations.forVolume(context, "2301-1220")),
            "rejected registration and retry preserve the old source");

        release.countDown();
        // A new user request is necessary: releasing an executor never replays a rejected import.
        SystemClock.sleep(150);
        require(verified.get() == 0, "no automatic replay");
        test.runOnMainSync(
            () -> {
              screen.sdSourceProbe =
                  (request, cancellation) ->
                      new CameraImportActivity.SdLocation("fixture", "fixture");
              invoke(verify, screen, picked, null, false, callback);
              invoke(loadWifi, screen);
            });
        DiagnosticChecks.waitFor(
            test,
            () ->
                verified.get() == 1
                    && field(screen, "wifiCancellation") == null
                    && ((TextView) field(screen, "wifiStatus"))
                        .getText()
                        .toString()
                        .contains("QR"));
        showWifiCard(test, screen);
        capture(test, screen, "diagnostics-wifi-unregistered.png");
        test.runOnMainSync(
            () -> {
              screen.wifiProfileLoader =
                  (owner, cancellation) -> {
                    throw new IOException(SENTINEL);
                  };
              invoke(loadWifi, screen);
            });
        DiagnosticChecks.waitFor(
            test,
            () ->
                "登録カメラを確認できませんでした。"
                    .contentEquals(((TextView) field(screen, "wifiStatus")).getText()));
        showWifiCard(test, screen);
        capture(test, screen, "diagnostics-wifi-read-error.png");
      } finally {
        release.countDown();
      }
    } finally {
      test.runOnMainSync(screen::finish);
    }
  }

  private static void verifyRegistrationRetry(Instrumentation test, CameraImportActivity screen) {
    AtomicInteger launches = new AtomicInteger();
    var picker =
        new Instrumentation.ActivityMonitor() {
          @Override
          public Instrumentation.ActivityResult onStartActivity(Intent intent) {
            if (!Intent.ACTION_OPEN_DOCUMENT_TREE.equals(intent.getAction())) return null;
            launches.incrementAndGet();
            return new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null);
          }
        };
    test.addMonitor(picker);
    try {
      test.runOnMainSync(
          () -> {
            View edit = (View) field(screen, "sdSettingsButton");
            require(edit.isEnabled() && edit.performClick(), "SD edit button opens settings");
            var settings = (androidx.appcompat.app.AlertDialog) field(screen, "sdSettingsDialog");
            require(settings.isShowing(), "SD settings dialog shown");
            View choose = textView(settings.getWindow().getDecorView(), "SDカードのフォルダを選ぶ");
            require(
                choose != null && choose.isEnabled() && choose.performClick(),
                "settings action reopens folder picker");
          });
      test.waitForIdleSync();
      require(launches.get() == 1, "one folder selection Intent requested");
    } finally {
      test.removeMonitor(picker);
    }
  }

  private static View textView(View root, String text) {
    if (root instanceof TextView view && text.contentEquals(view.getText())) return root;
    if (root instanceof ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++) {
        View match = textView(group.getChildAt(i), text);
        if (match != null) return match;
      }
    }
    return null;
  }

  private static void capture(Instrumentation test, CameraImportActivity screen, String filename)
      throws IOException {
    test.waitForIdleSync();
    SystemClock.sleep(200); // Allow the compositor to present the laid-out and scrolled frame.
    var screenshot = test.getUiAutomation().takeScreenshot();
    require(screenshot != null, "busy screenshot");
    try {
      View root = screen.getWindow().getDecorView();
      require(root.getWidth() <= screenshot.getWidth(), "capture contains the full window width");
      try (var output =
          new FileOutputStream(new File(test.getTargetContext().getCacheDir(), filename))) {
        screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output);
      }
    } finally {
      screenshot.recycle();
    }
  }

  private static void showWifiCard(Instrumentation test, CameraImportActivity screen) {
    test.runOnMainSync(
        () -> {
          View status = (View) field(screen, "wifiStatus");
          View card = (View) status.getParent();
          card.requestRectangleOnScreen(new Rect(0, 0, card.getWidth(), card.getHeight()), true);
        });
  }

  private static void checkPrivacy(Context context, long fixture) throws Exception {
    File directory = new File(context.getFilesDir(), "diagnostics");
    File previous = new File(directory, "previous.jsonl");
    String log =
        (previous.isFile() ? read(previous) : "") + read(new File(directory, "events.jsonl"));
    int start = log.lastIndexOf("\"fixture\":" + fixture + "}");
    require(start >= 0, "this run produced the diagnostic fixture marker");
    log = log.substring(start);
    String finalPhase = exceptionRecord("camera.wifi_profiles", "failed", IOException.class);
    require(log.contains(finalPhase), "this run produced the regular Wi-Fi read error");
    require(
        log.contains(exceptionRecord("fixture.diagnostics", "failed", IllegalStateException.class)),
        "this run produced the fixture failure");
    for (String phase :
        List.of(
            "camera.source_lookup",
            "camera.sd_verify",
            "camera.sd_status",
            "camera.wifi_profiles")) {
      require(
          log.contains(
              exceptionRecord(
                  phase, "busy", java.util.concurrent.RejectedExecutionException.class)),
          "busy event missing: " + phase);
    }
    String usbLog = read(ImportLog.INSTANCE.currentFile());
    int usb =
        usbLog.lastIndexOf("fixture.import " + fixture + " | java.lang.IllegalStateException");
    require(usb >= 0, "this run produced a USB exception type");
    require(
        !log.contains("synthetic-private-photo.jpg")
            && !usbLog.substring(usb).contains("synthetic-private-photo.jpg"),
        "private exception text omitted");
  }

  private static String exceptionRecord(
      String phase, String outcome, Class<? extends Throwable> type) {
    return "\"phase\":\""
        + phase
        + "\",\"outcome\":\""
        + outcome
        + "\",\"exception\":\""
        + type.getName()
        + "\"";
  }

  private interface IoAction {
    void run() throws IOException;
  }

  private static String read(File file) throws IOException {
    return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
  }

  private static void expectIo(IoAction action, String message) throws IOException {
    try {
      action.run();
    } catch (IOException error) {
      require(error.getMessage().contains(message), "credential error message");
      return;
    }
    throw new AssertionError("expected credential error");
  }

  private static Object field(CameraImportActivity activity, String name) {
    try {
      Field field = CameraImportActivity.class.getDeclaredField(name);
      field.setAccessible(true);
      return field.get(activity);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError(error);
    }
  }

  private static void invoke(Method method, CameraImportActivity activity, Object... args) {
    try {
      method.setAccessible(true);
      method.invoke(activity, args);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError(error);
    }
  }

  private static void require(boolean condition, String label) {
    if (!condition) throw new AssertionError(label);
  }
}
