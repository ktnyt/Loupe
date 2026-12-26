package jp.nano.rawgallery;

import android.Manifest;
import android.content.Context;
import android.content.UriPermission;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import jp.nano.rawgallery.camera.SdSourceRegistrations;

/** Short-lived album summaries for removable storage. No photo IDs are retained here. */
final class RemovableGalleryAlbums {
  static final long GRACE_MILLIS = 60_000;
  static final long MOUNTED_RETRY_MILLIS = 5_000;
  private static final String VISIBLE =
      "expires_at>?1 AND unavailable_since<=?1"
          + " AND ((grant_uri='' AND ?3='1')"
          + " OR (grant_uri!='' AND instr(?2,char(10)||grant_uri||char(10))>0))";
  static final String UNAVAILABLE_QUERY_PREFIX =
      "WITH unavailable AS (SELECT volume,folder,SUM(count) AS count,MAX(position) AS position"
          + " FROM removable_albums"
          + " WHERE "
          + VISIBLE
          + " GROUP BY volume,folder) ";
  static final String UNAVAILABLE_ALBUMS =
      " UNION ALL SELECT r.folder,r.count,"
          + "NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,"
          + "r.position,r.volume FROM unavailable r"
          + " WHERE NOT EXISTS (SELECT 1 FROM albums a WHERE a.folder=r.folder)"
          + " AND NOT EXISTS (SELECT 1 FROM unavailable other"
          + " WHERE other.folder=r.folder AND other.volume<r.volume)";

  private RemovableGalleryAlbums() {}

  static void create(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE removable_albums (volume TEXT, folder TEXT, grant_uri TEXT, count INTEGER,"
            + " position INTEGER,"
            + " unavailable_since INTEGER, expires_at INTEGER, PRIMARY KEY(volume,folder,grant_uri))");
  }

  static boolean canRetainMedia(Context context) {
    return Environment.isExternalStorageManager()
        || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            ? granted(context, Manifest.permission.READ_MEDIA_IMAGES)
                && granted(context, Manifest.permission.READ_MEDIA_VIDEO)
            : granted(context, Manifest.permission.READ_EXTERNAL_STORAGE));
  }

  private static boolean granted(Context context, String permission) {
    return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
  }

  static Set<String> readableTrees(Context context) {
    Set<String> trees = new HashSet<>();
    try {
      for (UriPermission permission : context.getContentResolver().getPersistedUriPermissions())
        if (permission.isReadPermission()
            && SdSourceRegistrations.volumeUuid(permission.getUri()) != null)
          trees.add(permission.getUri().toString());
    } catch (RuntimeException unavailable) {
      return Set.of();
    }
    return trees;
  }

  private record Album(String volume, String folder) {}

  private record Count(int total, long position) {}

  static void seed(SQLiteDatabase db, boolean retainMedia, Set<String> grants) {
    Map<Album, Map<String, Count>> albums = new HashMap<>();
    try (Cursor rows =
        db.rawQuery(
            "SELECT uri,album_folder,"
                + sortTime("photos")
                + " FROM photos"
                + " WHERE uri GLOB 'content://media/*/file/*'"
                + " OR uri GLOB 'content://com.android.externalstorage.documents/tree/*'",
            null)) {
      while (rows.moveToNext())
        add(
            albums,
            retainMedia,
            grants,
            Uri.parse(rows.getString(0)),
            rows.getString(1),
            rows.getLong(2));
    }
    write(db, albums);
  }

  private static void add(
      Map<Album, Map<String, Count>> counts,
      boolean retainMedia,
      Set<String> grants,
      Uri uri,
      String folder,
      long position) {
    if (!"content".equals(uri.getScheme()) || uri.getPathSegments().isEmpty()) return;
    String volume = null;
    String grant = "";
    if (retainMedia && "media".equals(uri.getAuthority())) {
      volume = SdSourceRegistrations.normalizeVolumeUuid(PhotoStorage.volumeOf(uri));
    } else if ("com.android.externalstorage.documents".equals(uri.getAuthority())
        && DocumentsContract.isTreeUri(uri)) {
      Uri tree =
          DocumentsContract.buildTreeDocumentUri(
              uri.getAuthority(), DocumentsContract.getTreeDocumentId(uri));
      grant = tree.toString();
      if (grants.contains(grant)) volume = SdSourceRegistrations.volumeUuid(tree);
    }
    if (volume != null)
      counts
          .computeIfAbsent(new Album(volume, folder), unused -> new HashMap<>())
          .merge(
              grant,
              new Count(1, position),
              (saved, incoming) ->
                  new Count(
                      saved.total() + incoming.total(),
                      Math.max(saved.position(), incoming.position())));
  }

  /** Compare only currently authorized, live sources. A removed grant must not delay refresh. */
  static boolean recovered(
      SQLiteDatabase db,
      PhotoRepository.Scan scan,
      GalleryRemount.Access access,
      Set<String> expected) {
    if (expected.isEmpty()) return true;
    Map<String, String> trees = new HashMap<>();
    for (String tree : access.trees())
      trees.put(tree, SdSourceRegistrations.volumeUuid(Uri.parse(tree)));
    Map<String, Integer> previous = new HashMap<>();
    try (Cursor rows =
        db.rawQuery(
            "SELECT volume,grant_uri,SUM(count) FROM removable_albums WHERE unavailable_since IS NULL GROUP BY volume,grant_uri",
            null)) {
      while (rows.moveToNext()) {
        String grant = rows.getString(1);
        if (grant.isEmpty() ? access.retain() : trees.containsKey(grant))
          previous.merge(rows.getString(0), rows.getInt(2), Integer::sum);
      }
    }
    Map<Album, Map<String, Count>> albums = new HashMap<>();
    for (PhotoRepository.Photo photo : scan.photos())
      add(albums, access.retain(), access.trees(), photo.uri, "", 0);
    Map<String, Integer> found = new HashMap<>();
    for (var album : albums.entrySet())
      for (Count count : album.getValue().values())
        found.merge(album.getKey().volume(), count.total(), Integer::sum);
    return RemountState.recovered(expected, previous, found, trees, scan.completedRemovableTrees());
  }

  static void reconcile(
      SQLiteDatabase db,
      PhotoRepository.Scan scan,
      boolean retainMedia,
      Set<String> grants,
      long now) {
    if (!retainMedia && grants.isEmpty()) {
      db.delete("removable_albums", null, null);
      return;
    }
    db.execSQL(
        "DELETE FROM removable_albums"
            + " WHERE (grant_uri='' AND ?=0)"
            + " OR (grant_uri!='' AND instr(?,char(10)||grant_uri||char(10))=0)",
        new Object[] {retainMedia ? 1 : 0, grantTokens(grants)});
    // A complete cursor or tree can briefly omit folders while storage is updating.
    // Give those sources a short retry. Incomplete sources keep their longer deadline.
    for (String volume : scan.completedRemovableVolumes()) {
      String uuid = SdSourceRegistrations.normalizeVolumeUuid(volume);
      if (uuid != null)
        db.execSQL(
            "UPDATE removable_albums SET unavailable_since=?,expires_at=?"
                + " WHERE volume=? AND grant_uri='' AND unavailable_since IS NULL",
            new Object[] {now, now + MOUNTED_RETRY_MILLIS, uuid});
    }
    for (String tree : scan.completedRemovableTrees())
      db.execSQL(
          "UPDATE removable_albums SET unavailable_since=?,expires_at=?"
              + " WHERE grant_uri=? AND unavailable_since IS NULL",
          new Object[] {now, now + MOUNTED_RETRY_MILLIS, tree});

    // An unavailable volume gets a longer grace period. Repeated misses never renew it.
    db.execSQL(
        "UPDATE removable_albums SET unavailable_since=?,expires_at=?"
            + " WHERE unavailable_since IS NULL",
        new Object[] {now, now + GRACE_MILLIS});
    db.execSQL(
        "DELETE FROM removable_albums WHERE expires_at<=? OR unavailable_since>?",
        new Object[] {now, now});

    Map<Album, Map<String, Count>> albums = new HashMap<>();
    for (PhotoRepository.Photo photo : scan.photos())
      add(albums, retainMedia, grants, photo.uri, photo.albumFolder(), photo.sortTime());
    write(db, albums);
  }

  private static void write(SQLiteDatabase db, Map<Album, Map<String, Count>> albums) {
    for (var entry : albums.entrySet()) {
      Album album = entry.getKey();
      // Replace all sources together so changing a reader never counts the same file twice.
      db.delete(
          "removable_albums",
          "volume=? AND folder=?",
          new String[] {album.volume(), album.folder()});
      for (var source : entry.getValue().entrySet())
        db.execSQL(
            "INSERT INTO removable_albums(volume,folder,grant_uri,count,position) VALUES(?,?,?,?,?)",
            new Object[] {
              album.volume(),
              album.folder(),
              source.getKey(),
              source.getValue().total(),
              source.getValue().position()
            });
    }
  }

  static boolean needsReconciliation(
      SQLiteDatabase db, RemountState.Inventory inventory, long now) {
    // An unchanged library cannot recover an absent MediaStore volume by rereading other cards.
    // Keep probing tree grants and uncertain inventories, and always prune expired summaries.
    try (Cursor deferred =
        db.rawQuery(
            "SELECT volume,grant_uri,unavailable_since,expires_at FROM removable_albums WHERE unavailable_since IS NOT NULL",
            null)) {
      while (deferred.moveToNext()) {
        String volume = deferred.getString(0);
        if (!inventory.known()
            || inventory.mounted().contains(volume)
            || inventory.listed().contains(volume)
            || !deferred.getString(1).isEmpty()
            || now < deferred.getLong(2)
            || now >= deferred.getLong(3)) return true;
      }
      return false;
    }
  }

  static long retryDelay(Context context, SQLiteDatabase db, long now) {
    long delay = -1;
    try (Cursor rows =
        db.rawQuery(
            "SELECT volume,MIN(expires_at) FROM removable_albums"
                + " WHERE "
                + VISIBLE
                + " GROUP BY volume",
            graceArgs(now, readableTrees(context), canRetainMedia(context)))) {
      if (!rows.moveToFirst()) return -1;
      Set<String> mounted = new HashSet<>();
      try {
        for (String volume : MediaStore.getExternalVolumeNames(context)) {
          String uuid = SdSourceRegistrations.normalizeVolumeUuid(volume);
          if (uuid != null) mounted.add(uuid);
        }
      } catch (RuntimeException unavailable) {
        // Waiting for storage callbacks is enough while the provider is unavailable.
      }
      do {
        long remaining = rows.getLong(1) - now;
        if (mounted.contains(rows.getString(0)))
          remaining = Math.min(remaining, MOUNTED_RETRY_MILLIS);
        delay = delay < 0 ? remaining : Math.min(delay, remaining);
      } while (rows.moveToNext());
    }
    return delay;
  }

  // Matches Photo.sortTime() for schema migration and live album covers.
  static String sortTime(String table) {
    return "CASE WHEN "
        + table
        + ".taken>0 THEN "
        + table
        + ".taken"
        + " WHEN "
        + table
        + ".sort_time>0 THEN "
        + table
        + ".sort_time"
        + " ELSE "
        + table
        + ".modified*1000 END";
  }

  private static String grantTokens(Set<String> grants) {
    // Tree URIs from ExternalStorageProvider are path-encoded, so newline delimits exact grants.
    return "\n" + String.join("\n", grants) + "\n";
  }

  static String[] graceArgs(long now, Set<String> grants, boolean retainMedia) {
    return new String[] {Long.toString(now), grantTokens(grants), retainMedia ? "1" : "0"};
  }
}
