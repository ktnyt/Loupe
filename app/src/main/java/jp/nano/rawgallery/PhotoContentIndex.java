package jp.nano.rawgallery;

import android.content.ContentUris;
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

  private static volatile long revision;

  static long publicationRevision() {
    return revision;
  }

  static synchronized boolean publishVerified(
      long mount, Map<String, PhotoContents.Identity> links) {
    var before = active;
    active = new Publication(mount, Map.copyOf(links));
    boolean changed = !before.equals(active) && (!links.isEmpty() || !before.links.isEmpty());
    if (changed) revision++;
    return changed;
  }

  static synchronized boolean invalidatePublication() {
    latest = 0;
    if (pending != null) pending.cancel(false);
    return publishVerified(-1, Map.of());
  }

  // A caller that owns a short-lived catalog must wait for in-flight readers
  // before closing the provider and removing the backing databases.
  static void drain() throws Exception {
    synchronized (PhotoContentIndex.class) {
      invalidatePublication();
      if (edited != null) edited.cancel(false);
    }
    worker.submit(() -> {}).get(30, TimeUnit.SECONDS);
  }

  static PhotoContents.Identity lookup(PhotoRepository.Photo photo) {
    var state = active;
    if (state.links.isEmpty() || state.mount != GalleryRemount.state.stableGeneration())
      return null;
    return state.links.get(photo.snapshotCacheKey());
  }

  private static boolean observedEdit;

  static synchronized void observe(PhotoRepository.Photo photo) {
    if (photo.uri == null || photo.records != null || photo.isVideo() || photo.isArchived()) return;
    long mount = GalleryRemount.state.stableGeneration();
    if (mount >= 0) {
      observedEdit = true;
      observations.put(photo.snapshotCacheKey(), new Observed(mount, photo));
    }
  }

  static synchronized void changed(Context context) {
    if (!observedEdit || latest == 0 || (edited != null && !edited.isDone())) return;
    var app = context.getApplicationContext();
    edited =
        worker.schedule(
            () -> {
              synchronized (PhotoContentIndex.class) {
                edited = null;
                observedEdit = false;
                if (!current(latestMount, latest)) return;
                if (!observations.isEmpty()) {
                  schedule(app, latestMount, latest);
                  return;
                }
              }
              refreshSelectionPointers(app);
            },
            350,
            TimeUnit.MILLISECONDS);
  }

  private static void refreshSelectionPointers(Context app) {
    // A write to a temporary location key may finish between snapshotting the flags
    // and publishing the verified aliases. Re-evaluate that choice without media I/O.
    var before = active;
    if (before.links.isEmpty()) return;
    try {
      var ranks = new RankingStore(app).awaitReady();
      var next = new HashMap<String, PhotoContents.Identity>();
      for (var entry : before.links.entrySet()) {
        var id = entry.getValue();
        next.put(entry.getKey(), id.resolved(id.aliases(), ranks));
      }
      synchronized (PhotoContentIndex.class) {
        if (active == before && publishVerified(before.mount, next)) EarlyDisplay.changed();
      }
    } catch (IOException | RuntimeException unavailable) {
      DiagnosticLog.exception("index.records", "unavailable", unavailable);
    }
  }

  // A process restart clears the in-memory links. Revalidate the persisted index without
  // replacing an active publication or superseding an in-flight verification.
  static synchronized void resumeSaved(Context context, long mount, long updated) {
    if ((active.mount == mount && !active.links.isEmpty())
        || (pending != null && !pending.isDone())) return;
    schedule(context, mount, updated);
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
      String sha, long bytes, Map<String, PhotoContents.Identity> known) {
    var prior =
        known.computeIfAbsent(sha, key -> new PhotoContents.Identity(key, bytes, key, key, key));
    return prior.bytes() == bytes ? prior : null;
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

  record Revision(String volume, String epoch, long row, long size, long added, long modified) {
    boolean matches(
        String observedVolume,
        String observedEpoch,
        long id,
        long bytes,
        long birth,
        long change,
        int pending,
        int trashed) {
      return volume.equals(observedVolume)
          && epoch.equals(observedEpoch)
          && row == id
          && size == bytes
          && added == birth
          && modified == change
          && pending == 0
          && trashed == 0;
    }

    static Revision of(MediaRevision media, long bytes) {
      return new Revision(
          MediaStore.getVolumeName(media.canonical()),
          media.epoch(),
          ContentUris.parseId(media.canonical()),
          bytes,
          media.added(),
          media.modified());
    }
  }

  // One provider query per batch rather than one round trip per imported image.
  private static Set<Revision> currentRows(
      Context app, Collection<PhotoRepository.Photo> photos, BooleanSupplier stopped)
      throws IOException {
    var revisions = new ArrayList<Revision>();
    for (var photo : photos)
      if (photo.mediaRevision != null) revisions.add(Revision.of(photo.mediaRevision, photo.size));
    return currentRevisions(app, revisions, stopped);
  }

  static Set<Revision> currentRevisions(
      Context app, Collection<Revision> revisions, BooleanSupplier stopped) throws IOException {
    var grouped = new HashMap<String, Map<Long, Revision>>();
    for (var r : revisions) grouped.computeIfAbsent(r.volume, k -> new HashMap<>()).put(r.row, r);
    var result = new HashSet<Revision>();
    String[] fields = {
      "volume_name",
      "_id",
      "_size",
      "generation_added",
      "generation_modified",
      "is_pending",
      "is_trashed"
    };
    for (var group : grouped.entrySet()) {
      String volume = group.getKey();
      var ids = new ArrayList<>(group.getValue().keySet());
      try {
        String epoch = MediaStore.getVersion(app, volume);
        var checked = new HashSet<Revision>();
        for (int first = 0; first < ids.size(); first += 256) {
          PhotoMove.check(stopped);
          var batch = ids.subList(first, Math.min(first + 256, ids.size()));
          String[] args = batch.stream().map(String::valueOf).toArray(String[]::new);
          try (var rows =
              app.getContentResolver()
                  .query(
                      MediaStore.Files.getContentUri(volume),
                      fields,
                      "_id IN (" + String.join(",", Collections.nCopies(args.length, "?")) + ")",
                      args,
                      null)) {
            if (rows == null) continue;
            while (rows.moveToNext()) {
              var r = group.getValue().get(rows.getLong(1));
              if (r != null
                  && !rows.isNull(1)
                  && !rows.isNull(2)
                  && !rows.isNull(3)
                  && !rows.isNull(4)
                  && !rows.isNull(5)
                  && !rows.isNull(6)
                  && r.matches(
                      rows.getString(0),
                      epoch,
                      rows.getLong(1),
                      rows.getLong(2),
                      rows.getLong(3),
                      rows.getLong(4),
                      rows.getInt(5),
                      rows.getInt(6))) checked.add(r);
            }
          }
        }
        if (epoch != null && epoch.equals(MediaStore.getVersion(app, volume)))
          result.addAll(checked);
      } catch (RuntimeException unavailable) {
        PhotoMove.check(stopped);
      }
    }
    return result;
  }

  private static void requireCurrent(Context app, PhotoRepository.Photo photo, Set<Revision> live)
      throws IOException {
    PhotoRepository.requireReadableLibraryUri(photo.uri);
    var media = photo.mediaRevision;
    if (media != null && !live.contains(Revision.of(media, photo.size)))
      throw new ShareSourceRevision.Changed();
    if (MediaStore.AUTHORITY.equals(photo.uri.getAuthority())) {
      if (media == null) {
        if (photo.shareSourceRevision == null) throw new ShareSourceRevision.Changed();
        ShareSourceRevision.requireCurrent(app, photo);
      } else if (ContentUris.parseId(photo.uri) != ContentUris.parseId(media.canonical())
          || !PhotoStorage.volumeOf(photo.uri).equals(MediaStore.getVolumeName(media.canonical())))
        throw new ShareSourceRevision.Changed();
    } else {
      if (!PhotoRepository.currentDocumentMatches(app, photo))
        throw new ShareSourceRevision.Changed();
      if (media != null) PhotoRepository.verifyStagedDocument(app, media.canonical(), photo);
    }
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
      try (var moves = new PhotoMoveStore(app)) {
        moves.addPublishedDigests(imports, stopped);
      }
      var old = catalog.records();
      var known = new HashMap<>(old);
      var files = catalog.files();
      var owners = catalog.aliases();
      var addedAliases = new HashMap<String, String>();
      var sizes = new HashSet<Long>();
      var conflicts = new HashSet<String>();
      for (var id : old.values()) {
        for (String key : List.of(id.selection(), id.history(), id.previous())) {
          String prior = owners.putIfAbsent(key, id.sha());
          if (prior != null && !prior.equals(id.sha())) {
            conflicts.add(prior);
            conflicts.add(id.sha());
          }
        }
      }
      for (var binding : owners.entrySet()) {
        var id = old.get(binding.getValue());
        if (id != null && (shared.contains(binding.getKey()) || ranks.hasFlag(binding.getKey())))
          sizes.add(id.bytes());
      }
      observations.values().removeIf(o -> o.mount != mount);
      var candidates = new LinkedHashMap<String, PhotoRepository.Photo>();
      var links = new HashMap<String, PhotoContents.Identity>();
      var priority = new HashSet<String>();
      for (var o : observations.values())
        if (o.mount == mount) {
          priority.add(o.photo.snapshotCacheKey());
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
            if (photo.size <= 0 || photo.isVideo()) continue;
            String snapshot = photo.snapshotCacheKey();
            if (photo.isArchived()) {
              // A released receipt has already passed local and remote content verification.
              // Resolve existing aliases without opening a provider or downloading the RAW.
              String digest = E2GalleryMetadata.digest(photo);
              var prior = digest == null ? null : old.get(digest);
              if (prior != null && prior.bytes() == photo.size && !conflicts.contains(digest))
                links.put(snapshot, prior);
              continue;
            }
            if (priority.contains(snapshot)
                || files.containsKey(snapshot)
                || sizes.contains(photo.size)
                || published(photo, imports) != null
                || shared.contains(photo.archiveKey())
                || ranks.hasFlag(photo.archiveKey())) candidates.put(snapshot, photo);
          } while (rows.moveToNext());
        }
      }
      int archivedCount = links.size();
      var live = currentRows(app, candidates.values(), stopped);
      var changes = new HashMap<String, PhotoContents.FileKey>();
      var additions = new ArrayList<PhotoContents.Identity>();
      int selected = 0, sharedCount = 0, rejected = 0, hashed = 0, reused = 0;
      int changed = 0, missing = 0, denied = 0, conflict = 0, other = 0;
      for (var entry : candidates.entrySet()) {
        PhotoMove.check(stopped);
        String snapshot = entry.getKey();
        var photo = entry.getValue();
        run.update(
            GalleryProgress.Stage.RECOVERY,
            links.size() + rejected,
            candidates.size() + archivedCount);
        try {
          String key = photo.archiveKey();
          requireCurrent(app, photo, live);
          var cached = files.get(snapshot);
          String digest = published(photo, imports);
          if (digest == null) {
            var file = inspect(app, photo, cached, stopped);
            digest = file.sha();
            if (file.equals(cached)) reused++;
            else {
              requireCurrent(
                  app,
                  photo,
                  photo.mediaRevision == null ? live : currentRows(app, List.of(photo), stopped));
              hashed++;
              changes.put(snapshot, file);
            }
          } else reused++;
          var id = bind(digest, photo.size, known);
          if (id == null || conflicts.contains(digest)) {
            conflict++;
            changes.remove(snapshot);
            rejected++;
            continue;
          }
          if (old.putIfAbsent(id.sha(), id) == null) additions.add(id);
          links.put(snapshot, id);
          if (owners.putIfAbsent(key, digest) == null) addedAliases.put(key, digest);
        } catch (IOException | RuntimeException failure) {
          PhotoMove.check(stopped);
          if (failure instanceof ShareSourceRevision.Changed) changed++;
          else if (failure instanceof FileNotFoundException) missing++;
          else if (failure instanceof SecurityException) denied++;
          else other++;
          rejected++;
        }
        // Bound repeated I/O if another gallery publication interrupts this pass.
        if (changes.size() >= 32) {
          PhotoMove.check(stopped);
          catalog.save(additions, changes);
          catalog.remember(addedAliases);
          addedAliases.clear();
          changes.clear();
          additions.clear();
        }
      }
      PhotoMove.check(stopped);
      if (!additions.isEmpty() || !changes.isEmpty()) catalog.save(additions, changes);
      catalog.remember(addedAliases);
      var aliases = new HashMap<String, Set<String>>();
      owners.forEach((key, sha) -> aliases.computeIfAbsent(sha, k -> new HashSet<>()).add(key));
      var latestRanks = new RankingStore(app).awaitReady();
      var resolved = new HashMap<String, PhotoContents.Identity>();
      for (var entry : links.entrySet()) {
        var id = entry.getValue();
        var pointer = resolved.get(id.sha());
        if (pointer == null) {
          pointer = id.resolved(aliases.getOrDefault(id.sha(), Set.of()), latestRanks);
          resolved.put(id.sha(), pointer);
        }
        entry.setValue(pointer);
      }
      // A long hash pass must not publish a receipt for a row changed while
      // a different file was being checked.
      var atPublication = currentRows(app, candidates.values(), stopped);
      var iterator = links.entrySet().iterator();
      while (iterator.hasNext()) {
        var entry = iterator.next();
        var photo = candidates.get(entry.getKey());
        if (photo != null
            && photo.mediaRevision != null
            && !atPublication.contains(Revision.of(photo.mediaRevision, photo.size))) {
          iterator.remove();
          changed++;
          rejected++;
          continue;
        }
        var pointer = entry.getValue();
        if (latestRanks.selected(pointer.selection())) selected++;
        if (!Collections.disjoint(shared, pointer.aliases())) sharedCount++;
      }
      PhotoMove.check(stopped);
      synchronized (PhotoContentIndex.class) {
        if (!current(mount, updated)) return;
        priority.forEach(observations::remove);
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
          reused,
          "revision_changed",
          changed,
          "file_missing",
          missing,
          "access_denied",
          denied,
          "identity_conflict",
          conflict,
          "other_failure",
          other);
      run.recovered(links.size(), rejected);
    }
  }
}
