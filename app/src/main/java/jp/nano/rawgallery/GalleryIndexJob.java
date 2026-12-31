package jp.nano.rawgallery;

import android.app.job.*;
import android.content.*;
import android.util.Log;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.camera.CameraImportGate;

/** Maintains only the browsing index; never uploads, restores or deletes originals. */
public final class GalleryIndexJob extends JobService {
  private static final int PERIODIC = 7012;
  private static final int MOUNTED = 7014;
  private static final AtomicBoolean mountQueued = new AtomicBoolean();
  private final ConcurrentHashMap<Integer, AtomicBoolean> running = new ConcurrentHashMap<>();

  static void schedule(Context c) {
    JobScheduler scheduler = c.getSystemService(JobScheduler.class);
    if (scheduler.getPendingJob(PERIODIC) == null)
      scheduler.schedule(
          new JobInfo.Builder(PERIODIC, new ComponentName(c, GalleryIndexJob.class))
              .setPeriodic(15 * 60 * 1000L)
              .setPersisted(true)
              .build());
  }

  static void mounted(Context app) {
    if (!mountQueued.compareAndSet(false, true)) return;
    // Android can stop the process after this callback. Keep a one-shot fallback independent
    // of the periodic job, but do not wait for background job quotas to update a live process.
    try {
      var scheduler = app.getSystemService(JobScheduler.class);
      if (scheduler.getPendingJob(MOUNTED) == null
          && scheduler.schedule(
                  new JobInfo.Builder(MOUNTED, new ComponentName(app, GalleryIndexJob.class))
                      .setMinimumLatency(1000)
                      .build())
              != JobScheduler.RESULT_SUCCESS) Log.w("GalleryIndexJob", "Mount job rejected");
    } catch (RuntimeException unavailable) {
      Log.w("GalleryIndexJob", "Mount job unavailable", unavailable);
    }
    GalleryIndex.WORKER.execute(
        () -> {
          mountQueued.set(false);
          refreshMounted(app, () -> false);
        });
  }

  private static boolean refreshMounted(Context app, BooleanSupplier stopped) {
    try {
      var access = GalleryRemount.Access.read(app);
      if (!access.retain()
          && !access.images()
          && !access.videos()
          && !access.selected()
          && access.trees().isEmpty()) return false;
      return MountRefresh.needsRetry(
          GalleryRemount.state,
          stopped,
          CameraImportGate::busyForDisplayRecovery,
          (force, cancel) -> {
            boolean published = GalleryIndex.rebuild(app, force, cancel);
            if (published) {
              EarlyDisplay.changed();
              PreviewPreparationJob.schedule(app);
            }
            return published;
          });
    } catch (Exception failure) {
      Log.w("GalleryIndexJob", "Mount refresh deferred: " + failure.getClass().getSimpleName());
      return true;
    }
  }

  @Override
  public boolean onStartJob(JobParameters parameters) {
    AtomicBoolean cancel = new AtomicBoolean();
    running.put(parameters.getJobId(), cancel);
    GalleryIndex.WORKER.execute(
        () -> {
          boolean retry = false;
          try {
            if (parameters.getJobId() == MOUNTED)
              retry = refreshMounted(getApplicationContext(), cancel::get);
            else {
              GalleryIndex.rebuild(getApplicationContext(), false, cancel::get);
              if (!cancel.get()) PreviewPreparationJob.schedule(this);
            }
          } catch (Exception e) {
            retry = true;
          }
          if (running.remove(parameters.getJobId(), cancel)) jobFinished(parameters, retry);
        });
    return true;
  }

  @Override
  public boolean onStopJob(JobParameters parameters) {
    AtomicBoolean cancel = running.remove(parameters.getJobId());
    if (cancel != null) cancel.set(true);
    return true;
  }
}
