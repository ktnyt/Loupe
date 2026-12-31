package jp.nano.rawgallery;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.provider.DocumentsContract;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Maps storage locations to persistent photo identities used by selection, ranks and sharing. */
final class PhotoIdentityIndex {
  private static final String STAGED_BIRTH = "staged-birth\n";
  private static final String UNPROVED_DOCUMENT = "staged-document\n";

  private record Binding(PhotoIdentity identity, String moveUri) {}

  /** A previous location is present only when the binding needs to be migrated. */
  private record Existing(Binding binding, String previousLocation) {}

  private static final class RankingPreparationRequired extends IOException {
    RankingPreparationRequired() {
      super("Ranking snapshot was not prepared");
    }
  }

  private final SQLiteDatabase db;
  private final boolean bulk;
  private final RankingStore.Snapshot rankings;
  private final Map<String, Map<String, Binding>> byLocation = new HashMap<>();
  private final Map<String, Binding> byBirth = new HashMap<>();
  private final Set<String> archiveKeys = new HashSet<>(), tagSources = new HashSet<>();

  static void create(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE local_photos (location TEXT NOT NULL, media_version TEXT NOT NULL,"
            + " archive_key TEXT NOT NULL, tag_source TEXT NOT NULL, sort_time INTEGER NOT NULL,"
            + " move_uri TEXT, PRIMARY KEY(location, media_version))");
    db.execSQL("CREATE INDEX local_photo_archive ON local_photos(archive_key)");
    db.execSQL("CREATE INDEX local_photo_tag ON local_photos(tag_source)");
  }

  /**
   * A tree grant changes how a file is opened. ExternalStorageProvider's document ID names its
   * physical path.
   */
  static String path(Uri uri, String folder, String name) {
    if ("media".equals(uri.getAuthority()))
      return storagePath(PhotoStorage.volumeOf(uri), folder + name);
    if ("com.android.externalstorage.documents".equals(uri.getAuthority())) {
      String id = DocumentsContract.getDocumentId(uri);
      int colon = id.indexOf(':');
      if (colon >= 0) {
        String volume = id.substring(0, colon);
        return storagePath(
            "primary".equalsIgnoreCase(volume) ? PhotoStorage.PRIMARY : volume,
            id.substring(colon + 1));
      }
    }
    return uri.toString();
  }

  private static String storagePath(String volume, String relative) {
    return new Uri.Builder()
        .scheme("storage")
        .authority(volume.toLowerCase(Locale.ROOT))
        .path("/" + relative)
        .build()
        .toString();
  }

  static String path(PhotoRepository.Photo photo) {
    return path(photo.uri, photo.folder, photo.name);
  }

  static String location(PhotoRepository.Photo photo) {
    return path(photo) + "\n" + photo.size + ":" + photo.modified;
  }

  static String mediaVersion(PhotoRepository.Photo photo) {
    return "media".equals(photo.uri.getAuthority()) ? photo.tagLocationSource() : "";
  }

  static String stagedBirth(Uri canonical, String epoch, long birth) {
    return STAGED_BIRTH + canonical + "\n" + epoch + "\n" + birth;
  }

  private static String stagedBirth(PhotoRepository.Photo photo) {
    var revision = photo.mediaRevision;
    return revision == null
        ? null
        : stagedBirth(revision.canonical(), revision.epoch(), revision.added());
  }

  static void save(
      SQLiteDatabase db, PhotoRepository.Photo media, PhotoIdentity identity, String moveUri) {
    save(db, media, identity, moveUri, mediaVersion(media));
  }

  static void save(
      SQLiteDatabase db,
      PhotoRepository.Photo media,
      PhotoIdentity identity,
      String moveUri,
      String mediaVersion) {
    write(db, location(media), mediaVersion, identity, moveUri);
  }

  private static void write(
      SQLiteDatabase db, String location, String version, PhotoIdentity identity, String moveUri) {
    db.execSQL(
        "INSERT OR REPLACE INTO local_photos VALUES(?,?,?,?,?,?)",
        new Object[] {
          location,
          version,
          identity.archiveKey(),
          identity.tagSource(),
          identity.sortTime(),
          moveUri
        });
  }

  static void resolve(
      Context context,
      PhotoMoveStore store,
      Map<String, PhotoRepository.Photo> visible,
      Map<String, PhotoRepository.Photo> media)
      throws IOException {
    resolve(context, store, visible, media, null);
  }

  /** The explicit store is for isolated callers; production uses the shared default owner. */
  static void resolve(
      Context context,
      PhotoMoveStore store,
      Map<String, PhotoRepository.Photo> visible,
      Map<String, PhotoRepository.Photo> media,
      RankingStore rankingStore)
      throws IOException {
    if (visible.isEmpty()) return;
    SQLiteDatabase db = store.getWritableDatabase();
    RankingStore.Snapshot rankings =
        needsRanking(db, visible, media) ? awaitRankings(context, db, rankingStore) : null;
    try {
      resolveTransaction(context, db, visible, media, rankings);
    } catch (RankingPreparationRequired changedBinding) {
      // An existing binding can disappear after preflight. The first transaction has rolled back.
      resolveTransaction(context, db, visible, media, awaitRankings(context, db, rankingStore));
    }
  }

  private static RankingStore.Snapshot awaitRankings(
      Context context, SQLiteDatabase db, RankingStore rankingStore) throws IOException {
    if (db.inTransaction()) {
      throw new IOException("Ranking readiness must be acquired before the identity transaction");
    }
    RankingStore owner = rankingStore == null ? new RankingStore(context) : rankingStore;
    return owner.awaitReady();
  }

  private static void resolveTransaction(
      Context context,
      SQLiteDatabase db,
      Map<String, PhotoRepository.Photo> visible,
      Map<String, PhotoRepository.Photo> media,
      RankingStore.Snapshot rankings)
      throws IOException {
    // With simultaneous duplicates, the old path-only gallery kept the last reader.
    List<String> keys = new ArrayList<>(visible.keySet());
    Collections.reverse(keys);
    List<PhotoRepository.Photo> resolved = new ArrayList<>(keys.size());
    db.beginTransactionNonExclusive();
    try {
      PhotoIdentityIndex index = new PhotoIdentityIndex(db, keys.size() > 1, rankings);
      for (String key : keys) {
        PhotoRepository.Photo display = visible.get(key);
        PhotoRepository.Photo file = media.get(key);
        if (file == null || file.size != display.size) file = display;
        resolved.add(display.withIdentity(index.resolve(context, display, file)));
      }
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
    // Do not expose partially resolved descriptors if the transaction needs to be retried.
    for (int i = 0; i < keys.size(); i++) visible.put(keys.get(i), resolved.get(i));
  }

  private static boolean needsRanking(
      SQLiteDatabase db,
      Map<String, PhotoRepository.Photo> visible,
      Map<String, PhotoRepository.Photo> media)
      throws IOException {
    PhotoIdentityIndex probe = null;
    for (var entry : visible.entrySet()) {
      PhotoRepository.Photo display = entry.getValue(), file = media.get(entry.getKey());
      if (file == null || file == display || file.size != display.size) continue;
      if (probe == null) probe = new PhotoIdentityIndex(db, visible.size() > 1, null);
      if (probe.existing(display, file, location(file), mediaVersion(file)) == null
          && !display.archiveKey().equals(file.archiveKey())) return true;
    }
    return false;
  }

  private PhotoIdentityIndex(SQLiteDatabase db, boolean bulk, RankingStore.Snapshot rankings) {
    this.db = db;
    this.bulk = bulk;
    this.rankings = rankings;
    if (bulk) load(null, null);
  }

  private void load(String where, String[] args) {
    try (Cursor rows =
        db.query(
            "local_photos",
            new String[] {
              "location", "media_version", "archive_key", "tag_source", "sort_time", "move_uri"
            },
            where,
            args,
            null,
            null,
            null)) {
      while (rows.moveToNext()) {
        PhotoIdentity identity =
            new PhotoIdentity(rows.getString(2), rows.getString(3), rows.getLong(4));
        remember(rows.getString(0), rows.getString(1), new Binding(identity, rows.getString(5)));
      }
    }
  }

  private void remember(String location, String version, Binding binding) {
    byLocation.computeIfAbsent(location, unused -> new HashMap<>()).put(version, binding);
    if (version.startsWith(STAGED_BIRTH)) byBirth.put(version, binding);
    archiveKeys.add(binding.identity().archiveKey());
    tagSources.add(binding.identity().tagSource());
  }

  private Existing existing(
      PhotoRepository.Photo display, PhotoRepository.Photo file, String location, String version) {
    String oldFile = file.tagLocationSource(), oldDisplay = display.tagLocationSource();
    String birth = stagedBirth(file);
    if (!bulk) {
      if (birth == null) load("location IN (?,?,?)", new String[] {location, oldFile, oldDisplay});
      else
        load(
            "location IN (?,?,?) OR media_version=?",
            new String[] {location, oldFile, oldDisplay, birth});
    }
    Binding exactBirth = birth == null ? null : byBirth.get(birth);
    if (exactBirth != null) return new Existing(exactBirth, null);
    Map<String, Binding> versions = byLocation.getOrDefault(location, Map.of());
    if (hasStagedBirth(versions)) {
      // A colliding legacy version must not attach this physical replacement to the earlier move.
      Binding unproved = birth == null ? versions.get(UNPROVED_DOCUMENT + oldFile) : null;
      return unproved == null ? null : new Existing(unproved, null);
    }
    Binding exact = versions.get(version);
    if (exact != null) return new Existing(exact, null);
    // SAF alone has no DATE_ADDED or MediaStore ID. Only bridge a unique observed version.
    if (version.isEmpty() && versions.size() == 1)
      return new Existing(versions.values().iterator().next(), null);
    if (!version.isEmpty() && versions.size() == 1 && versions.containsKey(""))
      return new Existing(versions.get(""), location);

    // Version 1 of the move journal identified locations by the visible URI and its observed dates.
    String oldLocation = byLocation.containsKey(oldFile) ? oldFile : oldDisplay;
    Binding legacy = byLocation.getOrDefault(oldLocation, Map.of()).get("");
    return legacy == null ? null : new Existing(legacy, oldLocation);
  }

  private static boolean hasStagedBirth(Map<String, Binding> versions) {
    for (String version : versions.keySet()) if (version.startsWith(STAGED_BIRTH)) return true;
    return false;
  }

  // Browsing a temporary MediaStore result must not create or migrate durable identities.
  static void attachKnown(SQLiteDatabase db, Map<String, PhotoRepository.Photo> media) {
    var index = new PhotoIdentityIndex(db, true, null);
    media.replaceAll(
        (key, photo) -> {
          Existing match = index.existing(photo, photo, location(photo), mediaVersion(photo));
          return match == null ? null : photo.withIdentity(match.binding().identity());
        });
    media.values().removeIf(java.util.Objects::isNull);
  }

  private PhotoIdentity resolve(
      Context context, PhotoRepository.Photo display, PhotoRepository.Photo file)
      throws IOException {
    String location = location(file), version = mediaVersion(file);
    Existing match = existing(display, file, location, version);
    String birth = stagedBirth(file);
    boolean verifyDocument =
        match != null
            && birth != null
            && match.binding() == byBirth.get(birth)
            && PhotoRepository.cameraSyncDocumentPath(display.uri) != null;
    boolean unproved =
        verifyDocument
            && !PhotoRepository.matchesStagedDocument(
                context, file.mediaRevision.canonical(), display);
    if (verifyDocument) {
      if (unproved) SdImportLatency.documentUnproved(display, file.mediaRevision);
      else
        SdImportLatency.documentVerified(display, file.mediaRevision, match.binding().identity());
    }
    if (unproved) {
      version = UNPROVED_DOCUMENT + display.tagLocationSource();
      Binding observed = byLocation.getOrDefault(location, Map.of()).get(version);
      if (observed != null) return observed.identity();
      match = null;
    }
    Binding binding;
    if (match == null) {
      if (!unproved && hasStagedBirth(byLocation.getOrDefault(location, Map.of()))) {
        version = birth == null ? UNPROVED_DOCUMENT + file.tagLocationSource() : birth;
      }
      binding =
          new Binding(initialIdentity(context, display, file, location + "\n" + version), null);
    } else {
      binding = match.binding();
      String oldLocation = match.previousLocation();
      if (oldLocation == null) return binding.identity();
      db.delete("local_photos", "location=? AND media_version=''", new String[] {oldLocation});
      byLocation.get(oldLocation).remove("");
    }
    write(db, location, version, binding.identity(), binding.moveUri());
    remember(location, version, binding);
    return binding.identity();
  }

  private PhotoIdentity initialIdentity(
      Context context,
      PhotoRepository.Photo display,
      PhotoRepository.Photo file,
      String versionedLocation)
      throws IOException {
    String archive = display.archiveKey(), tag = display.tagSource();
    if (display != file) {
      // A persisted grant may already exist on the first scan after upgrading from the aggregate
      // gallery.
      String mediaArchive = file.archiveKey();
      boolean differentKeys = !archive.equals(mediaArchive);
      if (differentKeys && rankings == null) throw new RankingPreparationRequired();
      if (differentKeys) {
        try (ShareHistoryStore shares = new ShareHistoryStore(context)) {
          if (!rankings.selected(archive)
              && shares.history(archive).isEmpty()
              && (rankings.selected(mediaArchive) || !shares.history(mediaArchive).isEmpty()))
            archive = mediaArchive;
        }
      }
    }
    if (claimed("archive_key", archiveKeys, archive))
      archive = PhotoKeyDigest.sha256("location\n" + versionedLocation);
    if (claimed("tag_source", tagSources, tag)) tag = "location\n" + versionedLocation;
    return new PhotoIdentity(archive, tag);
  }

  private boolean claimed(String column, Set<String> known, String value) {
    if (bulk) return known.contains(value);
    try (Cursor row =
        db.query(
            "local_photos",
            new String[] {column},
            column + "=?",
            new String[] {value},
            null,
            null,
            null,
            "1")) {
      return row.moveToFirst();
    }
  }
}
