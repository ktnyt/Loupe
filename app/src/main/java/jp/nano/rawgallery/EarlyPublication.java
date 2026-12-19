package jp.nano.rawgallery;

import android.content.ContentUris;
import android.net.Uri;
import android.provider.MediaStore;
import java.util.function.Supplier;

/** Record only receipt data here. The gallery worker reads dates when validating the batch. */
public final class EarlyPublication {
  private EarlyPublication() {}

  static final long UNREAD_DATE = -1;

  public static void imported(
      Uri target,
      String name,
      String folder,
      long bytes,
      String epoch,
      long added,
      long modified,
      long captureSeconds) {
    try {
      if (!RawFormats.accepts(name)
          || !folder.startsWith("Pictures/CameraSync/")
          || epoch == null
          || epoch.isEmpty()) return;
      var revision = new MediaRevision(target, epoch, added, modified);
      long fallback =
          jp.nano.rawgallery.camera.MediaTypes.INSTANCE.isOri(name)
              ? SyncPolicy.secondsToMillis(captureSeconds)
              : 0;
      EarlyGallery.add(
          new PhotoRepository.Photo(
              galleryUri(target),
              name,
              folder,
              bytes,
              UNREAD_DATE,
              fallback,
              0,
              0,
              null,
              revision));
      EarlyDisplay.changed();
    } catch (RuntimeException unavailable) {
      // Receipt already committed. The normal index can still display the photo.
    }
  }

  static void moved(
      MediaRevision source, PhotoIdentity identity, Supplier<PhotoRepository.Photo> target) {
    try {
      EarlyGallery.move(galleryUri(source.canonical()), source, identity, target.get());
      EarlyDisplay.changed();
    } catch (RuntimeException unavailable) {
      // Display work must not fail a completed move.
    }
  }

  private static Uri galleryUri(Uri canonical) {
    String volume = MediaStore.getVolumeName(canonical);
    return ContentUris.withAppendedId(
        MediaStore.Files.getContentUri(
            PhotoStorage.PRIMARY.equals(volume) ? MediaStore.VOLUME_EXTERNAL : volume),
        ContentUris.parseId(canonical));
  }
}
