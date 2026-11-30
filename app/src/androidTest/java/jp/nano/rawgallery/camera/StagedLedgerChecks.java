package jp.nano.rawgallery.camera;

import android.content.Context;
import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;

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
      return new CameraPhotoPublisher(context, ledger, volume, ignored -> {})
          .publish(source, copy.file, copy.sourceSha256, "RAW", folder, "fixture", () -> false);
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
