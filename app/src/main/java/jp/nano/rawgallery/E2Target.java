package jp.nano.rawgallery;

import android.content.ContentUris;
import android.content.Context;
import android.os.StatFs;
import android.provider.MediaStore;
import java.io.InterruptedIOException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.E2TargetPlan.Pin;
import jp.nano.rawgallery.E2TargetStore.Run;

/** An explicit, finite request. The recurring cleanup preference is never consulted or changed. */
final class E2Target {
  private E2Target() {}

  enum Phase {
    WAITING,
    RUNNING,
    PAUSED,
    BLOCKED,
    COMPLETE,
    CANCELLED
  }

  record Estimate(
      long total,
      long free,
      long target,
      long bytes,
      int count,
      long first,
      long last,
      String volume,
      String bucket,
      int days) {}

  record Status(
      String id,
      Phase phase,
      String message,
      int percent,
      long free,
      long target,
      int done,
      int count,
      long bytes,
      long limit,
      long remainingMillis,
      long day,
      boolean unresolved) {}

  static final class Proposal {
    final String volume, bucket, epoch;
    final ZoneId zone;
    final int days;
    final List<Pin> pins;
    private final long total, free;
    private final long[] prefix;

    Proposal(
        String volume,
        String epoch,
        String bucket,
        ZoneId zone,
        int days,
        long total,
        long free,
        List<Pin> pins) {
      this.volume = volume;
      this.epoch = epoch;
      this.bucket = bucket;
      this.zone = zone;
      this.days = days;
      this.total = total;
      this.free = free;
      this.pins = List.copyOf(pins);
      prefix = E2TargetPlan.prefix(this.pins);
    }

    Estimate preview(int percent) {
      long target = E2TargetPlan.goal(total, percent);
      int count = E2TargetPlan.limit(prefix, target - free);
      return new Estimate(
          total,
          free,
          target,
          prefix[count],
          count,
          count == 0 ? 0 : pins.get(0).taken(),
          count == 0 ? 0 : pins.get(count - 1).taken(),
          volume,
          bucket,
          days);
    }
  }

  static Proposal prepare(Context c, BooleanSupplier stopped) throws Exception {
    var space = new E2Space(c, true);
    String epoch = epoch(c, space.volume);
    var items = space.allDates(stopped);
    List<Pin> list = new ArrayList<>(items.size());
    try (var records = E2Settings.openRecords(c)) {
      for (var item : items) {
        if (stopped.getAsBoolean() || Thread.currentThread().isInterrupted())
          throw new InterruptedIOException();
        var receipt = records.get(item.key());
        if (receipt == null
            || !"verified".equals(receipt.optString("state"))
            || !space.bucket.equals(receipt.optString("bucket"))
            || !epoch.equals(item.candidate().version())
            || !item.key().equals(receipt.optString("key"))
            || receipt.optString("version").isBlank()
            || receipt.optString("sha").length() != 64
            || item.gallery().size != receipt.optLong("size")
            || E2Cleanup.recentlyRestored(c, receipt.getString("sha"), space.days)) continue;
        var candidate = item.candidate();
        list.add(
            new Pin(
                item.key(),
                item.date(),
                item.gallery().size,
                receipt.getString("version"),
                receipt.getString("sha"),
                ContentUris.parseId(candidate.photo().uri),
                candidate.generation()));
      }
    }
    var cap = measure(c, space.volume, epoch, space.bucket, space.zone.getId(), space.days);
    return new Proposal(
        space.volume, epoch, space.bucket, space.zone, space.days, cap.total(), cap.free(), list);
  }

  private static String epoch(Context c, String volume) throws Exception {
    if (PhotoStorage.PRIMARY.equals(volume)
        || !volume.equals(PhotoStorage.selected(c))
        || PhotoStorage.directoryIfWritable(c, volume) == null)
      throw new E2Space.Problem("保存先の外部ストレージを接続してください。");
    var epoch = MediaStore.getVersion(c, volume);
    if (epoch == null || epoch.isBlank()) throw new E2Space.Problem("保存先の写真の記録を確認できません。");
    return epoch;
  }

  static StorageUsage.Space measure(
      Context c, String volume, String epoch, String bucket, String zone, int days)
      throws Exception {
    if (!epoch.equals(epoch(c, volume))
        || bucket.isEmpty()
        || !bucket.equals(E2Settings.configuredBucket(c))
        || !zone.equals(ZoneId.systemDefault().getId())
        || days != E2Cleanup.days(c))
      throw new E2Space.Problem("保存先、保管先または撮影日の条件が変わりました。対象を確認し直してください。");
    var fs = new StatFs(PhotoStorage.requireWritable(c, volume).getAbsolutePath());
    var result = new StorageUsage.Space(fs.getTotalBytes(), fs.getAvailableBytes());
    if (!result.known()) throw new E2Space.Problem("保存先の空き容量を確認できません。");
    return result;
  }

  private static final Object controls = new Object();

  private static String fresh() {
    return UUID.randomUUID().toString();
  }

  static void start(Context c, Proposal proposal, int percent) throws Exception {
    synchronized (controls) {
      var e = proposal.preview(percent);
      var size =
          measure(c, e.volume(), proposal.epoch, e.bucket(), proposal.zone.getId(), e.days());
      if (size.total() != e.total() || size.free() >= e.target())
        throw new E2Space.Problem("空き容量が変わりました。もう一度確認してください。");
      try (var store = new E2TargetStore(c)) {
        String id = fresh();
        store.create(id, proposal, percent);
        schedule(c, store, id, e.bytes());
      }
    }
  }

  private static void schedule(Context c, E2TargetStore store, String id, long bytes) {
    try {
      if (E2TargetJob.schedule(c, id, bytes)) {
        E2TargetJob.summary(c);
        return;
      }
    } catch (RuntimeException unavailable) {
      DiagnosticLog.exception("e2_target.schedule", "unavailable", unavailable);
    }
    store.transition(id, Phase.PAUSED, "開始できませんでした。画面を開いて再開してください。", null, E2TargetStore.ACTIVE);
    E2TargetJob.summary(c);
  }

  static void pause(Context c, String id) throws Exception {
    stop(c, id, Phase.PAUSED, "一時停止中");
  }

  static void cancel(Context c, String id) throws Exception {
    stop(c, id, Phase.CANCELLED, "今回の解放を中止しました");
  }

  private static void stop(Context c, String id, Phase phase, String message) throws Exception {
    synchronized (controls) {
      try (var store = new E2TargetStore(c)) {
        synchronized (E2Settings.DESTINATION_LOCK) {
          if (!store.transition(
              id,
              phase,
              message,
              null,
              phase == Phase.PAUSED
                  ? E2TargetStore.ACTIVE
                  : " AND phase IN ('WAITING','RUNNING','PAUSED')")) return;
          E2TargetRun.stop(id);
        }
        E2TargetJob.cancel(c, id);
        E2TargetJob.summary(c);
      }
    }
  }

  static void resume(Context c, String id) throws Exception {
    synchronized (controls) {
      try (var store = new E2TargetStore(c)) {
        Run r = store.read();
        if (r == null || !id.equals(r.token()) || r.finished() || r.runnable() && !orphan(c, r))
          return;
        var next = fresh();
        if (store.transition(
            id, Phase.WAITING, "再開を待っています", next, " AND phase IN ('WAITING','RUNNING','PAUSED')"))
          schedule(c, store, next, r.limit() - r.bytes());
      }
    }
  }

  static void dismiss(Context c, String id) throws Exception {
    synchronized (controls) {
      try (var store = new E2TargetStore(c)) {
        store.dismiss(id);
        E2TargetJob.summary(c);
      }
    }
  }

  private static boolean orphan(Context c, Run r) {
    return !E2TargetRun.active(r.token()) && !r.token().equals(E2TargetJob.token(c));
  }

  static Status status(Context c) throws Exception {
    try (var store = new E2TargetStore(c)) {
      var r = store.read();
      if (r == null) return null;
      if (r.runnable()) {
        var active = E2TargetRun.progress(r.token());
        if (active != null) return active;
        if (orphan(c, r)) return status(r, Phase.PAUSED, "処理が中断されました。再開できます。", 0);
        String wait = E2TargetJob.waiting(c);
        return status(r, Phase.WAITING, wait == null ? "Androidの実行待ち" : wait, 0);
      }
      if (r.finished() && r.pending()) {
        try {
          E2TargetRun.accountStopped(c, store, r);
          r = store.read();
          if (r == null) return null;
        } catch (Exception unavailable) {
          String reason =
              unavailable instanceof E2Space.Problem
                  ? unavailable.getMessage()
                  : "カードの接続とアクセス権限を確認してください。";
          return status(r, r.phase(), r.message() + "\n解放結果が未確認の写真が1枚あります。" + reason, 0);
        }
      }
      return status(r, r.phase(), r.message(), 0);
    }
  }

  static Status status(Run r, Phase phase, String message, long day) {
    long remaining =
        phase == Phase.RUNNING
            ? E2TargetPlan.remaining(r.elapsed(), r.bytes(), r.limit(), r.free(), r.goal())
            : -1;
    return new Status(
        r.token(),
        phase,
        message,
        r.percent(),
        r.free(),
        r.goal(),
        r.done(),
        r.count(),
        r.bytes(),
        r.limit(),
        remaining,
        day,
        r.pending() && r.finished());
  }

  static boolean execute(Context c, String token, BooleanSupplier stopped, E2Space.Remote remote)
      throws Exception {
    return E2TargetRun.execute(c, token, stopped, remote);
  }
}
