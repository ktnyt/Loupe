package jp.nano.rawgallery.inspection;

import android.content.Context;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Set;
import jp.nano.rawgallery.RawPreview;

/** Accepts one verified input into clone-private storage for separately gated trials. */
public final class PhysicalRawInputChecks {
  // The original cache can materialize inputs of at most 512 MiB.
  private static final long MAX_INPUT_BYTES = 512L * 1024 * 1024;
  private static final long PREVIEW_HEADROOM = 128L * 1024 * 1024;
  private static final int DIGEST_TEXT_BYTES = 65;
  private static final String EXTERNAL_INPUT = "input.rw2";
  private static final String EXTERNAL_DIGEST = "input.sha256";
  private static final String PRIVATE_INPUT = "verified.rw2";
  private static final String PRIVATE_DIGEST = "verified.sha256";
  private static final String PRIVATE_PART = "verify.part";
  private static final LinkOption NO_LINKS = LinkOption.NOFOLLOW_LINKS;
  private static final Set<PosixFilePermission> READ_ONLY = Set.of(PosixFilePermission.OWNER_READ);

  enum Operation {
    PREPARE("raw-input-prepare"),
    VERIFY("raw-input-verify"),
    CLEANUP("raw-input-cleanup");

    final String mode;

    Operation(String mode) {
      this.mode = mode;
    }
  }

  public record Input(File file, long bytes, int jpegWidth, int jpegHeight, int orientation) {
    @Override
    public String toString() {
      return "Verified RAW input";
    }
  }

  private record Session(Path external, Path internal, Path marker) {
    Session(String session, Path externalCache, Path privateCache) {
      this(
          externalCache.resolve("loupe-raw-handoff-" + session),
          privateCache.resolve("loupe-raw-handoff-" + session),
          privateCache.resolve("loupe-raw-handoff-" + session + ".owner"));
    }
  }

  private PhysicalRawInputChecks() {}

  static Operation operation(String mode) {
    for (Operation operation : Operation.values()) {
      if (operation.mode.equals(mode)) return operation;
    }
    return null;
  }

  static Input run(Operation operation, String session, Path external, Path internal)
      throws IOException {
    Session handoff = checkedSession(session, external, internal);
    switch (operation) {
      case PREPARE -> prepare(handoff);
      case VERIFY -> {
        return verify(handoff);
      }
      case CLEANUP -> cleanup(handoff);
    }
    return null;
  }

  public static Input load(Context target, String session) throws IOException {
    var caches = IsolationInstrumentation.handoffCaches(target);
    return load(session, caches.external(), caches.internal());
  }

  static Input load(String session, Path external, Path internal) throws IOException {
    Session handoff = checkedSession(session, external, internal);
    require(Files.notExists(handoff.external, NO_LINKS));
    checkOwned(handoff, false, true);
    checkEntries(handoff.internal, PRIVATE_INPUT, PRIVATE_DIGEST);
    return readVerified(handoff.internal);
  }

  private static Session checkedSession(String session, Path external, Path internal)
      throws IOException {
    require(SyntheticHandoffChecks.validSession(session) && !external.equals(internal));
    SyntheticHandoffChecks.requireDirectory(external);
    SyntheticHandoffChecks.requireDirectory(internal);
    return new Session(session, external, internal);
  }

  private static void prepare(Session handoff) throws IOException {
    require(Files.notExists(handoff.marker, NO_LINKS));
    require(handoff.external.getParent().toFile().getUsableSpace() >= 8 + DIGEST_TEXT_BYTES);
    require(handoff.internal.getParent().toFile().getUsableSpace() > PREVIEW_HEADROOM);
    Files.createDirectory(handoff.internal);
    boolean externalCreated = false;
    boolean markerCreated = false;
    try {
      Files.createDirectory(handoff.external);
      externalCreated = true;
      byte[] externalKey = SyntheticHandoffChecks.directoryKey(handoff.external);
      byte[] internalKey = SyntheticHandoffChecks.directoryKey(handoff.internal);
      try (var marker =
          new DataOutputStream(
              Files.newOutputStream(handoff.marker, StandardOpenOption.CREATE_NEW, NO_LINKS))) {
        markerCreated = true;
        marker.writeInt(externalKey.length);
        marker.write(externalKey);
        marker.writeInt(internalKey.length);
        marker.write(internalKey);
      }
    } catch (IOException | RuntimeException failure) {
      if (markerCreated) removeAfterFailure(handoff.marker, failure);
      if (externalCreated) removeAfterFailure(handoff.external, failure);
      removeAfterFailure(handoff.internal, failure);
      throw failure;
    }
  }

  private static Input verify(Session handoff) throws IOException {
    checkOwned(handoff, true, true);
    checkEntries(handoff.external, EXTERNAL_INPUT, EXTERNAL_DIGEST);
    checkEntries(handoff.internal);
    Path source = handoff.external.resolve(EXTERNAL_INPUT);
    byte[] expected = readDigest(handoff.external.resolve(EXTERNAL_DIGEST));
    long bytes = inputSize(source);
    // The seed, A, B and materialized original can all coexist in private storage.
    require(handoff.internal.toFile().getUsableSpace() >= 4 * bytes + PREVIEW_HEADROOM);
    Path part = handoff.internal.resolve(PRIVATE_PART);
    Path verified = handoff.internal.resolve(PRIVATE_INPUT);
    Path digest = handoff.internal.resolve(PRIVATE_DIGEST);
    boolean partCreated = false;
    boolean verifiedCreated = false;
    boolean digestCreated = false;
    try {
      try (OutputStream output = Files.newOutputStream(part, StandardOpenOption.CREATE_NEW, NO_LINKS)) {
        partCreated = true;
        require(MessageDigest.isEqual(expected, hash(source, bytes, output)));
      }
      require(inputSize(part) == bytes && MessageDigest.isEqual(expected, hash(part, bytes, null)));
      Input inspected = inspect(part, bytes);
      Files.setPosixFilePermissions(part, READ_ONLY);
      Files.move(part, verified, StandardCopyOption.ATOMIC_MOVE);
      partCreated = false;
      verifiedCreated = true;
      try (OutputStream receipt =
          Files.newOutputStream(digest, StandardOpenOption.CREATE_NEW, NO_LINKS)) {
        digestCreated = true;
        receipt.write(expected);
      }
      Files.setPosixFilePermissions(digest, READ_ONLY);
      checkOwned(handoff, true, true);
      checkEntries(handoff.external, EXTERNAL_INPUT, EXTERNAL_DIGEST);
      removeExternal(handoff);
      return new Input(
          verified.toFile(), bytes, inspected.jpegWidth(), inspected.jpegHeight(), inspected.orientation());
    } catch (IOException | RuntimeException failure) {
      if (partCreated) removeAfterFailure(part, failure);
      if (digestCreated) removeAfterFailure(digest, failure);
      if (verifiedCreated) removeAfterFailure(verified, failure);
      throw failure;
    }
  }

  private static Input readVerified(Path directory) throws IOException {
    Path file = directory.resolve(PRIVATE_INPUT);
    Path digest = directory.resolve(PRIVATE_DIGEST);
    long bytes = inputSize(file);
    byte[] expected = readDigest(digest);
    require(Files.getPosixFilePermissions(file, NO_LINKS).equals(READ_ONLY));
    require(Files.getPosixFilePermissions(digest, NO_LINKS).equals(READ_ONLY));
    require(MessageDigest.isEqual(expected, hash(file, bytes, null)));
    return inspect(file, bytes);
  }

  private static Input inspect(Path file, long bytes) throws IOException {
    try (var source = new RawPreview.FileSource(file.toFile())) {
      byte[] header = new byte[8];
      source.read(0, header);
      require(Arrays.equals(header, new byte[] {'I', 'I', 0x55, 0, 0x18, 0, 0, 0}));
      RawPreview.Result jpeg = RawPreview.inspect(source);
      require(jpeg.offset >= 0 && jpeg.length > 0 && jpeg.offset <= bytes - jpeg.length);
      require(jpeg.width > 0 && jpeg.height > 0 && jpeg.orientation >= 1 && jpeg.orientation <= 8);
      return new Input(file.toFile(), bytes, jpeg.width, jpeg.height, jpeg.orientation);
    }
  }

  private static long inputSize(Path path) throws IOException {
    require(Files.isRegularFile(path, NO_LINKS));
    long bytes = Files.size(path);
    require(bytes >= 8 && bytes <= MAX_INPUT_BYTES);
    return bytes;
  }

  private static byte[] readDigest(Path path) throws IOException {
    require(Files.isRegularFile(path, NO_LINKS) && Files.size(path) == DIGEST_TEXT_BYTES);
    try (InputStream input = Files.newInputStream(path, NO_LINKS)) {
      byte[] text = new byte[DIGEST_TEXT_BYTES];
      new DataInputStream(input).readFully(text);
      require(input.read() == -1 && text[text.length - 1] == '\n');
      for (int i = 0; i < text.length - 1; i++) {
        byte c = text[i];
        require((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'));
      }
      return text;
    }
  }

  private static byte[] hash(Path file, long bytes, OutputStream copy) throws IOException {
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IOException("RAW input digest unavailable");
    }
    try (InputStream input = Files.newInputStream(file, NO_LINKS)) {
      byte[] buffer = new byte[65536];
      long remaining = bytes;
      while (remaining > 0) {
        int count = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
        require(count > 0);
        digest.update(buffer, 0, count);
        if (copy != null) copy.write(buffer, 0, count);
        remaining -= count;
      }
      require(input.read() == -1);
    }
    return (lowerHex(digest.digest()) + "\n").getBytes(StandardCharsets.US_ASCII);
  }

  private static String lowerHex(byte[] bytes) {
    StringBuilder text = new StringBuilder(bytes.length * 2);
    for (byte value : bytes) {
      text.append(Character.forDigit((value >>> 4) & 15, 16));
      text.append(Character.forDigit(value & 15, 16));
    }
    return text.toString();
  }

  private static void checkOwned(Session handoff, boolean external, boolean internal)
      throws IOException {
    require(Files.isRegularFile(handoff.marker, NO_LINKS));
    try (var marker = new DataInputStream(Files.newInputStream(handoff.marker, NO_LINKS))) {
      byte[] externalKey = readKey(marker);
      byte[] internalKey = readKey(marker);
      require(marker.read() == -1);
      if (external) {
        require(Arrays.equals(externalKey, SyntheticHandoffChecks.directoryKey(handoff.external)));
      }
      if (internal) {
        require(Arrays.equals(internalKey, SyntheticHandoffChecks.directoryKey(handoff.internal)));
      }
    }
  }

  private static byte[] readKey(DataInputStream marker) throws IOException {
    int length = marker.readInt();
    require(length > 0 && length <= 256);
    byte[] key = new byte[length];
    marker.readFully(key);
    return key;
  }

  private static void checkEntries(Path directory, String... allowed) throws IOException {
    Set<String> names = Set.of(allowed);
    try (var entries = Files.list(directory)) {
      require(
          entries.allMatch(
              path -> names.contains(path.getFileName().toString())
                  && Files.isRegularFile(path, NO_LINKS)));
    }
  }

  private static void cleanup(Session handoff) throws IOException {
    boolean external = !Files.notExists(handoff.external, NO_LINKS);
    boolean internal = !Files.notExists(handoff.internal, NO_LINKS);
    checkOwned(handoff, external, internal);
    if (external) checkEntries(handoff.external, EXTERNAL_INPUT, EXTERNAL_DIGEST);
    if (internal) checkEntries(handoff.internal, PRIVATE_INPUT, PRIVATE_DIGEST, PRIVATE_PART);
    if (external) removeExternal(handoff);
    if (internal) {
      Files.deleteIfExists(handoff.internal.resolve(PRIVATE_PART));
      Files.deleteIfExists(handoff.internal.resolve(PRIVATE_DIGEST));
      Files.deleteIfExists(handoff.internal.resolve(PRIVATE_INPUT));
      Files.delete(handoff.internal);
      require(Files.notExists(handoff.internal, NO_LINKS));
    }
    Files.delete(handoff.marker);
    require(Files.notExists(handoff.marker, NO_LINKS));
  }

  private static void removeExternal(Session handoff) throws IOException {
    Files.deleteIfExists(handoff.external.resolve(EXTERNAL_INPUT));
    Files.deleteIfExists(handoff.external.resolve(EXTERNAL_DIGEST));
    Files.delete(handoff.external);
    require(Files.notExists(handoff.external, NO_LINKS));
  }

  private static void removeAfterFailure(Path path, Throwable failure) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException | RuntimeException cleanup) {
      failure.addSuppressed(cleanup);
    }
  }

  private static void require(boolean valid) throws IOException {
    if (!valid) throw new IOException("RAW input guard failed");
  }
}
