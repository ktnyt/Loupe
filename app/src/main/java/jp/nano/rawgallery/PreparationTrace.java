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
    ANALYSIS,
    STATUS,
    INDEX_CLOSE,
    FINISH
  }

  private static final long SAMPLE_INTERVAL_NS = TimeUnit.SECONDS.toNanos(30);
  private final DiagnosticLog.Recorder recorder = DiagnosticLog.currentRecorder();
  final long request = recorder == null ? 0 : DiagnosticLog.id();
  private final long queuedNs = recorder == null ? 0 : SystemClock.elapsedRealtimeNanos();
  private final PreparationRetention.Attempt retained =
      DiagnosticLog.acceptPreparation(recorder, request, queuedNs);
  final AtomicBoolean cancel = new AtomicBoolean();
  // The JobService callback can read the last entered stage without waiting for the worker.
  volatile Stage stage = Stage.QUEUED;
  private long workerStartedNs;
  int indexRows, inventoryChecked, preparationVisited, previewsReturned, placeholdersReturned;
  int total, ready;
  final PreparationFailures failures = new PreparationFailures();
  private int pruneChecked;
  private long lastSampleNs, stageStartedNs, previewNs, placeholderNs;
  private boolean previewEntered, placeholderEntered;

  void phase(Stage next) {
    stage(next);
    snapshot(PreparationRetention.Kind.PHASE);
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
      snapshot(PreparationRetention.Kind.PHASE);
    }
    if (next == Stage.PLACEHOLDER && !placeholderEntered) {
      placeholderEntered = true;
      snapshot(PreparationRetention.Kind.PHASE);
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
    snapshot(PreparationRetention.Kind.SAMPLE);
  }

  void stop(Stage observed, int reason) {
    if (recorder == null) return;
    DiagnosticLog.preparation(
        recorder,
        retained,
        PreparationRetention.Kind.STOP,
        observed,
        observed == Stage.QUEUED ? 0 : workerStartedNs,
        reason,
        null);
  }

  void exit() {
    snapshot(PreparationRetention.Kind.EXIT);
  }

  private void addStageTime(long now) {
    if (stage == Stage.PREVIEW) previewNs += now - stageStartedNs;
    if (stage == Stage.PLACEHOLDER) placeholderNs += now - stageStartedNs;
  }

  private void snapshot(PreparationRetention.Kind kind) {
    if (retained == null || DiagnosticLog.currentRecorder() != recorder) return;
    long elapsed = SystemClock.elapsedRealtimeNanos() - stageStartedNs;
    DiagnosticLog.preparation(
        recorder,
        retained,
        kind,
        stage,
        workerStartedNs,
        0,
        new PreparationRetention.Metrics(
            indexRows,
            inventoryChecked,
            pruneChecked,
            preparationVisited,
            previewsReturned,
            placeholdersReturned,
            total,
            ready,
            failures.total(),
            previewNs + (stage == Stage.PREVIEW ? elapsed : 0),
            placeholderNs + (stage == Stage.PLACEHOLDER ? elapsed : 0)));
  }
}
