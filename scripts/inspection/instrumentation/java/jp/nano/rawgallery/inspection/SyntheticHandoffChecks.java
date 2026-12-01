package jp.nano.rawgallery.inspection;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.regex.Pattern;

/** A clone-private marker authorizes one known synthetic file in the external cache. */
final class SyntheticHandoffChecks {
  private static final Pattern SESSION = Pattern.compile("[0-9a-f]{16}");
  private static final byte[] EXPECTED =
      "LOUPE_SYNTHETIC_HANDOFF_V1\n".getBytes(StandardCharsets.US_ASCII);
  private static final LinkOption NO_LINKS = LinkOption.NOFOLLOW_LINKS;
  private static final int MAX_KEY_BYTES = 256;

  enum Operation {
    PREPARE("synthetic-handoff-prepare"),
    VERIFY("synthetic-handoff-verify"),
    CLEANUP("synthetic-handoff-cleanup");

    final String mode;

    Operation(String mode) {
      this.mode = mode;
    }
  }

  static Operation operation(String mode) {
    for (Operation operation : Operation.values()) {
      if (operation.mode.equals(mode)) return operation;
    }
    return null;
  }

  static boolean validSession(String session) {
    return session != null && SESSION.matcher(session).matches();
  }

  static void run(Operation operation, String session, Path external, Path internal)
      throws IOException {
    require(operation != null && validSession(session));
    requireDirectory(external);
    requireDirectory(internal);
    String name = "loupe-handoff-" + session;
    Path directory = external.resolve(name);
    Path payload = directory.resolve("synthetic.bin");
    Path marker = internal.resolve(name + ".owner");
    if (operation == Operation.PREPARE) {
      require(Files.notExists(marker, NO_LINKS));
      Files.createDirectory(directory);
      boolean markerCreated = false;
      try {
        byte[] key = directoryKey(directory);
        Files.createFile(marker);
        markerCreated = true;
        Files.write(marker, key, StandardOpenOption.WRITE, NO_LINKS);
      } catch (IOException | RuntimeException failure) {
        // Creation owns the empty directory. Do not remove any entry placed there.
        if (markerCreated) {
          try {
            Files.delete(marker);
          } catch (IOException cleanup) {
            failure.addSuppressed(cleanup);
          }
        }
        try {
          Files.delete(directory);
        } catch (IOException cleanup) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
      return;
    }

    require(Files.isRegularFile(marker, NO_LINKS));
    long keySize = Files.size(marker);
    require(keySize > 0 && keySize <= MAX_KEY_BYTES);
    if (operation == Operation.CLEANUP && Files.notExists(directory, NO_LINKS)) {
      // Recover if the previous cleanup stopped after removing the external directory.
      removeMarker(marker);
      return;
    }
    require(Arrays.equals(Files.readAllBytes(marker), directoryKey(directory)));
    try (var entries = Files.list(directory)) {
      require(entries.allMatch(path -> path.equals(payload)));
    }
    boolean absent = Files.notExists(payload, NO_LINKS);
    if (!absent) require(Files.isRegularFile(payload, NO_LINKS));
    if (operation == Operation.VERIFY) {
      require(!absent && Files.size(payload) == EXPECTED.length);
      try (var input = Files.newInputStream(payload, NO_LINKS)) {
        for (byte value : EXPECTED) require(input.read() == Byte.toUnsignedInt(value));
        require(input.read() == -1);
      }
    } else {
      if (!absent) Files.delete(payload);
      Files.delete(directory);
      require(Files.notExists(directory, NO_LINKS));
      removeMarker(marker);
    }
  }

  private static byte[] directoryKey(Path directory) throws IOException {
    requireDirectory(directory);
    var attributes = Files.readAttributes(directory, BasicFileAttributes.class, NO_LINKS);
    Object key = attributes.fileKey();
    require(attributes.isDirectory() && key != null);
    byte[] bytes = key.toString().getBytes(StandardCharsets.UTF_8);
    require(bytes.length > 0 && bytes.length <= MAX_KEY_BYTES);
    return bytes;
  }

  private static void requireDirectory(Path directory) throws IOException {
    require(Files.isDirectory(directory, NO_LINKS) && directory.equals(directory.toRealPath()));
  }

  private static void removeMarker(Path marker) throws IOException {
    Files.delete(marker);
    require(Files.notExists(marker, NO_LINKS));
  }

  private static void require(boolean condition) throws IOException {
    if (!condition) throw new IOException("Synthetic handoff guard failed");
  }
}
