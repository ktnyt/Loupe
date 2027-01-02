package jp.nano.rawgallery;

import android.content.ContentUris;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.provider.MediaStore;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.*;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.camera.CameraImportLedger;

/** Worker-local snapshot for review suggestions. No original file is opened during enumeration. */
final class PhotoReviewSource {
  private final Context context;
  private Set<PhotoContentIndex.Revision> live = Set.of();
  private String volume;
  private final Map<PhotoRepository.Photo, PhotoRepository.Photo> next = new IdentityHashMap<>();

  boolean adjacent(PhotoRepository.Photo before, PhotoRepository.Photo after) {
    return next.get(before) == after;
  }

  private volatile BooleanSupplier unchanged = () -> false;

  boolean unchanged() {
    return unchanged.getAsBoolean();
  }

  PhotoReviewSource(Context context) {
    this.context = context;
  }

  static boolean busy(Context context) {
    return PhotoReviewBlocker.busy(context);
  }

  static final class Problem extends IOException {
    Problem(String message) {
      super(message);
    }
  }

  // A process-local result is reusable only for the same gallery, media and protection state.
  record Stamp(
      String volume,
      String epoch,
      long generation,
      long mount,
      GalleryRemount.Access access,
      long published,
      long identities,
      RankingStore.Snapshot ranks,
      long shares,
      long moves) {}

  static boolean canReuse(GalleryRemount.Access access) {
    // The set of user-selected photos may change without changing permission flags.
    return !access.selected() || access.images() || access.retain();
  }

  Stamp stamp() {
    try {
      String selected = PhotoStorage.selected(context);
      long mount = GalleryRemount.state.stableGeneration();
      if (busy(context) || mount < 0) return null;
      var ranks = new RankingStore(context).awaitReady();
      ranks.requireReady();
      var status = context.getSharedPreferences(ShareHistoryReceiver.PREFS, 0);
      if (status.getBoolean("write_failed", false)) return null;
      long shares = status.getLong("revision", 0);
      var ledger = CameraImportLedger.get(context);
      if (ledger.hasStagedPublication() || !ledger.stagedPhotoLocations().isEmpty()) return null;
      var file = context.getDatabasePath(GalleryIndex.FILE_NAME);
      if (!file.isFile()) return null;
      try (var moves = new PhotoMoveStore(context);
          var db =
              SQLiteDatabase.openDatabase(
                  file.getPath(), null, SQLiteDatabase.OPEN_READONLY, ignored -> {});
          var row = db.rawQuery("SELECT updated FROM state WHERE id=1", null)) {
        if (moves.batch() != null
            || moves.stagedId() != null
            || !row.moveToFirst()
            || row.isNull(0)) return null;
        String epoch = MediaStore.getVersion(context, selected);
        if (epoch == null || epoch.isEmpty()) return null;
        var access = GalleryRemount.Access.read(context);
        if (!canReuse(access)) return null;
        return new Stamp(
            selected,
            epoch,
            MediaStore.getGeneration(context, selected),
            mount,
            access,
            row.getLong(0),
            PhotoContentIndex.publicationRevision(),
            ranks,
            shares,
            moves.revision());
      }
    } catch (IOException | RuntimeException unavailable) {
      return null;
    }
  }

  boolean resume(Stamp before) {
    if (before == null || !before.equals(stamp())) return false;
    volume = before.volume();
    var store = new RankingStore(context);
    var status = context.getSharedPreferences(ShareHistoryReceiver.PREFS, 0);
    unchanged =
        () ->
            store.snapshot() == before.ranks()
                && status.getLong("revision", 0) == before.shares()
                && !status.getBoolean("write_failed", false)
                && before.mount() == GalleryRemount.state.stableGeneration()
                && before.identities() == PhotoContentIndex.publicationRevision()
                && before.volume().equals(PhotoStorage.selected(context));
    restored = true;
    return unchanged();
  }

  private boolean restored;

  volatile String stage = "セレクトと共有履歴を照合中";

  List<PhotoRepository.Photo> eligible(BooleanSupplier stopped) throws IOException {
    return eligible(stopped, true);
  }

  // A space review rechecks individual candidates. It never compares neighboring burst frames.
  List<PhotoRepository.Photo> eligibleForSpace(BooleanSupplier stopped) throws IOException {
    return eligible(stopped, false);
  }

  private List<PhotoRepository.Photo> eligible(BooleanSupplier stopped, boolean trackNeighbors)
      throws IOException {
    check(stopped);
    stage = "セレクトと共有履歴を照合中";
    restored = false;
    live = Set.of();
    next.clear();
    try {
      BooleanSupplier interrupted = () -> stopped.getAsBoolean() || busy(context);
      check(interrupted);
      volume = PhotoStorage.selected(context);
      var file = context.getDatabasePath(GalleryIndex.FILE_NAME);
      if (!file.isFile()) throw new Problem("写真の一覧がまだありません。アルバムを開いてからもう一度確認してください。");
      var store = new RankingStore(context);
      var ranks = store.awaitReady();
      ranks.requireReady();
      var status = context.getSharedPreferences(ShareHistoryReceiver.PREFS, 0);
      long historyRevision = status.getLong("revision", 0);
      unchanged =
          () ->
              store.snapshot() == ranks
                  && status.getLong("revision", 0) == historyRevision
                  && !status.getBoolean("write_failed", false);
      if (!unchanged()) throw new Problem("共有履歴を確認できません。端末の空き容量を確かめてから、もう一度確認してください。");
      Set<String> shared;
      try (var history = new ShareHistoryStore(context)) {
        shared = history.snapshot().keySet();
      }
      check(interrupted);
      // A paused move can outlive its service. The gallery can still contain its old paths.
      try (var moves = new PhotoMoveStore(context)) {
        if (moves.batch() != null || moves.stagedId() != null)
          throw new Problem("未完了の移動があります。保存先を接続して移動を完了してください。再開までの時間は未定です。");
      }
      var ledger = CameraImportLedger.get(context);
      if (ledger.hasStagedPublication())
        throw new Problem("転送した写真が一覧に未反映です。取り込み画面で転送状況を確認してください。反映までの時間は未定です。");
      var pending = ledger.stagedPhotoLocations();
      stage = "写真の一覧を読み込み中";
      var groups = new LinkedHashMap<Integer, List<PhotoRepository.Photo>>();
      try (var db =
          SQLiteDatabase.openDatabase(
              file.getPath(), null, SQLiteDatabase.OPEN_READONLY, ignored -> {})) {
        int count = 0;
        int after = -1;
        long published = -1;
        while (true) {
          check(interrupted);
          try (var rows = GalleryIndex.storageRows(db, after)) {
            if (!rows.moveToFirst() || rows.isNull(0)) throw unavailable();
            if (after < 0) published = rows.getLong(0);
            if (published != rows.getLong(0)) throw unavailable();
            if (rows.isNull(1)) break;
            do {
              check(interrupted);
              if (rows.isNull(2) || rows.getInt(1) <= after || rows.getLong(0) != published)
                throw unavailable();
              after = rows.getInt(1);
              if (++count % 500 == 0) stage = "写真の一覧を読み込み中　" + count + "件";
              var photo = GalleryIndex.photo(rows, 3);
              if (RawFormats.accepts(photo.name))
                groups.computeIfAbsent(rows.getInt(2), ignored -> new ArrayList<>(1)).add(photo);
            } while (rows.moveToNext());
          }
        }
      }
      var candidates = new ArrayList<PhotoRepository.Photo>();
      var revisions = new ArrayList<PhotoContentIndex.Revision>();
      stage = "セレクト済み・共有済みの写真を除外中";
      Set<Long> protectedSizes;
      try (var catalog = new PhotoContents(context)) {
        protectedSizes = protectedSizes(catalog.records(), catalog.aliases(), ranks, shared);
      }
      var filtered = new ArrayList<PhotoRepository.Photo>();
      for (var group : groups.values()) {
        check(interrupted);
        var allowed = unprotected(group, ranks, shared, protectedSizes);
        // Preserve gaps from excluded frames. The gallery displays newest first, while
        // detecting a departure needs the capture sequence in chronological order.
        if (group.size() > 1) {
          var order =
              Comparator.comparingLong((PhotoRepository.Photo photo) -> photo.taken)
                  .thenComparing(photo -> photo.name);
          group.sort(order);
          allowed.sort(order);
          if (trackNeighbors) {
            for (int i = 1; i < group.size(); i++) next.put(group.get(i - 1), group.get(i));
          }
        }
        filtered.addAll(allowed);
      }
      for (var photo : filtered) {
        check(interrupted);
        if (photo.records == null && protectedSizes.contains(photo.size)) continue;
        if (!volume.equals(StoragePhotos.volumeOf(photo.uri))
            || GalleryRemount.pending(photo.uri)
            || queued(photo, pending)) continue;
        var revision = revision(photo);
        if (revision != null) {
          revisions.add(revision);
        } else if (!photo.isCameraSyncDocument()) continue;
        candidates.add(photo);
      }
      stage = "保存先の写真と一覧を照合中";
      live = PhotoContentIndex.currentRevisions(context, revisions, interrupted);
      check(interrupted);
      if (!volume.equals(PhotoStorage.selected(context))) throw unavailable();
      candidates.removeIf(photo -> !verified(photo) || !photo.recordsCurrent());
      check(interrupted);
      return candidates;
    } catch (RuntimeException failure) {
      throw new IOException("写真の記録を確認できませんでした。", failure);
    }
  }

  private boolean verified(PhotoRepository.Photo photo) {
    var revision = revision(photo);
    return revision == null || live.contains(revision);
  }

  private static PhotoContentIndex.Revision revision(PhotoRepository.Photo photo) {
    if (photo.mediaRevision != null)
      return PhotoContentIndex.Revision.of(photo.mediaRevision, photo.size);
    var share = photo.shareSourceRevision;
    if (share == null || !MediaStore.AUTHORITY.equals(photo.uri.getAuthority())) return null;
    return new PhotoContentIndex.Revision(
        PhotoStorage.volumeOf(photo.uri),
        share.epoch(),
        ContentUris.parseId(photo.uri),
        photo.size,
        share.added(),
        share.modified());
  }

  // Recheck only finalists and zoom requests. The scan may outlive the batch snapshot.
  boolean current(PhotoRepository.Photo photo) throws IOException {
    if (!unchanged()
        || busy(context)
        || !photo.recordsCurrent()
        || !PhotoStorage.selected(context).equals(volume)
        || GalleryRemount.pending(photo.uri)
        || (!restored && !verified(photo))) return false;
    try {
      PhotoRepository.requireReadableLibraryUri(photo.uri);
      var expected = revision(photo);
      if (expected != null
          && !PhotoContentIndex.currentRevisions(
                  context,
                  List.of(expected),
                  () -> busy(context) || Thread.currentThread().isInterrupted())
              .contains(expected)) return false;
      return !photo.isCameraSyncDocument()
          || PhotoRepository.currentDocumentMatches(context, photo);
    } catch (IOException | RuntimeException unreadable) {
      return false;
    }
  }

  // The verified copy map is rebuilt asynchronously. During that gap a location-only key
  // cannot rule out a match with a protected copy of exactly the same length.
  static Set<Long> protectedSizes(
      Map<String, PhotoContents.Identity> records,
      Map<String, String> aliases,
      RankingStore.Snapshot ranks,
      Set<String> shared)
      throws IOException {
    var sizes = new HashSet<Long>();
    for (var id : records.values()) {
      for (String key : List.of(id.selection(), id.history(), id.previous())) {
        if (shared.contains(key) || ranks.selected(key)) {
          sizes.add(id.bytes());
          break;
        }
      }
    }
    for (var entry : aliases.entrySet()) {
      var id = records.get(entry.getValue());
      if (id == null) throw unavailable();
      if (shared.contains(entry.getKey()) || ranks.selected(entry.getKey())) sizes.add(id.bytes());
    }
    return sizes;
  }

  static List<PhotoRepository.Photo> unprotected(
      List<PhotoRepository.Photo> group,
      RankingStore.Snapshot ranks,
      Set<String> shared,
      Set<Long> protectedSizes)
      throws IOException {
    // Legacy burst rankings depend on every member, even on other volumes.
    var ids = new ArrayList<String>(group.size());
    for (var photo : group) ids.add(photo.selectionId());
    var chosen = ranks.selected(ids);
    var result = new ArrayList<PhotoRepository.Photo>();
    for (int i = 0; i < group.size(); i++) {
      var photo = group.get(i);
      if (photo.size <= 0 || !RawFormats.accepts(photo.name)) continue;
      if (chosen.contains(ids.get(i)) || protectedPhoto(photo, ranks, shared)) {
        protectedSizes.add(photo.size);
      } else result.add(photo);
    }
    return result;
  }

  private static boolean protectedPhoto(
      PhotoRepository.Photo photo, RankingStore.Snapshot ranks, Set<String> shared)
      throws IOException {
    String key = photo.archiveKey();
    if (!photo.recordsCurrent() || shared.contains(key) || ranks.selected(key)) return true;
    var records = photo.records;
    if (records == null) return false;
    if (records.bytes() != photo.size
        || shared.contains(records.history())
        || shared.contains(records.previous())
        || ranks.selected(records.previous())
        || ranks.selected(records.selection())) return true;
    for (String alias : records.aliases())
      if (shared.contains(alias) || ranks.selected(alias)) return true;
    return false;
  }

  private static boolean queued(PhotoRepository.Photo photo, Set<String> pending) {
    if (pending.isEmpty()) return false;
    String path = PhotoRepository.cameraSyncDocumentPath(photo.uri);
    if (path != null) return pending.contains(path);
    if (!MediaStore.AUTHORITY.equals(photo.uri.getAuthority())) return true;
    long row = ContentUris.parseId(photo.uri);
    String volume = PhotoStorage.volumeOf(photo.uri);
    return pending.contains(
            ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(volume), row)
                .toString())
        || pending.contains(MediaStore.Files.getContentUri(volume, row).toString());
  }

  private static IOException unavailable() {
    return new Problem("写真の一覧と履歴を照合できません。アルバムの読み込み後にもう一度確認してください。");
  }

  private static void check(BooleanSupplier stopped) throws InterruptedIOException {
    if (stopped.getAsBoolean() || Thread.currentThread().isInterrupted())
      throw new InterruptedIOException("写真の確認を中断しました。");
  }
}
