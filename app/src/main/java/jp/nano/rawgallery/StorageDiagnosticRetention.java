package jp.nano.rawgallery;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;

/** Keep rare storage observations independent of the rotating high-volume event files. */
final class StorageDiagnosticRetention {
  static final int LIMIT = 128 * 1024;
  private static final int MAX_ROWS = 384;
  private static final int MAX_ORDINALS = 128;
  // Allocated under DiagnosticLog's recorder lock. A process session can contain several recorders.
  private static int lastOrdinal;
  private final ArrayDeque<String> rows = new ArrayDeque<>();
  private final HashMap<String, Integer> volumes = new HashMap<>();
  private int size;
  private boolean dirty;

  StorageDiagnosticRetention(byte[] saved) {
    if (saved == null || saved.length > LIMIT) return;
    for (String row : new String(saved, StandardCharsets.UTF_8).split("\n"))
      if (row.startsWith("{")) append(row);
  }

  int ordinal(String volume) {
    Integer prior = volumes.get(volume);
    if (prior != null) return prior;
    if (volumes.size() >= MAX_ORDINALS || lastOrdinal == Integer.MAX_VALUE) return 0;
    int ordinal = ++lastOrdinal;
    volumes.put(volume, ordinal);
    return ordinal;
  }

  void clearOrdinals() {
    volumes.clear();
  }

  void add(List<String> batch) {
    for (String row : batch) append(row);
    dirty = true;
  }

  private void append(String row) {
    // Storage rows use fixed ASCII labels and counts. Check bytes too for restored snapshots.
    int length = row.getBytes(StandardCharsets.UTF_8).length + 1;
    if (length > LIMIT) return;
    while (length > LIMIT - size || rows.size() >= MAX_ROWS) {
      size -= rows.removeFirst().getBytes(StandardCharsets.UTF_8).length + 1;
    }
    rows.addLast(row);
    size += length;
  }

  byte[] take() {
    if (!dirty) return null;
    dirty = false;
    return snapshot();
  }

  byte[] snapshot() {
    if (rows.isEmpty()) return null;
    return (String.join("\n", rows) + "\n").getBytes(StandardCharsets.UTF_8);
  }

  static void persist(File folder, byte[] bytes) throws IOException {
    var directory = folder.toPath();
    if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
      throw new IOException("Storage retention directory");
    var temporary = directory.resolve(StorageDiagnostics.FILE + ".tmp");
    Files.deleteIfExists(temporary);
    Files.createFile(temporary);
    try {
      Files.write(temporary, bytes, LinkOption.NOFOLLOW_LINKS);
      Files.move(
          temporary,
          directory.resolve(StorageDiagnostics.FILE),
          StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }
}
