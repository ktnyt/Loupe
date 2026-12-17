package jp.nano.rawgallery.camera;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InterruptedIOException;
import org.junit.jupiter.api.Test;

class CameraImportStorageTest {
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
