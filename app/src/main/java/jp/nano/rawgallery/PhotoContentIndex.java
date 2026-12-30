package jp.nano.rawgallery;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.camera.CameraImportGate;
import jp.nano.rawgallery.camera.CameraImportLedger;

/**
 * Content references for selections and handoffs. Never establishes ownership or deletion rights.
 */
final class PhotoContentIndex {
  private PhotoContentIndex() {}

  private record Publication(long mount, Map<String, PhotoContents.Identity> links) {}

  private static volatile Publication active = new Publication(-1, Map.of());
  private static final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1);
  private static long latest, latestMount;
  private static ScheduledFuture<?> pending, edited;

  private record Observed(long mount, PhotoRepository.Photo photo) {}

  private static final Map<String, Observed> observations = new ConcurrentHashMap<>();

  static synchronized boolean publishVerified(
      long mount, Map<String, PhotoContents.Identity> links) {
    var before = active;
    active = new Publication(mount, Map.copyOf(links));
    return !before.equals(active) && (!links.isEmpty() || !before.links.isEmpty());
  }

  static synchronized boolean invalidatePublication() {
    latest = 0;
    if (pending != null) pending.cancel(false);
    return publishVerified(-1, Map.of());
  }

  static PhotoContents.Identity lookup(PhotoRepository.Photo photo) {
    var state = active;
    if (state.links.isEmpty() || state.mount != GalleryRemount.state.stableGeneration())
      return null;
    return state.links.get(photo.snapshotCacheKey());
  }

  static void observe(PhotoRepository.Photo photo) {
    if (photo.uri == null || photo.records != null || photo.isVideo() || photo.isArchived()) return;
    long mount = GalleryRemount.state.stableGeneration();
    if (mount >= 0) observations.put(photo.snapshotCacheKey(), new Observed(mount, photo));
  }

  static synchronized void changed(Context context) {
    if (latest == 0 || observations.isEmpty() || (edited != null && !edited.isDone())) return;
    var app = context.getApplicationContext();
    edited =
        worker.schedule(
            () -> {
              synchronized (PhotoContentIndex.class) {
                edited = null;
                if (current(latestMount, latest)) schedule(app, latestMount, latest);
              }
            },
            350,
            TimeUnit.MILLISECONDS);
  }

  static synchronized void schedule(Context context, long mount, long updated) {
    if (pending != null
        && !pending.isDone()
        && latest == updated
        && latestMount == mount
        && observations.isEmpty()) return;
    latestMount = mount;
    latest = updated;
    if (pending != null) pending.cancel(false);
    worker.setRemoveOnCancelPolicy(true);
    enqueue(context.getApplicationContext(), mount, updated, 0);
  }

  private static synchronized boolean current(long mount, long updated) {
    return latest == updated
        && latestMount == mount
        && mount >= 0
        && mount == GalleryRemount.state.stableGeneration();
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
                try (var run = GalleryProgress.startRecovery()) {
                  try {
                    index(app, mount, updated, stopped, run);
                  } catch (IOException | RuntimeException unavailable) {
                    if (!(unavailable instanceof InterruptedIOException)) run.fail();
                    throw unavailable;
                  }
                }
              } catch (InterruptedIOException paused) {
                synchronized (PhotoContentIndex.class) {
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

  static PhotoContents.Identity bind(
      String sha,
      long bytes,
      String key,
      Map<String, PhotoContents.Identity> known,
      Set<String> occupied,
      boolean keepPointer) {
    var prior = known.get(sha);
    if (prior != null) return prior.bytes() == bytes ? prior : null;
    String pointer = keepPointer && !occupied.contains(key) ? key : sha;
    if (!occupied.add(pointer)) return null;
    var id = new PhotoContents.Identity(sha, bytes, pointer, pointer, pointer);
    known.put(sha, id);
    return id;
  }

  private static String published(
      PhotoRepository.Photo photo, Map<CameraImportLedger.Published, String> imports) {
    var revision = photo.mediaRevision;
    if (revision == null || revision.canonical() == null) return null;
    return imports.get(
        new CameraImportLedger.Published(
            revision.canonical().toString(),
            photo.size,
            revision.epoch(),
            revision.added(),
            revision.modified()));
  }

  private static PhotoContents.FileKey inspect(
      Context app,
      PhotoRepository.Photo photo,
      PhotoContents.FileKey prior,
      BooleanSupplier stopped)
      throws IOException {
    PhotoRepository.requireReadableLibraryUri(photo.uri);
    var uri =
        "media".equals(photo.uri.getAuthority())
            ? MediaStore.setRequireOriginal(photo.uri)
            : photo.uri;
    var resolver = app.getContentResolver();
    try (var fd = resolver.openFileDescriptor(uri, "r")) {
      var witness = StagedFileWitness.read(fd, photo.size);
      String token = PhotoContents.token(witness);
      if (prior != null && prior.witness().equals(token)) return prior;
      String sha;
      try (var input = new ParcelFileDescriptor.AutoCloseInputStream(fd.dup())) {
        sha = PhotoMove.hash(input, null, photo.size, stopped);
      }
      witness.requireSame(fd);
      try (var reopened = resolver.openFileDescriptor(uri, "r")) {
        witness.requireSame(reopened);
      }
      return new PhotoContents.FileKey(sha, token);
    }
  }

  private static void index(
      Context app, long mount, long updated, BooleanSupplier stopped, GalleryProgress.Run run)
      throws IOException {
    run.update(GalleryProgress.Stage.RECOVERY, 0, -1);
    var ranks = new RankingStore(app).awaitReady();
    try (var history = new ShareHistoryStore(app);
        var gallery = new GalleryIndex(app);
        var catalog = new PhotoContents(app)) {
      var shared = history.snapshot().keySet();
      var imports = CameraImportLedger.get(app).publishedDigests();
      var old = catalog.records();
      var known = new HashMap<>(old);
      var files = catalog.files();
      var occupied = new HashSet<String>();
      var sizes = new HashSet<Long>();
      for (var id : old.values()) {
        occupied.add(id.selection());
        occupied.add(id.history());
        occupied.add(id.previous());
        if (shared.contains(id.history())
            || shared.contains(id.previous())
            || ranks.hasFlag(id.selection())) sizes.add(id.bytes());
      }
      observations.values().removeIf(o -> o.mount != mount);
      var candidates = new LinkedHashMap<String, PhotoRepository.Photo>();
      var priority = new HashSet<String>();
      for (var o : observations.values())
        if (o.mount == mount) {
          priority.add(o.photo.snapshotCacheKey());
          candidates.put(o.photo.snapshotCacheKey(), o.photo);
        }
      int after = -1;
      var db = gallery.getReadableDatabase();
      while (true) {
        PhotoMove.check(stopped);
        try (var rows = GalleryIndex.storageRows(db, after)) {
          if (!rows.moveToFirst() || rows.getLong(0) != updated) return;
          if (rows.isNull(1)) break;
          do {
            PhotoMove.check(stopped);
            if (rows.getLong(0) != updated) return;
            after = rows.getInt(1);
            var photo = GalleryIndex.photo(rows, 3);
            if (photo.size <= 0 || photo.isVideo() || photo.isArchived()) continue;
            String snapshot = photo.snapshotCacheKey();
            if (files.containsKey(snapshot)
                || sizes.contains(photo.size)
                || occupied.contains(photo.archiveKey())
                || published(photo, imports) != null
                || shared.contains(photo.archiveKey())
                || ranks.hasFlag(photo.archiveKey())) candidates.put(snapshot, photo);
          } while (rows.moveToNext());
        }
      }
      var links = new HashMap<String, PhotoContents.Identity>();
      var changes = new HashMap<String, PhotoContents.FileKey>();
      var additions = new ArrayList<PhotoContents.Identity>();
      int selected = 0, sharedCount = 0, rejected = 0, hashed = 0, reused = 0;
      for (var entry : candidates.entrySet()) {
        PhotoMove.check(stopped);
        String snapshot = entry.getKey();
        var photo = entry.getValue();
        run.update(GalleryProgress.Stage.RECOVERY, links.size() + rejected, candidates.size());
        try {
          String key = photo.archiveKey();
          var cached = files.get(snapshot);
          String digest = published(photo, imports);
          if (digest == null) {
            var file = inspect(app, photo, cached, stopped);
            digest = file.sha();
            if (file.equals(cached)) reused++;
            else {
              hashed++;
              changes.put(snapshot, file);
            }
          } else reused++;
          var id =
              bind(
                  digest,
                  photo.size,
                  key,
                  known,
                  occupied,
                  priority.contains(snapshot) || shared.contains(key) || ranks.hasFlag(key));
          if (id == null) {
            changes.remove(snapshot);
            rejected++;
            continue;
          }
          if (old.putIfAbsent(id.sha(), id) == null) additions.add(id);
          links.put(snapshot, id);
          if (ranks.selected(id.selection())) selected++;
          if (shared.contains(id.history()) || shared.contains(id.previous())) sharedCount++;
        } catch (IOException | RuntimeException failure) {
          PhotoMove.check(stopped);
          rejected++;
        }
        // Bound repeated I/O if another gallery publication interrupts this pass.
        if (changes.size() >= 32) {
          PhotoMove.check(stopped);
          catalog.save(additions, changes);
          changes.clear();
          additions.clear();
        }
      }
      PhotoMove.check(stopped);
      if (!additions.isEmpty() || !changes.isEmpty()) catalog.save(additions, changes);
      synchronized (PhotoContentIndex.class) {
        if (!current(mount, updated)) return;
        priority.stream().filter(links::containsKey).forEach(observations::remove);
        if (publishVerified(mount, links)) EarlyDisplay.changed();
      }
      DiagnosticLog.event(
          "records.indexed",
          DiagnosticLog.parent(),
          "candidates",
          candidates.size(),
          "verified",
          links.size(),
          "selected",
          selected,
          "shared",
          sharedCount,
          "rejected",
          rejected,
          "hashed",
          hashed,
          "reused",
          reused);
      run.recovered(links.size(), rejected);
    }
  }
}
