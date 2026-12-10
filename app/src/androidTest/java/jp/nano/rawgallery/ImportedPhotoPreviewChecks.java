package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import androidx.exifinterface.media.ExifInterface;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.UUID;

final class ImportedPhotoPreviewChecks {
  private ImportedPhotoPreviewChecks() {}

  static void run(Instrumentation instrumentation) throws Exception {
    Context context = instrumentation.getTargetContext();
    String name = "prepared-" + UUID.randomUUID() + ".jpg";
    String folder = "Pictures/CameraSync/Loupe preview check/";
    File copy = File.createTempFile("preview-check-", ".jpg", context.getCacheDir());
    Uri saved = null;
    Uri moved = null;
    File derived = null;
    try {
      makeJpeg(copy, name);
      byte[] data = Files.readAllBytes(copy.toPath());
      StringBuilder hex = new StringBuilder(64);
      for (byte value : MessageDigest.getInstance("SHA-256").digest(data))
        hex.append(Character.forDigit((value >>> 4) & 15, 16))
            .append(Character.forDigit(value & 15, 16));
      String sha = hex.toString();
      var resolver = context.getContentResolver();
      saved = publish(context, folder, name, data);
      var initial = revision(context, saved);
      require(data.length == initial.bytes(), "published length");
      String epoch = MediaStore.getVersion(context, PhotoStorage.PRIMARY);

      // Transfer completion can publish a new row alias before the source worker starts.
      String destination = "Pictures/CameraSync/Loupe preview transfer check/";
      moved = publish(context, destination, name, data);
      var movedRevision = revision(context, moved);
      ImportedPhotoPreviews.relocate(
          context, moved, data.length, sha, epoch, movedRevision.added(), movedRevision.modified());
      var movedPhoto =
          new PhotoRepository.Photo(
              moved, name, destination, data.length, movedRevision.timestamp(), 0);
      PhotoRepository repository = new PhotoRepository(context);
      require(!repository.hasRecentImportPreview(movedPhoto), "alias alone has no ready tile");

      try (var descriptor = ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)) {
        ImportedPhotoPreviews.prepareAssets(
            context, descriptor, name, data.length, sha, () -> {}, () -> false);
      }

      // The grid uses the merged Files URI for primary storage.
      Uri galleryUri =
          ContentUris.withAppendedId(
              MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL),
              ContentUris.parseId(saved));
      var photo =
          new PhotoRepository.Photo(galleryUri, name, folder, data.length, initial.timestamp(), 0);
      var cache = new ImportedPhotoPreviews(context);
      var key = ImportedPhotoPreviews.contentKey(data.length, sha);
      var asset = cache.viewer(key);
      require(asset != null, "independent viewer image saved");
      derived = asset.file.getParentFile();
      require(cache.candidate(photo) == null, "uncommitted assets are not exposed through a row");
      ImportedPhotoPreviews.bindPrepared(
          context, saved, data.length, sha, epoch, initial.added(), initial.modified(), false);
      require(
          repository.hasRecentImportPreview(movedPhoto),
          "late preparation makes moved alias ready");
      var movedTile = repository.importedThumbnailForDisplay(movedPhoto, 400, () -> false, null);
      require(movedTile != null, "new row reuses source asset after late preparation");
      movedTile.bitmap().recycle();
      var movedViewer = repository.viewerImage(movedPhoto, () -> false);
      try {
        require(movedViewer.preview().file.equals(asset.file), "both rows use one content asset");
      } finally {
        movedViewer.bitmap().recycle();
      }
      require(repository.hasRecentImportPreview(photo), "merged URI resolves recent alias");
      var tile = repository.importedThumbnailForDisplay(photo, 400, () -> false, null);
      require(tile != null, "verified prepared grid hit");
      try {
        require(
            tile.bitmap().getHeight() == 400 && Math.abs(tile.bitmap().getWidth() - 267) <= 1,
            "rotation and tile scaling: "
                + tile.bitmap().getWidth()
                + "x"
                + tile.bitmap().getHeight());
      } finally {
        tile.bitmap().recycle();
      }
      var viewer = repository.viewerImage(photo, () -> false);
      try {
        require(
            viewer.preview().file.equals(asset.file)
                && viewer.preview().orientation == 1
                && viewer.bitmap().getWidth() == 600
                && viewer.bitmap().getHeight() == 900,
            "viewer renders the larger oriented asset: "
                + viewer.bitmap().getWidth()
                + "x"
                + viewer.bitmap().getHeight());
      } finally {
        viewer.bitmap().recycle();
      }
      var wrongName =
          new PhotoRepository.Photo(
              galleryUri, "another.jpg", folder, data.length, initial.timestamp(), 0);
      require(
          repository.importedThumbnailForDisplay(wrongName, 400, () -> false, null) == null,
          "same-ID alias cannot attach to a different filename");

      // Advance the live generation without changing the bytes or path. A fresh snapshot still
      // cannot access the old generation's asset.
      var mutation = new ContentValues();
      mutation.put(MediaStore.MediaColumns.IS_FAVORITE, 1);
      require(resolver.update(saved, mutation, null, null) == 1, "advance media revision");
      var advanced = revision(context, saved);
      require(
          advanced.bytes() == initial.bytes() && advanced.modified() > initial.modified(),
          "same bytes with a new provider generation");
      var revised =
          new PhotoRepository.Photo(galleryUri, name, folder, data.length, advanced.timestamp(), 0);
      require(
          repository.importedThumbnailForDisplay(revised, 400, () -> false, null) == null,
          "provider generation invalidates prepared tile");
      Bitmap fallbackTile = repository.thumbnailForDisplay(revised, 400, () -> false);
      require(fallbackTile != null, "existing thumbnail path remains available after a cache miss");
      fallbackTile.recycle();

      Files.write(asset.file.toPath(), new byte[] {1, 2, 3});
      var fallbackViewer = repository.viewerImage(movedPhoto, () -> false);
      try {
        require(
            !fallbackViewer.preview().file.equals(asset.file),
            "corrupt imported viewer falls through to the ordinary loader");
      } finally {
        fallbackViewer.bitmap().recycle();
      }
    } finally {
      if (saved != null) context.getContentResolver().delete(saved, null, null);
      if (moved != null) context.getContentResolver().delete(moved, null, null);
      if (derived != null) {
        File[] files = derived.listFiles();
        if (files != null) for (File file : files) file.delete();
        derived.delete();
      }
      copy.delete();
    }
  }

  private static Uri publish(Context context, String folder, String name, byte[] data)
      throws Exception {
    var resolver = context.getContentResolver();
    var row = new ContentValues();
    row.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
    row.put(MediaStore.MediaColumns.RELATIVE_PATH, folder);
    row.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
    row.put(MediaStore.MediaColumns.IS_PENDING, 1);
    Uri saved = resolver.insert(MediaStore.Images.Media.getContentUri(PhotoStorage.PRIMARY), row);
    require(saved != null, "insert preview check photo");
    boolean complete = false;
    try {
      try (var out = resolver.openOutputStream(saved, "w")) {
        require(out != null, "open preview check photo");
        out.write(data);
      }
      var published = new ContentValues();
      published.put(MediaStore.MediaColumns.IS_PENDING, 0);
      require(resolver.update(saved, published, null, null) == 1, "publish check photo");
      complete = true;
      return saved;
    } finally {
      if (!complete) resolver.delete(saved, null, null);
    }
  }

  private record Revision(long bytes, long timestamp, long added, long modified) {}

  private static Revision revision(Context context, Uri saved) {
    try (var row =
        context
            .getContentResolver()
            .query(
                saved,
                new String[] {
                  MediaStore.MediaColumns.SIZE,
                  MediaStore.MediaColumns.DATE_MODIFIED,
                  MediaStore.MediaColumns.GENERATION_ADDED,
                  MediaStore.MediaColumns.GENERATION_MODIFIED
                },
                null,
                null,
                null)) {
      require(row != null && row.moveToFirst(), "query check photo");
      return new Revision(row.getLong(0), row.getLong(1), row.getLong(2), row.getLong(3));
    }
  }

  private static void makeJpeg(File destination, String model) throws Exception {
    Bitmap bitmap = Bitmap.createBitmap(900, 600, Bitmap.Config.ARGB_8888);
    try (var out = new FileOutputStream(destination)) {
      bitmap.eraseColor(Color.GREEN);
      require(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out), "create check JPEG");
    } finally {
      bitmap.recycle();
    }
    var exif = new ExifInterface(destination.getPath());
    exif.setAttribute(ExifInterface.TAG_ORIENTATION, "6");
    exif.setAttribute(ExifInterface.TAG_MODEL, model);
    exif.saveAttributes();
  }

  private static void require(boolean condition, String explanation) {
    if (!condition) throw new AssertionError(explanation);
  }
}
