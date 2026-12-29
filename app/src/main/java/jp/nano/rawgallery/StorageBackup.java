package jp.nano.rawgallery;

import android.content.ContentUris;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.provider.MediaStore;
import java.io.IOException;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Local receipt coverage for the indexed revision only. Never authorizes removal. */
record StorageBackup(String volume, String bucket, Set<String> keys) {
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
      return keys == null ? null : new StorageBackup(volume, bucket, keys);
    } catch (RuntimeException unavailable) {
      return null;
    }
  }

  boolean matches(PhotoRepository.Photo photo) throws IOException {
    var revision = photo.mediaRevision;
    var share = photo.shareSourceRevision;
    if (revision == null && share == null) return false;
    var uri = revision == null ? photo.uri : revision.canonical();
    if (!"media".equals(uri.getAuthority()) || !volume.equals(PhotoStorage.volumeOf(uri)))
      return false;
    long generation = revision == null ? share.modified() : revision.modified();
    String version = revision == null ? share.epoch() : revision.epoch();
    if (generation <= 0 || version == null || version.isEmpty() || photo.size <= 0) return false;
    // Auto-sync uses the external Files collection and the current path, not a moved album key.
    var source =
        new PhotoRepository.Photo(
            ContentUris.withAppendedId(
                MediaStore.Files.getContentUri("external"), ContentUris.parseId(uri)),
            photo.name,
            photo.albumFolder(),
            photo.size,
            photo.modified,
            photo.taken);
    var candidate = new E2AutoSync.Candidate(source, volume, version, generation);
    return keys.contains(E2AutoSync.key(candidate, bucket, Long.toString(generation)));
  }
}
