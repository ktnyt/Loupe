package jp.nano.rawgallery;

import android.Manifest;
import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.StatFs;
import android.os.SystemClock;
import org.json.JSONException;
import org.json.JSONObject;

/** Conditions observed when the user saves a report. No paths, network names or device IDs. */
final class DiagnosticReportContext {
  static final String FILE = "report-context.json";

  private DiagnosticReportContext() {}

  static JSONObject capture(Context context) throws JSONException {
    JSONObject report = new JSONObject();
    DiagnosticBuild.current(BuildConfig.VERSION_CODE).writeTo(report);
    report.put("captured_at_ms", System.currentTimeMillis());
    report.put("elapsed_realtime_ns", SystemClock.elapsedRealtimeNanos());
    report.put("detailed_recording", DiagnosticLog.currentRecorder() != null);
    JSONObject grants = new JSONObject();
    if (Build.VERSION.SDK_INT >= 33) {
      grant(context, grants, "images", Manifest.permission.READ_MEDIA_IMAGES);
      grant(context, grants, "video", Manifest.permission.READ_MEDIA_VIDEO);
    } else {
      grant(context, grants, "external_read", Manifest.permission.READ_EXTERNAL_STORAGE);
    }
    if (Build.VERSION.SDK_INT >= 34)
      grant(context, grants, "selected_media", Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
    grant(context, grants, "camera", Manifest.permission.CAMERA);
    report.put("grants", grants);
    try {
      long available = new StatFs(context.getFilesDir().getPath()).getAvailableBytes();
      report.put("app_storage_available_mib", available / (1024 * 1024));
    } catch (RuntimeException unavailable) {
      report.put("app_storage_available_mib", JSONObject.NULL);
    }
    try {
      ActivityManager manager = context.getSystemService(ActivityManager.class);
      if (manager != null) {
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        manager.getMemoryInfo(memory);
        report.put("system_low_memory", memory.lowMemory);
        report.put("heap_class_mib", manager.getMemoryClass());
      }
    } catch (RuntimeException unavailable) {
      // Optional platform observations are omitted if their service cannot answer.
    }
    report.put("network", network(context));
    try {
      report.put("preview_preparation", PreviewPreparationJob.diagnostics(context));
    } catch (RuntimeException unavailable) {
      report.put("preview_preparation", JSONObject.NULL);
    }
    try {
      var sync = E2AutoSync.snapshot(context, E2SyncJob.running());
      var prefs = E2AutoSync.state(context);
      var summary =
          new JSONObject().put("state", sync.kind.name()).put("updated_at_ms", sync.updatedAt);
      if (sync.countsKnown)
        summary.put("ready", sync.ready).put("failed", sync.failed).put("total", sync.total);
      String step = prefs.getString("syncStep", "");
      for (var known : E2AutoSync.SyncStep.values())
        if (known.name().equals(step)) summary.put("step", step);
      E2SyncDiagnostics.append(prefs, summary);
      report.put("cloud_sync", summary);
    } catch (RuntimeException unavailable) {
      report.put("cloud_sync", JSONObject.NULL);
    }
    return report;
  }

  private static void grant(Context context, JSONObject grants, String key, String permission)
      throws JSONException {
    try {
      grants.put(key, context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED);
    } catch (RuntimeException unavailable) {
      grants.put(key, JSONObject.NULL);
    }
  }

  private static String network(Context context) {
    try {
      ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
      if (manager == null) return "unavailable";
      Network network = manager.getActiveNetwork();
      if (network == null) return "no_active_network";
      NetworkCapabilities caps = manager.getNetworkCapabilities(network);
      if (caps == null) return "unavailable";
      return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
          ? "validated"
          : "unvalidated";
    } catch (RuntimeException unavailable) {
      return "unavailable";
    }
  }
}
