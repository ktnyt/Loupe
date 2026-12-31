package jp.nano.rawgallery.camera;

import static android.provider.MediaStore.MediaColumns.*;

import android.app.Instrumentation;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import jp.nano.rawgallery.MediaStoreRow;
import jp.nano.rawgallery.PhotoStorage;

public final class SdVideoImporterChecks {
  public static String run(Instrumentation instrumentation) throws Exception {
    Context context = instrumentation.getTargetContext();
    String folder = SdVideoImporter.FOLDER + "fixture-" + UUID.randomUUID() + "/";
    File source = File.createTempFile("sd-video-fixture", ".mp4", context.getCacheDir());
    String db = "video-history-" + UUID.randomUUID();
    try (var ledger = new CameraImportLedger(context, db)) {
      byte[] first;
      try (var stream = instrumentation.getContext().getAssets().open("video-synthetic.mp4")) {
        first = stream.readAllBytes();
      }
      byte[] second = first.clone();
      second[second.length - 1] ^= 1;
      Files.write(source.toPath(), first);
      CameraDocumentSource.Entry entry = entry(source, first.length);
      require(
          save(ledger, context, entry, folder, CameraCommitCheck.NONE), "First video was skipped");
      String digest = CameraImportCopy.sha256(source, () -> false);
      require(
          ledger.contentCount() == 1
              && ledger.receiptCount() == 1
              && ledger.find(digest, first.length) != null,
          "Missing video digest");
      require(
          CameraPhotoImporter.receiptStorage(List.of(), java.util.Set.of(PhotoStorage.PRIMARY))
                  .apply(ledger.find(digest, first.length).uri)
              == CameraPhotoImporter.ReceiptStorage.HISTORY,
          "Mixed photo/video import ignored video receipt");
      var renamed =
          new CameraDocumentSource.Entry(
              entry.uri,
              new CameraImportFile(
                  entry.file.sourceId, "DCIM/100TEST/OTHER.MOV", first.length, "1", 0));
      var updated =
          new CameraDocumentSource.Entry(
              entry.uri,
              new CameraImportFile(
                  entry.file.sourceId, "DCIM/100TEST/CLIP.MP4", first.length, "2", 0));
      var metrics = new CameraImportMetrics(context, "sd-video-test");
      var candidates =
          CameraDifferentialService.classifySd(
              List.of(entry, renamed, updated),
              true,
              () -> false,
              metrics,
              ledger::sourceSnapshot,
              () -> {},
              () -> {});
      require(
          candidates.equals(List.of(renamed, updated)) && metrics.known == 1,
          "History must match only the unchanged video");
      require(
          CameraDifferentialService.classifySd(
                      List.of(entry),
                      false,
                      () -> false,
                      metrics,
                      ledger::sourceSnapshot,
                      () -> {},
                      () -> {})
                  .size()
              == 1,
          "Explicit verification skipped video");
      ledger.forgetMissing(digest);
      ledger.adopt(
          entry.file,
          digest,
          digest,
          first.length,
          "content://media/1234-abcd/video/media/123",
          "VIDEO",
          "video:" + digest);
      var offline =
          SdVideoImporter.importVideo(
              context,
              renamed,
              PhotoStorage.PRIMARY,
              () -> false,
              CameraCommitCheck.NONE,
              folder,
              metrics,
              ledger);
      require(
          offline.savedOffline && !offline.imported && ledger.receiptCount() == 1,
          "Disconnected previous destination must defer only that video");
      ledger.forgetMissing(digest); // Simulate a legacy installation with a published video only.
      var resolver = context.getContentResolver();
      String token = "Loupe-sd-video-" + UUID.randomUUID() + ".MOV";
      var values = new android.content.ContentValues();
      values.put(DISPLAY_NAME, token);
      values.put(MIME_TYPE, "video/quicktime");
      values.put(RELATIVE_PATH, folder);
      values.put(IS_PENDING, 1);
      var orphan =
          resolver.insert(MediaStore.Video.Media.getContentUri(PhotoStorage.PRIMARY), values);
      require(orphan != null, "Allocate interrupted MOV");
      var journal = context.getSharedPreferences("sd-video-pending", Context.MODE_PRIVATE);
      String key =
          PhotoStorage.PRIMARY
              + "/"
              + MediaStore.getVersion(context, PhotoStorage.PRIMARY)
              + "/"
              + folder;
      require(journal.edit().putString(key, token).commit(), "Record interrupted allocation");
      require(
          !save(ledger, context, entry, folder, CameraCommitCheck.NONE),
          "Retry stored a second copy");
      require(
          !journal.contains(key) && rows(context, folder, MediaStore.MATCH_ONLY).isEmpty(),
          "Recover interrupted MOV before duplicate check");

      require(ledger.receiptCount() == 1, "Existing video not adopted");
      require(
          !save(ledger, context, renamed, folder + "other/", CameraCommitCheck.NONE),
          "Duplicate after destination change");
      require(ledger.contentCount() == 1 && ledger.receiptCount() == 2, "Renamed video not linked");
      Files.write(source.toPath(), second);
      require(
          save(ledger, context, entry, folder, CameraCommitCheck.NONE),
          "Different same-name video was skipped");
      require(
          !save(ledger, context, entry, folder, CameraCommitCheck.NONE),
          "Renamed video was duplicated");
      List<Uri> copies = rows(context, folder, MediaStore.MATCH_EXCLUDE);
      require(copies.size() == 2, "Both same-name videos must remain visible");
      require(
          readBack(context, copies, first) && readBack(context, copies, second),
          "Saved bytes differ");

      require(
          ledger.contentCount() == 2 && ledger.receiptCount() == 2,
          "Replacement lost original or created extra receipts");
      // A source or target change after the copy must leave both existing videos intact.
      Files.write(source.toPath(), new byte[first.length + 1]);
      CameraDocumentSource.Entry changed = entry(source, first.length + 1);
      IOException swapped = new IOException("fixture card swap");
      AtomicInteger validations = new AtomicInteger();
      try {
        save(
            ledger,
            context,
            changed,
            folder,
            () -> {
              require(
                  Files.size(source.toPath()) == changed.file.bytes, "Source fixture was modified");
              if (validations.incrementAndGet() == 3) throw swapped;
            });
        throw new AssertionError("Published after card swap");
      } catch (IOException rejected) {
        require(rejected == swapped, "Card change must fail at the final validation");
      }
      require(
          rows(context, folder, MediaStore.MATCH_INCLUDE).size() == 2, "Failed copy left a row");

      require(
          ledger.contentCount() == 2 && ledger.receiptCount() == 2,
          "Interrupted copy left history");
      // Larger than the photo transport limit. Stop partway through the sparse source.
      long largeBytes = CameraImportFile.MAX_BYTES + 1;
      try (var large = new RandomAccessFile(source, "rw")) {
        large.setLength(largeBytes);
      }
      AtomicInteger checks = new AtomicInteger();
      try {
        SdVideoImporter.importVideo(
            context,
            entry(source, largeBytes),
            PhotoStorage.PRIMARY,
            () -> checks.incrementAndGet() == 15,
            CameraCommitCheck.NONE,
            folder,
            new CameraImportMetrics(context, "sd-video-test"),
            ledger);
        throw new AssertionError("Stopped video was published");
      } catch (InterruptedIOException expected) {
        require(
            rows(context, folder, MediaStore.MATCH_INCLUDE).size() == 2, "Stopped copy left a row");
      }

      Files.write(source.toPath(), new byte[first.length + 1]);
      require(
          save(ledger, context, changed, folder, CameraCommitCheck.NONE),
          "Retry after interruption failed");
      require(Files.size(source.toPath()) == changed.file.bytes, "SD source fixture was altered");
      require(rows(context, folder, MediaStore.MATCH_INCLUDE).size() == 3, "Unexpected final rows");
      require(rows(context, folder, MediaStore.MATCH_ONLY).isEmpty(), "Unpublished videos remain");
      return "PASS SD video import";
    } finally {
      try {
        for (Uri uri : rows(context, folder, MediaStore.MATCH_INCLUDE)) {
          context.getContentResolver().delete(uri, null, null);
        }
      } finally {
        context.deleteDatabase(db);
        Files.deleteIfExists(source.toPath());
      }
    }
  }

  private static boolean save(
      CameraImportLedger ledger,
      Context context,
      CameraDocumentSource.Entry entry,
      String folder,
      CameraCommitCheck check)
      throws IOException {
    return SdVideoImporter.importVideo(
            context,
            entry,
            PhotoStorage.PRIMARY,
            () -> false,
            check,
            folder,
            new CameraImportMetrics(context, "sd-video-test"),
            ledger)
        .imported;
  }

  private static CameraDocumentSource.Entry entry(File source, long bytes) {
    return new CameraDocumentSource.Entry(
        Uri.fromFile(source),
        new CameraImportFile(
            "original-byte-v1:sd-saf:" + "a".repeat(64), "DCIM/100TEST/CLIP.MP4", bytes, "1", 0));
  }

  private static boolean readBack(Context context, List<Uri> copies, byte[] expected)
      throws IOException {
    for (Uri uri : copies) {
      try (var input =
          context.getContentResolver().openInputStream(MediaStore.setRequireOriginal(uri))) {
        if (input != null && Arrays.equals(input.readAllBytes(), expected)) return true;
      }
    }
    return false;
  }

  private static List<Uri> rows(Context context, String folder, int pending) throws IOException {
    Uri collection = MediaStore.Video.Media.getContentUri(PhotoStorage.PRIMARY);
    Bundle args = new Bundle();
    args.putString(
        ContentResolver.QUERY_ARG_SQL_SELECTION,
        OWNER_PACKAGE_NAME + "=? AND " + RELATIVE_PATH + "=?");
    args.putStringArray(
        ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
        new String[] {context.getPackageName(), folder});
    args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, pending);
    List<Uri> output = new ArrayList<>();
    try (var cursor =
        context.getContentResolver().query(collection, new String[] {_ID}, args, null)) {
      MediaStoreRow.requireComplete(cursor);
      while (cursor.moveToNext())
        output.add(ContentUris.withAppendedId(collection, cursor.getLong(0)));
      MediaStoreRow.requireComplete(cursor);
    }
    return output;
  }

  private static void require(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }
}
