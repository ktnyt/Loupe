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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Keep rare storage observations independent of the rotating high-volume event files. */
final class StorageDiagnosticRetention {
  static final int LIMIT = 128 * 1024;
  private static final int MAX_ROWS = 384;
  private static final int MAX_ORDINALS = 128;
  private static final AtomicInteger NEXT_ORDINAL = new AtomicInteger();
  private static final ScheduledExecutorService WRITER =
      Executors.newSingleThreadScheduledExecutor(
          task -> {
            var thread = new Thread(task, "loupe-storage-history");
            thread.setDaemon(true);
            return thread;
          });

  private final File folder;
  private final String file;
  private final ArrayDeque<String> rows = new ArrayDeque<>();
  private final HashMap<String, Integer> volumes = new HashMap<>();
  private int size;
  private boolean dirty;
  private boolean queued;
  private boolean loaded;

  StorageDiagnosticRetention(android.content.Context app) {
    this(app, StorageDiagnostics.FILE);
  }

  StorageDiagnosticRetention(android.content.Context app, String file) {
    this.file = file;
    folder = new File(app.getFilesDir(), "diagnostics");
    schedule();
  }

  void stop() {
    // Isolated fixture contexts finish before their files are removed or reopened.
    try {
      WRITER.schedule(this::flush, 100, TimeUnit.MILLISECONDS).get(2, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (java.util.concurrent.ExecutionException
        | java.util.concurrent.TimeoutException ignored) {
      // A retained report is supplemental.
    }
  }

  boolean belongsTo(android.content.Context context) {
    return folder.equals(new File(context.getFilesDir(), "diagnostics"));
  }

  private synchronized void schedule() {
    if (queued) return;
    queued = true;
    WRITER.schedule(this::flush, 100, TimeUnit.MILLISECONDS);
  }

  private void load() {
    synchronized (this) {
      if (loaded) return;
    }
    byte[] saved = null;
    try {
      saved = DiagnosticExport.read(folder, file, LIMIT);
    } catch (IOException | SecurityException ignored) {
      // A new history can still be collected.
    }
    synchronized (this) {
      if (!loaded) {
        restore(saved);
        loaded = true;
      }
    }
  }

  private void flush() {
    load();
    byte[] snapshot;
    synchronized (this) {
      queued = false;
      if (!dirty) return;
      dirty = false;
      snapshot = encode();
    }
    if (snapshot == null) return;
    try {
      Files.createDirectories(folder.toPath());
      persist(folder, file, snapshot);
    } catch (IOException | SecurityException ignored) {
      // Live observations remain available even if the storage directory is unavailable.
    }
  }

  private void restore(byte[] saved) {
    if (saved == null || saved.length == 0 || saved.length > LIMIT) return;
    var newer = new ArrayDeque<>(rows);
    rows.clear();
    size = 0;
    for (String row : new String(saved, StandardCharsets.UTF_8).split("\n"))
      if (row.startsWith("{")) append(row);
    for (String row : newer) append(row);
  }

  synchronized int ordinal(String volume) {
    Integer prior = volumes.get(volume);
    if (prior != null) return prior;
    if (volumes.size() >= MAX_ORDINALS) return 0;
    int ordinal = NEXT_ORDINAL.updateAndGet(i -> i == Integer.MAX_VALUE ? i : i + 1);
    if (ordinal == Integer.MAX_VALUE) return 0;
    volumes.put(volume, ordinal);
    return ordinal;
  }

  synchronized void add(List<String> batch) {
    for (String row : batch) append(row);
    dirty = true;
    schedule();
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

  byte[] snapshot() {
    load();
    synchronized (this) {
      return encode();
    }
  }

  private byte[] encode() {
    if (rows.isEmpty()) return null;
    return (String.join("\n", rows) + "\n").getBytes(StandardCharsets.UTF_8);
  }

  static void persist(File folder, byte[] bytes) throws IOException {
    persist(folder, StorageDiagnostics.FILE, bytes);
  }

  private static void persist(File folder, String file, byte[] bytes) throws IOException {
    var directory = folder.toPath();
    if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
      throw new IOException("Storage retention directory");
    var temporary = directory.resolve(file + ".tmp");
    Files.deleteIfExists(temporary);
    Files.createFile(temporary);
    try {
      Files.write(temporary, bytes, LinkOption.NOFOLLOW_LINKS);
      Files.move(
          temporary,
          directory.resolve(file),
          StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }
}
