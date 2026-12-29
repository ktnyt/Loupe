package jp.nano.rawgallery;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.camera.CameraImportGate;

/** Only selection and handoff history may consult this verified, mount-scoped overlay. */
final class PhotoRecordRecovery {
  private PhotoRecordRecovery() {}

  record Link(String oldKey, boolean useSelection) {}

  record Candidate(String key, String birth, String target, boolean selected, boolean shared) {}

  record Verified(String snapshot, Link link, String sha, StagedFileWitness witness) {}

  private record Overlay(long mount, Map<String, Verified> links) {}

  private static volatile Overlay active = new Overlay(-1, Map.of());

  static Link lookup(PhotoRepository.Photo photo) {
    var state = active;
    if (photo.movedIdentity == null || state.links.isEmpty()) return null;
    var verified = state.links.get(photo.movedIdentity.archiveKey());
    return verified != null
            && state.mount == GalleryRemount.state.stableGeneration()
            && verified.snapshot.equals(photo.snapshotCacheKey())
        ? verified.link
        : null;
  }

  private static final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1);
  private static long latest;
  private static ScheduledFuture<?> pending;

  static synchronized void schedule(Context context, long mount, long updated) {
    if (pending != null && !pending.isDone() && latest == updated) return;
    latest = updated;
    if (pending != null) pending.cancel(false);
    worker.setRemoveOnCancelPolicy(true);
    enqueue(context.getApplicationContext(), mount, updated, 0);
  }

  private static synchronized boolean current(long mount, long updated) {
    return latest == updated && mount >= 0 && mount == GalleryRemount.state.stableGeneration();
  }

  private static void enqueue(Context app, long mount, long updated, int attempt) {
    pending =
        worker.schedule(
            () -> {
              android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
              if (!current(mount, updated)) return;
              BooleanSupplier stopped =
                  () -> !current(mount, updated) || CameraImportGate.busyForDisplayRecovery();
              try {
                PhotoMove.check(stopped);
                recover(app, mount, updated, stopped);
              } catch (InterruptedIOException paused) {
                synchronized (PhotoRecordRecovery.class) {
                  if (current(mount, updated) && attempt < 30)
                    enqueue(app, mount, updated, attempt + 1);
                }
              } catch (IOException | RuntimeException unavailable) {
                DiagnosticLog.exception("index.records", "unavailable", unavailable);
              }
            },
            attempt == 0 ? 0 : 15,
            TimeUnit.SECONDS);
  }

  static Map<String, Candidate> candidates(
      SQLiteDatabase db, RankingStore.Snapshot ranks, Set<String> shared, BooleanSupplier stopped)
      throws IOException {
    Map<String, Candidate> result = new HashMap<>();
    Set<String> duplicate = new HashSet<>();
    Set<String> seen = new HashSet<>(), reused = new HashSet<>();
    var selectedDigests = ranks.selectionDigests();
    try (var rows =
        db.rawQuery(
            "SELECT location,archive_key,media_version,move_uri FROM local_photos WHERE move_uri IS NOT NULL AND media_version LIKE 'staged-birth%'",
            null)) {
      while (rows.moveToNext()) {
        PhotoMove.check(stopped);
        String location = rows.getString(0);
        int end = location.indexOf('\n');
        if (end <= 0) continue;
        String key = rows.getString(1);
        boolean selected = selectedDigests.contains(PhotoKeyDigest.sha256(key));
        if (!selected && !shared.contains(key)) continue;
        if (!seen.add(key)) reused.add(key);
        String path = location.substring(0, end);
        var candidate =
            new Candidate(
                key, rows.getString(2), rows.getString(3), selected, shared.contains(key));
        if (result.put(path, candidate) != null) duplicate.add(path);
      }
    }
    duplicate.forEach(result::remove);
    result.values().removeIf(candidate -> reused.contains(candidate.key));
    return result;
  }

  static boolean matches(Candidate candidate, PhotoMoveStore.StagedAlias receipt) {
    var pin = receipt.pin();
    var uri = Uri.parse(candidate.target);
    var target = Uri.parse(receipt.target());
    return "media".equals(uri.getAuthority())
        && "media".equals(target.getAuthority())
        && PhotoStorage.volumeOf(uri).equals(PhotoStorage.volumeOf(target))
        && android.content.ContentUris.parseId(uri) == android.content.ContentUris.parseId(target)
        && pin.generationAdded() != null
        && candidate.birth.equals(
            PhotoIdentityIndex.stagedBirth(
                Uri.parse(receipt.target()), pin.epoch(), pin.generationAdded()));
  }

  private static void recover(Context app, long mount, long updated, BooleanSupplier stopped)
      throws IOException {
    var ranks = new RankingStore(app).awaitReady();
    try (var store = new PhotoMoveStore(app);
        var history = new ShareHistoryStore(app);
        var gallery = new GalleryIndex(app);
        var mover = new PhotoMove(app)) {
      long moveRevision = store.revision();
      var shared = history.snapshot().keySet();
      var sources = candidates(store.getReadableDatabase(), ranks, shared, stopped);
      var visible = new HashSet<String>();
      var possible = new HashMap<String, PhotoRepository.Photo>();
      var ambiguous = new HashSet<String>();
      var db = gallery.getReadableDatabase();
      int after = -1;
      while (!sources.isEmpty()) {
        PhotoMove.check(stopped);
        try (var rows = GalleryIndex.storageRows(db, after)) {
          if (!rows.moveToFirst() || rows.getLong(0) != updated) return;
          if (rows.isNull(1)) break;
          do {
            PhotoMove.check(stopped);
            if (rows.getLong(0) != updated) return;
            after = rows.getInt(1);
            var photo = GalleryIndex.photo(rows, 3);
            String key = photo.archiveKey();
            if (!visible.add(key)) ambiguous.add(key);
            if (photo.isVideo() || photo.isArchived() || photo.movedIdentity == null) continue;
            String path = PhotoIdentityIndex.path(photo);
            if (sources.containsKey(path) && possible.put(path, photo) != null) ambiguous.add(path);
          } while (rows.moveToNext());
        }
      }
      var links = new HashMap<String, Verified>();
      int selected = 0, histories = 0, rejected = 0;
      for (var entry : possible.entrySet()) {
        PhotoMove.check(stopped);
        var old = sources.get(entry.getKey());
        var photo = entry.getValue();
        String key = photo.archiveKey();
        if (visible.contains(old.key)
            || ambiguous.contains(key)
            || ambiguous.contains(entry.getKey())) continue;
        try {
          var prior = active.mount == mount ? active.links.get(key) : null;
          var verified = verifyCandidate(app, store, mover, old, photo, ranks, prior, stopped);
          links.put(key, verified);
          boolean useSelection = verified.link.useSelection();
          if (old.selected && useSelection) selected++;
          if (old.shared) histories++;
        } catch (IOException | RuntimeException invalid) {
          PhotoMove.check(stopped);
          rejected++;
        }
      }
      PhotoMove.check(stopped);
      if (moveRevision != store.revision() || new RankingStore(app).snapshot() != ranks)
        throw new InterruptedIOException();
      synchronized (PhotoRecordRecovery.class) {
        if (!current(mount, updated)) return;
        var previous = active;
        active = new Overlay(mount, Map.copyOf(links));
        if (!previous.links.equals(links)) EarlyDisplay.changed();
      }
      DiagnosticLog.event(
          "records.recovered",
          DiagnosticLog.parent(),
          "candidates",
          sources.size(),
          "verified",
          links.size(),
          "selected",
          selected,
          "shared",
          histories,
          "rejected",
          rejected);
    }
  }

  static Verified verifyCandidate(
      Context app,
      PhotoMoveStore store,
      PhotoMove mover,
      Candidate old,
      PhotoRepository.Photo photo,
      RankingStore.Snapshot ranks,
      Verified prior,
      BooleanSupplier stopped)
      throws IOException {
    PhotoMove.check(stopped);
    String path = PhotoRepository.cameraSyncDocumentPath(photo.uri);
    String volume = GalleryRemount.volume(photo.uri);
    if (volume == null) throw new IOException("Missing removable volume");
    if (path == null) path = photo.folder + photo.name;
    var aliases = store.stagedDestinations(null, volume + ":" + path);
    if (aliases.size() != 1 || !matches(old, aliases.get(0)))
      throw new IOException("Ambiguous move");
    var target = mover.displayTarget(photo);
    if (!target.sha().equals(aliases.get(0).sha())) throw new IOException("Changed receipt");
    var proof = verify(app, target, prior, stopped);
    if (!target.equals(mover.displayTarget(photo))) throw new IOException("Changed target");
    PhotoMove.check(stopped);
    return new Verified(
        photo.snapshotCacheKey(),
        new Link(old.key, !ranks.hasFlag(photo.archiveKey())),
        target.sha(),
        proof);
  }

  private static StagedFileWitness verify(
      Context app, PhotoMove.DisplayTarget target, Verified prior, BooleanSupplier stopped)
      throws IOException {
    var resolver = app.getContentResolver();
    try (var fd = resolver.openFileDescriptor(target.uri(), "r")) {
      var witness = StagedFileWitness.read(fd, target.bytes());
      if (prior == null || !prior.sha.equals(target.sha()) || !witness.equals(prior.witness)) {
        try (var input = new ParcelFileDescriptor.AutoCloseInputStream(fd.dup())) {
          PhotoMove.verifyStagedBytes(input, target.bytes(), target.sha(), stopped);
        }
      }
      witness.requireSame(fd);
      try (var reopened = resolver.openFileDescriptor(target.uri(), "r")) {
        witness.requireSame(reopened);
      }
      return witness;
    }
  }
}
