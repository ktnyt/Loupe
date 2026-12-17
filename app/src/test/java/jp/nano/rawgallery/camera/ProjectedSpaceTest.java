package jp.nano.rawgallery.camera;

import org.junit.jupiter.api.Test;

final class ProjectedSpaceTest {
  @Test
  void checkProjectedSpace() {
    long reserve = 1L << 30;
    long upcoming = 48L << 20;
    if (!CameraImportPreviewQueue.hasProjectedSpace(reserve + upcoming, upcoming)
        || CameraImportPreviewQueue.hasProjectedSpace(reserve + upcoming - 1, upcoming)
        || !CameraImportPreviewQueue.hasProjectedSpace(reserve, 0)
        || CameraImportPreviewQueue.hasProjectedSpace(reserve - 1, 0)
        || CameraImportPreviewQueue.hasProjectedSpace(Long.MAX_VALUE, Long.MAX_VALUE))
      throw new AssertionError("Incorrect space reservation for a projected original write");
  }
}
