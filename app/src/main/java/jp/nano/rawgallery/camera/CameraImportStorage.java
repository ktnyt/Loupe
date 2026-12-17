package jp.nano.rawgallery.camera;

import java.io.InterruptedIOException;
import java.util.function.BooleanSupplier;

final class CameraImportStorage {
  private CameraImportStorage() {}

  static void checkCancellation(BooleanSupplier cancelled) throws InterruptedIOException {
    if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
      throw new InterruptedIOException("Import cancelled");
  }

  static boolean sameContent(
      long expectedBytes, String expectedSha, long actualBytes, String actualSha) {
    return expectedBytes == actualBytes && expectedSha != null && expectedSha.equals(actualSha);
  }
}
