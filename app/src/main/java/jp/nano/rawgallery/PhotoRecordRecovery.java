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

  record Link(String oldKey, boolean useSelection, boolean restored) {
    String selection(String current) {
      return useSelection ? oldKey : current;
    }

    String history(String current) {
      return restored ? current : oldKey;
    }
  }

  static Link link(String current, String other, boolean restored, RankingStore.Snapshot ranks)
      throws IOException {
    String detached = restored ? other : current;
    return new Link(other, restored == ranks.hasFlag(detached), restored);
  }

  static boolean notifyChange(long before, long after, Map<?, ?> previous, Map<?, ?> next) {
    return !previous.equals(next) || (before != after && !next.isEmpty());
  }

  record Candidate(
      String key, String birth, String target, boolean selected, boolean shared, String path) {
    boolean legacy() {
      return !birth.startsWith("staged-birth\n");
    }
  }

  record Verified(String snapshot, Link link, String sha, StagedFileWitness witness) {}

  private record Overlay(long mount, Map<String, Verified> links) {}

  private static final Overlay EMPTY = new Overlay(-1, Map.of());
  private static volatile Overlay active = EMPTY;
  // Cached witnesses can avoid a second hash, but can never authorize a lookup.
  private static volatile Overlay proofs = EMPTY;

  static synchronized boolean publishVerified(long mount, Map<String, Verified> links) {
    var previous = active;
    active = new Overlay(mount, Map.copyOf(links));
    proofs = active;
    return notifyChange(previous.mount, mount, previous.links, links);
  }

  static synchronized boolean invalidatePublication() {
    latest = 0;
    if (pending != null) pending.cancel(false);
    boolean changed = !active.links.isEmpty();
    active = EMPTY;
    return changed;
  }

  static Link lookup(PhotoRepository.Photo photo) {
    var state = active;
    if (state.links.isEmpty()) return null;
    Verified verified;
    try {
      verified = state.links.get(photo.archiveKey());
    } catch (IOException unavailable) {
      return null;
    }
    return verified != null
            && state.mount == GalleryRemount.state.stableGeneration()
            && verified.snapshot.equals(photo.snapshotCacheKey())
        ? verified.link
        : null;
  }

  private static final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1);
  private static long latest, latestMount;
  private static ScheduledFuture<?> pending, edited;

  private record Observed(long mount, PhotoRepository.Photo photo) {}

  private static final Map<String, Observed> observations = new ConcurrentHashMap<>();

  // An index publication can overtake the Sharesheet callback or the star write.
  // Keep the operated document, never just its filename, until its own bytes are checked.
  static void observe(PhotoRepository.Photo photo) {
    if (photo.uri == null
        || photo.records != null
        || photo.mediaRevision != null
        || photo.movedIdentity == null
        || PhotoRepository.cameraSyncDocumentPath(photo.uri) == null
        || GalleryRemount.volume(photo.uri) == null) return;
    long mount = GalleryRemount.state.stableGeneration();
    if (mount >= 0) observations.put(PhotoIdentityIndex.path(photo), new Observed(mount, photo));
  }

  // Do not block a star tap or the Sharesheet callback on media I/O. Requests for
  // a burst of edits share one check, queued after any in-flight verification.
  static synchronized void changed(Context context) {
    if (latest == 0) return;
    if (edited != null && !edited.isDone()) return;
    var app = context.getApplicationContext();
    edited =
        worker.schedule(
            () -> {
              synchronized (PhotoRecordRecovery.class) {
                if (!current(latestMount, latest)) return;
                edited = null;
                if (!observations.isEmpty()) schedule(app, latestMount, latest);
                // A selection may have committed just after a verification captured its snapshot.
                // Re-evaluate key choice on this serial worker without rereading the originals.
                if (active.mount == latestMount && !active.links.isEmpty()) {
                  try {
                    var ranks = new RankingStore(app).snapshot();
                    var updated = refreshSelections(active.links, ranks);
                    if (publishVerified(active.mount, updated)) EarlyDisplay.changed();
                  } catch (IOException unavailable) {
                    schedule(app, latestMount, latest);
                  }
                }
              }
            },
            1,
            TimeUnit.SECONDS);
  }

  static Map<String, Verified> refreshSelections(
      Map<String, Verified> links, RankingStore.Snapshot ranks) throws IOException {
    var refreshed = new HashMap<>(links);
    for (var entry : refreshed.entrySet()) {
      var v = entry.getValue();
      var next = link(entry.getKey(), v.link.oldKey, v.link.restored, ranks);
      if (!next.equals(v.link)) entry.setValue(new Verified(v.snapshot, next, v.sha, v.witness));
    }
    return refreshed;
  }

  static synchronized void schedule(Context context, long mount, long updated) {
    if (pending != null && !pending.isDone() && latest == updated && latestMount == mount) return;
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
                    recover(app, mount, updated, stopped, run);
                  } catch (IOException | RuntimeException unavailable) {
                    if (!(unavailable instanceof InterruptedIOException)) run.fail();
                    throw unavailable;
                  }
                }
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

    Set<String> recordedDocuments = new HashSet<>();
    try (var docs =
        db.rawQuery(
            "SELECT location,archive_key FROM local_photos WHERE media_version LIKE 'staged-document%' OR (media_version='' AND move_uri IS NULL)",
            null)) {
      while (docs.moveToNext()) {
        PhotoMove.check(stopped);
        var key = docs.getString(1);

        int end = docs.getString(0).indexOf('\n');
        if (end > 0 && (shared.contains(key) || ranks.hasFlag(key)))
          recordedDocuments.add(docs.getString(0).substring(0, end));
      }
    }
    Map<String, Candidate> result = new HashMap<>();
    Set<String> duplicate = new HashSet<>();
    Set<String> seen = new HashSet<>(), reused = new HashSet<>();
    var selectedDigests = ranks.selectionDigests();
    try (var rows =
        db.rawQuery(
            "SELECT location,archive_key,media_version,move_uri FROM local_photos WHERE move_uri IS NOT NULL AND (media_version LIKE 'staged-birth%' OR instr(media_version,move_uri||char(10))=1)",
            null)) {
      while (rows.moveToNext()) {
        PhotoMove.check(stopped);
        String location = rows.getString(0);
        int end = location.indexOf('\n');
        if (end <= 0) continue;
        String key = rows.getString(1);
        boolean selected = selectedDigests.contains(PhotoKeyDigest.sha256(key));
        String path = location.substring(0, end);
        if (!selected
            && !shared.contains(key)
            && !ranks.hasFlag(key)
            && !recordedDocuments.contains(path)) continue;
        if (!seen.add(key)) reused.add(key);
        var candidate =
            new Candidate(
                key, rows.getString(2), rows.getString(3), selected, shared.contains(key), path);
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

  private static void recover(
      Context app, long mount, long updated, BooleanSupplier stopped, GalleryProgress.Run run)
      throws IOException {
    run.update(GalleryProgress.Stage.RECOVERY, 0, -1);
    var ranks = new RankingStore(app).awaitReady();
    try (var store = new PhotoMoveStore(app);
        var history = new ShareHistoryStore(app);
        var gallery = new GalleryIndex(app);
        var mover = new PhotoMove(app)) {
      long moveRevision = store.revision();
      var shared = history.snapshot().keySet();
      observations.values().removeIf(o -> o.mount != mount);
      var sources = candidates(store.getReadableDatabase(), ranks, shared, stopped);
      var reindexed = ReindexedRecords.load(store.getReadableDatabase(), ranks, shared, stopped);
      // A remembered pair is only a candidate. A returning MediaStore row must still
      // pass the same receipt and full-content proof before using the other key.
      var pairs = app.getSharedPreferences("verified-photo-record-pairs", Context.MODE_PRIVATE);
      var remembered = pairs.getAll();
      var visible = new HashSet<String>();
      var possible = new HashMap<String, PhotoRepository.Photo>();
      var ambiguous = new HashSet<String>();
      var db = gallery.getReadableDatabase();
      int after = -1;
      while (!sources.isEmpty() || !reindexed.isEmpty()) {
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
            if (photo.isVideo() || photo.isArchived()) continue;
            String path = PhotoIdentityIndex.path(photo);
            if ((sources.containsKey(path) || reindexed.containsKey(path))
                && possible.put(path, photo) != null) ambiguous.add(path);
          } while (rows.moveToNext());
        }
      }
      var links = new HashMap<String, Verified>();
      var remember = pairs.edit();
      var detachedKeys = new HashMap<String, String>();
      var trace = new RecordEvidence.Trace();
      int selected = 0, histories = 0, rejected = 0;
      for (var entry : possible.entrySet()) {
        PhotoMove.check(stopped);
        var old = sources.get(entry.getKey());
        var photo = entry.getValue();
        String key = photo.archiveKey();
        if (old == null || photo.movedIdentity == null) continue;
        boolean restored = key.equals(old.key);
        if ((!restored && visible.contains(old.key))
            || ambiguous.contains(key)
            || ambiguous.contains(entry.getKey())) continue;
        try {
          trace.stage = RecordEvidence.Stage.OTHER;
          String pairId = PhotoKeyDigest.sha256(old.birth + "\n" + old.key);
          String detached = key;
          if (restored) {
            var observed = observations.get(entry.getKey());
            if (observed != null
                && observed.mount == mount
                && !observed.photo.archiveKey().equals(key)) {
              detached = observed.photo.archiveKey();
              if (visible.contains(detached)
                  || (!shared.contains(detached) && !ranks.hasFlag(detached))) continue;
              verifyCandidate(app, store, mover, old, observed.photo, ranks, null, stopped, trace);
            } else if (remembered.get(pairId) instanceof String saved
                && saved.matches("[0-9a-f]{64}")
                && !visible.contains(saved)) {
              detached = saved;
            } else continue;
            if (!shared.contains(detached) && !ranks.hasFlag(detached)) continue;
          }
          var prior = proofs.mount == mount ? proofs.links.get(key) : null;
          var verified =
              verifyCandidate(app, store, mover, old, photo, ranks, prior, stopped, trace);
          if (old.legacy()) trace.legacy++;
          links.put(key, verified);
          detachedKeys.put(key, detached);
          if (!detached.equals(remembered.get(pairId))) remember.putString(pairId, detached);
        } catch (IOException | RuntimeException invalid) {
          PhotoMove.check(stopped);
          trace.failed(invalid);
          rejected++;
        }
        // Some visible candidates already have their original key and need no verification.
        run.update(GalleryProgress.Stage.RECOVERY, links.size() + rejected, -1);
      }
      PhotoMove.check(stopped);
      var unique = new HashMap<String, ReindexedRecords.Source>();
      var multiple = new HashSet<String>();
      for (var entry : possible.entrySet()) {
        var source =
            ReindexedRecords.choose(reindexed.get(entry.getKey()), visible, entry.getValue());
        if (source != null && unique.put(source.key(), source) != null) multiple.add(source.key());
      }
      var reserved = new HashSet<String>();
      for (var v : links.values()) reserved.add(v.link.oldKey);
      trace.archive = new LegacyArchiveMoveProof.Records(app).read(stopped).records();
      int checked = 0;
      for (var entry : possible.entrySet()) {
        PhotoMove.check(stopped);
        var photo = entry.getValue();
        String key = photo.archiveKey();
        var source = ReindexedRecords.choose(reindexed.get(entry.getKey()), visible, photo);
        if (source == null
            || multiple.contains(source.key())
            || reserved.contains(source.key())
            || ambiguous.contains(entry.getKey())
            || ambiguous.contains(key)
            || links.containsKey(key)) continue;
        try {
          trace.stage = RecordEvidence.Stage.OTHER;
          var target = mover.reindexedTarget(store, photo, source, trace);
          var prior = proofs.mount == mount ? proofs.links.get(key) : null;
          var witness = verify(app, target, prior, stopped, trace);
          trace.require(
              target.equals(mover.reindexedTarget(store, photo, source, trace)),
              RecordEvidence.Stage.RECHECK);
          links.put(
              key,
              new Verified(
                  photo.snapshotCacheKey(),
                  link(key, source.key(), false, ranks),
                  target.sha(),
                  witness));
          detachedKeys.put(key, key);
        } catch (IOException | RuntimeException invalid) {
          PhotoMove.check(stopped);
          trace.failed(invalid);
          rejected++;
        }
        checked++;
        run.update(GalleryProgress.Stage.RECOVERY, links.size() + rejected, -1);
      }
      PhotoMove.check(stopped);
      if (moveRevision != store.revision()) throw new InterruptedIOException();
      // A selection during a long verification only affects the final choice of key.
      var latestRanks = new RankingStore(app).awaitReady();
      for (var entry : links.entrySet()) {
        var key = entry.getKey();
        var verified = entry.getValue();
        boolean restored = verified.link.oldKey.equals(key);
        var other = restored ? detachedKeys.get(key) : verified.link.oldKey;
        var link = link(key, other, restored, latestRanks);
        entry.setValue(new Verified(verified.snapshot, link, verified.sha, verified.witness));
        if (link.useSelection && latestRanks.selected(other)) selected++;
        if (shared.contains(other)) histories++;
      }
      PhotoMove.check(stopped);
      // Commit a complete verified set before advertising success. Keep old preferences
      // and handoff rows intact; only the content-addressed references are new.
      var confirmed = new HashMap<String, PhotoContents.Identity>();
      var cache = new HashMap<String, PhotoContents.FileKey>();
      for (var entry : links.entrySet()) {
        String key = entry.getKey();
        var v = entry.getValue();
        var link = v.link();
        var id =
            new PhotoContents.Identity(
                v.sha(),
                v.witness().size(),
                link.selection(key),
                link.history(key),
                link.restored() ? link.oldKey() : key);
        confirmed.put(v.snapshot(), id);
        cache.put(
            v.snapshot(), new PhotoContents.FileKey(v.sha(), PhotoContents.token(v.witness())));
      }
      PhotoMove.check(stopped);
      try (var catalog = new PhotoContents(app)) {
        trace.persisted = persist(catalog, confirmed, cache, trace);
      }
      synchronized (PhotoRecordRecovery.class) {
        if (!current(mount, updated)) return;
        boolean changed = publishVerified(mount, links);
        remember.apply();
        var verifiedKeys = new HashSet<>(detachedKeys.values());
        observations
            .entrySet()
            .removeIf(e -> verifiedKeys.contains(e.getValue().photo.movedIdentity.archiveKey()));
        if (changed) EarlyDisplay.changed();
      }
      trace.log(sources.size() + checked, links.size(), selected, histories, rejected);
      run.recovered(links.size(), rejected);
    }
  }

  private static List<String> keys(PhotoContents.Identity id) {
    return List.of(id.selection(), id.history(), id.previous());
  }

  // Distinct registrations of the same verified bytes may have independent edits.
  // Retain every proved key without reassigning a key already owned by another digest.
  static int persist(
      PhotoContents catalog,
      Map<String, PhotoContents.Identity> confirmed,
      Map<String, PhotoContents.FileKey> files,
      RecordEvidence.Trace trace)
      throws IOException {
    var clashes = new HashSet<String>();
    var db = catalog.getWritableDatabase();
    db.beginTransaction();
    try {
      var known = catalog.records();
      var claims = catalog.aliases();
      for (var id : known.values())
        for (String key : keys(id)) {
          String prior = claims.putIfAbsent(key, id.sha());
          if (prior != null && !prior.equals(id.sha())) clashes.add(key);
        }
      for (var id : confirmed.values()) {
        if (known.containsKey(id.sha()) && !known.get(id.sha()).equals(id)) trace.different++;
        for (String key : keys(id)) {
          String prior = claims.putIfAbsent(key, id.sha());
          if (prior != null && !prior.equals(id.sha())) clashes.add(key);
        }
      }
      var added = new HashMap<String, PhotoContents.Identity>();
      var verified = new HashMap<String, PhotoContents.FileKey>();
      var aliases = new HashMap<String, String>();
      for (var entry : confirmed.entrySet()) {
        var id = entry.getValue();
        var saved = known.get(id.sha());
        var file = files.get(entry.getKey());
        if (file == null
            || !file.sha().equals(id.sha())
            || !Collections.disjoint(keys(id), clashes)
            || (saved != null && saved.bytes() != id.bytes())) {
          trace.conflicting++;
          continue;
        }
        if (saved == null) added.putIfAbsent(id.sha(), id);
        for (var key : keys(id)) aliases.put(key, id.sha());
        verified.put(entry.getKey(), file);
      }
      catalog.save(added.values(), verified);
      catalog.remember(aliases);
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
    var saved = catalog.records();
    var storedFiles = catalog.files();
    var storedAliases = catalog.aliases();
    int durable = 0;
    for (var entry : confirmed.entrySet()) {
      var id = entry.getValue();
      var file = files.get(entry.getKey());
      if (file != null
          && Collections.disjoint(keys(id), clashes)
          && file.sha().equals(id.sha())
          && file.equals(storedFiles.get(entry.getKey()))
          && saved.containsKey(id.sha())
          && saved.get(id.sha()).bytes() == id.bytes()
          && keys(id).stream().allMatch(k -> id.sha().equals(storedAliases.get(k)))) durable++;
    }
    return durable;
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
    return verifyCandidate(
        app, store, mover, old, photo, ranks, prior, stopped, new RecordEvidence.Trace());
  }

  static Verified verifyCandidate(
      Context app,
      PhotoMoveStore store,
      PhotoMove mover,
      Candidate old,
      PhotoRepository.Photo photo,
      RankingStore.Snapshot ranks,
      Verified prior,
      BooleanSupplier stopped,
      RecordEvidence.Trace trace)
      throws IOException {
    PhotoMove.check(stopped);
    var target = mover.recordTarget(store, photo, old, trace);
    var proof = verify(app, target, prior, stopped, trace);
    trace.require(
        target.equals(mover.recordTarget(store, photo, old, trace)), RecordEvidence.Stage.RECHECK);
    trace.stage = RecordEvidence.Stage.RECHECK;
    PhotoMove.check(stopped);
    return new Verified(
        photo.snapshotCacheKey(),
        link(photo.archiveKey(), old.key, false, ranks),
        target.sha(),
        proof);
  }

  private static StagedFileWitness verify(
      Context app,
      PhotoMove.DisplayTarget target,
      Verified prior,
      BooleanSupplier stopped,
      RecordEvidence.Trace trace)
      throws IOException {
    trace.stage = RecordEvidence.Stage.OPEN;
    var resolver = app.getContentResolver();
    try (var fd = resolver.openFileDescriptor(target.uri(), "r")) {
      trace.stage = RecordEvidence.Stage.WITNESS;
      var witness = StagedFileWitness.read(fd, target.bytes());
      if (prior == null || !prior.sha.equals(target.sha()) || !witness.equals(prior.witness)) {
        trace.stage = RecordEvidence.Stage.READ;
        try (var input = new ParcelFileDescriptor.AutoCloseInputStream(fd.dup())) {
          PhotoMove.verifyStagedBytes(input, target.bytes(), target.sha(), stopped);
        }
      }
      trace.stage = RecordEvidence.Stage.RECHECK;
      witness.requireSame(fd);
      try (var reopened = resolver.openFileDescriptor(target.uri(), "r")) {
        witness.requireSame(reopened);
      }
      return witness;
    }
  }
}
