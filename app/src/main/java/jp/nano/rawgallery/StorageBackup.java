package jp.nano.rawgallery;

import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Local receipt coverage for the indexed revision only. Never authorizes removal. */
record StorageBackup(String volume, String bucket, Set<String> keys, Documents documents) {
  enum Result {
    MATCH,
    UNKNOWN,
    NO_MATCH
  }

  StorageBackup(String volume, String bucket, Set<String> keys) {
    this(volume, bucket, keys, null);
  }

  static StorageBackup load(Context context, String volume, BooleanSupplier stopped) {
    String bucket = E2Settings.configuredBucket(context);
    if (bucket.isEmpty()
        || stopped.getAsBoolean()
        || !context.getDatabasePath(E2Settings.DATABASE).isFile()) return null;
    try (var store =
        SQLiteDatabase.openDatabase(
            context.getDatabasePath(E2Settings.DATABASE).getPath(),
            null,
            SQLiteDatabase.OPEN_READONLY,
            ignored -> {})) {
      Set<String> keys = ArchiveStore.verifiedKeys(store, stopped);
      return keys == null
          ? null
          : new StorageBackup(volume, bucket, keys, new Documents(context, volume, stopped));
    } catch (RuntimeException unavailable) {
      return null;
    }
  }

  boolean matches(PhotoRepository.Photo photo) throws IOException {
    return classify(photo) == Result.MATCH;
  }

  Result classify(PhotoRepository.Photo photo) throws IOException {
    if (photo.size <= 0) return Result.UNKNOWN;
    var revision = photo.mediaRevision;
    var share = photo.shareSourceRevision;
    if (revision == null && share == null)
      return documents == null ? Result.UNKNOWN : documents.lookup(photo, this);
    var uri = revision == null ? photo.uri : revision.canonical();
    if (!"media".equals(uri.getAuthority()) || !volume.equals(PhotoStorage.volumeOf(uri)))
      return Result.UNKNOWN;
    long generation = revision == null ? share.modified() : revision.modified();
    String version = revision == null ? share.epoch() : revision.epoch();
    try {
      return check(photo, ContentUris.parseId(uri), photo.albumFolder(), version, generation);
    } catch (NumberFormatException | UnsupportedOperationException malformed) {
      return Result.UNKNOWN;
    }
  }

  private Result check(
      PhotoRepository.Photo photo, long id, String folder, String version, long generation)
      throws IOException {
    if (id < 0 || generation <= 0 || version == null || version.isEmpty()) return Result.UNKNOWN;
    // Auto-sync uses the external Files collection and the current path, not a moved album key.
    var source =
        new PhotoRepository.Photo(
            ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), id),
            photo.name,
            folder,
            photo.size,
            photo.modified,
            photo.taken);
    var candidate = new E2AutoSync.Candidate(source, volume, version, generation);
    return keys.contains(E2AutoSync.key(candidate, bucket, Long.toString(generation)))
        ? Result.MATCH
        : Result.NO_MATCH;
  }

  // The gallery can prefer a SAF document and lose the Files row's shareSourceRevision.
  // Resolve these paths once per display request, without opening the originals.
  static final class Documents {
    private final Context context;
    private final String volume;
    private final BooleanSupplier stopped;
    private String epoch;
    private Map<String, Row> rows;

    private record Row(long id, long size, long modified, long generation) {}

    private static final Row AMBIGUOUS = new Row(-1, 0, 0, 0);

    Documents(Context context, String volume, BooleanSupplier stopped) {
      this.context = context;
      this.volume = volume;
      this.stopped = stopped;
    }

    Result lookup(PhotoRepository.Photo photo, StorageBackup backup) throws IOException {
      if (!"com.android.externalstorage.documents".equals(photo.uri.getAuthority())
          || photo.modified <= 0) return Result.UNKNOWN;
      String document;
      try {
        document = DocumentsContract.getDocumentId(photo.uri);
      } catch (IllegalArgumentException invalid) {
        return Result.UNKNOWN;
      }
      if (!volume.equals(StoragePhotos.documentVolume(document))) return Result.UNKNOWN;
      String path = document.substring(document.indexOf(':') + 1);
      String folder = path.substring(0, path.lastIndexOf('/') + 1);
      if (!path.equals(folder + photo.name)) return Result.UNKNOWN;
      if (rows == null) scan();
      Row row = rows.get(path);
      if (row == null || row.size != photo.size || row.modified != photo.modified)
        return Result.UNKNOWN;
      return backup.check(photo, row.id, folder, epoch, row.generation);
    }

    private void scan() {
      rows = Map.of();
      if (stopped.getAsBoolean()) return;
      try {
        String version = MediaStore.getVersion(context, volume);
        long generation = MediaStore.getGeneration(context, volume);
        String[] columns = {
          "_id",
          "relative_path",
          "_display_name",
          "_size",
          "date_modified",
          MediaStore.MediaColumns.GENERATION_MODIFIED,
          MediaStore.MediaColumns.VOLUME_NAME
        };
        try (var cursor =
            GalleryMediaSelection.scan(context.getContentResolver(), volume, columns)) {
          if (cursor == null) return;
          read(cursor, version);
          if (generation != MediaStore.getGeneration(context, volume)
              || !version.equals(MediaStore.getVersion(context, volume))) rows = Map.of();
        }
      } catch (RuntimeException unavailable) {
        rows = Map.of();
      }
    }

    void read(Cursor cursor, String version) {
      Map<String, Row> index = new HashMap<>();
      while (cursor.moveToNext()) {
        if (stopped.getAsBoolean() || !volume.equals(cursor.getString(6))) return;
        if (cursor.isNull(1) || cursor.isNull(2)) continue;
        String path = cursor.getString(1) + cursor.getString(2);
        var row =
            new Row(cursor.getLong(0), cursor.getLong(3), cursor.getLong(4), cursor.getLong(5));
        index.merge(path, row, (first, second) -> AMBIGUOUS);
      }
      epoch = version;
      rows = index;
    }
  }
}
