package jp.nano.rawgallery;

import android.content.ContentUris;
import android.content.Context;
import android.os.Environment;
import android.os.SystemClock;
import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import jp.nano.rawgallery.PhotoRepository.Photo;
import org.json.JSONObject;

/** One foreground review. Only the exact downloaded versions are eligible for confirmation. */
final class E2Space {
  static final int LIMIT = 100;

  record Item(E2AutoSync.Candidate candidate, Photo gallery, String key, long date) {}

  record Verified(Photo photo, byte[] preview) {}

  static final class Problem extends IOException {
    Problem(String message) {
      super(message);
    }
  }

  private final Context c;
  private final PhotoReviewSource protection;
  final String volume, bucket;
  final int days;
  final boolean byCaptureDay;
  final ZoneId zone = ZoneId.systemDefault();
  private Set<Item> offered = Set.of();
  private final long mount;
  private E2RecoveryCatalog.Snapshot snapshot;
  private List<E2Cleanup.Card> checked = List.of();
  int removed;
  long freed;

  E2Space(Context context, boolean byCaptureDay) {
    this(
        context,
        PhotoStorage.selected(context),
        E2Settings.configuredBucket(context),
        byCaptureDay);
  }

  E2Space(Context context, String selected, String target, boolean byCaptureDay) {
    this.byCaptureDay = byCaptureDay;
    c = context.getApplicationContext();
    protection = new PhotoReviewSource(c);
    volume = selected;
    bucket = target;
    days = E2Cleanup.days(c);
    mount = GalleryRemount.state.stableGeneration();
  }

  static boolean samePath(E2AutoSync.Candidate candidate, Photo gallery) {
    var p = candidate.photo();
    if (!p.name.equals(gallery.name)
        || p.size != gallery.size
        || p.modified != gallery.modified
        || !p.folder.equals(gallery.albumFolder())) return false;
    if (gallery.isCameraSyncDocument()) return true;
    return "media".equals(gallery.uri.getAuthority())
        && ContentUris.parseId(p.uri) == ContentUris.parseId(gallery.uri);
  }

  static boolean old(long taken, long added, long now, int days) {
    return SyncPolicy.eligible(taken, now, days, true, true, true)
        && SyncPolicy.eligible(added, now, days, true, true, true);
  }

  static boolean oldCapture(long taken, long galleryTaken, long now, int days, ZoneId zone) {
    return taken > 0
        && SyncPolicy.eligible(Math.max(taken, galleryTaken), now, days, true, true, true)
        && (galleryTaken <= 0 || day(taken, zone).equals(day(galleryTaken, zone)));
  }

  static LocalDate day(long time, ZoneId zone) {
    return Instant.ofEpochMilli(time).atZone(zone).toLocalDate();
  }

  interface Restored {
    boolean recently(Item item) throws Exception;
  }

  // A day containing only protected photos must not hide the next eligible day.
  static List<Item> oldestDay(List<Item> sorted, ZoneId zone, Restored restored) throws Exception {
    var result = new ArrayList<Item>();
    LocalDate selected = null;
    for (var item : sorted) {
      var date = day(item.date(), zone);
      if (selected != null && !selected.equals(date)) break;
      if (restored.recently(item)) continue;
      selected = date;
      result.add(item);
    }
    return result;
  }

  private void check(BooleanSupplier stopped) throws Problem {
    if (stopped.getAsBoolean() || Thread.currentThread().isInterrupted())
      throw new Problem("中止しました。");
    if (PhotoStorage.PRIMARY.equals(volume)
        || !volume.equals(PhotoStorage.selected(c))
        || mount < 0
        || mount != GalleryRemount.state.stableGeneration()
        || PhotoStorage.directoryIfWritable(c, volume) == null)
      throw new Problem("保存先の外部ストレージを接続し、書き込める状態でやり直してください。");
    if (bucket.isEmpty() || !bucket.equals(E2Settings.configuredBucket(c)))
      throw new Problem("クラウド同期でIDrive e2の保存先を確認してください。");
    if (!Environment.isExternalStorageManager() || !E2Settings.hasPhotoAccess(c))
      throw new Problem("写真と全ファイルへのアクセス権限を確認してください。");
    if (byCaptureDay && !zone.equals(ZoneId.systemDefault()))
      throw new Problem("タイムゾーンが変わりました。撮影日を確認し直してください。");
    if (days != E2Cleanup.days(c)) throw new Problem("保存期間が変わりました。写真を確認し直してください。");
    if (PhotoReviewSource.busy(c) || E2Cleanup.reconciling())
      throw new Problem("取り込み・移動・復元・容量整理が終わってからやり直してください。");
  }

  List<Item> list(BooleanSupplier stopped) throws Exception {
    return list(stopped, byCaptureDay);
  }

  List<Item> allDates(BooleanSupplier stopped) throws Exception {
    if (!byCaptureDay) throw new IllegalStateException();
    return list(stopped, false);
  }

  private List<Item> list(BooleanSupplier stopped, boolean oldestOnly) throws Exception {
    check(stopped);
    offered = Set.of();
    snapshot = null;
    checked = List.of();
    var gallery = new HashMap<String, Photo>();
    for (var p : protection.eligibleForSpace(stopped)) {
      String path = p.albumFolder() + p.name;
      if (gallery.containsKey(path)) gallery.put(path, null);
      else gallery.put(path, p);
    }
    check(stopped);
    List<Item> items = new ArrayList<>();
    long now = System.currentTimeMillis();
    try (var records = E2Settings.openRecords(c)) {
      var keys = records.verifiedKeys();
      for (var candidate : E2AutoSync.candidates(c)) {
        if (stopped.getAsBoolean()) throw new Problem("中止しました。");
        if (!volume.equals(candidate.volume()) || candidate.generation() <= 0) continue;
        var p = candidate.photo();
        Photo g = gallery.get(p.folder + p.name);
        if (g == null || !OriginalCache.supportsSize(p.size) || !samePath(candidate, g)) continue;
        long date = byCaptureDay ? p.taken : Math.max(p.taken, g.taken);
        if (byCaptureDay
            ? !oldCapture(p.taken, g.taken, now, days, zone)
            : !old(date, Math.max(p.added, g.added), now, days)) continue;
        String key = E2AutoSync.key(candidate, bucket, Long.toString(candidate.generation()));
        if (keys.contains(key)) items.add(new Item(candidate, g, key, date));
      }
      items.sort(Comparator.comparingLong(Item::date));
      if (oldestOnly) {
        items =
            oldestDay(
                items,
                zone,
                item -> {
                  if (stopped.getAsBoolean()) throw new Problem("中止しました。");
                  var record = records.get(item.key());
                  if (record == null) throw new Problem("保管記録が変わりました。写真を確認し直してください。");
                  return E2Cleanup.recentlyRestored(c, record.getString("sha"), days);
                });
      }
    }
    check(stopped);
    if (!protection.unchanged()) throw new Problem("セレクトまたは共有履歴が変わりました。");
    offered = Set.copyOf(items);
    return items;
  }

  private boolean allowed(Photo photo, BooleanSupplier stopped) {
    try {
      check(stopped);
      return protection.current(photo);
    } catch (IOException | RuntimeException changed) {
      return false;
    }
  }

  static boolean matches(JSONObject local, JSONObject remote) throws Exception {
    return local != null
        && remote != null
        && "verified".equals(local.optString("state"))
        && !local.optString("version").isBlank()
        && E2RecoveryCatalog.sameOriginal(local, remote);
  }

  // Bind and verify on the calling thread. The ordinary picker still skips changed records.
  static <S> List<E2Cleanup.Card> prepareBatch(
      List<Item> selected,
      boolean byCaptureDay,
      BooleanSupplier stopped,
      E2SpaceDownloads.Prepare<Item, S> bind,
      E2SpaceDownloads.Fetch<S> fetch,
      E2SpaceDownloads.Verify<S, E2Cleanup.Card> verify)
      throws Exception {
    if (byCaptureDay) {
      return E2SpaceDownloads.inOrder(
          selected,
          stopped,
          item -> {
            S source = bind.prepare(item);
            if (source == null) throw new Problem("保管記録または保護状態が変わりました。解放せずに中止しました。");
            return source;
          },
          fetch,
          verify);
    }
    var batch = new ArrayList<E2Cleanup.Card>();
    int count = 0;
    for (var item : selected) {
      count++;
      S source = bind.prepare(item);
      if (source == null) continue;
      var file = fetch.fetch(source);
      try {
        batch.add(verify.verify(source, file, count));
      } finally {
        E2Photos.discard(file);
      }
    }
    return List.copyOf(batch);
  }

  interface Remote {
    E2RecoveryCatalog.Storage catalog() throws Exception;

    File fetch(JSONObject record) throws Exception;

    void confirm(JSONObject record) throws Exception;
  }

  static Remote remote(E2Photos photos, String bucket) {
    return new Remote() {
      private E2Archive archive;

      @Override
      public E2Archive catalog() throws Exception {
        if (archive == null) archive = photos.settings.archive(bucket);
        return archive;
      }

      @Override
      public File fetch(JSONObject record) throws Exception {
        return photos.downloadRecord(record);
      }

      @Override
      public void confirm(JSONObject record) throws Exception {
        catalog().confirmOriginal(record);
      }
    };
  }

  interface Boundary {
    boolean accepts(Item item, JSONObject receipt) throws Exception;

    void verified() throws Exception;

    boolean before(E2Cleanup.Card card) throws Exception;

    boolean allowed();

    void after() throws Exception;
  }

  List<Verified> verify(List<Item> selected, BooleanSupplier stopped, Consumer<String> progress)
      throws Exception {
    try (var photos = new E2Photos(c)) {
      return verify(selected, stopped, progress, remote(photos, bucket), null);
    }
  }

  List<Verified> verify(
      List<Item> selected,
      BooleanSupplier stopped,
      Consumer<String> progress,
      Remote remote,
      Boundary boundary)
      throws Exception {
    checked = List.of();
    snapshot = null;
    if (selected.isEmpty() || selected.size() > LIMIT)
      throw new Problem("1〜" + LIMIT + "枚を選んでください。");
    if (!offered.containsAll(selected) || new HashSet<>(selected).size() != selected.size())
      throw new Problem("候補を確認し直してください。");
    check(stopped);
    try (var records = E2Settings.openRecords(c)) {
      var archive = remote.catalog();
      var recorder = DiagnosticLog.currentRecorder();
      long started = SystemClock.elapsedRealtimeNanos();
      var catalog = E2RecoveryCatalog.latestForSpace(archive, bucket, stopped);
      long listed = SystemClock.elapsedRealtimeNanos();
      if (catalog.previous() || catalog.index() == null) throw new Problem("最新の復元一覧を確認できません。");
      class Times {
        long local, verify;
        final AtomicLong download = new AtomicLong();
      }
      var times = new Times();
      IntConsumer position =
          n -> progress.accept("原本を復元して照合中　" + n + " / " + selected.size() + "枚");
      if (byCaptureDay) position.accept(1);
      var batch =
          prepareBatch(
              selected,
              byCaptureDay,
              stopped,
              item -> {
                check(stopped);
                if (!byCaptureDay) position.accept(selected.indexOf(item) + 1);
                long begin = SystemClock.elapsedRealtimeNanos();
                var record = records.get(item.key());
                if (!matches(record, catalog.records().get(item.key()))
                    || (boundary != null && !boundary.accepts(item, record))
                    || E2Cleanup.recentlyRestored(c, record.getString("sha"), days)
                    || (item.gallery().records != null
                        && !item.gallery().records.sha().equals(record.getString("sha"))))
                  return null;
                var bound =
                    E2Cleanup.bindCard(
                        c,
                        item.candidate(),
                        item.gallery(),
                        record,
                        () -> allowed(item.gallery(), stopped));
                times.local += SystemClock.elapsedRealtimeNanos() - begin;
                return bound;
              },
              source -> {
                check(stopped);
                long begin = SystemClock.elapsedRealtimeNanos();
                var original = remote.fetch(source.receipt());
                times.download.addAndGet(SystemClock.elapsedRealtimeNanos() - begin);
                return original;
              },
              (source, file, ordinal) -> {
                long begin = SystemClock.elapsedRealtimeNanos();
                var card =
                    E2Cleanup.verifyCard(c, source, file, () -> allowed(source.gallery(), stopped));
                times.verify += SystemClock.elapsedRealtimeNanos() - begin;
                if (byCaptureDay && ordinal < selected.size()) position.accept(ordinal + 1);
                return card;
              });
      check(stopped);
      if (!protection.unchanged()) throw new Problem("写真の保護状態が変わりました。");
      if (recorder != null && recorder == DiagnosticLog.currentRecorder())
        DiagnosticLog.event(
            recorder,
            "e2_space.verify",
            DiagnosticLog.id(),
            "capture_day",
            byCaptureDay,
            "count",
            batch.size(),
            "elapsed_ns",
            SystemClock.elapsedRealtimeNanos() - started,
            "catalog_ns",
            listed - started,
            "local_ns",
            times.local,
            "download_sum_ns",
            times.download.get(),
            "preview_check_ns",
            times.verify);
      if (boundary != null) boundary.verified();
      checked = batch;
      snapshot = catalog;
      return checked.stream()
          .map(card -> new Verified(card.gallery(), card.preview()))
          .collect(java.util.stream.Collectors.toList());
    }
  }

  void release(BooleanSupplier stopped, Consumer<String> progress) throws Exception {
    try (var photos = new E2Photos(c)) {
      release(stopped, progress, remote(photos, bucket), null);
    }
  }

  void release(BooleanSupplier stopped, Consumer<String> progress, Remote remote, Boundary boundary)
      throws Exception {
    check(stopped);
    if (checked.isEmpty() || snapshot == null) throw new Problem("照合した写真がありません。");
    try (var records = E2Settings.openRecords(c)) {
      E2RecoveryCatalog.confirmLatestForSpace(remote.catalog(), snapshot, stopped);
      if (boundary != null) {
        removed = 0;
        freed = 0;
      }
      for (var card : checked) {
        check(stopped);
        progress.accept("外部ストレージを解放中　" + removed + " / " + checked.size() + "枚");
        if (boundary != null && !boundary.before(card)) return;
        if (!E2Cleanup.commitCard(
            c,
            records,
            card,
            days,
            () -> allowed(card.gallery(), stopped) && (boundary == null || boundary.allowed()),
            remote::confirm,
            () -> {
              if (boundary != null) boundary.after();
            })) throw new Problem("写真または保護状態が変わったため、中止しました。");
        removed++;
        freed += card.gallery().size;
      }
    } finally {
      snapshot = null;
      checked = List.of();
    }
  }
}
