package jp.nano.rawgallery;

import android.content.ContentUris;
import android.content.Context;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Keep publication metadata in memory only for the exact revision that passed verification. */
public final class EarlyPublication {
  private EarlyPublication() {}

  static final long UNREAD_DATE = -1;

  // At most 2 MiB of queued prefixes. Saturation leaves grouping to the normal index.
  private static final ThreadPoolExecutor worker =
      new ThreadPoolExecutor(
          1,
          1,
          15,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(16),
          task -> new Thread(task, "EarlyCapture"),
          new ThreadPoolExecutor.DiscardPolicy());

  /** Copy only the beginning of the photo while its bytes already pass through the publisher. */
  public static final class Header {
    private final byte[] prefix;
    private final boolean jpeg;
    private int used;

    public Header(String name, long size) {
      String extension = RawFormats.extension(name);
      jpeg = extension.equals("jpg") || extension.equals("jpeg");
      prefix = new byte[jpeg || extension.equals("orf") ? (int) Math.min(size, 128 * 1024) : 0];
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
        var info =
            jpeg
                ? ArchiveStore.readJpegCapture(new ByteArrayInputStream(prefix, 0, used))
                : RawPreview.readBurstMetadata(prefix, used);
        return info == null
            ? null
            : new ArchiveStore.RawMetadata(info.model(), info.taken(), info.frame());
      } catch (IOException | RuntimeException unavailable) {
        return null;
      }
    }

    private void inspect(Context context, PhotoRepository.Photo photo) {
      android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
      try {
        var metadata = metadata();
        if (metadata == null
            && used < photo.size
            && PhotoStorage.PRIMARY.equals(PhotoStorage.volumeOf(photo.uri))
            && EarlyGallery.current(context, photo)) {
          // Only the verified primary copy is eligible. Never reopen the card or follow a move.
          try (var source =
              new PhotoRepository.DescriptorSource(
                  context.getContentResolver(), photo.mediaRevision.canonical(), photo.size)) {
            if (source.length() != photo.size) return;
            RawPreview.BurstMetadata info;
            if (jpeg) {
              try (var input = source.rewindStream()) {
                info = ArchiveStore.readJpegCapture(input);
              }
            } else {
              info = RawPreview.readBurstMetadata(source);
            }
            if (info == null || !EarlyGallery.current(context, photo)) return;
            metadata = new ArchiveStore.RawMetadata(info.model(), info.taken(), info.frame());
          }
        }
        if (metadata != null && EarlyGallery.captured(photo, metadata)) EarlyDisplay.changed();
      } catch (IOException | RuntimeException unavailable) {
        // A move, unavailable row or incomplete EXIF can defer grouping to the full index.
      }
    }
  }

  public static void imported(
      Context context,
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
      var photo =
          new PhotoRepository.Photo(
              galleryUri(target), name, folder, bytes, UNREAD_DATE, fallback, 0, 0, null, revision);
      EarlyGallery.add(photo);
      EarlyDisplay.changed();
      if (header.used > 0) worker.execute(() -> header.inspect(context, photo));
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
