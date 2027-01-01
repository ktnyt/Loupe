package jp.nano.rawgallery;

import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.sqlite.*;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.ToLongBiFunction;
import jp.nano.rawgallery.camera.CameraImportLedger;

/** Rebuildable browsing index; never participates in backup or deletion decisions. */
final class GalleryIndex extends SQLiteOpenHelper {
  static final java.util.concurrent.ExecutorService WORKER =
      new DiagnosticExecutor("GalleryIndex.worker", 1);
  private static final int METADATA_BATCH_SIZE = 64;
  private static final String COLS =
      "uri,name,folder,size,modified,taken,added,created,archive_key,tag_source,sort_time,"
          + "media_uri,media_epoch,media_birth,media_revision,share_epoch,share_birth,share_revision";
  private static final String BURST_GAP_PREFIX = ":burst-gap-ms:";
  private static final String BURST_RULE_MARKER = ":burst-number-v1:";
  private static final int BURST_GAP_SIGNATURE_LENGTH =
      BURST_GAP_PREFIX.length() + 10 + BURST_RULE_MARKER.length();

  private final Context context;

  static final String FILE_NAME = "gallery-index.db";

  GalleryIndex(Context c) {
    super(c, FILE_NAME, null, 6);
    context = c.getApplicationContext();
    setWriteAheadLoggingEnabled(true);
  }

  public void onCreate(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE photos (ordinal INTEGER PRIMARY KEY, bundle INTEGER, camera TEXT, uri"
            + " TEXT,name TEXT,folder TEXT,size INTEGER,modified INTEGER,taken INTEGER,added"
            + " INTEGER,created INTEGER,archive_key TEXT,tag_source TEXT,sort_time INTEGER,album_folder TEXT,"
            + "media_uri TEXT,media_epoch TEXT,media_birth INTEGER,media_revision INTEGER,"
            + "share_epoch TEXT,share_birth INTEGER,share_revision INTEGER)");
    db.execSQL("CREATE INDEX photo_album_folder ON photos(album_folder,ordinal)");
    db.execSQL("CREATE TABLE albums (folder TEXT PRIMARY KEY,count INTEGER,cover INTEGER)");
    db.execSQL("CREATE TABLE state (id INTEGER PRIMARY KEY,signature TEXT,updated INTEGER)");
    RemovableGalleryAlbums.create(db);
  }

  public void onUpgrade(SQLiteDatabase db, int old, int next) {
    if (old < 2) {
      db.execSQL("ALTER TABLE photos ADD COLUMN archive_key TEXT");
      db.execSQL("ALTER TABLE photos ADD COLUMN tag_source TEXT");
      db.execSQL("ALTER TABLE photos ADD COLUMN sort_time INTEGER");
    }
    if (old < 3) {
      db.execSQL("ALTER TABLE photos ADD COLUMN album_folder TEXT");
      db.execSQL("UPDATE photos SET album_folder=folder");
      try (Cursor rows =
          db.rawQuery(
              "SELECT ordinal,uri,folder FROM photos WHERE uri LIKE 'content://com.android.externalstorage.documents/%'",
              null)) {
        while (rows.moveToNext()) {
          String folder = rows.getString(2);
          String album = PhotoRepository.cameraSyncAlbum(Uri.parse(rows.getString(1)), folder);
          if (!Objects.equals(folder, album))
            db.execSQL(
                "UPDATE photos SET album_folder=? WHERE ordinal=?",
                new Object[] {album, rows.getLong(0)});
        }
      }
      db.execSQL("DROP INDEX IF EXISTS photo_folder");
      db.execSQL("CREATE INDEX photo_album_folder ON photos(album_folder,ordinal)");
      db.delete("albums", null, null);
      db.execSQL(
          "INSERT INTO albums SELECT album_folder,COUNT(*),MIN(ordinal) FROM photos GROUP BY album_folder");
    }
    if (old < 4) {
      db.execSQL("ALTER TABLE photos ADD COLUMN media_uri TEXT");
      db.execSQL("ALTER TABLE photos ADD COLUMN media_epoch TEXT");
      db.execSQL("ALTER TABLE photos ADD COLUMN media_birth INTEGER");
      db.execSQL("ALTER TABLE photos ADD COLUMN media_revision INTEGER");
      db.delete("state", null, null);
    }
    if (old < 5) {
      RemovableGalleryAlbums.create(db);
      RemovableGalleryAlbums.seed(
          db,
          RemovableGalleryAlbums.canRetainMedia(context),
          RemovableGalleryAlbums.readableTrees(context));
    }
    if (old < 6 && next >= 6) {
      db.execSQL("ALTER TABLE photos ADD COLUMN share_epoch TEXT");
      db.execSQL("ALTER TABLE photos ADD COLUMN share_birth INTEGER");
      db.execSQL("ALTER TABLE photos ADD COLUMN share_revision INTEGER");
      db.delete("state", null, null);
    }
  }

  static final class Album {
    final String folder;
    final int count;
    final PhotoRepository.Photo cover;
    final long position;
    final String volume;

    Album(String folder, int count, PhotoRepository.Photo cover) {
      this(folder, count, cover, cover == null ? Long.MIN_VALUE : cover.sortTime());
    }

    Album(String folder, int count, PhotoRepository.Photo cover, long position) {
      this(folder, count, cover, position, null);
    }

    Album(
        String folder,
        int count,
        PhotoRepository.Photo cover,
        long position,
        String unavailableVolume) {
      this.volume = cover == null ? unavailableVolume : GalleryRemount.volume(cover.uri);
      this.position = position;
      this.folder = folder;
      this.count = count;
      this.cover = cover;
    }

    String name() {
      String s = folder.replaceAll("/+$", "");
      int n = s.lastIndexOf('/');
      return n < 0 ? s : s.substring(n + 1);
    }
  }

  static final class Snapshot {
    final List<PhotoRepository.Photo> photos = new ArrayList<>();
    final List<List<Integer>> bundles = new ArrayList<>();
    int burstGapMillis = -1;
  }

  static Cursor storageRows(SQLiteDatabase db, int after) {
    return db.rawQuery(
        "SELECT state.updated,ordinal,bundle,"
            + COLS
            + " FROM state LEFT JOIN photos ON ordinal>? WHERE state.id=1 ORDER BY ordinal LIMIT 256",
        new String[] {Integer.toString(after)});
  }

  static Cursor albumRows(SQLiteDatabase db, String folder) {
    return db.rawQuery(
        "SELECT " + COLS + " FROM photos WHERE album_folder=? ORDER BY ordinal",
        new String[] {folder});
  }

  static PhotoRepository.Photo photo(Cursor c, int o) {
    return new PhotoRepository.Photo(
        Uri.parse(c.getString(o)),
        c.getString(o + 1),
        c.getString(o + 2),
        c.getLong(o + 3),
        c.getLong(o + 4),
        c.getLong(o + 5),
        c.getLong(o + 6),
        c.getLong(o + 7),
        c.isNull(o + 8)
            ? null
            : new PhotoIdentity(c.getString(o + 8), c.getString(o + 9), c.getLong(o + 10)),
        c.isNull(o + 11)
            ? null
            : new MediaRevision(
                Uri.parse(c.getString(o + 11)),
                c.getString(o + 12),
                c.getLong(o + 13),
                c.getLong(o + 14)),
        c.isNull(o + 15)
            ? null
            : new ShareSourceRevision(c.getString(o + 15), c.getLong(o + 16), c.getLong(o + 17)));
  }

  static final String LIVE_ALBUMS =
      "SELECT a.folder,a.count,p.uri,p.name,p.folder,p.size,p.modified,p.taken,p.added,"
          + "p.created,p.archive_key,p.tag_source,p.sort_time,p.media_uri,p.media_epoch,"
          + "p.media_birth,p.media_revision,p.share_epoch,p.share_birth,p.share_revision,"
          + RemovableGalleryAlbums.sortTime("p")
          + " AS position, NULL AS unavailable_volume FROM albums a JOIN photos p ON p.ordinal=a.cover";

  // Folders can span multiple cards. A different cover alone is not a card change.
  static boolean containsAlbumOn(SQLiteDatabase db, String folder, String volume) {
    return containsAlbumOn(db, folder, volume, null);
  }

  static boolean containsAlbumOn(
      SQLiteDatabase db, String folder, String volume, GalleryRemount.Access access) {
    return containsAlbumOn(db, folder, volume, access, null);
  }

  static boolean containsAlbumOn(
      SQLiteDatabase db,
      String folder,
      String volume,
      GalleryRemount.Access access,
      ContentResolver resolver) {
    try (Cursor rows =
        db.rawQuery("SELECT uri,name FROM photos WHERE album_folder=?", new String[] {folder})) {
      while (rows.moveToNext()) {
        Uri uri = Uri.parse(rows.getString(0));
        if (!volume.equals(GalleryRemount.volume(uri))) continue;
        if (access == null) return true;
        if ("media".equals(uri.getAuthority())) {
          if (access.retain()
              || (VideoFormats.accepts(rows.getString(1)) ? access.videos() : access.images()))
            return true;
          // Android may expose just the user's selection or the app's own media.
          if (resolver != null) {
            try (var item =
                resolver.query(
                    uri, new String[] {MediaStore.MediaColumns.RELATIVE_PATH}, null, null, null)) {
              if (item != null && item.moveToFirst() && folder.equals(item.getString(0)))
                return true;
            } catch (SecurityException | IllegalArgumentException unavailable) {
              // The provider may deny this row independently of the rest of the album.
            }
          }
        } else {
          Uri tree =
              android.provider.DocumentsContract.buildTreeDocumentUri(
                  uri.getAuthority(), android.provider.DocumentsContract.getTreeDocumentId(uri));
          if (access.trees().contains(tree.toString())) return true;
        }
      }
      return false;
    }
  }

  List<Album> albums() {
    return albums(System.currentTimeMillis());
  }

  List<Album> albums(long now) {
    List<Album> result = new ArrayList<>();
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                RemovableGalleryAlbums.UNAVAILABLE_QUERY_PREFIX
                    + LIVE_ALBUMS
                    + RemovableGalleryAlbums.UNAVAILABLE_ALBUMS
                    + " ORDER BY position DESC,1",
                RemovableGalleryAlbums.graceArgs(
                    now,
                    RemovableGalleryAlbums.readableTrees(context),
                    RemovableGalleryAlbums.canRetainMedia(context)))) {
      while (c.moveToNext()) {
        result.add(
            new Album(
                c.getString(0),
                c.getInt(1),
                c.isNull(2) ? null : photo(c, 2),
                c.getLong(20),
                c.getString(21)));
      }
    }
    return result;
  }

  long removableRetryDelayMs(long now) {
    return RemovableGalleryAlbums.retryDelay(context, getReadableDatabase(), now);
  }

  static String normalizedAlbumFolder(String folder) {
    if (folder == null) return null;
    int separator = folder.indexOf(':');
    if (separator <= 0
        || jp.nano.rawgallery.camera.SdSourceRegistrations.normalizeVolumeUuid(
                folder.substring(0, separator))
            == null) return folder;
    String relative = folder.substring(separator + 1);
    return relative.startsWith("Pictures/CameraSync/") ? relative : folder;
  }

  Snapshot load(String folder, String camera) {
    return load(folder, camera, null);
  }

  Snapshot load(String folder, String camera, SdImportLatency.IndexObservations observations) {
    Snapshot result = new Snapshot();
    List<String> where = new ArrayList<>(), args = new ArrayList<>();
    if (folder != null) {
      where.add("album_folder=?");
      args.add(normalizedAlbumFolder(folder));
    }
    if (!camera.equals("すべて")) {
      where.add("camera=?");
      args.add(camera);
    }
    Map<Integer, List<Integer>> groups = new LinkedHashMap<>();
    // Read the grouping marker from the same statement as the photo memberships.
    String query =
        "SELECT "
            + COLS
            + ",bundle,(SELECT substr(signature,1,"
            + BURST_GAP_SIGNATURE_LENGTH
            + ") FROM state WHERE id=1) FROM photos"
            + (where.isEmpty() ? "" : " WHERE " + String.join(" AND ", where))
            + " ORDER BY ordinal";
    try (Cursor c = getReadableDatabase().rawQuery(query, args.toArray(new String[0]))) {
      String firstSignature = null;
      while (c.moveToNext()) {
        int i = result.photos.size();
        String marker = c.getString(19);
        if (i == 0) {
          firstSignature = marker;
          result.burstGapMillis = burstGapFromSignature(marker);
        } else if (result.burstGapMillis >= 0
            && !Objects.equals(firstSignature, marker)
            && result.burstGapMillis != burstGapFromSignature(marker)) {
          // A cursor window refilled after publication may span two grouping settings.
          result.burstGapMillis = -1;
        }
        PhotoRepository.Photo photo = photo(c, 0);
        result.photos.add(photo);
        if (observations != null) observations.read(photo);
        groups.computeIfAbsent(c.getInt(18), k -> new ArrayList<>()).add(i);
      }
    }
    result.bundles.addAll(groups.values());
    return result;
  }

  private static int burstGapFromSignature(String signature) {
    if (signature == null || !signature.startsWith(BURST_GAP_PREFIX)) return -1;
    int end = signature.indexOf(':', BURST_GAP_PREFIX.length());
    if (end < 0 || !signature.startsWith(BURST_RULE_MARKER, end)) return -1;
    try {
      return Integer.parseInt(signature.substring(BURST_GAP_PREFIX.length(), end));
    } catch (NumberFormatException error) {
      return -1;
    }
  }

  private static String signature(Context c, int burstGapMillis) {
    return signature(c, burstGapMillis, MediaStore::getGeneration);
  }

  private static String signature(
      Context c, int burstGapMillis, ToLongBiFunction<Context, String> mediaGeneration) {
    String media;
    try {
      StringBuilder versions = new StringBuilder();
      for (String volume : new TreeSet<>(MediaStore.getExternalVolumeNames(c))) {
        versions
            .append(volume)
            .append(':')
            .append(MediaStore.getVersion(c, volume))
            .append(':')
            .append(mediaGeneration.applyAsLong(c, volume))
            .append(';');
      }
      media = versions.toString();
    } catch (Exception e) {
      media = "unavailable";
    }
    long archiveRevision;
    try (ArchiveStore archive = new ArchiveStore(c)) {
      archiveRevision = archive.indexRevision();
    }
    long e2Revision;
    try (ArchiveStore archive = E2Settings.openRecords(c)) {
      e2Revision = archive.indexRevision();
    }
    long moveRevision;
    try (PhotoMoveStore store = new PhotoMoveStore(c)) {
      moveRevision = store.revision();
    }
    return BURST_GAP_PREFIX
        + burstGapMillis
        + BURST_RULE_MARKER
        + "saf-pending-v1:sd-albums-v1:complete-scan-v1:"
        + RemovableGalleryAlbums.canRetainMedia(c)
        + ":"
        + media
        + ":move-v1:"
        + moveRevision
        + ":capture-order-v1:video-v1:archive-v3:"
        + archiveRevision
        + ":"
        + e2Revision
        + ":"
        + (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            ? c.checkSelfPermission(android.Manifest.permission.READ_MEDIA_VIDEO)
            : PackageManager.PERMISSION_DENIED)
        + ":"
        + (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            ? c.checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES)
            : PackageManager.PERMISSION_DENIED)
        + ":"
        + c.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        + ":"
        + c.checkSelfPermission("android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
        + ":"
        + c.getContentResolver().getPersistedUriPermissions().toString();
  }

  static boolean rebuild(Context context, boolean force, BooleanSupplier cancelled)
      throws Exception {
    return rebuild(context, force, cancelled, CameraImportLedger.get(context), () -> {});
  }

  static boolean rebuild(
      Context context,
      boolean force,
      BooleanSupplier cancelled,
      CameraImportLedger ledger,
      Runnable oriFullRead)
      throws Exception {
    var imported = new ImportedPhotoPreviews(context);
    return rebuild(
        context,
        force,
        cancelled,
        ledger,
        oriFullRead,
        (store, photo) -> {
          var capture = photo.isVideo() ? null : imported.captureMetadata(photo);
          return capture != null ? capture : store.inspectMetadata(photo);
        });
  }

  @FunctionalInterface
  interface MetadataInspector {
    ArchiveStore.RawMetadata inspect(ArchiveStore store, PhotoRepository.Photo photo)
        throws Exception;
  }

  static boolean rebuild(
      Context context,
      boolean force,
      BooleanSupplier cancelled,
      CameraImportLedger ledger,
      Runnable oriFullRead,
      MetadataInspector inspectMetadata)
      throws Exception {
    return rebuild(context, force, cancelled, ledger, oriFullRead, inspectMetadata, null);
  }

  static boolean rebuild(
      Context context,
      boolean force,
      BooleanSupplier cancelled,
      CameraImportLedger ledger,
      Runnable oriFullRead,
      MetadataInspector inspectMetadata,
      ToLongBiFunction<Context, String> mediaGeneration)
      throws Exception {
    Context c = context.getApplicationContext();
    DiagnosticLog.init(c);
    // Only the single index executor retries. Leave no transaction or cursor open while waiting.
    int discarded = 0;
    do {
      long generation = GalleryRemount.state.generation();
      var inventory = GalleryRemount.inventory(c);
      if (!GalleryRemount.state.waiting(inventory, android.os.SystemClock.elapsedRealtime())) {
        try {
          return rebuildStable(
              c,
              force,
              cancelled,
              ledger,
              oriFullRead,
              inspectMetadata,
              mediaGeneration,
              generation,
              inventory);
        } catch (StorageChanged retry) {
          // A single large scan can span several mount cycles. Always allow a fresh attempt.
          if (GalleryRemount.state.withinDeadline(android.os.SystemClock.elapsedRealtime()))
            discarded = 0;
          else if (++discarded >= 4) throw retry;
          // Keep explicit requests forced. Pending media still requires a scan unless a
          // short return passes the full signature and reconciliation checks below.
          if (!GalleryRemount.state.pending()) force = true;
        }
      }
      if (cancelled.getAsBoolean()) return false;
      Thread.sleep(250);
    } while (!cancelled.getAsBoolean());
    return false;
  }

  private static final class StorageChanged extends Exception {}

  static final class IncompleteScan extends java.io.IOException {
    IncompleteScan(String source) {
      super(source);
    }
  }

  // An unused secondary MediaStore volume need not block the first local album.
  private static boolean missingMedia(SQLiteDatabase db, Set<String> unavailable) {
    if (unavailable.isEmpty()) return false;
    try (Cursor rows =
        db.rawQuery(
            "SELECT DISTINCT volume FROM removable_albums WHERE grant_uri='' AND unavailable_since IS NULL",
            null)) {
      while (rows.moveToNext()) {
        if (unavailable.contains("*")
            || GalleryRemount.keys(unavailable).contains(GalleryRemount.key(rows.getString(0))))
          return true;
      }
    }
    return false;
  }

  static PhotoRepository.MediaReady mountedReader(
      Context c,
      SQLiteDatabase db,
      GalleryRemount.Access access,
      RemountState.Inventory inventory,
      long generation,
      long request,
      BooleanSupplier cancelled) {
    return (media, complete, moving, staged) -> {
      if (!access.retain() || !inventory.known() || cancelled.getAsBoolean()) return;

      var volumes = new HashSet<>(GalleryRemount.keys(complete));
      volumes.retainAll(inventory.mounted());
      volumes.retainAll(inventory.listed());
      if (volumes.isEmpty()) return;
      // Only supplement volumes missing from the published gallery. Do not
      // supersede existing SAF aliases, burst groups or historical records.
      try (Cursor rows =
          db.rawQuery(
              "SELECT DISTINCT volume FROM removable_albums WHERE unavailable_since IS NULL",
              null)) {
        while (rows.moveToNext()) volumes.remove(GalleryRemount.key(rows.getString(0)));
      }
      if (volumes.isEmpty()) return;
      var candidates = new LinkedHashMap<String, PhotoRepository.Photo>();
      media.forEach(
          (path, photo) -> {
            if (!path.equals(moving)
                && !path.equals(staged)
                && (photo.mediaRevision != null || photo.shareSourceRevision != null)
                && volumes.contains(GalleryRemount.volume(photo.uri))) candidates.put(path, photo);
          });
      if (candidates.isEmpty()) return;
      try (PhotoMoveStore moves = new PhotoMoveStore(c)) {
        PhotoIdentityIndex.attachKnown(moves.getReadableDatabase(), candidates);
      }
      if (!candidates.isEmpty()
          && !cancelled.getAsBoolean()
          && access.equals(GalleryRemount.Access.read(c)))
        EarlyGallery.showMounted(c, generation, candidates, request);
    };
  }

  private static boolean rebuildStable(
      Context c,
      boolean force,
      BooleanSupplier cancelled,
      CameraImportLedger ledger,
      Runnable oriFullRead,
      MetadataInspector inspectMetadata,
      ToLongBiFunction<Context, String> mediaGeneration,
      long generation,
      RemountState.Inventory inventory)
      throws Exception {
    var sdRebuild = SdImportLatency.rebuildStarted();
    long request = DiagnosticLog.id();
    DiagnosticLog.event("index.start", request, "force", force);
    GalleryProgress.Run progress = null;
    try (GalleryIndex index = new GalleryIndex(c)) {
      int burstGapMillis = BurstGapSettings.readMillis(SettingsRepository.open(c));
      long scanStarted = android.os.SystemClock.elapsedRealtime();
      var recovering = GalleryRemount.state.recovering(scanStarted);
      var access = GalleryRemount.Access.read(c);
      String before =
          mediaGeneration == null
              ? signature(c, burstGapMillis)
              : signature(c, burstGapMillis, mediaGeneration);
      var previous = OriGalleryCapture.Previous.parse(null);
      long previousUpdate = 0;
      try (Cursor state =
          index
              .getReadableDatabase()
              .rawQuery("SELECT signature,updated FROM state WHERE id=1", null)) {
        if (state.moveToFirst()) {
          previous = OriGalleryCapture.Previous.parse(state.getString(0));
          previousUpdate = state.getLong(1);
        }
      }
      Map<String, PhotoRepository.Photo> previousOri = new HashMap<>();
      if (previous.base() != null) {
        try (Cursor rows =
            index
                .getReadableDatabase()
                .rawQuery(
                    "SELECT "
                        + COLS
                        + " FROM photos WHERE media_uri GLOB 'content://media/*/file/*'",
                    null)) {
          while (rows.moveToNext()) {
            if (cancelled.getAsBoolean()) return false;
            PhotoRepository.Photo saved = photo(rows, 0);
            previousOri.put(saved.uri.toString(), saved);
          }
        }
      }
      boolean retainRemovableAlbums = RemovableGalleryAlbums.canRetainMedia(c);
      // A persisted SAF grant does not fingerprint the documents beneath it.
      boolean returned = GalleryRemount.state.shortReturn(inventory, scanStarted, access.trees());
      int reason;
      if (force) reason = 1;
      else if (GalleryProgress.scanIncomplete()) reason = 2;
      else if (GalleryRemount.state.pending() && !returned) reason = 3;
      else if (previous.deferred()) reason = 4;
      else if (RemovableGalleryAlbums.needsReconciliation(
          index.getReadableDatabase(), inventory, System.currentTimeMillis())) reason = 5;
      else if (!before.equals(previous.base())
          || (returned && before.contains(":unavailable:move-v1:"))) reason = 6;
      else if (System.currentTimeMillis() - previousUpdate >= 15 * 60 * 1000) reason = 7;
      else reason = 8;
      if (reason == 8) {
        var priorCandidates =
            OriGalleryCapture.candidates(ledger, List.copyOf(previousOri.values()));
        if (OriGalleryCapture.fingerprint(priorCandidates).equals(previous.candidates())) {
          if (generation != GalleryRemount.state.generation()) throw new StorageChanged();
          if (sdRebuild != null) sdRebuild.unchanged();
          if (returned) {
            if (!GalleryRemount.state.shortReturn(
                    inventory, android.os.SystemClock.elapsedRealtime(), access.trees())
                || !access.equals(GalleryRemount.Access.read(c))
                || generation != GalleryRemount.state.generation()) throw new StorageChanged();
            if (!inventory.equals(GalleryRemount.inventory(c))) throw new StorageChanged();
            GalleryRemount.state.published(generation);
            EarlyDisplay.changed();
            DiagnosticLog.event("index.reused", request);
          }
          PhotoContentIndex.schedule(c, generation, previousUpdate);
          return returned;
        }
      }
      progress = GalleryProgress.startScan();
      var scanRecorder = DiagnosticLog.currentRecorder();
      DiagnosticLog.event("index.scan_start", request, "count", reason);
      if (sdRebuild != null) sdRebuild.scanStarted();
      PhotoRepository.Scan scan =
          new PhotoRepository(c)
              .scanWithVolumes(
                  "すべて",
                  scanRecorder,
                  request,
                  () -> generation != GalleryRemount.state.generation(),
                  progress,
                  access.trees().isEmpty()
                      ? null
                      : mountedReader(
                          c,
                          index.getReadableDatabase(),
                          access,
                          inventory,
                          generation,
                          request,
                          cancelled));
      if (scan == null) throw new StorageChanged();
      if (generation != GalleryRemount.state.generation()) throw new StorageChanged();
      // Leave the last published index, albums and verified history links untouched.
      if (scan.incomplete()
          || (retainRemovableAlbums
              && missingMedia(index.getReadableDatabase(), scan.unavailableMedia()))) {
        if (GalleryRemount.state.withinDeadline(android.os.SystemClock.elapsedRealtime()))
          throw new StorageChanged();
        if (previousUpdate > 0 && generation == GalleryRemount.state.stableGeneration())
          PhotoContentIndex.resumeSaved(c, generation, previousUpdate);
        throw new IncompleteScan(scan.incomplete() ? "primary or folder" : "secondary media");
      }
      List<PhotoRepository.Photo> photos = scan.photos();
      if (sdRebuild != null) sdRebuild.scanReturned(photos.size());
      DiagnosticLog.event("index.scan_end", request, "count", photos.size());
      if (!GalleryRemount.state.valid(
          generation,
          inventory,
          GalleryRemount.inventory(c),
          GalleryRemount.keys(scan.completedRemovableVolumes()),
          scanStarted)) throw new StorageChanged();
      if (!RemovableGalleryAlbums.recovered(index.getReadableDatabase(), scan, access, recovering))
        throw new StorageChanged();
      progress.update(GalleryProgress.Stage.METADATA, 0, photos.size());
      DiagnosticLog.event("index.metadata_start", request);
      Map<String, ArchiveStore.RawMetadata> metadata;
      Set<Uri> noPreviews = new HashSet<>();
      int probes = 0, numbered = 0, failures = 0;
      long probeNs = 0, inspectNs = 0, writeNs = 0;
      int inspected = 0, writes = 0;
      if (sdRebuild != null) sdRebuild.metadataStarted();
      try (ArchiveStore store = new ArchiveStore(c)) {
        metadata = store.metadataSnapshot();
        Map<String, ArchiveStore.RawMetadata> e2Metadata =
            E2Cleanup.localIndexMetadata(c, photos, metadata, cancelled);
        if (e2Metadata == null) return false;
        List<ArchiveStore.IndexMetadata> batch = new ArrayList<>(METADATA_BATCH_SIZE);
        for (int first = 0; first < photos.size(); first += METADATA_BATCH_SIZE) {
          if (generation != GalleryRemount.state.generation()) throw new StorageChanged();
          int end = Math.min(first + METADATA_BATCH_SIZE, photos.size());
          for (int i = first; i < end; i++) {
            progress.update(GalleryProgress.Stage.METADATA, i, photos.size());
            PhotoRepository.Photo p = photos.get(i);
            if (cancelled.getAsBoolean()) return false;
            String key = p.archiveKey();
            boolean captured = E2GalleryMetadata.digest(p) != null;
            ArchiveStore.RawMetadata meta = captured ? null : metadata.get(key);
            boolean insert = false;
            RawPreview.BurstFrame frame = null;
            if (meta == null) {
              if (p.isArchived()) {
                meta =
                    E2Cleanup.archived(p.uri)
                        ? e2Metadata.get(p.uri.getHost())
                        : ArchiveStore.RawMetadata.fromReceipt(store.get(p.uri.getHost()));
              } else {
                // A concurrent producer can fill the cache after the initial snapshot.
                if (!p.isVideo()) meta = store.readMetadata(key);
                if (meta == null) {
                  try {
                    long started = android.os.SystemClock.elapsedRealtimeNanos();
                    try {
                      meta = inspectMetadata.inspect(store, p);
                      if (meta != null) frame = meta.burstFrame;
                    } finally {
                      inspectNs += android.os.SystemClock.elapsedRealtimeNanos() - started;
                      inspected++;
                    }
                    insert = !p.isVideo();
                  } catch (RawPreview.NoPreview unavailable) {
                    // A descriptor close failure still makes this inspection retryable.
                    if (unavailable.getSuppressed().length == 0) noPreviews.add(p.uri);
                  } catch (Exception unavailable) {
                    // A vanished or unreadable original has no new metadata to cache.
                  }
                }
              }
            }
            if (meta == null) {
              // A missing release record must not inherit another photo's cached frame number.
              if (captured) metadata.remove(key);
              continue;
            }
            if (meta.burstFrame == null
                && burstGapMillis > 0
                && meta.taken > 0
                && !burstCamera(meta).isEmpty()
                && ArchiveStore.canProbeBurstFrame(p)) {
              probes++;
              long started = android.os.SystemClock.elapsedRealtimeNanos();
              try {
                frame = store.inspectBurstFrame(p);
              } catch (java.io.IOException | SecurityException unavailable) {
                failures++;
              } finally {
                probeNs += android.os.SystemClock.elapsedRealtimeNanos() - started;
              }
            }
            if (insert || frame != null) {
              batch.add(new ArchiveStore.IndexMetadata(key, meta, insert, frame));
            } else {
              metadata.put(key, meta);
            }
          }
          long writeStart = android.os.SystemClock.elapsedRealtimeNanos();
          Map<String, ArchiveStore.RawMetadata> committed =
              store.writeIndexMetadata(batch, cancelled);
          writeNs += android.os.SystemClock.elapsedRealtimeNanos() - writeStart;
          writes++;
          if (committed == null) return false;
          for (ArchiveStore.IndexMetadata change : batch) {
            if (change.frame() == null) continue;
            RawPreview.BurstFrame frame = committed.get(change.key()).burstFrame;
            if (frame == null) failures++;
            else if (frame.number() > 0) numbered++;
          }
          progress.update(GalleryProgress.Stage.METADATA, end, photos.size());
          metadata.putAll(committed);
          batch.clear();
        }
      } catch (Exception failure) {
        DiagnosticLog.exception("index.archive_metadata", "failed", failure);
        throw failure;
      }
      DiagnosticLog.event(
          "index.burst_probe",
          request,
          "count",
          probes,
          "numbered",
          numbered,
          "failed",
          failures,
          "elapsedMillis",
          probeNs / 1_000_000);
      var captures = OriGalleryCapture.candidates(ledger, photos);
      String captureSignature =
          OriGalleryCapture.apply(
              c,
              photos,
              metadata,
              noPreviews,
              captures,
              previousOri,
              previous,
              cancelled,
              oriFullRead);
      if (cancelled.getAsBoolean()
          || !captures.isEmpty() && !captures.equals(OriGalleryCapture.candidates(ledger, photos)))
        return false;
      orderByCapture(photos, metadata);
      var recentCaptures = EarlyGallery.recentCaptures();
      List<BurstGroups.Entry> entries = new ArrayList<>();
      for (int i = 0; i < photos.size(); i++) {
        if (cancelled.getAsBoolean()) return false;
        PhotoRepository.Photo p = photos.get(i);
        ArchiveStore.RawMetadata meta = metadata.get(p.archiveKey());
        var recent = EarlyGallery.captureFor(p, recentCaptures);
        entries.add(
            recent == null
                    || (burstFrame(p, meta).number() > 0
                        && burstFrame(recent.source(), recent.metadata()).number() == 0)
                ? burstEntry(i, p, meta)
                : burstEntry(i, recent.source(), recent.metadata()));
      }
      if (sdRebuild != null)
        sdRebuild.metadataFinished(inspectNs, inspected, probeNs, probes, writeNs, writes);
      DiagnosticLog.event("index.metadata_end", request, "count", entries.size());
      if (cancelled.getAsBoolean()) return false;
      List<List<Integer>> groups = BurstGroups.group(entries, burstGapMillis);
      int[] membership = new int[photos.size()];
      for (int i = 0; i < groups.size(); i++) for (int item : groups.get(i)) membership[item] = i;
      if (!GalleryRemount.state.valid(
          generation,
          inventory,
          GalleryRemount.inventory(c),
          GalleryRemount.keys(scan.completedRemovableVolumes()),
          scanStarted)) throw new StorageChanged();
      progress.update(GalleryProgress.Stage.PUBLISH, 0, photos.size());
      DiagnosticLog.event("index.publish_start", request, "groups", groups.size());
      SQLiteDatabase db = index.getWritableDatabase();
      long publishedAt;
      boolean invalidated;
      db.beginTransaction();
      try {
        db.delete("photos", null, null);
        db.delete("albums", null, null);
        Map<String, int[]> albums = new LinkedHashMap<>();
        try (SQLiteStatement insert =
            db.compileStatement(
                "INSERT INTO photos VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
          for (int i = 0; i < photos.size(); i++) {
            if (cancelled.getAsBoolean()) return false;
            PhotoRepository.Photo p = photos.get(i);
            String albumFolder = p.albumFolder();
            int[] album = albums.get(albumFolder);
            if (album == null) {
              album = new int[] {0, i};
              albums.put(albumFolder, album);
            }
            album[0]++;
            insert.bindLong(1, i);
            insert.bindLong(2, membership[i]);
            insert.bindString(3, p.cameraGroup());
            insert.bindString(4, p.uri.toString());
            insert.bindString(5, p.name);
            insert.bindString(6, p.folder);
            insert.bindLong(7, p.size);
            insert.bindLong(8, p.modified);
            insert.bindLong(9, p.taken);
            insert.bindLong(10, p.added);
            insert.bindLong(11, p.created);
            if (p.movedIdentity == null) {
              insert.bindNull(12);
              insert.bindNull(13);
              insert.bindNull(14);
            } else {
              insert.bindString(12, p.movedIdentity.archiveKey());
              insert.bindString(13, p.movedIdentity.tagSource());
              insert.bindLong(14, p.movedIdentity.sortTime());
            }
            insert.bindString(15, albumFolder);
            if (p.mediaRevision == null) {
              for (int field = 16; field <= 19; field++) insert.bindNull(field);
            } else {
              insert.bindString(16, p.mediaRevision.canonical().toString());
              insert.bindString(17, p.mediaRevision.epoch());
              insert.bindLong(18, p.mediaRevision.added());
              insert.bindLong(19, p.mediaRevision.modified());
            }
            if (p.shareSourceRevision == null) {
              for (int field = 20; field <= 22; field++) insert.bindNull(field);
            } else {
              insert.bindString(20, p.shareSourceRevision.epoch());
              insert.bindLong(21, p.shareSourceRevision.added());
              insert.bindLong(22, p.shareSourceRevision.modified());
            }
            insert.executeInsert();
            progress.update(GalleryProgress.Stage.PUBLISH, i + 1, photos.size());
          }
        }
        for (Map.Entry<String, int[]> entry : albums.entrySet()) {
          ContentValues v = new ContentValues();
          v.put("folder", entry.getKey());
          v.put("count", entry.getValue()[0]);
          v.put("cover", entry.getValue()[1]);
          db.insertOrThrow("albums", null, v);
        }
        RemovableGalleryAlbums.reconcile(
            db,
            scan,
            retainRemovableAlbums && RemovableGalleryAlbums.canRetainMedia(c),
            RemovableGalleryAlbums.readableTrees(c),
            System.currentTimeMillis());
        ContentValues state = new ContentValues();
        state.put("id", 1);
        state.put("signature", before + captureSignature);
        publishedAt = Math.max(previousUpdate + 1, System.currentTimeMillis());
        state.put("updated", publishedAt);
        db.insertWithOnConflict("state", null, state, SQLiteDatabase.CONFLICT_REPLACE);
        if (generation != GalleryRemount.state.generation()
            || !access.equals(GalleryRemount.Access.read(c))) throw new StorageChanged();
        invalidated = PhotoContentIndex.invalidatePublication();
        db.setTransactionSuccessful();
      } finally {
        db.endTransaction();
      }
      boolean restored = GalleryRemount.state.pending();
      GalleryRemount.state.published(generation);
      EarlyGallery.published(photos);
      PhotoContentIndex.schedule(c, generation, publishedAt);
      // A background publisher may be ahead of the activity's queued rescan.
      if ((invalidated || restored) && GalleryRemount.state.stableGeneration() == generation)
        EarlyDisplay.changed();
      if (sdRebuild != null) sdRebuild.committed(photos.size());
      DiagnosticLog.event("index.published", request, "count", photos.size());
      progress.complete(photos.size());
      return true;
    } catch (IncompleteScan incomplete) {
      if (progress != null) progress.incomplete();
      throw incomplete;
    } catch (StorageChanged retry) {
      DiagnosticLog.event("index.storage_changed", request);
      throw retry;
    } catch (Exception failure) {
      if (progress != null) progress.fail();
      throw failure;
    } finally {
      EarlyGallery.clearMounted(c, generation);
      if (progress != null) progress.close();
      if (sdRebuild != null) sdRebuild.finished();
      DiagnosticLog.event("index.end", request);
    }
  }

  static BurstGroups.Entry burstEntry(
      int i, PhotoRepository.Photo p, ArchiveStore.RawMetadata meta) {
    String model = burstCamera(meta);
    RawPreview.BurstFrame frame = burstFrame(p, meta);
    return new BurstGroups.Entry(
        i,
        meta == null ? 0 : meta.taken,
        p.isVideo() || model.isEmpty() ? "" : burstStream(p, model),
        p.name,
        frame.mode(),
        frame.number());
  }

  static RawPreview.BurstFrame burstFrame(
      PhotoRepository.Photo photo, ArchiveStore.RawMetadata metadata) {
    // An E2 object ID does not prove which moved local identity owns the cached frame.
    if ((E2Cleanup.archived(photo.uri) && E2GalleryMetadata.digest(photo) == null)
        || metadata == null
        || metadata.burstFrame == null) return RawPreview.BurstFrame.NONE;
    return metadata.burstFrame;
  }

  static String burstStream(PhotoRepository.Photo photo, String model) {
    Uri location =
        E2GalleryMetadata.digest(photo) == null
            ? Uri.parse(PhotoIdentityIndex.path(photo))
            : Uri.parse(
                PhotoIdentityIndex.path(E2GalleryMetadata.source(photo), photo.folder, photo.name));
    String folder = photo.folder;
    if ("storage".equals(location.getScheme())) {
      // Match MediaStore and the system document provider for the same physical folder.
      String path = location.getEncodedPath();
      folder = path.substring(0, path.lastIndexOf('/') + 1);
    }
    return model.length()
        + ":"
        + model
        + location.getScheme()
        + "://"
        + Objects.toString(location.getAuthority(), "")
        + ":"
        + folder
        + "|"
        + photo.isJpeg();
  }

  private static String burstCamera(ArchiveStore.RawMetadata metadata) {
    if (metadata == null) return "";
    String model = metadata.model.trim();
    return model.equals("JPEG") || model.equals("RAW") || model.equals("不明なカメラ") ? "" : model;
  }

  /** Browsing dates use EXIF when available without rewriting source media or backup records. */
  static void orderByCapture(
      List<PhotoRepository.Photo> photos, Map<String, ArchiveStore.RawMetadata> metadata)
      throws java.io.IOException {
    for (int i = 0; i < photos.size(); i++) {
      PhotoRepository.Photo photo = photos.get(i);
      ArchiveStore.RawMetadata capture = metadata.get(photo.archiveKey());
      if (capture != null && capture.taken > 0 && capture.taken != photo.taken)
        photos.set(i, photo.withTaken(capture.taken));
    }
    photos.sort(
        Comparator.comparingLong(PhotoRepository.Photo::sortTime)
            .reversed()
            .thenComparing(p -> p.name));
  }
}
