package jp.nano.rawgallery;

import static jp.nano.rawgallery.PhotoStorageChecks.require;

import android.content.ContentUris;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import jp.nano.rawgallery.PhotoStorageChecks.Fixture;
import org.json.JSONObject;

/** Only the isolated storage APK dispatches this check. No credentials or network are involved. */
final class E2SpaceChecks {
  private static final String BUCKET = "synthetic-e2-space";
  private static final String VERSION = "fixture-version-1";

  static String run(Fixture f) throws Exception {
    roundTrip(f, false);
    roundTrip(f, true);
    return "PASS e2 space: secondary JPEG and synthetic RAW, corruption guard, cancellation, changed version, persistent preview, verified original";
  }

  private static void roundTrip(Fixture f, boolean raw) throws Exception {
    Context context = f.isolatedContext();
    byte[] jpeg = PhotoStorageChecks.jpeg(0xff89532a);
    byte[] original = raw ? ExifParityData.embedded(1, jpeg) : jpeg;
    Uri source = f.insert(f.secondary, raw ? "E2_SPACE_0002.DNG" : "E2_SPACE_0001.JPG", original);
    var gallery = f.photo(source);
    var candidate =
        E2AutoSync.candidates(context).stream()
            .filter(
                row ->
                    f.secondary.equals(row.volume())
                        && f.path.equals(row.photo().folder)
                        && ContentUris.parseId(row.photo().uri) == ContentUris.parseId(source))
            .findFirst()
            .orElseThrow(() -> new AssertionError("Secondary photo missing from backup scan"));
    String key = E2AutoSync.key(candidate, BUCKET, Long.toString(candidate.generation()));
    var receipt =
        ArchiveStore.base(candidate.photo())
            .put("key", key)
            .put("provider", "idrive-e2")
            .put("bucket", BUCKET)
            .put("sha", E2Archive.sha256(original))
            .put("mime", RawFormats.mime(gallery.name))
            .put("version", VERSION)
            .put("verifiedAt", System.currentTimeMillis());
    byte[] corrupt = original.clone();
    corrupt[corrupt.length - 1] ^= 1;
    try (ArchiveStore records = E2Settings.openRecords(context)) {
      records.put(receipt, "verified");
      var mismatch = records.get(key).put("sha", E2Archive.sha256(corrupt));
      try {
        prepare(
            context,
            candidate,
            gallery,
            mismatch,
            true,
            row -> {
              throw new AssertionError("Stop at the changed local hash before downloading");
            });
        throw new AssertionError("Reject mismatched local bytes");
      } catch (IOException expected) {
        require(Arrays.equals(original, f.read(source)), "Preserve mismatched card bytes");
      }
      try {
        prepare(
            context,
            candidate,
            gallery,
            records.get(key),
            true,
            row -> download(context, row, corrupt));
        throw new AssertionError("Damaged remote bytes must stop preparation");
      } catch (IOException expected) {
        require(Arrays.equals(original, f.read(source)), "Remote corruption preserves card bytes");
      }
      var prepared =
          prepare(
              context,
              candidate,
              gallery,
              records.get(key),
              raw,
              row -> download(context, row, original));
      require(
          !E2Cleanup.commitCard(
              context,
              records,
              prepared,
              7,
              () -> false,
              row -> require(VERSION.equals(row.getString("version")), "remote version")),
          "Cancellation prevents removal after the download");
      require(
          Arrays.equals(original, f.read(source)), "Cancelled confirmation protects the original");
      require("verified".equals(records.get(key).getString("state")), "Receipt stays verified");

      try {
        E2Cleanup.commitCard(
            context,
            records,
            prepared,
            7,
            () -> true,
            row -> {
              throw new IOException("Missing remote version");
            });
        throw new AssertionError("Missing remote must abort release");
      } catch (IOException expected) {
        require(Arrays.equals(original, f.read(source)), "Absent remote protects local photo");
      }
      records.put(records.get(key).put("version", "replacement-version"), "verified");
      require(
          !E2Cleanup.commitCard(
              context,
              records,
              prepared,
              7,
              () -> true,
              row -> require(VERSION.equals(row.getString("version")), "remote version")),
          "A changed backup version invalidates the earlier download");
      require(Arrays.equals(original, f.read(source)), "Version change keeps the local card file");
      require(
          !new File(context.getFilesDir(), "e2-previews/" + key + "-thumb.webp").exists(),
          "No private preview for a rejected release");
      records.put(receipt, "verified");
      require(
          E2Cleanup.commitCard(
              context,
              records,
              prepared,
              7,
              () -> true,
              row -> require(VERSION.equals(row.getString("version")), "remote version"),
              () ->
                  require(
                      Thread.holdsLock(E2Settings.DESTINATION_LOCK)
                          && E2Cleanup.released(records.get(key)),
                      "Account for the committed release before pause or cancellation can acquire the lock")),
          "Release verified card JPEG");
      require(
          f.rows(f.secondary).isEmpty(), "Released original left no pending or trashed card row");
      require(E2Cleanup.released(records.get(key)), "Persist released receipt");
    }
    try {
      verifyRecovery(context, key, gallery, original, corrupt);
    } finally {
      Files.deleteIfExists(
          new File(context.getFilesDir(), "e2-previews/" + key + "-thumb.webp").toPath());
    }
  }

  private static E2Cleanup.Card prepare(
      Context context,
      E2AutoSync.Candidate candidate,
      PhotoRepository.Photo gallery,
      JSONObject receipt,
      boolean byCaptureDay,
      E2SpaceDownloads.Fetch<JSONObject> download)
      throws Exception {
    var item = new E2Space.Item(candidate, gallery, receipt.getString("key"), gallery.taken);
    var cards =
        E2Space.prepareBatch(
            List.of(item),
            byCaptureDay,
            () -> false,
            row -> E2Cleanup.bindCard(context, row.candidate(), row.gallery(), receipt, () -> true),
            source -> download.fetch(source.receipt()),
            (source, file, ordinal) -> E2Cleanup.verifyCard(context, source, file, () -> true));
    return cards.get(0);
  }

  private static File download(Context context, JSONObject row, byte[] body) throws Exception {
    require(
        BUCKET.equals(row.getString("bucket")) && VERSION.equals(row.getString("version")),
        "Download the exact backup version");
    File dir = Files.createTempDirectory(context.getCacheDir().toPath(), "e2-export-").toFile();
    return Files.write(new File(dir, "original").toPath(), body).toFile();
  }

  static PhotoRepository.Photo verifyPreview(
      Context context, String key, PhotoRepository.Photo gallery) throws Exception {
    var archived =
        new PhotoRepository(context)
            .scan("すべて").stream()
                .filter(
                    photo -> photo.folder.equals(gallery.folder) && photo.name.equals(gallery.name))
                .findFirst()
                .orElseThrow(
                    () -> new AssertionError("Released photo missing after gallery rescan"));
    require(
        archived.isArchived()
            && key.equals(archived.uri.getHost())
            && ArchiveStore.key(gallery).equals(ArchiveStore.key(archived))
            && GallerySelection.selectionKey(gallery)
                .equals(GallerySelection.selectionKey(archived))
            && gallery.tagSource().equals(archived.tagSource())
            && gallery.sortTime() == archived.sortTime(),
        "Preserve gallery identity, tags and sort order");
    var preview = E2Cleanup.preview(context, archived.uri);
    Bitmap bitmap = PhotoRepository.bitmap(preview, 256);
    try {
      require(bitmap.getWidth() > 0 && bitmap.getHeight() > 0, "Decode persisted preview offline");
    } finally {
      bitmap.recycle();
    }
    return archived;
  }

  private static void verifyRecovery(
      Context context, String key, PhotoRepository.Photo gallery, byte[] original, byte[] corrupt)
      throws Exception {
    var archived = verifyPreview(context, key, gallery);
    var preview = E2Cleanup.preview(context, archived.uri);
    try {
      OriginalCache.obtain(
          context,
          archived,
          null,
          (row, partial, transfer) -> Files.write(partial.toPath(), corrupt));
      throw new AssertionError("Reject corrupt bytes on restore");
    } catch (IOException expected) {
      require(preview.file.isFile(), "Failed restore preserves offline preview");
    }
    var recovered =
        OriginalCache.obtain(
            context,
            archived,
            null,
            (row, partial, transfer) -> {
              require(VERSION.equals(row.getString("version")), "Restore the released version");
              Files.write(partial.toPath(), original);
            });
    File restored = new File(recovered.uri.getPath());
    // An already cached file makes any unintended automatic original stage observable without
    // networking.
    Files.delete(preview.file.toPath());
    var main = new android.os.Handler(android.os.Looper.getMainLooper());
    var steps = new java.util.concurrent.CopyOnWriteArrayList<String>();
    ViewerPhotoLoad.read(
        context,
        new PhotoRepository(context),
        archived,
        main,
        () -> true,
        new ViewerPhotoLoad.Display() {
          public void preview(PhotoRepository.Preview source, Bitmap bitmap) {
            steps.add("preview");
            bitmap.recycle();
          }

          public void previewUnavailable() {
            steps.add("missing");
          }

          public void original(PhotoRepository.Preview source, Bitmap bitmap) {
            steps.add("original");
            bitmap.recycle();
          }

          public void originalUnavailable(boolean legacy) {
            steps.add("failed");
          }
        });
    var rendered = new java.util.concurrent.CountDownLatch(1);
    main.post(rendered::countDown);
    require(
        rendered.await(5, java.util.concurrent.TimeUnit.SECONDS)
            && steps.equals(java.util.List.of("missing")),
        "Missing preview waits for user action");

    try {
      require(
          Arrays.equals(original, Files.readAllBytes(restored.toPath())),
          "Restored bytes match the original");
    } finally {
      Files.deleteIfExists(restored.toPath());
    }
  }
}
