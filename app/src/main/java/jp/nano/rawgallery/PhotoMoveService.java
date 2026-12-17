package jp.nano.rawgallery;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import jp.nano.rawgallery.OperationBreadcrumbs.Phase;
import jp.nano.rawgallery.OperationBreadcrumbs.Result;
import jp.nano.rawgallery.camera.CameraImportGate;
import jp.nano.rawgallery.camera.CameraOperationDelivery;
import jp.nano.rawgallery.camera.CameraOperationTask;

/** A confirmed move can keep running when the settings screen is closed. */
public final class PhotoMoveService extends Service {
  private static final String CHANNEL = "photo_storage_move";
  private static final int NOTIFICATION = 2040;

  private static final String UNAVAILABLE = "移動を開始できません。もう一度お試しください。";
  private static final String CANCELLED = "移動を中断しました。";

  private record MoveRequest(
      PhotoMove.Plan plan, boolean abandon, CameraOperationTask.Cancellation cancellation) {}

  private static CameraOperationTask.Cancellation stopRequested =
      new CameraOperationTask.Cancellation();
  private static WeakReference<CameraOperationDelivery> pending;
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private MoveRequest active;
  private int lastStartId;
  private boolean destroyed;

  static boolean launch(Context context, PhotoMove.Plan plan) {
    return launch(context, plan, false);
  }

  static boolean abandon(Context context) {
    return launch(context, null, true);
  }

  private static synchronized boolean launch(
      Context context, PhotoMove.Plan plan, boolean abandon) {
    if (PhotoMoveStatus.current().running()) return false;
    var admission = CameraImportGate.tryAdmit();
    if (admission == null) {
      PhotoMoveStatus.publish(new PhotoMoveStatus(false, null, UNAVAILABLE));
      return false;
    }
    var request = new MoveRequest(plan, abandon, new CameraOperationTask.Cancellation());
    Intent intent = new Intent(context, PhotoMoveService.class);
    var delivery = CameraOperationDelivery.prepare(intent, admission, request);
    if (delivery == null) return false;
    stopRequested = request.cancellation();
    pending = new WeakReference<>(delivery);
    PhotoMoveStatus.publish(new PhotoMoveStatus(true, null, "移動の準備をしています。"));
    try {
      if (delivery.start(context, intent)) return true;
    } catch (RuntimeException unavailable) {
      android.util.Log.w("PhotoMoveService", "Could not start the move service", unavailable);
    }
    if (pending != null && pending.get() == delivery) {
      pending = null;
      PhotoMoveStatus.publish(new PhotoMoveStatus(false, null, UNAVAILABLE));
    }
    return false;
  }

  static void stopMove() {
    CameraOperationTask.Cancellation cancel;
    synchronized (PhotoMoveService.class) {
      if (pending != null) {
        var delivery = pending.get();
        if (delivery == null || delivery.discardPending()) {
          pending = null;
          PhotoMoveStatus.publish(new PhotoMoveStatus(false, null, CANCELLED));
          return;
        }
      }
      cancel = stopRequested;
    }
    cancel.cancel();
  }

  private static synchronized CameraOperationDelivery.Request claimMove(
      Intent intent, ComponentName receiver) {
    var delivery = CameraOperationDelivery.claim(intent, receiver);
    if (delivery == null) return null;
    if (delivery.payload() instanceof MoveRequest request
        && request.cancellation() == stopRequested) {
      pending = null;
      return delivery;
    }
    delivery.admission().close();
    return null;
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    lastStartId = startId;
    var delivery = claimMove(intent, new ComponentName(this, PhotoMoveService.class));
    if (delivery == null) {
      if (active == null) stopIdleStart(startId);
      return START_NOT_STICKY;
    }
    var admission = delivery.admission();
    if (!(delivery.payload() instanceof MoveRequest request) || active != null) {
      admission.close();
      if (active == null) stopIdleStart(startId);
      return START_NOT_STICKY;
    }
    active = request;
    boolean handedOff = false;
    try {
      promote();
      var task =
          new CameraOperationTask(
              () -> {
                request.cancellation().clear();
                PhotoMoveStatus result;
                try (admission) {
                  result =
                      request.cancellation().requested()
                          ? new PhotoMoveStatus(false, null, CANCELLED)
                          : move(request);
                }
                finish(result);
              },
              () -> {
                request.cancellation().clear();
                admission.close();
                finish(
                    new PhotoMoveStatus(
                        false, null, request.cancellation().requested() ? CANCELLED : UNAVAILABLE));
              });
      handedOff = true;
      if (!request.cancellation().bind(task)) return START_NOT_STICKY;
      try {
        worker.execute(task);
      } catch (RejectedExecutionException unavailable) {
        task.discardBeforeStart();
      }
      return START_NOT_STICKY;
    } finally {
      if (!handedOff) {
        admission.close();
        finish(new PhotoMoveStatus(false, null, UNAVAILABLE));
      }
    }
  }

  private void promote() {
    getSystemService(NotificationManager.class)
        .createNotificationChannel(
            new NotificationChannel(CHANNEL, "写真の移動", NotificationManager.IMPORTANCE_LOW));
    startForeground(NOTIFICATION, notification(null));
  }

  private void stopIdleStart(int startId) {
    // Meet the foreground-start contract even when a stale Intent has no claimable request.
    promote();
    stopSelf(startId);
  }

  private PhotoMoveStatus move(MoveRequest request) {
    OperationBreadcrumbs.record(Phase.PHOTO_MOVE, Result.STARTED);
    var gate = CameraImportGate.lock;
    PhotoMoveStore.Batch batch = null;
    String message = "取り込みが終わってからもう一度お試しください。";
    if (CameraImportGate.tryLockAfterBackground(request.cancellation()::requested)) {
      try (PhotoMove mover = new PhotoMove(this)) {
        try {
          if (request.abandon()) {
            batch = mover.abandon();
            message =
                "移動を終了しました。"
                    + batch.done()
                    + "枚の移動が完了し、"
                    + (batch.total() - batch.done())
                    + "枚は未完了です。"
                    + skipped(batch);
          } else {
            if (request.plan() != null) mover.begin(request.plan());
            batch =
                mover.run(
                    request.cancellation()::requested,
                    batchProgress -> progress(request, batchProgress));
            message =
                "写真を"
                    + batch.done()
                    + "枚移動しました。 未処理"
                    + (batch.total() - batch.done())
                    + "枚。"
                    + skipped(batch);
          }
          OperationBreadcrumbs.record(Phase.PHOTO_MOVE, Result.SUCCEEDED);
        } catch (InterruptedIOException cancelled) {
          OperationBreadcrumbs.record(Phase.PHOTO_MOVE, Result.CANCELLED);
          batch = mover.batch();
          message = CANCELLED;
        } catch (IOException unavailable) {
          OperationBreadcrumbs.failure(Phase.PHOTO_MOVE, Result.IO);
          batch = mover.batch();
          message =
              unavailable instanceof PhotoMove.Failure
                      || unavailable instanceof PhotoStorage.Unavailable
                  ? unavailable.getMessage()
                  : "移動を続けられません。保存先と空き容量を確認してください。";
        } catch (RuntimeException error) {
          OperationBreadcrumbs.failure(Phase.PHOTO_MOVE, Result.RUNTIME);
          batch = mover.batch();
          message = "移動を続けられません。保存先と空き容量を確認してください。";
        }
      } catch (RuntimeException unavailable) {
        OperationBreadcrumbs.failure(Phase.PHOTO_MOVE, Result.RUNTIME);
        message = "移動の記録を読み取れません。もう一度お試しください。";
      } finally {
        gate.unlock();
      }
    } else {
      OperationBreadcrumbs.record(
          Phase.PHOTO_MOVE, request.cancellation().requested() ? Result.CANCELLED : Result.BUSY);
    }
    return new PhotoMoveStatus(false, batch, message);
  }

  private void finish(PhotoMoveStatus result) {
    getMainExecutor()
        .execute(
            () -> {
              active = null;
              PhotoMoveStatus.publish(result);
              GalleryIndexJob.schedule(this);
              if (!destroyed) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf(lastStartId);
              }
            });
  }

  static String skipped(PhotoMoveStore.Batch batch) {
    return batch.skipped() == 0 ? "" : " 移動対象外の項目があります。";
  }

  private void progress(MoveRequest request, PhotoMoveStore.Batch batch) {
    PhotoMoveStatus.publish(
        new PhotoMoveStatus(
            true, batch, request.cancellation().requested() ? "移動を中断しています。" : "写真を移動しています。"));
    getSystemService(NotificationManager.class).notify(NOTIFICATION, notification(batch));
  }

  private Notification notification(PhotoMoveStore.Batch batch) {
    PendingIntent settings =
        PendingIntent.getActivity(
            this,
            0,
            new Intent(this, PhotoStorageActivity.class),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    Notification.Builder builder =
        new Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle("写真を移動しています")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(settings);
    if (batch == null) return builder.setProgress(0, 0, true).build();
    return builder.setProgress(batch.total(), batch.done(), false).build();
  }

  @Override
  public void onTimeout(int startId, int foregroundServiceType) {
    if (active != null) active.cancellation().cancel();
    stopSelf(startId);
  }

  @Override
  public void onDestroy() {
    destroyed = true;
    if (active != null) active.cancellation().cancel();
    for (Runnable task : worker.shutdownNow()) ((CameraOperationTask) task).discardBeforeStart();
    super.onDestroy();
  }
}
