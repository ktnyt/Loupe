package jp.nano.rawgallery;

import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.provider.DocumentsContract;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONObject;

/** A local recovery manifest. No originals are opened and no database helper runs migrations. */
final class RecoveryExport {
  private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
  private static final Pattern MEDIA =
      Pattern.compile(
          "content://media/(external|external_primary|[0-9a-fA-F-]+)/(file|images/media|video/media)/[0-9]+");
  private static final Pattern VERSION = Pattern.compile("-?\\d+:-?\\d+:-?\\d+:-?\\d+");
  private final ZipOutputStream zip;
  private long remaining = 256L * 1024 * 1024;
  private int rows;

  private RecoveryExport(ZipOutputStream zip) {
    this.zip = zip;
  }

  static void write(Context context, OutputStream output) throws Exception {
    var rankings = new RankingStore(context);
    var snapshot = rankings.awaitReady();
    try (var zip = new ZipOutputStream(output);
        var history = open(context, "share-history.db");
        var gallery = open(context, GalleryIndex.FILE_NAME);
        var moves = open(context, "photo-moves.db");
        var camera = open(context, "camera-content-history.db")) {
      var export = new RecoveryExport(zip);
      long historyVersion = version(history);
      long galleryVersion = version(gallery);
      long moveVersion = version(moves);
      long cameraVersion = version(camera);
      export.entry("selections");
      for (String digest : snapshot.selectionDigests()) {
        if (digest(digest)) export.line(new JSONObject().put("digest", digest));
      }
      export.entry("history");
      if (history != null) {
        try (var cursor = history.rawQuery("SELECT DISTINCT photo FROM history", null)) {
          while (cursor.moveToNext()) {
            String key = cursor.getString(0);
            if (digest(key)) export.line(new JSONObject().put("archive_key", key));
          }
        }
      }
      export.entry("photos");
      if (gallery != null) export.photos(gallery);
      export.entry("local");
      if (moves != null) export.local(moves);
      export.entry("aliases");
      if (moves != null) export.receipts(moves, true);
      export.entry("contents");
      if (camera != null) export.receipts(camera, false);
      zip.closeEntry();
      if (historyVersion != version(history)
          || galleryVersion != version(gallery)
          || moveVersion != version(moves)
          || cameraVersion != version(camera)
          || rankings.awaitReady().revision() != snapshot.revision())
        throw new IOException("記録が更新されました。もう一度お試しください。");
    }
  }

  private static SQLiteDatabase open(Context context, String name) {
    var file = context.getDatabasePath(name);
    if (!file.exists()) return null;
    return SQLiteDatabase.openDatabase(
        file.getPath(), null, SQLiteDatabase.OPEN_READONLY, ignored -> {});
  }

  private static long version(SQLiteDatabase db) {
    return db == null ? -1 : DatabaseUtils.longForQuery(db, "PRAGMA data_version", null);
  }

  private void entry(String name) throws IOException {
    zip.putNextEntry(new ZipEntry(name + ".jsonl"));
    rows = 0;
  }

  private void line(JSONObject object) throws IOException {
    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
    byte[] bytes = (object.toString() + "\n").getBytes(StandardCharsets.UTF_8);
    if (++rows > 1_000_000 || bytes.length > 65536 || bytes.length > remaining)
      throw new IOException("復旧用の記録が上限を超えました。");
    remaining -= bytes.length;
    zip.write(bytes);
  }

  private static boolean digest(String value) {
    return value != null && DIGEST.matcher(value).matches();
  }

  private static boolean media(String value) {
    return value != null && MEDIA.matcher(value).matches();
  }

  private static boolean localUri(String value) {
    if (media(value)) return true;
    if (value == null
        || !value.startsWith("content://com.android.externalstorage.documents/")
        || value.contains("?")
        || value.contains("#")) return false;
    try {
      return StoragePhotos.documentVolume(DocumentsContract.getDocumentId(Uri.parse(value)))
          != null;
    } catch (IllegalArgumentException malformed) {
      return false;
    }
  }

  private static boolean location(String location) {
    if (location == null) return false;
    String[] parts = location.split("\n", -1);
    if (parts.length != 2 || !parts[1].matches("-?\\d+:-?\\d+")) return false;
    Uri path = Uri.parse(parts[0]);
    return "storage".equals(path.getScheme())
        && (PhotoStorage.PRIMARY.equals(path.getAuthority())
            || VolumeUuid.normalize(path.getAuthority()) != null)
        && path.getQuery() == null
        && path.getFragment() == null;
  }

  private static boolean validVersion(String version) {
    if (version == null) return false;
    if (version.isEmpty()) return true;
    String[] parts = version.split("\n", -1);
    if (parts.length == 4 && parts[0].equals("staged-birth"))
      return media(parts[1]) && parts[2].matches("[a-zA-Z0-9._:-]+") && parts[3].matches("[0-9]+");
    int start = parts[0].equals("staged-document") ? 1 : 0;
    return parts.length == start + 2
        && localUri(parts[start])
        && VERSION.matcher(parts[start + 1]).matches();
  }

  private void photos(SQLiteDatabase db) throws Exception {
    int after = -1;
    long published = -1;
    while (true) {
      try (var cursor = GalleryIndex.storageRows(db, after)) {
        if (!cursor.moveToFirst()) {
          if (after < 0) return;
          throw new IOException("写真一覧が更新されました。");
        }
        if (after < 0) published = cursor.getLong(0);
        if (cursor.isNull(0) || cursor.getLong(0) != published)
          throw new IOException("写真一覧が更新されました。");
        if (cursor.isNull(1)) return;
        do {
          if (cursor.getInt(1) <= after || cursor.getLong(0) != published)
            throw new IOException("写真一覧が更新されました。");
          after = cursor.getInt(1);
          if (!localUri(cursor.getString(3))) continue;
          var photo = GalleryIndex.photo(cursor, 3);
          if (photo.isArchived() || photo.isVideo()) continue;
          String key = photo.archiveKey();
          if (!digest(key) || photo.size < 0 || photo.modified < 0) continue;
          line(
              new JSONObject()
                  .put("archive_key", key)
                  .put("path", PhotoIdentityIndex.path(photo))
                  .put("size", photo.size)
                  .put("modified", photo.modified)
                  .put("uri", photo.uri.toString()));
        } while (cursor.moveToNext());
      }
    }
  }

  private void local(SQLiteDatabase db) throws Exception {
    try (var cursor =
        db.rawQuery("SELECT archive_key,location,media_version,move_uri FROM local_photos", null)) {
      while (cursor.moveToNext()) {
        String key = cursor.getString(0), location = cursor.getString(1);
        String version = cursor.getString(2), move = cursor.getString(3);
        if (!digest(key)
            || !location(location)
            || !validVersion(version)
            || (move != null && !localUri(move))) continue;
        line(
            new JSONObject()
                .put("archive_key", key)
                .put("location", location)
                .put("media_version", version)
                .put("move_uri", move == null ? JSONObject.NULL : move));
      }
    }
  }

  // Reconstruct the photo metadata explicitly so future journal fields never leak into a ZIP.
  private static String targetPin(String encoded) throws Exception {
    if (encoded == null) return null;
    JSONObject source = new JSONObject(encoded);
    String volume = source.getString("volume"), epoch = source.getString("epoch");
    if ((!PhotoStorage.PRIMARY.equals(volume) && VolumeUuid.normalize(volume) == null)
        || !epoch.matches("[a-zA-Z0-9._:-]+")) return null;
    var pin = new JSONObject().put("volume", volume).put("epoch", epoch);
    for (String key : new String[] {"added", "modified", "fileModified"}) {
      if (!source.isNull(key)) pin.put(key, source.getLong(key));
    }
    String revision = source.optString("version", null);
    if (PhotoMoveRevision.decodePublished(revision) != null && !revision.contains("://"))
      pin.put("version", revision);
    return pin.toString();
  }

  private void receipts(SQLiteDatabase db, boolean aliases) throws Exception {
    String sql =
        aliases
            ? "SELECT source_location,target_uri,target_path,bytes,sha,target_pin FROM staged_aliases"
            : "SELECT dest_uri,stored_sha,stored_bytes FROM contents";
    try (var cursor = db.rawQuery(sql, null)) {
      while (cursor.moveToNext()) {
        if (aliases) {
          String source = cursor.getString(0),
              target = cursor.getString(1),
              path = cursor.getString(2);
          String sha = cursor.getString(4);
          String pin = targetPin(cursor.getString(5));
          if (!location(source)
              || !localUri(target)
              || (sha != null && !digest(sha))
              || (path != null && path.contains("://"))
              || (!cursor.isNull(3)
                  && (cursor.getType(3) != Cursor.FIELD_TYPE_INTEGER || cursor.getLong(3) <= 0)))
            continue;
          line(
              new JSONObject()
                  .put("source_location", source)
                  .put("target_uri", target)
                  .put("target_path", path == null ? JSONObject.NULL : path)
                  .put("bytes", cursor.isNull(3) ? JSONObject.NULL : cursor.getLong(3))
                  .put("sha", sha == null ? JSONObject.NULL : sha)
                  .put("target_pin", pin == null ? JSONObject.NULL : pin));
        } else {
          String uri = cursor.getString(0), sha = cursor.getString(1);
          if (!localUri(uri)
              || !digest(sha)
              || cursor.getType(2) != Cursor.FIELD_TYPE_INTEGER
              || cursor.getLong(2) <= 0) continue;
          line(
              new JSONObject()
                  .put("dest_uri", uri)
                  .put("stored_sha", sha)
                  .put("stored_bytes", cursor.getLong(2)));
        }
      }
    }
  }
}
