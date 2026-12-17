package jp.nano.rawgallery.camera;

import java.io.IOException;
import java.io.InterruptedIOException;
import jp.nano.rawgallery.PhotoStorage;

final class CameraImportRetry {
  private CameraImportRetry() {}

  static boolean canRetry(IOException failure, boolean staged) {
    return !(failure instanceof InterruptedIOException
        || failure instanceof CameraDocumentSource.OriginalAccessException
        || failure instanceof CameraDocumentSource.ListingException
        || failure instanceof MountedCameraCard.Unavailable
        || failure instanceof SavedPhotoConflict
        || (staged && failure instanceof PhotoStorage.Capacity));
  }
}
