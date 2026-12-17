package jp.nano.rawgallery.camera;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InterruptedIOException;
import org.junit.jupiter.api.Test;

class CameraImportRetryTest {
  @Test
  void retriesOrdinaryIoButStopsForCancellationOrSourceAndDestinationConflicts() {
    assertTrue(CameraImportRetry.canRetry(new IOException("Read failed"), false));
    assertTrue(CameraImportRetry.canRetry(new IOException("Read failed"), true));
    for (var failure :
        new IOException[] {
          new InterruptedIOException("Import cancelled"),
          new CameraDocumentSource.ListingException(
              CameraDocumentSource.ListingException.Reason.CHANGED),
          new MountedCameraCard.Unavailable("Card unavailable"),
          SavedPhotoConflict.originalMismatch(),
          SavedPhotoConflict.sourceChanged(),
          SavedPhotoConflict.destinationChanged(),
          SavedPhotoConflict.transferExists(),
          SavedPhotoConflict.destinationExists()
        }) {
      assertFalse(CameraImportRetry.canRetry(failure, false));
      assertFalse(CameraImportRetry.canRetry(failure, true));
    }
  }
}
