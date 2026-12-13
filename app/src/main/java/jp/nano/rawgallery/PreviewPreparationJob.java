package jp.nano.rawgallery;

import android.app.job.*;
import android.content.*;
import android.os.Build;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import jp.nano.rawgallery.OperationBreadcrumbs.Phase;
import jp.nano.rawgallery.OperationBreadcrumbs.Result;

/** Local-only, resumable preview preparation. Originals are never changed or restored. */
public final class PreviewPreparationJob extends JobService {
  private static final int JOB = 7013;
  private static final java.util.concurrent.ExecutorService WORKER =
      new DiagnosticExecutor("PreviewPreparation.worker", 1);
  private static volatile int visible;
  private PreparationTrace attempt;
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

  static void schedule(Context c) {
    JobScheduler scheduler = c.getSystemService(JobScheduler.class);
    if (scheduler.getPendingJob(JOB) == null)
      scheduler.schedule(
          new JobInfo.Builder(JOB, new ComponentName(c, PreviewPreparationJob.class))
              .setMinimumLatency(1500)
              .setRequiresStorageNotLow(true)
              .setPersisted(true)
              .build());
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
    android.content.SharedPreferences p = c.getSharedPreferences("preview-preparation", 0);
    String state = browsing() ? "閲覧中のため一時停止" : p.getString("state", "準備を待っています");
    return p.getInt("ready", 0)
        + " / "
        + p.getInt("total", 0)
        + "枚の準備ができました\n"
        + state
        + "\n準備できなかった写真："
        + p.getInt("failed", 0)
        + "枚"
        + "\n充電中以外も、Loupeを閉じている間に進めます。写真のオリジナルは変更しません。";
  }

  static JobState snapshot(Context c) {
    return JobState.read(
        c.getSharedPreferences("preview-preparation", 0), "preparation", active.get() > 0, true);
  }

  private void save(
      boolean countsKnown, int ready, int total, int failed, JobState.Kind kind, String state) {
    JobState.write(
            getSharedPreferences("preview-preparation", 0).edit(),
            "preparation",
            kind,
            System.currentTimeMillis())
        .putBoolean("preparationCountsKnown", countsKnown)
        .putInt("ready", ready)
        .putInt("total", total)
        .putInt("failed", failed)
        .putString("state", state)
        .apply();
  }

  public boolean onStartJob(JobParameters params) {
    if (browsing()) return false; // Leaving the last Activity schedules another attempt.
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
    active.incrementAndGet();
    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
    boolean retry = false, countsKnown = false;
    trace.phase(PreparationTrace.Stage.INDEX_LOAD);
    try (GalleryIndex index = new GalleryIndex(this)) {
      try {
        PhotoRepository repository = new PhotoRepository(this, true);
        List<PhotoRepository.Photo> photos = index.load(null, "すべて").photos;
        trace.indexRows = photos.size();
        trace.phase(PreparationTrace.Stage.INVENTORY);
        Set<String> keys = new HashSet<>();
        for (PhotoRepository.Photo p : photos) {
          trace.sample();
          if (local(p)) {
            if (cancel.get() || browsing()) {
              if (!cancel.get()) jobFinished(params, true);
              return;
            }
            trace.total++;
            keys.add(PhotoRepository.previewKey(p));
            if (repository.prepared(p)) trace.ready++;
          }
          trace.inventoryChecked++;
        }
        countsKnown = true;
        trace.phase(PreparationTrace.Stage.PRUNE);
        repository.prunePrepared(
            keys,
            () -> cancel.get() || browsing(),
            trace.request == 0 ? null : trace::pruneProgress);
        trace.stage(PreparationTrace.Stage.STATUS);
        save(countsKnown, trace.ready, trace.total, 0, JobState.Kind.RUNNING, "準備中");
        trace.phase(PreparationTrace.Stage.READINESS);
        for (PhotoRepository.Photo p : photos) {
          trace.stage(PreparationTrace.Stage.READINESS);
          trace.sample();
          if (cancel.get() || browsing()) {
            retry = true;
            break;
          }
          trace.preparationVisited++;
          if (!local(p)) continue;
          boolean wasReady = repository.prepared(p);
          if (wasReady && PreviewPlaceholders.get(this).has(p)) continue;
          if (getFilesDir().getUsableSpace() < 1024L * 1024 * 1024) {
            trace.stage(PreparationTrace.Stage.STATUS);
            save(
                countsKnown,
                trace.ready,
                trace.total,
                trace.failed,
                JobState.Kind.PAUSED,
                "空き容量が少ないため一時停止");
            retry = true;
            break;
          }
          try {
            trace.stage(PreparationTrace.Stage.PREVIEW);
            if (!repository.prepare(p, () -> cancel.get() || browsing())) {
              retry = true;
              break;
            }
            trace.previewsReturned++;
            if (!wasReady) trace.ready++;
            trace.sample();
            trace.stage(PreparationTrace.Stage.PLACEHOLDER);
            if (!cancel.get() && !browsing() && !PreviewPlaceholders.get(this).has(p)) {
              android.graphics.Bitmap small = PhotoRepository.bitmap(repository.preview(p), 64);
              try {
                PreviewPlaceholders.get(this).store(p, small);
                trace.placeholdersReturned++;
              } finally {
                small.recycle();
              }
            }
          } catch (Exception e) {
            boolean paused = cancel.get() || browsing();
            DiagnosticLog.exception("preparation.item", paused ? "cancelled" : "failed", e);
            if (paused) {
              retry = true;
              break;
            }
            trace.failed++;
          }
          trace.stage(PreparationTrace.Stage.STATUS);
          save(countsKnown, trace.ready, trace.total, trace.failed, JobState.Kind.RUNNING, "準備中");
        }
        trace.stage(PreparationTrace.Stage.STATUS);
        if (browsing())
          save(
              countsKnown,
              trace.ready,
              trace.total,
              trace.failed,
              JobState.Kind.PAUSED,
              "閲覧中のため一時停止");
        else if (!retry && !cancel.get()) {
          save(
              countsKnown,
              trace.ready,
              trace.total,
              trace.failed,
              trace.failed == 0 ? JobState.Kind.COMPLETE : JobState.Kind.PARTIAL,
              trace.failed == 0 ? "準備できました" : "一部の写真を準備できませんでした");
          if (trace.failed != 0)
            OperationBreadcrumbs.record(Phase.BACKGROUND_PREPARATION, Result.PARTIAL);
        }
      } finally {
        trace.stage(PreparationTrace.Stage.INDEX_CLOSE);
      }
    } catch (Exception e) {
      boolean stopped = cancel.get();
      boolean paused = browsing();
      DiagnosticLog.exception(
          "preparation.run", stopped ? "cancelled" : paused ? "paused" : "failed", e);
      if (!stopped) {
        trace.stage(PreparationTrace.Stage.STATUS);
        save(
            countsKnown,
            trace.ready,
            trace.total,
            trace.failed,
            paused ? JobState.Kind.PAUSED : JobState.Kind.FAILED,
            paused ? "閲覧中のため一時停止" : "準備を再開できませんでした");
      }
      retry = true;
    } finally {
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
