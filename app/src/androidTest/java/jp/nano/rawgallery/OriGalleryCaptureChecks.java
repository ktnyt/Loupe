package jp.nano.rawgallery;

import static jp.nano.rawgallery.camera.StagedLedgerChecks.require;

import android.content.Context;
import android.net.Uri;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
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
      byte[] bytes = withoutCapture();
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

      var staleIdentity = new PhotoMoveStore.Identity("old-archive", "old-tag", capture + 2000);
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
              new PhotoRepository.MediaRevision(
                  revision.canonical(),
                  revision.epoch() + "-changed",
                  revision.added(),
                  revision.modified()),
              new PhotoRepository.MediaRevision(
                  revision.canonical(),
                  revision.epoch(),
                  revision.added() + 1,
                  revision.modified()),
              new PhotoRepository.MediaRevision(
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

      AtomicInteger fullReads = new AtomicInteger();
      require(
          GalleryIndex.rebuild(isolated, true, () -> false, ledger, fullReads::incrementAndGet),
          "Publish a verified receipt capture in the gallery index");
      require(
          indexedTaken(isolated, photo.uri) == capture && fullReads.get() == 1,
          "First receipt capture requires one full-original verification");
      require(
          GalleryIndex.rebuild(isolated, true, () -> false, ledger, fullReads::incrementAndGet),
          "Force-refresh the same proved revision");
      require(
          indexedTaken(isolated, photo.uri) == capture && fullReads.get() == 1,
          "Forced refresh reuses the exact proved revision without another full read");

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
              && fullReads.get() == 1,
          "Receipt changes invalidate a cached fallback before rereading bytes");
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
        context, selection, inspected, candidates, Map.of(), Set.of(), () -> cancelled, reading);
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
