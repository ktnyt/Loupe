package jp.nano.rawgallery;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import java.nio.ByteBuffer;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Reads the recent history kept by Android for this package. */
final class DiagnosticProcessExit {
  static final String FILE = "process-exits.json";
  static final int MAX_RECORDS = 16;
  private static final int MAGIC = 0x4c445831; // LDX1
  private static final int STATE_LENGTH = 4 * Integer.BYTES;

  private DiagnosticProcessExit() {}

  static void registerBuild(Context context, DiagnosticBuild build) {
    try {
      ActivityManager manager = context.getSystemService(ActivityManager.class);
      if (manager != null) manager.setProcessStateSummary(encodeBuild(build));
    } catch (RuntimeException ignored) {
      // Some systems restrict app-provided metadata. Android exit capture can still work.
    }
  }

  static JSONObject snapshot(Context context) throws JSONException {
    List<ApplicationExitInfo> history;
    try {
      ActivityManager manager = context.getSystemService(ActivityManager.class);
      history =
          manager == null
              ? null
              : manager.getHistoricalProcessExitReasons(context.getPackageName(), 0, MAX_RECORDS);
    } catch (RuntimeException ignored) {
      history = null;
    }
    JSONObject result = report(history, System.currentTimeMillis());
    try {
      result.put("low_memory_reason_supported", ActivityManager.isLowMemoryKillReportSupported());
    } catch (RuntimeException ignored) {
      // The platform can still provide other exit reasons.
    }
    return result;
  }

  static JSONObject report(List<ApplicationExitInfo> history, long capturedAt)
      throws JSONException {
    JSONArray rows = new JSONArray();
    int traces = 0;
    if (history != null) {
      for (int i = 0; i < Math.min(MAX_RECORDS, history.size()); i++) {
        ApplicationExitInfo exit = history.get(i);
        if (exit == null) continue;
        JSONObject row =
            row(
                exit.getReason(),
                exit.getTimestamp(),
                exit.getStatus(),
                exit.getImportance(),
                exit.getPss(),
                exit.getRss(),
                exit.getProcessStateSummary());
        if (exit.getReason() == ApplicationExitInfo.REASON_ANR
            || exit.getReason() == ApplicationExitInfo.REASON_CRASH_NATIVE) {
          if (traces++ < DiagnosticExitTrace.MAX_REPORT_TRACES)
            DiagnosticExitTrace.addTo(row, exit);
          else row.put("trace_status", "budget_limit");
        }
        rows.put(row);
      }
    }
    String status =
        history == null ? "unavailable" : rows.length() == 0 ? "no_history" : "available";
    return new JSONObject()
        .put("captured_at_ms", capturedAt)
        .put("status", status)
        .put("records", rows);
  }

  static JSONObject row(
      int reason, long timestamp, int status, int importance, long pss, long rss, byte[] state)
      throws JSONException {
    JSONObject row = new JSONObject().put("reason", reasonLabel(reason)).put("reason_code", reason);
    if (timestamp > 0) row.put("timestamp_ms", timestamp);
    if (reason == ApplicationExitInfo.REASON_SIGNALED) row.put("signal", status);
    if (reason == ApplicationExitInfo.REASON_EXIT_SELF) row.put("exit_status", status);
    if (importance > 0) row.put("importance", importance);
    if (pss > 0) row.put("last_sampled_pss_kb", pss);
    if (rss > 0) row.put("last_sampled_rss_kb", rss);
    DiagnosticBuild build = decodeBuild(state);
    if (build != null) build.writeTo(row);
    return row;
  }

  private static String reasonLabel(int reason) {
    return switch (reason) {
      case ApplicationExitInfo.REASON_UNKNOWN -> "unknown";
      case ApplicationExitInfo.REASON_EXIT_SELF -> "exit_self";
      case ApplicationExitInfo.REASON_SIGNALED -> "signaled";
      case ApplicationExitInfo.REASON_LOW_MEMORY -> "low_memory";
      case ApplicationExitInfo.REASON_CRASH -> "java_crash";
      case ApplicationExitInfo.REASON_CRASH_NATIVE -> "native_crash";
      case ApplicationExitInfo.REASON_ANR -> "anr";
      case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialization_failure";
      case ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission_change";
      case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive_resource_usage";
      case ApplicationExitInfo.REASON_USER_REQUESTED -> "user_requested";
      case ApplicationExitInfo.REASON_USER_STOPPED -> "user_stopped";
      case ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency_died";
      case ApplicationExitInfo.REASON_OTHER -> "other";
      case ApplicationExitInfo.REASON_FREEZER -> "freezer";
      case ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "package_state_change";
      case ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "package_updated";
      default -> "unknown";
    };
  }

  static byte[] encodeBuild(DiagnosticBuild build) {
    return ByteBuffer.allocate(STATE_LENGTH)
        .putInt(MAGIC)
        .putInt(build.versionCode())
        .putInt(build.sdk())
        .putInt(build.abiCode())
        .array();
  }

  private static DiagnosticBuild decodeBuild(byte[] state) {
    if (state == null || state.length != STATE_LENGTH) return null;
    ByteBuffer input = ByteBuffer.wrap(state);
    if (input.getInt() != MAGIC) return null;
    int version = input.getInt();
    int sdk = input.getInt();
    int abiCode = input.getInt();
    if (version <= 0 || !DiagnosticBuild.validSdk(sdk) || !DiagnosticBuild.validAbiCode(abiCode))
      return null;
    return new DiagnosticBuild(version, sdk, abiCode);
  }
}
