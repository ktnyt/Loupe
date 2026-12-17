package jp.nano.rawgallery;

import static jp.nano.rawgallery.camera.StagedLedgerChecks.require;

import android.content.Context;
import android.net.Uri;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.ToLongBiFunction;
import jp.nano.rawgallery.camera.CameraImportFile;
import jp.nano.rawgallery.camera.CameraImportGate;
import jp.nano.rawgallery.camera.CameraImportLedger;
import jp.nano.rawgallery.camera.CameraPhotoImporter;

final class OriGalleryCaptureChecks {
  private OriGalleryCaptureChecks() {}

  static byte[] withoutCapture() {
    byte[] jpeg = PhotoStorageChecks.jpeg(0xff345a7c);
    return ByteBuffer.allocate(14 + jpeg.length)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0x4f524949)
        .putInt(8)
        .putShort((short) 0)
        .putInt(0)
        .put(jpeg)
        .array();
  }

  static void run(Context context, String secondary) throws Exception {
    String folder = UUID.randomUUID().toString();
    try (var fixture = new PhotoStorageChecks.Fixture(context, secondary, folder + "-RAW");
        var ledger = fixture.ledger()) {
      Context isolated = fixture.isolatedContext();
      byte[] bytes = java.util.Arrays.copyOf(withoutCapture(), 192 * 1024);
      var source = fixture.source("synthetic:", "UNDATED.ORI", bytes);
      var importer = new CameraPhotoImporter(isolated, ledger, PhotoStorage.PRIMARY);
      var result =
          importer.importPhoto(source, out -> out.write(bytes), folder, false, true, () -> false);
      require(result.imported, "Import the metadata-free ORI fixture");
      var photo = fixture.photo(result.uri);
      require(
          photo.taken <= 0 && photo.mediaRevision != null,
          "Primary ORI has a concrete media revision");
      ArchiveStore.RawMetadata metadata;
      try (var archive = new ArchiveStore(isolated)) {
        metadata = archive.inspectMetadata(photo);
        require(metadata.taken <= 0, "Fixture finished metadata inspection with no capture EXIF");
      }
      long capture = source.captureSeconds * 1000;
      var candidates = ledger.oriCaptures(List.of(result.uri.toString()));
      var candidate = candidates.get(result.uri.toString());
      require(
          candidate != null && candidate.seconds() == source.captureSeconds,
          "Only the exact source receipt supplies the fallback candidate");
      ledger.bind(
          new CameraImportFile(
              "synthetic:agree",
              source.relativePath,
              bytes.length,
              source.sourceStamp,
              source.captureSeconds),
          ledger.known(source));
      require(
          ledger.oriCaptures(List.of(result.uri.toString())).equals(candidates),
          "Duplicate matching capture receipts are allowed");

      var staleIdentity = new PhotoIdentity("old-archive", "old-tag", capture + 2000);
      var withOldHint = photo.withIdentity(staleIdentity);
      assertRejected(
          isolated, withOldHint, null, candidates, () -> {}, false, "Missing inspection");
      assertRejected(isolated, photo, metadata, candidates, () -> {}, true, "Cancellation");
      try (var accepted = CameraImportGate.tryAdmit()) {
        require(accepted != null, "Reserve synthetic foreground camera work");
        assertRejected(
            isolated,
            photo,
            metadata,
            candidates,
            () -> {
              throw new AssertionError("Gallery proof must yield to accepted camera I/O");
            },
            false,
            "Foreground camera I/O");
      }
      assertRejected(
          isolated,
          photo,
          metadata,
          candidates,
          () -> {
            throw new SecurityException("synthetic denied read");
          },
          false,
          "Denied original read");
      var bad =
          new CameraImportLedger.OriCapture("0".repeat(64), bytes.length, source.captureSeconds);
      assertRejected(
          isolated,
          photo,
          metadata,
          Map.of(result.uri.toString(), bad),
          () -> {},
          false,
          "Same-length different SHA");
      var revision = photo.mediaRevision;
      for (var stale :
          List.of(
              new MediaRevision(
                  revision.canonical(),
                  revision.epoch() + "-changed",
                  revision.added(),
                  revision.modified()),
              new MediaRevision(
                  revision.canonical(),
                  revision.epoch(),
                  revision.added() + 1,
                  revision.modified()),
              new MediaRevision(
                  revision.canonical(),
                  revision.epoch(),
                  revision.added(),
                  revision.modified() + 1))) {
        var replaced =
            new PhotoRepository.Photo(
                photo.uri,
                photo.name,
                photo.folder,
                photo.size,
                photo.modified,
                photo.taken,
                photo.added,
                photo.created,
                staleIdentity,
                stale);
        assertRejected(
            isolated,
            replaced,
            metadata,
            candidates,
            () -> {
              throw new AssertionError("Stale row must fail before hashing");
            },
            false,
            "Recycled or changed provider revision");
      }

      yieldsAfterFirstChunk(isolated, photo, metadata, candidates);
      AtomicInteger fullReads = new AtomicInteger();
      require(
          GalleryIndex.rebuild(
                  isolated,
                  true,
                  () -> false,
                  ledger,
                  () -> {
                    fullReads.incrementAndGet();
                    throw new SecurityException("temporary synthetic permission loss");
                  })
              && indexedTaken(isolated, photo.uri) <= 0
              && deferredIndex(isolated),
          "Temporary first-read denial remains retryable without a date");
      require(
          GalleryIndex.rebuild(isolated, false, () -> false, ledger, fullReads::incrementAndGet),
          "Ordinary refresh retries the previously denied read");
      require(
          indexedTaken(isolated, photo.uri) == capture
              && fullReads.get() == 2
              && !deferredIndex(isolated),
          "Permission restored: one complete verification supplies the capture");
      require(
          GalleryIndex.rebuild(isolated, true, () -> false, ledger, fullReads::incrementAndGet),
          "Force-refresh the same proved revision");
      require(
          indexedTaken(isolated, photo.uri) == capture && fullReads.get() == 2,
          "Forced refresh reuses the exact proved revision without another full read");

      try (var busy = CameraImportGate.tryAdmit()) {
        require(busy != null, "Foreground operation admitted before forced refresh");
        require(
            GalleryIndex.rebuild(isolated, true, () -> false, ledger, fullReads::incrementAndGet)
                && indexedTaken(isolated, photo.uri) == capture
                && deferredIndex(isolated)
                && fullReads.get() == 2,
            "Busy forced refresh retains the exact positive MediaStore date and a retry");
      }
      require(
          GalleryIndex.rebuild(isolated, false, () -> false, ledger, fullReads::incrementAndGet)
              && indexedTaken(isolated, photo.uri) == capture
              && !deferredIndex(isolated)
              && fullReads.get() == 2,
          "Ordinary refresh after the busy interval reuses the prior proof with no full read");

      ledger.bind(
          new CameraImportFile(
              "synthetic:unknown", source.relativePath, bytes.length, source.sourceStamp, 0),
          ledger.known(source));
      require(
          ledger.oriCaptures(List.of(result.uri.toString())).isEmpty(),
          "A zero capture receipt invalidates the candidate");
      require(
          GalleryIndex.rebuild(isolated, false, () -> false, ledger, fullReads::incrementAndGet)
              && indexedTaken(isolated, photo.uri) <= 0
              && fullReads.get() == 2,
          "Receipt changes invalidate a cached fallback before rereading bytes");
    }
    previewlessRefresh(context, secondary);
  }

  private static void previewlessRefresh(Context context, String secondary) throws Exception {
    String folder = UUID.randomUUID().toString();
    // Keep fixture revisions distinct even if an earlier run left a published original.
    try (var fixture = new PhotoStorageChecks.Fixture(context, secondary, folder + "-RAW");
        var ledger = fixture.ledger()) {
      var isolated = fixture.isolatedContext();
      byte[] bytes =
          ByteBuffer.allocate(96)
              .order(ByteOrder.LITTLE_ENDIAN)
              .putInt(0x4f524949)
              .putInt(8)
              .putShort((short) 0)
              .putInt(0)
              .put(folder.getBytes(java.nio.charset.StandardCharsets.US_ASCII))
              .array();
      var source = fixture.source("previewless:", "NO-PREVIEW.ORI", bytes);
      var importer = new CameraPhotoImporter(isolated, ledger, PhotoStorage.PRIMARY);
      var result =
          importer.importPhoto(source, out -> out.write(bytes), folder, false, true, () -> false);
      require(result.imported, "Import a valid Olympus original without an embedded JPEG");
      var photo = fixture.photo(result.uri);
      require(
          photo.taken <= 0
              && photo.mediaRevision != null
              && result.uri.equals(photo.mediaRevision.canonical()),
          "Previewless gallery row carries the exact published Files revision");
      String canonical = result.uri.toString();
      var candidate = ledger.oriCaptures(List.of(canonical)).get(canonical);
      require(
          candidate != null
              && candidate.bytes() == bytes.length
              && candidate.seconds() == source.captureSeconds,
          "Previewless row has a positive capture receipt");

      var deny = new AtomicBoolean(true);
      var inspections = new AtomicInteger();
      // Keep unrelated MediaStore writes out of the no-change check while scanning real rows.
      var generation = new AtomicLong(1);
      ToLongBiFunction<Context, String> mediaGeneration =
          (unusedContext, unusedVolume) -> generation.get();
      GalleryIndex.MetadataInspector inspector =
          (archive, selected) -> {
            if (selected.uri.equals(photo.uri)) {
              inspections.incrementAndGet();
              if (deny.get()) throw new java.io.IOException("synthetic unavailable original");
            }
            return archive.inspectMetadata(selected);
          };
      Runnable unexpectedHash =
          () -> {
            throw new AssertionError("Missing metadata cannot start a capture proof");
          };
      Callable<Boolean> refresh =
          () ->
              GalleryIndex.rebuild(
                  isolated, false, () -> false, ledger, unexpectedHash, inspector, mediaGeneration);
      require(
          refresh.call()
              && inspections.get() == 1
              && deferredIndex(isolated)
              && indexedTaken(isolated, photo.uri) <= 0,
          "An unavailable original leaves an ordinary retry, with no receipt date");
      deny.set(false);
      require(
          refresh.call()
              && inspections.get() == 2
              && !deferredIndex(isolated)
              && indexedTaken(isolated, photo.uri) <= 0,
          "An ordinary retry completes the actual scan and settles the previewless revision");
      require(
          !refresh.call(), "An ordinary refresh with the same media generation skips the rebuild");
      require(inspections.get() == 2, "Skipping the rebuild also skips original inspection");

      generation.incrementAndGet();
      require(
          refresh.call()
              && inspections.get() == 3
              && !deferredIndex(isolated)
              && indexedTaken(isolated, photo.uri) <= 0,
          "A changed media generation rebuilds and settles without a receipt date");
      require(!refresh.call(), "The next ordinary refresh skips the published media generation");
      require(
          inspections.get() == 3, "The generation change caused only one additional inspection");

      var repository = new PhotoRepository(isolated);
      try {
        repository.sourcePreview(photo);
        throw new AssertionError("Previewless ORI cannot produce a JPEG preview");
      } catch (RawPreview.NoPreview expected) {
        // Original data remains available independently of the preview.
      }
      var sharing = new SharePreparation(isolated, repository).prepare(List.of(photo), true);
      var export = sharing.files.get(0);
      try {
        require(
            export.getName().endsWith(".ori")
                && java.util.Arrays.equals(
                    bytes, java.nio.file.Files.readAllBytes(export.toPath())),
            "Previewless original export retains the filename extension and exact bytes");
      } finally {
        require(export.delete(), "Remove the isolated previewless export");
      }

      ledger.bind(
          new CameraImportFile(
              "previewless:unknown", source.relativePath, bytes.length, source.sourceStamp, 0),
          ledger.known(source));
      require(
          refresh.call()
              && inspections.get() == 4
              && !deferredIndex(isolated)
              && indexedTaken(isolated, photo.uri) <= 0,
          "Changed receipt still invalidates the fresh index without supplying a fallback date");
    }
  }

  private static void yieldsAfterFirstChunk(
      Context context,
      PhotoRepository.Photo photo,
      ArchiveStore.RawMetadata metadata,
      Map<String, CameraImportLedger.OriCapture> candidates)
      throws Exception {
    var image = new ArrayList<>(List.of(photo));
    var foregroundReady = new CountDownLatch(1);
    var foregroundOwnsIo = new AtomicBoolean();
    var admitted = new CameraImportGate.Admission[1];
    var firstRead = new AtomicBoolean();
    AtomicInteger chunkChecks = new AtomicInteger();
    Thread intake =
        new Thread(
            () -> {
              long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
              if (CameraImportGate.tryLockAfterBackground(() -> System.nanoTime() >= deadline)) {
                try {
                  foregroundOwnsIo.set(true);
                } finally {
                  CameraImportGate.lock.unlock();
                }
              }
              foregroundReady.countDown();
            },
            "ori-proof-intake");
    try {
      String signature =
          OriGalleryCapture.apply(
              context,
              image,
              Map.of(ArchiveStore.key(photo), metadata),
              java.util.Set.of(),
              candidates,
              Map.of(),
              OriGalleryCapture.Previous.parse(null),
              () -> {
                // PhotoMove's bounded hash calls this after each successful stream read.
                if (firstRead.get() && chunkChecks.incrementAndGet() == 1) {
                  admitted[0] = CameraImportGate.tryAdmit();
                  require(admitted[0] != null, "Accept intake after optional original read begins");
                  intake.start();
                }
                return false;
              },
              () -> firstRead.set(true));
      require(
          firstRead.get()
              && chunkChecks.get() == 1
              && image.get(0).taken <= 0
              && OriGalleryCapture.Previous.parse(signature).deferred(),
          "Uncancelled gallery proof yields immediately after its first 64KiB chunk");
      require(
          foregroundReady.await(4, TimeUnit.SECONDS) && foregroundOwnsIo.get(),
          "Admitted foreground intake acquires I/O once the proof lease closes");
    } finally {
      if (admitted[0] != null) admitted[0].close();
      if (intake.isAlive()) intake.interrupt();
      intake.join(1000);
    }
  }

  private static boolean deferredIndex(Context context) {
    try (var index = new GalleryIndex(context);
        var row =
            index.getReadableDatabase().rawQuery("SELECT signature FROM state WHERE id=1", null)) {
      require(row.moveToFirst(), "Gallery writes its refresh state");
      return OriGalleryCapture.Previous.parse(row.getString(0)).deferred();
    }
  }

  private static void assertRejected(
      Context context,
      PhotoRepository.Photo photo,
      ArchiveStore.RawMetadata metadata,
      Map<String, CameraImportLedger.OriCapture> candidates,
      Runnable reading,
      boolean cancelled,
      String label)
      throws Exception {
    var selection = new ArrayList<>(List.of(photo));
    var inspected =
        metadata == null
            ? Map.<String, ArchiveStore.RawMetadata>of()
            : Map.of(ArchiveStore.key(photo), metadata);
    OriGalleryCapture.apply(
        context,
        selection,
        inspected,
        java.util.Set.of(),
        candidates,
        Map.of(),
        OriGalleryCapture.Previous.parse(null),
        () -> cancelled,
        reading);
    var visible = selection.get(0);
    require(visible.taken <= 0, label + " cannot supply a capture hint");
    if (!cancelled && photo.movedIdentity != null) {
      require(
          visible.sortTime() == visible.modified * 1000
              && visible.movedIdentity.archiveKey().equals(photo.movedIdentity.archiveKey())
              && visible.movedIdentity.tagSource().equals(photo.movedIdentity.tagSource()),
          label + " cannot retain an unverified move date or change archive/tag identity");
    }
  }

  static long indexedTaken(Context context, Uri expected) {
    try (var index = new GalleryIndex(context);
        var row =
            index
                .getReadableDatabase()
                .rawQuery(
                    "SELECT taken FROM photos WHERE uri=?", new String[] {expected.toString()})) {
      require(row.moveToFirst() && row.getCount() == 1, "Gallery keeps the selected ORI row");
      return row.getLong(0);
    }
  }
}
