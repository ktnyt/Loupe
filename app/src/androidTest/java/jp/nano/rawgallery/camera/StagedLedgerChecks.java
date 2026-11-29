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
    File copy = File.createTempFile("fixture-staged-camera", ".jpg", context.getCacheDir());
    try {
      Files.write(copy.toPath(), bytes);
      var staged = new CameraImportLedger.StagingTarget(volume, "feed-face");
      return new CameraPhotoPublisher(context, ledger, staged, boundary -> {})
          .publish(file, copy, hash(bytes), "JPEG", path, "fixture", () -> false);
    } finally {
      Files.deleteIfExists(copy.toPath());
    }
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
      Context context,
      CameraImportLedger ledger,
      String volume,
      String folder,
      CameraImportFile file)
      throws IOException {
    var importer =
        new CameraPhotoImporter(
            context, ledger, new CameraImportLedger.StagingTarget(volume, "feed-face"));
    try {
      importer.importPhoto(
          file,
          out -> {
            throw new AssertionError("Insufficient storage read SD");
          },
          folder,
          false,
          true,
          () -> false);
      throw new AssertionError("An original larger than internal capacity started");
    } catch (jp.nano.rawgallery.PhotoStorage.Unavailable capacity) {
      require(
          ledger.stagedCounts().pending() == 0 && ledger.receiptCount() == 0,
          "Capacity rejection must leave the request retryable without a receipt");
    }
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

  public static void require(boolean value, String message) {
    if (!value) throw new AssertionError(message);
  }

  private static final class SimulatedStop extends Error {}
}
