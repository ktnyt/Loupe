package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.system.Os;
import android.system.OsConstants;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;
import jp.nano.rawgallery.camera.Camera;
import jp.nano.rawgallery.camera.CameraImportCopy;
import jp.nano.rawgallery.camera.CameraImportFile;
import jp.nano.rawgallery.camera.CameraImportHistoryPlan;
import jp.nano.rawgallery.camera.CameraImportLedger;
import jp.nano.rawgallery.camera.CameraImportLegacy;
import jp.nano.rawgallery.camera.CameraPhotoImporter;
import jp.nano.rawgallery.camera.CameraPhotoPublisher;
import jp.nano.rawgallery.camera.ExifOffsetFix;
import jp.nano.rawgallery.camera.HistoryDb;
import jp.nano.rawgallery.camera.ImportedKey;
import jp.nano.rawgallery.camera.MediaSaver;
import jp.nano.rawgallery.camera.MediaTypes;
import jp.nano.rawgallery.camera.MtpImporter;
import jp.nano.rawgallery.camera.OriMediaStore;

/** Synthetic-only checks for cross-route identity and publication recovery. */
final class CameraImportLedgerChecks {
  private static final String[] MEDIA_FIELDS = {
    MediaStore.MediaColumns._ID,
    MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
    MediaStore.MediaColumns.RELATIVE_PATH
  };

  private CameraImportLedgerChecks() {}

  static String run(Instrumentation instrumentation) throws Exception {
    Context context = instrumentation.getTargetContext();
    LedgerFixture fixture = new LedgerFixture(context);
    runFixture(
        fixture,
        () -> {
          crossRouteAndAssociation(context, fixture.runId, fixture.crossRoute, fixture.folders);
          oriOriginals(context, fixture.runId, fixture.crossRoute, fixture.folders);
          rejectsNormalizedOriMatch(context, fixture.runId, fixture.crossRoute, fixture.folders);
          String mtpHistory = "camera-mtp-history-check-" + fixture.runId + ".db";
          fixture.databases.add(new OwnedDatabase(mtpHistory, DatabaseRole.CROSS_ROUTE, null));
          mtpOriReads(context, fixture.runId, fixture.crossRoute, mtpHistory, fixture.folders);
          emptyLegacyLookupDoesNotReadSource(context, fixture.runId);
          fixture.phase = Phase.SAVED_DESTINATION;
          savedDestinationRegressions(
              context, fixture.runId, fixture.savedDestination, fixture.folders);
          fixture.phase = Phase.RECOVERY;
          for (CameraPhotoPublisher.Boundary boundary : CameraPhotoPublisher.Boundary.values()) {
            fixture.boundary = boundary;
            recoverBoundary(context, fixture.runId, boundary, fixture.folders, fixture.databases);
          }
        });
    return "PASS camera ledger: cross-route receipts, strict content identity, JPEG/RAW association, "
        + "ORI originals and normalized cross-format conflict, MTP history collision and bounded partial reads, missing/corrupt saved-copy recovery, bounded JPEG recheck with churn, corruption and cancellation, and recovery at every publication boundary";
  }

  private enum Phase {
    CROSS_ROUTE,
    SAVED_DESTINATION,
    RECOVERY,
    COMPLETE
  }

  private enum DatabaseRole {
    CROSS_ROUTE,
    SAVED_DESTINATION,
    RECOVERY
  }

  private enum Presence {
    PRESENT,
    ABSENT,
    UNKNOWN
  }

  private enum Deletion {
    RETURNED_FALSE,
    THREW,
    ABSENCE_UNCONFIRMED
  }

  private record OwnedDatabase(
      String name, DatabaseRole role, CameraPhotoPublisher.Boundary boundary) {}

  private record DatabaseFiles(Presence db, Presence wal, Presence shm, Presence journal) {
    private static DatabaseFiles observe(Context context, String name) {
      final Path path;
      try {
        path = context.getDatabasePath(name).toPath();
      } catch (RuntimeException unavailable) {
        return new DatabaseFiles(
            Presence.UNKNOWN, Presence.UNKNOWN, Presence.UNKNOWN, Presence.UNKNOWN);
      }
      return new DatabaseFiles(
          presence(path),
          presence(sidecar(path, "-wal")),
          presence(sidecar(path, "-shm")),
          presence(sidecar(path, "-journal")));
    }

    private boolean allAbsent() {
      return db == Presence.ABSENT
          && wal == Presence.ABSENT
          && shm == Presence.ABSENT
          && journal == Presence.ABSENT;
    }

    private static Path sidecar(Path db, String suffix) {
      return db.resolveSibling(db.getFileName() + suffix);
    }

    private static Presence presence(Path path) {
      try {
        Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return Presence.PRESENT;
      } catch (NoSuchFileException absent) {
        return Presence.ABSENT;
      } catch (IOException | RuntimeException unavailable) {
        return Presence.UNKNOWN;
      }
    }
  }

  /**
   * Only fixed stage/role labels and file-presence values are eligible for the CI failure report.
   */
  static final class FixtureDiagnostic extends IOException {
    private static final long serialVersionUID = 1L;
    final String detail;

    private FixtureDiagnostic(String detail, Throwable cause) {
      super(null, cause);
      this.detail = detail;
    }
  }

  private static String boundaryDetail(CameraPhotoPublisher.Boundary boundary) {
    return boundary == null ? "" : " boundary=" + boundary.name();
  }

  private static FixtureDiagnostic databaseFailure(
      OwnedDatabase database,
      DatabaseFiles before,
      DatabaseFiles after,
      Deletion deletion,
      boolean proofRemainder,
      Throwable cause) {
    return new FixtureDiagnostic(
        (proofRemainder ? "cleanup=proof-remainder role=" : "cleanup=db role=")
            + database.role().name()
            + boundaryDetail(database.boundary())
            + " delete="
            + deletion.name()
            + " before="
            + before
            + " after="
            + after,
        cause);
  }

  private static FixtureDiagnostic recordCleanup(
      FixtureDiagnostic first, FixtureDiagnostic failure) {
    if (first == null) return failure;
    first.addSuppressed(failure);
    return first;
  }

  private static final class LedgerFixture implements AutoCloseable {
    final Context context;
    final String runId = UUID.randomUUID().toString();
    final String crossRoute = "camera-ledger-check-" + runId + ".db";
    final String savedDestination = "camera-ledger-destination-check-" + runId + ".db";
    final Set<String> folders = new HashSet<>();
    final List<OwnedDatabase> databases = new ArrayList<>();
    Phase phase = Phase.CROSS_ROUTE;
    CameraPhotoPublisher.Boundary boundary;

    LedgerFixture(Context context) {
      this.context = context;
      databases.add(new OwnedDatabase(crossRoute, DatabaseRole.CROSS_ROUTE, null));
      databases.add(new OwnedDatabase(savedDestination, DatabaseRole.SAVED_DESTINATION, null));
    }

    @Override
    public void close() throws FixtureDiagnostic {
      FixtureDiagnostic first = null;
      for (String folder : folders) {
        try {
          cleanOwnedMedia(context, folder);
        } catch (FixtureDiagnostic failure) {
          first = recordCleanup(first, failure);
        } catch (Exception | Error failure) {
          first = recordCleanup(first, new FixtureDiagnostic("cleanup=media-folder", failure));
        }
      }
      cleanDatabases(context, false, first);
    }

    AutoCloseable proofCleanup(Context realContext) {
      return () -> cleanDatabases(realContext, true, null);
    }

    private void cleanDatabases(Context owner, boolean proofRemainder, FixtureDiagnostic first)
        throws FixtureDiagnostic {
      for (OwnedDatabase database : databases) {
        DatabaseFiles before = DatabaseFiles.observe(owner, database.name());
        // The proof has already exercised strict deletion. Its outer resource removes leftovers.
        if (proofRemainder && before.allAbsent()) continue;
        Deletion failure = null;
        Throwable cause = null;
        try {
          if (!owner.deleteDatabase(database.name())) failure = Deletion.RETURNED_FALSE;
        } catch (Exception | Error thrown) {
          failure = Deletion.THREW;
          cause = thrown;
        }
        if (failure == null && !proofRemainder) continue;
        DatabaseFiles after = DatabaseFiles.observe(owner, database.name());
        if (failure == null) {
          if (after.allAbsent()) continue;
          failure = Deletion.ABSENCE_UNCONFIRMED;
        }
        first =
            recordCleanup(
                first, databaseFailure(database, before, after, failure, proofRemainder, cause));
      }
      if (first != null) throw first;
    }
  }

  private interface FixtureBody {
    void run() throws Exception;
  }

  private static void runFixture(LedgerFixture fixture, FixtureBody body) throws Exception {
    try (fixture) {
      body.run();
      fixture.phase = Phase.COMPLETE;
      fixture.boundary = null;
    } catch (Exception | Error failure) {
      failure.addSuppressed(
          new FixtureDiagnostic(
              "phase=" + fixture.phase.name() + boundaryDetail(fixture.boundary), null));
      throw failure;
    }
  }

  private enum TeardownCase {
    BODY_EXCEPTION,
    BODY_ERROR,
    CLEANUP_ONLY,
    SUCCESS
  }

  static String checkTeardown(Instrumentation instrumentation) throws Exception {
    Context context = instrumentation.getTargetContext();
    for (TeardownCase scenario : TeardownCase.values()) {
      List<String> attempts = new ArrayList<>();
      Context rejectingFirst =
          new ContextWrapper(context) {
            @Override
            public boolean deleteDatabase(String name) {
              attempts.add(name);
              if (attempts.size() == 1 && scenario != TeardownCase.SUCCESS) return false;
              return super.deleteDatabase(name);
            }
          };
      LedgerFixture fixture = new LedgerFixture(rejectingFirst);
      Exception primaryException = new IOException();
      Error primaryError = new AssertionError();
      try (var proofCleanup = fixture.proofCleanup(context)) {
        // Leave the first planned DB unopened for body failures. A later real owned DB
        // must still be removed after the first delete attempt rejects.
        createTeardownDatabase(context, fixture.savedDestination);
        if (scenario == TeardownCase.CLEANUP_ONLY || scenario == TeardownCase.SUCCESS) {
          createTeardownDatabase(context, fixture.crossRoute);
        }
        Throwable observed = null;
        try {
          runFixture(
              fixture,
              () -> {
                if (scenario == TeardownCase.BODY_EXCEPTION) throw primaryException;
                if (scenario == TeardownCase.BODY_ERROR) throw primaryError;
              });
        } catch (Exception | Error failure) {
          observed = failure;
        }
        require(
            attempts.equals(List.of(fixture.crossRoute, fixture.savedDestination)),
            "cleanup attempts every owned database in order");
        require(
            DatabaseFiles.observe(context, fixture.savedDestination).allAbsent(),
            "later owned database was removed after earlier cleanup");
        if (scenario == TeardownCase.SUCCESS) {
          require(
              observed == null && DatabaseFiles.observe(context, fixture.crossRoute).allAbsent(),
              "successful body and cleanup still succeed");
          continue;
        }
        boolean bodyFailed = scenario != TeardownCase.CLEANUP_ONLY;
        require(observed != null, "cleanup rejection still fails the fixture");
        Throwable[] suppressed = observed.getSuppressed();
        if (bodyFailed) {
          require(
              observed
                  == (scenario == TeardownCase.BODY_EXCEPTION ? primaryException : primaryError),
              "original body failure remains the primary throwable");
          require(
              suppressed.length == 2 && diagnostic(suppressed[1]).equals("phase=CROSS_ROUTE"),
              "body failure retains cleanup and fixed phase diagnostics");
        } else {
          require(
              suppressed.length == 1 && diagnostic(suppressed[0]).equals("phase=COMPLETE"),
              "cleanup-only failure has completed body phase");
        }
        require(
            (bodyFailed ? suppressed[0] : observed) instanceof FixtureDiagnostic cleanup
                && cleanup.detail.contains("role=CROSS_ROUTE delete=RETURNED_FALSE")
                && cleanup.detail.contains(
                    "before=DatabaseFiles[db=" + (bodyFailed ? "ABSENT" : "PRESENT"))
                && cleanup.detail.contains(
                    "after=DatabaseFiles[db=" + (bodyFailed ? "ABSENT" : "PRESENT")),
            "cleanup identifies the unopened or remaining database without its name");
      }
    }
    checkProofCleanup(context, true);
    checkProofCleanup(context, false);
    return "PASS camera ledger teardown: exception and error primary, absent delete rejection retained, "
        + "cleanup-only failure retained, remaining database attempted, proof cleanup preserves earlier failures, "
        + "and successful path unchanged";
  }

  private static void checkProofCleanup(Context context, boolean failAssertion) throws Exception {
    LedgerFixture fixture = new LedgerFixture(context);
    List<String> attempts = new ArrayList<>();
    var assertion = new AssertionError();
    var deletion = new IllegalStateException();
    Context fault =
        new ContextWrapper(context) {
          @Override
          public boolean deleteDatabase(String name) {
            attempts.add(name);
            if (name.equals(fixture.crossRoute)) {
              if (failAssertion) throw deletion;
              return false;
            }
            return super.deleteDatabase(name);
          }
        };
    // Use the same outer resource for restoring only the files left by this injected failure.
    try (var finalCleanup = fixture.proofCleanup(context)) {
      Throwable observed = null;
      try (var cleanup = fixture.proofCleanup(fault)) {
        createTeardownDatabase(context, fixture.crossRoute);
        createTeardownDatabase(context, fixture.savedDestination);
        if (failAssertion) throw assertion;
      } catch (Exception | Error failure) {
        observed = failure;
      }
      require(
          attempts.equals(List.of(fixture.crossRoute, fixture.savedDestination)),
          "proof cleanup attempts the second database after the first fails");
      require(
          DatabaseFiles.observe(context, fixture.savedDestination).allAbsent(),
          "proof cleanup removed the second owned database and its sidecars");
      if (failAssertion) {
        require(
            observed == assertion && assertion.getSuppressed().length == 1,
            "proof cleanup preserves the earlier assertion");
        require(
            assertion.getSuppressed()[0] instanceof FixtureDiagnostic cleanup
                && cleanup.getCause() == deletion
                && cleanup.detail.contains("cleanup=proof-remainder role=CROSS_ROUTE delete=THREW"),
            "proof cleanup attaches the thrown deletion to the assertion");
      } else {
        require(
            observed instanceof FixtureDiagnostic cleanup
                && cleanup.detail.contains(
                    "cleanup=proof-remainder role=CROSS_ROUTE delete=RETURNED_FALSE"),
            "proof cleanup rejection alone fails the resource");
      }
    }
  }

  private static void createTeardownDatabase(Context context, String name) {
    try (CameraImportLedger ledger = new CameraImportLedger(context, name)) {
      ledger.getWritableDatabase();
    }
  }

  private static String diagnostic(Throwable failure) {
    return failure instanceof FixtureDiagnostic diagnostic ? diagnostic.detail : "";
  }

  private static void savedDestinationRegressions(
      Context context, String runId, String databaseName, Set<String> ownedFolders)
      throws Exception {
    try (CameraImportLedger ledger = new CameraImportLedger(context, databaseName)) {
      CameraPhotoImporter importer = new CameraPhotoImporter(context, ledger);

      String missingFolderName = "LoupeSynthetic-" + runId + "-missing";
      String missingFolder = CameraPhotoPublisher.folder(missingFolderName, false);
      ownedFolders.add(missingFolder);
      byte[] missingFixture = jpegWithComment(0x551L, "MISSING1");
      CameraImportFile missingSource =
          source(
              "usb:missing-fixture",
              "DCIM/100CAM/MISSING.JPG",
              missingFixture,
              "missing-stamp",
              1794738100L);
      CameraPhotoImporter.Result initial =
          importPhoto(importer, missingSource, missingFixture, missingFolderName, false, true);
      require(
          initial.imported && ledger.contentCount() == 1 && ledger.receiptCount() == 1,
          "initial missing-destination fixture is published and recorded");
      CameraImportLedger.Content beforeDelete = ledger.known(missingSource);
      require(
          beforeDelete != null && beforeDelete.uri.equals(initial.uri.toString()),
          "missing-destination fixture has a verified source receipt");

      // Delete only the exact, test-owned URI after rechecking its owner and folder.
      deleteAfterOwnershipCheck(context, initial.uri, missingFolder);
      require(
          countOwnedVisible(context, missingFolder) == 0,
          "test-owned destination is absent before retry");
      final int[] sourceReads = {0};
      CameraPhotoImporter.Result restored =
          importer.importPhoto(
              missingSource,
              out -> {
                sourceReads[0]++;
                out.write(missingFixture);
              },
              missingFolderName,
              true,
              false,
              () -> false);
      require(
          sourceReads[0] == 1 && restored.imported && !restored.uri.equals(initial.uri),
          "missing fast-path destination is replaced from source bytes without dropping its receipt");
      require(
          ledger.pending().isEmpty() && ledger.contentCount() == 1 && ledger.receiptCount() == 1,
          "missing-destination retry leaves one content, one receipt, and no pending row");
      require(
          countOwnedVisible(context, missingFolder) == 1,
          "missing-destination retry creates exactly one visible test row");
      CameraImportLedger.Content restoredContent = ledger.known(missingSource);
      require(
          restoredContent != null
              && restoredContent.uri.equals(restored.uri.toString())
              && restoredContent.sourceSha.equals(beforeDelete.sourceSha),
          "restored receipt points to the new URI with the same original fingerprint");

      String corruptFolderName = "LoupeSynthetic-" + runId + "-corrupt";
      String corruptFolder = CameraPhotoPublisher.folder(corruptFolderName, false);
      ownedFolders.add(corruptFolder);
      byte[] sourceFixture = jpegWithComment(0x552L, "SOURCE01");
      byte[] alteredFixture = jpegWithComment(0x552L, "ALTERED1");
      require(
          sourceFixture.length == alteredFixture.length
              && !sha256(sourceFixture).equals(sha256(alteredFixture)),
          "corruption fixtures differ while retaining the same byte length");
      CameraImportFile corruptSource =
          source(
              "usb:corrupt-fixture",
              "DCIM/100CAM/CORRUPT.JPG",
              sourceFixture,
              "corrupt-stamp",
              1794738101L);
      CameraPhotoImporter.Result corruptInitial =
          importPhoto(importer, corruptSource, sourceFixture, corruptFolderName, false, true);
      require(
          corruptInitial.imported && ledger.contentCount() == 2 && ledger.receiptCount() == 2,
          "initial corruption fixture is separately recorded");
      CameraImportLedger.Content contentBeforeMutation = ledger.known(corruptSource);
      require(
          contentBeforeMutation != null
              && contentBeforeMutation.uri.equals(corruptInitial.uri.toString()),
          "corruption fixture is linked to its owned saved copy");

      try (java.io.OutputStream output =
          context.getContentResolver().openOutputStream(corruptInitial.uri, "wt")) {
        if (output == null) throw new IOException("Could not rewrite owned synthetic media");
        output.write(alteredFixture);
      }
      require(
          Arrays.equals(alteredFixture, readMedia(context, corruptInitial.uri)),
          "owned saved copy contains the same-length synthetic mutation");
      require(
          countOwnedVisible(context, corruptFolder) == 1,
          "corruption fixture still has exactly one owned public row");

      boolean corruptionRejected = false;
      try {
        importPhoto(importer, corruptSource, sourceFixture, corruptFolderName, false, true);
      } catch (IOException expected) {
        corruptionRejected =
            expected.getMessage() != null && expected.getMessage().contains("Saved photo changed");
      }
      require(
          corruptionRejected,
          "verifyAll rejects a same-length changed saved copy with IOException");
      CameraImportLedger.Content afterRejectedRetry = ledger.known(corruptSource);
      require(
          afterRejectedRetry != null
              && afterRejectedRetry.sourceSha.equals(contentBeforeMutation.sourceSha)
              && afterRejectedRetry.storedSha.equals(contentBeforeMutation.storedSha)
              && afterRejectedRetry.uri.equals(contentBeforeMutation.uri)
              && afterRejectedRetry.storedBytes == contentBeforeMutation.storedBytes
              && afterRejectedRetry.captureGroup.equals(contentBeforeMutation.captureGroup),
          "corrupt destination rejection leaves its original receipt/content unchanged");
      require(
          ledger.pending().isEmpty()
              && ledger.contentCount() == 2
              && ledger.receiptCount() == 2
              && countOwnedVisible(context, corruptFolder) == 1,
          "corrupt destination rejection neither republishes nor changes row counts");
      require(
          Arrays.equals(alteredFixture, readMedia(context, corruptInitial.uri)),
          "strict check does not overwrite the externally changed saved copy");
      rejectsChangedSavedMtime(context, ledger, runId, ownedFolders);
      for (var change : PendingChange.values())
        checkPendingJpeg(context, ledger, runId, ownedFolders, change);
    }
  }

  private enum PendingChange {
    ONCE,
    CHURN,
    DAMAGE,
    STOP_BEFORE_READY,
    CANCEL
  }

  private static void checkPendingJpeg(
      Context context,
      CameraImportLedger ledger,
      String runId,
      Set<String> folders,
      PendingChange change)
      throws Exception {
    String folder =
        CameraPhotoPublisher.folder("LoupeSynthetic-" + runId + "-jpeg-" + change, false);
    folders.add(folder);
    byte[] bytes = jpegWithComment(0x710L + change.ordinal(), "PEND0001");
    var source =
        source("usb:pending-fixture", "DCIM/100CAM/PENDING.JPG", bytes, "pending-" + change, 0);
    long contents = ledger.contentCount(), receipts = ledger.receiptCount();
    var reads = new AtomicInteger();
    var received = new AtomicInteger();
    var ready = new AtomicBoolean();
    var cancelled = new AtomicBoolean();
    var publisher =
        new CameraPhotoPublisher(
            context,
            ledger,
            boundary -> {
              if (boundary == CameraPhotoPublisher.Boundary.FILE_VERIFIED) ready.set(true);
            });
    publisher.setReadCounter(
        count -> {
          if (ready.get()) return;
          // Inject only after the final chunk of a complete read.
          if (received.addAndGet(Math.toIntExact(count)) < bytes.length) return;
          require(received.getAndSet(0) == bytes.length, "full fixture length");
          int pass = reads.incrementAndGet();
          if (pass > 1 && change != PendingChange.CHURN) return;
          var row = ledger.pending().get(0);
          require(
              !row.ready
                  && row.source.sourceStamp.equals(source.sourceStamp)
                  && folder.equals(row.relativeFolder),
              "own unready fixture");
          Uri uri = Uri.parse(row.uri);
          ContentValues values = new ContentValues();
          values.put(MediaStore.MediaColumns.IS_FAVORITE, pass % 2);
          var resolver = context.getContentResolver();
          require(
              resolver.update(
                      uri,
                      values,
                      "is_pending=1 AND owner_package_name=? AND relative_path=? AND _display_name=?",
                      new String[] {context.getPackageName(), folder, row.pendingName})
                  == 1,
              "advance pending fixture");
          if (change == PendingChange.DAMAGE) {
            byte[] damaged = bytes.clone();
            damaged[damaged.length - 3] ^= 1;
            try (var output = resolver.openOutputStream(uri, "wt")) {
              output.write(damaged);
            } catch (IOException e) {
              throw new AssertionError(e);
            }
          }
          if (change == PendingChange.CANCEL) cancelled.set(true);
        });
    try (var prepared =
        CameraImportCopy.prepare(
            context.getCacheDir(), source, out -> out.write(bytes), () -> false)) {
      try {
        Uri saved =
            change == PendingChange.STOP_BEFORE_READY
                ? jp.nano.rawgallery.camera.StagedLedgerChecks.cancelJpegBeforeReady(
                    publisher, source, prepared, folder, cancelled)
                : publisher.publish(
                    source,
                    prepared.file,
                    prepared.sourceSha256,
                    "JPEG",
                    folder,
                    "synthetic-" + change,
                    cancelled::get);
        require(
            change == PendingChange.ONCE
                && ready.get()
                && reads.get() == 2
                && ledger.contentCount() == contents + 1
                && ledger.receiptCount() == receipts + 1
                && ledger.known(source).uri.equals(saved.toString())
                && countOwnedVisible(context, folder) == 1
                && Arrays.equals(bytes, readMedia(context, saved)),
            "one verified JPEG and receipt after recheck");
      } catch (IOException refused) {
        if (change == PendingChange.ONCE) throw refused;
        if (change == PendingChange.CHURN
            && (!(refused instanceof CameraPhotoPublisher.VerificationChanged drift)
                || !"generation_modified_advanced".equals(drift.fields))) throw refused;
        if (change == PendingChange.DAMAGE
            && !"Saved photo fingerprint mismatch".equals(refused.getMessage())) throw refused;
        if ((change == PendingChange.CANCEL || change == PendingChange.STOP_BEFORE_READY)
            && (!cancelled.get() || !(refused instanceof InterruptedIOException))) throw refused;
        require(
            !ready.get()
                && reads.get() == (change == PendingChange.CANCEL ? 1 : 2)
                && ledger.contentCount() == contents
                && ledger.receiptCount() == receipts
                && ledger.known(source) == null
                && countOwnedVisible(context, folder) == 0,
            "no admission after failed recheck");
      }
      require(ledger.pending().isEmpty(), "no outstanding pending JPEG");
    }
  }

  private static void rejectsChangedSavedMtime(
      Context context, CameraImportLedger ledger, String runId, Set<String> ownedFolders)
      throws Exception {
    String folderName = "LoupeSynthetic-" + runId + "-mtime";
    String folder = CameraPhotoPublisher.folder(folderName, false);
    ownedFolders.add(folder);
    byte[] bytes = jpegWithComment(0x553L, "MTIME001");
    var source = source("usb:mtime-fixture", "DCIM/100CAM/MTIME.JPG", bytes, "mtime-stamp", 0);
    var importer = new CameraPhotoImporter(context, ledger, PhotoStorage.PRIMARY);
    var saved = importPhoto(importer, source, bytes, folderName, false, true);
    var recorded = ledger.known(source);
    require(saved.imported && recorded != null, "mtime fixture is published and recorded");
    byte[] stored = readMedia(context, saved.uri);
    require(
        recorded.storedBytes == stored.length && recorded.storedSha.equals(sha256(stored)),
        "mtime fixture bytes match the saved digest");
    var resolver = context.getContentResolver();
    File target;
    try (Cursor row =
        resolver.query(
            saved.uri,
            new String[] {
              MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
              MediaStore.MediaColumns.RELATIVE_PATH,
              MediaStore.MediaColumns.DATA
            },
            null,
            null,
            null)) {
      require(
          row != null
              && row.getCount() == 1
              && row.moveToFirst()
              && context.getPackageName().equals(row.getString(0))
              && folder.equals(row.getString(1))
              && !row.isNull(2),
          "mtime mutation is restricted to the owned fixture row");
      target = new File(row.getString(2));
    }
    long modified = target.lastModified();
    require(
        modified > 0 && Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS),
        "mtime fixture is a regular file");
    long contents = ledger.contentCount(), receipts = ledger.receiptCount();
    var staged = ledger.stagedCounts();
    var mutated = new AtomicBoolean();
    var constructor =
        CameraPhotoImporter.class.getDeclaredConstructor(
            Context.class, CameraImportLedger.class, String.class, LongConsumer.class);
    constructor.setAccessible(true);
    LongConsumer changeMtime =
        ignored -> {
          if (mutated.compareAndSet(false, true))
            require(target.setLastModified(modified + 60_000), "change owned fixture mtime");
        };
    try (var witness = resolver.openFileDescriptor(saved.uri, "r")) {
      require(witness != null, "open mtime fixture witness");
      var before = Os.fstat(witness.getFileDescriptor());
      var checking = constructor.newInstance(context, ledger, PhotoStorage.PRIMARY, changeMtime);
      try {
        checking.importPhoto(
            source,
            out -> {
              throw new AssertionError("saved-file recheck must not read the import source");
            },
            folderName,
            true,
            false,
            () -> false);
        throw new AssertionError("saved-file recheck accepted changed mtime");
      } catch (IOException refused) {
        if (!"Saved photo changed".equals(refused.getMessage())
            || Arrays.stream(refused.getStackTrace())
                .noneMatch(
                    frame ->
                        CameraPhotoImporter.class.getName().equals(frame.getClassName())
                            && "requireSameSavedFile".equals(frame.getMethodName()))) {
          throw new AssertionError(
              "mtime must reach the saved-file descriptor comparison", refused);
        }
      }
      var after = Os.fstat(witness.getFileDescriptor());
      require(
          mutated.get()
              && OsConstants.S_ISREG(after.st_mode)
              && before.st_dev == after.st_dev
              && before.st_ino == after.st_ino
              && before.st_size == after.st_size
              && before.st_mtime != after.st_mtime
              && Arrays.equals(stored, readMedia(context, saved.uri)),
          "fixture changed mtime without replacing the file or changing bytes");
    } finally {
      if (mutated.get()) require(target.setLastModified(modified), "restore owned fixture mtime");
    }
    var retained = ledger.known(source);
    require(
        retained != null
            && recorded.uri.equals(retained.uri)
            && recorded.sourceSha.equals(retained.sourceSha)
            && recorded.sourceBytes == retained.sourceBytes
            && recorded.storedSha.equals(retained.storedSha)
            && recorded.storedBytes == retained.storedBytes
            && recorded.kind.equals(retained.kind)
            && recorded.captureGroup.equals(retained.captureGroup)
            && ledger.contentCount() == contents
            && ledger.receiptCount() == receipts
            && ledger.stagedCounts().equals(staged)
            && ledger.pending().isEmpty()
            && countOwnedVisible(context, folder) == 1,
        "mtime rejection preserves its saved row and ledger");
  }

  private static void crossRouteAndAssociation(
      Context context, String runId, String databaseName, Set<String> ownedFolders)
      throws Exception {
    try (CameraImportLedger ledger = new CameraImportLedger(context, databaseName)) {
      CameraPhotoImporter importer = new CameraPhotoImporter(context, ledger);
      String folder = "LoupeSynthetic-" + runId + "-identity";
      ownedFolders.add(CameraPhotoPublisher.folder(folder, false));

      byte[] jpeg = jpegWithComment(0x17L, "BASE0001");
      byte[] sameLengthDifferentContent = jpegWithComment(0x17L, "ALTER001");
      require(
          jpeg.length == sameLengthDifferentContent.length, "synthetic JPEG fixture lengths match");
      require(
          !sha256(jpeg).equals(sha256(sameLengthDifferentContent)),
          "synthetic JPEG fixture contents differ");

      CameraImportFile usb =
          source(
              "usb:synthetic-camera",
              "DCIM/100CAM/PAIR.JPG",
              jpeg,
              "2026-11-15T10:11:12",
              1794737472L);
      CameraPhotoImporter.Result first = importPhoto(importer, usb, jpeg, folder, false, true);
      require(
          first.imported && first.contentChecked && first.sourceBytesRead == jpeg.length,
          "first synthetic USB import publishes verified content");
      CameraImportLedger.Content original = ledger.find(sha256(jpeg), jpeg.length);
      require(
          original != null && original.uri.equals(first.uri.toString()),
          "first content is in the isolated ledger");

      CameraImportFile sd =
          source(
              "sd:synthetic-volume",
              "DCIM/100CAM/PAIR.JPG",
              jpeg,
              "2026-11-15T10:11:12",
              1794737472L);
      CameraPhotoImporter.Result second = importPhoto(importer, sd, jpeg, folder, false, true);
      require(
          !second.imported
              && second.contentChecked
              && second.sourceBytesRead == jpeg.length
              && first.uri.equals(second.uri),
          "same original from SD binds to the USB publication");
      require(
          ledger.contentCount() == 1 && ledger.receiptCount() == 2,
          "one content has two cross-route receipts");

      CameraImportFile renamed =
          source(
              "usb:synthetic-camera",
              "DCIM/100CAM/RENAMED.JPG",
              jpeg,
              "2026-11-15T10:11:12",
              1794737472L);
      CameraPhotoImporter.Result third = importPhoto(importer, renamed, jpeg, folder, false, true);
      require(
          !third.imported && third.uri.equals(first.uri),
          "different filename binds by verified content");
      require(
          ledger.contentCount() == 1 && ledger.receiptCount() == 3,
          "renamed identical content adds a receipt without another content row");

      final int[] reads = {0};
      CameraPhotoImporter.Result fast =
          importer.importPhoto(usb, out -> reads[0]++, folder, true, false, () -> false);
      require(
          reads[0] == 0
              && fast.sourceBytesRead == 0
              && !fast.contentChecked
              && !fast.imported
              && fast.uri.equals(first.uri),
          "verified known source uses the explicit stable-source fast path without reading bytes");

      CameraPhotoImporter.Result strictChanged =
          importPhoto(importer, usb, sameLengthDifferentContent, folder, false, true);
      require(
          strictChanged.imported
              && strictChanged.contentChecked
              && !strictChanged.uri.equals(first.uri),
          "strict verification does not conflate changed bytes at the same path and metadata");
      require(
          ledger.contentCount() == 2,
          "same source receipt tuple with changed contents produces a separate content row");

      // Rebuild a lost receipt from the saved bytes even when the new transport renames the file.
      ledger.forgetMissing(sha256(jpeg));
      var rebuilt = importPhoto(importer, renamed, jpeg, folder, false, true);
      require(
          !rebuilt.imported
              && rebuilt.contentChecked
              && first.uri.equals(rebuilt.uri)
              && ledger.known(renamed).storedSha.equals(sha256(jpeg))
              && ledger.contentCount() == 2,
          "Full legacy comparison reuses only the exact saved photo after receipt loss");

      // A cross-route bind carries the existing capture group to the route where the RAW arrives.
      byte[] pairJpeg = jpegWithComment(0x17L, "PAIR0001");
      CameraImportFile pairUsb =
          source("usb:pair-camera", "DCIM/100CAM/GROUP.JPG", pairJpeg, "pair-date", 1794737473L);
      CameraPhotoImporter.Result pair =
          importPhoto(importer, pairUsb, pairJpeg, folder, false, true);
      CameraImportFile pairSd =
          source("sd:pair-volume", "DCIM/100CAM/GROUP.JPG", pairJpeg, "pair-date", 1794737473L);
      importPhoto(importer, pairSd, pairJpeg, folder, false, true);
      CameraImportLedger.Content pairContent = ledger.find(sha256(pairJpeg), pairJpeg.length);
      require(
          pairContent != null && pairContent.uri.equals(pair.uri.toString()),
          "pair JPEG content is ledger-backed");
      CameraImportFile rawOnSd =
          new CameraImportFile(
              "sd:pair-volume", "DCIM/100CAM/GROUP.RW2", 64, "pair-date", 1794737473L);
      String rawGroup = ledger.captureGroup(rawOnSd, syntheticHash("synthetic-raw-payload"), "RAW");
      require(
          pairContent.captureGroup.equals(rawGroup),
          "RAW capture group follows the verified cross-route JPEG receipt");
    }
  }

  static byte[] readPublicOri(String path) throws Exception {
    require(path != null, "Pass public_ori_path for the public E-M5 Mark II fixture");
    File sample = new File(path);
    require(sample.length() == 14_648_489, "Size of public E-M5 Mark II fixture");
    byte[] bytes = Files.readAllBytes(sample.toPath());
    require(
        sha256(bytes).equals("f2c7a1dfbfcc6093b28373a1616569b8bd9c2d91cb708480b8312d510c57fbd6"),
        "SHA-256 of public E-M5 Mark II fixture");
    return bytes;
  }

  private static void rejectsNormalizedOriMatch(
      Context context, String runId, String database, Set<String> folders) throws Exception {
    String folder = "LoupeSynthetic-" + runId + "-ori-normalized";
    folders.add(CameraPhotoPublisher.folder(folder, true));
    byte[] original = olympusRaw("   :  ", runId + "-cross-format-normalized");
    var orf = source("sd:old-orf", "DCIM/PATCHED.ORF", original, runId, 1);
    var ori = source("mtp:new-ori", "DCIM/RENAMED.ORI", original, runId, 1);
    try (var ledger = new CameraImportLedger(context, database)) {
      var importer = new CameraPhotoImporter(context, ledger);
      var saved = importPhoto(importer, orf, original, folder, false, true);
      require(saved.imported, "Publish a real broken-offset ORF through its existing repair path");
      var normalized = ledger.find(sha256(original), original.length);
      require(
          normalized != null
              && !normalized.sourceSha.equals(normalized.storedSha)
              && normalized.uri.equals(saved.uri.toString()),
          "Original ORF source fingerprint belongs to a differently stored copy");
      byte[] stored;
      try (var input = context.getContentResolver().openInputStream(saved.uri)) {
        require(input != null, "Read the normalized ORF fixture");
        stored = input.readAllBytes();
      }
      require(
          !Arrays.equals(original, stored) && sha256(stored).equals(normalized.storedSha),
          "Stored ORF bytes really differ from the renamed ORI source");
      long contentCount = ledger.contentCount();
      long receiptCount = ledger.receiptCount();
      var staged = ledger.stagedCounts();
      try {
        importPhoto(importer, ori, original, folder, false, true);
        throw new AssertionError("A renamed ORI reused the normalized ORF as an exact match");
      } catch (IOException refused) {
        require(
            "SavedPhotoConflict".equals(refused.getClass().getSimpleName())
                && ledger.known(ori) == null
                && ledger.contentCount() == contentCount
                && ledger.receiptCount() == receiptCount
                && ledger.stagedCounts().equals(staged)
                && ledger.pending().isEmpty(),
            "The prepared SHA collision fails closed without a receipt, pending row or outbox");
      }
      // Simulate a previous version recording an ORI receipt against the repaired version.
      ledger.bind(ori, normalized);
      long seededReceipts = ledger.receiptCount();
      try {
        importer.importPhoto(
            ori,
            out -> {
              throw new AssertionError(
                  "Known invalid content must fail before a stable-source read");
            },
            folder,
            true,
            false,
            () -> false);
        throw new AssertionError("The stable ORI lookup trusted a normalized saved copy");
      } catch (IOException refused) {
        require(
            "SavedPhotoConflict".equals(refused.getClass().getSimpleName())
                && ledger.contentCount() == contentCount
                && ledger.receiptCount() == seededReceipts
                && ledger.stagedCounts().equals(staged)
                && ledger.pending().isEmpty(),
            "The known-receipt shortcut also rejects normalized content");
      }
      try (var input = context.getContentResolver().openInputStream(saved.uri)) {
        require(
            input != null && Arrays.equals(stored, input.readAllBytes()),
            "Rejection does not disturb the earlier normalized ORF");
      }
    }
  }

  private static void mtpOriReads(
      Context context, String runId, String database, String historyName, Set<String> ownedFolders)
      throws Exception {
    String folder = "LoupeSynthetic-" + runId + "-mtp";
    ownedFolders.add(CameraPhotoPublisher.folder(folder, true));
    var camera =
        new Camera("MTP synthetic", runId, folder, true, Set.of(MediaTypes.Kind.RAW), false);
    byte[] first = Arrays.copyOf(olympusRaw("+09:00", runId), 65_549);
    byte[] changed = first.clone();
    changed[changed.length - 1] ^= 1;
    ImportedKey key = new ImportedKey("MTP-COLLISION.oRi", first.length, 1794737473L);
    require(
        Boolean.TRUE.equals(
                MtpImporter.historyDeletion(
                    new ImportedKey("OTHER.ORF", 1, 1), Map.of("OTHER.ORF|1|1", true)))
            && MtpImporter.historyDeletion(key, Map.of(key.asString(), true)) == null
            && MtpImporter.historyDeletion(key, Map.of(key.asString(), false)) == null,
        "MTP history still skips other RAWs but never proves an ORI's bytes");
    try (var ledger = new CameraImportLedger(context, database);
        var history = new HistoryDb(context, historyName)) {
      var firstSave = exactMtpOri(context, ledger, key, camera, first);
      long firstCapture = oriCapture(ledger, firstSave.getUri());
      require(
          !MtpImporter.recordSavedTransfer(history, camera, key, firstSave),
          "A new MTP ORI is not a resurrection");
      var same = exactMtpOri(context, ledger, key, camera, first);
      require(
          firstSave.getImported()
              && !same.getImported()
              && same.getUri().equals(firstSave.getUri()),
          "Repeated MTP history keys still read bytes and only exact matches skip saves");
      require(
          !MtpImporter.recordSavedTransfer(history, camera, key, same)
              && history.photoImportRecords(camera.getModel(), camera.getSerial()).size() == 1,
          "Repeated exact MTP ORI matches do not append history rows");
      var changedSave = exactMtpOri(context, ledger, key, camera, changed);
      require(
          changedSave.getImported() && !changedSave.getUri().equals(firstSave.getUri()),
          "The same MTP history key with different bytes creates a new original");
      require(
          !MtpImporter.recordSavedTransfer(history, camera, key, changedSave),
          "A new original with an old MTP key is not a resurrection");
      history.markOriDeleted(
          camera.getModel(), camera.getSerial(), key, changedSave.getUri().toString());
      var records = history.photoImportRecords(camera.getModel(), camera.getSerial());
      require(
          records.size() == 2
              && records.stream()
                  .anyMatch(
                      entry -> entry.uri.equals(firstSave.getUri().toString()) && !entry.deleted)
              && records.stream()
                  .anyMatch(
                      entry -> entry.uri.equals(changedSave.getUri().toString()) && entry.deleted),
          "Deletion marks only the verified MTP destination, even if its camera key is reused");
      var oldBytes = exactMtpOri(context, ledger, key, camera, first);
      var deletedBytes = exactMtpOri(context, ledger, key, camera, changed);
      require(
          !MtpImporter.recordSavedTransfer(history, camera, key, oldBytes)
              && MtpImporter.recordSavedTransfer(history, camera, key, deletedBytes)
              && history.photoImportRecords(camera.getModel(), camera.getSerial()).size() == 2,
          "Only a verified match of the previously deleted copy reports resurrection");
      assertOriPublication(context, firstSave.getUri(), first, firstCapture);
      assertOriPublication(
          context, changedSave.getUri(), changed, oriCapture(ledger, changedSave.getUri()));
      require(
          MediaSaver.INSTANCE.canReadSavedFile(
              context, changedSave.getUri(), changedSave.getFingerprint(), () -> false),
          "A successful MTP ORI carries a full readable saved-copy fingerprint");

      long receipts = ledger.receiptCount();
      long contents = ledger.contentCount();
      int historyRows = history.photoImportRecords(camera.getModel(), camera.getSerial()).size();
      Set<String> temporary = mtpTemporaryNames(context);
      for (long invalid : new long[] {0, CameraImportFile.MAX_BYTES + 1}) {
        try {
          MtpImporter.saveOri(
              context,
              ledger,
              new ImportedKey("LIMIT.ORI", invalid, key.getShotAt()),
              camera,
              PhotoStorage.PRIMARY,
              true,
              () -> false,
              (offset, length, buffer) -> {
                throw new AssertionError("Invalid MTP size must fail before asking for any bytes");
              });
          throw new AssertionError("MTP accepted invalid declared ORI size");
        } catch (IllegalArgumentException expected) {
          require(temporary.equals(mtpTemporaryNames(context)), "Invalid size leaves no cache");
        }
      }
      AtomicBoolean cancelled = new AtomicBoolean();
      List<MtpImporter.PartialObject> broken =
          List.of(
              (offset, length, data) -> length - 1,
              (offset, length, data) -> length + 1,
              (offset, length, data) -> offset == first.length ? 1 : length,
              (offset, length, data) -> {
                cancelled.set(true);
                return length;
              });
      for (int index = 0; index < broken.size(); index++) {
        try {
          MtpImporter.saveOri(
              context,
              ledger,
              new ImportedKey("BAD-" + index + ".ORI", first.length, key.getShotAt()),
              camera,
              PhotoStorage.PRIMARY,
              true,
              cancelled::get,
              broken.get(index));
          throw new AssertionError("Invalid MTP ORI returned a saved/deletion result");
        } catch (IOException rejected) {
          require(
              !cancelled.get() || rejected instanceof InterruptedIOException,
              "Cancellation is reported instead of accepting a partial result");
          require(
              ledger.receiptCount() == receipts
                  && ledger.contentCount() == contents
                  && history.photoImportRecords(camera.getModel(), camera.getSerial()).size()
                      == historyRows
                  && temporary.equals(mtpTemporaryNames(context)),
              "Malformed or cancelled MTP ORI creates no receipt, content row or leaked cache");
        }
      }
    }
  }

  private static MtpImporter.SavedTransfer exactMtpOri(
      Context context, CameraImportLedger ledger, ImportedKey key, Camera camera, byte[] bytes)
      throws IOException {
    var offsetRead = new AtomicInteger();
    var calls = new AtomicInteger();
    var result =
        MtpImporter.saveOri(
            context,
            ledger,
            key,
            camera,
            PhotoStorage.PRIMARY,
            true,
            () -> false,
            (offset, length, buffer) -> {
              calls.incrementAndGet();
              require(offset == offsetRead.get() && length <= 65_536, "Bound each MTP request");
              if (offset == bytes.length) {
                require(length == 1, "Request only one byte to verify the MTP end");
                return 0;
              }
              int count = Math.toIntExact(length);
              require(offset + count <= bytes.length, "No MTP chunk exceeds the declaration");
              System.arraycopy(bytes, (int) offset, buffer, 0, count);
              offsetRead.addAndGet(count);
              return count;
            });
    require(calls.get() == 3 && offsetRead.get() == bytes.length, "Read the complete MTP original");
    return result;
  }

  private static Set<String> mtpTemporaryNames(Context context) {
    String[] files = context.getCacheDir().list((ignored, name) -> name.startsWith("camimport"));
    require(files != null, "Observe test MTP cache cleanup");
    return Set.of(files);
  }

  private static void oriOriginals(
      Context context, String runId, String database, Set<String> ownedFolders) throws Exception {
    String folder = "LoupeSynthetic-" + runId + "-ori";
    ownedFolders.add(CameraPhotoPublisher.folder(folder, false));
    ownedFolders.add(CameraPhotoPublisher.folder(folder, true));
    byte[] ori = olympusRaw("   :  ", runId);
    byte[] orf = olympusRaw("+09:00", runId);
    byte[] jpeg = jpegWithComment(0x292L, "ORI-PAIR");
    try (var ledger = new CameraImportLedger(context, database)) {
      var importer = new CameraPhotoImporter(context, ledger);
      long before = ledger.contentCount();
      var saved = new ArrayList<Uri>();
      var sources = new ArrayList<CameraImportFile>();
      var fixtures = List.of(orf, jpeg, ori);
      var names = List.of("SIBLING.ORF", "SIBLING.JPG", "SIBLING.oRi");
      try (var copy =
          CameraImportCopy.prepare(
              context.getCacheDir(),
              source("sd:synthetic-ori", "DCIM/SIBLING.oRi", ori, runId, 1),
              out -> out.write(ori),
              () -> false)) {
        require(
            ExifOffsetFix.INSTANCE.patchIfBroken(copy.file) == 1,
            "Synthetic ORI contains a genuinely repairable offset");
      }
      for (int i = 0; i < names.size(); i++) {
        byte[] bytes = fixtures.get(i);
        var source = source("sd:synthetic-ori", "DCIM/100CAM/" + names.get(i), bytes, runId, 1);
        CameraPhotoImporter.Result result;
        try {
          result = importPhoto(importer, source, bytes, folder, false, true);
        } catch (IOException failure) {
          if (source.name.endsWith(".oRi")) appendOriFailure(context, ledger, failure);
          throw failure;
        }
        require(result.imported && result.contentChecked, "Each distinct sibling is saved once");
        saved.add(result.uri);
        sources.add(source);
      }
      require(
          new HashSet<>(saved).size() == 3 && ledger.contentCount() == before + 3,
          "JPEG, ORF and ORI siblings have three different originals");
      Uri oriUri = saved.get(2);
      String hash = sha256(ori);
      var stored = ledger.find(hash, ori.length);
      require(
          stored != null && hash.equals(stored.storedSha) && stored.storedBytes == ori.length,
          "ORI original and stored fingerprints are identical");
      assertOriPublication(context, oriUri, ori, oriCapture(ledger, oriUri));
      for (int i = 0; i < sources.size(); i++) {
        var result = importPhoto(importer, sources.get(i), fixtures.get(i), folder, false, true);
        require(!result.imported && saved.get(i).equals(result.uri), "Reread adds no duplicates");
      }
      var identical = source("usb:synthetic-ori", "DCIM/100CAM/COPY.ORI", ori, runId, 1);
      var match = importPhoto(importer, identical, ori, folder, false, true);
      require(
          !match.imported
              && match.contentChecked
              && oriUri.equals(match.uri)
              && ledger.contentCount() == before + 3,
          "An identical ORI at a new source uses the existing content match");
      var exactCrossFormat =
          source("mtp:synthetic-ori", "DCIM/100CAM/UNCHANGED.ORI", orf, runId, 1);
      var crossFormatMatch = importPhoto(importer, exactCrossFormat, orf, folder, false, true);
      require(
          !crossFormatMatch.imported
              && crossFormatMatch.contentChecked
              && saved.get(0).equals(crossFormatMatch.uri)
              && ledger.contentCount() == before + 3,
          "Exact stored bytes still allow normal cross-format content deduplication");
      try (var given =
          CameraImportCopy.prepare(
              context.getCacheDir(), identical, out -> out.write(ori), () -> false)) {
        var legacy = CameraImportLegacy.existing(context, identical, given.file, () -> false);
        require(
            legacy != null
                && oriUri.toString().equals(legacy.getUri())
                && hash.equals(legacy.getSha256()),
            "Legacy Files adoption requires an exact original match");
      }
      recoverOriBesideSentinel(context, ledger, importer, folder, runId, oriUri, ori);
      oriDeletionWitness(context, importer, folder, runId, ownedFolders);
    }
  }

  private static void emptyLegacyLookupDoesNotReadSource(Context context, String runId)
      throws IOException {
    File unopened = new File(context.getCacheDir(), "legacy-unopened-" + runId + ".part");
    for (String ext : List.of(".JPG", ".ORF", ".ORI")) {
      var source =
          new CameraImportFile(
              "sd:synthetic-legacy",
              "DCIM/UNOPENED" + ext,
              CameraImportFile.MAX_BYTES - 1977,
              runId,
              0);
      require(
          CameraImportLegacy.existing(
                  context,
                  source,
                  unopened,
                  () -> false,
                  bytes -> {
                    throw new AssertionError("No eligible stored candidate should be read");
                  })
              == null,
          "Empty legacy lookup needs no extra full-source read");
    }
  }

  private static void oriDeletionWitness(
      Context context,
      CameraPhotoImporter importer,
      String folder,
      String runId,
      Set<String> ownedFolders)
      throws Exception {
    byte[] bytes = olympusRaw("+09:00", runId + "-deletion-witness");
    CameraImportFile source = source("mtp:synthetic-ori", "DCIM/GUARD.ORI", bytes, runId, 1);
    var result = importPhoto(importer, source, bytes, folder, false, true);
    require(result.imported, "Publish isolated MTP deletion-proof fixture");
    var witness = new MediaSaver.SavedFingerprint(bytes.length, sha256(bytes));
    var saver = MediaSaver.INSTANCE;
    require(
        saver.canReadSavedFile(context, result.uri, witness, () -> false),
        "Unchanged owned ORI authorizes the separate camera deletion proof");
    var resolver = context.getContentResolver();
    var values = new ContentValues();
    values.put(MediaStore.MediaColumns.DISPLAY_NAME, "GUARD.bin");
    require(resolver.update(result.uri, values, null, null) == 1, "Rename synthetic ORI to .bin");
    require(
        Arrays.equals(bytes, readMedia(context, result.uri))
            && !saver.canReadSavedFile(context, result.uri, witness, () -> false),
        "Exact bytes under another extension do not authorize camera deletion");
    values.put(MediaStore.MediaColumns.DISPLAY_NAME, source.name);
    String nonCameraFolder = "Download/LoupeSynthetic-" + runId + "/";
    ownedFolders.add(nonCameraFolder);
    values.put(MediaStore.MediaColumns.RELATIVE_PATH, nonCameraFolder);
    require(
        resolver.update(result.uri, values, null, null) == 1,
        "Relocate the synthetic ORI outside CameraSync");
    require(
        Arrays.equals(bytes, readMedia(context, result.uri))
            && !saver.canReadSavedFile(context, result.uri, witness, () -> false),
        "Exact bytes outside CameraSync do not authorize camera deletion");
  }

  private static void recoverOriBesideSentinel(
      Context context,
      CameraImportLedger ledger,
      CameraPhotoImporter importer,
      String folder,
      String runId,
      Uri sentinel,
      byte[] sentinelBytes)
      throws Exception {
    byte[] incoming = olympusRaw("+09:00", runId + "-replacement");
    var source =
        source("usb:ori-crash", "DCIM/100CAM/SIBLING.oRi", incoming, runId, 1_767_326_645L);
    long before = ledger.contentCount();
    var publisher =
        new CameraPhotoPublisher(
            context,
            ledger,
            boundary -> {
              if (boundary == CameraPhotoPublisher.Boundary.PUBLISHED)
                throw new SimulatedProcessLoss();
            });
    try (var copy =
        CameraImportCopy.prepare(
            context.getCacheDir(), source, out -> out.write(incoming), () -> false)) {
      try {
        publisher.publish(
            source,
            copy.file,
            copy.sourceSha256,
            "RAW",
            CameraPhotoPublisher.folder(folder, true),
            "ori-sentinel",
            () -> false);
        throw new AssertionError("Interrupt after ORI publication before receipt");
      } catch (SimulatedProcessLoss expected) {
        require(
            ledger.pending().size() == 1 && ledger.known(source) == null,
            "Visible ORI still has the READY journal before receipt recovery");
      }
    }
    Uri sameRow = Uri.parse(ledger.pending().get(0).uri);
    require(!sameRow.equals(sentinel), "Same-name sentinel kept a different Files identity");
    importer.recover(() -> false);
    importer.recover(() -> false);
    require(
        ledger.pending().isEmpty()
            && ledger.contentCount() == before + 1
            && sameRow.toString().equals(ledger.known(source).uri),
        "Recovery commits the same published Files row once");
    long expectedCapture = source.captureSeconds;
    require(
        oriCapture(ledger, sameRow) == expectedCapture,
        "Recovery preserves the exact durable capture timestamp");
    assertOriPublication(context, sameRow, incoming, expectedCapture);
    assertOriPublication(context, sentinel, sentinelBytes, oriCapture(ledger, sentinel));
  }

  private static void appendOriFailure(
      Context context, CameraImportLedger ledger, IOException failure) {
    for (var pending : ledger.pending()) {
      if (!"SIBLING.oRi".equals(pending.finalName) || pending.uri == null) continue;
      String[] fields = {
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.MIME_TYPE,
        MediaStore.MediaColumns.RELATIVE_PATH,
        MediaStore.MediaColumns.DATE_TAKEN,
        MediaStore.MediaColumns.IS_PENDING,
        MediaStore.MediaColumns.GENERATION_ADDED,
        MediaStore.MediaColumns.GENERATION_MODIFIED
      };
      try (var row =
          context.getContentResolver().query(Uri.parse(pending.uri), fields, null, null, null)) {
        boolean present = row != null && row.moveToFirst();
        String detail =
            present
                ? " pickedFinal="
                    + pending.finalName.equals(row.getString(0))
                    + " oriExtension="
                    + row.getString(0).toLowerCase(java.util.Locale.ROOT).endsWith(".ori")
                    + " octetStream="
                    + OriMediaStore.PUBLISHED_MIME.equals(row.getString(1))
                    + " folderMatches="
                    + pending.relativeFolder.equals(row.getString(2))
                    + " requestedDate="
                    + pending.source.captureSeconds * 1000
                    + " providerDate="
                    + (row.isNull(3) ? "null" : Long.toString(row.getLong(3)))
                    + " pending="
                    + row.getInt(4)
                    + " birthConsistent="
                    + (row.getLong(6) >= row.getLong(5))
                : " rowMissing";
        failure.addSuppressed(new FixtureDiagnostic("ORI publication" + detail, null));
      } catch (RuntimeException unavailable) {
        failure.addSuppressed(
            new FixtureDiagnostic("ORI publication row not readable", unavailable));
      }
    }
  }

  static long oriCapture(CameraImportLedger ledger, Uri uri) {
    var receipts = ledger.moveReceipts().get(uri.toString());
    require(
        receipts != null && !receipts.isEmpty(), "Managed ORI has durable camera capture metadata");
    long capture = receipts.get(0).capture();
    require(capture > 0, "The fixture's durable source capture time is nonzero");
    return capture;
  }

  static void assertOriPublication(Context context, Uri uri, byte[] expected, long capture)
      throws IOException {
    require(OriMediaStore.filesUri(uri.toString()), "Canonical volume-specific ORI Files URI");
    var resolver = context.getContentResolver();
    var columns =
        new String[] {
          MediaStore.MediaColumns.DISPLAY_NAME,
          MediaStore.MediaColumns.MIME_TYPE,
          MediaStore.MediaColumns.DATA,
          MediaStore.MediaColumns.DATE_TAKEN
        };
    try (var row = resolver.query(uri, columns, null, null, null)) {
      require(row != null && row.moveToFirst(), "Published ORI row is readable");
      String name = row.getString(0);
      require(
          name.toUpperCase(java.util.Locale.ROOT).endsWith(".ORI"),
          "Published MediaStore name retains ORI extension: " + name);
      require(
          OriMediaStore.PUBLISHED_MIME.equals(row.getString(1)),
          "Published ORI Files MIME: " + row.getString(1));
      require(new File(row.getString(2)).getName().equals(name), "Physical name matches ORI row");
      require(
          row.isNull(3) || row.getLong(3) == capture * 1000,
          "Generic provider capture may be null or must match the durable source capture");
    }
    try (var input = resolver.openInputStream(MediaStore.setRequireOriginal(uri))) {
      require(
          input != null && Arrays.equals(expected, input.readAllBytes()), "Read back exact ORI");
    }
  }

  static void rescanOri(Context context, Uri uri) throws Exception {
    String path;
    try (var row =
        context
            .getContentResolver()
            .query(uri, new String[] {MediaStore.MediaColumns.DATA}, null, null, null)) {
      require(row != null && row.moveToFirst(), "Locate exact ORI for the scanner fixture");
      path = row.getString(0);
    }
    CountDownLatch scanned = new CountDownLatch(1);
    MediaScannerConnection.scanFile(
        context, new String[] {path}, null, (ignoredPath, ignoredUri) -> scanned.countDown());
    require(scanned.await(12, TimeUnit.SECONDS), "ORI rescan completed");
  }

  static byte[] olympusRaw(String offset, String marker) {
    ByteBuffer raw = ByteBuffer.allocate(96).order(ByteOrder.LITTLE_ENDIAN);
    raw.putInt(0x4f524949).putInt(8);
    raw.putShort((short) 1).putShort((short) 0x8769).putShort((short) 4).putInt(1).putInt(26);
    raw.putInt(0).putShort((short) 2);
    raw.putShort((short) 0x9003).putShort((short) 2).putInt(20).putInt(56);
    raw.putShort((short) 0x9011).putShort((short) 2).putInt(7).putInt(76);
    raw.putInt(0);
    raw.position(56);
    raw.put("2026:01:02 03:04:05\0".getBytes(StandardCharsets.US_ASCII));
    raw.put((offset + "\0").getBytes(StandardCharsets.US_ASCII));
    raw.putInt(marker.hashCode());
    return raw.array();
  }

  private static void recoverBoundary(
      Context context,
      String runId,
      CameraPhotoPublisher.Boundary boundary,
      Set<String> ownedFolders,
      List<OwnedDatabase> databases)
      throws Exception {
    String suffix = boundary.name().toLowerCase(java.util.Locale.ROOT);
    String databaseName = "camera-ledger-check-" + runId + "-" + suffix + ".db";
    databases.add(new OwnedDatabase(databaseName, DatabaseRole.RECOVERY, boundary));
    String folderName = "LoupeSynthetic-" + runId + "-" + suffix;
    String relativeFolder = CameraPhotoPublisher.folder(folderName, false);
    ownedFolders.add(relativeFolder);
    byte[] bytes = jpegWithComment(0x731L + boundary.ordinal(), "CRASH000");
    CameraImportFile source =
        source(
            "usb:crash-fixture",
            "DCIM/100CAM/CRASH.JPG",
            bytes,
            "crash-" + suffix,
            1794738000L + boundary.ordinal());
    try (CameraImportLedger ledger = new CameraImportLedger(context, databaseName)) {
      File stagedDir = context.getCacheDir();
      try (CameraImportCopy.Prepared prepared =
          CameraImportCopy.prepare(stagedDir, source, out -> out.write(bytes), () -> false)) {
        boolean crashed = false;
        CameraPhotoPublisher publisher =
            new CameraPhotoPublisher(
                context,
                ledger,
                reached -> {
                  if (reached == boundary) throw new SimulatedProcessLoss();
                });
        try {
          publisher.publish(
              source,
              prepared.file,
              prepared.sourceSha256,
              "JPEG",
              relativeFolder,
              "synthetic-group-" + suffix,
              () -> false);
        } catch (SimulatedProcessLoss expected) {
          crashed = true;
        }
        require(crashed, "fault injection reached " + boundary);
      }
    }

    // Reopen the unique SQLite file to model process recreation, then recover journal + MediaStore.
    try (CameraImportLedger reopened = new CameraImportLedger(context, databaseName)) {
      CameraPhotoImporter importer = new CameraPhotoImporter(context, reopened);
      importer.recover(() -> false);
      require(reopened.pending().isEmpty(), "recovery closes pending journal at " + boundary);
      long expectedBeforeRetry = isAtOrAfterVerified(boundary) ? 1 : 0;
      require(
          reopened.contentCount() == expectedBeforeRetry,
          "recovery commits only verified/published states at " + boundary);
      require(
          reopened.receiptCount() == expectedBeforeRetry,
          "recovery saves receipt only at/after verified state " + boundary);
      require(
          countOwnedVisible(context, relativeFolder) == expectedBeforeRetry,
          "recovery exposes the expected public row at " + boundary);

      CameraPhotoImporter.Result retry =
          importPhoto(importer, source, bytes, folderName, false, true);
      require(retry.contentChecked, "retry verifies source contents at " + boundary);
      require(reopened.pending().isEmpty(), "retry leaves no pending journal at " + boundary);
      require(
          reopened.contentCount() == 1 && reopened.receiptCount() == 1,
          "retry converges to one content and receipt at " + boundary);
      require(
          countOwnedVisible(context, relativeFolder) == 1,
          "retry does not duplicate publication at " + boundary);
    }
  }

  private static boolean isAtOrAfterVerified(CameraPhotoPublisher.Boundary boundary) {
    return boundary == CameraPhotoPublisher.Boundary.FILE_VERIFIED
        || boundary == CameraPhotoPublisher.Boundary.PUBLISHED
        || boundary == CameraPhotoPublisher.Boundary.RECEIPT_SAVED;
  }

  private static CameraPhotoImporter.Result importPhoto(
      CameraPhotoImporter importer,
      CameraImportFile source,
      byte[] bytes,
      String folder,
      boolean stableSource,
      boolean verifyAll)
      throws IOException {
    return importer.importPhoto(
        source, out -> out.write(bytes), folder, stableSource, verifyAll, () -> false);
  }

  private static CameraImportFile source(
      String sourceId, String path, byte[] bytes, String stamp, long captureSeconds) {
    return new CameraImportFile(sourceId, path, bytes.length, stamp, captureSeconds);
  }

  private static byte[] jpegWithComment(long seed, String comment) throws IOException {
    if (comment.getBytes(StandardCharsets.US_ASCII).length != 8)
      throw new IllegalArgumentException("comment must be 8 bytes");
    Random random = new Random(seed);
    int width = 192;
    int height = 128;
    int[] pixels = new int[width * height];
    for (int i = 0; i < pixels.length; i++) {
      pixels[i] = 0xff000000 | random.nextInt(1 << 24);
    }
    Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    try {
      bitmap.setPixels(pixels, 0, width, 0, 0, width, height);
      ByteArrayOutputStream image = new ByteArrayOutputStream();
      if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 91, image))
        throw new IOException("JPEG fixture encode failed");
      byte[] jpeg = image.toByteArray();
      if (jpeg.length < 4
          || (jpeg[jpeg.length - 2] & 0xff) != 0xff
          || (jpeg[jpeg.length - 1] & 0xff) != 0xd9) {
        throw new IOException("JPEG fixture has no end marker");
      }
      ByteArrayOutputStream withComment = new ByteArrayOutputStream(jpeg.length + 12);
      withComment.write(jpeg, 0, jpeg.length - 2);
      withComment.write(new byte[] {(byte) 0xff, (byte) 0xfe, 0, 10});
      withComment.write(comment.getBytes(StandardCharsets.US_ASCII));
      withComment.write(jpeg, jpeg.length - 2, 2);
      return withComment.toByteArray();
    } finally {
      bitmap.recycle();
    }
  }

  private static String sha256(byte[] bytes) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    byte[] hash = digest.digest(bytes);
    StringBuilder out = new StringBuilder(hash.length * 2);
    for (byte value : hash) out.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
    return out.toString();
  }

  private static String syntheticHash(String value) throws Exception {
    return sha256(value.getBytes(StandardCharsets.UTF_8));
  }

  private static byte[] readMedia(Context context, Uri uri) throws IOException {
    try (java.io.InputStream input = context.getContentResolver().openInputStream(uri)) {
      if (input == null) throw new IOException("Could not read owned synthetic media");
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      byte[] buffer = new byte[8192];
      int count;
      while ((count = input.read(buffer)) != -1) bytes.write(buffer, 0, count);
      return bytes.toByteArray();
    }
  }

  private static long countOwnedVisible(Context context, String relativeFolder) throws IOException {
    Bundle args = new Bundle();
    args.putString(
        ContentResolver.QUERY_ARG_SQL_SELECTION,
        MediaStore.MediaColumns.RELATIVE_PATH
            + "=? AND "
            + MediaStore.MediaColumns.OWNER_PACKAGE_NAME
            + "=? AND "
            + MediaStore.MediaColumns.IS_PENDING
            + "=0");
    args.putStringArray(
        ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
        new String[] {relativeFolder, context.getPackageName()});
    try (Cursor cursor =
        context
            .getContentResolver()
            .query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                new String[] {MediaStore.MediaColumns._ID},
                args,
                null)) {
      if (cursor == null) throw new IOException("Could not query synthetic publication folder");
      return cursor.getCount();
    }
  }

  private static void cleanOwnedMedia(Context context, String folder) throws IOException {
    ContentResolver resolver = context.getContentResolver();
    Bundle args = new Bundle();
    args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
    args.putString(
        ContentResolver.QUERY_ARG_SQL_SELECTION,
        MediaStore.MediaColumns.RELATIVE_PATH
            + "=? AND "
            + MediaStore.MediaColumns.OWNER_PACKAGE_NAME
            + "=?");
    args.putStringArray(
        ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
        new String[] {folder, context.getPackageName()});
    List<Uri> candidates = new ArrayList<>();
    try (Cursor cursor =
        resolver.query(
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL),
            new String[] {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.VOLUME_NAME},
            args,
            null)) {
      if (cursor == null) throw new IOException("Could not find owned synthetic media for cleanup");
      while (cursor.moveToNext()) {
        candidates.add(MediaStore.Files.getContentUri(cursor.getString(1), cursor.getLong(0)));
      }
    }
    FixtureDiagnostic first = null;
    for (Uri uri : candidates) {
      try {
        deleteAfterOwnershipCheck(context, uri, folder);
      } catch (Exception | Error failure) {
        first = recordCleanup(first, new FixtureDiagnostic("cleanup=media-row", failure));
      }
    }
    if (first != null) throw first;
  }

  private static void deleteAfterOwnershipCheck(Context context, Uri uri, String expectedFolder)
      throws IOException {
    if (!"content".equals(uri.getScheme())
        || !"media".equals(uri.getAuthority())
        || !CameraImportHistoryPlan.validUri(uri.toString())
            && !OriMediaStore.filesUri(uri.toString())) {
      throw new IOException("Refusing to delete unexpected synthetic media URI");
    }
    Bundle args = new Bundle();
    args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
    try (Cursor cursor = context.getContentResolver().query(uri, MEDIA_FIELDS, args, null)) {
      if (cursor == null || cursor.getCount() != 1 || !cursor.moveToFirst()) {
        throw new IOException("Could not verify synthetic media URI before deletion");
      }
      String owner = cursor.getString(1);
      String folder = cursor.getString(2);
      if (!context.getPackageName().equals(owner) || !expectedFolder.equals(folder)) {
        throw new IOException("Synthetic media ownership/path mismatch; refusing deletion");
      }
    }
    if (context.getContentResolver().delete(uri, null, null) != 1) {
      throw new IOException("Could not delete verified synthetic media row");
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }

  private static final class SimulatedProcessLoss extends Error {
    private static final long serialVersionUID = 1L;
  }
}
