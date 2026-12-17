package jp.nano.rawgallery;

import android.content.Context;
import android.content.SharedPreferences;

/** Dedicated preferences only, never run a sync/prepare job or touch original files. */
final class JobStateChecks {
  static String run(Context context) {
    String file = "job-state-test-" + java.util.UUID.randomUUID();
    SharedPreferences p = context.getSharedPreferences(file, 0);
    try {
      require(JobState.read(p, "p", false, true).kind == JobState.Kind.UNKNOWN, "empty state");
      require(
          JobState.write(p.edit(), "p", JobState.Kind.COMPLETE, 123456)
              .putString("state", "legacy preserved")
              .putBoolean("pCountsKnown", true)
              .putInt("ready", 2)
              .putInt("total", 5)
              .putInt("failed", 1)
              .commit(),
          "commit");
      JobState value = JobState.read(p, "p", false, true);
      require(
          value.kind == JobState.Kind.COMPLETE
              && value.updatedAt == 123456
              && value.countsKnown
              && value.ready == 2
              && value.total == 5
              && value.failed == 1
              && "legacy preserved".equals(p.getString("state", "")),
          "round trip");
      return "PASS isolated SharedPreferences: empty, commit, round trip and legacy message.\n";
    } finally {
      p.edit().clear().commit();
      context.deleteSharedPreferences(file);
    }
  }

  private static void require(boolean value, String message) {
    if (!value) throw new AssertionError(message);
  }
}
