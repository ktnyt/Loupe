package jp.nano.rawgallery;

import android.content.Context;
import android.os.Environment;
import android.os.StatFs;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.camera.CameraImportGate;

/** A point-in-time observation. Only the selected volume contributes to the photo breakdown. */
record StorageUsage(
    String destination,
    Space device,
    Space card,
    long previews,
    StoragePhotos.Summary photos,
    boolean busy) {
  record Space(long total, long free) {
    boolean known() {
      return total > 0 && free >= 0 && free <= total;
    }

    long used() {
      return known() ? total - free : -1;
    }

    int perMille() {
      return known() ? (int) Math.round(1000d * used() / total) : 0;
    }
  }

  private static final Space UNKNOWN = new Space(-1, -1);

  private static Space space(File root) {
    if (root == null) return UNKNOWN;
    try {
      var stat = new StatFs(root.getAbsolutePath());
      return new Space(stat.getTotalBytes(), stat.getAvailableBytes());
    } catch (IllegalArgumentException | SecurityException e) {
      return UNKNOWN;
    }
  }

  private static Space cardSpace(Context context, String volume) {
    for (var candidate : PhotoStorage.volumes(context)) {
      if (!volume.equals(candidate.getMediaStoreVolumeName())) continue;
      String state = candidate.getState();
      if (Environment.MEDIA_MOUNTED.equals(state)
          || Environment.MEDIA_MOUNTED_READ_ONLY.equals(state))
        return space(candidate.getDirectory());
    }
    return null;
  }

  static StorageUsage read(Context context, BooleanSupplier cancelled) {
    return read(context, cancelled, ignored -> {});
  }

  static StorageUsage read(
      Context context,
      BooleanSupplier cancelled,
      java.util.function.Consumer<StorageUsage> initial) {
    String volume = PhotoStorage.selected(context);
    boolean external = !PhotoStorage.PRIMARY.equals(volume);
    String label = external ? PhotoStorage.label(context, volume) : null;
    Space device = space(context.getFilesDir());
    Space card = external ? cardSpace(context, volume) : null;
    initial.accept(new StorageUsage(label, device, card, -1, null, false));
    BooleanSupplier stopped =
        () ->
            cancelled.getAsBoolean()
                || CameraImportGate.busyForDisplayRecovery()
                || PhotoMoveStatus.current().running()
                || StagedPhotoTransfer.state(context).transferring();
    StoragePhotos.Summary photos = null;
    if (!stopped.getAsBoolean() && (!external || card != null)) {
      try {
        photos = StoragePhotos.read(context, volume, stopped);
      } catch (IOException | RuntimeException ignored) {
        /* Keep independent filesystem measurements. */
      }
    }
    long previews = -1;
    if (!stopped.getAsBoolean()) {
      try {
        previews =
            previewBytes(
                stopped,
                new File(context.getFilesDir(), "prepared-previews").toPath(),
                new File(context.getCacheDir(), "previews").toPath(),
                new File(context.getCacheDir(), "imported-previews-v1").toPath());
      } catch (IOException | RuntimeException ignored) {
        /* An incomplete traversal is not zero bytes. */
      }
    }
    if (external && card != null && cardSpace(context, volume) == null) {
      card = null;
      photos = null;
    }
    return new StorageUsage(label, device, card, previews, photos, stopped.getAsBoolean());
  }

  // Sum logical sizes only. Never follow links, open photos, or create cache directories.
  static long previewBytes(BooleanSupplier stopped, Path... directories) throws IOException {
    class Sum extends SimpleFileVisitor<Path> {
      long total;

      void check() throws InterruptedIOException {
        if (stopped.getAsBoolean()) throw new InterruptedIOException();
      }

      @Override
      public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
          throws IOException {
        check();
        return FileVisitResult.CONTINUE;
      }

      @Override
      public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
        check();
        if (attrs.isRegularFile()) total = Math.addExact(total, attrs.size());
        return FileVisitResult.CONTINUE;
      }
    }
    Sum sum = new Sum();
    for (Path directory : directories) {
      sum.check();
      if (!Files.notExists(directory, LinkOption.NOFOLLOW_LINKS))
        Files.walkFileTree(directory, sum);
    }
    return sum.total;
  }
}
