package jp.nano.rawgallery.camera;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Stages generated pictures through the real publication journal, without a camera SD. */
public final class StagedLedgerChecks {
  private StagedLedgerChecks() {}

  public static String hash(byte[] bytes) throws Exception {
    var text = new StringBuilder();
    for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes))
      text.append(Character.forDigit(value >> 4 & 15, 16))
          .append(Character.forDigit(value & 15, 16));
    return text.toString();
  }

  public static void publishInterrupted(
      Context context,
      CameraImportLedger ledger,
      String volume,
      String path,
      CameraImportFile file,
      byte[] bytes,
      CameraPhotoPublisher.Boundary stop)
      throws Exception {
    var staged = new CameraImportLedger.StagingTarget(volume, "feed-face");
    File copy = File.createTempFile("fixture-staged-camera", ".jpg", context.getCacheDir());
    try {
      Files.write(copy.toPath(), bytes);
      var publisher =
          new CameraPhotoPublisher(
              context,
              ledger,
              staged,
              boundary -> {
                if (boundary == stop) throw new SimulatedStop();
              });
      try {
        publisher.publish(file, copy, hash(bytes), "JPEG", path, "fixture", () -> false);
        throw new AssertionError("Expected simulated stop at " + stop);
      } catch (SimulatedStop expected) {
        // An Error here models removal of process state without a catch/finally in the publisher.
      }
    } finally {
      Files.deleteIfExists(copy.toPath());
    }
  }

  public static Uri stage(
      Context context,
      CameraImportLedger ledger,
      String volume,
      String path,
      CameraImportFile file,
      byte[] bytes)
      throws Exception {
    return stage(context, ledger, volume, path, file, bytes, "JPEG");
  }

  public static Uri stage(
      Context context,
      CameraImportLedger ledger,
      String volume,
      String path,
      CameraImportFile file,
      byte[] bytes,
      String kind)
      throws Exception {
    File copy = File.createTempFile("fixture-staged-camera", ".jpg", context.getCacheDir());
    try {
      Files.write(copy.toPath(), bytes);
      var staged = new CameraImportLedger.StagingTarget(volume, "feed-face");
      return new CameraPhotoPublisher(context, ledger, staged, boundary -> {})
          .publish(file, copy, hash(bytes), kind, path, "fixture", () -> false);
    } finally {
      Files.deleteIfExists(copy.toPath());
    }
  }

  public static Uri publishOriFixture(
      Context context,
      CameraImportLedger ledger,
      String volume,
      String folder,
      CameraImportFile source,
      byte[] bytes)
      throws Exception {
    try (var copy =
        CameraImportCopy.prepare(
            context.getCacheDir(), source, out -> out.write(bytes), () -> false)) {
      var views = new ArrayList<OriProviderView>();
      var resolver = context.getContentResolver();
      var publisher =
          new CameraPhotoPublisher(
              context,
              ledger,
              volume,
              ignored -> {},
              (uri, fields, args) -> {
                Cursor cursor = resolver.query(uri, fields, args, null);
                snapshotOriProviderView(views, cursor, uri);
                return cursor;
              });
      try {
        return publisher.publish(
            source, copy.file, copy.sourceSha256, "RAW", folder, "fixture", () -> false);
      } catch (IOException failure) {
        if (views.size() >= 2) {
          var after = views.get(views.size() - 1);
          var before = views.get(views.size() - 2);
          failure.addSuppressed(
              new CheckFailure(
                  "Synthetic ORI publication: pendingBefore="
                      + before.pending()
                      + " pendingAfter="
                      + after.pending()
                      + " birthChanged="
                      + (before.birth() != after.birth())
                      + " modifiedChanged="
                      + (before.modified() != after.modified())
                      + " dateChanged="
                      + !Objects.equals(before.date(), after.date())
                      + " ownerChanged="
                      + !Objects.equals(before.owner(), after.owner())
                      + " nameChanged="
                      + !Objects.equals(before.name(), after.name())
                      + " folderChanged="
                      + !Objects.equals(before.folder(), after.folder())
                      + " mimeChanged="
                      + !Objects.equals(before.mime(), after.mime())));
        }
        throw failure;
      }
    }
  }

  private record OriProviderView(
      int pending,
      long birth,
      long modified,
      Long date,
      String owner,
      String name,
      String folder,
      String mime,
      int favorite) {}

  private static void snapshotOriProviderView(List<OriProviderView> views, Cursor cursor, Uri uri) {
    if (cursor == null
        || !OriMediaStore.filesUri(uri.toString())
        || cursor.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN) < 0
        || !cursor.moveToFirst()) return;
    int taken = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_TAKEN);
    int favorite = cursor.getColumnIndex(MediaStore.MediaColumns.IS_FAVORITE);
    views.add(
        new OriProviderView(
            cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING)),
            cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.GENERATION_ADDED)),
            cursor.getLong(
                cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.GENERATION_MODIFIED)),
            cursor.isNull(taken) ? null : cursor.getLong(taken),
            cursor.getString(
                cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)),
            cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)),
            cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)),
            cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)),
            favorite < 0 ? -1 : cursor.getInt(favorite)));
    cursor.moveToPosition(-1);
  }

  public enum ReadyOriRevisionPoint {
    AFTER_READY,
    DURING_HASH,
    CHURN
  }

  public static void reproduceReadyOriRevisionFailure(
      Context context,
      CameraImportLedger ledger,
      String volume,
      String folder,
      CameraImportFile source,
      byte[] bytes,
      ReadyOriRevisionPoint change)
      throws Exception {
    var target = new CameraImportLedger.StagingTarget(volume, "feed-face");
    var journal = new CameraImportLedger.Pending[1];
    var updates = new int[1];
    var publisher =
        new CameraPhotoPublisher(
            context,
            ledger,
            target,
            boundary -> {
              if (boundary != CameraPhotoPublisher.Boundary.FILE_VERIFIED) return;
              journal[0] = ledger.pending().get(0);
              if (change == ReadyOriRevisionPoint.AFTER_READY) {
                advanceSameOriRow(context, journal[0], bytes);
                updates[0]++;
              }
            });
    publisher.setReadCounter(
        count -> {
          if (journal[0] != null
              && change != ReadyOriRevisionPoint.AFTER_READY
              && (updates[0] == 0 || change == ReadyOriRevisionPoint.CHURN)) {
            advanceSameOriRow(context, journal[0], bytes);
            updates[0]++;
          }
        });
    try (var copy =
        CameraImportCopy.prepare(
            context.getCacheDir(), source, out -> out.write(bytes), () -> false)) {
      try {
        publisher.publish(
            source, copy.file, copy.sourceSha256, "RAW", folder, "fixture", () -> false);
        throw new AssertionError("Expected the current READY revision guard to refuse");
      } catch (IOException refusal) {
        String exactReason =
            change == ReadyOriRevisionPoint.AFTER_READY
                ? "Staged publication revision changed"
                : "Publication target changed during verification";
        require(
            exactReason.equals(refusal.getMessage()) && updates[0] == 1,
            "Deterministic " + change + " reached " + refusal.getMessage());
      }
    }
    require(
        ledger.pending().size() == 1
            && ledger.pending().get(0).ready
            && ledger.receiptCount() == 0
            && ledger.stagedCounts().pending() == 0,
        "Unpublished READY proof is durable and no receipt or outbox is committed");
    try {
      CameraPhotoPublisher.recoverStaged(context, ledger, () -> false);
      throw new AssertionError("Current recovery must expose the same READY pin mismatch");
    } catch (IOException refusal) {
      require(
          "Staged publication revision changed".equals(refusal.getMessage()),
          "Stable recovery reason: " + refusal.getMessage());
    }
    android.util.Log.i(
        "LoupeStagedSafChecks",
        "deterministicOriReadyRefusal="
            + change
            + " exactBytesSame=true unchangedShape=true advancedGeneration=true");
  }

  private static void advanceSameOriRow(
      Context context, CameraImportLedger.Pending row, byte[] expected) {
    try {
      Uri uri = Uri.parse(row.uri);
      var resolver = context.getContentResolver();
      String epoch = MediaStore.getVersion(context, row.volume);
      OriProviderView before = readyOriRow(context, uri);
      require(
          before.pending() == 1
              && row.pendingName.equals(before.name())
              && row.relativeFolder.equals(before.folder())
              && context.getPackageName().equals(before.owner())
              && OriMediaStore.PENDING_MIME.equals(before.mime()),
          "Exact owned pending ORI before update");
      var values = new ContentValues();
      require(before.favorite() == 0 || before.favorite() == 1, "Known test favorite state");
      values.put(MediaStore.MediaColumns.IS_FAVORITE, 1 - before.favorite());
      var update = new Bundle();
      update.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
      update.putString(
          android.content.ContentResolver.QUERY_ARG_SQL_SELECTION,
          MediaStore.MediaColumns.IS_PENDING
              + "=1 AND "
              + MediaStore.MediaColumns.OWNER_PACKAGE_NAME
              + "=? AND "
              + MediaStore.MediaColumns.GENERATION_MODIFIED
              + "=?");
      update.putStringArray(
          android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
          new String[] {context.getPackageName(), Long.toString(before.modified())});
      int changed = resolver.update(uri, values, update);
      OriProviderView after = readyOriRow(context, uri);
      require(
          changed == 1,
          "Owned pending favorite update count="
              + changed
              + " currentPending="
              + after.pending()
              + " ownerMatches="
              + context.getPackageName().equals(after.owner())
              + " previousGenerationStillCurrent="
              + (before.modified() == after.modified())
              + " expectedNameStillCurrent="
              + row.pendingName.equals(after.name())
              + " favoriteChanged="
              + (before.favorite() != after.favorite()));
      require(
          after.modified() > before.modified()
              && after.favorite() == 1 - before.favorite()
              && before.equals(
                  new OriProviderView(
                      after.pending(),
                      after.birth(),
                      before.modified(),
                      after.date(),
                      after.owner(),
                      after.name(),
                      after.folder(),
                      after.mime(),
                      before.favorite()))
              && epoch.equals(MediaStore.getVersion(context, row.volume)),
          "Favorite update advanced modification; same pending shape, date, birth and epoch");
      android.util.Log.i(
          "LoupeStagedSafChecks",
          "syntheticFavoriteUpdateCount="
              + changed
              + " generationDelta="
              + (after.modified() - before.modified()));
      try (var original = resolver.openInputStream(MediaStore.setRequireOriginal(uri))) {
        require(
            original != null && java.util.Arrays.equals(expected, original.readAllBytes()),
            "Same MEDIA row retains the exact fixture bytes");
      }
    } catch (IOException e) {
      throw new AssertionError("Could not advance synthetic revision", e);
    }
  }

  private static OriProviderView readyOriRow(Context context, Uri uri) throws IOException {
    String[] fields = {
      MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.GENERATION_ADDED,
      MediaStore.MediaColumns.GENERATION_MODIFIED, MediaStore.MediaColumns.DATE_TAKEN,
      MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.DISPLAY_NAME,
      MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.MIME_TYPE,
      MediaStore.MediaColumns.IS_FAVORITE
    };
    var args = new Bundle();
    args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
    try (var row = context.getContentResolver().query(uri, fields, args, null)) {
      require(CameraPhotoPublisher.moveToOnlyMediaRow(row), "Exact synthesized ORI row exists");
      var views = new ArrayList<OriProviderView>();
      snapshotOriProviderView(views, row, uri);
      return views.get(0);
    }
  }

  public static void rejectAlteredOri(
      Context context,
      CameraImportLedger ledger,
      String volume,
      String folder,
      CameraImportFile file,
      byte[] bytes)
      throws Exception {
    byte[] mutated = bytes.clone();
    mutated[mutated.length - 1] ^= 1;
    byte[] truncated = java.util.Arrays.copyOf(bytes, bytes.length - 1);
    File copy = File.createTempFile("fixture-staged-camera", ".part", context.getCacheDir());
    try {
      var target = new CameraImportLedger.StagingTarget(volume, "feed-face");
      var publisher =
          new CameraPhotoPublisher(
              context,
              ledger,
              target,
              boundary -> {
                throw new AssertionError("Altered ORI reached " + boundary);
              });
      for (byte[] wrong : java.util.List.of(mutated, truncated)) {
        Files.write(copy.toPath(), wrong);
        try {
          publisher.publish(file, copy, hash(bytes), "RAW", folder, "fixture", () -> false);
          throw new AssertionError("Altered ORI must not publish");
        } catch (IOException expected) {
          require(
              ledger.pending().isEmpty()
                  && ledger.receiptCount() == 0
                  && ledger.stagedCounts().pending() == 0,
              "Altered ORI leaves no journal, receipt or outbox");
        }
      }
    } finally {
      Files.deleteIfExists(copy.toPath());
    }
  }

  public static Uri importOri(
      Context context,
      CameraImportLedger ledger,
      String volume,
      String folder,
      CameraImportFile file,
      byte[] bytes)
      throws IOException {
    var result = importOriResult(context, ledger, volume, folder, file, bytes);
    require(result.imported && result.contentChecked, "Verified ORI staged intake");
    return result.uri;
  }

  public static CameraPhotoImporter.Result importOriResult(
      Context context,
      CameraImportLedger ledger,
      String volume,
      String folder,
      CameraImportFile file,
      byte[] bytes)
      throws IOException {
    var target = new CameraImportLedger.StagingTarget(volume, "feed-face");
    return new CameraPhotoImporter(context, ledger, target)
        .importPhoto(file, out -> out.write(bytes), folder, false, true, () -> false);
  }

  public static void defersOffline(
      Context context,
      CameraImportLedger ledger,
      String volume,
      String folder,
      CameraImportFile prior,
      byte[] priorBytes,
      CameraImportFile incoming,
      byte[] incomingBytes)
      throws Exception {
    String priorHash = hash(priorBytes);
    String offlineUri = "content://media/dead-beef/images/media/456";
    ledger.adopt(
        prior, priorHash, priorHash, priorBytes.length, offlineUri, "JPEG", "fixture", null);
    var importer =
        new CameraPhotoImporter(
            context, ledger, new CameraImportLedger.StagingTarget(volume, "feed-face"));
    var deferred =
        importer.importPhoto(
            prior,
            out -> {
              throw new AssertionError("Offline stable receipt reread");
            },
            folder,
            true,
            false,
            () -> false);
    require(
        deferred.savedOffline && !deferred.imported && !deferred.contentChecked,
        "Stable offline receipt was deferred without claiming verification");
    var checked =
        importer.importPhoto(prior, out -> out.write(priorBytes), folder, true, true, () -> false);
    require(
        checked.savedOffline && !checked.imported && !checked.contentChecked,
        "Strict mode cannot confirm the offline prior destination");
    var added =
        importer.importPhoto(
            incoming, out -> out.write(incomingBytes), folder, false, true, () -> false);
    require(
        added.imported
            && ledger.stagedCounts().pending() == 1
            && ledger.receiptCount() == 2
            && ledger.known(prior).uri.equals(offlineUri),
        "Only the new photo queues a transfer");
    var duplicate =
        importer.importPhoto(
            incoming, out -> out.write(incomingBytes), folder, false, true, () -> false);
    require(
        !duplicate.imported && duplicate.contentChecked && ledger.stagedCounts().pending() == 1,
        "Verified deduplication must not enqueue another move");
  }

  public static void rejectsCapacity(
      Context context, CameraImportLedger ledger, String volume, CameraImportFile file)
      throws IOException {
    var importer =
        new CameraPhotoImporter(
            context,
            ledger,
            new CameraImportLedger.StagingTarget(volume, "feed-face"),
            needed -> {
              require(needed == file.bytes * 2, "Intake reserves temporary and durable bytes");
              jp.nano.rawgallery.PhotoStorage.requireSpace(
                  context, jp.nano.rawgallery.PhotoStorage.PRIMARY, Long.MAX_VALUE);
            });
    try {
      new CameraDifferentialService()
          .retry(
              importer,
              file,
              out -> {
                throw new AssertionError("Insufficient storage read SD");
              },
              false,
              true,
              () -> false,
              false,
              null,
              CameraPhotoPublisher.NO_COMMIT_CHECK);
      throw new AssertionError("An original larger than internal capacity started");
    } catch (jp.nano.rawgallery.PhotoStorage.Unavailable capacity) {
      require(
          ledger.stagedCounts().pending() == 0 && ledger.receiptCount() == 0,
          "Capacity rejection must leave the request retryable without a receipt");
    }
  }

  public static void preservesStorageRetry(
      Context context, CameraImportLedger ledger, CameraImportFile file, byte[] bytes, Uri saved)
      throws Exception {
    String hash = hash(bytes);
    ledger.adopt(file, hash, hash, bytes.length, saved.toString(), "JPEG", "fixture");
    var importer =
        new CameraPhotoImporter(context, ledger, jp.nano.rawgallery.PhotoStorage.PRIMARY);
    var attempts = new java.util.concurrent.atomic.AtomicInteger();
    var output =
        new CameraDifferentialService()
            .retry(
                importer,
                file,
                out -> {
                  if (attempts.getAndIncrement() == 0)
                    jp.nano.rawgallery.PhotoStorage.requireWritable(context, "dead-beef");
                  out.write(bytes);
                },
                false,
                true,
                () -> false,
                false,
                null,
                CameraPhotoPublisher.NO_COMMIT_CHECK);
    require(
        !output.imported
            && output.contentChecked
            && output.uri.equals(saved)
            && attempts.get() == 2
            && ledger.receiptCount() == 1
            && ledger.stagedCounts().pending() == 0,
        "Non-staged route retains storage retries");
  }

  public static void requiresPositiveOfflineInventory() {
    var main = new SdUsbReprobe.VisibleVolume(null, "mounted", true, true, false);
    var checking = new SdUsbReprobe.VisibleVolume("dead-beef", "checking", false, false, true);
    var mounted = new SdUsbReprobe.VisibleVolume("dead-beef", "mounted", false, false, true);
    var primaryOnly = java.util.Set.of(jp.nano.rawgallery.PhotoStorage.PRIMARY);
    String uri = "content://media/dead-beef/images/media/456";
    require(
        CameraPhotoImporter.receiptStorage(java.util.List.of(main), primaryOnly).apply(uri)
            == CameraPhotoImporter.ReceiptStorage.ABSENT,
        "Only complete inventory can prove absence");
    require(
        CameraPhotoImporter.receiptStorage(java.util.List.of(main, checking), primaryOnly)
                .apply(uri)
            == CameraPhotoImporter.ReceiptStorage.VERIFY,
        "Checking volume is present but unverifiable");
    require(
        CameraPhotoImporter.receiptStorage(java.util.List.of(), primaryOnly).apply(uri)
            == CameraPhotoImporter.ReceiptStorage.VERIFY,
        "No primary StorageVolume means incomplete inventory");
    require(
        CameraPhotoImporter.receiptStorage(java.util.List.of(main), java.util.Set.of()).apply(uri)
            == CameraPhotoImporter.ReceiptStorage.VERIFY,
        "Missing MediaStore primary means incomplete inventory");
    require(
        CameraPhotoImporter.receiptStorage(java.util.List.of(main, mounted), primaryOnly).apply(uri)
            == CameraPhotoImporter.ReceiptStorage.VERIFY,
        "Visible volume is not yet indexed");
  }

  public static void requiresIntegrity(
      Context context,
      CameraImportLedger ledger,
      String volume,
      String folder,
      CameraImportFile prior,
      byte[] expected,
      Uri corruptUri)
      throws Exception {
    String hash = hash(expected);
    ledger.adopt(
        prior, hash, hash, expected.length, corruptUri.toString(), "JPEG", "fixture", null);
    var importer =
        new CameraPhotoImporter(
            context, ledger, new CameraImportLedger.StagingTarget(volume, "feed-face"));
    try {
      importer.importPhoto(prior, out -> out.write(expected), folder, true, false, () -> false);
      throw new AssertionError("Mounted corruption was treated as an offline skip");
    } catch (IOException refused) {
      require(
          ledger.stagedCounts().pending() == 0
              && ledger.known(prior).uri.equals(corruptUri.toString()),
          "Content mismatch must retain the original receipt and fail");
    }
  }

  public static final class CheckFailure extends AssertionError {
    CheckFailure(String message) {
      super(message);
    }
  }

  public static void require(boolean value, String message) {
    if (!value) throw new CheckFailure(message);
  }

  private static final class SimulatedStop extends Error {}
}
