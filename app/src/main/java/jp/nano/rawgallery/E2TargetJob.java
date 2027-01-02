package jp.nano.rawgallery;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.PowerManager;
import android.text.format.Formatter;
import java.util.concurrent.Future;

/** Only a visible confirmation or manual resume can schedule this finite transfer. */
public final class E2TargetJob extends JobService {
  static final int ID = 572;
  // The system removes the running job notification itself. Use a separate ID between runs.
  private static final int SUMMARY = 573;
  private static final String TOKEN = "spaceRequest";
  private static final String CHANNEL = "space_target";
  private final DiagnosticExecutor worker = new DiagnosticExecutor("E2TargetJob", 1);
  private final Handler main = new Handler(Looper.getMainLooper());
  private volatile JobParameters current;
  private Future<?> work;
  private final java.util.function.BiFunction<E2Photos, String, E2Space.Remote> transport;

  public E2TargetJob() {
    this(E2Space::remote);
  }

  E2TargetJob(java.util.function.BiFunction<E2Photos, String, E2Space.Remote> transport) {
    this.transport = transport;
  }

  static JobInfo requestedJob(Context c, String token, long bytes) {
    var request =
        new NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build();
    var extras = new PersistableBundle();
    extras.putString(TOKEN, token);
    var job =
        new JobInfo.Builder(ID, new ComponentName(c, E2TargetJob.class))
            .setRequiredNetwork(request)
            .setRequiresCharging(true)
            .setRequiresStorageNotLow(true)
            .setEstimatedNetworkBytes(Math.max(bytes, 1), 0)
            .setExtras(extras);
    if (Build.VERSION.SDK_INT >= 34) job.setUserInitiated(true);
    return job.build();
  }

  private static NotificationManager manager(Context c) {
    var nm = c.getSystemService(NotificationManager.class);
    nm.createNotificationChannel(
        new NotificationChannel(CHANNEL, "外部ストレージの容量解放", NotificationManager.IMPORTANCE_LOW));
    return nm;
  }

  // Called off the main thread, after each scheduling or control decision.
  static synchronized void summary(Context c) {
    try {
      var nm = manager(c);
      var s = E2Target.status(c);
      if (s == null
          || s.phase() == E2Target.Phase.RUNNING
          || s.phase() == E2Target.Phase.CANCELLED) {
        nm.cancel(SUMMARY);
      } else if (nm.areNotificationsEnabled()) {
        nm.notify(SUMMARY, notice(c, s.id(), s));
      }
    } catch (Exception unavailable) {
      DiagnosticLog.exception("e2_target.notification", "unavailable", unavailable);
    }
  }

  static boolean schedule(Context c, String token, long bytes) {
    var js = c.getSystemService(JobScheduler.class);
    return js.schedule(requestedJob(c, token, bytes)) == JobScheduler.RESULT_SUCCESS;
  }

  static String token(Context c) {
    var job = c.getSystemService(JobScheduler.class).getPendingJob(ID);
    return job == null ? "" : job.getExtras().getString(TOKEN, "");
  }

  static void cancel(Context c, String id) {
    if (id.equals(token(c)) || E2TargetRun.active(id))
      c.getSystemService(JobScheduler.class).cancel(ID);
  }

  static String waiting(Context c) {
    return waiting(c, c.getSystemService(ConnectivityManager.class).getActiveNetwork());
  }

  private static String waiting(Context c, Network network) {
    if (!c.getSystemService(BatteryManager.class).isCharging()) return "充電待ち";
    if (c.getSystemService(PowerManager.class).getCurrentThermalStatus()
        >= PowerManager.THERMAL_STATUS_MODERATE) return "端末の温度が下がるまで待機中";
    var caps =
        network == null
            ? null
            : c.getSystemService(ConnectivityManager.class).getNetworkCapabilities(network);
    if (caps == null
        || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
      return "従量制ではないWi-Fiの接続待ち";
    if (PhotoReviewSource.busy(c)) return "取り込み・移動・復元の終了待ち";
    return null;
  }

  @Override
  public boolean onStartJob(JobParameters params) {
    String id = params.getExtras().getString(TOKEN, "");
    if (id.isEmpty()) return false;
    current = params;
    var network = params.getNetwork();
    manager(this).cancel(SUMMARY);
    refresh.run();
    work =
        worker.submit(
            () -> {
              boolean retry = false;
              try (var photos = new E2Photos(this, network)) {
                if (current != params) return;
                if (network == null || waiting(this, network) != null) {
                  retry = true;
                  return;
                }
                retry =
                    E2Target.execute(
                        getApplicationContext(),
                        id,
                        () -> current != params || waiting(this, network) != null,
                        transport.apply(photos, E2Settings.configuredBucket(this)));
              } catch (Exception error) {
                DiagnosticLog.exception("e2_target.job", "stopped", error);
              } finally {
                boolean more = retry;
                main.post(
                    () -> {
                      if (current == params) {
                        end();
                        jobFinished(params, more);
                        worker.execute(() -> summary(getApplicationContext()));
                      }
                    });
              }
            });
    return true;
  }

  @Override
  public void onNetworkChanged(JobParameters params) {
    if (current != null
        && current.getJobId() == params.getJobId()
        && !java.util.Objects.equals(params.getNetwork(), current.getNetwork())) {
      var old = current;
      end();
      jobFinished(old, true);
      worker.execute(() -> summary(getApplicationContext()));
    }
  }

  @Override
  public boolean onStopJob(JobParameters params) {
    if (current != null
        && current
            .getExtras()
            .getString(TOKEN, "")
            .equals(params.getExtras().getString(TOKEN, ""))) {
      end();
      worker.execute(() -> summary(getApplicationContext()));
    }
    return Build.VERSION.SDK_INT < 31 || params.getStopReason() != JobParameters.STOP_REASON_USER;
  }

  private void end() {
    current = null;
    main.removeCallbacks(refresh);
    if (work != null) work.cancel(true);
    work = null;
    if (Build.VERSION.SDK_INT < 34) getSystemService(NotificationManager.class).cancel(ID);
  }

  @Override
  public void onDestroy() {
    end();
    worker.shutdown();
    super.onDestroy();
  }

  private final Runnable refresh =
      new Runnable() {
        @Override
        public void run() {
          var params = current;
          if (params == null) return;
          String id = params.getExtras().getString(TOKEN, "");
          var notice = notice(E2TargetJob.this, id, E2TargetRun.progress(id));
          getSystemService(NotificationManager.class).cancel(SUMMARY);
          if (Build.VERSION.SDK_INT >= 34)
            setNotification(params, ID, notice, JOB_END_NOTIFICATION_POLICY_REMOVE);
          else if (getSystemService(NotificationManager.class).areNotificationsEnabled())
            getSystemService(NotificationManager.class).notify(ID, notice);
          main.postDelayed(this, 3000);
        }
      };

  private static Notification notice(Context c, String id, E2Target.Status status) {
    int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
    var open =
        PendingIntent.getActivity(
            c,
            ID,
            new Intent(c, E2TargetActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags);
    var pause =
        PendingIntent.getBroadcast(
            c,
            ID,
            new Intent(c, Control.class).setIdentifier(id).putExtra(TOKEN, id),
            PendingIntent.FLAG_IMMUTABLE);
    String title =
        status == null
            ? "容量解放の準備中"
            : "空き "
                + (status.free() < 0 ? "未確認" : Formatter.formatFileSize(c, status.free()))
                + " / 目標 "
                + Formatter.formatFileSize(c, status.target())
                + "（"
                + status.percent()
                + "%）";
    String detail =
        status == null
            ? "対象を確認中"
            : status.message() + "　解放済み " + status.done() + " / " + status.count() + "枚";
    boolean active =
        status == null
            || status.phase() == E2Target.Phase.RUNNING
            || status.phase() == E2Target.Phase.WAITING;
    if (status != null && status.remainingMillis() > 0) {
      detail += "　残り約" + (1 + (status.remainingMillis() - 1) / 60000) + "分";
    }
    if (status != null && status.day() > 0)
      detail =
          java.time.Instant.ofEpochMilli(status.day())
                  .atZone(java.time.ZoneId.systemDefault())
                  .format(
                      java.time.format.DateTimeFormatter.ofPattern("M月d日", java.util.Locale.JAPAN))
              + "分　"
              + detail;
    var builder =
        new Notification.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setOngoing(active)
            .setContentTitle(title)
            .setContentText(detail)
            .setStyle(new Notification.BigTextStyle().bigText(detail))
            .setContentIntent(open);
    if (active) {
      builder.addAction(new Notification.Action.Builder(null, "一時停止", pause).build());
      if (status != null) builder.setProgress(status.count(), status.done(), false);
      else builder.setProgress(0, 0, true);
    }
    return builder.build();
  }

  public static final class Control extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
      String id = intent.getStringExtra(TOKEN);
      if (id == null) return;
      var result = goAsync();
      var executor = new DiagnosticExecutor("E2Target.pause", 1);
      executor.execute(
          () -> {
            try {
              E2Target.pause(context.getApplicationContext(), id);
            } catch (Exception error) {
              DiagnosticLog.exception("e2_target.pause", "failed", error);
            } finally {
              result.finish();
              executor.shutdown();
            }
          });
    }
  }
}
