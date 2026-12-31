package jp.nano.rawgallery;

import android.content.SharedPreferences;
import android.os.Bundle;
import java.text.NumberFormat;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Saved job observations only: no per-photo lookup and no inferred per-stage result. */
final class DashboardObservation {
  final JobState.Kind kind;
  final boolean known, browsing, readFailed;
  final int ready, total, failed;
  final long at;

  DashboardObservation(JobState state, boolean browsing) {
    this(state, browsing, true, false, -1, 0, 0);
  }

  final boolean charging, transferring;
  final boolean thermal, lowSpace, sourceUnavailable, inventory;
  final Stage placeholder, analysis;
  final int added;
  final long periodStart, elapsedMs;

  DashboardObservation(
      JobState state,
      boolean browsing,
      boolean charging,
      boolean transferring,
      int added,
      long periodStart,
      long elapsedMs) {
    this(
        state.kind,
        state.countsKnown,
        state.ready,
        state.total,
        state.failed,
        state.updatedAt,
        browsing,
        false,
        charging,
        transferring,
        added,
        periodStart,
        elapsedMs,
        false,
        false,
        false,
        false,
        Stage.UNKNOWN,
        Stage.UNKNOWN);
  }

  DashboardObservation(
      JobState state,
      boolean browsing,
      boolean charging,
      boolean transferring,
      boolean thermal,
      SharedPreferences prefs) {
    this(state, browsing, charging, transferring, thermal, prefs, false);
  }

  DashboardObservation(
      JobState state,
      boolean browsing,
      boolean charging,
      boolean transferring,
      boolean thermal,
      SharedPreferences prefs,
      boolean inventory) {
    this(
        state.kind,
        state.countsKnown,
        state.ready,
        state.total,
        state.failed,
        state.updatedAt,
        browsing,
        false,
        charging,
        transferring,
        delta(state.ready, prefs.getInt("periodPreviews", -1)),
        prefs.getLong("periodStart", 0),
        prefs.getLong("periodActiveMs", 0),
        thermal,
        prefs.getBoolean("lowSpace", false),
        prefs.getBoolean("sourceUnavailable", false),
        inventory,
        new Stage(
            prefs.getInt("placeholderReady", -1),
            state.total,
            delta(prefs.getInt("placeholderReady", -1), prefs.getInt("periodPlaceholders", -1))),
        new Stage(
            prefs.getInt("analysisReady", -1),
            prefs.getInt("analysisTotal", -1),
            delta(prefs.getInt("analysisReady", -1), prefs.getInt("periodAnalyses", -1))));
  }

  private static int delta(int current, int initial) {
    return initial >= 0 && initial <= current ? current - initial : -1;
  }

  record Stage(int ready, int total, int added) {
    static final Stage UNKNOWN = new Stage(-1, -1, -1);

    Stage {
      if (ready < 0 || total < ready) ready = total = -1;
      if (added < 0 || added > ready) added = -1;
    }
  }

  private DashboardObservation(
      JobState.Kind kind,
      boolean known,
      int ready,
      int total,
      int failed,
      long at,
      boolean browsing,
      boolean readFailed,
      boolean charging,
      boolean transferring,
      int added,
      long periodStart,
      long elapsedMs,
      boolean thermal,
      boolean lowSpace,
      boolean sourceUnavailable,
      boolean inventory,
      Stage placeholder,
      Stage analysis) {
    this.kind = kind;
    this.known = known;
    this.ready = ready;
    this.total = total;
    this.failed = failed;
    this.at = at;
    this.browsing = browsing;
    this.readFailed = readFailed;
    this.charging = charging;
    this.transferring = transferring;
    this.added = known && added >= 0 && added <= ready ? added : -1;
    this.periodStart = periodStart;
    this.elapsedMs = elapsedMs;
    this.thermal = thermal;
    this.lowSpace = lowSpace;
    this.sourceUnavailable = sourceUnavailable;
    this.inventory = inventory;
    this.placeholder = known ? placeholder : Stage.UNKNOWN;
    this.analysis = known && analysis.total <= total ? analysis : Stage.UNKNOWN;
  }

  static DashboardObservation empty() {
    return new DashboardObservation(
        JobState.Kind.UNKNOWN,
        false,
        0,
        0,
        0,
        0,
        false,
        false,
        true,
        false,
        -1,
        0,
        0,
        false,
        false,
        false,
        false,
        Stage.UNKNOWN,
        Stage.UNKNOWN);
  }

  DashboardObservation unreadable() {
    return new DashboardObservation(
        kind,
        known,
        ready,
        total,
        failed,
        at,
        browsing,
        true,
        charging,
        transferring,
        added,
        periodStart,
        elapsedMs,
        thermal,
        lowSpace,
        sourceUnavailable,
        inventory,
        placeholder,
        analysis);
  }

  boolean old() {
    return inventory || readFailed || kind == JobState.Kind.UNKNOWN && at > 0;
  }

  String count(int n) {
    return known ? NumberFormat.getIntegerInstance(Locale.JAPAN).format(n) : "—";
  }

  Stage stage(int index) {
    return switch (index) {
      case 0 -> placeholder;
      case 1 -> known ? new Stage(ready, total, added) : Stage.UNKNOWN;
      case 2 -> analysis;
      default -> throw new IllegalArgumentException("stage");
    };
  }

  static String[] fields(int index) {
    return new String[] {index == 2 ? "解析済み" : "準備済み", "対象"};
  }

  String value(int index, int field) {
    Stage stage = stage(index);
    return stage.ready < 0 ? "—" : count(field == 0 ? stage.ready : stage.total);
  }

  long stageTime(int index) {
    return index == 1 || stage(index).ready >= 0 ? at : 0;
  }

  String cardDescription(int index, String name) {
    String s = name + "。" + stageStatus(index) + "。";
    String[] labels = fields(index);
    for (int n = 0; n < labels.length; n++) s += labels[n] + "、" + spokenValue(index, n) + "。";
    String progress = spokenProgress(index);
    return s
        + (progress.isEmpty() ? "" : progress + "。")
        + (stageTime(index) > 0 ? (old() ? "前回の観測時刻、" : "観測時刻、") + time() : "時刻の記録はありません");
  }

  String spokenProgress(int index) {
    return spokenProgress(stageProgress(index));
  }

  static String spokenProgress(String progress) {
    return progress.replace("枚/分", "枚毎分").replace("〜", "から").replace("\n", "まで、");
  }

  String spokenValue(int index, int field) {
    String count = value(index, field);
    return count.equals("—") ? "未計測" : count + (old() ? "、前回の観測値" : "");
  }

  String time() {
    return at > 0 ? new SimpleDateFormat("HH:mm", Locale.JAPAN).format(new Date(at)) : "—";
  }

  String stateKey() {
    return kind + ":" + status();
  }

  String status() {
    if (readFailed) return "更新できませんでした";
    if (inventory) return "対象の写真を確認中";
    if (kind == JobState.Kind.COMPLETE) return "準備完了";
    if (kind == JobState.Kind.PARTIAL) return "一部失敗";
    if (kind == JobState.Kind.FAILED) return "失敗";
    if (kind == JobState.Kind.PAUSED && sourceUnavailable) return "原本を開けず一時停止";
    if (thermal) return "発熱のため一時停止";
    if (kind == JobState.Kind.PAUSED && lowSpace) return "空き容量不足で一時停止";
    if (!charging) return "充電待ち";
    if (transferring) return "取り込み・転送中のため一時停止";
    if (browsing) return "閲覧中のため一時停止";
    return switch (kind) {
      case RUNNING -> known ? "準備中" : "対象の写真を確認中";
      case WAITING -> "待機中";
      case PAUSED -> "一時停止中";
      case AUTH_REQUIRED -> "ログインが必要です";
      default -> "状況不明";
    };
  }

  private String interval() {
    var date = new SimpleDateFormat("M/d", Locale.JAPAN);
    Date start = new Date(periodStart), end = new Date(at);
    var clock = new SimpleDateFormat("HH:mm:ss", Locale.JAPAN);
    String from = date.format(start) + " " + clock.format(start);
    String until = date.format(start).equals(date.format(end)) ? "" : date.format(end) + " ";
    return from + "〜" + until + clock.format(end);
  }

  private String rate(int added) {
    if (elapsedMs < 1000 || added <= 0) return "";
    double perMinute = added * 60000.0 / elapsedMs;
    return perMinute < 0.05 ? "0.1枚未満" : String.format(Locale.JAPAN, "%.1f枚", perMinute);
  }

  String stageStatus(int index) {
    Stage stage = stage(index);
    if (readFailed) return "更新できませんでした";
    if (stage.ready < 0) return "未計測";
    if (old()) return "前回の記録";
    if (stage.total == 0) return "対象なし";
    if (stage.ready == stage.total) return index == 2 ? "すべて解析済み" : "すべて準備済み";
    if (kind == JobState.Kind.COMPLETE || kind == JobState.Kind.PARTIAL) return "未処理の写真があります";
    if (index == 2 && active()) return "解析中";
    return status();
  }

  private boolean active() {
    return kind == JobState.Kind.RUNNING
        && !old()
        && charging
        && !thermal
        && !transferring
        && !browsing;
  }

  String stageProgress(int index) {
    Stage stage = stage(index);
    if (stage.total <= 0) return "";
    if (stage.added < 0) return "処理枚数は未計測";
    if (periodStart <= 0 || periodStart > at || elapsedMs < 0 || elapsedMs > at - periodStart)
      return "計測期間は不明";
    String line = interval() + "\n" + count(stage.added) + "枚処理";
    String speed = rate(stage.added);
    if (!speed.isEmpty()) line += "　" + speed.replace("枚", "枚/分");
    if (old() || stage.ready == stage.total) return line;
    if (!active()) return line + "　残り時間は未定";
    long age = System.currentTimeMillis() - at;
    if (age < 0 || age >= 30000) return line + "　残り時間は未定";
    if (elapsedMs < 10000 || stage.added < 3) return line + "　残り時間を計算中";
    return line
        + "　残り約"
        + PhotoReviewTime.duration(stage.total - stage.ready, elapsedMs, stage.added)
        + (failed > 0 ? "（再試行の時間は未定）" : "");
  }

  String timestamp() {
    return at > 0 ? (old() ? "前回の記録 " : "最終更新 ") + time() : "更新時刻は未記録";
  }

  String jobDescription() {
    String result = "共通の準備ジョブ。" + status() + "。";
    if (readFailed) result += "処理の失敗ではありません。";
    if (known) {
      if (old()) result += "前回の記録では、";
      result += "対象" + count(total) + "枚。";
      if (failed > 0) result += "失敗" + count(failed) + "件。準備済みと重なることがあります。";
    } else result += "枚数は未計測です。";
    return result + timestamp() + "。";
  }

  Bundle save() {
    Bundle b = new Bundle();
    b.putString("kind", kind.name());
    b.putBoolean("known", known);
    b.putInt("ready", ready);
    b.putInt("total", total);
    b.putInt("failed", failed);
    b.putLong("at", at);
    b.putBoolean("browsing", browsing);
    b.putBoolean("readFailed", readFailed);
    b.putBoolean("charging", charging);
    b.putBoolean("transferring", transferring);
    b.putInt("added", added);
    b.putLong("periodStart", periodStart);
    b.putLong("elapsedMs", elapsedMs);
    b.putBoolean("thermal", thermal);
    b.putBoolean("lowSpace", lowSpace);
    b.putBoolean("sourceUnavailable", sourceUnavailable);
    b.putBoolean("inventory", inventory);
    b.putInt("placeholderReady", placeholder.ready);
    b.putInt("placeholderAdded", placeholder.added);
    b.putInt("analysisReady", analysis.ready);
    b.putInt("analysisTotal", analysis.total);
    b.putInt("analysisAdded", analysis.added);
    return b;
  }

  static DashboardObservation restore(Bundle b) {
    if (b == null) return empty();
    try {
      return new DashboardObservation(
          JobState.Kind.valueOf(b.getString("kind", "UNKNOWN")),
          b.getBoolean("known"),
          b.getInt("ready"),
          b.getInt("total"),
          b.getInt("failed"),
          b.getLong("at"),
          b.getBoolean("browsing"),
          b.getBoolean("readFailed"),
          b.getBoolean("charging", true),
          b.getBoolean("transferring"),
          b.getInt("added", -1),
          b.getLong("periodStart"),
          b.getLong("elapsedMs"),
          b.getBoolean("thermal"),
          b.getBoolean("lowSpace"),
          b.getBoolean("sourceUnavailable"),
          b.getBoolean("inventory"),
          new Stage(
              b.getInt("placeholderReady", -1),
              b.getInt("total"),
              b.getInt("placeholderAdded", -1)),
          new Stage(
              b.getInt("analysisReady", -1),
              b.getInt("analysisTotal", -1),
              b.getInt("analysisAdded", -1)));
    } catch (IllegalArgumentException e) {
      return empty();
    }
  }
}
