package jp.nano.rawgallery;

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
    this(state, browsing, true, false, -1, 0);
  }

  final boolean charging, transferring;
  final int added;
  final long elapsedMs;

  DashboardObservation(
      JobState state,
      boolean browsing,
      boolean charging,
      boolean transferring,
      int added,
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
        elapsedMs);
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
      long elapsedMs) {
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
    this.elapsedMs = elapsedMs;
  }

  static DashboardObservation empty() {
    return new DashboardObservation(
        JobState.Kind.UNKNOWN, false, 0, 0, 0, 0, false, false, true, false, -1, 0);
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
        elapsedMs);
  }

  boolean old() {
    return readFailed || kind == JobState.Kind.UNKNOWN && at > 0;
  }

  String count(int n) {
    return known ? NumberFormat.getIntegerInstance(Locale.JAPAN).format(n) : "—";
  }

  static String[] fields(int index) {
    return index == 1 ? new String[] {"準備済み", "対象"} : new String[] {"準備済み", "対象", "失敗"};
  }

  String value(int index, int field) {
    return index == 1 ? count(field == 0 ? ready : total) : "—";
  }

  String cardDescription(int index, String name) {
    String s = name + "。この工程だけの状態は記録されていません。";
    String[] labels = fields(index);
    for (int n = 0; n < labels.length; n++) s += labels[n] + "、" + spokenValue(index, n) + "。";
    return s
        + (index == 1
            ? (at > 0 ? (old() ? "前回の観測時刻、" : "観測時刻、") + time() : "時刻の記録はありません")
            : "時刻の記録はありません");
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
    if (kind == JobState.Kind.COMPLETE) return "準備完了";
    if (kind == JobState.Kind.PARTIAL) return "一部失敗";
    if (kind == JobState.Kind.FAILED) return "失敗";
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

  private String runLabel() {
    return kind == JobState.Kind.RUNNING && !readFailed ? "今回" : "前回";
  }

  private String rate() {
    if (elapsedMs < 1000 || added <= 0) return "";
    double perMinute = added * 60000.0 / elapsedMs;
    return perMinute < 0.05 ? "0.1枚未満" : String.format(Locale.JAPAN, "%.1f枚", perMinute);
  }

  String progress() {
    if (added < 0) return "";
    String rate = rate();
    return runLabel()
        + " +"
        + count(added)
        + "枚"
        + (rate.isEmpty() ? "" : "　" + rate.replace("枚", "枚/分"));
  }

  String timestamp() {
    return at > 0 ? (old() ? "前回の記録 " : "最終更新 ") + time() : "更新時刻は未記録";
  }

  String jobDescription() {
    String result = "共通の準備ジョブ。" + status() + "。";
    if (readFailed) result += "処理の失敗ではありません。";
    if (known) {
      result += "表示用プレビューは対象" + count(total) + "枚のうち" + count(ready) + "枚を準備済み。";
      if (failed > 0) result += "仮画像を含む失敗" + count(failed) + "件。準備済みと重なることがあります。";
    } else result += "件数の記録はありません。";
    if (added >= 0) {
      result += runLabel() + "、追加" + count(added) + "枚。";
      if (!rate().isEmpty()) result += "1分あたり" + rate() + "。";
    }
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
    b.putLong("elapsedMs", elapsedMs);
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
          b.getLong("elapsedMs"));
    } catch (IllegalArgumentException e) {
      return empty();
    }
  }
}
