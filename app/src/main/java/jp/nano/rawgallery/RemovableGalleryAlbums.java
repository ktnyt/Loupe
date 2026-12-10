package jp.nano.rawgallery;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import jp.nano.rawgallery.camera.SdSourceRegistrations;

/** Short-lived album summaries for an unreadable removable MediaStore volume. */
final class RemovableGalleryAlbums {
  static final long GRACE_MILLIS = 60_000;
  static final long MOUNTED_RETRY_MILLIS = 5_000;
  static final String UNAVAILABLE_ALBUMS =
      " UNION ALL SELECT r.folder,r.count,"
          + "NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,"
          + "2147483647 FROM removable_albums r"
          + " WHERE r.expires_at>?1 AND r.unavailable_since<=?2"
          + " AND NOT EXISTS (SELECT 1 FROM albums a WHERE a.folder=r.folder)"
          + " AND NOT EXISTS (SELECT 1 FROM removable_albums other"
          + " WHERE other.folder=r.folder AND other.expires_at>?1"
          + " AND other.unavailable_since<=?2 AND other.volume<r.volume)";

  private RemovableGalleryAlbums() {}

  static void create(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE removable_albums (volume TEXT, folder TEXT, count INTEGER,"
            + " unavailable_since INTEGER, expires_at INTEGER, PRIMARY KEY(volume,folder))");
  }

  static boolean canRetain(Context context) {
    return Environment.isExternalStorageManager()
        || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            ? granted(context, Manifest.permission.READ_MEDIA_IMAGES)
                && granted(context, Manifest.permission.READ_MEDIA_VIDEO)
            : granted(context, Manifest.permission.READ_EXTERNAL_STORAGE));
  }

  private static boolean granted(Context context, String permission) {
    return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
  }

  private static String volumeOf(Uri uri) {
    if (!"content".equals(uri.getScheme())
        || !"media".equals(uri.getAuthority())
        || uri.getPathSegments().isEmpty()) return null;
    String volume = PhotoStorage.volumeOf(uri);
    return SdSourceRegistrations.normalizeVolumeUuid(volume) == null ? null : volume;
  }

  private record AlbumKey(String volume, String folder) {}

  static void seed(SQLiteDatabase db) {
    Map<AlbumKey, Integer> albums = new HashMap<>();
    try (Cursor rows =
        db.rawQuery(
            "SELECT uri,album_folder FROM photos WHERE uri GLOB 'content://media/*/file/*'",
            null)) {
      while (rows.moveToNext()) add(albums, Uri.parse(rows.getString(0)), rows.getString(1));
    }
    write(db, albums);
  }

  private static void add(Map<AlbumKey, Integer> counts, Uri uri, String folder) {
    String volume = volumeOf(uri);
    if (volume != null) counts.merge(new AlbumKey(volume, folder), 1, Integer::sum);
  }

  static void reconcile(SQLiteDatabase db, PhotoRepository.Scan scan, boolean canRetain, long now) {
    if (!canRetain) {
      db.delete("removable_albums", null, null);
      return;
    }
    // A concrete cursor can look complete while Android is still scanning a mounted card.
    // Give newly missing groups one short retry, and let recovered live rows replace them.
    for (String volume : scan.completedRemovableVolumes())
      db.execSQL(
          "UPDATE removable_albums SET unavailable_since=?,expires_at=?"
              + " WHERE volume=? AND unavailable_since IS NULL",
          new Object[] {now, now + MOUNTED_RETRY_MILLIS, volume});

    // An unavailable volume gets a longer grace period. Repeated misses never renew it.
    db.execSQL(
        "UPDATE removable_albums SET unavailable_since=?,expires_at=?"
            + " WHERE unavailable_since IS NULL",
        new Object[] {now, now + GRACE_MILLIS});
    db.execSQL(
        "DELETE FROM removable_albums WHERE expires_at<=? OR unavailable_since>?",
        new Object[] {now, now});

    Map<AlbumKey, Integer> albums = new HashMap<>();
    for (PhotoRepository.Photo photo : scan.photos()) add(albums, photo.uri, photo.albumFolder());
    write(db, albums);
  }

  private static void write(SQLiteDatabase db, Map<AlbumKey, Integer> counts) {
    for (var entry : counts.entrySet())
      db.execSQL(
          "INSERT OR REPLACE INTO removable_albums(volume,folder,count) VALUES(?,?,?)",
          new Object[] {entry.getKey().volume(), entry.getKey().folder(), entry.getValue()});
  }

  static boolean needsReconciliation(SQLiteDatabase db) {
    try (Cursor deferred =
        db.rawQuery(
            "SELECT 1 FROM removable_albums WHERE unavailable_since IS NOT NULL LIMIT 1", null)) {
      return deferred.moveToFirst();
    }
  }

  static long retryDelay(Context context, SQLiteDatabase db, long now) {
    long delay = -1;
    try (Cursor rows =
        db.rawQuery(
            "SELECT volume,MIN(expires_at) FROM removable_albums"
                + " WHERE expires_at>? AND unavailable_since<=? GROUP BY volume",
            graceWindow(now))) {
      if (!rows.moveToFirst()) return -1;
      Set<String> mounted;
      try {
        mounted = MediaStore.getExternalVolumeNames(context);
      } catch (RuntimeException unavailable) {
        mounted = Set.of();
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

  static String[] graceWindow(long now) {
    return new String[] {Long.toString(now), Long.toString(now)};
  }
}
