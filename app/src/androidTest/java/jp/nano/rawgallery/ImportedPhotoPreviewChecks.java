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
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.UUID;

final class ImportedPhotoPreviewChecks {
  private ImportedPhotoPreviewChecks() {}

  static void run(Instrumentation instrumentation) throws Exception {
    Context context = instrumentation.getTargetContext();
    checkRetention(context);
    checkRawCapture(instrumentation);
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
      require(cache.captureMetadata(photo) == null, "unbound capture data stays private");
      var capture = cache.captureMetadata(movedPhoto);
      require(
          capture != null
              && name.equals(capture.model)
              && capture.taken == RawPreview.captureTime("2025:02:03 04:05:06", "+09:00")
              && RawPreview.BurstFrame.NONE.equals(capture.burstFrame),
          "relocated row reuses the local JPEG capture time, model and burst probe");
      try (var store = new ArchiveStore(context)) {
        var archiveKey = movedPhoto.archiveKey();
        store.writeIndexMetadata(
            java.util.List.of(
                new ArchiveStore.IndexMetadata(archiveKey, capture, true, capture.burstFrame)),
            () -> false);
        require(
            capture.burstFrame.equals(store.readMetadata(archiveKey).burstFrame),
            "imported burst probe survives a new index read");
      }
      ImportedPhotoPreviews.bindPrepared(
          context, saved, data.length, sha, epoch, initial.added(), initial.modified(), false);
      require(
          repository.hasRecentImportPreview(movedPhoto),
          "late preparation makes moved alias ready");
      var receipt =
          new ImportedPhotoPreviews.Alias(
              saved, epoch, initial.added(), initial.modified(), data.length, sha, false);
      var indexed = cache.snapshot(receipt);
      require(
          indexed != null && indexed.shareSourceRevision != null,
          "gallery revision for background preparation");
      ImportPreparation.enqueue(
          context, saved, data.length, sha, epoch, initial.added(), initial.modified(), false);
      long deadline = android.os.SystemClock.elapsedRealtime() + 15000;
      try (var analysis = new ReviewPreparation(context)) {
        while (!analysis.ready(indexed, false)
            && android.os.SystemClock.elapsedRealtime() < deadline)
          android.os.SystemClock.sleep(50);
        require(
            repository.prepared(indexed)
                && PreviewPlaceholders.get(context).has(indexed)
                && analysis.ready(indexed, false),
            "import prepares preview, placeholder and measurements");
        require(
            analysis.prepare(indexed, false) && analysis.decoded() == 0,
            "stored analysis is reused");
      }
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

      require(cache.captureMetadata(wrongName) == null, "capture data requires the live filename");

      // Advance the live generation without changing the bytes or path. A fresh snapshot still
      // cannot access the old generation's asset.
      var mutation = new ContentValues();
      mutation.put(MediaStore.MediaColumns.IS_FAVORITE, 1);
      require(resolver.update(saved, mutation, null, null) == 1, "advance media revision");
      var advanced = revision(context, saved);
      require(
          advanced.bytes() == initial.bytes() && advanced.modified() > initial.modified(),
          "same bytes with a new provider generation");
      require(cache.snapshot(receipt) == null, "changed row rejects queued import preparation");
      var revised =
          new PhotoRepository.Photo(galleryUri, name, folder, data.length, advanced.timestamp(), 0);
      require(
          repository.importedThumbnailForDisplay(revised, 400, () -> false, null) == null,
          "provider generation invalidates prepared tile");
      require(cache.captureMetadata(revised) == null, "new generation invalidates capture data");
      File sidecar = new File(derived, "capture.json");
      Files.write(sidecar.toPath(), "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
      require(cache.captureMetadata(movedPhoto) == null, "incomplete capture data is a miss");
      require(cache.viewer(key) != null, "capture failure leaves viewer available");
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

  private static void checkRawCapture(Instrumentation instrumentation) throws Exception {
    Context context = instrumentation.getTargetContext();
    String name = "prepared-" + UUID.randomUUID() + ".dng";
    String folder = "Pictures/CameraSync/Loupe preview check/";
    File copy = File.createTempFile("raw-check-", ".dng", context.getCacheDir());
    Uri saved = null;
    File derived = null;
    try {
      try (var input = instrumentation.getContext().getAssets().open("paired-raw.dng")) {
        Files.copy(input, copy.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      }
      // The paired DNG contains sensor data only. Supply a unique full JPEG stream
      // for the same embedded-image scan used by the RAW viewer.
      File embedded = File.createTempFile("embedded-", ".jpg", context.getCacheDir());
      try {
        makeJpeg(embedded, name);
        Files.write(
            copy.toPath(),
            Files.readAllBytes(embedded.toPath()),
            java.nio.file.StandardOpenOption.APPEND);
      } finally {
        embedded.delete();
      }
      byte[] data = Files.readAllBytes(copy.toPath());
      String sha = jp.nano.rawgallery.camera.StagedLedgerChecks.hash(data);
      saved = publish(context, folder, name, data);
      var row = revision(context, saved);
      var photo = new PhotoRepository.Photo(saved, name, folder, data.length, row.timestamp(), 0);
      var cache = new ImportedPhotoPreviews(context);
      try (var descriptor = ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)) {
        ImportedPhotoPreviews.prepare(
            context,
            descriptor,
            saved,
            name,
            data.length,
            sha,
            MediaStore.getVersion(context, PhotoStorage.PRIMARY),
            row.added(),
            row.modified(),
            false,
            () -> false);
      }
      var asset = cache.viewer(ImportedPhotoPreviews.contentKey(data.length, sha));
      require(asset != null, "prepared RAW viewer");
      derived = asset.file.getParentFile();
      var capture = cache.captureMetadata(photo);
      try (var store = new ArchiveStore(context)) {
        var expected = store.inspectMetadata(photo);
        require(
            capture != null
                && expected.model.equals(capture.model)
                && expected.taken == capture.taken,
            "local RAW capture matches original inspection");
      }
    } finally {
      if (saved != null) context.getContentResolver().delete(saved, null, null);
      if (derived != null) {
        for (File file : derived.listFiles()) file.delete();
        derived.delete();
      }
      copy.delete();
    }
  }

  private static void checkRetention(Context context) throws Exception {
    File assets =
        Files.createTempDirectory(context.getCacheDir().toPath(), "preview-budget-").toFile();
    long mib = 1024L * 1024;
    try {
      // Use sparse files to exercise the production byte and entry limits without decoding photos.
      var budget = new ImportedPhotoPreviews.AssetBudget(assets);
      for (int i = 0; i < 1109; i++) {
        File content = new File(assets, Integer.toString(i));
        require(content.mkdir(), "create burst entry");
        sparse(new File(content, "tile.jpg"), 48 * 1024);
        if (i < 39) {
          sparse(new File(content, "viewer.jpg"), 2 * mib);
          sparse(new File(content, "viewer.json"), 128);
        }
        budget.record(content);
      }
      File next = new File(assets, "next");
      require(budget.reserve(next, 2 * mib, true), "make room for one more tile");
      require(assets.list().length == 1109, "preserve all burst tiles under byte pressure");
      require(
          !new File(assets, "0/viewer.jpg").exists() && !new File(assets, "0/viewer.json").exists(),
          "prune the old viewer and its metadata together");
      require(new File(assets, "38/viewer.jpg").exists(), "keep recent viewer");
      for (int i = 0; i < 1109; i++)
        require(new File(assets, i + "/tile.jpg").isFile(), "retain burst tile " + i);

      // Reload the index as after process restart, including a previously interrupted write.
      sparse(new File(assets, "0/tile.jpg"), 2 * mib);
      sparse(new File(assets, "0/import.part"), mib);
      budget = new ImportedPhotoPreviews.AssetBudget(assets);
      require(!new File(assets, "0/import.part").exists(), "remove interrupted write");
      require(budget.reserve(next, 2 * mib, true), "account for cached files after restart");
      long bytes = 0;
      for (File content : assets.listFiles())
        for (File file : content.listFiles()) bytes += file.length();
      require(bytes + 2 * mib <= 128 * mib, "bound total bytes including the upcoming write");
      require(!budget.reserve(new File(assets, "0"), 80 * mib, false), "skip optional viewer");
      require(assets.list().length == 1109, "optional viewer cannot evict a tile");
      for (int i = 1109; i < 2048; i++) {
        File content = new File(assets, Integer.toString(i));
        require(content.mkdir(), "create additional tile entry");
        sparse(new File(content, "tile.jpg"), 1);
        budget.record(content);
      }
      require(budget.reserve(next, 1, true), "make room at entry limit");
      require(assets.list().length == 2047, "evict one entry for the next tile");
    } finally {
      for (File content : assets.listFiles()) {
        for (File file : content.listFiles()) file.delete();
        content.delete();
      }
      assets.delete();
    }
  }

  private static void sparse(File file, long length) throws Exception {
    try (var out = new RandomAccessFile(file, "rw")) {
      out.setLength(length);
    }
  }

  private static Uri publish(Context context, String folder, String name, byte[] data)
      throws Exception {
    var resolver = context.getContentResolver();
    var row = new ContentValues();
    row.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
    row.put(MediaStore.MediaColumns.RELATIVE_PATH, folder);
    row.put(
        MediaStore.MediaColumns.MIME_TYPE,
        name.endsWith(".dng") ? "image/x-adobe-dng" : "image/jpeg");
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
    exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2025:02:03 04:05:06");
    exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+09:00");
    exif.saveAttributes();
  }

  private static void require(boolean condition, String explanation) {
    if (!condition) throw new AssertionError(explanation);
  }
}
