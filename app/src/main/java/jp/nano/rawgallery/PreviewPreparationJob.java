package jp.nano.rawgallery;

import android.app.job.*;
import android.content.*;
import android.os.BatteryManager;
import android.os.Build;
import android.os.SystemClock;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import jp.nano.rawgallery.OperationBreadcrumbs.Phase;
import jp.nano.rawgallery.OperationBreadcrumbs.Result;
import jp.nano.rawgallery.camera.CameraImportGate;

/** Local-only, resumable preview preparation. Originals are never changed or restored. */
public final class PreviewPreparationJob extends JobService {
  private static final int JOB = 7013;
  private static final java.util.concurrent.ExecutorService WORKER =
      new DiagnosticExecutor("PreviewPreparation.worker", 1);
  private static volatile int visible;
  private PreparationTrace attempt;
  private static volatile boolean inventory;
  private static final AtomicInteger active = new AtomicInteger();

  static void enter() {
    visible++;
    DiagnosticLog.event("preparation.pause", 0);
  }

  static void leave(Context c) {
    visible = Math.max(0, visible - 1);
    if (visible == 0) schedule(c);
  }

  static boolean browsing() {
    return visible > 0;
  }

  static JobInfo job(Context c) {
    return new JobInfo.Builder(JOB, new ComponentName(c, PreviewPreparationJob.class))
        .setMinimumLatency(1500)
        .setRequiresStorageNotLow(true)
        .setRequiresCharging(true)
        .setPersisted(true)
        .build();
  }

  static void upgradePending(Context c) {
    JobScheduler scheduler = c.getSystemService(JobScheduler.class);
    JobInfo pending = scheduler.getPendingJob(JOB);
    if (pending != null && !pending.isRequireCharging()) scheduler.schedule(job(c));
  }

  static void schedule(Context c) {
    JobScheduler scheduler = c.getSystemService(JobScheduler.class);
    JobInfo pending = scheduler.getPendingJob(JOB);
    if (pending == null || !pending.isRequireCharging()) scheduler.schedule(job(c));
  }

  static boolean allowed(boolean charging, boolean browsing, boolean transferring) {
    return charging && !browsing && !transferring;
  }

  private static boolean transferring(Context c) {
    return CameraImportGate.hasAcceptedTransfer()
        || CameraImportGate.lock.isLocked()
        || StagedPhotoTransfer.state(c).transferring()
        || E2SyncJob.running()
        || E2TransferStatus.anyRunning();
  }

  private static boolean charging(Context c) {
    return c.getSystemService(BatteryManager.class).isCharging();
  }

  // JobScheduler also cancels the attempt on unplug. Avoid a battery-service IPC per row/chunk.
  private volatile long nextPowerCheck;
  private boolean chargingAtCheck;

  private boolean paused() {
    long now = SystemClock.elapsedRealtime();
    if (now >= nextPowerCheck) {
      chargingAtCheck = charging(this);
      nextPowerCheck = now + 1000;
    }
    return !allowed(chargingAtCheck, browsing(), transferring(this));
  }

  static boolean local(PhotoRepository.Photo p) {
    if (p.isVideo()) return false;
    String scheme = p.uri.getScheme(), authority = p.uri.getAuthority();
    return "file".equals(scheme)
        || ("content".equals(scheme)
            && ("media".equals(authority)
                || "com.android.externalstorage.documents".equals(authority)));
  }

  static String status(Context c) {
    DashboardObservation o = observation(c);
    return (o.known ? o.count(o.ready) + " / " + o.count(o.total) + "枚の準備ができました" : "枚数は未計測です")
        + "\n"
        + o.status()
        + (o.known ? "\n準備できなかった写真：" + o.count(o.failed) + "枚" : "")
        + "\n充電中に進めます。写真の閲覧中や取り込み・転送中は一時停止します。";
  }

  static DashboardObservation observation(Context c) {
    SharedPreferences p = c.getSharedPreferences("preview-preparation", 0);
    boolean power = charging(c), busy = transferring(c);
    synchronized (active) {
      if (inventory)
        return new DashboardObservation(
            JobState.observed(JobState.Kind.RUNNING, 0, false, 0, 0, 0),
            browsing(),
            power,
            busy,
            -1,
            0);
      return new DashboardObservation(
          snapshot(c), browsing(), power, busy, p.getInt("added", -1), p.getLong("elapsedMs", 0));
    }
  }

  static JobState snapshot(Context c) {
    return JobState.read(
        c.getSharedPreferences("preview-preparation", 0), "preparation", active.get() > 0, true);
  }

  static org.json.JSONObject diagnostics(Context c) throws org.json.JSONException {
    synchronized (active) {
      return PreparationFailures.snapshot(
          c.getSharedPreferences("preview-preparation", 0), active.get() > 0);
    }
  }

  // The worker is single-threaded. Measure new previews separately from the inventory.
  private int baseline;
  private long started;

  private void save(boolean countsKnown, PreparationTrace trace, JobState.Kind kind, String state) {
    synchronized (active) {
      JobState.write(
              getSharedPreferences("preview-preparation", 0).edit(),
              "preparation",
              kind,
              System.currentTimeMillis())
          .putBoolean("preparationCountsKnown", countsKnown)
          .putInt("ready", trace.ready)
          .putInt("total", trace.total)
          .putInt("failed", trace.failures.total())
          .putString(PreparationFailures.KEY, countsKnown ? trace.failures.encoded() : null)
          .putString("state", state)
          .putInt("added", countsKnown ? trace.ready - baseline : -1)
          .putLong("elapsedMs", countsKnown ? SystemClock.elapsedRealtime() - started : 0)
          .apply();
    }
  }

  public boolean onStartJob(JobParameters params) {
    if (!charging(this)) {
      // A persisted job created before the charging constraint may be delivered on upgrade.
      getSystemService(JobScheduler.class).schedule(job(this));
      return false;
    }
    if (browsing()) return false;
    nextPowerCheck = 0;
    PreparationTrace trace = new PreparationTrace();
    attempt = trace;
    long previous = DiagnosticLog.parent();
    if (trace.request != 0) DiagnosticLog.use(trace.request);
    try {
      WORKER.execute(
          () -> {
            try {
              run(params, trace);
            } finally {
              trace.exit();
            }
          });
    } finally {
      if (trace.request != 0) DiagnosticLog.use(previous);
    }
    return true;
  }

  private void run(JobParameters params, PreparationTrace trace) {
    AtomicBoolean cancel = trace.cancel;
    trace.phase(PreparationTrace.Stage.WORKER_SETUP);
    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
    boolean retry = false, countsKnown = false, lowSpace = false;
    trace.phase(PreparationTrace.Stage.INDEX_LOAD);
    if (cancel.get() || paused()) {
      if (!cancel.get()) jobFinished(params, true);
      return;
    }
    inventory = true;
    active.incrementAndGet();
    try (var live = GalleryProgress.startPreview();
        GalleryIndex index = new GalleryIndex(this)) {
      try {
        PhotoRepository repository = new PhotoRepository(this, true);
        List<PhotoRepository.Photo> photos = index.load(null, "すべて").photos;
        trace.indexRows = photos.size();
        trace.phase(PreparationTrace.Stage.INVENTORY);
        BitSet prepared = new BitSet(photos.size());
        BitSet unavailable = new BitSet(photos.size());

        for (PhotoRepository.Photo p : photos) {
          trace.sample();
          if (local(p)) {
            if (cancel.get() || paused()) {
              if (!cancel.get()) jobFinished(params, true);
              return;
            }
            trace.total++;
            try {
              if (repository.prepared(p)) {
                prepared.set(trace.inventoryChecked);
                trace.ready++;
              }
            } catch (java.io.IOException | SecurityException e) {
              DiagnosticLog.exception("preparation.item", "failed", e);
              unavailable.set(trace.inventoryChecked);
              trace.failures.add(PreparationFailures.Stage.INVENTORY, e);
            }
          }
          trace.inventoryChecked++;
          live.update(GalleryProgress.Stage.INVENTORY, trace.inventoryChecked, photos.size());
        }
        countsKnown = true;
        // A partial index or disconnected card cannot establish that an original was deleted.
        baseline = trace.ready;
        started = SystemClock.elapsedRealtime();
        trace.stage(PreparationTrace.Stage.STATUS);
        save(countsKnown, trace, JobState.Kind.RUNNING, "準備中");
        inventory = false;
        trace.phase(PreparationTrace.Stage.READINESS);
        for (PhotoRepository.Photo p : photos) {
          trace.stage(PreparationTrace.Stage.READINESS);
          trace.sample();
          if (cancel.get() || paused()) {
            retry = true;
            break;
          }
          live.update(GalleryProgress.Stage.PREPARING, trace.preparationVisited, photos.size());
          int position = trace.preparationVisited++;
          if (!local(p) || unavailable.get(position)) continue;
          boolean wasReady = prepared.get(position);
          if (wasReady && PreviewPlaceholders.get(this).has(p)) continue;
          if (getFilesDir().getUsableSpace() < 1024L * 1024 * 1024) {
            lowSpace = true;
            trace.stage(PreparationTrace.Stage.STATUS);
            save(countsKnown, trace, JobState.Kind.PAUSED, "空き容量が少ないため一時停止");
            retry = true;
            break;
          }
          var failureStage = PreparationFailures.Stage.PREVIEW;
          try {
            trace.stage(PreparationTrace.Stage.PREVIEW);
            if (!repository.prepare(p, () -> cancel.get() || paused())) {
              retry = true;
              break;
            }
            trace.previewsReturned++;
            if (!wasReady && repository.prepared(p)) trace.ready++;
            trace.sample();
            failureStage = PreparationFailures.Stage.PLACEHOLDER;
            trace.stage(PreparationTrace.Stage.PLACEHOLDER);
            if (!cancel.get() && !paused() && !PreviewPlaceholders.get(this).has(p)) {
              android.graphics.Bitmap small = PhotoRepository.bitmap(repository.preview(p), 64);
              try {
                if (cancel.get() || paused()) {
                  retry = true;
                  break;
                }
                PreviewPlaceholders.get(this).store(p, small);
                trace.placeholdersReturned++;
              } finally {
                small.recycle();
              }
            }
          } catch (Exception e) {
            boolean paused = cancel.get() || paused();
            DiagnosticLog.exception("preparation.item", paused ? "cancelled" : "failed", e);
            if (paused) {
              retry = true;
              break;
            }
            trace.failures.add(failureStage, e);
          }
          trace.stage(PreparationTrace.Stage.STATUS);
          save(countsKnown, trace, JobState.Kind.RUNNING, "準備中");
        }
        trace.stage(PreparationTrace.Stage.STATUS);
        if (cancel.get() || paused() || (retry && !lowSpace)) {
          retry = true;
          save(countsKnown, trace, JobState.Kind.PAUSED, "一時停止中");
        } else if (!retry && !cancel.get()) {
          save(
              countsKnown,
              trace,
              trace.failures.total() == 0 ? JobState.Kind.COMPLETE : JobState.Kind.PARTIAL,
              trace.failures.total() == 0 ? "準備できました" : "一部の写真を準備できませんでした");
          if (trace.failures.total() != 0)
            OperationBreadcrumbs.record(Phase.BACKGROUND_PREPARATION, Result.PARTIAL);
        }
      } finally {
        trace.stage(PreparationTrace.Stage.INDEX_CLOSE);
      }
    } catch (Exception e) {
      boolean stopped = cancel.get();
      boolean paused = paused();
      DiagnosticLog.exception(
          "preparation.run", stopped ? "cancelled" : paused ? "paused" : "failed", e);
      if (!stopped) {
        trace.stage(PreparationTrace.Stage.STATUS);
        save(
            countsKnown,
            trace,
            paused ? JobState.Kind.PAUSED : JobState.Kind.FAILED,
            paused ? "一時停止中" : "準備を再開できませんでした");
      }
      retry = true;
    } finally {
      inventory = false;
      active.decrementAndGet();
    }
    trace.stage(PreparationTrace.Stage.FINISH);
    if (!cancel.get()) jobFinished(params, retry);
  }

  public boolean onStopJob(JobParameters params) {
    PreparationTrace trace = attempt;
    if (trace != null) {
      PreparationTrace.Stage stage = trace.stage;
      trace.cancel.set(true);
      trace.stop(stage, Build.VERSION.SDK_INT >= 31 ? params.getStopReason() : -1);
    }
    return true;
  }
}
