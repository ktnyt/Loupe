package jp.nano.rawgallery;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

/** Creates notifications and handles their Android destination for staged transfers. */
final class StagedTransferNotification {
  private static final int WAITING_NOTICE = 2046;
  private static final String CHANNEL = "staged_sd_transfer";

  private StagedTransferNotification() {}

  static Notification build(Context context, boolean foreground) {
    NotificationManager manager = context.getSystemService(NotificationManager.class);
    manager.createNotificationChannel(
        new NotificationChannel(CHANNEL, "外部ストレージへの写真転送", NotificationManager.IMPORTANCE_LOW));
    StagedTransferState current = StagedPhotoTransfer.state(context);
    Intent intent = new Intent(context, PhotoStorageActivity.class);
    PendingIntent open =
        PendingIntent.getActivity(
            context,
            WAITING_NOTICE,
            intent,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    Notification.Builder notice =
        new Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("外部ストレージへの写真転送")
            .setContentText(current.notificationMessage())
            .setContentIntent(open)
            .setOngoing(foreground)
            .setOnlyAlertOnce(true);
    if (current.showsNotificationProgress(foreground))
      notice.setProgress(current.total(), current.moved(), current.pending() == 0);
    return notice.build();
  }

  static void showWaiting(Context context) {
    NotificationManager manager = context.getSystemService(NotificationManager.class);
    if (StagedPhotoTransfer.state(context).pending() == 0) manager.cancel(WAITING_NOTICE);
    else manager.notify(WAITING_NOTICE, build(context, false));
  }

  static void clearWaiting(Context context) {
    context.getSystemService(NotificationManager.class).cancel(WAITING_NOTICE);
  }
}
