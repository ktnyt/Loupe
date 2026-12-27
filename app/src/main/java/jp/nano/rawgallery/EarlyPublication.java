package jp.nano.rawgallery;

import android.content.ContentUris;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.IOException;
import java.util.function.Supplier;

/** Keep publication metadata in memory only for the exact revision that passed verification. */
public final class EarlyPublication {
  private EarlyPublication() {}

  static final long UNREAD_DATE = -1;

  /** Copy only the beginning of an ORF while its bytes already pass through the publisher. */
  public static final class Header {
    private final byte[] prefix;
    private int used;

    public Header(String name, long size) {
      prefix =
          new byte[RawFormats.extension(name).equals("orf") ? (int) Math.min(size, 128 * 1024) : 0];
    }

    public void append(byte[] buffer, int count) {
      int copy = Math.min(count, prefix.length - used);
      if (copy == 0) return;
      System.arraycopy(buffer, 0, prefix, used, copy);
      used += copy;
    }

    ArchiveStore.RawMetadata metadata() {
      if (used == 0) return null;
      try {
        var info = RawPreview.readBurstMetadata(prefix, used);
        return info == null
            ? null
            : new ArchiveStore.RawMetadata(info.model(), info.taken(), info.frame());
      } catch (IOException | RuntimeException unavailable) {
        // Missing or out-of-range EXIF is left to the full index.
        return null;
      }
    }
  }

  public static void imported(
      Uri target,
      String name,
      String folder,
      long bytes,
      String epoch,
      long added,
      long modified,
      long captureSeconds,
      Header header) {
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
              galleryUri(target), name, folder, bytes, UNREAD_DATE, fallback, 0, 0, null, revision),
          header.metadata());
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
