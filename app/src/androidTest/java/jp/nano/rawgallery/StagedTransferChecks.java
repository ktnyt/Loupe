package jp.nano.rawgallery;

import static jp.nano.rawgallery.camera.StagedLedgerChecks.require;

import android.app.Instrumentation;
import android.content.ContentValues;
import android.content.Context;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import java.io.InterruptedIOException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import jp.nano.rawgallery.camera.CameraImportFile;
import jp.nano.rawgallery.camera.CameraPhotoPublisher;
import jp.nano.rawgallery.camera.StagedLedgerChecks;

final class StagedTransferChecks {
  static final String MODE = "camera-pilot-staged-transfer";
  private static final int COLOR = 0xff3489b3;

  static String run(Instrumentation instrumentation) throws Exception {
    Context context = instrumentation.getTargetContext();
    require(
        BuildConfig.DEBUG
            && ("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE))
            && context.getSystemService(UsbManager.class).getDeviceList().isEmpty(),
        "Staged transfer checks require a debug emulator with no physical USB devices");
    String target = PhotoStorageChecks.secondaryVolume(context);
    for (var boundary :
        List.of(
            CameraPhotoPublisher.Boundary.FILE_VERIFIED,
            CameraPhotoPublisher.Boundary.PUBLISHED,
            CameraPhotoPublisher.Boundary.RECEIPT_SAVED)) {
      try (var fixture = new PhotoStorageChecks.Fixture(context, target)) {
        recoverPublication(fixture, boundary);
      }
    }
    for (var boundary : PhotoMove.Boundary.values()) {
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
          fixture.id,
          new CameraImportFile(
              "sd-usb:" + fixture.id, "DCIM/100CAM/TOO-LARGE.JPG", Long.MAX_VALUE, fixture.id, 0));
    }
    try (var fixture = new PhotoStorageChecks.Fixture(context, target)) {
      cancelsAndRejectsChangedTarget(fixture);
    }
    return "PASS staged transfer: publication/outbox restart, every move interruption, exact identity/bytes,"
        + " retained reference, offline receipt, capacity/cancellation, changed target, and manual batch isolation";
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
        try {
          mover.run(() -> false, batch -> {});
          throw new AssertionError("Expected interruption at " + boundary);
        } catch (SimulatedStop expected) {
          require(
              ledger.stagedCounts().pending() == 1, "Queue must stay durable during interruption");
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
      try (var mover =
              new PhotoMove(
                  context, ledger, history, new PhotoMoveStore(context, true), point -> {});
          var journal = new PhotoMoveStore(context, true)) {
        mover.prepareStaged(item, () -> true);
        require(
            mover.run(() -> false, batch -> {}).done() == 1 && journal.next() == null,
            "Staged journal reaches DONE after " + boundary);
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
      changed.put(MediaStore.MediaColumns.DATE_TAKEN, 10);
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
              journal.next().stage() == PhotoMoveStore.COPYING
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
                unrelatedRevision.put(MediaStore.MediaColumns.DATE_TAKEN, 123);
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

  private static final class SimulatedStop extends RuntimeException {}
}
