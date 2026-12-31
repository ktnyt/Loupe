package jp.nano.rawgallery;

import android.app.job.*;
import android.content.*;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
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
  private static final DiagnosticExecutor PREVIEWS =
      new DiagnosticExecutor("Preparation.preview", 2);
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

  private static long retryDelay(Context c) {
    long retryAt = c.getSharedPreferences("preview-preparation", 0).getLong("sourceRetryAt", 0);
    return PreviewResume.retryDelay(retryAt, System.currentTimeMillis());
  }

  static void retryNow(Context c) {
    var prefs = c.getSharedPreferences("preview-preparation", 0);
    if (retryDelay(c) > 0) {
      reservations.incrementAndGet();
      prefs.edit().remove("sourceRetryAt").apply();
      c.getSystemService(JobScheduler.class).schedule(job(c));
    } else schedule(c);
  }

  static JobInfo job(Context c) {
    return new JobInfo.Builder(JOB, new ComponentName(c, PreviewPreparationJob.class))
        .setMinimumLatency(Math.max(1500, retryDelay(c)))
        .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_LINEAR)
        .setRequiresStorageNotLow(true)
        .setRequiresCharging(true)
        .setPersisted(true)
        .build();
  }

  static void upgradePending(Context c) {
    var prefs = c.getSharedPreferences("preview-preparation", 0);
    if (!prefs.contains("sourceDeferred") && retryDelay(c) > 0) {
      retryNow(c);
      return;
    }
    JobScheduler scheduler = c.getSystemService(JobScheduler.class);
    JobInfo pending = scheduler.getPendingJob(JOB);
    if (pending != null
        && (!pending.isRequireCharging()
            || pending.getBackoffPolicy() != JobInfo.BACKOFF_POLICY_LINEAR))
      scheduler.schedule(job(c));
  }

  static void schedule(Context c) {
    reservations.incrementAndGet();
    JobScheduler scheduler = c.getSystemService(JobScheduler.class);
    JobInfo pending = scheduler.getPendingJob(JOB);
    if (pending == null || !pending.isRequireCharging()) scheduler.schedule(job(c));
  }

  static boolean allowed(boolean charging, boolean browsing, boolean transferring) {
    return charging && !browsing && !transferring;
  }

  // Automatic uploads read originals. Only local mutations and interactive transfers
  // need to preempt background preparation.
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

  static boolean thermalPaused(Context c) {
    return c.getSystemService(PowerManager.class).getCurrentThermalStatus()
        >= PowerManager.THERMAL_STATUS_SEVERE;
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
    return (o.old() && o.known ? "前回の記録 " : "")
        + (o.known ? o.count(o.ready) + " / " + o.count(o.total) + "枚の準備ができました" : "枚数は未計測です")
        + "\n"
        + o.status()
        + (o.known ? "\n準備できなかった写真：" + o.count(o.failed) + "枚" : "")
        + "\n充電中に進めます。写真の閲覧中や取り込み・転送中は一時停止します。";
  }

  static DashboardObservation observation(Context c) {
    SharedPreferences p = c.getSharedPreferences("preview-preparation", 0);
    boolean power = charging(c), busy = transferring(c);
    synchronized (active) {
      var measured =
          new DashboardObservation(
              snapshot(c), browsing(), power, busy, thermalPaused(c), p, inventory);
      return !inventory && p.getBoolean("inventoryFailed", false)
          ? measured.unreadable()
          : measured;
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
        summary.put(
            "inventoryFailed",
            c.getSharedPreferences("preview-preparation", 0).getBoolean("inventoryFailed", false));
        summary.put("auto_sync_now", E2SyncJob.running());
        summary.put("transfer_blocker_now", transferBlocker(c));
        summary.put("browsing_now", browsing());
        summary.put(
            "thermal_status_now", c.getSystemService(PowerManager.class).getCurrentThermalStatus());
        summary.put("interactive_now", c.getSystemService(PowerManager.class).isInteractive());
        var prefs = c.getSharedPreferences("preview-preparation", 0);
        for (String key :
            List.of(
                "analysisReady",
                "analysisTotal",
                "placeholderReady",
                "analysisAdded",
                "placeholderAdded",
                "added",
                "inventoryMs",
                "previousReadyMissing",
                "previousReadyUnavailable",
                "previousReadyOutsideIndex",
                "previousReadyReused",
                "newlyObservedReady",
                "absentPairs",
                "sourceDeferred",
                "sourceProbes",
                "maxInFlight")) if (prefs.contains(key)) summary.put(key, prefs.getInt(key, -1));
        summary.put("sourceUnavailable", prefs.getBoolean("sourceUnavailable", false));
        summary.put("sourceRetryDelayMs", retryDelay(c));
        if (prefs.contains("elapsedMs")) summary.put("elapsedMs", prefs.getLong("elapsedMs", 0));
      }
      return summary;
    }
  }

  public boolean onStartJob(JobParameters params) {
    if (!charging(this) || retryDelay(this) > 0) {
      // Also defer older reservations and scheduler backoff retries that arrive too early.
      getSystemService(JobScheduler.class).schedule(job(this));
      return false;
    }
    scheduled.incrementAndGet();
    starts.incrementAndGet();
    synchronized (HANDOFF) {
      // The single worker delivers the result after the assisted pass exits. Android now
      // owns cancellation of that same trace, including during inventory.
      Foreground owner = foreground;
      if (owner != null && owner.started && !owner.running.cancel.get()) {
        PreparationTrace adopted = owner.running;
        attempt = adopted;
        DiagnosticLog.event("preparation.handoff", adopted.request);
        WORKER.execute(
            () -> {
              try {
                if (!adopted.cancel.get())
                  jobFinished(params, owner.retry || owner.reservation != reservations.get());
              } finally {
                scheduled.decrementAndGet();
              }
            });
        return true;
      }
    }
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
  private static final Object HANDOFF = new Object();
  private static Foreground foreground;
  private static volatile long nextAssist;
  private static final AtomicInteger reservations = new AtomicInteger();
  private static volatile int assisted = -1;

  /** The screen can start work for an existing reservation, but never owns the running pass. */
  static final class Foreground {
    private volatile boolean closed;
    private PreparationTrace running;
    private boolean started, retry = true;
    private int reservation;
    private volatile long nextCheck;

    void close() {
      synchronized (HANDOFF) {
        closed = true;
      }
    }

    void check(Context context) {
      int generation = starts.get();
      int reservation = reservations.get();
      long now = SystemClock.elapsedRealtime();
      if (closed
          || assisted == reservation
          || scheduled.get() > 0
          || now < nextCheck
          || now < nextAssist
          || browsing()) return;
      nextCheck = now + 5000;
      synchronized (HANDOFF) {
        if (foreground != null) return;
      }
      if (retryDelay(context) > 0
          || !powerAndStorageReady(context)
          || transferring(context)
          || context.getSystemService(JobScheduler.class).getPendingJob(JOB) == null
          || lowSpace(context)) return;
      synchronized (HANDOFF) {
        if (closed
            || foreground != null
            || assisted == reservation
            || !PreviewResume.stillPending(generation, starts.get(), scheduled.get())) return;
        this.reservation = reservation;
        running = new PreparationTrace();
        foreground = this;
      }
      WORKER.execute(
          () -> {
            PreparationTrace trace = running;
            try {
              if (context.getSystemService(JobScheduler.class).getPendingJob(JOB) == null) return;
              synchronized (HANDOFF) {
                if (!PreviewResume.stillPending(generation, starts.get(), scheduled.get())) return;
                started = true;
                retry = true;
              }
              DiagnosticLog.event("preparation.assist", trace.request);
              retry = new Pass(context, true).run(trace);
              if (retry) nextAssist = SystemClock.elapsedRealtime() + 30000;
              else assisted = reservation;
            } finally {
              synchronized (HANDOFF) {
                foreground = null;
                started = false;
                running = null;
              }
              trace.exit();
            }
          });
    }
  }

  private static final class Pass {
    private final Context context;

    private final boolean assistedPass;

    Pass(Context context) {
      this(context, false);
    }

    Pass(Context context, boolean assistedPass) {
      this.assistedPass = assistedPass;
      this.context = context;
      lowRam = context.getSystemService(android.app.ActivityManager.class).isLowRamDevice();
      nextPosition =
          context.getSharedPreferences("preview-preparation", 0).getInt("nextPosition", 0);
    }

    // JobScheduler also cancels the attempt on unplug. Avoid a battery-service IPC per row/chunk.
    private volatile long nextPowerCheck;
    private volatile int window;
    private final boolean lowRam;
    private boolean spaceLimited;
    private volatile boolean aborted;

    private int placeholderReady,
        placeholderBaseline,
        analysisReady,
        analysisBaseline,
        analysisTotal;
    private final BitSet prepared = new BitSet(),
        placeholders = new BitSet(),
        analyzed = new BitSet(),
        bursts = new BitSet(),
        reviewable = new BitSet();

    private synchronized boolean paused() {
      long now = SystemClock.elapsedRealtime();
      if (now >= nextPowerCheck) {
        PowerManager power = context.getSystemService(PowerManager.class);
        window =
            powerAndStorageReady(context)
                    && (!assistedPass
                        || scheduled.get() > 0
                        || context.getSystemService(JobScheduler.class).getPendingJob(JOB) != null)
                ? PreviewResume.window(
                    power.isInteractive(),
                    power.getCurrentThermalStatus(),
                    lowRam,
                    Runtime.getRuntime().availableProcessors())
                : 0;
        nextPowerCheck = now + 1000;
      }
      return aborted || !allowed(window > 0, browsing(), transferring(context));
    }

    // Only the coordinator advances the cursor and publishes progress.
    private PreparationInventory audit;
    private int inventoryMs;
    private int baseline, nextPosition, maxInFlight;

    private static String source(PhotoRepository.Photo photo) {
      var uri = photo.uri;
      try {
        String volume = GalleryRemount.volume(uri);
        if (volume != null) return uri.getAuthority() + "/" + volume;
      } catch (IllegalArgumentException ignored) {
      }
      return uri.getScheme() + "/" + uri.getAuthority();
    }

    private long started, sourceRetryAt;
    private PreparationPeriod period;

    private void save(
        boolean countsKnown, PreparationTrace trace, JobState.Kind kind, String state) {
      synchronized (active) {
        var prefs = context.getSharedPreferences("preview-preparation", 0);
        if (!countsKnown && prefs.getBoolean("preparationCountsKnown", false)) {
          prefs.edit().putBoolean("inventoryFailed", true).apply();
          return;
        }
        var edit = prefs.edit();
        long elapsed = countsKnown ? SystemClock.elapsedRealtime() - started : 0;
        if (countsKnown) period.write(edit, elapsed);
        JobState.write(edit, "preparation", kind, System.currentTimeMillis())
            .putBoolean("inventoryFailed", false)
            .putBoolean("preparationCountsKnown", countsKnown)
            .putInt("nextPosition", nextPosition)
            .putBoolean("sourceUnavailable", sourceRetryAt > 0)
            .putInt("sourceDeferred", trace.failures.deferred)
            .putInt("sourceProbes", trace.failures.probes)
            .putLong("sourceRetryAt", sourceRetryAt)
            .putInt("ready", trace.ready)
            .putInt("total", trace.total)
            .putBoolean("lowSpace", spaceLimited)
            .putInt("maxInFlight", maxInFlight)
            .putInt("inventoryMs", countsKnown ? inventoryMs : -1)
            .putInt("previousReadyMissing", countsKnown ? audit.count(audit.missing) : -1)
            .putInt("previousReadyUnavailable", countsKnown ? audit.count(audit.unreadable) : -1)
            .putInt("previousReadyOutsideIndex", countsKnown ? audit.left() : -1)
            .putInt("previousReadyReused", countsKnown ? audit.count(audit.reused) : -1)
            .putInt("newlyObservedReady", countsKnown ? audit.count(audit.added) : -1)
            .putInt("absentPairs", countsKnown ? audit.absent : -1)
            .putInt("placeholderReady", placeholderReady)
            .putInt("placeholderAdded", placeholderReady - placeholderBaseline)
            .putInt("analysisTotal", analysisTotal)
            .putInt("analysisReady", analysisReady)
            .putInt("analysisAdded", analysisReady - analysisBaseline)
            .putInt("failed", trace.failures.total())
            .putString(PreparationFailures.KEY, countsKnown ? trace.failures.encoded() : null)
            .putString("state", state)
            .putInt("added", countsKnown ? trace.ready - baseline : -1)
            .putLong("elapsedMs", elapsed)
            .apply();
      }
    }

    private record Pending(
        int position, int visited, CompletableFuture<Boolean> task, boolean analysisAhead) {}

    private boolean process(
        List<PhotoRepository.Photo> photos,
        BitSet unavailable,
        PreparationTrace trace,
        GalleryProgress.Run live,
        PhotoRepository repository,
        ReviewPreparation analysis,
        ReviewPreparation extra) {
      int start = nextPosition;
      // Always sample the final candidate of each source, including after wrapping the cursor.
      Map<String, Integer> last = new HashMap<>();
      for (int n = 0; n < photos.size(); n++) {
        int i = PreviewResume.position(start, n, photos.size());
        if (!prepared.get(i) && !unavailable.get(i) && local(photos.get(i)))
          last.put(source(photos.get(i)), i);
      }
      long published = started;
      ArrayDeque<Pending> queue = new ArrayDeque<>();
      int submitted = 0;
      boolean spareBusy = false;
      try {
        while (submitted < photos.size() || !queue.isEmpty()) {
          trace.stage(PreparationTrace.Stage.READINESS);
          trace.sample();
          if (trace.cancel.get() || paused()) return false;
          while (submitted < photos.size() && queue.size() < window) {
            if (trace.cancel.get() || paused()) return false;
            int i = PreviewResume.position(start, submitted++, photos.size());
            var photo = photos.get(i);
            if (!local(photo)
                || unavailable.get(i)
                || (prepared.get(i)
                    && placeholders.get(i)
                    && (!reviewable.get(i) || analyzed.get(i)))) continue;
            if (!prepared.get(i)) {
              String volume = source(photo);
              if (trace.failures.defer(volume, i, Objects.equals(last.get(volume), i))) continue;
            }
            if (lowSpace(context)) {
              spaceLimited = true;
              return false;
            }
            // When most previews exist already, analyse a second cached frame
            // while the coordinator processes the first. Each detector has one owner.
            boolean ahead =
                prepared.get(i)
                    && reviewable.get(i)
                    && !analyzed.get(i)
                    && !spareBusy
                    && !queue.isEmpty();
            boolean needsPreview = !prepared.get(i);
            CompletableFuture<Boolean> task = null;
            if (needsPreview || ahead) {
              task =
                  CompletableFuture.supplyAsync(
                      () -> {
                        android.os.Process.setThreadPriority(
                            android.os.Process.THREAD_PRIORITY_BACKGROUND);
                        try {
                          if (trace.cancel.get() || paused()) return false;
                          if (ahead) return extra.prepare(photo, bursts.get(i));
                          return repository.prepare(photo, () -> trace.cancel.get() || paused());
                        } catch (IOException error) {
                          throw new java.util.concurrent.CompletionException(error);
                        }
                      },
                      PREVIEWS);
            }
            spareBusy |= ahead;
            queue.addLast(new Pending(i, submitted, task, ahead));
            maxInFlight = Math.max(maxInFlight, queue.size());
          }
          if (queue.isEmpty()) break;
          Pending pending = queue.getFirst();
          int position = pending.position();
          var photo = photos.get(position);
          trace.preparationVisited = pending.visited();
          live.update(GalleryProgress.Stage.PREPARING, trace.preparationVisited, photos.size());
          if (!finish(pending, photo, trace, repository, analysis)) return false;
          queue.removeFirst();
          if (pending.analysisAhead()) spareBusy = false;
          nextPosition = position + 1;
          long now = SystemClock.elapsedRealtime();
          if (now - published >= 1000) {
            trace.stage(PreparationTrace.Stage.STATUS);
            save(true, trace, JobState.Kind.RUNNING, "準備中");
            published = now;
          }
        }
        trace.preparationVisited = photos.size();
        return true;
      } finally {
        // No old writer may outlive its job or hand off to another pass.
        if (!queue.isEmpty()) aborted = true;
        for (Pending item : queue)
          if (item.task() != null) item.task().handle((v, error) -> null).join();
      }
    }

    private boolean finish(
        Pending pending,
        PhotoRepository.Photo photo,
        PreparationTrace trace,
        PhotoRepository repository,
        ReviewPreparation analysis) {
      int i = pending.position();
      if (pending.task() != null && !pending.analysisAhead()) {
        trace.stage(PreparationTrace.Stage.PREVIEW);
        try {
          if (!pending.task().join()) return false;
          trace.previewsReturned++;
          if (!repository.prepared(photo)) throw new IOException("Preview unavailable");
          trace.failures.previewReady(source(photo));
          trace.ready++;
          audit.generated(i);
        } catch (Exception error) {
          if (trace.cancel.get() || paused()) return false;
          if (error instanceof java.util.concurrent.CompletionException
              && error.getCause() instanceof Exception cause) error = cause;
          trace.failures.previewFailed(source(photo), i, error);
          DiagnosticLog.exception("preparation.item", "failed", error);
          return true;
        }
      }
      if (trace.cancel.get() || paused()) return false;
      if (!placeholders.get(i)) {
        trace.stage(PreparationTrace.Stage.PLACEHOLDER);
        try {
          var preview = repository.reviewPreview(photo);
          if (preview == null) throw new IOException("Preview unavailable");
          var small = PhotoRepository.bitmap(preview, 64);
          try {
            if (trace.cancel.get() || paused()) return false;
            var store = PreviewPlaceholders.get(context);
            store.store(photo, small);
            if (!store.has(photo)) throw new IOException("Placeholder unavailable");
            placeholderReady++;
            trace.placeholdersReturned++;
          } finally {
            small.recycle();
          }
        } catch (Exception error) {
          trace.failures.add(PreparationFailures.Stage.PLACEHOLDER, error);
          DiagnosticLog.exception("preparation.placeholder", "failed", error);
        }
      }
      if (trace.cancel.get() || paused()) return false;
      if (reviewable.get(i) && !analyzed.get(i)) {
        trace.stage(PreparationTrace.Stage.ANALYSIS);
        try {
          if (!(pending.analysisAhead()
              ? pending.task().join()
              : analysis.prepare(photo, bursts.get(i))))
            throw new IOException("Analysis unavailable");
          analysisReady++;
        } catch (Exception error) {
          trace.failures.add(PreparationFailures.Stage.ANALYSIS, error);
          DiagnosticLog.exception("preparation.analysis", "failed", error);
        }
      }
      return true;
    }

    boolean run(PreparationTrace trace) {
      AtomicBoolean cancel = trace.cancel;
      trace.phase(PreparationTrace.Stage.WORKER_SETUP);
      android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
      boolean retry = false, countsKnown = false;
      trace.phase(PreparationTrace.Stage.INDEX_LOAD);
      // A foreground pass may have paused after this attempt entered the worker queue.
      if (retryDelay(context) > 0 || cancel.get() || paused()) {
        return true;
      }
      inventory = true;
      active.incrementAndGet();
      try (var live = GalleryProgress.startPreview();
          GalleryIndex index = new GalleryIndex(context);
          ReviewPreparation analysis = new ReviewPreparation(context);
          ReviewPreparation extra = new ReviewPreparation(context)) {
        try {
          PhotoRepository repository = new PhotoRepository(context, true);
          var snapshot = index.load(null, "すべて");
          var photos = snapshot.photos;
          for (var group : snapshot.bundles)
            if (group.size() > 1) for (int i : group) bursts.set(i);
          boolean waitingForModel = false;
          boolean checkModel = true;
          trace.indexRows = photos.size();
          trace.phase(PreparationTrace.Stage.INVENTORY);

          BitSet unavailable = new BitSet(photos.size());
          long checking = SystemClock.elapsedRealtime();
          audit = new PreparationInventory(context, photos.size());
          analysis.beginInventory(photos.size());
          try (var mover = new PhotoMove(context)) {
            var hashes = PreviewPlaceholders.get(context).existing(() -> cancel.get() || paused());
            var files = repository.preparedCandidates();

            for (PhotoRepository.Photo p : photos) {
              trace.sample();
              if (local(p)) {
                if (cancel.get() || paused()) {
                  return true;
                }
                trace.total++;
                int i = trace.inventoryChecked;
                if (RawFormats.accepts(p.name)) {
                  reviewable.set(i);
                  analysisTotal++;
                }
                String key = PhotoRepository.previewKey(p);
                try {
                  if (files != null && !files.contains(key)) audit.absent++;
                  else if (repository.prepared(p, key, mover)) {
                    prepared.set(trace.inventoryChecked);
                    trace.ready++;
                  }
                  if (hashes == null
                      ? PreviewPlaceholders.get(context).has(p)
                      : hashes.contains(PreviewPlaceholders.key(p))) {
                    placeholders.set(i);
                    placeholderReady++;
                  }
                  if (prepared.get(i) && reviewable.get(i) && analysis.ready(p, bursts.get(i))) {
                    analyzed.set(i);
                    analysisReady++;
                  } else if (reviewable.get(i) && bursts.get(i) && !ReviewModel.ready(context)) {
                    if (checkModel) {
                      checkModel = false;
                      if (!ReviewModel.verifyLocal(context)) ReviewModelJob.request(context);
                    }
                    if (!ReviewModel.ready(context)) {
                      waitingForModel = true;
                      reviewable.clear(i);
                    }
                  }
                } catch (IOException | SecurityException e) {
                  DiagnosticLog.exception("preparation.item", "failed", e);
                  unavailable.set(trace.inventoryChecked);
                  trace.failures.add(PreparationFailures.Stage.INVENTORY, e);
                }
                audit.observe(i, key, prepared.get(i), unavailable.get(i));
              }
              trace.inventoryChecked++;
              live.update(GalleryProgress.Stage.INVENTORY, trace.inventoryChecked, photos.size());
            }
          }
          if (trace.failures.total() == 0 && !photos.isEmpty()) {
            trace.stage(PreparationTrace.Stage.PRUNE);
            analysis.finishInventory(() -> cancel.get() || paused());
          }
          inventoryMs = (int) Math.min(Integer.MAX_VALUE, SystemClock.elapsedRealtime() - checking);
          // A partial index or disconnected card cannot establish that an original was deleted.
          baseline = trace.ready;
          placeholderBaseline = placeholderReady;
          analysisBaseline = analysisReady;
          period =
              PreparationPeriod.begin(
                  context.getSharedPreferences("preview-preparation", 0),
                  System.currentTimeMillis(),
                  trace.total,
                  analysisTotal,
                  placeholderBaseline,
                  baseline,
                  analysisBaseline);
          started = SystemClock.elapsedRealtime();
          countsKnown = true;
          trace.stage(PreparationTrace.Stage.STATUS);
          save(countsKnown, trace, JobState.Kind.RUNNING, "準備中");
          inventory = false;
          trace.phase(PreparationTrace.Stage.READINESS);
          retry = !process(photos, unavailable, trace, live, repository, analysis, extra);
          trace.stage(PreparationTrace.Stage.STATUS);
          if (!retry && !cancel.get() && !paused() && trace.failures.sourceUnavailable()) {
            retry = true;
            nextPosition = trace.failures.retryPosition();
            sourceRetryAt = System.currentTimeMillis() + PreviewResume.SOURCE_RETRY_MS;
            save(true, trace, JobState.Kind.PAUSED, "原本を開けず一時停止");
          } else if (spaceLimited) {
            retry = true;
            save(true, trace, JobState.Kind.PAUSED, "空き容量が少ないため一時停止");
          } else if (cancel.get() || paused() || retry) {
            retry = true;
            save(countsKnown, trace, JobState.Kind.PAUSED, "一時停止中");
          } else if (waitingForModel) {
            nextPosition = 0;
            live.complete(photos.size());
            save(
                true,
                trace,
                trace.failures.total() == 0 ? JobState.Kind.WAITING : JobState.Kind.PARTIAL,
                "連写の解析待ち");
            retry = ReviewModel.ready(context);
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
        if (countsKnown && trace.total > 0 && trace.failures.total() == 0) audit.persist();
      }
      trace.stage(PreparationTrace.Stage.FINISH);
      return retry;
    }
  }
}
