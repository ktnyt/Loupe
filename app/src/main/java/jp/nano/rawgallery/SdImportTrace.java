package jp.nano.rawgallery;

import android.os.SystemClock;
import java.util.Set;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * One serialized SD intake. Keep user input and service teardown distinct from the final result.
 */
public final class SdImportTrace {
  private static final Set<String> PHASES =
      Set.of(
          "IMPORT",
          "INDEX_RETRY",
          "INDEX_RECOVERY",
          "SOURCE_CHECK",
          "PREPARE",
          "COPY",
          "SAVED_CHECK",
          "PUBLISH",
          "RECOVER",
          "VIDEO_COPY",
          "VIDEO_VERIFY");
  private static final Set<String> FAILURES =
      Set.of(
          "ORIGINAL_CLOSE",
          "ORIGINAL_LENGTH",
          "ORIGINAL_UNAVAILABLE",
          "ORIGINAL_MAPPING",
          "ORIGINAL_PERMISSION",
          "ORIGINAL_VOLUME",
          "ORIGINAL_INDEX_PENDING",
          "LISTING_LOADING",
          "LISTING_TIMEOUT",
          "LISTING_UNAVAILABLE",
          "LISTING_NO_GRANT",
          "LISTING_CHANGED",
          "LISTING_INCONSISTENT",
          "STORAGE_CAPACITY",
          "STORAGE_UNAVAILABLE",
          "SOURCE_UNAVAILABLE",
          "DESTINATION_CHANGED",
          "SOURCE_REMOVED",
          "SAVED_CONFLICT",
          "INTERRUPTED",
          "IO",
          "SECURITY",
          "RUNTIME",
          "CLEANUP_FAILED");
  private static final Set<String> ENDS =
      Set.of(
          "COMPLETE",
          "NO_CANDIDATES",
          "PARTIAL",
          "INDEX_PENDING",
          "REGISTERED",
          "SERVICE_DESTROYED",
          "STOP_REQUESTED",
          "ADMISSION_CANCELLED",
          "DETACHED",
          "FAILED");
  private static long request;
  private static long started;
  private static long lastSample;
  private static int processed;
  private static int saved;
  private static int pending;
  private static int waits;
  private static int failures;

  private SdImportTrace() {}

  public static synchronized void start() {
    request = OperationTimeline.id();
    started = lastSample = SystemClock.elapsedRealtime();
    processed = saved = pending = waits = failures = 0;
    mark("START");
  }

  public static synchronized void progress(int done, int added, int deferred) {
    if (request == 0) return;
    boolean transition = (pending == 0) != (deferred == 0);
    processed = done;
    saved = added;
    pending = deferred;
    if (transition || SystemClock.elapsedRealtime() - lastSample >= 30_000) mark("PROGRESS");
  }

  public static synchronized void waitForIndex(long delayMs) {
    if (request == 0) return;
    if (++waits == 1 || SystemClock.elapsedRealtime() - lastSample >= 30_000)
      mark("INDEX_WAIT", "delay_ms", (int) delayMs);
  }

  public static synchronized void item(int ordinal, String kind, String phase, String reason) {
    if (request == 0 || !validItem(kind, phase, reason) || ordinal < 1) return;
    if (++failures <= 16)
      mark("ITEM_FAILURE", "ordinal", ordinal, "kind", kind, "phase", phase, "reason", reason);
  }

  public static synchronized void stopButton() {
    if (request != 0) mark("STOP_BUTTON");
  }

  public static synchronized void serviceDestroyed() {
    if (request != 0) mark("SERVICE_DESTROYED");
  }

  public static synchronized void end(String reason) {
    if (request == 0) return;
    mark("END", "reason", validEnd(reason) ? reason : "FAILED");
    request = 0;
  }

  private static void mark(String point, Object... extra) {
    lastSample = SystemClock.elapsedRealtime();
    Object[] fields = {
      "point",
      point,
      "elapsed_ms",
      lastSample - started,
      "processed",
      processed,
      "saved",
      saved,
      "pending",
      pending,
      "waits",
      waits,
      "failures",
      failures
    };
    Object[] all = java.util.Arrays.copyOf(fields, fields.length + extra.length);
    System.arraycopy(extra, 0, all, fields.length, extra.length);
    OperationTimeline.add("sd.import", request, all);
  }

  private static boolean validItem(String kind, String phase, String reason) {
    return ("PHOTO".equals(kind) || "VIDEO".equals(kind))
        && PHASES.contains(phase)
        && FAILURES.contains(reason);
  }

  private static boolean validEnd(String reason) {
    return reason != null && (ENDS.contains(reason) || FAILURES.contains(reason));
  }

  static boolean copyFields(JSONObject data, JSONObject out) throws JSONException {
    String point = data.getString("point");
    switch (point) {
      case "START", "PROGRESS", "STOP_BUTTON", "SERVICE_DESTROYED" -> {}
      case "INDEX_WAIT" -> {
        if (!(data.opt("delay_ms") instanceof Integer delay) || delay < 0 || delay > 30_000)
          return false;
        out.put("delay_ms", delay);
      }
      case "ITEM_FAILURE" -> {
        String kind = data.getString("kind");
        String phase = data.getString("phase");
        String reason = data.getString("reason");
        if (!(data.opt("ordinal") instanceof Integer ordinal)
            || ordinal < 1
            || !validItem(kind, phase, reason)) return false;
        out.put("ordinal", ordinal).put("kind", kind).put("phase", phase).put("reason", reason);
      }
      case "END" -> {
        String reason = data.getString("reason");
        if (!validEnd(reason)) return false;
        out.put("reason", reason);
      }
      default -> {
        return false;
      }
    }
    for (String key : new String[] {"processed", "saved", "pending", "waits", "failures"}) {
      if (!(data.opt(key) instanceof Integer count) || count < 0) return false;
      out.put(key, count);
    }
    Object elapsed = data.opt("elapsed_ms");
    if (!(elapsed instanceof Long || elapsed instanceof Integer) || data.getLong("elapsed_ms") < 0)
      return false;
    out.put("point", point).put("elapsed_ms", elapsed);
    return true;
  }
}
