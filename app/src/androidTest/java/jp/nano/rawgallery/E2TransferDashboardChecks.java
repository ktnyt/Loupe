package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exercises the normal e2 screen against synthetic state in an empty test profile. */
final class E2TransferDashboardChecks {
  private static void checkCatalogGate(Context context, String bucket) throws Exception {
    var fixture = context.getSharedPreferences("test_e2_dashboard_catalog", Context.MODE_PRIVATE);
    Context isolated =
        new android.content.ContextWrapper(context) {
          @Override
          public Context getApplicationContext() {
            return this;
          }

          @Override
          public SharedPreferences getSharedPreferences(String name, int mode) {
            return name.equals("e2_catalog_publication")
                ? fixture
                : super.getSharedPreferences(name, mode);
          }
        };
    try (var photos = new E2Photos(isolated)) {
      long revision = photos.settings.records.indexRevision();
      if (E2CatalogSync.needsCatalog(photos, bucket, false, null)
          || E2CatalogSync.needsCatalog(photos, bucket, true, revision)
          || !E2CatalogSync.needsCatalog(photos, bucket, true, revision - 1)
          || !E2CatalogSync.needsCatalog(photos, bucket, true, null))
        throw new AssertionError("cleanup requires a current recovery snapshot");

      // No configured credentials or live bucket. Both checks must stop before publication.
      var plan = new E2Cleanup.Plan(30, java.util.List.of());
      for (boolean cancelled : new boolean[] {true, false}) {
        Context guarded =
            cancelled
                ? new android.content.ContextWrapper(context) {
                  @Override
                  public SharedPreferences getSharedPreferences(String name, int mode) {
                    throw new AssertionError(
                        "cancellation must stop before the sync settings check");
                  }
                }
                : context;
        try {
          E2CatalogSync.finish(guarded, photos, bucket, () -> cancelled, plan, false);
          throw new AssertionError("cancelled or disabled sync must not reach cleanup");
        } catch (java.io.IOException expected) {
          if (!"同期を中断したか、保存先が変わりました".equals(expected.getMessage())) throw expected;
        }
      }
      if (!fixture.contains(bucket)) throw new AssertionError("catalog fixture was bypassed");
    } finally {
      if (!fixture.edit().clear().commit()) throw new AssertionError("clear test catalog");
    }
  }

  static String run(Instrumentation test) throws Exception {
    Context context = test.getTargetContext();
    SharedPreferences connection = context.getSharedPreferences("e2_connection", 0);
    SharedPreferences upload = E2AutoSync.state(context);
    if (!connection.getAll().isEmpty() || !upload.getAll().isEmpty())
      throw new AssertionError("Use a fresh Android test profile without a cloud configuration");
    String bucket = "loupe-test";
    connection.edit().putString("bucket", bucket).commit();
    upload.edit().putString("observationBucket", bucket).commit();
    record(upload, JobState.Kind.WAITING, false);
    var field = E2SyncJob.class.getDeclaredField("RUNNING");
    field.setAccessible(true);
    AtomicBoolean worker = (AtomicBoolean) field.get(null);
    E2SyncActivity activity = null;
    try {
      checkCatalogGate(context, bucket);
      checkPending(context, bucket);
      activity =
          (E2SyncActivity)
              test.startActivitySync(
                  new Intent(context, E2SyncActivity.class)
                      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      requireText(test, activity, "クラウド同期の状況", true);
      requireText(test, activity, "アップロード", true);
      requireText(test, activity, "ダウンロード", true);
      requireText(test, activity, "自動バックアップ · 一時停止中", false);
      var consent = E2SyncJob.class.getDeclaredField("MEDIA_CONSENT_VERSION");
      consent.setAccessible(true);
      upload
          .edit()
          .putBoolean("enabled", true)
          .putString("destination", bucket)
          .putInt("fullMediaConsent", consent.getInt(null))
          .commit();
      requireText(test, activity, "自動バックアップ · 待機中", false);
      upload.edit().putBoolean("quotaStopped", true).commit();
      requireText(test, activity, "バックグラウンド実行時間の上限", false);
      upload.edit().remove("quotaStopped").commit();
      String firstToken = E2SyncJob.requestToken(context);
      if (firstToken == null || !firstToken.equals(E2SyncJob.requestToken(context)))
        throw new AssertionError("Repeat tap revoked a pending job");
      var request = E2SyncJob.requestedJob(context, "fixture-id");
      upload.edit().putString("explicitBackupRequest", "fixture-id").commit();
      if (!E2SyncJob.currentRequest(context, request.getId(), request.getExtras()))
        throw new AssertionError("Current transfer rejected");
      upload.edit().remove("explicitBackupRequest").commit();
      if (E2SyncJob.currentRequest(context, request.getId(), request.getExtras()))
        throw new AssertionError("Revoked request was reused");
      upload.edit().putString("explicitBackupRequest", "replacement").commit();
      if (E2SyncJob.currentRequest(context, request.getId(), request.getExtras()))
        throw new AssertionError("Reconfigured request was reused");
      if (!request.isRequireStorageNotLow()
          || request.getRequiredNetwork() == null
          || !request
              .getRequiredNetwork()
              .hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
          || (android.os.Build.VERSION.SDK_INT >= 34 && !request.isUserInitiated()))
        throw new AssertionError("Explicit backup lost its network, storage or user requirements");
      if (E2SyncJob.retry(context, "different"))
        throw new AssertionError("A changed destination must never start a transfer");
      requireText(test, activity, "復元一覧 · 未実行", false);
      requireText(test, activity, "オリジナル · 未実行", false);

      worker.set(true);
      checkSourceWait(test, activity, context, bucket, upload, worker);
      record(upload, JobState.Kind.RUNNING, true);
      checkReceiptReview(test, activity, context, bucket, upload);
      var notice = E2TransferNotice.notification(context, E2SyncJob.snapshot(context), false);
      if (notice.contentIntent == null
          || notice.extras.getInt(android.app.Notification.EXTRA_PROGRESS) != 1124
          || notice.extras.getInt(android.app.Notification.EXTRA_PROGRESS_MAX) != 7021
          || notice
              .extras
              .getCharSequence(android.app.Notification.EXTRA_TEXT)
              .toString()
              .contains(bucket))
        throw new AssertionError("Transfer notification must show scoped counts only");
      try (E2TransferStatus catalog =
              E2TransferStatus.begin(E2TransferStatus.Kind.CATALOG_DOWNLOAD, bucket, -1);
          E2TransferStatus original =
              E2TransferStatus.begin(E2TransferStatus.Kind.ORIGINAL_DOWNLOAD, bucket, 2_000_000)) {
        original.bytesRead(1_000_000);
        requireText(test, activity, "自動バックアップ · アップロード中", false);
        requireText(test, activity, "確認済み 1,124 / 7,021件\n残り 5,895件 · 原本の失敗 2件", false);
        requireText(test, activity, "復元一覧 · 取得中 · ", false);
        requireText(test, activity, "復元一覧を取得中 · ", false);
        requireText(test, activity, "失敗した原本は保管を確認できていません", false);
        requireText(test, activity, "オリジナル · 取得中 · ", false);
        var rateField = E2AutoSync.class.getDeclaredField("currentRate");
        rateField.setAccessible(true);
        long now = SystemClock.elapsedRealtime();
        var recent =
            new E2AutoSync.RecentTransfers(
                bucket, new java.util.HashSet<>(), 8_000_000, 1, now - 3000);
        rateField.set(null, recent);
        try {
          requireText(test, activity, "原本の転送速度を計測中", false);
          long verified = SystemClock.elapsedRealtime();
          recent.verified(50_000, 500, verified - 1000);
          recent.verified(50_000, 500, verified);
          requireText(test, activity, "原本の転送残り 約", false);
          requireText(test, activity, "容量や転送の要否が不明な原本、失敗分を除く", false);
          capture(context, test, "e2-transfer-dashboard.png");
          upload
              .edit()
              .putString("catalogDestination", bucket)
              .putLong("catalogAt", System.currentTimeMillis())
              .putLong("catalogMs", 90000)
              .putInt("catalogRows", 135000)
              .commit();
          requireText(test, activity, "同期の残り 約", false);
          requireText(test, activity, "復元一覧の更新時間を含む", false);
          upload
              .edit()
              .putBoolean("publishingCatalog", true)
              .putLong("publicationStarted", SystemClock.elapsedRealtime() - 3_000L)
              .commit();
          requireText(test, activity, "復元一覧を保存中 · ", false);
          requireText(test, activity, "前回の保存は90秒", false);
          requireText(test, activity, "直前の目安 · 同期の残り 約", false);
          upload
              .edit()
              .putBoolean("publishingCatalog", false)
              .remove("publicationStarted")
              .remove("catalogDestination")
              .remove("catalogMs")
              .remove("catalogRows")
              .remove("catalogAt")
              .commit();
          rateField.set(
              null, new E2AutoSync.RecentTransfers(bucket, new java.util.HashSet<>(), 0, 1, now));
          requireText(test, activity, "転送量が未確定のため、残り時間は未定です", false);
          rateField.set(
              null, new E2AutoSync.RecentTransfers(bucket, new java.util.HashSet<>(), 0, 0, now));
          requireText(test, activity, "残りの原本の保管状況を確認中", false);
          long clock = SystemClock.elapsedRealtime();
          var slow =
              new E2AutoSync.RecentTransfers(
                  bucket, new java.util.HashSet<>(), 895_000_000, 0, clock - 80000);
          slow.verified(300_000_000, 4000, clock - 50000);
          slow.verified(300_000_000, 4000, clock - 20000);
          var large = fixture("film.mp4", "abcd-0123", 102, 895_000_000);
          var moving = slow.observe(large, clock - 12000);
          rateField.set(null, slow);
          requireText(test, activity, "進捗更新から", false);
          moving.startBytes(large.photo().size);
          moving.bytesRead(200_000_000);
          requireText(
              test,
              activity,
              "送信中 · "
                  + android.text.format.Formatter.formatShortFileSize(context, 200_000_000)
                  + " / ",
              false);
          requireText(test, activity, "直前の目安 · 原本の転送残り", false);
          moving.bytesRead(large.photo().size);
          requireText(test, activity, "応答待ち · ", false);
          moving.verifying();
          requireText(
              test,
              activity,
              "照合中 · "
                  + android.text.format.Formatter.formatShortFileSize(context, large.photo().size),
              false);
          slow.finished(large);
        } finally {
          rateField.set(null, null);
        }

        requireText(test, activity, "残り時間の計算に必要な転送量を確認中", false);
        original.bytesRead(2_000_000);
        requireText(test, activity, "オリジナル · 照合中 · ", false);
        original.complete(-1);
        catalog.complete(50_001);
      }
      upload.edit().putBoolean("publishingCatalog", true).commit();
      requireText(test, activity, "自動バックアップ · 復元一覧に反映中", false);
      requireText(test, activity, "残り時間は原本の転送再開後に再計算します", false);
      upload.edit().putBoolean("publishingCatalog", false).commit();
      requireText(test, activity, "残り時間の計算に必要な転送量を確認中", false);
      requireText(test, activity, "復元一覧 · 取得済み · 50,001件", false);
      requireText(test, activity, "クラウドから復元一覧を取得", false);
      requireText(test, activity, "オリジナル · 取得済み", false);
      try (E2TransferStatus original =
          E2TransferStatus.begin(E2TransferStatus.Kind.ORIGINAL_DOWNLOAD, bucket, 2_000_000)) {
        original.cancel();
      }
      requireText(test, activity, "オリジナル · 中止", false);
      E2TransferStatus.begin(E2TransferStatus.Kind.CATALOG_DOWNLOAD, bucket, -1).close();
      requireText(test, activity, "復元一覧 · 失敗", false);
      upload
          .edit()
          .putBoolean("publishingCatalog", false)
          .putString("lastCountBucket", bucket)
          .putInt("lastReady", 1124)
          .putInt("lastTotal", 7021)
          .putInt("lastFailed", 2)
          .commit();
      record(upload, JobState.Kind.RUNNING, false);
      requireText(test, activity, "自動バックアップ · 対象を確認中", false);
      requireText(test, activity, "前回の計測 · 原本 · 確認済み 1,124 / 7,021件", false);
      worker.set(false);
      upload
          .edit()
          .putString("syncStep", "CATALOG_FAILED")
          .putString("catalogDestination", bucket)
          .putLong("catalogAt", System.currentTimeMillis())
          .putString("catalogError", "IO")
          .putLong("scheduledAt", System.currentTimeMillis() + 60000)
          .commit();
      record(upload, JobState.Kind.WAITING, true);
      requireText(test, activity, "次の転送を待機中", false);
      requireText(test, activity, "次の実行は", false);
      requireText(test, activity, "原本の転送を優先", false);
      upload
          .edit()
          .remove("scheduledAt")
          .remove("catalogError")
          .remove("catalogDestination")
          .remove("catalogAt")
          .commit();
      record(upload, JobState.Kind.PARTIAL, true);
      requireText(test, activity, "復元一覧の保存に失敗", false);
      requireText(test, activity, "15分以降", false);
      upload.edit().putString("failureReason", E2Archive.LOW_SPACE_MESSAGE).commit();
      requireText(test, activity, E2Archive.LOW_SPACE_MESSAGE, false);
      requireText(test, activity, "15分以降", false);
      upload
          .edit()
          .remove("failureReason")
          .putString("catalogError", "IO")
          .putString("catalogDestination", bucket)
          .commit();
      E2CatalogSync.saved(upload, "other", 1024, 5, false);
      requireText(test, activity, "復元一覧の保存に失敗", false);
      E2CatalogSync.saved(upload, bucket, 1024, 5, false);
      requireText(test, activity, "復元一覧の最終保存", false);
      upload.edit().putBoolean("catalogWaiting", true).commit();
      requireText(test, activity, "復元一覧に未反映の原本があります", false);
      upload.edit().remove("catalogWaiting").remove("syncStep").remove("failureReason").commit();
      record(upload, JobState.Kind.PARTIAL, true);
      upload.edit().putString("syncStep", "EMPTY_SOURCE").putInt("ready", 7019).commit();
      requireText(test, activity, "残り 0件 · 原本の失敗 2件", false);
      requireText(test, activity, "0バイトの原本は保管できません", false);
      requireText(test, activity, "「今すぐ同期」で再確認します", false);
      upload.edit().remove("syncStep").commit();
      record(upload, JobState.Kind.PAUSED, false);
      requireText(test, activity, "自動バックアップ · 中断 · 再開待ち", false);
      record(upload, JobState.Kind.COMPLETE, true);
      requireText(test, activity, "自動バックアップ · 完了", false);
      requireText(test, activity, "確認済み 7,021 / 7,021件", false);
      upload.edit().putLong("scheduledAt", System.currentTimeMillis()).commit();
      requireText(test, activity, "自動バックアップ · 待機中", false);
      requireText(test, activity, "前回の計測 · 原本 · 確認済み 7,021 / 7,021件", false);
      var network =
          context.getSystemService(android.net.ConnectivityManager.class).getActiveNetwork();
      boolean unmetered = E2Archive.unmetered(context, network);
      requireText(test, activity, unmetered ? "Androidの自動実行待ちです" : "従量制でない回線への接続を待っています", false);
      if (!unmetered && hasText(test, activity, "Androidの自動実行待ちです", false))
        throw new AssertionError("Do not suggest an immediate transfer on a metered network");
      upload.edit().putLong("scheduledAt", 1).commit();
      requireText(test, activity, "自動バックアップ · 完了", false);
      upload.edit().remove("scheduledAt").commit();
      try (E2TransferStatus manual =
          E2TransferStatus.begin(E2TransferStatus.Kind.MANUAL_UPLOAD, bucket, -1)) {
        manual.publishing(true);
        requireText(test, activity, "手動保存 · オリジナル保存済み · 復元一覧に反映中", false);
        manual.fail();
      }
      requireText(test, activity, "手動保存 · オリジナル保存済み · 復元一覧の反映に失敗", false);

      checkPendingScreen(context, test, activity);
      checkSearch(test, activity, bucket);
      connection.edit().putString("bucket", "another-test-bucket").commit();
      requireText(test, activity, "IDrive e2 · another-test-bucket", false);
      requireText(test, activity, "復元一覧 · 未実行", false);
      requireText(test, activity, "オリジナル · 未実行", false);
      if (hasText(test, activity, "確認済み", false))
        throw new AssertionError("A different bucket must not display the earlier upload counts");
      test.runOnMainSync(activity::finish);
      activity = openFromProcessingDashboard(test, context);

      return "PASS e2 transfer dashboard: independent live directions, counters, bytes, checking, "
          + "publication, completion, cancellation, failure, previous counts, bucket isolation "
          + "and navigation from processing dashboard.\n";
    } finally {
      worker.set(false);
      if (activity != null) test.runOnMainSync(activity::finish);
      connection.edit().clear().commit();
      upload.edit().clear().commit();
    }
  }

  private static E2SyncActivity openFromProcessingDashboard(Instrumentation test, Context context) {
    var dashboard =
        test.startActivitySync(
            new Intent(context, DashboardActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    var monitor = test.addMonitor(E2SyncActivity.class.getName(), null, false);
    try {
      test.runOnMainSync(
          () -> {
            if (!openDashboardLink(dashboard.getWindow().getDecorView()))
              throw new AssertionError("Missing cloud dashboard link");
          });
      var destination = test.waitForMonitorWithTimeout(monitor, 5000);
      if (!(destination instanceof E2SyncActivity e2))
        throw new AssertionError("Link must open the dashboard");
      requireText(test, e2, E2Panel.DASHBOARD_TITLE, true);
      return e2;
    } finally {
      test.removeMonitor(monitor);
      test.runOnMainSync(dashboard::finish);
    }
  }

  private static boolean openDashboardLink(View view) {
    if (view instanceof android.widget.Button button
        && E2Panel.DASHBOARD_TITLE.contentEquals(button.getText())) return button.performClick();
    if (view instanceof ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++)
        if (openDashboardLink(group.getChildAt(i))) return true;
    }
    return false;
  }

  private static void checkReceiptReview(
      Instrumentation test,
      E2SyncActivity activity,
      Context context,
      String bucket,
      SharedPreferences prefs)
      throws Exception {
    var rate = E2AutoSync.class.getDeclaredField("currentRate");
    rate.setAccessible(true);
    prefs
        .edit()
        .putString("lastCountBucket", bucket)
        .putInt("lastReady", 6000)
        .putInt("lastTotal", 7000)
        .putInt("lastFailed", 0)
        .commit();
    long now = SystemClock.elapsedRealtime();
    var checking =
        new E2AutoSync.RecentTransfers(
            bucket, new java.util.HashSet<>(), 50_000_000_000L, 0, now - 45000);
    checking.checkPrevious(prefs, 0);
    rate.set(null, checking);
    try {
      E2AutoSync.publish(prefs, JobState.Kind.RUNNING, 1, 7021, 0, true);
      rate.set(null, null);
      E2AutoSync.publish(prefs, JobState.Kind.WAITING, 1, 7021, 0, true);
      requireText(test, activity, "保管記録の確認待ち", false);
      var validating =
          new E2AutoSync.RecentTransfers(bucket, new java.util.HashSet<>(), 0, -1, now);
      rate.set(null, validating);
      var interrupted = new E2AutoSync.Batch(prefs, "review", 7021);
      interrupted.ready = interrupted.reportedReady = 1;
      try {
        interrupted.validateFallback(
            prefs,
            java.util.List.of(fixture("preview.ORF", PhotoStorage.PRIMARY, 0, 512)),
            item -> {
              throw new java.io.InterruptedIOException("fixture stop");
            },
            () -> false,
            validating);
        throw new AssertionError("Fallback check was not interrupted");
      } catch (java.io.InterruptedIOException expected) {
        E2AutoSync.publishInterruption(
            prefs, E2AutoSync.SyncStep.VALIDATE, interrupted, 7021, true);
        if (!prefs.getBoolean("batchReviewing", false) || prefs.getInt("lastReady", 0) != 6000)
          throw new AssertionError("An interrupted fallback lost the previous receipt count");
        if (E2SyncJob.snapshot(context).countsKnown)
          throw new AssertionError("Unvalidated counts cannot be current");
        requireText(test, activity, "前回の計測 · 原本 · 確認済み 6,000 / 7,000件", false);
      }
      checking =
          new E2AutoSync.RecentTransfers(
              bucket, new java.util.HashSet<>(), 50_000_000_000L, 0, now - 45000);
      checking.checkPrevious(prefs, 1);
      rate.set(null, checking);
      E2AutoSync.publish(prefs, JobState.Kind.RUNNING, 1124, 7021, 2, true);
      requireText(test, activity, "自動バックアップ · 保管記録を確認中", false);
      requireText(test, activity, "前回の確認済み 6,000 / 7,000件 · 失敗 0件", false);
      requireText(test, activity, "今回の失敗 2件", false);
      requireText(test, activity, "現在の一覧を 1,126 / 7,021件確認", false);
      AlbumTagEntryChecks.main(
          test,
          () -> {
            Object panel = AlbumTagEntryChecks.field(activity, "panel");
            Object backup = AlbumTagEntryChecks.field(panel, "backup");
            var progress =
                (android.widget.ProgressBar) AlbumTagEntryChecks.field(backup, "indicator");
            if (progress.isIndeterminate()
                || progress.getProgress() != 1126 * progress.getMax() / 7021)
              throw new AssertionError("Receipt review bar must match the current list");
            return true;
          });
      if (hasText(test, activity, "切断前の全体", false)
          || hasText(test, activity, "残り 5,895件", false)
          || hasText(test, activity, "転送速度を計測中", false)
          || E2AutoSync.rechecking(prefs, "other") != null)
        throw new AssertionError("A receipt review is not an upload backlog");
      var notice = E2TransferNotice.notification(context, E2SyncJob.snapshot(context), false);
      if (!"保管記録を確認中 · 1126 / 7021件 · 失敗 2件"
              .contentEquals(notice.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
          || notice.extras.getInt(android.app.Notification.EXTRA_PROGRESS) != 1126)
        throw new AssertionError("The notification should count inspected records");
      long start = SystemClock.elapsedRealtime();
      checking.beginUpload(start);
      E2AutoSync.publish(prefs, JobState.Kind.RUNNING, 1124, 7021, 2, true);
      if (prefs.getBoolean("batchReviewing", false) || prefs.getInt("lastReady", 0) != 1124)
        throw new AssertionError("New transfers must end the retained review");
      checking.verified(20_000_000, 2000, start + 2100);
      checking.beginUpload(start + 2200);
      checking.verified(20_000_000, 2000, start + 4200);
      if (checking.estimate(start + 4200).bytesPerSecond() > 0 || checking.started != start)
        throw new AssertionError("Rechecking must not warm up the transfer clock");
      requireText(test, activity, "自動バックアップ · アップロード中", false);
      requireText(test, activity, "残り 5,895件", false);
      // A normal checkpoint also needs validation after an append. Do not publish
      // its old counts under the new total if that validation is interrupted.
      rate.set(null, validating);
      E2AutoSync.publishInterruption(prefs, E2AutoSync.SyncStep.VALIDATE, interrupted, 7250, true);
      if (E2SyncJob.snapshot(context).countsKnown || prefs.getBoolean("batchReviewing", false))
        throw new AssertionError("Unvalidated upload counts cannot be current");
      requireText(test, activity, "前回の計測 · 原本 · 確認済み 1,124 / 7,021件", false);
      record(prefs, JobState.Kind.RUNNING, true);
    } finally {
      rate.set(null, null);
      prefs
          .edit()
          .remove("lastCountBucket")
          .remove("lastReady")
          .remove("lastTotal")
          .remove("lastFailed")
          .commit();
    }
  }

  private static void checkSourceWait(
      Instrumentation test,
      E2SyncActivity activity,
      Context context,
      String bucket,
      SharedPreferences prefs,
      AtomicBoolean worker)
      throws Exception {
    var absent = java.util.Set.of("abcd-1234");
    var batch = new E2AutoSync.Batch(prefs, "test-volume", 7021);
    batch.ready = batch.reportedReady = 1124;
    batch.failed = batch.reportedFailed = 2;
    var time = new java.util.concurrent.atomic.AtomicLong();
    var probe =
        new E2SourceVolumes(
            () -> time.get() < 12_000 ? java.util.Set.of("9876-5432") : absent,
            time::get,
            ms -> {
              if (time.get() == 0) {
                requireText(test, activity, "自動バックアップ · 再接続待ち", false);
                requireText(test, activity, "再接続を確認中 · あと最大", false);
                requireText(test, activity, "残り 5,895件 · 原本の失敗 2件", false);
                if (hasText(test, activity, "転送速度を計測中", false)
                    || hasText(test, activity, "同期の残り", false))
                  throw new AssertionError("Do not present transfer ETA while waiting for storage");
                var notice =
                    E2TransferNotice.notification(context, E2SyncJob.snapshot(context), false);
                if (!"外部ストレージの再接続待ち"
                    .contentEquals(
                        notice.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)))
                  throw new AssertionError("Notification did not identify the unavailable source");
              }
              time.addAndGet(ms);
            },
            volume -> time.get() >= 18_000);
    var publication = new java.util.ArrayList<Boolean>();
    var continuation =
        E2AutoSync.waitForSource(
            context,
            prefs,
            bucket,
            () -> false,
            probe,
            absent,
            absent,
            batch,
            7021,
            publication::add);
    if (time.get() != 18_000
        || !publication.equals(java.util.List.of(true))
        || !bucket.equals(continuation.destination())
        || prefs.getInt("batchReady", 0) != 1124
        || prefs.getInt("batchFailed", 0) != 2)
      throw new AssertionError(
          "Short interruption lost progress or scheduled the wrong destination");
    worker.set(false);
    requireText(test, activity, "次の転送を待機中", false);
    if (!prefs.getStringSet(E2SourceVolumes.DEFERRED, java.util.Set.of()).isEmpty()
        || !prefs.getStringSet(E2SourceVolumes.BATCH, java.util.Set.of()).containsAll(absent)
        || hasText(test, activity, "外れたストレージ", false)
        || hasText(test, activity, "接続後に「今すぐ同期」", false))
      throw new AssertionError(
          "Do not request a second connection while waiting for the follow-up");
    worker.set(true);
    var gone =
        new E2SourceVolumes(
            () -> java.util.Set.of("9876-5432"), time::get, time::addAndGet, volume -> true);
    if (E2AutoSync.waitForSource(
                context,
                prefs,
                bucket,
                () -> false,
                gone,
                absent,
                absent,
                batch,
                7021,
                continuing -> {
                  publication.add(continuing);
                  prefs.edit().putBoolean("publishingCatalog", true).commit();
                  requireText(test, activity, "転送は保留し、確認済みの原本を復元一覧に反映します", false);
                  prefs.edit().putBoolean("publishingCatalog", false).commit();
                })
            .destination()
        != null) throw new AssertionError("Do not loop on a different card");
    if (!publication.equals(java.util.List.of(true, false)) || prefs.getInt("failed", 0) != 2)
      throw new AssertionError("Timeout must publish the catalog without another item failure");
    worker.set(false);
    requireText(test, activity, "元の外部ストレージを接続してください", false);
    // This isolated profile has a bucket name but no saved credentials. Make sure
    // the screen only suggests a retry after that destination is available.
    AlbumTagEntryChecks.main(
        test,
        () -> {
          var panel = (E2Panel) AlbumTagEntryChecks.field(activity, "panel");
          var retry = (android.widget.Button) AlbumTagEntryChecks.field(panel, "retryBackup");
          var root = activity.getWindow().getDecorView();
          String prompt = "接続後に「今すぐ同期」で再確認できます";
          if (retry.getVisibility() != View.GONE || hasText(root, prompt, false))
            throw new AssertionError("Retry offered without an active destination");
          try {
            AlbumTagEntryChecks.set(panel, "activeBucket", bucket);
            panel.refreshAuto();
            if (retry.getVisibility() != View.VISIBLE
                || !retry.isEnabled()
                || !"今すぐ同期".contentEquals(retry.getText())
                || !hasText(root, prompt, false))
              throw new AssertionError("Missing action for a connected destination");
          } finally {
            AlbumTagEntryChecks.set(panel, "activeBucket", null);
            panel.refreshAuto();
          }
          return true;
        });
    prefs.edit().remove("syncStep").commit();
    var subset =
        E2TransferNotice.notification(
            context,
            JobState.observed(JobState.Kind.RUNNING, System.currentTimeMillis(), true, 660, 660, 0),
            false);
    if (!"接続中の原本だけを同期中"
        .contentEquals(subset.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)))
      throw new AssertionError("A partial source cannot claim a full sync");
    prefs
        .edit()
        .putString("syncStep", "SOURCE_DEFERRED")
        .putInt("ready", 660)
        .putInt("total", 660)
        .putInt("failed", 0)
        .commit();
    requireText(test, activity, "接続中の原本は660件すべて確認済み", false);
    requireText(test, activity, "切断前の全体 · 確認済み 1,124 / 7,021件 · 失敗 2件", false);
    requireText(test, activity, "全体の残り件数は再接続後に確認します", false);
    var edit = prefs.edit().remove(E2SourceVolumes.DEFERRED).remove("syncStep");
    E2AutoSync.clearBatch(edit);
    edit.commit();
    worker.set(true);
  }

  private static void record(SharedPreferences upload, JobState.Kind kind, boolean known) {
    JobState.write(upload.edit(), "", kind, System.currentTimeMillis())
        .putBoolean("CountsKnown", known)
        .putInt("ready", kind == JobState.Kind.COMPLETE ? 7021 : 1124)
        .putInt("total", 7021)
        .putInt("failed", kind == JobState.Kind.COMPLETE ? 0 : 2)
        .commit();
  }

  private static void checkPending(Context context, String bucket) throws Exception {
    var raw = fixture("DCIM-1.ORF", "abcd-0123", 10, 2_000_000);
    var done = fixture("DCIM-2.NEF", "abcd-0123", 11, 3_000_000);
    var video = fixture("DCIM-3.MP4", "abcd-0123", 12, 8_000_000);
    var jpeg = fixture("DCIM-4.JPG", PhotoStorage.PRIMARY, 13, 1_000_000);
    var unknown = fixture("DCIM-5.DNG", "abcd-0123", 0, 100);
    var photos = java.util.List.of(raw, done, video, jpeg, unknown);
    var verified =
        java.util.Set.of(
            E2AutoSync.key(done, bucket, "11"),
            E2AutoSync.key(raw, bucket, "9"),
            E2AutoSync.key(jpeg, "other", "13"));
    String detail =
        E2Pending.summary(context, photos, verified, bucket, "abcd-0123", "microSD", true);
    if (!detail.contains(
            "未同期 3件 · " + android.text.format.Formatter.formatShortFileSize(context, 11_000_000))
        || !detail.contains(
            "microSDの未同期 2件 · "
                + android.text.format.Formatter.formatShortFileSize(context, 10_000_000))
        || !detail.contains(
            "うちRAW 1件 · " + android.text.format.Formatter.formatShortFileSize(context, 2_000_000))
        || !detail.contains("同期状況不明 1件"))
      throw new AssertionError("Incorrect volume, receipt or generation accounting: " + detail);
    String missing =
        E2Pending.summary(
            context, java.util.List.of(jpeg), verified, bucket, "abcd-0123", "microSD", false);
    if (!missing.contains("microSDは未接続") || missing.contains("うちRAW 0件"))
      throw new AssertionError("A missing card must not appear backed up");
    String noSize =
        E2Pending.summary(
            context,
            java.util.List.of(fixture("missing.NEF", "sd", 2, 0)),
            verified,
            bucket,
            "sd",
            "SD",
            true);
    if (!noSize.contains("容量不明 1件")) throw new AssertionError("Unknown size lost");
  }

  private static E2AutoSync.Candidate fixture(
      String name, String volume, long generation, long size) {
    var uri = android.net.Uri.parse("content://media/external/file/" + generation);
    var photo = new PhotoRepository.Photo(uri, name, "DCIM/Test/", size, 100, 0);
    return new E2AutoSync.Candidate(photo, volume, "fixture-version", generation);
  }

  private static void checkPendingScreen(
      Context context, Instrumentation test, E2SyncActivity activity) throws Exception {
    if (hasText(test, activity, "内訳だけを再集計", false))
      throw new AssertionError("Details should start collapsed");
    test.runOnMainSync(
        () ->
            AlbumTagEntryChecks.button(activity.getWindow().getDecorView(), "端末とSDカードの内訳")
                .performClick());
    requireText(test, activity, "内訳だけを再集計", false);
    requireText(test, activity, " 集計", false);
    test.runOnMainSync(
        () -> {
          var button = findUpdate(activity.getWindow().getDecorView());
          if (button == null || !button.isEnabled() || !button.performClick())
            throw new AssertionError("Pending inventory refresh is unavailable");
          if (button.isEnabled() || !hasText(activity.getWindow().getDecorView(), " 集計", false))
            throw new AssertionError("Lost previous inventory");
          button.requestRectangleOnScreen(
              new android.graphics.Rect(0, 0, button.getWidth(), button.getHeight()), true);
        });
    long deadline = SystemClock.elapsedRealtime() + 6000;
    boolean[] done = {false};
    do {
      test.runOnMainSync(
          () -> done[0] = findUpdate(activity.getWindow().getDecorView()).isEnabled());
      if (done[0]) break;
      SystemClock.sleep(100);
    } while (SystemClock.elapsedRealtime() < deadline);
    if (!done[0] || hasText(test, activity, "集計できません", false))
      throw new AssertionError("Inventory did not refresh");
    requireText(test, activity, " 集計", false);
    test.waitForIdleSync();
    capture(context, test, "e2-pending-dashboard.png");
  }

  private static void checkSearch(Instrumentation test, E2SyncActivity activity, String bucket)
      throws Exception {
    var panel = (E2Panel) AlbumTagEntryChecks.field(activity, "panel");
    var input = (android.widget.EditText) AlbumTagEntryChecks.field(panel, "searchInput");
    var count = (TextView) AlbumTagEntryChecks.field(panel, "searchCount");
    var list = (ViewGroup) AlbumTagEntryChecks.field(panel, "list");
    var rows = new E2RecoveryCatalog.Rows(bucket);
    for (int i = 1; i <= 30; i++)
      rows.add(E2CatalogChecks.row(i, "photo-" + i + ".JPG", "test").put("bucket", bucket));
    var show =
        E2Panel.class.getDeclaredMethod(
            "showSaved", String.class, E2RecoveryCatalog.SavedRows.class);
    show.setAccessible(true);
    test.runOnMainSync(
        () -> {
          try {
            show.invoke(panel, bucket, rows.sorted());
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
          if (!input.requestFocusFromTouch())
            throw new AssertionError("Cannot focus catalog search");
          input.getWindowInsetsController().show(android.view.WindowInsets.Type.ime());
        });
    long deadline = SystemClock.elapsedRealtime() + 7000;
    boolean[] showing = {false};
    do {
      test.runOnMainSync(() -> showing[0] = keyboardInset(input) > 0);
      if (showing[0]) break;
      SystemClock.sleep(100);
    } while (SystemClock.elapsedRealtime() < deadline);
    if (!showing[0]) throw new AssertionError("Expected on-screen keyboard for catalog search");
    test.runOnMainSync(
        () -> {
          input.setText("photo-");
          input.setText("photo-27.jpg");
          if (!"検索中…".contentEquals(count.getText()) || list.getChildCount() != 0)
            throw new AssertionError("Stale photos are actionable during filtering");
        });
    requireText(test, activity, "photo-27.JPG", false);
    test.waitForIdleSync();
    test.runOnMainSync(
        () -> {
          if (list.getChildCount() != 1 || !"1件".contentEquals(count.getText()))
            throw new AssertionError("Expected one match");
          var result = ((ViewGroup) list.getChildAt(0)).getChildAt(1);
          if (!"photo-27.JPGを復元".contentEquals(result.getContentDescription())
              || !result.isEnabled()
              || !fullyVisible(input)
              || !fullyVisible(result))
            throw new AssertionError("Catalog search or restore action left the viewport");
          input.setText("missing.jpg");
        });
    requireText(test, activity, "一致するファイル名はありません（0件）", false);
    test.waitForIdleSync();
    test.runOnMainSync(
        () -> {
          if (!fullyVisible(input) || !fullyVisible(count) || list.getChildCount() != 0)
            throw new AssertionError("Empty result must remain next to search");
          input.getWindowInsetsController().hide(android.view.WindowInsets.Type.ime());
        });
  }

  private static int keyboardInset(View view) {
    var insets = view.getRootWindowInsets();
    int ime = android.view.WindowInsets.Type.ime();
    return insets != null && insets.isVisible(ime) ? insets.getInsets(ime).bottom : 0;
  }

  private static boolean fullyVisible(View view) {
    android.graphics.Rect visible = new android.graphics.Rect();
    int keyboard = keyboardInset(view);
    return keyboard > 0
        && view.getGlobalVisibleRect(visible)
        && visible.bottom <= view.getRootView().getHeight() - keyboard
        && visible.height() >= view.getHeight()
        && view.getHeight() > 0;
  }

  private static View findUpdate(View view) {
    if (view instanceof android.widget.Button button && "内訳だけを再集計".contentEquals(button.getText()))
      return button;
    if (view instanceof ViewGroup group)
      for (int i = 0; i < group.getChildCount(); i++) {
        View found = findUpdate(group.getChildAt(i));
        if (found != null) return found;
      }
    return null;
  }

  private static void capture(Context context, Instrumentation test, String name) throws Exception {
    Bitmap image = test.getUiAutomation().takeScreenshot();
    if (image == null) throw new AssertionError("Android screen capture failed");
    try (FileOutputStream out = new FileOutputStream(new File(context.getCacheDir(), name))) {
      if (!image.compress(Bitmap.CompressFormat.PNG, 100, out))
        throw new AssertionError("PNG encoding failed");
    } finally {
      image.recycle();
    }
  }

  private static void requireText(
      Instrumentation test, E2SyncActivity activity, String text, boolean heading) {
    long until = SystemClock.elapsedRealtime() + 3500;
    do {
      if (hasText(test, activity, text, heading)) return;
      SystemClock.sleep(100);
    } while (SystemClock.elapsedRealtime() < until);
    throw new AssertionError("Missing visible text: " + text);
  }

  private static boolean hasText(
      Instrumentation test, E2SyncActivity activity, String text, boolean heading) {
    boolean[] result = new boolean[1];
    test.runOnMainSync(
        () -> result[0] = hasText(activity.getWindow().getDecorView(), text, heading));
    return result[0];
  }

  private static boolean hasText(View view, String text, boolean heading) {
    if (view instanceof TextView label
        && view.isShown()
        && label.getText().toString().contains(text)
        && (!heading || view.isAccessibilityHeading())) return true;
    if (view instanceof ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++)
        if (hasText(group.getChildAt(i), text, heading)) return true;
    }
    return false;
  }
}
