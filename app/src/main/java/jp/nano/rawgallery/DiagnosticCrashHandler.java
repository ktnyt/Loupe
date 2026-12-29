package jp.nano.rawgallery;

import android.app.Activity;
import android.os.Looper;
import android.util.AtomicFile;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.IdentityHashMap;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Keeps one app-private summary independent of the asynchronous diagnostic queue. */
final class DiagnosticCrashHandler implements Thread.UncaughtExceptionHandler {
  static final int MAX_FRAMES = 8;
  static final int MAX_CAUSES = 8;
  static final int MAX_CODE_LABEL_LENGTH = 240;
  static final String APP_CLASS_PREFIX = "jp.nano.rawgallery.";
  // A malformed or generated stack can contain thousands of frames.
  static final int MAX_SCANNED_FRAMES = 1024;
  static final int MAX_SCANNED_CAUSE_FRAMES = 64;
  static final int FILE_LIMIT = 16 * 1024;
  private static final Set<String> ACTIVITIES =
      Set.of(
          "MainActivity",
          "VideoActivity",
          "CameraAttachActivity",
          "CameraBleActivity",
          "CameraQrScanActivity",
          "Ep7WifiActivity",
          "PhotoStorageActivity",
          "PhotoStorageInventoryActivity",
          "CameraImportActivity",
          "DashboardActivity",
          "StorageUsageActivity",
          "NanoBananaSettingsActivity",
          "E2SyncActivity",
          // Retain labels from crashes captured before the upgrade.
          "RawEditActivity",
          "TagActivity");

  private final File directory;
  private final DiagnosticBuild build;
  private final Thread.UncaughtExceptionHandler previous;
  private final Object saveLock = new Object();
  private boolean recorded;
  private volatile String lastActivity;

  DiagnosticCrashHandler(
      File directory, int versionCode, Thread.UncaughtExceptionHandler previous) {
    this.directory = directory;
    this.build = DiagnosticBuild.current(versionCode);
    this.previous = previous;
  }

  void activity(Activity activity) {
    lastActivity = knownActivity(activity.getClass().getSimpleName());
  }

  static String knownActivity(Object value) {
    return value instanceof String name && ACTIVITIES.contains(name) ? name : null;
  }

  @Override
  public void uncaughtException(Thread thread, Throwable failure) {
    try {
      // The previous handler may end the process, so every crashing thread waits for this write.
      synchronized (saveLock) {
        if (!recorded) {
          recorded = true;
          save(thread, failure);
        }
      }
    } catch (Throwable writeFailure) {
      Log.e("LoupeDiagnostic", "crash_summary_failed:" + writeFailure.getClass().getSimpleName());
    } finally {
      if (previous != null) previous.uncaughtException(thread, failure);
    }
  }

  private void save(Thread thread, Throwable failure) throws Exception {
    if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory())
      throw new IOException("diagnostics directory");
    String exception =
        DiagnosticExport.knownPrimaryException(codeLabel(failure.getClass().getName()));
    JSONObject summary =
        new JSONObject()
            .put("timestamp_ms", System.currentTimeMillis())
            .put("thread", thread == Looper.getMainLooper().getThread() ? "main" : "background")
            .put(
                "exception",
                exception == null ? DiagnosticExport.UNKNOWN_PRIMARY_EXCEPTION : exception);
    build.writeTo(summary);
    summary.put("last_activity", lastActivity);
    JSONArray operations = OperationBreadcrumbs.snapshot();
    if (operations.length() > 0) summary.put("operations", operations);
    summary.put("last_storage", StorageDiagnostics.crashSnapshot());
    StackTraceElement[] stack = readStack(failure);
    int stackSize = stack == null ? 0 : stack.length;
    JSONArray frames = new JSONArray();
    for (int index = 0; index < Math.min(stackSize, MAX_FRAMES); index++) {
      JSONObject entry = frame(stack[index]);
      if (entry == null) continue;
      if (index == 0) summary.put("frame", entry);
      frames.put(entry);
    }
    summary.put("frames", frames);
    JSONObject appFrame = appFrame(stack, MAX_SCANNED_FRAMES);
    int causeDepth = 0;
    JSONArray causes = new JSONArray();
    IdentityHashMap<Throwable, Boolean> seen = new IdentityHashMap<>();
    seen.put(failure, Boolean.TRUE);
    Throwable cause = failure;
    while (causes.length() < MAX_CAUSES) {
      try {
        cause = cause.getCause();
      } catch (Throwable ignored) {
        // A custom cause accessor can fail. Keep the crash details already collected.
        break;
      }
      if (cause == null || seen.put(cause, Boolean.TRUE) != null) break;
      causes.put(codeLabel(cause.getClass().getName()));
      if (appFrame == null) {
        appFrame = appFrame(readStack(cause), MAX_SCANNED_CAUSE_FRAMES);
        if (appFrame != null) causeDepth = causes.length();
      }
    }
    summary.put("app_frame", appFrame);
    if (causeDepth > 0) summary.put("app_frame_cause_depth", causeDepth);
    summary.put("causes", causes);
    byte[] bytes = summaryBytes(summary);
    AtomicFile lastCrash = new AtomicFile(new File(directory, "last-crash.json"));
    FileOutputStream output = lastCrash.startWrite();
    try {
      output.write(bytes);
      lastCrash.finishWrite(output);
    } catch (Throwable writeFailure) {
      lastCrash.failWrite(output);
      throw writeFailure;
    }
  }

  static byte[] summaryBytes(JSONObject summary) throws IOException {
    byte[] bytes = summary.toString().getBytes(StandardCharsets.UTF_8);
    if (bytes.length <= FILE_LIMIT) return bytes;
    // Keep the exception and its frames if supplemental fields outgrow the archive budget.
    summary.remove("operations");
    bytes = summary.toString().getBytes(StandardCharsets.UTF_8);
    if (bytes.length <= FILE_LIMIT) return bytes;
    summary.remove("last_storage");
    bytes = summary.toString().getBytes(StandardCharsets.UTF_8);
    if (bytes.length > FILE_LIMIT) throw new IOException("crash summary exceeds limit");
    return bytes;
  }

  private static JSONObject appFrame(StackTraceElement[] stack, int limit) {
    if (stack == null) return null;
    // Android's startup and dispatch wrappers may contain only framework frames.
    for (int index = 0; index < Math.min(stack.length, limit); index++) {
      StackTraceElement candidate = stack[index];
      if (candidate == null || !candidate.getClassName().startsWith(APP_CLASS_PREFIX)) continue;
      JSONObject entry = frame(candidate);
      if (entry != null) return entry;
    }
    return null;
  }

  private static StackTraceElement[] readStack(Throwable failure) {
    try {
      return failure.getStackTrace();
    } catch (Throwable ignored) {
      // A custom stack accessor can fail while the cause chain is still readable.
      return null;
    }
  }

  private static JSONObject frame(StackTraceElement value) {
    if (value == null) return null;
    try {
      String owner = value.getClassName();
      String method = value.getMethodName();
      if (!validCodeLabel(owner) || !validCodeLabel(method)) return null;
      return DiagnosticExport.knownFrame(
          new JSONObject()
              .put("class", owner)
              .put("method", method)
              .put("line", value.getLineNumber()));
    } catch (Throwable ignored) {
      // An unverified frame must not discard the other crash details.
      return null;
    }
  }

  private static String codeLabel(String value) {
    return validCodeLabel(value) ? value : "unknown";
  }

  private static boolean validCodeLabel(String value) {
    return value.length() <= MAX_CODE_LABEL_LENGTH && value.matches("[A-Za-z0-9_.$<>-]+");
  }
}
