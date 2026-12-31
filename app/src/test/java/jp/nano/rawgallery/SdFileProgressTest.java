package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import jp.nano.rawgallery.camera.SdFileProgress;
import org.junit.jupiter.api.Test;

class SdFileProgressTest {
  private SdFileProgress.Snapshot progress(long bytes, long total, long seconds) {
    return new SdFileProgress.Snapshot(SdFileProgress.Phase.VIDEO, bytes, total, seconds, 1);
  }

  @Test
  void largeFilesDoNotRoundUpOrOverflow() {
    assertEquals(75, progress(3L << 30, 4L << 30, 0).percent());
    assertEquals(99, progress(Long.MAX_VALUE - 1, Long.MAX_VALUE, 0).percent());
    assertEquals(100, progress(4L << 30, 4L << 30, 0).percent());
  }

  @Test
  void onlyReportsKnownValuesAndActualTimeWithoutProgress() {
    assertEquals(-1, progress(1024, -1, 5).percent());
    assertEquals("1.0 KiB", ImportProgressPresentation.fileDetail(progress(1024, -1, 4)));
    assertEquals(
        "1.0 KiB / 2.0 KiB · 5秒間進捗なし",
        ImportProgressPresentation.fileDetail(progress(1024, 2048, 5)));
  }
}
