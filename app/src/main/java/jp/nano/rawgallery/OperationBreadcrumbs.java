package jp.nano.rawgallery;

import android.content.Context;
import android.os.SystemClock;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Local support context. No caller-provided text, identifiers, or exceptions enter this buffer. */
public final class OperationBreadcrumbs {
  public enum Phase {
    LIBRARY,
    GALLERY_INDEX,
    GRID_PREVIEW,
    VIEWER,
    VIEWER_PREVIEW,
    VIEWER_ORIGINAL,
    VIDEO_LOAD,
    VIDEO_PLAYBACK,
    BACKGROUND_PREPARATION,
    CAMERA_FIND_SOURCE,
    CAMERA_SD_CHECK,
    CAMERA_WIFI_PROFILES,
    CAMERA_SD_IMPORT,
    CAMERA_USB_IMPORT,
    CAMERA_WIFI_IMPORT,
    CAMERA_WIFI_CONNECT,
    CAMERA_WIFI_LIST,
    CAMERA_ADMISSION,
    PHOTO_MOVE,
    PHOTO_MOVE_PLAN,
    CLOUD_SYNC,
    CLOUD_RESTORE,
    CLOUD_CONNECTION,
    CLOUD_MANUAL_UPLOAD,
    CLOUD_CATALOG_DOWNLOAD,
    CLOUD_ORIGINAL_DOWNLOAD,
    CLOUD_CLEANUP,
    // Accept historical editor labels when reading diagnostics written before the upgrade.
    RAW_LOAD,
    RAW_ADJUST,
    RAW_FULL_PREVIEW,
    RAW_EXPORT,
    SHARE_PREPARE,
    SHARE_HANDOFF,
    NANO_GENERATION,
    NANO_ADMISSION,
    NANO_SETTINGS,
    RANKING
  }

  public enum Result {
    STARTED,
    SUCCEEDED,
    CANCELLED,
    FAILED,
    PARTIAL,
    UNAVAILABLE,
    REJECTED,
    BUSY,
    IO,
    MEMORY,
    NATIVE,
    RUNTIME
  }

  static final int MAX_ROWS = 32;
  private static final int FILE_LIMIT = 8192;
  private static final long WINDOW_MS = 30 * 60 * 1000L;
  private static final long RETENTION_MS = 7 * 24 * 60 * 60 * 1000L;
  private static final long DEDUPLICATION_MS = 1000L;
  private static final Object WRITE = new Object();
  private static final Ring LIVE = new Ring();
  // Preview churn must not evict the operation that requested the disk checkpoint.
  private static final Ring MAJOR = new Ring();
  private static final long[][] LAST = new long[Phase.values().length][Result.values().length];
  private static volatile Retention retention;

  private record Retention(SnapshotStore failure, SnapshotStore previous, RecentCapture capture) {}

  private record Entry(long sequence, long elapsedMs, Phase phase, Result result) {}

  private OperationBreadcrumbs() {}

  static void init(Context context) {
    OperationTimeline.init(context);
    File directory = new File(context.getFilesDir(), "diagnostics");
    var worker =
        Executors.newSingleThreadScheduledExecutor(
            task -> {
              Thread thread = new Thread(task, "loupe-operation-context");
              thread.setDaemon(true);
              return thread;
            });
    var failure = new SnapshotStore(new File(directory, "last-operation-failure.json"), worker);
    // RecentCapture already runs on the worker when it samples the ring.
    var previous =
        new SnapshotStore(new File(directory, "last-operation-context.json"), Runnable::run);
    var capture =
        new RecentCapture(
            SystemClock::elapsedRealtime,
            (task, delay) -> worker.schedule(task, delay, TimeUnit.MILLISECONDS),
            () -> previous.save(checkpointSnapshot()));
    retention = new Retention(failure, previous, capture);
  }

  public static void record(Phase phase, Result result) {
    boolean major = checkpoint(phase);
    if (!add(phase, result, major)) return;
    Retention target = retention;
    if (target != null && major) target.capture().request();
  }

  // Restrict disk checkpoints to explicit major operations. Viewer and thumbnail churn stays in
  // RAM.
  static boolean checkpoint(Phase phase) {
    return switch (phase) {
      case LIBRARY,
          GALLERY_INDEX,
          CAMERA_SD_IMPORT,
          CAMERA_USB_IMPORT,
          CAMERA_WIFI_IMPORT,
          CAMERA_WIFI_CONNECT,
          CAMERA_WIFI_LIST,
          PHOTO_MOVE,
          PHOTO_MOVE_PLAN,
          CLOUD_SYNC,
          CLOUD_RESTORE,
          CLOUD_CONNECTION,
          CLOUD_MANUAL_UPLOAD,
          CLOUD_CATALOG_DOWNLOAD,
          CLOUD_ORIGINAL_DOWNLOAD,
          SHARE_PREPARE,
          SHARE_HANDOFF,
          NANO_GENERATION,
          VIDEO_LOAD,
          VIDEO_PLAYBACK ->
          true;
      default -> false;
    };
  }

  /** Keep the current context across restarts when a major operation fails visibly. */
  public static void failure(Phase phase, Result result) {
    synchronized (WRITE) {
      if (!add(phase, result, checkpoint(phase))) return;
      Retention target = retention;
      if (target != null) target.failure().save(snapshot());
    }
  }

  private static boolean add(Phase phase, Result result, boolean major) {
    synchronized (WRITE) {
      long now = SystemClock.elapsedRealtime();
      long previous = LAST[phase.ordinal()][result.ordinal()];
      if (previous != 0 && now - previous < DEDUPLICATION_MS) return false;
      LAST[phase.ordinal()][result.ordinal()] = now;
      LIVE.add(now, phase, result);
      if (major) {
        MAJOR.add(now, phase, result);
        OperationTimeline.operation(phase, result);
      }
      return true;
    }
  }

  static JSONArray snapshot() {
    return LIVE.snapshot();
  }

  static JSONArray checkpointSnapshot() {
    return MAJOR.snapshot();
  }

  private static final class Ring {
    private final AtomicReferenceArray<Entry> entries = new AtomicReferenceArray<>(MAX_ROWS);
    // Crash capture reads without acquiring a writer lock. Sequence tags guard against wraparound.
    private volatile long sequence;

    void add(long now, Phase phase, Result result) {
      long next = sequence + 1;
      entries.set(slot(next), new Entry(next, now, phase, result));
      sequence = next;
    }

    JSONArray snapshot() {
      JSONArray rows = new JSONArray();
      long end = sequence;
      long now = SystemClock.elapsedRealtime();
      for (long seq = Math.max(1, end - MAX_ROWS + 1); seq <= end; seq++) {
        Entry entry = entries.get(slot(seq));
        if (entry == null || entry.sequence() != seq) continue;
        long age = now - entry.elapsedMs();
        if (age >= 0 && age <= WINDOW_MS) rows.put(row(entry.phase(), entry.result(), age));
      }
      return rows;
    }

    private static int slot(long seq) {
      return (int) (seq % MAX_ROWS);
    }
  }

  static JSONArray sanitize(JSONArray input) {
    JSONArray rows = new JSONArray();
    if (input == null || input.length() > MAX_ROWS) return rows;
    for (int i = 0; i < input.length(); i++) {
      JSONObject entry = input.optJSONObject(i);
      if (entry == null) continue;
      try {
        Phase phase = Phase.valueOf(entry.optString("phase"));
        Result result = Result.valueOf(entry.optString("result"));
        Object age = entry.opt("age_ms");
        if (!(age instanceof Integer || age instanceof Long)) continue;
        long millis = ((Number) age).longValue();
        if (millis >= 0 && millis <= WINDOW_MS) rows.put(row(phase, result, millis));
      } catch (IllegalArgumentException unknownLabel) {
        // Only exact enum names can be carried from disk to the archive.
      }
    }
    return rows;
  }

  private static JSONObject row(Phase phase, Result result, long age) {
    return new JSONObject(Map.of("phase", phase.name(), "result", result.name(), "age_ms", age));
  }

  static JSONObject export() throws JSONException {
    Retention target = retention;
    return target == null
        ? new JSONObject().put("current_process", snapshot())
        : export(target.failure(), target.previous());
  }

  static JSONObject export(SnapshotStore failure, SnapshotStore recent) throws JSONException {
    JSONObject output = new JSONObject().put("current_process", snapshot());
    putPrevious(output, "previous_process_failure", failure.previous());
    putPrevious(output, "previous_process_operations", recent.previous());
    return output;
  }

  private static void putPrevious(JSONObject output, String key, SnapshotStore.Snapshot previous)
      throws JSONException {
    if (previous != null)
      output.put(
          key,
          new JSONObject()
              .put("captured_at_ms", previous.wallMs())
              .put("version_code", previous.versionCode())
              .put("operations", previous.operations()));
  }

  @FunctionalInterface
  interface DelayQueue {
    void schedule(Runnable task, long delayMs);
  }

  /** Samples only in response to an operation, with at most one pending task. */
  static final class RecentCapture {
    static final long WRITE_INTERVAL_MS = 3_000L;
    private final LongSupplier clock;
    private final DelayQueue worker;
    private final Runnable capture;
    private boolean queued;
    private long nextCaptureMs;

    RecentCapture(LongSupplier clock, DelayQueue worker, Runnable capture) {
      this.clock = clock;
      this.worker = worker;
      this.capture = capture;
    }

    synchronized void request() {
      if (queued) return;
      queued = true;
      worker.schedule(this::run, Math.max(0, nextCaptureMs - clock.getAsLong()));
    }

    private void run() {
      synchronized (this) {
        nextCaptureMs = clock.getAsLong() + WRITE_INTERVAL_MS;
        queued = false;
      }
      capture.run();
    }
  }

  static final class SnapshotStore {
    private final AtomicFile file;
    private final Executor writer;
    private final Object readLock = new Object();
    private boolean readPrevious;
    private Snapshot previous;
    private Snapshot pending;

    record Snapshot(long wallMs, int versionCode, JSONArray operations) {}

    SnapshotStore(File file, Executor writer) {
      this.file = new AtomicFile(file);
      this.writer = writer;
    }

    Snapshot previous() {
      synchronized (readLock) {
        if (readPrevious) return previous != null && retained(previous.wallMs()) ? previous : null;
        readPrevious = true;
        try (var input = file.openRead()) {
          byte[] bytes = new byte[FILE_LIMIT + 1];
          int size = 0;
          while (size < bytes.length) {
            int read = input.read(bytes, size, bytes.length - size);
            if (read == -1) break;
            size += read;
          }
          if (size > FILE_LIMIT) return null;
          String source = new String(bytes, 0, size, StandardCharsets.UTF_8);
          if (!DiagnosticExport.jsonDepthAllowed(source)) return null;
          JSONObject stored = new JSONObject(source);
          long wallMs = stored.optLong("captured_at_ms", 0);
          Object versionCode = stored.opt("version_code");
          JSONArray operations = sanitize(stored.optJSONArray("operations"));
          if (retained(wallMs)
              && versionCode instanceof Integer version
              && version > 0
              && operations.length() != 0) previous = new Snapshot(wallMs, version, operations);
        } catch (IOException | JSONException | SecurityException unavailable) {
          // A missing, failed, or invalid record is optional support context.
        }
        return previous;
      }
    }

    private static boolean retained(long timestamp) {
      long age = System.currentTimeMillis() - timestamp;
      return timestamp > 0 && age >= 0 && age <= RETENTION_MS;
    }

    synchronized void save(JSONArray rows) {
      if (rows.length() == 0) return;
      boolean queued = pending != null;
      pending = new Snapshot(System.currentTimeMillis(), BuildConfig.VERSION_CODE, rows);
      if (!queued) writer.execute(this::persist);
    }

    private void persist() {
      Snapshot snapshot;
      synchronized (this) {
        snapshot = pending;
        pending = null;
      }
      // Preserve the true previous process snapshot before replacing the file.
      previous();
      FileOutputStream output = null;
      try {
        byte[] payload =
            new JSONObject()
                .put("captured_at_ms", snapshot.wallMs())
                .put("version_code", snapshot.versionCode())
                .put("operations", snapshot.operations())
                .toString()
                .getBytes(StandardCharsets.UTF_8);
        output = file.startWrite();
        output.write(payload);
        file.finishWrite(output);
      } catch (IOException | JSONException | SecurityException unavailable) {
        if (output != null) file.failWrite(output);
      }
    }
  }
}
