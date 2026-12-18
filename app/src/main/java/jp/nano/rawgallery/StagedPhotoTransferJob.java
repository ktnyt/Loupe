package jp.nano.rawgallery;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Bounded retry and crash recovery when Android cannot start a foreground transfer. */
public final class StagedPhotoTransferJob extends JobService {
  private static final long BUDGET_MS = 480_000;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private Attempt current;
  private Runnable unobserve = () -> {};

  private static final class Attempt {
    final JobParameters params;
    final long deadline = SystemClock.elapsedRealtime() + BUDGET_MS;
    final long pauseRevision = StagedPhotoTransfer.pauseRevision();
    final StagedPhotoTransfer.Attempt transfer;
    volatile boolean stopped;

    Attempt(JobParameters params) {
      this.params = params;
      transfer =
          new StagedPhotoTransfer.Attempt(params.getExtras().getLong(OperationTimeline.EXTRA, 0));
      OperationTimeline.mark(transfer.trace, OperationTimeline.Point.JOB_START);
    }

    boolean cancelled() {
      return stopped
          || StagedPhotoTransferService.isForeground()
          || pauseRevision != StagedPhotoTransfer.pauseRevision()
          || SystemClock.elapsedRealtime() >= deadline;
    }
  }

  @Override
  public boolean onStartJob(JobParameters params) {
    if (current != null) current.stopped = true;
    Attempt attempt = new Attempt(params);
    current = attempt;
    unobserve.run();
    unobserve =
        StagedPhotoTransfer.observe(
            this,
            () -> {
              if (current == attempt && !StagedPhotoTransferService.isForeground())
                StagedTransferNotification.showWaiting(this);
            });
    worker.execute(() -> run(attempt));
    return true;
  }

  private void run(Attempt attempt) {
    var result = StagedTransferState.Step.CONTINUE;
    try {
      while (!attempt.cancelled() && result == StagedTransferState.Step.CONTINUE) {
        result = attempt.transfer.step(this, attempt::cancelled, () -> {});
        if (result != StagedTransferState.Step.PRIORITY_WAIT
            && !StagedPhotoTransferService.isForeground())
          StagedTransferNotification.showWaiting(this);
      }
    } finally {
      attempt.transfer.finish(this);
    }
    boolean retry =
        result != StagedTransferState.Step.EMPTY && result != StagedTransferState.Step.PAUSED;
    main.post(
        () -> {
          if (current != attempt || attempt.stopped) return;
          current = null;
          unobserve.run();
          jobFinished(attempt.params, retry);
        });
  }

  @Override
  public boolean onStopJob(JobParameters params) {
    if (current != null && current.params.getJobId() == params.getJobId()) {
      OperationTimeline.mark(current.transfer.trace, OperationTimeline.Point.JOB_STOP);
      current.stopped = true;
      current = null;
      unobserve.run();
    }
    return true;
  }

  @Override
  public void onDestroy() {
    if (current != null) current.stopped = true;
    unobserve.run();
    worker.shutdownNow();
    super.onDestroy();
  }
}
