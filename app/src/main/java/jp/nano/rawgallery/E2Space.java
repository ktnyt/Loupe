package jp.nano.rawgallery;

import android.content.ContentUris;
import android.content.Context;
import android.os.Environment;
import java.io.IOException;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import jp.nano.rawgallery.PhotoRepository.Photo;
import org.json.JSONObject;

/** One foreground review. Only the exact downloaded versions are eligible for confirmation. */
final class E2Space {
  static final int LIMIT = 100;

  record Item(E2AutoSync.Candidate candidate, Photo gallery, String key, long date) {}

  static final class Problem extends IOException {
    Problem(String message) {
      super(message);
    }
  }

  private final Context c;
  private final PhotoReviewSource protection;
  final String volume, bucket;
  final int days;
  private final long mount;
  private E2RecoveryCatalog.Snapshot snapshot;
  private final List<E2Cleanup.Card> checked = new ArrayList<>();
  int removed;
  long freed;

  E2Space(Context context) {
    this(context, PhotoStorage.selected(context), E2Settings.configuredBucket(context));
  }

  E2Space(Context context, String selected, String target) {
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
    if (days != E2Cleanup.days(c)) throw new Problem("保存期間が変わりました。写真を確認し直してください。");
    if (PhotoReviewSource.busy(c) || E2Cleanup.reconciling())
      throw new Problem("取り込み・移動・復元・容量整理が終わってからやり直してください。");
  }

  List<Item> list(BooleanSupplier stopped) throws Exception {
    check(stopped);
    var gallery = new HashMap<String, Photo>();
    for (var p : protection.eligible(stopped)) {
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
        long date = Math.max(p.taken, g.taken);
        if (!old(date, Math.max(p.added, g.added), now, days)) continue;
        String key = E2AutoSync.key(candidate, bucket, Long.toString(candidate.generation()));
        if (keys.contains(key)) items.add(new Item(candidate, g, key, date));
      }
    }
    check(stopped);
    if (!protection.unchanged()) throw new Problem("セレクトまたは共有履歴が変わりました。");
    items.sort(Comparator.comparingLong(Item::date));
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

  List<Photo> verify(List<Item> selected, BooleanSupplier stopped, Consumer<String> progress)
      throws Exception {
    checked.clear();
    if (selected.isEmpty() || selected.size() > LIMIT)
      throw new Problem("1〜" + LIMIT + "枚を選んでください。");
    check(stopped);
    try (var photos = new E2Photos(c)) {
      var archive = photos.settings.archive(bucket);
      snapshot = E2RecoveryCatalog.latest(archive, bucket);
      if (snapshot.previous() || snapshot.index() == null) throw new Problem("最新の復元一覧を確認できません。");
      int count = 0;
      for (Item item : selected) {
        check(stopped);
        progress.accept("原本を復元して照合中　" + (++count) + " / " + selected.size() + "枚");
        var record = photos.settings.records.get(item.key());
        if (!matches(record, snapshot.records().get(item.key()))
            || E2Cleanup.recentlyRestored(c, record.getString("sha"), days)
            || (item.gallery().records != null
                && !item.gallery().records.sha().equals(record.getString("sha")))) continue;
        checked.add(
            E2Cleanup.prepareCard(
                c,
                item.candidate(),
                item.gallery(),
                record,
                () -> allowed(item.gallery(), stopped),
                photos::downloadRecord));
      }
      check(stopped);
      if (!protection.unchanged()) throw new Problem("写真の保護状態が変わりました。");
      return checked.stream()
          .map(E2Cleanup.Card::gallery)
          .collect(java.util.stream.Collectors.toList());
    }
  }

  void release(BooleanSupplier stopped, Consumer<String> progress) throws Exception {
    check(stopped);
    if (checked.isEmpty() || snapshot == null) throw new Problem("照合した写真がありません。");
    try (var photos = new E2Photos(c)) {
      var archive = photos.settings.archive(bucket);
      E2RecoveryCatalog.confirmLatest(archive, snapshot);
      for (var card : checked) {
        check(stopped);
        progress.accept("外部ストレージを解放中　" + removed + " / " + checked.size() + "枚");
        if (!E2Cleanup.commitCard(
            c,
            photos.settings.records,
            card,
            days,
            () -> allowed(card.gallery(), stopped),
            archive::confirmOriginal)) throw new Problem("写真または保護状態が変わったため、中止しました。");
        removed++;
        freed += card.gallery().size;
      }
    } finally {
      snapshot = null;
      checked.clear();
    }
  }
}
