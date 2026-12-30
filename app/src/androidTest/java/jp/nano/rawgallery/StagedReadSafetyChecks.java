package jp.nano.rawgallery;

import static jp.nano.rawgallery.camera.StagedLedgerChecks.require;

import android.app.Instrumentation;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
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
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import jp.nano.rawgallery.camera.StagedLedgerChecks;

/** Synthetic interleavings in the retained-reference and original-removal paths. */
final class StagedReadSafetyChecks {
  private static byte[] rawFixture(Instrumentation test) throws Exception {
    try (var input = test.getContext().getAssets().open("paired-raw.dng")) {
      byte[] fixture = new byte[8374];
      new java.io.DataInputStream(input).readFully(fixture);
      require(
          input.read() == -1
              && StagedLedgerChecks.hash(fixture)
                  .equals("4023becedf958580cc4a9a6f1118ea66cbd34c9ded887ea8fb893a033717bee1"),
          "paired RAW source identity differs");
      return fixture;
    }
  }

  private StagedReadSafetyChecks() {}

  static void run(Instrumentation test, String volume) throws Exception {
    Context base = test.getTargetContext();
    try (var fixture = new PhotoStorageChecks.Fixture(base, volume)) {
      rejectsSwappedDescriptor(fixture, "SAFE.JPG", PhotoStorageChecks.jpeg(0xff3489b3));
    }
    try (var fixture = new PhotoStorageChecks.Fixture(base, volume);
        var raw = new java.io.ByteArrayOutputStream()) {
      raw.write(rawFixture(test));
      raw.write(PhotoStorageChecks.jpeg(0xffa77327));
      rejectsSwappedDescriptor(fixture, "SAFE.DNG", raw.toByteArray());
    }
    for (boolean editedTarget : List.of(false, true)) {
      try (var fixture = new PhotoStorageChecks.Fixture(base, volume)) {
        preservesInternalOriginalDuringFinalRead(fixture, editedTarget);
      }
    }
    try (var fixture = new PhotoStorageChecks.Fixture(base, volume)) {
      readsFreshMediaStoreRevision(fixture);
    }
    try (var fixture = new PhotoStorageChecks.Fixture(base, volume)) {
      recoversVerifiedDisplayOnly(test, fixture);
    }
    for (boolean raw : List.of(false, true)) {
      try (var fixture = new PhotoStorageChecks.Fixture(base, volume)) {
        rejectsOverwriteBeforeColdPreview(test, fixture, raw);
      }
    }
    try (var fixture = new PhotoStorageChecks.Fixture(base, volume)) {
      rejectsChangedStagedProofAtCompactPublication(fixture);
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

  private static void preservesInternalOriginalDuringFinalRead(
      PhotoStorageChecks.Fixture fixture, boolean editedTarget) throws Exception {
    var context = fixture.isolatedContext();
    byte[] bytes = Arrays.copyOf(PhotoStorageChecks.jpeg(0xff345bc9), 192 * 1024);
    byte[] edited = bytes.clone();
    edited[0] ^= 1;
    var changingUri = new AtomicReference<Uri>();
    var writer = new AtomicReference<ParcelFileDescriptor>();
    var hashReads = new AtomicInteger();
    var mutated = new AtomicBoolean();
    try (var ledger = fixture.ledger();
        var history = fixture.history();
        var journal = new PhotoMoveStore(context, true)) {
      var source = fixture.source("sd-usb:", "EDITED.JPG", bytes);
      Uri origin =
          StagedLedgerChecks.stage(context, ledger, fixture.secondary, fixture.path, source, bytes);
      var item = ledger.stagedTransfers().get(0);
      var unchangedIndex = new HeldIndexedRow(fixture, changingUri, mutated);
      try (var mover =
          new PhotoMove(
              context,
              ledger,
              history,
              journal,
              point -> {
                if (point != PhotoMove.Boundary.BEFORE_SOURCE_DELETE) return;
                Uri uri = editedTarget ? Uri.parse(journal.next().target()) : origin;
                try {
                  writer.set(
                      fixture.resolver.openFileDescriptor(
                          MediaStore.setRequireOriginal(uri), "rw"));
                  require(writer.get() != null, "Open held synthetic writable descriptor");
                  changingUri.set(uri);
                } catch (IOException unavailable) {
                  throw new AssertionError("Open synthetic external writer", unavailable);
                }
              },
              fixture.resolver::openInputStream,
              fixture.resolver::openFileDescriptor,
              () -> {},
              unchangedIndex::query)) {
        mover.prepareStaged(item, () -> true);
        try {
          mover.run(
              () -> {
                if (changingUri.get() != null && hashReads.incrementAndGet() == 2) {
                  // The first hash iteration already consumed offset zero. Change it while
                  // the verifier still has the remainder of the target to read.
                  android.os.SystemClock.sleep(2100);
                  writeExact(writer.get(), edited, 1);
                  mutated.set(true);
                }
                return false;
              },
              batch -> {});
          require(false, "Source must survive a same-length write during final target read");
        } catch (StagedFileWitness.Changed expected) {
          require(
              mutated.get()
                  && ledger.stagedCounts().pending() == 1
                  && journal.next().stage() == PhotoMoveState.REMAPPED
                  && Arrays.equals(editedTarget ? bytes : edited, fixture.read(origin))
                  && Arrays.equals(edited, fixture.read(changingUri.get())),
              "The linked source remains after an unindexed source/target edit");
        }
      } finally {
        if (writer.get() != null) writer.get().close();
      }
    }
  }

  private static void rejectsOverwriteBeforeColdPreview(
      Instrumentation test, PhotoStorageChecks.Fixture fixture, boolean raw) throws Exception {
    var context = fixture.isolatedContext();
    byte[] first = PhotoStorageChecks.jpeg(0xff345bc9);
    byte[] second = PhotoStorageChecks.jpeg(0xffa24832);
    byte[] prefix = raw ? rawFixture(test) : new byte[0];
    int length = prefix.length + Math.max(first.length, second.length);
    byte[] original = Arrays.copyOf(prefix, length);
    byte[] edited = Arrays.copyOf(prefix, length);
    System.arraycopy(first, 0, original, prefix.length, first.length);
    System.arraycopy(second, 0, edited, prefix.length, second.length);
    require(!Arrays.equals(original, edited), "Different valid equal-length preview bytes");
    try (var ledger = fixture.ledger();
        var history = fixture.history()) {
      var source = fixture.source("sd-usb:", raw ? "COLD.DNG" : "COLD.JPG", original);
      Uri origin =
          StagedLedgerChecks.stage(
              context,
              ledger,
              fixture.secondary,
              fixture.path,
              source,
              original,
              raw ? "RAW" : "JPEG");
      var photo = fixture.photo(origin);
      var repository =
          new PhotoRepository(
              context,
              false,
              () ->
                  new PhotoMove(
                      context, ledger, history, new PhotoMoveStore(context), point -> {}));
      String key = PhotoRepository.previewKey(photo);
      File derived = new File(context.getFilesDir(), "prepared-previews/" + key + ".webp");
      File derivedMetadata = new File(derived.getPath() + ".json");
      try (var writer =
          fixture.resolver.openFileDescriptor(MediaStore.setRequireOriginal(origin), "rw")) {
        require(writer != null, "Open same-inode preview fixture writer");
        writeExact(writer, edited, edited.length);
        try {
          repository.shootingInfo(photo);
          require(false, "Do not show metadata from an overwritten staged original");
        } catch (PhotoMove.Failure refused) {
          require(
              PhotoMoveState.FailureReason.SHA_MISMATCH.code().equals(refused.reason),
              "EXIF must match the same staged original as the preview");
        }
        try {
          repository.preview(photo);
          require(false, "Valid overwritten image cannot be published under intake SHA");
        } catch (PhotoMove.Failure refused) {
          require(
              PhotoMoveState.FailureReason.SHA_MISMATCH.code().equals(refused.reason)
                  && !derived.exists()
                  && !derivedMetadata.exists(),
              "Cold preview failure comes from original bytes and leaves no prepared output");
        }
      }
    }
  }

  private static void rejectsChangedStagedProofAtCompactPublication(
      PhotoStorageChecks.Fixture fixture) throws Exception {
    var base = fixture.isolatedContext();
    File directory =
        Files.createTempDirectory(base.getCacheDir().toPath(), "staged-compact-proof-").toFile();
    Context context =
        new ContextWrapper(base) {
          @Override
          public Context getApplicationContext() {
            return this;
          }

          @Override
          public File getCacheDir() {
            return directory;
          }

          @Override
          public File getFilesDir() {
            return directory;
          }
        };
    byte[] bytes = PhotoStorageChecks.jpeg(0xff3489b3);
    String sourceSha = StagedLedgerChecks.hash(bytes);
    String replacementSha = StagedLedgerChecks.hash(PhotoStorageChecks.jpeg(0xff7752ab));
    require(!sourceSha.equals(replacementSha), "Staged fixture digests must differ");
    try (var ledger = fixture.ledger();
        var history = fixture.history()) {
      var source = fixture.source("sd-usb:", "COMPACT-PROOF.JPG", bytes);
      Uri origin =
          StagedLedgerChecks.stage(context, ledger, fixture.secondary, fixture.path, source, bytes);
      var photo = fixture.photo(origin);
      var repository =
          new PhotoRepository(context, false, () -> fixture.move(ledger, history, point -> {}));
      var oldProof = repository.readProof(photo);
      require(
          oldProof != null && sourceSha.equals(oldProof.sha()),
          "Initial proof comes from the real ledger");
      var field = PhotoRepository.class.getDeclaredField("PUBLISH_LOCK");
      field.setAccessible(true);
      Object lock = field.get(null);
      String key = PhotoRepository.previewKey(photo);
      File sources = new File(context.getCacheDir(), "previews");
      File derived = new File(context.getFilesDir(), "prepared-previews/" + key + ".webp");
      File metadata = new File(derived.getPath() + ".json");
      var changed = new AtomicBoolean();
      boolean refused = false;
      try {
        repository.preview(
            photo,
            () -> {
              if (Thread.holdsLock(lock) || changed.get()) return false;
              if (!new File(sources, key + ".jpg").isFile()
                  || !new File(sources, key + ".json").isFile()
                  || !BackgroundPreviewChecks.hasCompactPart(sources, false)
                  || BackgroundPreviewChecks.hasCompactPart(sources, true)) return false;
              ledger
                  .getWritableDatabase()
                  .execSQL(
                      "UPDATE staged_transfers SET stored_sha=? WHERE source_uri=?",
                      new String[] {replacementSha, origin.toString()});
              try {
                var changedProof = repository.readProof(photo);
                require(
                    changedProof != null
                        && !oldProof.equals(changedProof)
                        && replacementSha.equals(changedProof.sha()),
                    "Real ledger proof changed after compact");
              } catch (IOException unexpected) {
                throw new AssertionError("Cannot read changed staged proof", unexpected);
              }
              changed.set(true);
              return false;
            });
      } catch (IOException expected) {
        require(
            "プレビューの参照が変わりました。".equals(expected.getMessage()),
            "Final publish refuses a changed proof");
        refused = true;
      } finally {
        ledger
            .getWritableDatabase()
            .execSQL(
                "UPDATE staged_transfers SET stored_sha=? WHERE source_uri=?",
                new String[] {sourceSha, origin.toString()});
      }
      require(
          changed.get() && refused && !derived.exists() && !metadata.exists(),
          "Changed staged proof never publishes the completed compact pair");
      require(
          repository.preview(photo).file.isFile(),
          "Restoring the original proof permits a fresh compact");
    } finally {
      try (var files = Files.walk(directory.toPath())) {
        for (var file : files.sorted(Comparator.reverseOrder()).toList())
          Files.deleteIfExists(file);
      }
    }
  }

  private static void writeExact(ParcelFileDescriptor fd, byte[] contents, int count) {
    try {
      require(
          Os.pwrite(fd.getFileDescriptor(), contents, 0, count, 0) == count,
          "Same-length synthetic write");
      Os.fsync(fd.getFileDescriptor());
    } catch (ErrnoException | IOException failure) {
      throw new AssertionError("Write synthetic photo bytes", failure);
    }
  }

  private static void recoversVerifiedDisplayOnly(
      Instrumentation test, PhotoStorageChecks.Fixture fixture) throws Exception {
    var context = fixture.isolatedContext();
    var out = new java.io.ByteArrayOutputStream();
    out.write(rawFixture(test));
    out.write(PhotoStorageChecks.jpeg(0xff59813c));
    byte[] bytes = out.toByteArray();
    try (var ledger = fixture.ledger();
        var history = fixture.history();
        var journal = new PhotoMoveStore(context, true);
        var mover = new PhotoMove(context, ledger, history, journal, point -> {})) {
      var source = fixture.source("sd-usb:", "DISPLAY.DNG", bytes);
      StagedLedgerChecks.stage(
          context, ledger, fixture.secondary, fixture.path, source, bytes, "RAW");
      var item = ledger.stagedTransfers().get(0);
      mover.prepareStaged(item, () -> true);
      require(mover.run(() -> false, batch -> {}).done() == 1, "Complete RAW display fixture");
      ledger.acknowledgeStaged(item);
      journal.finish();
      Uri target = Uri.parse(ledger.known(source).uri);
      var retained = fixture.photo(target);
      var repository =
          new PhotoRepository(context, false, () -> fixture.move(ledger, history, point -> {}));
      bumpMediaGeneration(fixture, target, retained.name);
      PhotoMove.Failure failure;
      try {
        repository.readProof(retained);
        throw new AssertionError("Changed row should fail its retained proof");
      } catch (PhotoMove.Failure changed) {
        failure = changed;
      }
      try (var admission = jp.nano.rawgallery.camera.CameraImportGate.tryAdmit()) {
        require(admission != null, "Reserve import before optional display verification");
        try {
          repository.recoverDisplay(retained, 400, () -> false, failure);
          throw new AssertionError("Import must take priority");
        } catch (java.io.InterruptedIOException expected) {
        }
      }
      var other = fixture.source("sd-usb:", "OTHER.DNG", rawFixture(test));
      StagedLedgerChecks.stage(
          context, ledger, fixture.secondary, fixture.path, other, rawFixture(test), "RAW");
      var tile = repository.gridImage(retained, 400, () -> false, null);
      require(
          !tile.reusable() && tile.proof() == null && tile.bitmap().getWidth() > 0,
          "Show verified pixels without granting a move proof");
      tile.bitmap().recycle();
      var full = repository.recoverDisplay(retained, 4000, () -> false, failure);
      require(
          full.bitmap().getWidth() > 0 && !full.preview().file.exists(),
          "Decode verified full RAW preview without persistent derivatives");
      full.bitmap().recycle();
      require(
          Arrays.equals(bytes, fixture.read(target)),
          "Display recovery must not modify the original");
      try {
        repository.readProof(retained);
        throw new AssertionError("Recovery cannot rewrite the old pin");
      } catch (PhotoMove.Failure expected) {
      }
      byte[] wrong = bytes.clone();
      wrong[0] ^= 1;
      try (var fd =
          fixture.resolver.openFileDescriptor(MediaStore.setRequireOriginal(target), "rw")) {
        writeExact(fd, wrong, wrong.length);
        try {
          repository.recoverDisplay(retained, 400, () -> false, failure);
          throw new AssertionError("Reject a same-size changed RAW");
        } catch (PhotoMove.Failure mismatch) {
          require(
              PhotoMoveState.FailureReason.SHA_MISMATCH.code().equals(mismatch.reason),
              "Reject changed content before decode");
        }
      }
    }
  }

  private static void readsFreshMediaStoreRevision(PhotoStorageChecks.Fixture fixture)
      throws Exception {
    var context = fixture.isolatedContext();
    byte[] bytes = PhotoStorageChecks.jpeg(0xff375ac7);
    byte[] updated = Arrays.copyOf(PhotoStorageChecks.jpeg(0xffab8831), bytes.length + 2048);
    try (var ledger = fixture.ledger();
        var history = fixture.history();
        var journal = new PhotoMoveStore(context, true);
        var mover = new PhotoMove(context, ledger, history, journal, point -> {})) {
      var source = fixture.source("sd-usb:", "REVISION.JPG", bytes);
      StagedLedgerChecks.stage(context, ledger, fixture.secondary, fixture.path, source, bytes);
      var item = ledger.stagedTransfers().get(0);
      mover.prepareStaged(item, () -> true);
      require(mover.run(() -> false, batch -> {}).done() == 1, "Complete staged target fixture");
      ledger.acknowledgeStaged(item);
      journal.finish();
      Uri target = Uri.parse(ledger.known(source).uri);
      var retained = fixture.photo(target);
      require(retained.mediaRevision != null, "Retain exact old target generation");
      retainsSelectionOnlyForOriginalBirth(context, journal, retained);
      bumpMediaGeneration(fixture, target, retained.name);
      var revised = fixture.photo(target);
      require(
          revised.mediaRevision != null
              && revised.mediaRevision.modified() > retained.mediaRevision.modified()
              && revised.uri.equals(retained.uri)
              && revised.name.equals(retained.name)
              && revised.size == retained.size
              && revised.taken == retained.taken
              && revised.modified == retained.modified
              && !revised.snapshotCacheKey().equals(retained.snapshotCacheKey()),
          "An indexed revision change separates fresh and retained cache identities");
      require(mover.stagedRead(revised) == null, "Freshly enumerated generation opens ordinarily");
      fixture.write(target, updated);
      require(
          fixture.awaitMediaLong(target, MediaStore.MediaColumns.SIZE, updated.length)
              == updated.length,
          "MediaStore indexed the edited image size");
      require(GalleryIndex.rebuild(context, true, () -> false), "Index the edited target");
      try (var index = new GalleryIndex(context)) {
        var current = index.load(fixture.path, "すべて").photos.get(0);
        require(
            current.mediaRevision != null && mover.stagedRead(current) == null,
            "Gallery index persists distinct current MediaStore revision");
        try {
          mover.stagedRead(retained);
          require(false, "The retained staged version is still refused after the edit");
        } catch (PhotoMove.Failure expected) {
          // The live row does not satisfy the retained staged pin.
        }
        assertFreshBytesAndShare(context, current, updated);
      }
    }
  }

  private static void retainsSelectionOnlyForOriginalBirth(
      Context context, PhotoMoveStore store, PhotoRepository.Photo retained) throws IOException {
    var pin = retained.mediaRevision;
    String archiveKey = ArchiveStore.key(retained), sourceKey = retained.tagSource();
    var chosen =
        GallerySelection.selectionKeys(List.of(retained.uri.toString()), List.of(retained));
    var sameBirth =
        new MediaRevision(pin.canonical(), pin.epoch(), pin.added(), pin.modified() + 1);
    var samePhoto =
        resolveObservedIdentity(
            context, store, observedRevision(retained, retained.modified + 1, sameBirth));
    require(
        archiveKey.equals(ArchiveStore.key(samePhoto))
            && sourceKey.equals(samePhoto.tagSource())
            && GallerySelection.restoreSelection(chosen, null, List.of(samePhoto))
                .contains(retained.uri.toString()),
        "An edit of the same physical row retains the moved logical identity");

    for (var different :
        List.of(
            new MediaRevision(pin.canonical(), pin.epoch(), pin.added() + 1, pin.modified() + 2),
            new MediaRevision(
                pin.canonical(), pin.epoch() + "-fixture-new", pin.added(), pin.modified()))) {
      var recycled = observedRevision(retained, retained.modified, different);
      require(
          recycled.tagLocationSource().equals(retained.tagLocationSource()),
          "New physical row deliberately collides on every legacy identity field");
      var fresh = resolveObservedIdentity(context, store, recycled);
      require(
          !archiveKey.equals(ArchiveStore.key(fresh))
              && !sourceKey.equals(fresh.tagSource())
              && GallerySelection.restoreSelection(chosen, null, List.of(fresh)).isEmpty(),
          "An old selection cannot select a recycled staged row with the same legacy fields");
      require(
          resolveObservedIdentity(context, store, recycled).tagSource().equals(fresh.tagSource()),
          "The new physical row keeps its own persisted identity");
    }
    require(
        sourceKey.equals(
            resolveObservedIdentity(
                    context, store, observedRevision(retained, retained.modified, pin))
                .tagSource()),
        "Refusing a recycled identity preserves the original physical binding");
  }

  private static PhotoRepository.Photo observedRevision(
      PhotoRepository.Photo base, long modified, MediaRevision revision) {
    return new PhotoRepository.Photo(
        base.uri,
        base.name,
        base.folder,
        base.size,
        modified,
        base.taken,
        base.added,
        base.created,
        null,
        revision);
  }

  private static PhotoRepository.Photo resolveObservedIdentity(
      Context context, PhotoMoveStore store, PhotoRepository.Photo photo) throws IOException {
    String path = PhotoIdentityIndex.path(photo);
    var visible = new java.util.HashMap<>(java.util.Map.of(path, photo));
    PhotoIdentityIndex.resolve(context, store, visible, java.util.Map.of(path, photo));
    return visible.get(path);
  }

  private static void bumpMediaGeneration(
      PhotoStorageChecks.Fixture fixture, Uri target, String originalName) {
    ContentValues values = new ContentValues();
    values.put(
        MediaStore.MediaColumns.DISPLAY_NAME,
        originalName.endsWith(".DNG") ? "GENERATIONS-FIXTURE.DNG" : "GENERATIONS-FIXTURE.JPG");
    require(
        fixture.resolver.update(target, values, null, null) == 1,
        "Rename staged fixture to advance MediaStore generation");
    values.put(MediaStore.MediaColumns.DISPLAY_NAME, originalName);
    require(
        fixture.resolver.update(target, values, null, null) == 1,
        "Restore fixture name while retaining newer generation");
  }

  static void assertFreshBytesAndShare(
      Context context, PhotoRepository.Photo photo, byte[] expected) throws Exception {
    try (var fresh = PhotoRepository.original(context, photo)) {
      require(
          Arrays.equals(expected, fresh.readAllBytes()),
          "Fresh selected revision opens exact bytes");
    }
    var repository = new PhotoRepository(context);
    require(repository.preview(photo).width > 0, "Fresh selected revision can be displayed");
    var result = new SharePreparation(context, repository).prepare(List.of(photo), true);
    try {
      require(
          result.files.size() == 1
              && Arrays.equals(expected, Files.readAllBytes(result.files.get(0).toPath())),
          "Fresh selected revision can be shared");
    } finally {
      for (var file : result.files) Files.deleteIfExists(file.toPath());
    }
  }

  /** Preserve the original provider row across the simulated external write. */
  private static final class HeldIndexedRow {
    private final PhotoStorageChecks.Fixture fixture;
    private final AtomicReference<Uri> changingUri;
    private final AtomicBoolean mutated;
    private final java.util.Map<Uri, Object[]> indexed = new java.util.HashMap<>();

    HeldIndexedRow(
        PhotoStorageChecks.Fixture fixture,
        AtomicReference<Uri> changingUri,
        AtomicBoolean mutated) {
      this.fixture = fixture;
      this.changingUri = changingUri;
      this.mutated = mutated;
    }

    Cursor query(Uri uri, String[] columns, android.os.Bundle args) {
      if (mutated.get() && uri.equals(changingUri.get())) {
        var replay = new MatrixCursor(columns);
        require(indexed.containsKey(uri), "Retain a real indexed row from before the write");
        replay.addRow(indexed.get(uri));
        return replay;
      }
      var actual = fixture.resolver.query(uri, columns, args, null);
      if (actual != null && actual.moveToFirst() && actual.getCount() == 1) {
        var row = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
          row[i] =
              switch (actual.getType(i)) {
                case Cursor.FIELD_TYPE_NULL -> null;
                case Cursor.FIELD_TYPE_INTEGER -> actual.getLong(i);
                default -> actual.getString(i);
              };
        }
        indexed.put(uri, row);
      }
      if (actual != null) actual.moveToPosition(-1);
      return actual;
    }
  }
}
