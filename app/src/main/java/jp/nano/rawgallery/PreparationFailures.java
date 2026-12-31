package jp.nano.rawgallery;

import android.content.SharedPreferences;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONException;
import org.json.JSONObject;

/** Per-attempt counters saved atomically with the dashboard, independent of detailed recording. */
final class PreparationFailures {
  static final String KEY = "preparationFailureCounts";

  enum Stage {
    INVENTORY,
    PREVIEW,
    PLACEHOLDER,
    ANALYSIS
  }

  private enum Reason {
    PHOTO_MOVE,
    FILE_NOT_FOUND,
    SECURITY,
    IO,
    ILLEGAL_ARGUMENT,
    ILLEGAL_STATE,
    OTHER
  }

  private final Map<String, Integer> counts = new HashMap<>();
  private int total;
  private String encoded;

  void add(Stage stage, Exception error) {
    counts.merge(stage.name() + "." + reason(error), 1, Integer::sum);
    total++;
    encoded = null;
  }

  private static String reason(Exception error) {
    if (error instanceof PhotoMove.Failure move) {
      for (var code : PhotoMoveState.FailureReason.values())
        if (code.code().equals(move.reason)) return "PHOTO_MOVE." + code.name();
      return Reason.PHOTO_MOVE.name();
    }
    if (error instanceof FileNotFoundException) return Reason.FILE_NOT_FOUND.name();
    if (error instanceof SecurityException) return Reason.SECURITY.name();
    if (error instanceof IOException) return Reason.IO.name();
    if (error instanceof IllegalArgumentException) return Reason.ILLEGAL_ARGUMENT.name();
    if (error instanceof IllegalStateException) return Reason.ILLEGAL_STATE.name();
    return Reason.OTHER.name();
  }

  int total() {
    return total;
  }

  String encoded() {
    if (encoded == null) encoded = new JSONObject(counts).toString();
    return encoded;
  }

  static JSONObject snapshot(SharedPreferences prefs, boolean running) throws JSONException {
    JobState state = JobState.read(prefs, "preparation", running, true);
    if (!state.countsKnown) return null;
    JSONObject summary =
        new JSONObject()
            .put("state", state.kind.name())
            .put("updated_at_ms", state.updatedAt)
            .put("ready", state.ready)
            .put("total", state.total)
            .put("failed", state.failed);
    String saved = prefs.getString(KEY, null);
    if (saved == null) return summary;
    JSONObject stored;
    try {
      stored = new JSONObject(saved);
    } catch (JSONException malformed) {
      return summary;
    }
    // Rebuild from fixed keys. Older dashboards have no breakdown and must not imply zero failures.
    JSONObject safe = new JSONObject();
    long sum = 0;
    for (Stage stage : Stage.values()) {
      for (Reason reason : Reason.values()) {
        String key = stage.name() + "." + reason.name();
        sum += copyCount(stored, safe, key);
      }
      for (var code : PhotoMoveState.FailureReason.values())
        sum += copyCount(stored, safe, stage.name() + ".PHOTO_MOVE." + code.name());
    }
    if (sum == state.failed) summary.put("failure_counts", safe);
    return summary;
  }

  private static int copyCount(JSONObject stored, JSONObject safe, String key)
      throws JSONException {
    if (!(stored.opt(key) instanceof Integer count) || count <= 0) return 0;
    safe.put(key, count);
    return count;
  }
}
