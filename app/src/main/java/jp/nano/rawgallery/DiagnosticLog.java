package jp.nano.rawgallery;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.SystemClock;
import android.util.Log;
import java.io.*;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import jp.nano.rawgallery.OperationBreadcrumbs.Phase;
import jp.nano.rawgallery.OperationBreadcrumbs.Result;
import org.json.JSONObject;

/** Bounded, local diagnostics. Callers pass fixed labels/numbers, never user strings or paths. */
final class DiagnosticLog {
  private static final String SESSION = UUID.randomUUID().toString();
  private static final AtomicLong IDS = new AtomicLong(), DROPPED = new AtomicLong();
  private static final ThreadLocal<Long> PARENT = ThreadLocal.withInitial(() -> 0L);
  private static final String SD_CONSENT = "sd_import_consent";
  private static final Object CONFIG = new Object();
  static final Object FILES = new Object();
  private static volatile Recorder recorder;
  private static Object latestRecorderToken;
  private static boolean initialized;

  static void init(Context context) {
    synchronized (CONFIG) {
      if (initialized) return;
      initialized = true;
      OperationBreadcrumbs.init(context);
      // Explicit recording can begin before this first initialization.
      if (recorder != null) return;
      boolean debug = (context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
      SharedPreferences prefs = settings(context);
      if (prefs.getBoolean("record", debug)
          && !start(context, prefs, false)
          && prefs.contains("record")) {
        remember(prefs, false);
      }
    }
  }

  static Recorder currentRecorder() {
    return recorder;
  }

  static boolean startRecording(Context context) {
    synchronized (CONFIG) {
      SharedPreferences prefs = settings(context);
      if (recorder != null || start(context, prefs, true)) return true;
      if (prefs.getBoolean("record", false)) remember(prefs, false);
      return false;
    }
  }

  static boolean stopRecording(Context context, Recorder requested) {
    synchronized (CONFIG) {
      // A dialog can outlive its recorder, but it cannot stop a newer one.
      if (latestRecorderToken != requested.token) return false;
      if (!remember(settings(context), false)) return false;
      synchronized (DiagnosticLog.class) {
        if (recorder == requested) {
          recorder = null;
          SdImportLatency.retire(requested.sdImport);
          requested.sdImport = null;
          requested.sdRebuilds.clear();
          requested.storage.clearOrdinals();
          requested.queue.add(Recorder.STOP);
        }
      }
      // A failed recorder detaches itself. Its final result still belongs to this request.
      boolean stopped = requested.awaitStop();
      synchronized (FILES) {
        try {
          SdImportLatency.purge(new File(context.getFilesDir(), "diagnostics"));
        } catch (IOException | SecurityException error) {
          Log.e("LoupeDiagnostic", "sd_import_retention_purge_failed");
          return false;
        }
      }
      return stopped;
    }
  }

  private static SharedPreferences settings(Context context) {
    return context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE);
  }

  static String sdImportConsent(Context context) {
    SharedPreferences prefs = settings(context);
    boolean debug = (context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    return prefs.getBoolean("record", debug) ? prefs.getString(SD_CONSENT, "initial") : null;
  }

  static byte[] activeSdImport(String consent) {
    synchronized (DiagnosticLog.class) {
      Recorder current = recorder;
      return current == null || current.sdImport == null || !current.sdConsent.equals(consent)
          ? null
          : SdImportLatency.snapshot(
              current.sdImport,
              SESSION,
              consent,
              current.sdImportVersion == current.sdPersistedVersion
                  ? SdImportLatency.Storage.PERSISTED
                  : SdImportLatency.Storage.LIVE_ONLY);
    }
  }

  static byte[] activeStorage() {
    synchronized (DiagnosticLog.class) {
      Recorder current = recorder;
      return current == null ? null : current.storage.snapshot();
    }
  }

  private static boolean remember(SharedPreferences prefs, boolean record) {
    boolean hadSetting = prefs.contains("record");
    boolean previous = prefs.getBoolean("record", false);
    String previousConsent = prefs.getString(SD_CONSENT, null);
    SharedPreferences.Editor edit = prefs.edit().putBoolean("record", record);
    if (record) edit.putString(SD_CONSENT, UUID.randomUUID().toString());
    else edit.remove(SD_CONSENT);
    if (edit.commit()) return true;
    // commit() updates the in-memory value even when writing to disk fails.
    SharedPreferences.Editor restore = prefs.edit();
    if (hadSetting) restore.putBoolean("record", previous);
    else restore.remove("record");
    if (previousConsent == null) restore.remove(SD_CONSENT);
    else restore.putString(SD_CONSENT, previousConsent);
    restore.apply();
    return false;
  }

  // The configuration lock serializes open, preference updates and draining the previous recorder.
  private static boolean start(Context context, SharedPreferences prefs, boolean persist) {
    File folder = new File(context.getFilesDir(), "diagnostics");
    DiagnosticWriter sink;
    try {
      synchronized (FILES) {
        sink =
            new DiagnosticWriter(
                folder, DiagnosticExport.EVENT_FILE_LIMIT, DiagnosticLog::clockAnchor);
      }
    } catch (IOException | SecurityException error) {
      logFailure(error);
      return false;
    }
    if (persist && !remember(prefs, true)) {
      try {
        sink.close();
      } catch (IOException error) {
        logFailure(error);
      }
      return false;
    }

    long version = 0;
    try {
      version =
          context
              .getPackageManager()
              .getPackageInfo(context.getPackageName(), 0)
              .getLongVersionCode();
    } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {
    }
    byte[] savedStorage = null;
    synchronized (FILES) {
      try {
        savedStorage =
            DiagnosticExport.read(
                folder, StorageDiagnostics.FILE, StorageDiagnosticRetention.LIMIT);
      } catch (IOException | SecurityException ignored) {
        // Storage retention is supplemental.
      }
    }
    Recorder started =
        new Recorder(sink, folder, prefs.getString(SD_CONSENT, "initial"), savedStorage);
    started.thread.start();
    latestRecorderToken = started.token;
    synchronized (DiagnosticLog.class) {
      long startedNs = SystemClock.elapsedRealtimeNanos();
      recorder = started;
      event(
          started,
          "session",
          0,
          "version",
          version,
          "wall_ms",
          System.currentTimeMillis(),
          "started_ns",
          startedNs);
    }
    return true;
  }

  private static void logFailure(Exception error) {
    Log.e("LoupeDiagnostic", "writer_failed:" + error.getClass().getSimpleName());
  }

  // Each rotated file remains attributable to an app version and a wall-clock time.
  private static String clockAnchor() {
    try {
      return row("clock.anchor", 0)
          .put("version", BuildConfig.VERSION_CODE)
          .put("wall_ms", System.currentTimeMillis())
          .toString();
    } catch (org.json.JSONException impossible) {
      throw new AssertionError(impossible);
    }
  }

  static final class Recorder {
    private static final String STOP = new String();
    private static final String RETAINED = new String();
    // Reserve one slot each for retained updates and STOP.
    private final ArrayBlockingQueue<String> queue = new ArrayBlockingQueue<>(2050);
    private final PreparationRetention retention = new PreparationRetention();
    private final StorageDiagnosticRetention storage;
    private boolean retentionWakeQueued;
    private final String sdConsent;
    volatile SdImportLatency.Attempt sdImport;
    final SdImportLatency.ActiveRebuilds sdRebuilds = new SdImportLatency.ActiveRebuilds();
    long sdImportVersion;
    private long sdPersistedVersion;
    private final Thread thread;
    private final Object token = new Object();
    private boolean failed;

    Recorder(DiagnosticWriter sink, File folder, String sdConsent, byte[] savedStorage) {
      this.sdConsent = sdConsent;
      storage = new StorageDiagnosticRetention(savedStorage);
      thread = new Thread(() -> write(sink, folder), "loupe-diagnostics");
      thread.setDaemon(true);
    }

    private void write(DiagnosticWriter sink, File folder) {
      long retryAfter = 0, retryDelay = 100;
      try (sink) {
        while (true) {
          String line =
              retryAfter == 0
                  ? queue.take()
                  : queue.poll(
                      Math.max(0, retryAfter - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS);
          PreparationRetention.Snapshot snapshot;
          byte[] storageSnapshot;
          byte[] sdSnapshot = null;
          long sdVersion = 0;
          synchronized (DiagnosticLog.class) {
            if (line == RETAINED) retentionWakeQueued = false;
            snapshot = retention.take();
            storageSnapshot = storage.take();
            if (sdImport != null
                && sdImportVersion != sdPersistedVersion
                && SystemClock.uptimeMillis() >= retryAfter) {
              sdSnapshot =
                  SdImportLatency.snapshot(
                      sdImport, SESSION, sdConsent, SdImportLatency.Storage.PERSISTED);
              sdVersion = sdImportVersion;
            }
          }
          boolean saved = false;
          synchronized (FILES) {
            if (snapshot != null) {
              try {
                retention.write(folder, snapshot);
              } catch (IOException | org.json.JSONException | SecurityException error) {
                Log.e("LoupeDiagnostic", "preparation_retention_failed");
              }
            }
            if (storageSnapshot != null) {
              try {
                StorageDiagnosticRetention.persist(folder, storageSnapshot);
              } catch (IOException | SecurityException error) {
                Log.e("LoupeDiagnostic", "storage_retention_failed");
              }
            }
            if (sdSnapshot != null) {
              try {
                SdImportLatency.persist(folder, sdSnapshot);
                saved = true;
              } catch (IOException | SecurityException error) {
                Log.e("LoupeDiagnostic", "sd_import_retention_failed");
              }
            }
            if (line == STOP) return;
            if (line != null && line != RETAINED) {
              sink.write(line);
              sink.flush();
            }
          }
          if (saved) {
            synchronized (DiagnosticLog.class) {
              sdPersistedVersion = sdVersion;
            }
            retryAfter = 0;
            retryDelay = 100;
          } else if (sdVersion != 0) {
            // Keep the prior atomic file and retry the newest revision even without generic events.
            retryAfter = SystemClock.uptimeMillis() + retryDelay;
            retryDelay = Math.min(5000, retryDelay * 2);
          } else if (line == null && SystemClock.uptimeMillis() >= retryAfter) {
            retryAfter = 0;
          }
        }
      } catch (Exception error) {
        failed = true;
        synchronized (DiagnosticLog.class) {
          if (recorder == this) recorder = null;
          SdImportLatency.retire(sdImport);
          sdImport = null;
          sdRebuilds.clear();
          storage.clearOrdinals();
          queue.clear();
        }
        logFailure(error);
      }
    }

    // Called only while holding DiagnosticLog.class, including the generic offer path.
    void wakeRetention() {
      if (!retentionWakeQueued) {
        queue.add(RETAINED);
        retentionWakeQueued = true;
      }
    }

    private void offer(String line) {
      if (queue.remainingCapacity() <= 2 || !queue.offer(line)) DROPPED.incrementAndGet();
    }

    boolean awaitStop() {
      boolean interrupted = false;
      try {
        while (true) {
          try {
            thread.join();
            return !failed;
          } catch (InterruptedException ignored) {
            interrupted = true;
          }
        }
      } finally {
        if (interrupted) Thread.currentThread().interrupt();
      }
    }
  }

  static long parent() {
    return PARENT.get();
  }

  static long use(long id) {
    long old = parent();
    PARENT.set(id);
    return old;
  }

  static long id() {
    return IDS.incrementAndGet();
  }

  static long photo(PhotoRepository.Photo p) {
    // Session-local pseudonym, never persist the URI or a stable cross-session identifier.
    try {
      byte[] bytes =
          java.security.MessageDigest.getInstance("SHA-256")
              .digest(
                  (SESSION + p.uri.toString()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
      return java.nio.ByteBuffer.wrap(bytes).getLong() & Long.MAX_VALUE;
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  static void event(String event, long request, Object... fields) {
    event(recorder, event, request, fields);
  }

  static void event(Recorder target, String event, long request, Object... fields) {
    if (target == null) return;
    try {
      JSONObject j = row(event, request);
      for (int i = 0; i < fields.length; i += 2) j.put((String) fields[i], fields[i + 1]);
      String line = j.toString();
      synchronized (DiagnosticLog.class) {
        if (recorder == target) target.offer(line);
      }
    } catch (Exception e) {
      DROPPED.incrementAndGet();
    }
  }

  static int storageOrdinal(Recorder target, String volume) {
    synchronized (DiagnosticLog.class) {
      return recorder == target ? target.storage.ordinal(volume) : 0;
    }
  }

  static String storageRow(Recorder target, String event, long request, Object... fields) {
    if (recorder != target) return null;
    try {
      JSONObject data = row(event, request).put("wall_ms", System.currentTimeMillis());
      for (int i = 0; i < fields.length; i += 2) {
        Object value = fields[i + 1];
        data.put((String) fields[i], value instanceof Enum<?> label ? label.name() : value);
      }
      return data.toString();
    } catch (org.json.JSONException ignored) {
      return null;
    }
  }

  static void retainStorage(Recorder target, List<String> rows) {
    synchronized (DiagnosticLog.class) {
      if (recorder != target) return;
      target.storage.add(rows);
      target.wakeRetention();
    }
  }

  static PreparationRetention.Attempt acceptPreparation(
      Recorder target, long request, long queuedNs) {
    if (target == null) return null;
    try {
      JSONObject accepted =
          row(PreparationRetention.Kind.ACCEPTED.event, request)
              .put("stage", PreparationTrace.Stage.QUEUED.name())
              .put("queued_ns", queuedNs)
              .put("worker_started_ns", 0);
      var attempt = new PreparationRetention.Attempt(request, queuedNs, accepted.toString());
      synchronized (DiagnosticLog.class) {
        if (recorder != target) return null;
        target.retention.accept(attempt);
        target.wakeRetention();
      }
      return attempt;
    } catch (Exception error) {
      DROPPED.incrementAndGet();
      return null;
    }
  }

  static void preparation(
      Recorder target,
      PreparationRetention.Attempt attempt,
      PreparationRetention.Kind kind,
      PreparationTrace.Stage stage,
      long workerStartedNs,
      int stopReason,
      PreparationRetention.Metrics metrics) {
    if (attempt == null || recorder != target) return;
    try {
      JSONObject row =
          row(kind.event, attempt.request)
              .put("stage", stage.name())
              .put("queued_ns", attempt.queuedNs)
              .put("worker_started_ns", workerStartedNs);
      if (kind == PreparationRetention.Kind.STOP) row.put("stop_reason", stopReason);
      else metrics.write(row);
      String line = row.toString();
      synchronized (DiagnosticLog.class) {
        if (recorder != target) return;
        if (target.retention.update(attempt, kind, line)) target.wakeRetention();
        target.offer(line);
      }
    } catch (Exception error) {
      DROPPED.incrementAndGet();
    }
  }

  private static JSONObject row(String event, long request) throws org.json.JSONException {
    return new JSONObject()
        .put("session", SESSION)
        .put("seq", id())
        .put("ns", SystemClock.elapsedRealtimeNanos())
        .put("event", event)
        .put("request", request)
        .put("parent", parent())
        .put("thread", Thread.currentThread().getId())
        .put("dropped", DROPPED.get());
  }

  /** Pass only fixed phase/outcome labels. Never record exception text or stack traces here. */
  static void exception(String phase, String outcome, Throwable error) {
    Phase operation =
        switch (phase) {
          case "camera.source_lookup" -> Phase.CAMERA_FIND_SOURCE;
          case "camera.wifi_profiles" -> Phase.CAMERA_WIFI_PROFILES;
          case "camera.sd_status", "camera.sd_verify" -> Phase.CAMERA_SD_CHECK;
          case "index.archive_metadata", "index.e2_metadata" -> Phase.GALLERY_INDEX;
          case "e2_cleanup.plan", "e2_cleanup.remove", "e2_cleanup.preview" -> Phase.CLOUD_CLEANUP;
          case "nano.admission", "nano.foreground", "nano.resume", "nano.worker_start" ->
              Phase.NANO_ADMISSION;
          case "nano.settings_commit",
              "nano.settings_restore",
              "nano.credentials_api_save",
              "nano.credentials_api_read",
              "nano.credentials_e2_save",
              "nano.credentials_e2_read",
              "nano.job_read" ->
              Phase.NANO_SETTINGS;
          case "preparation.run" -> Phase.BACKGROUND_PREPARATION;
          case "ranking.commit", "ranking.restore" -> Phase.RANKING;
          default -> null;
        };
    if (operation != null) {
      switch (outcome) {
        case "busy" -> OperationBreadcrumbs.record(operation, Result.BUSY);
        case "unavailable" -> OperationBreadcrumbs.record(operation, Result.UNAVAILABLE);
        case "failed" -> OperationBreadcrumbs.record(operation, Result.FAILED);
        default -> {}
      }
    }
    event(
        "operation.exception",
        0,
        "phase",
        phase,
        "outcome",
        outcome,
        "exception",
        error.getClass().getName());
  }

  static Scope span(String name) {
    return new Scope(name);
  }

  static final class Scope implements AutoCloseable {
    final String name;
    final long id = id(), previous;

    Scope(String name) {
      this.name = name;
      event(name + ".start", id);
      previous = use(id);
    }

    public void close() {
      event(name + ".end", id);
      use(previous);
    }
  }
}
