package jp.nano.rawgallery;

import android.os.SystemClock;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Observation for one accepted JobScheduler attempt. The worker owns counts and timings. */
final class PreparationTrace {
  enum Stage {
    QUEUED,
    WORKER_SETUP,
    INDEX_LOAD,
    INVENTORY,
    PRUNE,
    READINESS,
    PREVIEW,
    PLACEHOLDER,
    STATUS,
    INDEX_CLOSE,
    FINISH
  }

  private static final long SAMPLE_INTERVAL_NS = TimeUnit.SECONDS.toNanos(30);
  private final DiagnosticLog.Recorder recorder = DiagnosticLog.currentRecorder();
  final long request = recorder == null ? 0 : DiagnosticLog.id();
  private final long queuedNs = recorder == null ? 0 : SystemClock.elapsedRealtimeNanos();
  final AtomicBoolean cancel = new AtomicBoolean();
  // The JobService callback can read the last entered stage without waiting for the worker.
  volatile Stage stage = Stage.QUEUED;
  private long workerStartedNs;
  int indexRows, inventoryChecked, preparationVisited, previewsReturned, placeholdersReturned;
  int total, ready, failed;
  private int pruneChecked;
  private long lastSampleNs, stageStartedNs, previewNs, placeholderNs;
  private boolean previewEntered, placeholderEntered;

  void phase(Stage next) {
    stage(next);
    snapshot("preparation.phase");
  }

  void stage(Stage next) {
    if (recorder == null || stage == next) return;
    long now = SystemClock.elapsedRealtimeNanos();
    addStageTime(now);
    stageStartedNs = now;
    if (next == Stage.WORKER_SETUP) {
      workerStartedNs = now;
      lastSampleNs = now;
    }
    stage = next;
    if (next == Stage.PREVIEW && !previewEntered) {
      previewEntered = true;
      snapshot("preparation.phase");
    }
    if (next == Stage.PLACEHOLDER && !placeholderEntered) {
      placeholderEntered = true;
      snapshot("preparation.phase");
    }
  }

  void pruneProgress(int checked) {
    pruneChecked = checked;
    sample();
  }

  void sample() {
    if (recorder == null) return;
    long now = SystemClock.elapsedRealtimeNanos();
    if (now - lastSampleNs < SAMPLE_INTERVAL_NS) return;
    lastSampleNs = now;
    snapshot("preparation.sample");
  }

  void stop(Stage observed, int reason) {
    if (recorder == null) return;
    DiagnosticLog.event(
        recorder,
        "preparation.stop",
        request,
        "stage",
        observed.name(),
        "stop_reason",
        reason,
        "queued_ns",
        queuedNs,
        "worker_started_ns",
        observed == Stage.QUEUED ? 0 : workerStartedNs);
  }

  void exit() {
    snapshot("preparation.exit");
  }

  private void addStageTime(long now) {
    if (stage == Stage.PREVIEW) previewNs += now - stageStartedNs;
    if (stage == Stage.PLACEHOLDER) placeholderNs += now - stageStartedNs;
  }

  private void snapshot(String event) {
    if (recorder == null) return;
    long elapsed = SystemClock.elapsedRealtimeNanos() - stageStartedNs;
    DiagnosticLog.event(
        recorder,
        event,
        request,
        "stage",
        stage.name(),
        "queued_ns",
        queuedNs,
        "worker_started_ns",
        workerStartedNs,
        "index_rows",
        indexRows,
        "inventory_checked",
        inventoryChecked,
        "prune_checked",
        pruneChecked,
        "preparation_visited",
        preparationVisited,
        "previews_returned",
        previewsReturned,
        "placeholders_returned",
        placeholdersReturned,
        "total",
        total,
        "ready",
        ready,
        "failed",
        failed,
        "preview_ns",
        previewNs + (stage == Stage.PREVIEW ? elapsed : 0),
        "placeholder_ns",
        placeholderNs + (stage == Stage.PLACEHOLDER ? elapsed : 0));
  }
}
