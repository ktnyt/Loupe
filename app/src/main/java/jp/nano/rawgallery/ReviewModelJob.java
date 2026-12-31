package jp.nano.rawgallery;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

/** Only detector-dependent analyses wait for the model. */
public final class ReviewModelJob extends JobService {
  private static final int JOB = 7015;
  private static volatile String status = "";
  private Thread worker;

  static String status(Context c) {
    if (ReviewModel.ready(c)) return "";
    if (!status.isEmpty()) return status;
    return c.getSharedPreferences("preview-preparation", 0).getBoolean("reviewModelPending", false)
        ? "鳥の検出モデルのダウンロード待ち"
        : "";
  }

  static synchronized void request(Context c) {
    if (ReviewModel.ready(c)) return;
    c.getSharedPreferences("preview-preparation", 0)
        .edit()
        .putBoolean("reviewModelPending", true)
        .apply();
    JobScheduler scheduler = c.getSystemService(JobScheduler.class);
    if (scheduler.getPendingJob(JOB) != null) {
      if (status.isEmpty()) status = "鳥の検出モデルのダウンロード待ち";
      return;
    }
    status = "鳥の検出モデルのダウンロード待ち";
    if (scheduler.schedule(
            new JobInfo.Builder(JOB, new ComponentName(c, ReviewModelJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setBackoffCriteria(60000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build())
        != JobScheduler.RESULT_SUCCESS) status = "鳥の検出モデルを取得できません。次の解析で再試行します";
  }

  @Override
  public boolean onStartJob(JobParameters params) {
    status = "鳥の検出モデルをダウンロード中（約4.6 MB）";
    worker =
        new Thread(
            () -> {
              Thread current = Thread.currentThread();
              boolean ok = ReviewModel.ensure(this);
              new android.os.Handler(getMainLooper())
                  .post(
                      () -> {
                        if (worker != current) return;
                        worker = null;
                        status = ok ? "" : "鳥の検出モデルの取得に失敗しました。自動で再試行します";
                        if (ok) {
                          getSharedPreferences("preview-preparation", 0)
                              .edit()
                              .remove("reviewModelPending")
                              .apply();
                          PreviewPreparationJob.schedule(this);
                        }
                        jobFinished(params, !ok);
                      });
            },
            "review-model");
    worker.start();
    return true;
  }

  @Override
  public boolean onStopJob(JobParameters params) {
    if (worker != null) worker.interrupt();
    worker = null;
    status = "鳥の検出モデルのダウンロード待ち";
    return true;
  }
}
