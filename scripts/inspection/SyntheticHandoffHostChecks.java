package jp.nano.rawgallery.inspection;

import static jp.nano.rawgallery.inspection.SyntheticHandoffChecks.Operation.CLEANUP;
import static jp.nano.rawgallery.inspection.SyntheticHandoffChecks.Operation.PREPARE;
import static jp.nano.rawgallery.inspection.SyntheticHandoffChecks.Operation.VERIFY;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;

final class SyntheticHandoffHostChecks {
  private static final String SESSION = "0123456789abcdef";
  private static final byte[] PAYLOAD =
      "LOUPE_SYNTHETIC_HANDOFF_V1\n".getBytes(StandardCharsets.US_ASCII);

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("loupe-handoff-host-").toRealPath();
    try {
      Path external = Files.createDirectory(root.resolve("external"));
      Path internal = Files.createDirectory(root.resolve("internal"));
      Path directory = external.resolve("loupe-handoff-" + SESSION);
      Path marker = internal.resolve(directory.getFileName() + ".owner");
      Path payload = directory.resolve("synthetic.bin");
      require(SyntheticHandoffChecks.operation("synthetic-handoff-prepare") == PREPARE);
      require(SyntheticHandoffChecks.operation("synthetic-handoff-verify") == VERIFY);
      require(SyntheticHandoffChecks.operation("synthetic-handoff-cleanup") == CLEANUP);
      require(SyntheticHandoffChecks.operation("synthetic-handoff-other") == null);
      rejects(() -> SyntheticHandoffChecks.run(PREPARE, "../unexpected", external, internal));
      rejects(() -> SyntheticHandoffChecks.run(PREPARE, "0123456789ABCDEF", external, internal));

      Files.createDirectory(directory);
      rejects(() -> SyntheticHandoffChecks.run(PREPARE, SESSION, external, internal));
      rejects(() -> SyntheticHandoffChecks.run(CLEANUP, SESSION, external, internal));
      require(Files.isDirectory(directory) && Files.notExists(marker));
      Files.delete(directory);

      SyntheticHandoffChecks.run(PREPARE, SESSION, external, internal);
      rejects(() -> SyntheticHandoffChecks.run(PREPARE, SESSION, external, internal));
      rejects(() -> SyntheticHandoffChecks.run(VERIFY, SESSION, external, internal));

      byte[] wrong = PAYLOAD.clone();
      wrong[0] ^= 1;
      Files.write(payload, wrong);
      rejects(() -> SyntheticHandoffChecks.run(VERIFY, SESSION, external, internal));
      Files.write(payload, PAYLOAD);
      SyntheticHandoffChecks.run(VERIFY, SESSION, external, internal);

      Path extra = Files.createFile(directory.resolve("unexpected"));
      rejects(() -> SyntheticHandoffChecks.run(VERIFY, SESSION, external, internal));
      rejects(() -> SyntheticHandoffChecks.run(CLEANUP, SESSION, external, internal));
      require(Files.isRegularFile(extra) && Arrays.equals(PAYLOAD, Files.readAllBytes(payload)));
      Files.delete(extra);

      Path sentinel = Files.write(root.resolve("sentinel"), PAYLOAD);
      Files.delete(payload);
      Files.createSymbolicLink(payload, sentinel);
      rejects(() -> SyntheticHandoffChecks.run(VERIFY, SESSION, external, internal));
      rejects(() -> SyntheticHandoffChecks.run(CLEANUP, SESSION, external, internal));
      require(Files.isSymbolicLink(payload) && Arrays.equals(PAYLOAD, Files.readAllBytes(sentinel)));
      Files.delete(payload);
      Path parked = external.resolve("parked");
      Files.move(directory, parked);
      Files.createDirectory(directory);
      Files.write(payload, PAYLOAD);
      rejects(() -> SyntheticHandoffChecks.run(VERIFY, SESSION, external, internal));
      rejects(() -> SyntheticHandoffChecks.run(CLEANUP, SESSION, external, internal));
      require(Files.isDirectory(parked) && Arrays.equals(PAYLOAD, Files.readAllBytes(payload)));
      Files.delete(payload);
      Files.delete(directory);
      Files.createSymbolicLink(directory, root);
      rejects(() -> SyntheticHandoffChecks.run(VERIFY, SESSION, external, internal));
      rejects(() -> SyntheticHandoffChecks.run(CLEANUP, SESSION, external, internal));
      require(Files.isSymbolicLink(directory) && Files.isRegularFile(marker));
      Files.delete(directory);
      Files.move(parked, directory);
      Files.write(payload, PAYLOAD);
      SyntheticHandoffChecks.run(VERIFY, SESSION, external, internal);
      SyntheticHandoffChecks.run(CLEANUP, SESSION, external, internal);
      require(Files.notExists(directory) && Files.notExists(marker));
      rejects(() -> SyntheticHandoffChecks.run(CLEANUP, SESSION, external, internal));

      SyntheticHandoffChecks.run(PREPARE, SESSION, external, internal);
      Files.delete(directory);
      SyntheticHandoffChecks.run(CLEANUP, SESSION, external, internal);
      require(Files.notExists(marker));
      System.out.println("PASS synthetic handoff host guards");
    } finally {
      try (var files = Files.walk(root)) {
        for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
          Files.delete(file);
        }
      }
    }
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
    throw new AssertionError("Synthetic handoff accepted invalid input");
  }

  private static void require(boolean expected) {
    if (!expected) throw new AssertionError("Synthetic handoff did not preserve the fixture");
  }
}
