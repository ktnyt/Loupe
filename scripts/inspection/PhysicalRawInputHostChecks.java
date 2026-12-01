package jp.nano.rawgallery.inspection;

import static jp.nano.rawgallery.inspection.PhysicalRawInputChecks.Operation.CLEANUP;
import static jp.nano.rawgallery.inspection.PhysicalRawInputChecks.Operation.PREPARE;
import static jp.nano.rawgallery.inspection.PhysicalRawInputChecks.Operation.VERIFY;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Set;
import javax.imageio.ImageIO;

/** Uses generated pixels and real files to check the clone's input contract. */
public final class PhysicalRawInputHostChecks {
  private static final String NONCE = "015ab81c530fd9a7";
  private static final String SESSION = "loupe-raw-handoff-" + NONCE;

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("raw-input-check-").toRealPath();
    Path external = Files.createDirectory(root.resolve("external"));
    Path internal = Files.createDirectory(root.resolve("internal"));
    Path handoff = external.resolve(SESSION);
    Path privateCopy = internal.resolve(SESSION).resolve("verified.rw2");
    Path source = handoff.resolve("input.rw2");
    Path digest = handoff.resolve("input.sha256");
    try {
      rejects(() -> PhysicalRawInputChecks.run(PREPARE, "../invalid", external, internal));
      Files.createDirectory(handoff);
      rejects(() -> PhysicalRawInputChecks.run(PREPARE, NONCE, external, internal));
      require(Files.isDirectory(handoff) && Files.notExists(privateCopy.getParent()));
      Files.delete(handoff);
      PhysicalRawInputChecks.run(PREPARE, NONCE, external, internal);
      rejects(() -> PhysicalRawInputChecks.run(PREPARE, NONCE, external, internal));
      rejects(() -> PhysicalRawInputChecks.run(VERIFY, NONCE, external, internal));
      rejects(() -> PhysicalRawInputChecks.load(NONCE, external, internal));

      byte[] rw2 = raw(24);
      Files.write(source, rw2);
      Files.writeString(digest, "0".repeat(64));
      rejects(() -> PhysicalRawInputChecks.run(VERIFY, NONCE, external, internal));
      Files.writeString(digest, "0".repeat(64) + "\n");
      rejects(() -> PhysicalRawInputChecks.run(VERIFY, NONCE, external, internal));
      require(Files.notExists(privateCopy.getParent().resolve("verify.part")));
      byte[] wrongHeader = rw2.clone();
      wrongHeader[2] = 42;
      writeTransfer(source, digest, wrongHeader);
      rejects(() -> PhysicalRawInputChecks.run(VERIFY, NONCE, external, internal));
      writeTransfer(source, digest, raw(8));
      rejects(() -> PhysicalRawInputChecks.run(VERIFY, NONCE, external, internal));
      writeTransfer(source, digest, Arrays.copyOf(rw2, 8));
      rejects(() -> PhysicalRawInputChecks.run(VERIFY, NONCE, external, internal));
      writeTransfer(source, digest, rw2);
      try (var sparse = new RandomAccessFile(source.toFile(), "rw")) {
        sparse.setLength(512L * 1024 * 1024 + 1);
      }
      rejects(() -> PhysicalRawInputChecks.run(VERIFY, NONCE, external, internal));
      writeTransfer(source, digest, rw2);

      Path extra = Files.createFile(handoff.resolve("unexpected"));
      rejects(() -> PhysicalRawInputChecks.run(VERIFY, NONCE, external, internal));
      rejects(() -> PhysicalRawInputChecks.run(CLEANUP, NONCE, external, internal));
      require(Files.isRegularFile(extra));
      Files.delete(extra);
      Path original = Files.move(handoff, external.resolve("parked"));
      Files.createDirectory(handoff);
      writeTransfer(source, digest, rw2);
      rejects(() -> PhysicalRawInputChecks.run(VERIFY, NONCE, external, internal));
      rejects(() -> PhysicalRawInputChecks.run(CLEANUP, NONCE, external, internal));
      require(Files.isRegularFile(source));
      Files.delete(source);
      Files.delete(digest);
      Files.delete(handoff);
      Files.move(original, handoff);
      Path outside = Files.move(source, root.resolve("outside"));
      Files.createSymbolicLink(source, outside);
      rejects(() -> PhysicalRawInputChecks.run(VERIFY, NONCE, external, internal));
      rejects(() -> PhysicalRawInputChecks.run(CLEANUP, NONCE, external, internal));
      require(Files.isSymbolicLink(source) && Files.isRegularFile(outside));
      Files.delete(source);
      Files.move(outside, source);

      var result = PhysicalRawInputChecks.run(VERIFY, NONCE, external, internal);
      require(result.file().toPath().equals(privateCopy) && result.bytes() == rw2.length);
      require(result.jpegWidth() == 73 && result.jpegHeight() == 29 && result.orientation() == 6);
      require(Files.notExists(handoff) && Arrays.equals(rw2, Files.readAllBytes(privateCopy)));
      require(PhysicalRawInputChecks.load(NONCE, external, internal).equals(result));
      rejects(() -> PhysicalRawInputChecks.run(VERIFY, NONCE, external, internal));
      Path privateOriginal = Files.move(privateCopy.getParent(), internal.resolve("parked"));
      Files.createDirectory(privateCopy.getParent());
      rejects(() -> PhysicalRawInputChecks.load(NONCE, external, internal));
      rejects(() -> PhysicalRawInputChecks.run(CLEANUP, NONCE, external, internal));
      require(Files.isDirectory(privateCopy.getParent()));
      Files.delete(privateCopy.getParent());
      Files.move(privateOriginal, privateCopy.getParent());
      Files.setPosixFilePermissions(
          privateCopy, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
      rejects(() -> PhysicalRawInputChecks.load(NONCE, external, internal));
      byte[] tampered = rw2.clone();
      tampered[tampered.length / 2] ^= 1;
      Files.write(privateCopy, tampered);
      Files.setPosixFilePermissions(privateCopy, Set.of(PosixFilePermission.OWNER_READ));
      rejects(() -> PhysicalRawInputChecks.load(NONCE, external, internal));
      PhysicalRawInputChecks.run(CLEANUP, NONCE, external, internal);
      require(
          Files.notExists(privateCopy.getParent())
              && Files.notExists(internal.resolve(SESSION + ".owner")));
      rejects(() -> PhysicalRawInputChecks.run(CLEANUP, NONCE, external, internal));
      System.out.println("PASS physical RAW input host guards");
    } finally {
      try (var files = Files.walk(root)) {
        for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
          Files.delete(file);
        }
      }
    }
  }

  private static byte[] raw(int firstIfd) throws IOException {
    try (var bytes = new ByteArrayOutputStream()) {
      ByteBuffer header = ByteBuffer.allocate(firstIfd + 18).order(ByteOrder.LITTLE_ENDIAN);
      header.put((byte) 'I').put((byte) 'I').putShort((short) 0x55).putInt(firstIfd);
      header.position(firstIfd);
      header.putShort((short) 1);
      header.putShort((short) 0x0112).putShort((short) 3).putInt(1).putInt(6);
      header.putInt(0);
      bytes.write(header.array());
      require(ImageIO.write(new BufferedImage(73, 29, BufferedImage.TYPE_INT_RGB), "JPEG", bytes));
      return bytes.toByteArray();
    }
  }

  private static void writeTransfer(Path source, Path digest, byte[] bytes) throws Exception {
    Files.write(source, bytes);
    String hex = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    Files.writeString(digest, hex + "\n", StandardCharsets.US_ASCII);
  }

  @FunctionalInterface
  private interface Attempt {
    void run() throws IOException;
  }

  private static void rejects(Attempt attempt) throws IOException {
    try {
      attempt.run();
    } catch (IOException rejected) {
      return;
    }
    throw new AssertionError("Accepted invalid physical RAW input");
  }

  private static void require(boolean condition) {
    if (!condition) throw new AssertionError("Physical RAW input host check failed");
  }
}
