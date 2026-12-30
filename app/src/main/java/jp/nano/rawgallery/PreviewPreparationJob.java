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
        .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_LINEAR)
        .setRequiresStorageNotLow(true)
        .setRequiresCharging(true)
        .setPersisted(true)
        .build();
  }

  static void upgradePending(Context c) {
    JobScheduler scheduler = c.getSystemService(JobScheduler.class);
    JobInfo pending = scheduler.getPendingJob(JOB);
    if (pending != null
        && (!pending.isRequireCharging()
            || pending.getBackoffPolicy() != JobInfo.BACKOFF_POLICY_LINEAR))
      scheduler.schedule(job(c));
  }

  static void schedule(Context c) {
    JobScheduler scheduler = c.getSystemService(JobScheduler.class);
    JobInfo pending = scheduler.getPendingJob(JOB);
    if (pending == null || !pending.isRequireCharging()) scheduler.schedule(job(c));
  }

  static boolean allowed(boolean charging, boolean browsing, boolean transferring) {
    return charging && !browsing && !transferring;
  }

  // Automatic uploads read originals. Only local mutations and interactive transfers
  // need to preempt the charging-only, single-threaded preview worker.
  private static String transferBlocker(Context c) {
    if (CameraImportGate.busyForDisplayRecovery()) return "CAMERA_IO";
    if (StagedPhotoTransfer.state(c).transferring()) return "STAGED_TRANSFER";
    if (PhotoMoveStatus.current().running()) return "PHOTO_MOVE";
    if (E2Cleanup.progress() != null || E2Cleanup.reconciling()) return "LOCAL_CLEANUP";
    if (E2TransferStatus.restoringLocally()) return "LOCAL_RESTORE";
    if (E2TransferStatus.anyRunning()) return "MANUAL_TRANSFER";
    return "NONE";
  }

  static boolean transferring(Context c) {
    return !"NONE".equals(transferBlocker(c));
  }

  private static boolean charging(Context c) {
    if (c.getSystemService(BatteryManager.class).isCharging()) return true;
    // Some devices report active charging to the battery service before JobScheduler.
    Intent state = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
    return state != null
        && PreviewResume.powered(
            state.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0),
            state.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN));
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
      var summary =
          PreparationFailures.snapshot(
              c.getSharedPreferences("preview-preparation", 0), active.get() > 0);
      if (summary != null) {
        summary.put("auto_sync_now", E2SyncJob.running());
        summary.put("transfer_blocker_now", transferBlocker(c));
        summary.put("browsing_now", browsing());
      }
      return summary;
    }
  }

  public boolean onStartJob(JobParameters params) {
    if (!charging(this)) {
      // A persisted job created before the charging constraint may be delivered on upgrade.
      getSystemService(JobScheduler.class).schedule(job(this));
      return false;
    }
    if (browsing()) return false;
    scheduled.incrementAndGet();
    starts.incrementAndGet();
    Foreground owner = foreground;
    if (owner != null) owner.stopPass();
    PreparationTrace trace = new PreparationTrace();
    attempt = trace;
    long previous = DiagnosticLog.parent();
    if (trace.request != 0) DiagnosticLog.use(trace.request);
    try {
      WORKER.execute(
          () -> {
            try {
              boolean retry = new Pass(getApplicationContext()).run(trace);
              if (!trace.cancel.get()) jobFinished(params, retry);
            } finally {
              scheduled.decrementAndGet();
              trace.exit();
            }
          });
    } finally {
      if (trace.request != 0) DiagnosticLog.use(previous);
    }
    return true;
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

  private static boolean powerAndStorageReady(Context context) {
    return PreviewResume.canPrepare(
        charging(context),
        context.registerReceiver(null, new IntentFilter(Intent.ACTION_DEVICE_STORAGE_LOW)) != null);
  }

  // Preserve existing previews: do not count bytes that require cache eviction.
  private static boolean lowSpace(Context context) {
    return new android.os.StatFs(context.getFilesDir().getPath()).getAvailableBytes()
        < 1024L * 1024 * 1024;
  }

  private static final AtomicInteger starts = new AtomicInteger();
  private static final AtomicInteger scheduled = new AtomicInteger();
  private static volatile Foreground foreground;

  /** Only assist an existing reservation while its progress screen is in the foreground. */
  static final class Foreground {
    private volatile boolean closed, done;
    private volatile PreparationTrace running;
    private volatile long nextCheck;

    void close() {
      closed = true;
      stopPass();
    }

    void stopPass() {
      PreparationTrace trace = running;
      if (trace != null) trace.cancel.set(true);
    }

    void check(Context context) {
      int generation = starts.get();
      if (closed
          || done
          || running != null
          || scheduled.get() > 0
          || SystemClock.elapsedRealtime() < nextCheck
          || browsing()) return;
      nextCheck = SystemClock.elapsedRealtime() + 5000;
      if (!powerAndStorageReady(context)
          || transferring(context)
          || context.getSystemService(JobScheduler.class).getPendingJob(JOB) == null
          || lowSpace(context)) return;
      PreparationTrace trace = new PreparationTrace();
      running = trace;
      foreground = this;
      WORKER.execute(
          () -> {
            try {
              if (closed
                  || trace.cancel.get()
                  || context.getSystemService(JobScheduler.class).getPendingJob(JOB) == null
                  || !PreviewResume.stillPending(generation, starts.get(), scheduled.get())) return;
              boolean retry = new Pass(context).run(trace);
              done = !retry;
              if (retry) nextCheck = SystemClock.elapsedRealtime() + 30000;
            } finally {
              trace.exit();
              if (foreground == this) foreground = null;
              running = null;
            }
          });
    }
  }

  private static final class Pass {
    private final Context context;

    Pass(Context context) {
      this.context = context;
      nextPosition =
          context.getSharedPreferences("preview-preparation", 0).getInt("nextPosition", 0);
    }

    // JobScheduler also cancels the attempt on unplug. Avoid a battery-service IPC per row/chunk.
    private volatile long nextPowerCheck;
    private boolean readyAtCheck;

    private boolean paused() {
      long now = SystemClock.elapsedRealtime();
      if (now >= nextPowerCheck) {
        readyAtCheck = powerAndStorageReady(context);
        nextPowerCheck = now + 1000;
      }
      return !allowed(readyAtCheck, browsing(), transferring(context));
    }

    // The worker is single-threaded. Measure new previews separately from the inventory.
    private int baseline, nextPosition;
    private long started;

    private void save(
        boolean countsKnown, PreparationTrace trace, JobState.Kind kind, String state) {
      synchronized (active) {
        JobState.write(
                context.getSharedPreferences("preview-preparation", 0).edit(),
                "preparation",
                kind,
                System.currentTimeMillis())
            .putBoolean("preparationCountsKnown", countsKnown)
            .putInt("nextPosition", nextPosition)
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

    boolean run(PreparationTrace trace) {
      AtomicBoolean cancel = trace.cancel;
      trace.phase(PreparationTrace.Stage.WORKER_SETUP);
      android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
      boolean retry = false, countsKnown = false, lowSpace = false;
      trace.phase(PreparationTrace.Stage.INDEX_LOAD);
      if (cancel.get() || paused()) {
        return true;
      }
      inventory = true;
      active.incrementAndGet();
      try (var live = GalleryProgress.startPreview();
          GalleryIndex index = new GalleryIndex(context)) {
        try {
          PhotoRepository repository = new PhotoRepository(context, true);
          List<PhotoRepository.Photo> photos = index.load(null, "すべて").photos;
          trace.indexRows = photos.size();
          trace.phase(PreparationTrace.Stage.INVENTORY);
          BitSet prepared = new BitSet(photos.size());
          BitSet unavailable = new BitSet(photos.size());

          for (PhotoRepository.Photo p : photos) {
            trace.sample();
            if (local(p)) {
              if (cancel.get() || paused()) {
                return true;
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
          int start = nextPosition;
          while (trace.preparationVisited < photos.size()) {
            trace.stage(PreparationTrace.Stage.READINESS);
            trace.sample();
            if (cancel.get() || paused()) {
              retry = true;
              break;
            }
            live.update(GalleryProgress.Stage.PREPARING, trace.preparationVisited, photos.size());
            int position = PreviewResume.position(start, trace.preparationVisited++, photos.size());
            PhotoRepository.Photo p = photos.get(position);
            if (!local(p) || unavailable.get(position)) continue;
            boolean wasReady = prepared.get(position);
            if (wasReady && PreviewPlaceholders.get(context).has(p)) continue;
            if (lowSpace(context)) {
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
              if (cancel.get() || paused()) {
                retry = true;
                break;
              }
              if (!PreviewPlaceholders.get(context).has(p)) {
                android.graphics.Bitmap small = PhotoRepository.bitmap(repository.preview(p), 64);
                try {
                  if (cancel.get() || paused()) {
                    retry = true;
                    break;
                  }
                  PreviewPlaceholders.get(context).store(p, small);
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
            nextPosition = position + 1;
            trace.stage(PreparationTrace.Stage.STATUS);
            save(countsKnown, trace, JobState.Kind.RUNNING, "準備中");
          }
          trace.stage(PreparationTrace.Stage.STATUS);
          if (cancel.get() || paused() || (retry && !lowSpace)) {
            retry = true;
            save(countsKnown, trace, JobState.Kind.PAUSED, "一時停止中");
          } else if (!retry && !cancel.get()) {
            nextPosition = 0;
            live.complete(photos.size());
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
      return retry;
    }
  }
}
