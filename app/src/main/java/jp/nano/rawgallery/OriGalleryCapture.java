package jp.nano.rawgallery;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.camera.CameraImportGate;
import jp.nano.rawgallery.camera.CameraImportLedger;
import jp.nano.rawgallery.camera.CameraImportLedger.OriCapture;
import jp.nano.rawgallery.camera.CameraPhotoPublisher;
import jp.nano.rawgallery.camera.MediaSaver;
import jp.nano.rawgallery.camera.MediaTypes;
import jp.nano.rawgallery.camera.OriMediaStore;

/** Recovers a display-only date for an inspected ORI whose original has no capture EXIF. */
final class OriGalleryCapture {
  static final String MARKER = ":ori-capture-v1:";

  private OriGalleryCapture() {}

  record Previous(String base, String candidates, Set<String> proofs) {
    static Previous parse(String signature) {
      int marker = signature == null ? -1 : signature.lastIndexOf(MARKER);
      if (marker < 0) return new Previous(signature, "", Set.of());
      String[] fields = signature.substring(marker + MARKER.length()).split(":", 2);
      var proofs = new HashSet<String>();
      if (fields.length == 2 && !fields[1].isEmpty()) proofs.addAll(List.of(fields[1].split(",")));
      return new Previous(signature.substring(0, marker), fields[0], proofs);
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
      Map<String, OriCapture> candidates,
      Map<String, PhotoRepository.Photo> previousPhotos,
      Set<String> previousProofs,
      BooleanSupplier cancelled,
      Runnable fullRead)
      throws IOException {
    var proved = new java.util.TreeSet<String>();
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
      if (meta == null || meta.taken > 0 || revision == null) continue;
      var candidate = candidates.get(revision.canonical().toString());
      if (candidate == null || candidate.bytes() != photo.size) continue;
      String proof =
          PhotoRepository.digest(
              photo.snapshotCacheKey() + "\n" + candidate.sha256() + "\n" + candidate.seconds());
      var previous = previousPhotos.get(photo.uri.toString());
      long taken = candidate.seconds() * 1000;
      boolean reuse =
          previousProofs.contains(proof)
              && previous != null
              && revision.equals(previous.mediaRevision)
              && previous.size == photo.size
              && previous.taken == taken;
      if (verified(context, photo, candidate, reuse, cancelled, fullRead)) {
        photos.set(index, photo.withTaken(taken));
        proved.add(proof);
      }
    }
    return MARKER + fingerprint(candidates) + ":" + String.join(",", proved);
  }

  private static boolean managedOri(PhotoRepository.Photo photo) {
    return !photo.isArchived()
        && MediaTypes.INSTANCE.isOri(photo.name)
        && OriMediaStore.managedFolder(photo.albumFolder());
  }

  private static boolean verified(
      Context context,
      PhotoRepository.Photo photo,
      OriCapture candidate,
      boolean reuse,
      BooleanSupplier cancelled,
      Runnable fullRead) {
    var revision = photo.mediaRevision;
    var canonical = revision.canonical();
    boolean document = !"media".equals(photo.uri.getAuthority());
    try (var lease = CameraImportGate.tryBeginMetadataRead()) {
      if (lease == null
          || cancelled.getAsBoolean()
          || !sameRow(context, photo, cancelled)
          || document && !PhotoRepository.matchesStagedDocument(context, canonical, photo))
        return false;
      if (reuse) return !cancelled.getAsBoolean();
      var resolver = context.getContentResolver();
      var original = MediaStore.setRequireOriginal(canonical);
      try (var file = resolver.openFileDescriptor(original, "r")) {
        var witness = StagedFileWitness.read(file, photo.size);
        fullRead.run();
        try (var input = new ParcelFileDescriptor.AutoCloseInputStream(file.dup())) {
          if (!MediaSaver.INSTANCE.matchesSavedBytes(
              input, photo.size, candidate.sha256(), cancelled)) return false;
        }
        witness.requireSame(file);
        try (var current = resolver.openFileDescriptor(original, "r")) {
          witness.requireSame(current);
        }
        return !cancelled.getAsBoolean()
            && sameRow(context, photo, cancelled)
            && (!document || PhotoRepository.matchesStagedDocument(context, canonical, photo));
      }
    } catch (IOException | RuntimeException unavailable) {
      return false;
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
