package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class StorageUsageTest {
  @Test
  void distinguishesMissingMeasurementsFromFullAndEmptyDrives() {
    for (var s :
        java.util.List.of(
            new StorageUsage.Space(0, 0),
            new StorageUsage.Space(42, -1),
            new StorageUsage.Space(10, 11))) {
      assertFalse(s.known());
      assertEquals(-1, s.used());
    }
    var full = new StorageUsage.Space(1L << 40, 0);
    assertTrue(full.known());
    assertEquals(1000, full.perMille());
    assertEquals(1L << 40, full.used());
    assertEquals(0, new StorageUsage.Space(100, 100).used());
    assertEquals(750, new StorageUsage.Space(4000, 1000).perMille());
  }

  @Test
  void measuresOnlyPrivateTreesAndHonorsCancellation(@TempDir Path dir) throws Exception {
    Path originals = Files.write(dir.resolve("outside"), new byte[4096]);
    Path prepared = Files.createDirectory(dir.resolve("prepared"));
    Path imported = Files.createDirectories(dir.resolve("imported/assets/item"));
    Files.write(prepared.resolve("file.webp"), new byte[42]);
    Files.write(imported.resolve("tile.jpg"), new byte[35]);
    Files.createSymbolicLink(prepared.resolve("link"), originals);
    assertEquals(
        77,
        StorageUsage.previewBytes(
            () -> false, prepared, dir.resolve("imported"), dir.resolve("missing")));
    assertThrows(
        InterruptedIOException.class, () -> StorageUsage.previewBytes(() -> true, prepared));
    assertEquals(4096, Files.size(originals));
  }
}
