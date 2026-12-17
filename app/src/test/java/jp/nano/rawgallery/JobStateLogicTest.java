package jp.nano.rawgallery;

import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import org.junit.jupiter.api.Test;

final class JobStateLogicTest {
  private static SharedPreferences preferences() {
    var data = new HashMap<String, Object>();
    var pending = new HashMap<String, Object>();
    var loader = JobStateLogicTest.class.getClassLoader();
    var editor =
        (SharedPreferences.Editor)
            Proxy.newProxyInstance(
                loader,
                new Class<?>[] {SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                  switch (method.getName()) {
                    case "putString", "putLong", "putInt", "putBoolean":
                      pending.put((String) args[0], args[1]);
                      return proxy;
                    case "commit":
                      data.putAll(pending);
                      pending.clear();
                      return true;
                    default:
                      throw new AssertionError(method.getName());
                  }
                });
    return (SharedPreferences)
        Proxy.newProxyInstance(
            loader,
            new Class<?>[] {SharedPreferences.class},
            (proxy, method, args) -> {
              switch (method.getName()) {
                case "edit":
                  return editor;
                case "contains":
                  return data.containsKey(args[0]);
                case "getString", "getLong", "getInt", "getBoolean":
                  return data.getOrDefault(args[0], args[1]);
                default:
                  throw new AssertionError(method.getName());
              }
            });
  }

  @Test
  void stateCodesAndCounts() {
    SharedPreferences p = preferences();
    require(JobState.read(p, "p", false, true).kind == JobState.Kind.UNKNOWN, "empty state");
    p.edit()
        .putString("state", "準備できました")
        .putString("syncStatus", "完了")
        .putInt("ready", 0)
        .putInt("total", 0)
        .putInt("failed", 0)
        .commit();
    require(!JobState.read(p, "p", false, true).countsKnown, "legacy zero isn't measured");
    long at = 123456;
    for (JobState.Kind kind : JobState.Kind.values()) {
      JobState.write(p.edit(), "p", kind, at)
          .putBoolean("pCountsKnown", true)
          .putInt("ready", 2)
          .putInt("total", 5)
          .putInt("failed", 1)
          .putString("state", "legacy preserved")
          .commit();
      JobState value = JobState.read(p, "p", true, true);
      require(value.kind == kind, "round trip " + kind);
      if (kind != JobState.Kind.UNKNOWN)
        require(
            value.countsKnown
                && value.ready == 2
                && value.total == 5
                && value.failed == 1
                && value.updatedAt == at,
            "snapshot " + kind);
      require("legacy preserved".equals(p.getString("state", "")), "legacy message");
    }
    JobState.write(p.edit(), "p", JobState.Kind.RUNNING, at).commit();
    JobState ended = JobState.read(p, "p", false, true);
    require(ended.kind == JobState.Kind.UNKNOWN && ended.countsKnown, "stale running");
    p.edit().putString("pStateCode", "future-code").commit();
    require(
        JobState.read(p, "p", true, true).kind == JobState.Kind.UNKNOWN
            && !JobState.read(p, "p", true, true).countsKnown,
        "future code");
    JobState.write(p.edit(), "p", JobState.Kind.FAILED, at)
        .putBoolean("pCountsKnown", false)
        .commit();
    require(!JobState.read(p, "p", false, true).countsKnown, "failed scan is unmeasured");
    JobState.write(p.edit(), "p", JobState.Kind.COMPLETE, at)
        .putBoolean("pCountsKnown", true)
        .putInt("ready", 0)
        .putInt("total", 0)
        .putInt("failed", 0)
        .commit();
    require(JobState.read(p, "p", false, true).countsKnown, "measured empty");
    require(!JobState.read(p, "p", false, false).countsKnown, "sync totals unknown");
    p.edit().putInt("ready", 2).putInt("total", 1).commit();
    require(!JobState.read(p, "p", false, true).countsKnown, "invalid counts");
    p.edit().putLong("pStateAt", 0).commit();
    require(JobState.read(p, "p", true, true).kind == JobState.Kind.UNKNOWN, "no timestamp");
  }

  private static void require(boolean value, String message) {
    if (!value) throw new AssertionError(message);
  }
}
