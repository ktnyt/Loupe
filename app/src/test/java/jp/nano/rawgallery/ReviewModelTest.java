package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReviewModelTest {
  @TempDir Path directory;

  private byte[] fixture() throws IOException {
    return Files.readAllBytes(
        Path.of(
            System.getProperty("loupe.repoRoot"),
            "app/src/androidTest/assets/efficientdet_lite0.tflite"));
  }

  private static ReviewModel.Source source(byte[] bytes) {
    return staging -> ReviewModel.copy(new ByteArrayInputStream(bytes), staging);
  }

  @Test
  void publishesOnceAndRevalidatesOfflineAfterRestart() throws Exception {
    var model = new ReviewModel();
    File target = directory.resolve("model").toFile();
    var bytes = fixture();
    assertFalse(model.load(target));
    assertTrue(
        model.install(
            target,
            staging -> {
              source(bytes).fetch(staging);
              assertFalse(target.exists());
              assertFalse(model.load(target));
            }));
    assertArrayEquals(bytes, Files.readAllBytes(target.toPath()));
    var restarted = new ReviewModel();
    assertTrue(restarted.install(target, unused -> fail("attempted network for valid file")));
    bytes[42] ^= 1;
    Files.write(target.toPath(), bytes);
    assertFalse(new ReviewModel().load(target));
  }

  @Test
  void rejectsWrongLengthDigestAndPartialTransfersThenRetries() throws Exception {
    var model = new ReviewModel();
    File target = directory.resolve("model").toFile();
    var bytes = fixture();
    byte[] changed = bytes.clone();
    changed[0] ^= 1;
    assertFalse(model.install(target, source(changed)));
    assertFalse(model.install(target, source(Arrays.copyOf(bytes, bytes.length - 1))));
    var oversized = new ByteArrayInputStream(Arrays.copyOf(bytes, bytes.length + 1024));
    assertFalse(model.install(target, staging -> ReviewModel.copy(oversized, staging)));
    assertEquals(1023, oversized.available());
    assertFalse(
        model.install(
            target,
            staging -> {
              Files.write(staging.toPath(), new byte[] {1});
              throw new IOException("connection lost");
            }));
    try (var files = Files.list(directory)) {
      assertEquals(0, files.count());
    }
    Files.write(target.toPath(), changed);
    var attempts = new AtomicInteger();
    assertFalse(
        model.install(
            target,
            staging -> {
              attempts.incrementAndGet();
              throw new IOException("offline");
            }));
    assertEquals(1, attempts.get());
    assertArrayEquals(changed, Files.readAllBytes(target.toPath()));
    assertTrue(model.install(target, source(bytes)));
    assertTrue(new ReviewModel().load(target));
  }
}
