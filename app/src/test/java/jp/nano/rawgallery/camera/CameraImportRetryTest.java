package jp.nano.rawgallery.camera;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InterruptedIOException;
import jp.nano.rawgallery.PhotoStorage;
import jp.nano.rawgallery.camera.CameraDocumentSource.OriginalAccessException;
import org.junit.jupiter.api.Test;

class CameraImportRetryTest {
  @Test
  void capacityStopsOnlyStagedImportsAndOriginalAccessAlwaysStops() throws Exception {
    // Keep non-public exception constructors out of the production API.
    var capacity = PhotoStorage.Capacity.class.getDeclaredConstructor(String.class);
    capacity.setAccessible(true);
    var full = capacity.newInstance("Storage full");
    assertTrue(CameraImportRetry.canRetry(full, false));
    assertFalse(CameraImportRetry.canRetry(full, true));

    var original =
        OriginalAccessException.class.getDeclaredConstructor(OriginalAccessException.Reason.class);
    original.setAccessible(true);
    for (var reason : OriginalAccessException.Reason.values()) {
      var failure = original.newInstance(reason);
      assertFalse(CameraImportRetry.canRetry(failure, false), reason.name());
      assertFalse(CameraImportRetry.canRetry(failure, true), reason.name());
    }
  }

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
