package jp.nano.rawgallery;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.net.Uri;
import android.os.SystemClock;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

/** Compares the automatic backup path for verified JPEGs without accessing e2. */
final class E2PreviewGrowthChecks {
  static String run(Context context) throws Exception {
    if (E2SyncJob.enabled(context) || !E2Settings.configuredBucket(context).isEmpty())
      throw new AssertionError("Requires the isolated AVD with backup unconfigured");
    File directory = new File(context.getFilesDir(), "e2-previews");
    File jpeg = File.createTempFile("e2-preview-growth-", ".jpg", context.getCacheDir());
    List<File> generated = new ArrayList<>();
    List<String> keys = new ArrayList<>();
    try (E2Photos photos = new E2Photos(context)) {
      writeJpeg(jpeg);
      byte[] original = Files.readAllBytes(jpeg.toPath());
      PhotoRepository.Photo photo =
          new PhotoRepository.Photo(Uri.fromFile(jpeg), jpeg.getName(), "", original.length, 1, 1);
      if (!directory.isDirectory() && !directory.mkdirs())
        throw new AssertionError("Couldn't create the fixture preview directory");

      String retainedKey =
          E2Archive.sha256(jpeg.getName().getBytes(java.nio.charset.StandardCharsets.UTF_8))
              .substring(0, 32);
      keys.add(retainedKey);
      File retained = new File(directory, retainedKey + "-thumb.webp");
      generated.add(retained);
      PhotoRepository.Preview thumb =
          CompactPreview.save(
              new PhotoRepository.Preview(jpeg, "Synthetic", 1600, 960, 1), retained, 256);
      JSONObject receipt =
          ArchiveStore.base(photo)
              .put("key", retainedKey)
              .put("thumbWidth", thumb.width)
              .put("thumbHeight", thumb.height);
      photos.settings.records.put(receipt, E2Cleanup.RELEASED);
      byte[] protectedBytes = Files.readAllBytes(retained.toPath());
      String releasingKey = PhotoKeyDigest.sha256(jpeg.getName() + ":releasing").substring(0, 32);
      keys.add(releasingKey);
      File releasing = new File(directory, releasingKey + "-thumb.webp");
      generated.add(releasing);
      Files.copy(retained.toPath(), releasing.toPath());
      JSONObject releasingReceipt = new JSONObject(receipt.toString()).put("key", releasingKey);
      photos.settings.records.put(releasingReceipt, E2Cleanup.RELEASING);

      List<E2AutoSync.Candidate> candidates = new ArrayList<>();
      List<String> destinations = new ArrayList<>();
      for (String bucket : List.of("preview-growth-a", "preview-growth-b")) {
        if (E2Cleanup.enabled(context, bucket)) throw new AssertionError("Cleanup must be off");
        for (long generation : new long[] {1, 2}) {
          var candidate =
              new E2AutoSync.Candidate(photo, "external_primary", "fixture", generation);
          String key = E2AutoSync.key(candidate, bucket, Long.toString(generation));
          keys.add(key);
          photos.settings.records.put(new JSONObject().put("key", key), "verified");
          generated.add(new File(directory, key + ".webp"));
          generated.add(new File(directory, key + "-thumb.webp"));
          candidates.add(candidate);
          destinations.add(bucket);
        }
      }

      E2LargeOriginalChecks.checkStagingSpace(photos);
      E2LargeOriginalChecks.verifyDiskReserve(context.getCacheDir());
      BooleanSupplier running = () -> false;
      long started = SystemClock.elapsedRealtime();
      for (int i = 0; i < candidates.size(); i++) {
        E2AutoSync.saveIfNeeded(
            photos, candidates.get(i), destinations.get(i), null, running, null);
      }
      long elapsed = SystemClock.elapsedRealtime() - started;
      int files = 0;
      long bytes = 0;
      for (File file : generated.subList(2, generated.size())) {
        if (file.isFile()) {
          files++;
          bytes += file.length();
        }
      }
      if (files != 0)
        throw new AssertionError("Unexpected preview growth: files=" + files + " bytes=" + bytes);
      for (JSONObject retainedReceipt : List.of(receipt, releasingReceipt)) {
        Bitmap decoded =
            PhotoRepository.bitmap(
                E2Cleanup.preview(context, E2Cleanup.galleryPhoto(retainedReceipt).uri), 256);
        decoded.recycle();
      }
      if (!Arrays.equals(protectedBytes, Files.readAllBytes(retained.toPath()))
          || !Arrays.equals(protectedBytes, Files.readAllBytes(releasing.toPath()))
          || !Arrays.equals(original, Files.readAllBytes(jpeg.toPath())))
        throw new AssertionError("An original or retained thumbnail changed");
      return "PASS e2 preview growth: reserve=ok jpeg_bytes="
          + original.length
          + " verified_revisions=4 new_files="
          + files
          + " new_bytes="
          + bytes
          + " elapsed_ms="
          + elapsed
          + " released_thumb_readback=ok releasing_thumb_readback=ok\n";
    } finally {
      for (File file : generated) Files.deleteIfExists(file.toPath());
      Files.deleteIfExists(jpeg.toPath());
      try (ArchiveStore records = E2Settings.openRecords(context)) {
        for (String key : keys)
          records.getWritableDatabase().delete("photos", "key=?", new String[] {key});
      }
    }
  }

  private static void writeJpeg(File jpeg) throws Exception {
    Bitmap bitmap = Bitmap.createBitmap(1600, 960, Bitmap.Config.ARGB_8888);
    try {
      Canvas canvas = new Canvas(bitmap);
      Paint paint = new Paint();
      for (int y = 0; y < 960; y += 40) {
        for (int x = 0; x < 1600; x += 40) {
          paint.setColor(0xff000000 | ((x * 131 + y * 977) & 0xffffff));
          canvas.drawRect(x, y, x + 40, y + 40, paint);
        }
      }
      try (FileOutputStream out = new FileOutputStream(jpeg)) {
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out))
          throw new AssertionError("Couldn't encode synthetic JPEG");
      }
    } finally {
      bitmap.recycle();
    }
  }
}
