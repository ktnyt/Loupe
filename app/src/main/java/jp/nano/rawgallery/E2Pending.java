package jp.nano.rawgallery;

import android.content.Context;
import android.net.ConnectivityManager;
import android.provider.MediaStore;
import android.text.format.Formatter;
import java.io.IOException;
import java.util.List;
import java.util.Set;

/** Local snapshot of automatic backup receipts. Never reads originals or contacts e2. */
final class E2Pending {
  private E2Pending() {}

  private static final DiagnosticExecutor inventory = new DiagnosticExecutor("E2Pending", 1);

  // A transfer may change receipts continuously. Avoid a full sweep on every app switch.
  private static final long RECOUNT_INTERVAL_MS = 60_000;

  // Serialize requests across screen recreation. Only the display summary is cached.
  static void request(
      Context context,
      String bucket,
      boolean force,
      java.util.function.BiConsumer<String, Boolean> show) {
    inventory.execute(
        () -> {
          if (!allowed(context, bucket)) {
            show.accept("集計には写真・動画とオリジナルの読み取り許可が必要です", true);
            return;
          }
          var cache = context.getSharedPreferences("e2_inventory_v1", Context.MODE_PRIVATE);
          String volume = PhotoStorage.selected(context);
          String previous =
              bucket.equals(cache.getString("bucket", ""))
                      && volume.equals(cache.getString("volume", ""))
                  ? cache.getString("summary", "")
                  : "";
          if (!previous.isEmpty()) show.accept(previous, false);
          String before = stamp(context, bucket, volume);
          android.util.Log.i("LoupeVideo","stamp available="+(before!=null)+" unchanged="+java.util.Objects.equals(before,cache.getString("stamp",""))+" generation="+MediaStore.getGeneration(context,"external_primary")+" force="+force);
          if (!force
              && !previous.isEmpty()
              && before != null
              && before.equals(cache.getString("stamp", ""))) {
            show.accept(previous, true);
            return;
          }
          long age = System.currentTimeMillis() - cache.getLong("at", 0);
          if (!force
              && !previous.isEmpty()
              && age >= 0
              && age < RECOUNT_INTERVAL_MS
              && mounted(context).equals(cache.getStringSet("mounted", null))) {
            show.accept(previous + "\n前回の集計です。最新の内訳は再集計で確認できます。", true);
            return;
          }
          if (!previous.isEmpty()) show.accept(previous + "\n更新中…", false);
          Set<String> volumes = mounted(context);
          Result result = read(context, bucket);
          if (!allowed(context, bucket) || !volume.equals(PhotoStorage.selected(context))) {
            show.accept("保存先か権限が変わりました。再集計してください", true);
            return;
          }
          if (!result.valid) {
            cache.edit().remove("stamp").remove("at").apply();
            show.accept((previous.isEmpty() ? "" : previous + "\n") + result.text, true);
            return;
          }
          String time =
              android.text.format.DateFormat.format("yyyy/MM/dd HH:mm", System.currentTimeMillis())
                  .toString();
          String summary = context.getString(R.string.e2_pending_time, result.text, time);
          String stable =
              before != null && before.equals(stamp(context, bucket, volume)) ? before : null;
          cache
              .edit()
              .putLong("at", System.currentTimeMillis())
              .putStringSet("mounted", volumes)
              .putString("bucket", bucket)
              .putString("volume", volume)
              .putString("summary", summary)
              .putString("stamp", stable)
              .apply();
          show.accept(summary, true);
        });
  }

  private static Set<String> mounted(Context context) {
    try {
      return MediaStore.getExternalVolumeNames(context);
    } catch (RuntimeException unavailable) {
      return Set.of();
    }
  }

  private static boolean allowed(Context context, String bucket) {
    return !bucket.isEmpty()
        && bucket.equals(E2Settings.configuredBucket(context))
        && E2Settings.hasMediaAccess(context);
  }

  private static String stamp(Context context, String bucket, String volume) {
    try (ArchiveStore records = E2Settings.openRecords(context)) {
      String media = E2AutoSync.mediaStamp(context, bucket);
      return media == null ? null : media + ":" + volume + ":" + records.indexRevision();
    } catch (RuntimeException unavailable) {
      return null;
    }
  }

  private record Result(String text, boolean valid) {}

  // Temporary recording harness. The UI and aggregation use the current release implementation.
  static volatile List<E2AutoSync.Candidate> sample;
  static volatile Set<String> receipts;
  static final java.util.concurrent.atomic.AtomicInteger starts =
      new java.util.concurrent.atomic.AtomicInteger();

  private static Result read(Context context, String bucket) {
    if (sample != null
        && "ranchu".equals(android.os.Build.HARDWARE)
        && "sample-photos".equals(bucket)) {
      int n = starts.incrementAndGet();
      long start = android.os.SystemClock.elapsedRealtime();
      android.util.Log.i("LoupeVideo", "inventory start " + n);
      try {
        return new Result(summary(context, sample, receipts, bucket, "abcd-1234", "SDカード", true),true);
      } catch (IOException e) {
        throw new IllegalStateException(e);
      } finally {
        android.util.Log.i(
            "LoupeVideo",
            "inventory end "
                + n
                + " elapsed ms "
                + (android.os.SystemClock.elapsedRealtime() - start));
      }
    }
    try (ArchiveStore records = E2Settings.openRecords(context)) {
      String volume = PhotoStorage.selected(context);
      Set<String> mounted = MediaStore.getExternalVolumeNames(context);
      List<E2AutoSync.Candidate> candidates = E2AutoSync.candidates(context);
      String summary =
          summary(
              context,
              candidates,
              records.verifiedKeys(),
              bucket,
              volume,
              PhotoStorage.label(context, volume),
              mounted.contains(volume));
      if (!mounted.equals(MediaStore.getExternalVolumeNames(context))
          || !volume.equals(PhotoStorage.selected(context))
          || !E2Settings.hasMediaAccess(context))
        return new Result("保存先か権限が変わりました。再集計してください", false);
      return new Result(summary, true);
    } catch (Exception unavailable) {
      return new Result("集計できません。SDカードの接続と写真・動画の読み取り権限を確認して再集計してください", false);
    }
  }

  static String summary(
      Context context,
      List<E2AutoSync.Candidate> candidates,
      Set<String> verified,
      String bucket,
      String volume,
      String label,
      boolean mounted)
      throws IOException {
    Totals all = new Totals();
    Totals selected = new Totals();
    Totals raw = new Totals();
    for (var candidate : candidates) {
      if (Thread.currentThread().isInterrupted()) throw new IOException("集計を中断しました");
      // The worker hashes the original when generation is absent. Metadata cannot confirm it.
      boolean unknown = candidate.generation() <= 0;
      if (!unknown
          && verified.contains(
              E2AutoSync.key(candidate, bucket, Long.toString(candidate.generation())))) continue;
      var photo = candidate.photo();
      all.add(photo.size, unknown);
      if (volume.equals(candidate.volume())) {
        selected.add(photo.size, unknown);
        if (!photo.isJpeg() && !photo.isVideo()) raw.add(photo.size, unknown);
      }
    }
    String detail = "未同期 " + all.format(context);
    if (mounted) {
      detail += "\n" + label + "の未同期 " + selected.format(context);
      detail += "\nうちRAW " + raw.format(context);
      if (selected.rows == 0
          && selected.unknown == 0
          && candidates.stream().noneMatch(item -> volume.equals(item.volume())))
        detail += "\nこの保存先に同期対象のファイルは見つかりません";
    } else detail += "\n" + label + "は未接続のため集計対象外です";
    if (all.unknown > 0) detail += "\n変更履歴がないファイルは同期時に内容を照合します";
    return detail + "\n端末とSDカードのうち、Androidのメディア一覧にあるRAW・JPEG・動画が対象です。フォルダからだけ読めるファイルは含みません。";
  }

  private static final class Totals {
    int rows, unknown, noSize;
    long bytes;

    void add(long size, boolean unknownRevision) {
      if (unknownRevision) {
        unknown++;
        return;
      }
      rows++;
      if (size > 0) bytes = Math.addExact(bytes, size);
      else noSize++;
    }

    String format(Context context) {
      String amount = rows + "件";
      if (rows > noSize) amount += " · " + Formatter.formatShortFileSize(context, bytes);
      if (noSize > 0) amount += "（容量不明 " + noSize + "件）";
      if (unknown > 0) amount += " · 同期状況不明 " + unknown + "件";
      return amount;
    }
  }

  static String reason(Context context, JobState state, boolean showFailure) {
    if (!E2Settings.hasMediaAccess(context)) return "Android設定で写真・動画とオリジナルの読み取りを許可してください";
    if (state.kind == JobState.Kind.AUTH_REQUIRED) return "一時停止して保存先の接続設定を確認してください";
    String failure = "";
    if (showFailure
        && (state.kind == JobState.Kind.FAILED || state.kind == JobState.Kind.PARTIAL)) {
      String step = E2AutoSync.state(context).getString("syncStep", "");
      failure =
          switch (step) {
            case "CONNECTION" -> "IDrive e2 に接続できません。通信と接続設定を確認してください";
            case "INVENTORY", "VALIDATE" -> "同期対象を確認できません。SDカードの接続と読み取り権限を確認してください";
            case "CATALOG_BEFORE", "CATALOG_AFTER", "CATALOG_FAILED" ->
                "復元一覧を更新できません。通信と保存先を確認してください";
            case "LOW_SPACE" -> E2Archive.LOW_SPACE_MESSAGE;
            case "EMPTY_SOURCE" ->
                "0バイトの原本は保管できません。元のカードや別の保存先を確認してください。写真・動画の変更時、定期確認時、または「今すぐ同期」で再確認します。";
            case "SAVE" -> "進捗を保存できません。端末の空き容量を確認してください";
            default -> "バックアップに失敗しました。オリジナルを開けるか、通信と空き容量を確認してください";
          };
    }
    if (!E2SyncJob.running() && state.kind != JobState.Kind.COMPLETE) {
      var connectivity = context.getSystemService(ConnectivityManager.class);
      if (!E2Archive.unmetered(context, connectivity.getActiveNetwork()))
        return failure + (failure.isEmpty() ? "" : "\n") + "従量制でない回線への接続を待っています";
    }
    return failure;
  }
}
