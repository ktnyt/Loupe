package jp.nano.rawgallery;

import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import jp.nano.rawgallery.camera.CameraImportGate;

/** Active transfer started through a foreground-eligible SD import or retry. */
public final class StagedPhotoTransferService extends Service {
  private static final int NOTICE = 2045;
  private static final long WAKE_LIMIT_MS = 180_000;
  private static final long WAKE_RENEW_MS = 60_000;
  private static volatile boolean foreground;
  private final Object wakeMonitor = new Object();
  private PowerManager.WakeLock wake;
  private volatile long renewWakeAfter = Long.MAX_VALUE;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private Runnable unobserve = () -> {};
  private volatile boolean destroyed;
  private boolean working;
  private int latestStart;

  static boolean isForeground() {
    return foreground;
  }

  @Override
  public void onCreate() {
    super.onCreate();
    wake =
        getSystemService(PowerManager.class)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, getPackageName() + ":staged-transfer");
    wake.setReferenceCounted(false);
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    latestStart = startId;
    startForeground(NOTICE, StagedTransferNotification.build(this, true));
    foreground = true;
    if (working) return START_NOT_STICKY;
    working = true;
    StagedTransferNotification.clearWaiting(this);
    unobserve =
        StagedPhotoTransfer.observe(
            this,
            () -> {
              if (!destroyed && working)
                getSystemService(NotificationManager.class)
                    .notify(NOTICE, StagedTransferNotification.build(this, true));
            });
    long pauseRevision = StagedPhotoTransfer.pauseRevision();
    worker.execute(() -> drain(pauseRevision, startId));
    return START_NOT_STICKY;
  }

  private void drain(long pauseRevision, int startId) {
    var attempt = new StagedPhotoTransfer.Attempt();
    OperationTimeline.mark(attempt.trace, OperationTimeline.Point.SERVICE_START);
    java.util.function.BooleanSupplier stopped =
        () -> {
          if (destroyed || StagedPhotoTransfer.pauseRevision() != pauseRevision) return true;
          if (SystemClock.elapsedRealtime() >= renewWakeAfter) keepAwake();
          return false;
        };
    long waitStart = SystemClock.elapsedRealtime();
    try {
      while (!stopped.getAsBoolean()) {
        StagedTransferState.Step result;
        try {
          result = attempt.step(this, stopped, this::keepAwake);
        } finally {
          releaseWake();
        }
        if (result == StagedTransferState.Step.CONTINUE) {
          waitStart = SystemClock.elapsedRealtime();
          continue;
        }
        if (result != StagedTransferState.Step.PRIORITY_WAIT
            && result != StagedTransferState.Step.HANDOFF_WAIT) return;
        if (result == StagedTransferState.Step.HANDOFF_WAIT
            || CameraImportGate.hasAcceptedTransfer()) waitStart = SystemClock.elapsedRealtime();
        else if (SystemClock.elapsedRealtime() - waitStart > 10_000) return;
        Thread.sleep(500);
      }
    } catch (InterruptedException cancelled) {
      Thread.currentThread().interrupt();
    } finally {
      attempt.finish(this);
      main.post(
          () -> {
            if (destroyed) return;
            if (startId != latestStart && !StagedPhotoTransfer.paused(this)) {
              int nextStart = latestStart;
              worker.execute(() -> drain(StagedPhotoTransfer.pauseRevision(), nextStart));
              return;
            }
            working = false;
            foreground = false;
            unobserve.run();
            stopForeground(STOP_FOREGROUND_REMOVE);
            StagedTransferNotification.showWaiting(this);
            StagedPhotoTransfer.kick(this);
            stopSelf(latestStart);
          });
    }
  }

  private void keepAwake() {
    synchronized (wakeMonitor) {
      if (destroyed) return;
      long now = SystemClock.elapsedRealtime();
      if (wake.isHeld() && now < renewWakeAfter) return;
      wake.acquire(WAKE_LIMIT_MS);
      renewWakeAfter = now + WAKE_RENEW_MS;
    }
  }

  private void releaseWake() {
    synchronized (wakeMonitor) {
      renewWakeAfter = Long.MAX_VALUE;
      if (wake.isHeld()) wake.release();
    }
  }

  @Override
  public void onTimeout(int startId, int type) {
    destroyed = true;
    releaseWake();
    StagedPhotoTransfer.kick(this);
    stopSelf(startId);
  }

  @Override
  public void onDestroy() {
    destroyed = true;
    foreground = false;
    releaseWake();
    unobserve.run();
    worker.shutdownNow();
    super.onDestroy();
  }
}
