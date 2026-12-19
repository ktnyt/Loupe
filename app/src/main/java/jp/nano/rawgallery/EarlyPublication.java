package jp.nano.rawgallery;

import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Optional gallery notifications after the original's durable publication. */
public final class EarlyPublication {
  private EarlyPublication() {}

  private static final String[] COLUMNS = {
    MediaStore.MediaColumns._ID,
    MediaStore.MediaColumns.DISPLAY_NAME,
    MediaStore.MediaColumns.RELATIVE_PATH,
    MediaStore.MediaColumns.SIZE,
    MediaStore.MediaColumns.DATE_MODIFIED,
    MediaStore.MediaColumns.DATE_TAKEN,
    MediaStore.MediaColumns.DATE_ADDED,
    MediaStore.MediaColumns.VOLUME_NAME,
    MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
    MediaStore.MediaColumns.GENERATION_ADDED,
    MediaStore.MediaColumns.GENERATION_MODIFIED,
    MediaStore.MediaColumns.IS_PENDING,
    MediaStore.MediaColumns.IS_TRASHED
  };

  // Keep import and relocation notifications in order, away from the storage commit path.
  private static final ThreadPoolExecutor DISPLAY =
      new ThreadPoolExecutor(
          0,
          1,
          30,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(128),
          task -> new Thread(task, "LoupeEarlyPublication"),
          new ThreadPoolExecutor.DiscardPolicy());

  public static void imported(
      Context context,
      Uri target,
      String name,
      String folder,
      long bytes,
      String epoch,
      long added,
      long modified,
      long captureSeconds) {
    submit(
        () -> {
          var revision = new MediaRevision(target, epoch, added, modified);
          var photo = read(context, revision, name, folder, bytes, captureSeconds);
          if (photo != null) {
            EarlyGallery.add(photo);
            EarlyDisplay.changed();
          }
        });
  }

  static void moved(Uri source, PhotoIdentity identity, Supplier<PhotoRepository.Photo> target) {
    submit(
        () -> {
          EarlyGallery.move(galleryUri(source), identity, target.get());
          EarlyDisplay.changed();
        });
  }

  @FunctionalInterface
  private interface Publication {
    void run() throws IOException;
  }

  private static void submit(Publication publication) {
    try {
      DISPLAY.execute(
          () -> {
            try {
              publication.run();
            } catch (IOException | RuntimeException | OutOfMemoryError unavailable) {
              // The normal index can still find the committed photo.
            }
          });
    } catch (RuntimeException | OutOfMemoryError unavailable) {
      // An optional display notification cannot fail an import or move.
    }
  }

  private static PhotoRepository.Photo read(
      Context context,
      MediaRevision revision,
      String name,
      String folder,
      long bytes,
      long captureSeconds)
      throws IOException {
    Uri target = revision.canonical();
    String volume = MediaStore.getVolumeName(target);
    long id = ContentUris.parseId(target);
    if (!RawFormats.accepts(name)
        || !folder.startsWith("Pictures/CameraSync/")
        || revision.epoch() == null
        || revision.epoch().isEmpty()
        || !revision.epoch().equals(MediaStore.getVersion(context, volume))) return null;
    try (Cursor row = context.getContentResolver().query(target, COLUMNS, null, null, null)) {
      if (!MediaStoreRow.moveToOnlyRow(row)
          || !matchesLong(row, 0, id)
          || !name.equals(row.getString(1))
          || !folder.equals(row.getString(2))
          || !matchesLong(row, 3, bytes)
          || !volume.equals(row.getString(7))
          || !context.getPackageName().equals(row.getString(8))
          || !matchesLong(row, 9, revision.added())
          || !matchesLong(row, 10, revision.modified())
          || !matchesLong(row, 11, 0)
          || !matchesLong(row, 12, 0)
          || !revision.epoch().equals(MediaStore.getVersion(context, volume))) return null;
      long taken = row.getLong(5);
      if (taken <= 0 && jp.nano.rawgallery.camera.MediaTypes.INSTANCE.isOri(name))
        taken = SyncPolicy.secondsToMillis(captureSeconds);
      var photo =
          new PhotoRepository.Photo(
              galleryUri(target),
              name,
              folder,
              bytes,
              row.getLong(4),
              taken,
              SyncPolicy.secondsToMillis(row.getLong(6)),
              0,
              null,
              revision);
      MediaStoreRow.requireComplete(row);
      return photo;
    }
  }

  private static boolean matchesLong(Cursor row, int column, long value) {
    return row.getType(column) == Cursor.FIELD_TYPE_INTEGER && row.getLong(column) == value;
  }

  private static Uri galleryUri(Uri canonical) {
    String volume = MediaStore.getVolumeName(canonical);
    return ContentUris.withAppendedId(
        MediaStore.Files.getContentUri(
            PhotoStorage.PRIMARY.equals(volume) ? MediaStore.VOLUME_EXTERNAL : volume),
        ContentUris.parseId(canonical));
  }
}
