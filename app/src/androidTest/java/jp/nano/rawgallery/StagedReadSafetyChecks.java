package jp.nano.rawgallery;

import static jp.nano.rawgallery.camera.StagedLedgerChecks.require;

import android.app.Instrumentation;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.system.ErrnoException;
import android.system.Os;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import jp.nano.rawgallery.camera.StagedLedgerChecks;

/** Synthetic interleavings in the retained-reference and original-removal paths. */
final class StagedReadSafetyChecks {
  private StagedReadSafetyChecks() {}

  static void run(Instrumentation test, String volume) throws Exception {
    Context base = test.getTargetContext();
    try (var fixture = new PhotoStorageChecks.Fixture(base, volume)) {
      rejectsSwappedDescriptor(fixture, "SAFE.JPG", PhotoStorageChecks.jpeg(0xff3489b3));
    }
    try (var fixture = new PhotoStorageChecks.Fixture(base, volume);
        var raw = new java.io.ByteArrayOutputStream()) {
      raw.write(PairedRawEditorChecks.source(test));
      raw.write(PhotoStorageChecks.jpeg(0xffa77327));
      rejectsSwappedDescriptor(fixture, "SAFE.DNG", raw.toByteArray());
    }
    try (var fixture = new PhotoStorageChecks.Fixture(base, volume)) {
      preservesFileEditedDuringTargetVerification(fixture);
    }
  }

  private static void rejectsSwappedDescriptor(
      PhotoStorageChecks.Fixture fixture, String name, byte[] bytes) throws Exception {
    var context = fixture.isolatedContext();
    byte[] wrong = bytes.clone();
    wrong[wrong.length - 1] ^= 1;
    File replacement = File.createTempFile("staged-wrong-file-", ".tmp", context.getCacheDir());
    var attempts = new AtomicInteger();
    var swap = new AtomicBoolean(true);
    File original = null;
    try (var ledger = fixture.ledger();
        var history = fixture.history()) {
      Files.write(replacement.toPath(), wrong);
      var source = fixture.source("sd-usb:", name, bytes);
      Uri origin =
          StagedLedgerChecks.stage(
              context,
              ledger,
              fixture.secondary,
              fixture.path,
              source,
              bytes,
              name.endsWith(".JPG") ? "JPEG" : "RAW");
      var photo = fixture.photo(origin);
      var repository =
          new PhotoRepository(
              context,
              false,
              () ->
                  new PhotoMove(
                      context,
                      ledger,
                      history,
                      new PhotoMoveStore(context),
                      point -> {},
                      fixture.resolver::openInputStream,
                      (uri, mode) -> {
                        attempts.incrementAndGet();
                        if (swap.get())
                          return ParcelFileDescriptor.open(
                              replacement, ParcelFileDescriptor.MODE_READ_ONLY);
                        return fixture.resolver.openFileDescriptor(uri, mode);
                      }));
      var proof = repository.readProof(photo);
      require(
          proof != null && proof.canonical().equals(origin), "Prealias source has staged proof");
      rejectDescriptor(
          () -> {
            try (var in = repository.original(photo, proof)) {
              in.read();
            }
          });
      rejectDescriptor(() -> repository.preview(photo));
      swap.set(false);
      try {
        ledger
            .getWritableDatabase()
            .execSQL(
                "UPDATE staged_transfers SET stored_sha=? WHERE source_uri=?",
                new String[] {StagedLedgerChecks.hash(wrong), origin.toString()});
        try {
          OriginalCache.obtain(context, photo, repository);
          require(
              false, "An openable file with a mismatching hash must not enter the original cache");
        } catch (IOException refused) {
          require(
              "取り込み時のオリジナルと一致しません。".equals(refused.getMessage()),
              "Original materialization checks the intake digest before publishing bytes");
        }
      } finally {
        ledger
            .getWritableDatabase()
            .execSQL(
                "UPDATE staged_transfers SET stored_sha=? WHERE source_uri=?",
                new String[] {StagedLedgerChecks.hash(bytes), origin.toString()});
        swap.set(true);
      }
      try (var journal = new PhotoMoveStore(context, true);
          var mover = new PhotoMove(context, ledger, history, journal, point -> {})) {
        var item = ledger.stagedTransfers().get(0);
        mover.prepareStaged(item, () -> true);
        require(
            mover.run(() -> false, batch -> {}).done() == 1, "Stage retained descriptor fixture");
      }
      var shares = new SharePreparation(context, repository);
      rejectDescriptor(() -> OriginalCache.obtain(context, photo, repository));
      // Original-format preparation is also the editor's normal prerequisite before ready().
      rejectDescriptor(() -> shares.prepare(List.of(photo), true));
      rejectDescriptor(() -> shares.prepare(List.of(photo), false));
      rejectDescriptor(() -> repository.sourcePreview(photo));
      require(attempts.get() == 7, "Every cold consumer checks the descriptor actually opened");
      swap.set(false);
      var restored = OriginalCache.obtain(context, photo, repository);
      original = new File(restored.uri.getPath());
      require(Arrays.equals(bytes, Files.readAllBytes(original.toPath())), "Exact original cached");
      Files.write(original.toPath(), wrong);
      swap.set(true);
      rejectDescriptor(() -> shares.prepare(List.of(photo), true));
      require(!original.exists(), "Same-length corrupted private cache cannot be handed to editor");
      swap.set(false);
      var preview = repository.preview(photo);
      require(preview.width > 0 && preview.height > 0, "Exact staged photo can produce a preview");
    } finally {
      if (original != null) Files.deleteIfExists(original.toPath());
      Files.deleteIfExists(replacement.toPath());
    }
  }

  @FunctionalInterface
  private interface Read {
    void run() throws Exception;
  }

  private static void rejectDescriptor(Read open) throws Exception {
    try {
      open.run();
      require(false, "Same-size replacement descriptor must be refused before use");
    } catch (StagedFileWitness.Changed expected) {
      // The refusal is due to the filesystem witness, not provider lookup or the image parser.
    }
  }

  private static void preservesFileEditedDuringTargetVerification(
      PhotoStorageChecks.Fixture fixture) throws Exception {
    var context = fixture.isolatedContext();
    byte[] bytes = PhotoStorageChecks.jpeg(0xff345bc9);
    byte[] edited = bytes.clone();
    edited[edited.length - 1] ^= 1;
    var finalProof = new AtomicBoolean();
    var mutated = new AtomicBoolean();
    try (var ledger = fixture.ledger();
        var history = fixture.history();
        var journal = new PhotoMoveStore(context, true)) {
      var source = fixture.source("sd-usb:", "EDITED.JPG", bytes);
      Uri origin =
          StagedLedgerChecks.stage(context, ledger, fixture.secondary, fixture.path, source, bytes);
      var item = ledger.stagedTransfers().get(0);
      try (var external =
              fixture.resolver.openFileDescriptor(MediaStore.setRequireOriginal(origin), "rw");
          var mover =
              new PhotoMove(
                  context,
                  ledger,
                  history,
                  journal,
                  point -> {
                    if (point == PhotoMove.Boundary.BEFORE_SOURCE_DELETE) finalProof.set(true);
                  },
                  uri -> {
                    if (finalProof.get()
                        && !origin.equals(uri.buildUpon().clearQuery().build())
                        && mutated.compareAndSet(false, true)) {
                      try {
                        require(
                            Os.pwrite(
                                    external.getFileDescriptor(),
                                    edited,
                                    edited.length - 1,
                                    1,
                                    edited.length - 1)
                                == 1,
                            "Write same-length external edit");
                        Os.fsync(external.getFileDescriptor());
                      } catch (ErrnoException error) {
                        throw new IOException("Could not write exact synthetic source edit", error);
                      }
                    }
                    return fixture.resolver.openInputStream(uri);
                  },
                  fixture.resolver::openFileDescriptor,
                  () -> {},
                  new HeldSourceRow(fixture, origin, mutated)::query)) {
        mover.prepareStaged(item, () -> true);
        try {
          mover.run(() -> false, batch -> {});
          require(false, "External source edit was deleted after an older source hash");
        } catch (StagedFileWitness.Changed expected) {
          require(
              mutated.get()
                  && ledger.stagedCounts().pending() == 1
                  && journal.next().stage() == PhotoMoveStore.REMAPPED
                  && Arrays.equals(edited, fixture.read(origin)),
              "Same-size source edit survives while indexed row appears unchanged");
        }
      }
    }
  }

  /** Preserve the original provider row across the simulated out-of-process write. */
  private static final class HeldSourceRow {
    private final PhotoStorageChecks.Fixture fixture;
    private final Uri origin;
    private final AtomicBoolean mutated;
    private Object[] indexed;

    HeldSourceRow(PhotoStorageChecks.Fixture fixture, Uri origin, AtomicBoolean mutated) {
      this.fixture = fixture;
      this.origin = origin;
      this.mutated = mutated;
    }

    Cursor query(Uri uri, String[] columns, android.os.Bundle args) {
      if (!origin.equals(uri)) return fixture.resolver.query(uri, columns, args, null);
      if (mutated.get()) return row(columns);
      try (var actual = fixture.resolver.query(uri, columns, args, null)) {
        require(
            actual != null && actual.moveToFirst() && actual.getCount() == 1,
            "Exact fixture source");
        indexed = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
          indexed[i] =
              switch (actual.getType(i)) {
                case Cursor.FIELD_TYPE_NULL -> null;
                case Cursor.FIELD_TYPE_INTEGER -> actual.getLong(i);
                default -> actual.getString(i);
              };
        }
      }
      return row(columns);
    }

    private Cursor row(String[] columns) {
      var replay = new MatrixCursor(columns);
      replay.addRow(indexed);
      return replay;
    }
  }
}
