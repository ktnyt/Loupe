package jp.nano.rawgallery;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.camera.CameraImportGate;
import jp.nano.rawgallery.camera.CameraImportLedger;
import jp.nano.rawgallery.camera.CameraImportLedger.OriCapture;
import jp.nano.rawgallery.camera.CameraPhotoPublisher;
import jp.nano.rawgallery.camera.MediaTypes;
import jp.nano.rawgallery.camera.OriMediaStore;

/** Recovers a display-only date for an inspected ORI whose original has no capture EXIF. */
final class OriGalleryCapture {
  static final String MARKER = ":ori-capture-v1:";

  private OriGalleryCapture() {}

  record Previous(
      String base,
      String candidates,
      Set<String> proofs,
      Set<String> deferredDocuments,
      boolean deferred) {
    static Previous parse(String signature) {
      int marker = signature == null ? -1 : signature.lastIndexOf(MARKER);
      if (marker < 0) return new Previous(signature, "", Set.of(), Set.of(), false);
      String[] fields = signature.substring(marker + MARKER.length()).split(":", 4);
      boolean retry = fields.length >= 3 && "retry".equals(fields[2]);
      return new Previous(
          signature.substring(0, marker),
          fields[0],
          tokens(fields, 1),
          retry ? tokens(fields, 3) : Set.of(),
          retry);
    }

    private static Set<String> tokens(String[] fields, int index) {
      return index >= fields.length || fields[index].isEmpty()
          ? Set.of()
          : Set.copyOf(List.of(fields[index].split(",")));
    }
  }

  static Map<String, OriCapture> candidates(
      CameraImportLedger ledger, List<PhotoRepository.Photo> photos) {
    List<String> uris =
        photos.stream()
            .filter(OriGalleryCapture::managedOri)
            .filter(photo -> photo.mediaRevision != null)
            .map(photo -> photo.mediaRevision.canonical().toString())
            .distinct()
            .collect(java.util.stream.Collectors.toList());
    return uris.isEmpty() ? Map.of() : ledger.oriCaptures(uris);
  }

  static String fingerprint(Map<String, OriCapture> candidates) throws IOException {
    StringBuilder canonical = new StringBuilder();
    new TreeMap<>(candidates)
        .forEach(
            (uri, value) ->
                canonical
                    .append(uri)
                    .append('\n')
                    .append(value.sha256())
                    .append('\n')
                    .append(value.bytes())
                    .append('\n')
                    .append(value.seconds())
                    .append('\n'));
    return PhotoRepository.digest(canonical.toString());
  }

  static String apply(
      Context context,
      List<PhotoRepository.Photo> photos,
      Map<String, ArchiveStore.RawMetadata> metadata,
      Set<Uri> noPreviews,
      Map<String, OriCapture> candidates,
      Map<String, PhotoRepository.Photo> previousPhotos,
      Previous previousProof,
      BooleanSupplier cancelled,
      Runnable fullRead)
      throws IOException {
    var proved = new java.util.TreeSet<String>();
    var deferredDocuments = new java.util.TreeSet<String>();
    boolean deferred = false;
    for (int index = 0; index < photos.size() && !cancelled.getAsBoolean(); index++) {
      var photo = photos.get(index);
      if (!managedOri(photo) || photo.taken > 0) continue;
      // An old move identity can retain a sort time after the underlying original changed.
      if (photo.movedIdentity != null && photo.movedIdentity.sortTime() > 0) {
        photo =
            photo.withIdentity(
                new PhotoMoveStore.Identity(
                    photo.movedIdentity.archiveKey(), photo.movedIdentity.tagSource(), 0));
        photos.set(index, photo);
      }
      var meta = metadata.get(ArchiveStore.key(photo));
      var revision = photo.mediaRevision;
      if (revision == null || noPreviews.contains(photo.uri) || meta != null && meta.taken > 0)
        continue;
      var candidate = candidates.get(revision.canonical().toString());
      if (candidate == null || candidate.bytes() != photo.size) continue;
      String proof =
          PhotoRepository.digest(
              photo.snapshotCacheKey() + "\n" + candidate.sha256() + "\n" + candidate.seconds());
      var previous = previousPhotos.get(photo.uri.toString());
      long taken = candidate.seconds() * 1000;
      boolean reuse =
          previous != null
              && revision.equals(previous.mediaRevision)
              && previous.size == photo.size
              && previous.name.equals(photo.name)
              && previous.folder.equals(photo.folder)
              && (previousProof.proofs().contains(proof) && previous.taken == taken
                  || previousProof.deferredDocuments().contains(proof) && previous.taken <= 0);
      Proof result =
          meta == null
              ? Proof.DEFERRED
              : verify(context, photo, candidate, reuse, cancelled, fullRead);
      if (result == Proof.DEFERRED) deferred = true;
      // A complete, unchanged MediaStore snapshot can retain an earlier proof. A SAF
      // pathname cannot prove that its document still links the same bytes while I/O is deferred.
      if (result == Proof.PROVED || result == Proof.DEFERRED && reuse && mediaReference(photo)) {
        photos.set(index, photo.withTaken(taken));
        proved.add(proof);
      } else if (result == Proof.DEFERRED && reuse) {
        deferredDocuments.add(proof);
      }
    }
    return MARKER
        + fingerprint(candidates)
        + ":"
        + String.join(",", proved)
        + (deferred ? ":retry:" + String.join(",", deferredDocuments) : "");
  }

  private static boolean managedOri(PhotoRepository.Photo photo) {
    return !photo.isArchived()
        && MediaTypes.INSTANCE.isOri(photo.name)
        && OriMediaStore.managedFolder(photo.albumFolder());
  }

  private enum Proof {
    PROVED,
    INVALID,
    DEFERRED
  }

  private static boolean mediaReference(PhotoRepository.Photo photo) {
    return "media".equals(photo.uri.getAuthority());
  }

  private static Proof verify(
      Context context,
      PhotoRepository.Photo photo,
      OriCapture candidate,
      boolean reuse,
      BooleanSupplier cancelled,
      Runnable fullRead) {
    var revision = photo.mediaRevision;
    var canonical = revision.canonical();
    boolean document = !mediaReference(photo);
    BooleanSupplier stopped =
        () ->
            cancelled.getAsBoolean()
                || Thread.currentThread().isInterrupted()
                || CameraImportGate.hasAcceptedTransfer();
    try (var lease = CameraImportGate.tryBeginMetadataRead()) {
      if (lease == null || stopped.getAsBoolean()) return Proof.DEFERRED;
      if (!sameRow(context, photo, stopped)) return Proof.INVALID;
      if (document) PhotoRepository.verifyStagedDocument(context, canonical, photo);
      if (stopped.getAsBoolean()) return Proof.DEFERRED;
      if (reuse) return Proof.PROVED;
      var resolver = context.getContentResolver();
      var original = MediaStore.setRequireOriginal(canonical);
      try (var file = resolver.openFileDescriptor(original, "r")) {
        if (file == null) return Proof.DEFERRED;
        var witness = StagedFileWitness.read(file, photo.size);
        fullRead.run();
        try (var input = new ParcelFileDescriptor.AutoCloseInputStream(file.dup())) {
          PhotoMove.verifyStagedBytes(input, photo.size, candidate.sha256(), stopped);
        }
        if (stopped.getAsBoolean()) return Proof.DEFERRED;
        witness.requireSame(file);
        try (var current = resolver.openFileDescriptor(original, "r")) {
          if (current == null) return Proof.DEFERRED;
          witness.requireSame(current);
        }
        if (!sameRow(context, photo, stopped)) return Proof.INVALID;
        if (document) PhotoRepository.verifyStagedDocument(context, canonical, photo);
        return stopped.getAsBoolean() ? Proof.DEFERRED : Proof.PROVED;
      }
    } catch (PhotoMove.Failure mismatch) {
      return Proof.INVALID;
    } catch (StagedFileWitness.Changed changed) {
      return changed.getCause() == null ? Proof.INVALID : Proof.DEFERRED;
    } catch (IOException | RuntimeException unavailable) {
      return Proof.DEFERRED;
    }
  }

  private static boolean sameRow(
      Context context, PhotoRepository.Photo photo, BooleanSupplier cancelled) throws IOException {
    var revision = photo.mediaRevision;
    return CameraPhotoPublisher.matchesOriRevision(
        context,
        revision.canonical(),
        photo.name,
        photo.albumFolder(),
        photo.size,
        revision.epoch(),
        revision.added(),
        revision.modified(),
        cancelled);
  }
}
