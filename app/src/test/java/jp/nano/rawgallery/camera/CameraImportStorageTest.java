package jp.nano.rawgallery.camera;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InterruptedIOException;
import org.junit.jupiter.api.Test;

class CameraImportStorageTest {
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

  @Test
  void cancellationChecksBothTheOperationAndThread() throws InterruptedIOException {
    CameraImportStorage.checkCancellation(() -> false);
    var stopped =
        assertThrows(
            InterruptedIOException.class, () -> CameraImportStorage.checkCancellation(() -> true));
    assertEquals("Import cancelled", stopped.getMessage());

    Thread.currentThread().interrupt();
    try {
      assertThrows(
          InterruptedIOException.class, () -> CameraImportStorage.checkCancellation(() -> false));
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void contentMatchesOnlyWhenLengthAndFingerprintBothMatch() {
    assertTrue(CameraImportStorage.sameContent(10, "sha", 10, "sha"));
    assertFalse(CameraImportStorage.sameContent(10, "sha", 11, "sha"));
    assertFalse(CameraImportStorage.sameContent(10, "sha", 10, "changed"));
    assertFalse(CameraImportStorage.sameContent(10, "sha", 10, null));
    assertFalse(CameraImportStorage.sameContent(10, null, 10, "sha"));
  }
}
