package jp.nano.rawgallery.camera;

import java.io.IOException;
import java.io.InterruptedIOException;
import jp.nano.rawgallery.PhotoStorage;
import jp.nano.rawgallery.camera.CameraDocumentSource.OriginalAccessException;

/** Only failures observed at an individual original's input boundary can be skipped. */
final class SdItemFailure {
  private SdItemFailure() {}

  enum Phase {
    SOURCE_CHECK,
    PREPARE,
    COPY,
    SAVED_CHECK,
    PUBLISH,
    RECOVER,
    INDEX_RETRY,
    INDEX_RECOVERY,
    VIDEO_COPY,
    VIDEO_VERIFY
  }

  static boolean isolated(IOException failure) {
    if (failure.getSuppressed().length != 0 || failure.getCause() != null) return false;
    return failure instanceof CameraDocumentSource.ZeroRead
        || (failure instanceof OriginalAccessException original && original.isolatedRead);
  }

  static String reason(Exception failure) {
    if (failure.getSuppressed().length != 0) return "CLEANUP_FAILED";
    if (failure instanceof CameraDocumentSource.ZeroRead) return "ORIGINAL_UNAVAILABLE";
    if (failure instanceof OriginalAccessException original)
      return "ORIGINAL_" + original.reason.name();
    if (failure instanceof CameraDocumentSource.ListingException listing)
      return "LISTING_" + listing.reason.name();
    if (failure instanceof PhotoStorage.Capacity) return "STORAGE_CAPACITY";
    if (failure instanceof PhotoStorage.Unavailable) return "STORAGE_UNAVAILABLE";
    if (failure instanceof MountedCameraCard.Unavailable unavailable)
      return unavailable.reason.name();
    if (failure instanceof SavedPhotoConflict) return "SAVED_CONFLICT";
    if (failure instanceof InterruptedIOException) return "INTERRUPTED";
    if (failure instanceof SecurityException || failure.getCause() instanceof SecurityException)
      return "SECURITY";
    return failure instanceof IOException ? "IO" : "RUNTIME";
  }
}
