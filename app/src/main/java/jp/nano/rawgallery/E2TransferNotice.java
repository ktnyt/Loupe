package jp.nano.rawgallery;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

/** A visible, user-requested transfer owns this notice until Android ends the job. */
final class E2TransferNotice implements Runnable {
  private static final int ID = 2061;
  private static final String CHANNEL = "e2_requested_backup";
  private final Handler main = new Handler(Looper.getMainLooper());
  private final E2SyncJob service;
  private final JobParameters params;

  E2TransferNotice(E2SyncJob service, JobParameters params) {
    this.service = service;
    this.params = params;
    service
        .getSystemService(NotificationManager.class)
        .createNotificationChannel(
            new NotificationChannel(CHANNEL, "クラウドへの転送", NotificationManager.IMPORTANCE_LOW));
  }

  static Notification notification(Context context, JobState state, boolean publishing) {
    Intent intent =
        new Intent(context, E2SyncActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    PendingIntent open =
        PendingIntent.getActivity(
            context, ID, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    boolean counted = state != null && state.countsKnown && state.total > 0;
    var prefs = E2AutoSync.state(context);
    boolean waiting = !publishing && state != null && E2SourceVolumes.waiting(prefs);
    boolean connectedOnly =
        !prefs.getStringSet(E2SourceVolumes.DEFERRED, java.util.Set.of()).isEmpty()
            && !E2AutoSync.SyncStep.SOURCE_WAIT.name().equals(prefs.getString("syncStep", ""));
    var recheck =
        counted && !waiting && !publishing && state.kind == JobState.Kind.RUNNING
            ? E2AutoSync.rechecking(prefs, prefs.getString("destination", ""))
            : null;
    String failure = counted && state.failed > 0 ? " · 失敗 " + state.failed + "件" : "";
    String detail =
        waiting
            ? "外部ストレージの再接続待ち"
            : publishing
                ? "復元一覧に反映中"
                : !counted
                    ? "対象を確認中"
                    : "原本を " + state.ready + " / " + state.total + " 件確認" + failure;
    if (recheck != null)
      detail = "保管記録を確認中 · " + (state.ready + state.failed) + " / " + state.total + "件" + failure;
    return new Notification.Builder(context, CHANNEL)
        .setSmallIcon(android.R.drawable.stat_sys_upload)
        .setContentTitle(waiting ? "クラウド同期を保留中" : connectedOnly ? "接続中の原本だけを同期中" : "クラウドに同期中")
        .setContentText(detail)
        .setContentIntent(open)
        .setProgress(
            counted ? state.total : 0,
            !counted ? 0 : recheck != null ? state.ready + state.failed : state.ready,
            !counted || publishing)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setOnlyAlertOnce(true)
        .setOngoing(true)
        .build();
  }

  private boolean first = true;

  @Override
  public void run() {
    if (android.os.Build.VERSION.SDK_INT < 34) return;
    var state = first ? null : E2SyncJob.snapshot(service);
    boolean publishing = !first && E2AutoSync.state(service).getBoolean("publishingCatalog", false);
    service.setNotification(
        params,
        ID,
        notification(service, state, publishing),
        JobService.JOB_END_NOTIFICATION_POLICY_REMOVE);
    first = false;
    main.postDelayed(this, 4000);
  }

  void stop() {
    main.removeCallbacks(this);
  }
}
