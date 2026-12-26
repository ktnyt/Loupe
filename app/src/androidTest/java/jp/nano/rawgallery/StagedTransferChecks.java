package jp.nano.rawgallery;

import static jp.nano.rawgallery.camera.StagedLedgerChecks.require;

import android.app.Instrumentation;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.BitmapFactory;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.provider.MediaStore;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import jp.nano.rawgallery.camera.CameraImportFile;
import jp.nano.rawgallery.camera.CameraImportLedger;
import jp.nano.rawgallery.camera.CameraPhotoPublisher;
import jp.nano.rawgallery.camera.HistoryDb;
import jp.nano.rawgallery.camera.StagedLedgerChecks;
import org.json.JSONObject;

final class StagedTransferChecks {
  static final String MODE = "camera-pilot-staged-transfer";
  private static final int COLOR = 0xff3489b3;

  static String run(Instrumentation instrumentation, String publicOriPath) throws Exception {
    Context context = instrumentation.getTargetContext();
    require(
        BuildConfig.DEBUG
            && ("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE))
            && context.getSystemService(UsbManager.class).getDeviceList().isEmpty(),
        "Staged transfer checks require a debug emulator with no physical USB devices");
    validatesAbsenceCursor();
    verifiesNullableCaptureWrites();
    String target = PhotoStorageChecks.secondaryVolume(context);
    for (var change : StagedLedgerChecks.ReadyOriRevisionPoint.values()) {
      try (var fixture = new PhotoStorageChecks.Fixture(context, target);
          var ledger = fixture.ledger()) {
        byte[] bytes = OriGalleryCaptureChecks.withoutCapture();
        var source = fixture.source("synthetic:", "READY.ORI", bytes);
        StagedLedgerChecks.verifyReadyOriRevision(
            fixture.isolatedContext(), ledger, target, fixture.path, source, bytes, change);
      }
    }
    try (var fixture = new PhotoStorageChecks.Fixture(context, target);
        var ledger = fixture.ledger()) {
      byte[] bytes = OriGalleryCaptureChecks.withoutCapture();
      var source = fixture.source("synthetic:", "READY-DATE.ORI", bytes);
      StagedLedgerChecks.rejectWrongReadyOriDate(
          fixture.isolatedContext(), ledger, PhotoStorage.PRIMARY, fixture.path, source, bytes);
    }
    PhotoStorageChecks.checkJournalUpgrades(context, target);
    checkOriOriginal(context, target, null);
    OriGalleryCaptureChecks.run(context, target);
    if (publicOriPath != null) checkOriOriginal(context, target, publicOriPath);
    for (var boundary :
        List.of(
            CameraPhotoPublisher.Boundary.FILE_VERIFIED,
            CameraPhotoPublisher.Boundary.PUBLISHED,
            CameraPhotoPublisher.Boundary.RECEIPT_SAVED)) {
      try (var fixture = new PhotoStorageChecks.Fixture(context, target)) {
        recoverPublication(fixture, boundary);
      }
    }
    try (var fixture = new PhotoStorageChecks.Fixture(context, target)) {
      rejectsChangedVerifiedTarget(fixture);
    }
    try (var fixture = new PhotoStorageChecks.Fixture(context, target)) {
      rechecksPublishedRevision(fixture);
    }
    for (var boundary : PhotoStorageChecks.BASE_MOVE_BOUNDARIES) {
      try (var fixture = new PhotoStorageChecks.Fixture(context, target)) {
        recoverMove(fixture, boundary);
      }
    }
    try (var fixture = new PhotoStorageChecks.Fixture(context, target);
        var ledger = fixture.ledger()) {
      byte[] prior = PhotoStorageChecks.jpeg(COLOR);
      byte[] incoming = PhotoStorageChecks.jpeg(0xffb13829);
      StagedLedgerChecks.defersOffline(
          fixture.isolatedContext(),
          ledger,
          target,
          fixture.id,
          fixture.source("sd-usb:", "PRIOR.JPG", prior),
          prior,
          fixture.source("sd-usb:", "INCOMING.JPG", incoming),
          incoming);
    }
    try (var fixture = new PhotoStorageChecks.Fixture(context, target);
        var ledger = fixture.ledger()) {
      byte[] expected = PhotoStorageChecks.jpeg(COLOR);
      byte[] wrong = Arrays.copyOf(expected, expected.length);
      wrong[wrong.length - 5] ^= 1;
      Uri corrupt = fixture.insert(target, "CHANGED.JPG", wrong);
      StagedLedgerChecks.requiresIntegrity(
          fixture.isolatedContext(),
          ledger,
          target,
          fixture.id,
          fixture.source("sd-usb:", "CHANGED.JPG", expected),
          expected,
          corrupt);
    }
    try (var fixture = new PhotoStorageChecks.Fixture(context, target)) {
      protectsAndRejectsMismatches(fixture);
    }
    try (var fixture = new PhotoStorageChecks.Fixture(context, target);
        var ledger = fixture.ledger()) {
      StagedLedgerChecks.rejectsCapacity(
          fixture.isolatedContext(),
          ledger,
          target,
          new CameraImportFile(
              "sd-usb:" + fixture.id, "DCIM/100CAM/TOO-LARGE.JPG", 1024, fixture.id, 0));
    }
    try (var fixture = new PhotoStorageChecks.Fixture(context, target)) {
      cancelsAndRejectsChangedTarget(fixture);
    }
    for (var interruptedAt :
        List.of(
            PhotoMove.Boundary.ATTACHED,
            PhotoMove.Boundary.VERIFIED,
            PhotoMove.Boundary.BEFORE_HISTORY_VERIFY,
            PhotoMove.Boundary.HISTORY_UPDATED)) {
      try (var fixture = new PhotoStorageChecks.Fixture(context, target)) {
        recoversPurgedPartialTarget(fixture, interruptedAt);
      }
    }
    for (boolean corrupt : List.of(false, true)) {
      try (var fixture = new PhotoStorageChecks.Fixture(context, target)) {
        resumesPartialCopy(fixture, corrupt);
      }
    }
    StagedLedgerChecks.requiresPositiveOfflineInventory();
    try (var fixture = new PhotoStorageChecks.Fixture(context, target);
        var ledger = fixture.ledger()) {
      byte[] prior = PhotoStorageChecks.jpeg(COLOR);
      Uri verified = fixture.insert(PhotoStorage.PRIMARY, "LEGACY-RETRY.JPG", prior);
      StagedLedgerChecks.preservesStorageRetry(
          fixture.isolatedContext(),
          ledger,
          fixture.source("wifi:", "LEGACY-RETRY.JPG", prior),
          prior,
          verified);
    }
    StagedReadSafetyChecks.run(instrumentation, target);
    StagedSafChecks.run(instrumentation, target);
    return "PASS staged transfer: pending RAW excluded from active SAF gallery and cached reads,"
        + " old index refreshed; deterministic same-row READY reproof, bounded churn, stale"
        + " pin, integrity and restart; publication/outbox restart, every move interruption,"
        + " ORI identity/bytes/export, retained reference, offline receipt,"
        + " capacity/cancellation, changed VERIFIED and published targets, and manual batch"
        + " isolation"
        + (publicOriPath == null
            ? ""
            : "; verified public E-M5 Mark II original and embedded preview");
  }

  private static void checkOriOriginal(Context context, String target, String publicOriPath)
      throws Exception {
    String folder = UUID.randomUUID().toString();
    boolean publicFixture = publicOriPath != null;
    byte[] bytes =
        publicFixture
            ? CameraImportLedgerChecks.readPublicOri(publicOriPath)
            : CameraImportLedgerChecks.olympusRaw("   :  ", folder);
    try (var fixture = new PhotoStorageChecks.Fixture(context, target, folder + "-RAW");
        var ledger = fixture.ledger();
        var history = fixture.history()) {
      Context isolated = fixture.isolatedContext();
      var source = fixture.source("sd-usb:", "STAGED.ORI", bytes);
      if (!publicFixture) {
        StagedLedgerChecks.rejectAlteredOri(isolated, ledger, target, fixture.path, source, bytes);
        require(
            fixture.rows(PhotoStorage.PRIMARY).isEmpty() && fixture.rows(target).isEmpty(),
            "Reject altered ORI before allocating any provider row");
      }
      Uri original =
          StagedLedgerChecks.importOri(isolated, ledger, fixture.secondary, folder, source, bytes);
      long capture = CameraImportLedgerChecks.oriCapture(ledger, original);
      CameraImportLedgerChecks.assertOriPublication(isolated, original, bytes, capture);
      var item = ledger.stagedTransfers().get(0);
      require(
          item.storedSha().equals(StagedLedgerChecks.hash(bytes)) && item.bytes() == bytes.length,
          "ORI outbox keeps the exact length and SHA-256");
      try (var mover =
              new PhotoMove(
                  isolated, ledger, history, new PhotoMoveStore(isolated, true), point -> {});
          var journal = new PhotoMoveStore(isolated, true)) {
        mover.prepareStaged(item, () -> true);
        require(mover.run(() -> false, batch -> {}).done() == 1, "Complete staged ORI transfer");
        ledger.acknowledgeStaged(item);
        journal.finish();
      }
      Uri relocated = Uri.parse(ledger.known(source).uri);
      require(
          target.equals(PhotoStorage.volumeOf(relocated))
              && fixture.rows(PhotoStorage.PRIMARY).isEmpty(),
          "Verified ORI moved to the pinned external volume");
      require(
          CameraImportLedgerChecks.oriCapture(ledger, relocated) == capture,
          "External transfer keeps the logical capture timestamp");
      CameraImportLedgerChecks.assertOriPublication(isolated, relocated, bytes, capture);
      if (publicFixture) {
        CameraImportLedgerChecks.rescanOri(isolated, relocated);
        CameraImportLedgerChecks.assertOriPublication(isolated, relocated, bytes, capture);
      }
      require(
          !StagedLedgerChecks.importOriResult(
                      isolated, ledger, fixture.secondary, folder, source, bytes)
                  .imported
              && ledger.receiptCount() == 1,
          "Rereading the same ORI adds no duplicate after relocation");
      var repository = new PhotoRepository(isolated);
      var photo = fixture.photo(relocated);
      if (publicFixture) {
        try (var archive = new ArchiveStore(isolated)) {
          var metadata = archive.inspectMetadata(photo);
          var ordered = new java.util.ArrayList<>(List.of(photo));
          var inspected = java.util.Map.of(ArchiveStore.key(photo), metadata);
          OriGalleryCapture.apply(
              isolated,
              ordered,
              inspected,
              java.util.Set.of(),
              OriGalleryCapture.candidates(ledger, ordered),
              java.util.Map.of(),
              OriGalleryCapture.Previous.parse(null),
              () -> false,
              () -> {
                throw new AssertionError("ORI with a parsed EXIF date must not hash the original");
              });
          GalleryIndex.orderByCapture(ordered, inspected);
          require(
              metadata.taken > 0 && ordered.get(0).taken == metadata.taken,
              "Gallery ordering reads the public ORI's captured time from unchanged metadata");
        }
        var preview = repository.sourcePreview(photo);
        var bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(preview.file.getPath(), bounds);
        require(
            preview.width == 3200
                && preview.height == 2400
                && bounds.outWidth == 3200
                && bounds.outHeight == 2400,
            "Public ORI has the expected decodable embedded JPEG");
      }
      var result = new SharePreparation(isolated, repository).prepare(List.of(photo), true);
      var export = result.files.get(0);
      try {
        require(
            export.getName().endsWith(".ori")
                && "image/x-olympus-orf".equals(result.mimeType)
                && Arrays.equals(bytes, Files.readAllBytes(export.toPath())),
            "Original-format ORI export retains extension, MIME and bytes");
      } finally {
        require(export.delete(), "Remove isolated ORI export");
      }
    }
  }

  private static void verifiesNullableCaptureWrites() {
    var values = new ContentValues();
    PhotoMove.putCaptureDate(values, 0, false, true);
    require(
        !values.containsKey(MediaStore.MediaColumns.DATE_TAKEN),
        "Unknown ORI date stays nullable on providers retaining supplied values");
    long capture = 1_767_326_645_000L;
    PhotoMove.putCaptureDate(values, capture, true, true);
    require(
        values.getAsLong(MediaStore.MediaColumns.DATE_TAKEN) == capture,
        "Known ORI capture can be retained by the provider");
    values.clear();
    PhotoMove.putCaptureDate(values, 0, false, false);
    require(
        values.getAsLong(MediaStore.MediaColumns.DATE_TAKEN) == 0,
        "Existing image move retains its capture write behavior");
  }

  private static void validatesAbsenceCursor() throws Exception {
    var projection = PhotoMove.class.getDeclaredField("COLUMNS");
    projection.setAccessible(true);
    String[] columns = (String[]) projection.get(null);
    try (var empty = new android.database.MatrixCursor(columns)) {
      require(
          !PhotoMove.moveToOnlyMediaRow(empty, PhotoMoveState.FailureReason.TARGET_PIN),
          "Complete zero-row lookup proves absence");
    }
    for (boolean isSource : List.of(false, true)) {
      PhotoMoveState.FailureReason reason =
          isSource
              ? PhotoMoveState.FailureReason.SOURCE_IDENTITY
              : PhotoMoveState.FailureReason.TARGET_PIN;
      try (var incomplete = new android.database.MatrixCursor(new String[] {"_id"})) {
        rejectsAbsenceProof(incomplete, reason);
      }
      try (var loading = new android.database.MatrixCursor(columns)) {
        var extras = new android.os.Bundle();
        extras.putBoolean(android.provider.DocumentsContract.EXTRA_LOADING, true);
        loading.setExtras(extras);
        rejectsAbsenceProof(loading, reason);
      }
      try (var contradictory =
          new android.database.MatrixCursor(columns) {
            @Override
            public int getCount() {
              return 1;
            }

            @Override
            public boolean onMove(int previous, int next) {
              return false;
            }
          }) {
        rejectsAbsenceProof(contradictory, reason);
      }
    }
  }

  private static void rejectsAbsenceProof(
      android.database.Cursor partial, PhotoMoveState.FailureReason reason) throws IOException {
    try {
      PhotoMove.moveToOnlyMediaRow(partial, reason);
      require(false, "Incomplete or contradictory lookup cannot authorize staged absence");
    } catch (PhotoMove.Failure expected) {
      require(expected.reason.equals(reason.code()), "Keep the staged lookup failure reason");
    }
  }

  private static void recoverPublication(
      PhotoStorageChecks.Fixture fixture, CameraPhotoPublisher.Boundary boundary) throws Exception {
    Context context = fixture.isolatedContext();
    byte[] bytes = PhotoStorageChecks.jpeg(COLOR);
    var source = fixture.source("sd-usb:", "RESTART.JPG", bytes);
    try (var ledger = fixture.ledger()) {
      StagedLedgerChecks.publishInterrupted(
          context, ledger, fixture.secondary, fixture.path, source, bytes, boundary);
      boolean committed = boundary == CameraPhotoPublisher.Boundary.RECEIPT_SAVED;
      require(
          ledger.stagedCounts().pending() == (committed ? 1 : 0)
              && ledger.receiptCount() == (committed ? 1 : 0),
          "Receipt and queue must commit together");
      if (boundary == CameraPhotoPublisher.Boundary.PUBLISHED) {
        Uri visible = Uri.parse(ledger.pending().get(0).uri);
        var listed = fixture.photo(visible);
        try (var history = fixture.history();
            var reader =
                new PhotoMove(context, ledger, history, new PhotoMoveStore(context), b -> {})) {
          try {
            reader.stagedRead(listed);
            require(false, "Visible publication without a committed outbox must fail closed");
          } catch (PhotoMove.Failure expected) {
            require(
                PhotoMoveState.FailureReason.SOURCE_IDENTITY.code().equals(expected.reason),
                "Visible but uncommitted publication cannot fall back to ordinary reads");
          }
        }
      }
    }
    try (var reopened = fixture.ledger()) {
      CameraPhotoPublisher.recoverStaged(context, reopened, () -> false);
      CameraPhotoPublisher.recoverStaged(context, reopened, () -> false);
      require(
          reopened.pending().isEmpty()
              && reopened.stagedCounts().pending() == 1
              && reopened.receiptCount() == 1,
          "Restart restores exactly one committed staged item");
      var work = reopened.stagedTransfers().get(0);
      require(
          work.sourceKey().equals(source.sourceKey())
              && work.volume().equals(fixture.secondary)
              && work.storedSha().equals(StagedLedgerChecks.hash(bytes))
              && work.bytes() == bytes.length
              && "feed-face".equals(work.sourceVolume())
              && work.epoch() != null
              && PhotoStorage.PRIMARY.equals(PhotoStorage.volumeOf(Uri.parse(work.sourceUri())))
              && Arrays.equals(fixture.read(Uri.parse(work.sourceUri())), bytes),
          "Durable receipt binds internal original and its pinned target");
    }
  }

  private static void recoverMove(PhotoStorageChecks.Fixture fixture, PhotoMove.Boundary boundary)
      throws Exception {
    Context context = fixture.isolatedContext();
    byte[] bytes = PhotoStorageChecks.jpeg(COLOR);
    var source = fixture.source("sd-usb:", "MOVE.JPG", bytes);
    try (var ledger = fixture.ledger();
        var history = fixture.history()) {
      Uri origin =
          StagedLedgerChecks.stage(context, ledger, fixture.secondary, fixture.path, source, bytes);
      var item = ledger.stagedTransfers().get(0);
      var retained = fixture.photo(origin);
      try (var mover =
          new PhotoMove(
              context,
              ledger,
              history,
              new PhotoMoveStore(context, true),
              point -> {
                if (point == boundary) throw new SimulatedStop();
              })) {
        mover.prepareStaged(item, () -> true);
        long started = SystemClock.elapsedRealtime();
        try {
          mover.run(() -> false, batch -> {});
          throw new AssertionError("Expected interruption at " + boundary);
        } catch (SimulatedStop expected) {
          require(
              ledger.stagedCounts().pending() == 1, "Queue must stay durable during interruption");
        } catch (IOException | RuntimeException | AssertionError failure) {
          failure.addSuppressed(
              recoveryDiagnostic(
                  "initial", boundary, started, fixture, ledger, origin, bytes, mover));
          throw failure;
        }
      }
      if (boundary != PhotoMove.Boundary.DELETED) {
        require(
            Arrays.equals(bytes, fixture.read(origin)),
            "Source remains exact before final deletion: " + boundary);
        require(
            new PhotoRepository(context)
                    .scan("すべて").stream().filter(photo -> fixture.path.equals(photo.folder)).count()
                == 1,
            "Exactly one visible album item while transfer recovers: " + boundary);
      }
      if (boundary == PhotoMove.Boundary.PUBLISHED || boundary == PhotoMove.Boundary.REMAPPED)
        refusesFalseAbsence(fixture, ledger, history, item, source, origin, bytes, boundary);
      try (var mover =
              new PhotoMove(
                  context, ledger, history, new PhotoMoveStore(context, true), point -> {});
          var journal = new PhotoMoveStore(context, true)) {
        mover.prepareStaged(item, () -> true);
        long started = SystemClock.elapsedRealtime();
        try {
          require(
              mover.run(() -> false, batch -> {}).done() == 1 && journal.next() == null,
              "Staged journal reaches DONE after " + boundary);
        } catch (IOException | RuntimeException | AssertionError failure) {
          failure.addSuppressed(
              recoveryDiagnostic(
                  "resume", boundary, started, fixture, ledger, origin, bytes, mover));
          throw failure;
        }
        Uri target = Uri.parse(ledger.known(source).uri);
        require(
            fixture.secondary.equals(PhotoStorage.volumeOf(target))
                && Arrays.equals(bytes, fixture.read(target))
                && fixture.rows(PhotoStorage.PRIMARY).isEmpty()
                && fixture.rows(fixture.secondary).size() == 1,
            "Only the verified replacement survives");
        try (var oldReference = PhotoRepository.original(context, retained)) {
          require(
              Arrays.equals(bytes, oldReference.readAllBytes()),
              "Retained reference resolves exact bytes");
        }
        var replacement = fixture.photo(target);
        require(
            retained.folder.equals(replacement.folder)
                && ArchiveStore.key(retained).equals(ArchiveStore.key(replacement))
                && TagStore.source(retained).equals(TagStore.source(replacement)),
            "Album, archive and tag identity must survive relocation");
        ledger.acknowledgeStaged(item);
        ledger.acknowledgeStaged(item);
        require(
            ledger.stagedCounts().pending() == 0 && ledger.stagedCounts().moved() == 1,
            "Acknowledgement is idempotent");
        journal.finish();
      }
    }
  }

  private static RecoveryDiagnostic recoveryDiagnostic(
      String phase,
      PhotoMove.Boundary boundary,
      long started,
      PhotoStorageChecks.Fixture fixture,
      CameraImportLedger ledger,
      Uri origin,
      byte[] bytes,
      PhotoMove mover) {
    long wallMs = System.currentTimeMillis();
    long elapsedMs = SystemClock.elapsedRealtime() - started;
    String sourceBytes = "unknown";
    try {
      sourceBytes = Arrays.equals(bytes, fixture.read(origin)) ? "intact" : "changed";
    } catch (IOException | RuntimeException unavailable) {
      // Keep the original failure and report only the probe's availability.
    }
    String pending = "unknown";
    String moved = "unknown";
    try {
      var counts = ledger.stagedCounts();
      pending = Integer.toString(counts.pending());
      moved = Integer.toString(counts.moved());
    } catch (RuntimeException unavailable) {
      // The ledger may not be readable after the original failure.
    }
    String stage = "unknown";
    try (var journal = new PhotoMoveStore(fixture.isolatedContext(), true)) {
      var item = journal.next();
      stage = item == null ? "none" : Integer.toString(item.stage());
    } catch (RuntimeException unavailable) {
      // The journal may not be readable after the original failure.
    }
    return new RecoveryDiagnostic(
        "phase="
            + phase
            + " boundary="
            + boundary.name()
            + " wall_ms="
            + wallMs
            + " elapsed_ms="
            + elapsedMs
            + " source_bytes="
            + sourceBytes
            + " pending="
            + pending
            + " moved="
            + moved
            + " journal_stage="
            + stage
            + " target="
            + mover.targetDiagnostic());
  }

  static final class RecoveryDiagnostic extends Exception {
    final String detail;

    private RecoveryDiagnostic(String detail) {
      super(null, null, false, false);
      this.detail = detail;
    }
  }

  private static void rejectsChangedVerifiedTarget(PhotoStorageChecks.Fixture fixture)
      throws Exception {
    Context context = fixture.isolatedContext();
    byte[] bytes = PhotoStorageChecks.jpeg(COLOR);
    var source = fixture.source("sd-usb:", "STALE-VERIFIED.JPG", bytes);
    try (var ledger = fixture.ledger();
        var history = fixture.history();
        var journal = new PhotoMoveStore(context, true)) {
      Uri origin =
          StagedLedgerChecks.stage(context, ledger, fixture.secondary, fixture.path, source, bytes);
      var transfer = ledger.stagedTransfers().get(0);
      try (var mover =
          new PhotoMove(
              context,
              ledger,
              history,
              new PhotoMoveStore(context, true),
              point -> {
                if (point == PhotoMove.Boundary.VERIFIED) throw new SimulatedStop();
              })) {
        mover.prepareStaged(transfer, () -> true);
        try {
          mover.run(() -> false, batch -> {});
          throw new AssertionError("Expected interruption at VERIFIED");
        } catch (SimulatedStop expected) {
          require(journal.next().stage() == PhotoMoveState.VERIFIED, "Keep the VERIFIED target");
        }
      }
      var verified = journal.next();
      Uri target = Uri.parse(verified.target());
      require(fixture.row(target).pending(), "VERIFIED target is still pending");
      // Only the second query sees the simulated provider change. Leave the actual row untouched.
      var opened = new AtomicBoolean();
      long duringRead = OperationTimeline.id();
      try (var mover =
          new PhotoMove(
              context,
              ledger,
              history,
              new PhotoMoveStore(context, true),
              point -> {},
              uri -> {
                if (uri.equals(MediaStore.setRequireOriginal(target))) opened.set(true);
                return fixture.resolver.openInputStream(uri);
              },
              fixture.resolver::openFileDescriptor,
              () -> {},
              (uri, columns, args) -> {
                var rows = fixture.resolver.query(uri, columns, args, null);
                if (rows == null || !opened.get() || !uri.equals(target)) return rows;
                return new android.database.CursorWrapper(rows) {
                  @Override
                  public long getLong(int index) {
                    long stored = super.getLong(index);
                    return MediaStore.MediaColumns.DATE_MODIFIED.equals(getColumnName(index))
                        ? stored + 1
                        : stored;
                  }
                };
              })) {
        mover.prepareStaged(transfer, () -> true);
        try {
          mover.run(() -> false, batch -> {}, duringRead);
          throw new AssertionError("Accepted a target changed during readback");
        } catch (PhotoMove.Failure expected) {
          require(
              opened.get()
                  && PhotoMoveState.FailureReason.TARGET_PIN.code().equals(expected.reason)
                  && mover.targetDiagnostic().contains("date_modified"),
              "Changed timestamp during readback must block publication");
        }
      }
      require(
          verified.equals(journal.next())
              && fixture.row(target).pending()
              && Arrays.equals(bytes, fixture.read(origin))
              && ledger.stagedCounts().pending() == 1,
          "Readback mismatch preserves the pending journal and original");
      verifyChangedTargetExport(
          context, duringRead, PhotoMoveState.VERIFIED, "READBACK_CHANGED", "date_modified");
      // A different saved revision models a stale pin without racing MediaProvider scans.
      var pin = verified.targetPin();
      String staleVersion = pin.version().replaceFirst("^[^\n]+", "SAVED-STALE-TARGET.JPG");
      journal.verified(
          verified, verified.sha(), pin.verified(pin.generationModified(), staleVersion));
      var stale = journal.next();
      long trace = OperationTimeline.id();
      try (var mover =
          new PhotoMove(context, ledger, history, new PhotoMoveStore(context, true), point -> {})) {
        mover.prepareStaged(transfer, () -> true);
        try {
          mover.run(() -> false, batch -> {}, trace);
          throw new AssertionError("Expected refusal for the changed VERIFIED target revision");
        } catch (PhotoMove.Failure expected) {
          require(
              PhotoMoveState.FailureReason.TARGET_PIN.code().equals(expected.reason)
                  && mover.targetDiagnostic().startsWith("REVISION_MISMATCH:"),
              "The refusal identifies the mismatched target pin and records a diagnostic");
        }
      }
      require(
          Arrays.equals(bytes, fixture.read(origin))
              && ledger.stagedCounts().pending() == 1
              && ledger.stagedCounts().moved() == 0
              && origin.toString().equals(ledger.known(source).uri),
          "A changed VERIFIED target preserves the exact original and pending receipt");
      require(
          stale.equals(journal.next()) && fixture.row(target).pending(),
          "A changed VERIFIED target remains pending with no journal advancement");
      verifyChangedTargetExport(
          context, trace, PhotoMoveState.VERIFIED, "REVISION_MISMATCH", "display_name");
    }
  }

  private static void rechecksPublishedRevision(PhotoStorageChecks.Fixture fixture)
      throws Exception {
    Context context = fixture.isolatedContext();
    byte[] bytes = PhotoStorageChecks.jpeg(COLOR);
    var source = fixture.source("sd-usb:", "PUBLISHED-REVISION.JPG", bytes);
    try (var ledger = fixture.ledger();
        var history = fixture.history();
        var journal = new PhotoMoveStore(context, true)) {
      Uri origin =
          StagedLedgerChecks.stage(context, ledger, fixture.secondary, fixture.path, source, bytes);
      var transfer = ledger.stagedTransfers().get(0);
      try (var mover =
          new PhotoMove(
              context,
              ledger,
              history,
              new PhotoMoveStore(context, true),
              boundary -> {
                if (boundary == PhotoMove.Boundary.BEFORE_HISTORY_VERIFY) throw new SimulatedStop();
              })) {
        mover.prepareStaged(transfer, () -> true);
        try {
          mover.run(() -> false, batch -> {});
          throw new AssertionError("Expected interruption before published readback");
        } catch (SimulatedStop expected) {
          require(journal.next().stage() == PhotoMoveState.UPDATING_HISTORY, "Published pin saved");
        }
      }
      var published = journal.next();
      var pin = published.targetPin();
      Uri target = Uri.parse(published.target());
      require(!fixture.row(target).pending(), "The target is already published");
      long prior = pin.generationModified() - 1;
      require(prior >= pin.generationAdded(), "Publication advanced the pending generation");
      String previous = pin.version().substring(0, pin.version().lastIndexOf('\n') + 1) + prior;
      journal.updatingHistory(
          published,
          published.identity(),
          pin.verified(prior, previous.replaceFirst("^[^\n]+", "DIFFERENT.JPG")));
      var changed = journal.next();
      long trace = OperationTimeline.id();
      try (var mover =
          new PhotoMove(context, ledger, history, new PhotoMoveStore(context, true), point -> {})) {
        mover.prepareStaged(transfer, () -> true);
        try {
          mover.run(() -> false, batch -> {}, trace);
          throw new AssertionError("Accepted a changed published name with a new generation");
        } catch (PhotoMove.Failure expected) {
          require(
              PhotoMoveState.FailureReason.TARGET_PIN.code().equals(expected.reason)
                  && changed.equals(journal.next())
                  && origin.toString().equals(ledger.known(source).uri)
                  && Arrays.equals(bytes, fixture.read(origin))
                  && Arrays.equals(bytes, fixture.read(target)),
              "Changed published metadata keeps both copies and the unmodified receipt");
        }
      }
      verifyChangedTargetExport(
          context, trace, PhotoMoveState.UPDATING_HISTORY, "REVISION_MISMATCH", "display_name");
      journal.updatingHistory(published, published.identity(), pin.verified(prior, previous));
      var earlier = journal.next();
      byte[] corrupt = bytes.clone();
      corrupt[corrupt.length - 5] ^= 1;
      try (var mover =
          new PhotoMove(
              context,
              ledger,
              history,
              new PhotoMoveStore(context, true),
              point -> {},
              uri ->
                  uri.equals(MediaStore.setRequireOriginal(target))
                      ? new ByteArrayInputStream(corrupt)
                      : fixture.resolver.openInputStream(uri))) {
        mover.prepareStaged(transfer, () -> true);
        try {
          mover.run(() -> false, batch -> {});
          throw new AssertionError("Accepted different bytes with generation-only metadata drift");
        } catch (PhotoMove.Failure expected) {
          require(
              PhotoMoveState.FailureReason.SHA_MISMATCH.code().equals(expected.reason)
                  && earlier.equals(journal.next())
                  && origin.toString().equals(ledger.known(source).uri)
                  && Arrays.equals(bytes, fixture.read(origin)),
              "Full readback must match before refreshing the published revision");
        }
      }
      try (var mover =
          new PhotoMove(context, ledger, history, new PhotoMoveStore(context, true), point -> {})) {
        mover.prepareStaged(transfer, () -> true);
        require(
            mover.run(() -> false, batch -> {}).done() == 1
                && journal.next() == null
                && target.toString().equals(ledger.known(source).uri)
                && fixture.rows(PhotoStorage.PRIMARY).isEmpty()
                && fixture.rows(fixture.secondary).size() == 1
                && Arrays.equals(bytes, fixture.read(target)),
            "Generation-only recovery verifies both files and reuses the exact published row");
      }
    }
  }

  private static void verifyChangedTargetExport(
      Context context, long trace, int stage, String label, String field) throws Exception {
    String timeline =
        DiagnosticExportChecks.unzip(DiagnosticExport.capture(context)).get(OperationTimeline.FILE);
    require(timeline != null, "The ZIP contains the transfer timeline");
    boolean found = false;
    for (String line : timeline.split("\n")) {
      var row = new JSONObject(line);
      if (row.getLong("request") != trace
          || !"MOVE_TARGET_DIAGNOSTIC".equals(row.optString("point"))) continue;
      require(
          !found
              && label.equals(row.getString("label"))
              && row.getInt("stage") == stage
              && row.getJSONArray("fields").toString().contains(JSONObject.quote(field)),
          "The ZIP gives the failing stage and changed field for the real move request");
      found = true;
    }
    require(found, "The ZIP contains the target refusal for the real move request");
  }

  private static void refusesFalseAbsence(
      PhotoStorageChecks.Fixture fixture,
      CameraImportLedger ledger,
      HistoryDb history,
      CameraImportLedger.StagedTransfer transfer,
      CameraImportFile source,
      Uri origin,
      byte[] bytes,
      PhotoMove.Boundary interruptedAt)
      throws Exception {
    Context context = fixture.isolatedContext();
    try (var journal = new PhotoMoveStore(context, true)) {
      var before = journal.next();
      Uri target = Uri.parse(before.target());
      String receipt = ledger.known(source).uri;
      boolean remapped = interruptedAt == PhotoMove.Boundary.REMAPPED;
      require(
          fixture.rows(fixture.secondary).size() == 1 && !fixture.row(target).pending(),
          "Recovery fixture already has exactly one published target");
      var queried = new AtomicBoolean();
      PhotoMove.MediaQuery incomplete =
          (uri, columns, args) -> {
            if (!uri.equals(remapped ? origin : target))
              return fixture.resolver.query(uri, columns, args, null);
            queried.set(true);
            if (remapped) {
              return new android.database.MatrixCursor(columns) {
                @Override
                public int getCount() {
                  return 1;
                }

                @Override
                public boolean onMove(int previous, int next) {
                  return false;
                }
              };
            }
            var loading = new android.database.MatrixCursor(columns);
            var extras = new android.os.Bundle();
            extras.putBoolean(android.provider.DocumentsContract.EXTRA_LOADING, true);
            loading.setExtras(extras);
            return loading;
          };
      try (var mover =
          new PhotoMove(
              context,
              ledger,
              history,
              new PhotoMoveStore(context, true),
              point -> {},
              fixture.resolver::openInputStream,
              fixture.resolver::openFileDescriptor,
              () -> {},
              incomplete)) {
        mover.prepareStaged(transfer, () -> true);
        try {
          mover.run(() -> false, batch -> {});
          require(false, "An incomplete exact lookup must stop move recovery");
        } catch (PhotoMove.Failure expected) {
          var reason =
              remapped
                  ? PhotoMoveState.FailureReason.SOURCE_IDENTITY
                  : PhotoMoveState.FailureReason.TARGET_PIN;
          require(
              expected.reason.equals(reason.code()) && queried.get(),
              "Use the injected, incomplete lookup at the intended recovery boundary");
        }
      }
      require(
          before.equals(journal.next())
              && journal.batch().done() == 0
              && ledger.stagedCounts().pending() == 1
              && receipt.equals(ledger.known(source).uri)
              && fixture.rows(fixture.secondary).size() == 1
              && Arrays.equals(bytes, fixture.read(target))
              && Arrays.equals(bytes, fixture.read(origin)),
          "Incomplete evidence preserves the queued receipt and both exact physical rows");
    }
  }

  private static void protectsAndRejectsMismatches(PhotoStorageChecks.Fixture fixture)
      throws Exception {
    Context context = fixture.isolatedContext();
    byte[] staged = PhotoStorageChecks.jpeg(COLOR);
    byte[] manual = PhotoStorageChecks.jpeg(0xffad552b);
    var source = fixture.source("sd-usb:", "STAGED.JPG", staged);
    var old = fixture.source("wifi:", "MANUAL.JPG", manual);
    try (var ledger = fixture.ledger();
        var history = fixture.history();
        var stagedJournal = new PhotoMoveStore(context, true);
        var mover =
            new PhotoMove(
                context, ledger, history, new PhotoMoveStore(context, true), point -> {});
        var manualMover =
            new PhotoMove(context, ledger, history, new PhotoMoveStore(context), point -> {})) {
      Uri origin =
          StagedLedgerChecks.stage(
              context, ledger, fixture.secondary, fixture.path, source, staged);
      Uri manualUri = fixture.insert(PhotoStorage.PRIMARY, "MANUAL.JPG", manual);
      String manualHash = StagedLedgerChecks.hash(manual);
      ledger.adopt(
          old, manualHash, manualHash, manual.length, manualUri.toString(), "JPEG", "fixture");
      require(
          ledger.protectsStagedPhoto(origin.toString()),
          "Waiting original is protected before a move journal exists");
      require(
          PhotoStorage.select(context, fixture.secondary), "Set a scoped manual move destination");
      var plan = manualMover.plan(fixture.secondary);
      require(
          plan.items().size() == 1 && plan.items().get(0).source().equals(manualUri.toString()),
          "Manual planner excludes staged original and keeps unrelated item");
      manualMover.begin(plan);
      var item = ledger.stagedTransfers().get(0);
      try {
        mover.prepareStaged(item, () -> false);
        throw new AssertionError("Wrong target accepted");
      } catch (PhotoMove.Failure expected) {
        require(
            stagedJournal.batch() == null && fixture.rows(fixture.secondary).isEmpty(),
            "Wrong target must never receive an allocation");
      }
      ContentValues changed = new ContentValues();
      changed.put(MediaStore.MediaColumns.DISPLAY_NAME, "STAGED-RENAMED.JPG");
      require(
          fixture.resolver.update(origin, changed, null, null) == 1,
          "Change only generated original revision");
      try {
        mover.prepareStaged(item, () -> true);
        throw new AssertionError("Changed origin revision accepted");
      } catch (PhotoMove.Failure expected) {
        require(
            ledger.stagedCounts().pending() == 1
                && manualMover.batch().total() == 1
                && fixture.rows(fixture.secondary).isEmpty()
                && Arrays.equals(staged, fixture.read(origin)),
            "Changed origin keeps its bytes, receipt and separate manual batch");
      }
    }
  }

  private static void cancelsAndRejectsChangedTarget(PhotoStorageChecks.Fixture fixture)
      throws Exception {
    Context context = fixture.isolatedContext();
    byte[] bytes = PhotoStorageChecks.jpeg(COLOR);
    var cancelled = new AtomicBoolean();
    try (var ledger = fixture.ledger();
        var history = fixture.history();
        var journal = new PhotoMoveStore(context, true)) {
      Uri origin =
          StagedLedgerChecks.stage(
              context,
              ledger,
              fixture.secondary,
              fixture.path,
              fixture.source("sd-usb:", "CANCELLED.JPG", bytes),
              bytes);
      var item = ledger.stagedTransfers().get(0);
      try (var mover =
          new PhotoMove(
              context,
              ledger,
              history,
              new PhotoMoveStore(context, true),
              boundary -> {
                if (boundary == PhotoMove.Boundary.COPIED) cancelled.set(true);
              })) {
        mover.prepareStaged(item, () -> true);
        try {
          mover.run(cancelled::get, batch -> {});
          throw new AssertionError("Transfer ignored cancellation");
        } catch (InterruptedIOException expected) {
          require(
              journal.next().stage() == PhotoMoveState.COPYING
                  && Arrays.equals(bytes, fixture.read(origin)),
              "Cancellation preserves the source and a resumable exact pending target");
        }
      }
      try (var mover =
          new PhotoMove(
              context,
              ledger,
              history,
              new PhotoMoveStore(context, true),
              boundary -> {
                if (boundary != PhotoMove.Boundary.BEFORE_SOURCE_DELETE) return;
                ContentValues unrelatedRevision = new ContentValues();
                unrelatedRevision.put(MediaStore.MediaColumns.DISPLAY_NAME, "TARGET-RENAMED.JPG");
                require(
                    fixture.resolver.update(
                            Uri.parse(journal.next().target()), unrelatedRevision, null, null)
                        == 1,
                    "Change generated target row");
              })) {
        mover.prepareStaged(item, () -> true);
        try {
          mover.run(() -> false, batch -> {});
          throw new AssertionError("Source deletion followed a changed target witness");
        } catch (PhotoMove.Failure expected) {
          require(
              ledger.stagedCounts().pending() == 1 && Arrays.equals(bytes, fixture.read(origin)),
              "Changed target retains the exact original and queue");
        }
      }
    }
  }

  private static void recoversPurgedPartialTarget(
      PhotoStorageChecks.Fixture fixture, PhotoMove.Boundary interruptedAt) throws Exception {
    Context context = fixture.isolatedContext();
    byte[] bytes = PhotoStorageChecks.jpeg(COLOR);
    try (var ledger = fixture.ledger();
        var history = fixture.history();
        var journal = new PhotoMoveStore(context, true)) {
      var source = fixture.source("sd-usb:", "RECOPY.JPG", bytes);
      Uri origin =
          StagedLedgerChecks.stage(context, ledger, fixture.secondary, fixture.path, source, bytes);
      var item = ledger.stagedTransfers().get(0);
      try (var mover =
          new PhotoMove(
              context,
              ledger,
              history,
              new PhotoMoveStore(context, true),
              boundary -> {
                if (boundary == interruptedAt) throw new SimulatedStop();
              })) {
        mover.prepareStaged(item, () -> true);
        try {
          mover.run(() -> false, batch -> {});
          throw new AssertionError("Expected interruption before remapping");
        } catch (SimulatedStop expected) {
          var before = journal.next();
          Uri target = Uri.parse(before.target());
          var partial = fixture.row(target);
          int stage =
              switch (interruptedAt) {
                case ATTACHED -> PhotoMoveState.COPYING;
                case VERIFIED -> PhotoMoveState.VERIFIED;
                default -> PhotoMoveState.UPDATING_HISTORY;
              };
          require(
              partial.pending() == (stage != PhotoMoveState.UPDATING_HISTORY)
                  && before.stage() == stage,
              "Expected target before simulated loss");
          if (interruptedAt == PhotoMove.Boundary.BEFORE_HISTORY_VERIFY) {
            refusesFalseAbsence(
                fixture, ledger, history, item, source, origin, bytes, interruptedAt);
            for (String diagnostic :
                List.of("TARGET_RECORD_CONFLICT", "TARGET_FILE_PRESENT", "TARGET_LOOKUP_FAILED")) {
              Uri files = android.provider.MediaStore.Files.getContentUri(fixture.secondary);
              try (var stale =
                  new PhotoMove(
                      context,
                      ledger,
                      history,
                      new PhotoMoveStore(context, true),
                      point -> {},
                      fixture.resolver::openInputStream,
                      fixture.resolver::openFileDescriptor,
                      () -> {},
                      (uri, columns, args) -> {
                        if (uri.equals(target)) return new android.database.MatrixCursor(columns);
                        if (uri.equals(files)) {
                          if (diagnostic.equals("TARGET_LOOKUP_FAILED"))
                            throw new SecurityException();
                          if (diagnostic.equals("TARGET_FILE_PRESENT"))
                            return new android.database.MatrixCursor(columns);
                        }
                        return fixture.resolver.query(uri, columns, args, null);
                      })) {
                stale.prepareStaged(item, () -> true);
                try {
                  stale.run(() -> false, batch -> {});
                  throw new AssertionError("Unsafe recopy for " + diagnostic);
                } catch (PhotoMove.Failure | SecurityException conflict) {
                  require(
                      diagnostic.equals(stale.targetDiagnostic())
                          && before.equals(journal.next())
                          && fixture.rows(fixture.secondary).size() == 1
                          && Arrays.equals(bytes, fixture.read(origin)),
                      "Expected " + diagnostic + ", got " + stale.targetDiagnostic());
                }
              }
            }
          }
          fixture.removeOwned(partial);
        }
      }
      if (interruptedAt == PhotoMove.Boundary.HISTORY_UPDATED) {
        var before = journal.next();
        try (var resumed =
            new PhotoMove(
                context, ledger, history, new PhotoMoveStore(context, true), point -> {})) {
          resumed.prepareStaged(item, () -> true);
          try {
            resumed.run(() -> false, batch -> {});
            throw new AssertionError("Already relocated receipt must not restart");
          } catch (PhotoMove.Failure changed) {
            require(
                "TARGET_RECEIPT_CHANGED".equals(resumed.targetDiagnostic())
                    && before.equals(journal.next())
                    && ledger.stagedReceiptAt(item, before.target())
                    && fixture.rows(fixture.secondary).isEmpty()
                    && Arrays.equals(bytes, fixture.read(origin)),
                "A moved receipt and the exact original must remain unchanged");
          }
        }
        return;
      }
      require(
          Arrays.equals(bytes, fixture.read(origin)) && fixture.rows(fixture.secondary).isEmpty(),
          "The purged partial target cannot affect the exact internal original");
      try (var mover =
          new PhotoMove(
              context, ledger, history, new PhotoMoveStore(context, true), boundary -> {})) {
        mover.prepareStaged(item, () -> true);
        require(
            mover.run(() -> false, batch -> {}).done() == 1
                && Arrays.equals(bytes, fixture.read(Uri.parse(ledger.known(source).uri)))
                && fixture.rows(PhotoStorage.PRIMARY).isEmpty()
                && fixture.rows(fixture.secondary).size() == 1
                && journal.next() == null,
            "Previously purged work converges to one verified copy");
      }
      ledger.acknowledgeStaged(item);
      journal.finish();
    }
  }

  private static void resumesPartialCopy(PhotoStorageChecks.Fixture fixture, boolean corrupt)
      throws Exception {
    Context context = fixture.isolatedContext();
    byte[] bytes = PhotoStorageChecks.jpeg(COLOR);
    try (var ledger = fixture.ledger();
        var history = fixture.history();
        var journal = new PhotoMoveStore(context, true)) {
      var source = fixture.source("sd-usb:", "PREFIX.JPG", bytes);
      Uri origin =
          StagedLedgerChecks.stage(context, ledger, fixture.secondary, fixture.path, source, bytes);
      var item = ledger.stagedTransfers().get(0);
      try (var mover =
          new PhotoMove(
              context,
              ledger,
              history,
              new PhotoMoveStore(context, true),
              boundary -> {
                if (boundary == PhotoMove.Boundary.ATTACHED) throw new SimulatedStop();
              })) {
        mover.prepareStaged(item, () -> true);
        try {
          mover.run(() -> false, batch -> {});
          throw new AssertionError("Expected an interrupted copy");
        } catch (SimulatedStop expected) {
          require(journal.next().stage() == PhotoMoveState.COPYING, "Keep the unfinished copy");
        }
      }
      Uri pending = Uri.parse(journal.next().target());
      byte[] prefix = Arrays.copyOf(bytes, bytes.length / 2);
      if (corrupt) prefix[0] ^= 1;
      fixture.write(pending, prefix);
      var skipped = new java.util.concurrent.atomic.AtomicLong();
      PhotoMove.OriginalOpen observingSource =
          uri -> {
            var stream = fixture.resolver.openInputStream(uri);
            if (!origin.getPath().equals(uri.getPath())) return stream;
            return new java.io.FilterInputStream(stream) {
              @Override
              public long skip(long count) throws IOException {
                long actual = super.skip(count);
                skipped.addAndGet(actual);
                return actual;
              }
            };
          };
      try (var mover =
          new PhotoMove(
              context,
              ledger,
              history,
              new PhotoMoveStore(context, true),
              point -> {},
              observingSource)) {
        mover.prepareStaged(item, () -> true);
        try {
          require(
              mover.run(() -> false, batch -> {}).done() == 1 && !corrupt,
              "Valid prefix resumes, corrupt prefix must fail the full hash");
        } catch (PhotoMove.Failure failure) {
          require(
              corrupt
                  && Arrays.equals(bytes, fixture.read(origin))
                  && fixture.row(pending).pending()
                  && fixture.read(pending).length == 0,
              "Only the corrupt pending target resets while the original remains intact");
          require(
              mover.run(() -> false, batch -> {}).done() == 1,
              "Recover from an invalid partial prefix using the exact pending target");
        }
      }
      require(
          skipped.get() == prefix.length
              && Arrays.equals(bytes, fixture.read(Uri.parse(ledger.known(source).uri))),
          "Copy advancement is retained across interruptions and verified in full");
      ledger.acknowledgeStaged(item);
      journal.finish();
    }
  }

  private static final class SimulatedStop extends RuntimeException {}
}
