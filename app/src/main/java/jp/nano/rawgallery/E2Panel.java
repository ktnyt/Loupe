package jp.nano.rawgallery;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;
import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import jp.nano.rawgallery.OperationBreadcrumbs.Phase;
import jp.nano.rawgallery.OperationBreadcrumbs.Result;
import org.json.JSONObject;

final class E2Panel {
  static final String DASHBOARD_TITLE = "クラウド同期の状況";
  private static final int PICK = 701, CREATE = 702;
  private static final int PAGE_SIZE = 25;
  private static final int SEARCH_DELAY_MS = 150;
  private final E2SyncActivity activity;
  private final android.widget.ScrollView scroll;
  private final LinearLayout card, list;
  private final EditText bucket, access, secret;
  private final TextInputLayout searchBox;
  private final TextInputEditText searchInput;
  private final TextView status,
      catalogStatus,
      cleanupStatus,
      searchCount,
      transferBucket,
      uploadCounts,
      publicationStatus,
      pendingSummary;
  private final Button recount, retryBackup, details;
  private final LinearLayout inventory;
  private boolean expanded;
  private String countedBucket;
  private int countRequest;
  private boolean retrying, loadingRecords;
  private boolean countedAccess;

  private record Estimate(String bucket, int total, int ready, int failed, long at, String text) {}

  private Estimate lastEstimate;
  private final TransferRow backup, manualUpload, catalogDownload, originalDownload;
  private final Button connect,
      save,
      cancel,
      autoToggle,
      catalogLoad,
      catalogSave,
      cleanupToggle,
      retentionButton;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService worker = new DiagnosticExecutor("E2Panel.worker", 1);
  private final E2Photos photos;
  private String activeBucket, pickerBucket;
  private Uri pendingPick;
  private Export export;
  private final E2RestorePicker restorePicker;
  private volatile Thread operation;
  private volatile boolean cancelled;
  private boolean busy, connecting, catalogPending;
  private E2RecoveryCatalog.SavedRows savedRows;
  private List<JSONObject> visibleRows = Collections.emptyList();
  private int savedPage;
  private Runnable pendingSearch;
  private volatile int searchGeneration;

  E2Panel(
      E2SyncActivity activity, android.widget.ScrollView scroll, LinearLayout root, Bundle state) {
    this.activity = activity;
    this.scroll = scroll;
    photos = new E2Photos(activity);
    restorePicker = new E2RestorePicker(activity.getCacheDir(), state);
    LinearLayout dashboard = column();
    dashboard.setPadding(dp(16), dp(16), dp(16), dp(16));
    background(dashboard, 0xff19191b, 16);
    LinearLayout.LayoutParams dashboardSize = new LinearLayout.LayoutParams(-1, -2);
    dashboardSize.setMargins(dp(16), dp(12), dp(16), 0);
    root.addView(dashboard, dashboardSize);
    TextView dashboardTitle = text(DASHBOARD_TITLE, 20);
    dashboardTitle.setTypeface(null, Typeface.BOLD);
    dashboardTitle.setAccessibilityHeading(true);
    dashboard.addView(dashboardTitle);
    transferBucket = text("", 14);
    add(dashboard, transferBucket);
    addHeading(dashboard, "アップロード");
    backup = new TransferRow(dashboard, "自動バックアップ");
    uploadCounts = text("", 14);
    add(backup.container, uploadCounts);
    publicationStatus = text("", 14);
    publicationStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    add(backup.container, publicationStatus);
    retryBackup = button(dashboard, "今すぐ同期", 48, this::retryBackup);
    manualUpload = new TransferRow(dashboard, "手動保存");
    addHeading(dashboard, "ダウンロード");
    catalogDownload = new TransferRow(dashboard, "復元一覧");
    originalDownload = new TransferRow(dashboard, "オリジナル");
    inventory = column();
    details = button(dashboard, "端末とSDカードの内訳", 48, () -> showInventory(!expanded));
    add(dashboard, inventory);
    pendingSummary = text("", 14);
    pendingSummary.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    add(inventory, text("端末の保管記録から集計します。上の同期処理とは集計時点が異なります。", 14));
    add(inventory, pendingSummary);
    recount = button(inventory, "内訳だけを再集計", 48, () -> recount(true));
    showInventory(state != null && state.getBoolean("inventory-open"));
    card = column();
    card.setPadding(dp(16), dp(16), dp(16), dp(16));
    background(card, 0xff19191b, 16);
    LinearLayout.LayoutParams cardSize = new LinearLayout.LayoutParams(-1, -2);
    cardSize.setMargins(dp(16), dp(12), dp(16), dp(16));
    root.addView(card, cardSize);
    TextView title = text("IDrive e2（東京）", 18);
    title.setTypeface(null, Typeface.BOLD);
    card.addView(title);
    bucket = field("バケット", false);
    access = field("アクセスキー", true);
    secret = field("シークレットキー", true);
    connect = button(card, "接続して保存", 52, this::connect);
    status = text("", 14);
    status.setPadding(dp(12), dp(10), dp(12), dp(10));
    status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    background(status, 0xff232327, 12);
    add(card, status);
    cancel =
        button(
            card,
            "中止",
            48,
            () -> {
              cancelled = true;
              Thread thread = operation;
              if (thread != null) thread.interrupt();
            });
    save = button(card, "オリジナルを1つ選んで保存", 52, this::pick);
    TextView autoTitle = text("自動バックアップ", 16);
    autoTitle.setAccessibilityHeading(true);
    add(card, autoTitle);
    add(card, text("従量制でない回線でRAW・JPEG・動画のオリジナルを保存します。", 14));
    autoToggle = button(card, "開始", 48, this::toggleAuto);
    cleanupStatus = text("", 14);
    cleanupStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    add(card, cleanupStatus);
    retentionButton = button(card, "", 48, this::chooseRetention);
    cleanupToggle = button(card, "端末オリジナルの整理を有効にする", 48, this::toggleCleanup);
    button(
        card,
        "処理の状況で見る",
        48,
        () -> activity.startActivity(new Intent(activity, DashboardActivity.class)));
    add(card, text("保存したオリジナル", 16));
    button(card, "保存したオリジナルを更新", 48, () -> run("一覧を読み込んでいます", this::refresh));
    catalogLoad = button(card, "クラウドから復元一覧を取得", 48, () -> catalog(false));
    catalogSave = button(card, "復元一覧をクラウドに保存", 48, () -> catalog(true));
    catalogStatus = text("", 14);
    catalogStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    catalogStatus.setVisibility(View.GONE);
    add(card, catalogStatus);
    searchBox = new TextInputLayout(activity);
    searchBox.setHint("ファイル名で検索");
    searchBox.setEndIconMode(TextInputLayout.END_ICON_CLEAR_TEXT);
    searchBox.setImportantForContentCapture(
        View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
    searchBox.setVisibility(View.GONE);
    searchInput = new TextInputEditText(searchBox.getContext());
    searchInput.setSingleLine(true);
    searchInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
    searchInput.setImeOptions(
        EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
    searchInput.setSaveEnabled(false);
    searchInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
    searchBox.addView(searchInput, new LinearLayout.LayoutParams(-1, -2));
    searchInput.addTextChangedListener(
        new TextWatcher() {
          @Override
          public void beforeTextChanged(CharSequence value, int start, int count, int after) {}

          @Override
          public void onTextChanged(CharSequence value, int start, int before, int count) {}

          @Override
          public void afterTextChanged(Editable value) {
            searchSaved(value.toString());
            if (searchInput.hasFocus() && searchBox.getVisibility() == View.VISIBLE)
              revealRecoveryList();
          }
        });
    add(card, searchBox);
    searchCount = text("", 14);
    searchCount.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    searchCount.setVisibility(View.GONE);
    add(card, searchCount);
    list = column();
    add(card, list);
    setBusy(false);
    if (state != null) pickerBucket = state.getString("e2-picker-bucket");
    Object retained = activity.getLastCustomNonConfigurationInstance();
    if (retained instanceof Export) {
      export = (Export) retained;
      export.panel = this;
      setBusy(true);
      message("オリジナルを書き出しています", GalleryUi.TEXT);
      if (export.outcome != null) exportFinished(export, export.outcome);
    } else if (restorePicker.isWaiting()) {
      setBusy(true);
      message("復元先を選んでください", GalleryUi.TEXT);
    } else if (photos.settings.configured()) run("保存先を読み込んでいます", this::refresh);
    else showSaved(null, null);
    if (!(retained instanceof Export) && state != null && state.getBoolean("e2-exporting"))
      message("書き出し結果を確認できませんでした", 0xffffb4a8);
  }

  Object retainedState() {
    return export;
  }

  void saveState(Bundle state) {
    state.putBoolean("inventory-open", expanded);
    state.putString("e2-picker-bucket", pickerBucket);
    state.putBoolean("e2-exporting", export != null);
    restorePicker.saveState(state);
  }

  private void showInventory(boolean open) {
    expanded = open;
    inventory.setVisibility(open ? View.VISIBLE : View.GONE);
    details.setText(open ? "内訳を閉じる" : "端末とSDカードの内訳");
    details.setStateDescription(open ? "展開中" : "折りたたみ");
    if (open) recount(false);
  }

  void resumeInventory() {
    if (expanded && recount.isEnabled()) recount(false);
  }

  private void recount(boolean force) {
    String target = E2Settings.configuredBucket(activity);
    boolean access = E2Settings.hasMediaAccess(activity);
    if (!target.equals(countedBucket) || access != countedAccess) pendingSummary.setText("");
    countedBucket = target;
    countedAccess = access;
    int request = ++countRequest;
    recount.setEnabled(false);
    if (target.isEmpty()) return;
    if (pendingSummary.length() == 0) pendingSummary.setText("未同期の件数と容量を集計中…");
    E2Pending.request(
        activity.getApplicationContext(),
        target,
        force,
        (summary, done) ->
            main.post(
                () -> {
                  if (activity.isDestroyed() || request != countRequest) return;
                  if (!target.equals(E2Settings.configuredBucket(activity))
                      || access != E2Settings.hasMediaAccess(activity)) {
                    recount(false);
                    return;
                  }
                  updateText(pendingSummary, summary);
                  recount.setEnabled(done && access);
                }));
  }

  private void retryBackup() {
    String target = E2Settings.configuredBucket(activity);
    retrying = true;
    retryBackup.setEnabled(false);
    java.util.concurrent.CompletableFuture.supplyAsync(
            () -> E2SyncJob.retry(activity.getApplicationContext(), target))
        .whenComplete(
            (scheduled, error) ->
                main.post(
                    () -> {
                      if (activity.isDestroyed()) return;
                      retrying = false;
                      // A request may already be running or have failed before this callback.
                      // The live status carries that result without a stale success message.
                      if (!Boolean.TRUE.equals(scheduled))
                        android.widget.Toast.makeText(
                                activity,
                                "予約できません。設定と実行状況を確認してください",
                                android.widget.Toast.LENGTH_SHORT)
                            .show();
                      refreshAuto();
                    }));
  }

  void refreshAuto() {
    boolean enabled = E2SyncJob.enabled(activity);
    JobState state = E2SyncJob.snapshot(activity);
    String reason = enabled ? E2AutoSync.state(activity).getString("failureReason", "") : "";
    if (enabled && !E2SyncJob.fullMediaConsent(activity))
      reason = "写真・動画のバックアップ範囲の確認が必要です。一時停止してから再開してください";
    if (!enabled && catalogPending && reason.isEmpty())
      reason = "復元一覧の更新が必要な場合があります。「復元一覧をクラウドに保存」で更新できます";
    refreshTransfers(enabled, state, reason);
    autoToggle.setText(enabled ? "一時停止" : backupObserved() ? "再開" : "開始");
    autoToggle.setEnabled(enabled && loadingRecords || !busy && (enabled || activeBucket != null));
    connect.setEnabled(!busy && !enabled && !E2SyncJob.running());
    String retentionLabel = "端末に写真を残す期間 · " + E2Cleanup.days(activity) + "日";
    if (!retentionLabel.contentEquals(retentionButton.getText())) {
      retentionButton.setText(retentionLabel);
      retentionButton.setContentDescription(retentionLabel);
    }
    retentionButton.setEnabled(!busy);
    boolean cleaning = E2Cleanup.enabled(activity, activeBucket);
    boolean unknown = E2Cleanup.consentUnknown(activity);
    String cleanupText = unknown ? "容量整理の設定を確認できません" : cleaning ? E2Cleanup.status(activity) : "";
    if (!cleanupText.contentEquals(cleanupStatus.getText())) cleanupStatus.setText(cleanupText);
    cleanupStatus.setVisibility(cleanupText.isEmpty() ? View.GONE : View.VISIBLE);
    cleanupToggle.setText(unknown || cleaning ? "端末オリジナルの整理を停止" : "端末オリジナルの整理を有効にする");
    cleanupToggle.setEnabled(
        !busy
            && (unknown
                || (activeBucket != null && enabled && E2SyncJob.fullMediaConsent(activity))));
  }

  private void chooseRetention() {
    int[] days = {7, 30, 90};
    new GalleryUi.Sheet(activity)
        .setTitle("端末に写真を残す期間")
        .setItems(
            new String[] {"7日間", "30日間", "90日間"},
            (dialog, which) -> {
              try {
                if (E2Cleanup.setRetentionDays(activity, days[which])) {
                  message("保存期間を変更しました。容量整理は手動で有効にできます", GalleryUi.TEXT);
                }
              } catch (E2Cleanup.UnknownConsentException unknown) {
                message(unknown.getMessage(), 0xffffb4a8);
              } catch (java.io.IOException failure) {
                message("写真を残す期間を保存できませんでした", 0xffffb4a8);
              }
              refreshAuto();
            })
        .setNegativeButton("キャンセル", null)
        .show();
  }

  private void toggleCleanup() {
    String bucket = activeBucket;
    if (E2Cleanup.consentUnknown(activity) || E2Cleanup.enabled(activity, bucket)) {
      setCleanup(bucket, 0);
      return;
    }
    if (bucket == null) return;
    if (!android.os.Environment.isExternalStorageManager()) {
      new GalleryUi.Sheet(activity)
          .setTitle("写真を整理する権限")
          .setMessage("端末からオリジナルを削除するには、Androidで全ファイルへのアクセスを許可してください。")
          .setNegativeButton("キャンセル", null)
          .setPositiveButton(
              "Android設定を開く",
              (dialog, which) -> {
                Intent settings =
                    new Intent(
                        android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + activity.getPackageName()));
                try {
                  activity.startActivity(settings);
                } catch (android.content.ActivityNotFoundException ignored) {
                  message("Androidの設定から全ファイルへのアクセスを許可してください", 0xffffb4a8);
                }
              })
          .show();
      return;
    }
    int retention = E2Cleanup.days(activity);
    new GalleryUi.Sheet(activity)
        .setTitle("端末オリジナルの整理を有効にしますか？")
        .setMessage(
            bucket
                + " に復元できる状態で保管したJPEGのうち、"
                + retention
                + "日以上経ったオリジナルを端末から削除します。"
                + "小さいサムネイルは端末に残ります。")
        .setNegativeButton("キャンセル", null)
        .setPositiveButton("有効にする", (dialog, which) -> setCleanup(bucket, retention))
        .show();
  }

  private void setCleanup(String bucket, int retention) {
    try {
      E2Cleanup.setEnabled(activity, bucket, retention);
      message(retention > 0 ? "次の自動バックアップで整理対象を確認します" : "端末オリジナルの整理を停止しました", GalleryUi.TEXT);
    } catch (E2Cleanup.UnknownConsentException unknown) {
      message(unknown.getMessage(), 0xffffb4a8);
    } catch (java.io.IOException failed) {
      message("容量整理の設定を保存できません。保存先や権限を確認してください", 0xffffb4a8);
    }
    refreshAuto();
  }

  private boolean backupObserved() {
    String target = E2Settings.configuredBucket(activity);
    android.content.SharedPreferences preferences = E2AutoSync.state(activity);
    return !target.isEmpty()
        && (target.equals(preferences.getString("observationBucket", ""))
            || target.equals(preferences.getString("lastCountBucket", "")));
  }

  private void refreshTransfers(boolean enabled, JobState state, String reason) {
    String target = E2Settings.configuredBucket(activity);
    android.content.SharedPreferences preferences = E2AutoSync.state(activity);
    boolean current =
        enabled && !target.isEmpty() && target.equals(preferences.getString("destination", ""));
    details.setVisibility(target.isEmpty() ? View.GONE : View.VISIBLE);
    if (target.isEmpty() && expanded) showInventory(false);
    if (expanded
        && (!target.equals(countedBucket) || countedAccess != E2Settings.hasMediaAccess(activity)))
      recount(false);
    long scheduled = current ? preferences.getLong("scheduledAt", 0) : 0;
    boolean queuedAfterCompletion =
        state.kind == JobState.Kind.COMPLETE && scheduled > 0 && scheduled >= state.updatedAt;
    if (queuedAfterCompletion)
      state =
          JobState.observed(
              JobState.Kind.WAITING,
              state.updatedAt,
              state.countsKnown,
              state.ready,
              state.total,
              state.failed);
    boolean sameCatalog = current && target.equals(preferences.getString("catalogDestination", ""));
    boolean catalogSaved = sameCatalog && preferences.getInt("catalogRows", 0) > 0;
    boolean catalogFailure =
        current
            && (sameCatalog && preferences.contains("catalogError")
                || !catalogSaved
                    && "CATALOG_FAILED".equals(preferences.getString("syncStep", ""))
                    && (state.kind == JobState.Kind.FAILED || state.kind == JobState.Kind.PARTIAL));
    boolean catalogOnly = current && "CATALOG_FAILED".equals(preferences.getString("syncStep", ""));
    if (current && reason.isEmpty()) reason = E2Pending.reason(activity, state, !catalogOnly);
    boolean running = E2SyncJob.running();
    boolean publishing =
        current
            && state.kind == JobState.Kind.RUNNING
            && preferences.getBoolean("publishingCatalog", false);
    boolean sourceWait =
        current
            && E2SourceVolumes.waiting(preferences)
            && (state.kind == JobState.Kind.RUNNING
                || state.kind == JobState.Kind.PAUSED
                || state.kind == JobState.Kind.UNKNOWN);
    boolean deferred =
        current
            && !preferences.getStringSet(E2SourceVolumes.DEFERRED, java.util.Set.of()).isEmpty();
    boolean connectedOnly =
        deferred
            && !E2AutoSync.SyncStep.SOURCE_WAIT
                .name()
                .equals(preferences.getString("syncStep", ""));
    boolean retry =
        current
            && E2SyncJob.fullMediaConsent(activity)
            && E2Settings.hasMediaAccess(activity)
            && (target.equals(activeBucket) || photos.settings.configured());
    retryBackup.setVisibility(retry ? View.VISIBLE : View.GONE);
    updateText(
        retryBackup,
        !running
            ? "今すぐ同期"
            : sourceWait
                ? (publishing ? "復元一覧を保存中" : "再接続を確認中")
                : E2SyncJob.requestedTransfer() ? "長時間転送中" : "自動同期中");
    retryBackup.setEnabled(retry && !running && (!busy || loadingRecords) && !retrying);
    boolean scopedCounts = current && state.countsKnown;
    boolean known = scopedCounts && !queuedAfterCompletion && state.kind != JobState.Kind.UNKNOWN;
    boolean previous =
        !known
            && (scopedCounts
                || (!target.isEmpty()
                    && target.equals(preferences.getString("lastCountBucket", ""))));
    int ready = scopedCounts ? state.ready : preferences.getInt("lastReady", 0);
    int total = scopedCounts ? state.total : preferences.getInt("lastTotal", 0);
    int failed = scopedCounts ? state.failed : preferences.getInt("lastFailed", 0);
    boolean continuing = state.kind == JobState.Kind.WAITING && known && ready + failed < total;
    E2AutoSync.PreviousCounts recheck =
        current
                && known
                && !sourceWait
                && (state.kind == JobState.Kind.RUNNING
                    || continuing
                    || state.kind == JobState.Kind.PAUSED)
            ? E2AutoSync.rechecking(preferences, target)
            : null;
    boolean canEstimate =
        recheck == null
            && !sourceWait
            && current
            && running
            && (state.kind == JobState.Kind.RUNNING || continuing)
            && (known || previous)
            && ready + failed < total;
    if (!canEstimate
        || (lastEstimate != null
            && (!target.equals(lastEstimate.bucket())
                || lastEstimate.total() != total
                || ready < lastEstimate.ready()
                || failed != lastEstimate.failed()
                || SystemClock.elapsedRealtime() - lastEstimate.at()
                    > (publishing ? 180_000 : 15_000)))) lastEstimate = null;
    String backupState =
        sourceWait && !publishing
            ? "再接続待ち"
            : continuing
                ? "次の転送を待機中"
                : catalogOnly && known && ready == total && failed == 0
                    ? "原本の確認完了"
                    : publishing
                        ? "復元一覧に反映中"
                        : !current
                            ? (backupObserved() ? "一時停止中" : "未開始")
                            : switch (state.kind) {
                              case RUNNING ->
                                  !known
                                      ? "対象を確認中"
                                      : ready + failed >= total ? "同期結果を確認中" : "アップロード中";
                              case PAUSED -> "中断 · 再開待ち";
                              case COMPLETE -> "完了";
                              case PARTIAL -> "一部失敗";
                              case FAILED -> "失敗";
                              case AUTH_REQUIRED -> "設定の確認が必要";
                              default -> "待機中";
                            };
    updateText(transferBucket, target.isEmpty() ? "IDrive e2 未接続" : "IDrive e2 · " + target);
    boolean connectedDone = connectedOnly && known && ready == total && recheck == null;
    boolean showPrior = previous && current && state.kind == JobState.Kind.RUNNING;
    backup.render(
        recheck == null || publishing || state.kind == JobState.Kind.PAUSED
            ? backupState
            : continuing ? "保管記録の確認待ち" : "保管記録を確認中",
        current && state.kind == JobState.Kind.RUNNING && !known && !showPrior,
        recheck != null ? ready + failed : ready,
        !connectedDone && (known || showPrior) ? total : 0);
    String counts = "";
    if (recheck != null) {
      counts =
          (connectedOnly ? "接続中の一覧を " : "現在の一覧を ")
              + number(ready + failed)
              + " / "
              + number(total)
              + "件確認"
              + (failed > 0 ? " · 今回の失敗 " + number(failed) + "件" : "")
              + "\n前回の確認済み "
              + number(recheck.ready())
              + " / "
              + number(recheck.total())
              + "件 · 失敗 "
              + number(recheck.failed())
              + "件";
      if (state.kind == JobState.Kind.RUNNING && !publishing) counts += "\n転送が必要な原本を確かめています";
    } else if (known || previous) {
      counts =
          (previous ? "前回の計測 · " : "")
              + (connectedOnly && !previous ? "接続中の原本 · 確認済み " : "原本 · 確認済み ")
              + number(ready)
              + " / "
              + number(total)
              + "件\n残り "
              + number(Math.max(0, total - ready - failed))
              + "件 · 原本の失敗 "
              + number(failed)
              + "件";
    }
    if (connectedDone) counts = "接続中の原本は" + number(ready) + "件すべて確認済み";
    if (connectedOnly && known) {
      var before = E2SourceVolumes.beforeDisconnect(preferences);
      if (before != null) {
        counts +=
            "\n切断前の全体 · 確認済み "
                + number(before.ready())
                + " / "
                + number(before.total())
                + "件 · 失敗 "
                + number(before.failed())
                + "件";
      }
      counts += "\n全体の残り件数は再接続後に確認します";
    }
    if (sourceWait && publishing) {
      counts += "\n転送は保留し、確認済みの原本を復元一覧に反映します";
    } else if (sourceWait && running && state.kind == JobState.Kind.RUNNING) {
      long since = preferences.getLong(E2SourceVolumes.SINCE, 0);
      long remaining = E2SourceVolumes.GRACE_MS - (SystemClock.elapsedRealtime() - since);
      counts += "\n元の外部ストレージが戻ると自動で再開します";
      if (since > 0 && remaining > 0 && remaining <= E2SourceVolumes.GRACE_MS)
        counts += "\n再接続を確認中 · あと最大" + number((remaining + 999) / 1000) + "秒";
    } else if (sourceWait || (connectedOnly && known)) {
      counts += sourceWait ? "\n元の外部ストレージを接続してください" : "\n外れたストレージの原本は保留中です";
      if (!running && retry) counts += "\n接続後に「今すぐ同期」で再確認できます";
    }
    if (recheck == null
        && known
        && failed > 0
        && (state.kind == JobState.Kind.RUNNING || continuing)) counts += "\n失敗した原本は保管を確認できていません";
    E2AutoSync.Rate rate =
        current && running && !sourceWait && state.kind == JobState.Kind.RUNNING && !publishing
            ? E2AutoSync.rate(target)
            : null;
    if (canEstimate) {
      if (publishing || !known || rate == null || continuing) {
        if (lastEstimate != null) counts += "\n直前の目安 · " + lastEstimate.text();
        if (publishing) counts += "\n残り時間は原本の転送再開後に再計算します";
        else if (known && !continuing && lastEstimate == null) counts += "\n残り時間の計算に必要な転送量を確認中";
      } else if (!rate.hasKnownBytes()) {
        lastEstimate = null;
        counts += rate.partial() ? "\n転送量が未確定のため、残り時間は未定です" : "\n残りの原本の保管状況を確認中";
      } else if (rate.bytesPerSecond() <= 0) {
        lastEstimate = null;
        counts += rate.uploads().isEmpty() ? "\n原本の転送速度を計測中" : "\n次の照合後に残り時間を再計算します";
      } else if (rate.remainingSeconds() > 0) {
        long syncSeconds =
            catalogSaved && !catalogFailure
                ? rate.syncSeconds(
                    preferences.getLong("catalogAt", 0),
                    preferences.getLong("catalogMs", 0),
                    System.currentTimeMillis())
                : -1;
        String label =
            syncSeconds > 0
                ? "同期の残り " + syncEstimate(syncSeconds)
                : "原本の転送残り " + syncEstimate(rate.remainingSeconds());
        if (connectedOnly) label = "接続中の分 · " + label;
        String note = "";
        if (rate.partial() && failed > 0) note = "\n容量や転送の要否が不明な原本、失敗分を除く";
        else if (rate.partial()) note = "\n容量や転送の要否が不明な原本を除く";
        else if (failed > 0) note = "\n失敗分を除く";
        counts +=
            rate.previous()
                ? "\n直前の目安 · " + label
                : "\n" + label + " · " + transferSpeed(rate.bytesPerSecond());
        if (syncSeconds > 0) counts += "\n復元一覧の更新時間を含む";
        counts += note;
        lastEstimate =
            rate.previous()
                ? null
                : new Estimate(
                    target, total, ready, failed, SystemClock.elapsedRealtime(), label + note);
      }
    }
    if (rate != null) for (var item : rate.uploads()) counts += "\n" + progressText(item);
    if (current
        && !E2SyncJob.running()
        && state.kind != JobState.Kind.COMPLETE
        && scheduled >= state.updatedAt
        && scheduled > 0) {
      if (scheduled > System.currentTimeMillis()) {
        counts += "\n次の実行は" + android.text.format.DateFormat.format("HH:mm:ss", scheduled) + "以降";
      } else if (reason.isEmpty()
          && !preferences.getBoolean("quotaStopped", false)
          && !sourceWait
          && !connectedOnly) {
        counts += "\nAndroidの自動実行待ちです";
        if (retryBackup.isEnabled()) counts += "。急ぐ場合は「今すぐ同期」を押してください";
      }
    }
    if (current
        && !E2SyncJob.running()
        && preferences.getBoolean("quotaStopped", false)
        && state.kind != JobState.Kind.COMPLETE) {
      counts += (counts.isEmpty() ? "" : "\n") + "Androidのバックグラウンド実行時間の上限で中断しました。";
    }
    String publication = "";
    if (publishing) {
      long start = preferences.getLong("publicationStarted", 0);
      long elapsed = SystemClock.elapsedRealtime() - start;
      if (start > 0 && elapsed >= 0) {
        publication = "復元一覧を保存中 · " + number(elapsed / 1000) + "秒経過";
        long duration = preferences.getLong("catalogMs", 0);
        if (catalogSaved && !catalogFailure && duration > 0)
          publication += "\n前回の保存は" + number(Math.max(1, Math.round(duration / 1000.0))) + "秒";
      }
    } else if (catalogFailure) {
      publication = "復元一覧の保存に失敗";
      if (sameCatalog && preferences.getLong("catalogAt", 0) > 0)
        publication +=
            "（"
                + android.text.format.DateFormat.format(
                    "HH:mm", preferences.getLong("catalogAt", 0))
                + "）";
      publication += "\n端末の原本は残しています。";
      if (state.kind == JobState.Kind.RUNNING || continuing)
        publication += "原本の転送を優先します。一覧は失敗から15分以降の区切りか、転送完了時に再試行します。";
      else if (E2Settings.hasMediaAccess(activity) && E2SyncJob.fullMediaConsent(activity))
        publication += "失敗から15分以降、非従量制回線と空き容量の条件が整えば再試行します。";
    } else if (sameCatalog
        && !publishing
        && preferences.contains("catalogRows")
        && preferences.getInt("catalogRows", 0) > 0)
      publication =
          "復元一覧の最終保存 "
              + android.text.format.DateFormat.format(
                  "M/d HH:mm", preferences.getLong("catalogAt", 0));
    if (current
        && !publishing
        && !catalogFailure
        && preferences.getBoolean("catalogWaiting", false))
      publication = "復元一覧に未反映の原本があります" + (publication.isEmpty() ? "" : "\n" + publication);
    updateText(publicationStatus, publication);
    publicationStatus.setTextColor(catalogFailure && !publishing ? 0xffffb4a8 : GalleryUi.TEXT);
    publicationStatus.setVisibility(publication.isEmpty() ? View.GONE : View.VISIBLE);
    if (!reason.isEmpty()) counts = counts.isEmpty() ? reason : counts + "\n" + reason;
    updateText(uploadCounts, counts);
    uploadCounts.setVisibility(counts.isEmpty() ? View.GONE : View.VISIBLE);

    showTransfer(manualUpload, E2TransferStatus.Kind.MANUAL_UPLOAD, target, "保存中", "保存済み");
    showTransfer(catalogDownload, E2TransferStatus.Kind.CATALOG_DOWNLOAD, target, "取得中", "取得済み");
    showTransfer(originalDownload, E2TransferStatus.Kind.ORIGINAL_DOWNLOAD, target, "取得中", "取得済み");
  }

  private void showTransfer(
      TransferRow row,
      E2TransferStatus.Kind kind,
      String target,
      String running,
      String completed) {
    E2TransferStatus.Snapshot item = E2TransferStatus.snapshot(kind, target);
    if (kind == E2TransferStatus.Kind.CATALOG_DOWNLOAD) {
      updateText(
          catalogLoad,
          item != null && item.state() == E2TransferStatus.State.RUNNING
              ? "復元一覧を取得中 · " + number(item.elapsedSeconds()) + "秒経過"
              : "クラウドから復元一覧を取得");
    }
    if (item == null) {
      row.render("未実行", false, 0, 0);
      return;
    }
    long total = item.totalBytes();
    long bytes = item.bytes();
    boolean active = item.state() == E2TransferStatus.State.RUNNING;
    boolean verifying = active && total > 0 && bytes == total;
    String label =
        switch (item.state()) {
          case RUNNING -> item.publishing() ? "復元一覧に反映中" : verifying ? "照合中" : running;
          case COMPLETE ->
              item.count() == 0
                  ? "クラウドに一覧なし"
                  : item.count() > 0 ? completed + " · " + number(item.count()) + "件" : completed;
          case FAILED -> item.publishing() ? "復元一覧の反映に失敗" : "失敗";
          case CANCELLED -> "中止";
        };
    if (item.originalSaved() && item.state() != E2TransferStatus.State.COMPLETE)
      label = "オリジナル保存済み · " + label;
    if (active && kind == E2TransferStatus.Kind.CATALOG_DOWNLOAD)
      label += " · " + number(item.elapsedSeconds()) + "秒経過";
    if (active && total > 0) {
      label +=
          " · "
              + android.text.format.Formatter.formatShortFileSize(activity, bytes)
              + " / "
              + android.text.format.Formatter.formatShortFileSize(activity, total);
    }
    if (active && !verifying && !item.publishing() && total > bytes && item.bytesPerSecond() > 0)
      label +=
          "\n"
              + transferSpeed(item.bytesPerSecond())
              + " · 転送残り "
              + estimate((long) Math.ceil((total - bytes) / item.bytesPerSecond()));
    row.render(label, active && (total <= 0 || verifying), bytes, active && !verifying ? total : 0);
  }

  private String progressText(E2UploadProgress.Snapshot item) {
    String size = android.text.format.Formatter.formatShortFileSize(activity, item.total());
    String amount =
        android.text.format.Formatter.formatShortFileSize(activity, item.bytes()) + " / " + size;
    String stage =
        switch (item.stage()) {
          case FINGERPRINT -> "内容を確認中 · " + amount;
          case LOOKUP -> "保管記録を確認中 · " + size;
          case READING -> "読み出し中 · " + amount;
          case PREPARING -> "送信準備中 · " + size;
          case SENDING -> "送信中 · " + amount;
          case WAITING -> "応答待ち · " + size;
          case VERIFYING -> "照合中 · " + size;
          case CHECKING_BYTES -> "読み戻し中 · " + amount;
        };
    return item.idleSeconds() < 10 ? stage : stage + "（進捗更新から" + number(item.idleSeconds()) + "秒）";
  }

  private String transferSpeed(double bytesPerSecond) {
    return android.text.format.Formatter.formatShortFileSize(activity, (long) bytesPerSecond)
        + "/s";
  }

  private String syncEstimate(long seconds) {
    // Long transfers are approximate; avoid suggesting minute-level accuracy.
    return estimate(seconds < 3600 ? seconds : ((seconds - 1) / 300 + 1) * 300);
  }

  private String estimate(long seconds) {
    if (seconds < 60) return "1分未満";
    long minutes = (seconds + 59) / 60;
    if (minutes < 60) return "約" + minutes + "分";
    long remainder = minutes % 60;
    return "約" + minutes / 60 + "時間" + (remainder == 0 ? "" : remainder + "分");
  }

  private String number(long value) {
    return java.text.NumberFormat.getIntegerInstance(
            activity.getResources().getConfiguration().getLocales().get(0))
        .format(value);
  }

  private void addHeading(LinearLayout parent, String label) {
    TextView heading = text(label, 16);
    heading.setTypeface(null, Typeface.BOLD);
    heading.setAccessibilityHeading(true);
    add(parent, heading);
  }

  private final class TransferRow {
    final LinearLayout container;
    final String name;
    final TextView label;
    final com.google.android.material.progressindicator.LinearProgressIndicator indicator;

    TransferRow(LinearLayout parent, String name) {
      this.name = name;
      container = column();
      add(parent, container);
      label = text("", 14);
      container.addView(label);
      indicator =
          new com.google.android.material.progressindicator.LinearProgressIndicator(activity);
      indicator.setMax(1000);
      indicator.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
      indicator.setVisibility(View.GONE);
      add(container, indicator);
    }

    void render(String state, boolean indeterminate, long progress, long total) {
      updateText(label, name + " · " + state);
      boolean visible = indeterminate || total > 0;
      if (indicator.isIndeterminate() != indeterminate) {
        indicator.setVisibility(View.GONE);
        indicator.setIndeterminate(indeterminate);
      }
      if (!indeterminate && total > 0) indicator.setProgress((int) (1000.0 * progress / total));
      indicator.setVisibility(visible ? View.VISIBLE : View.GONE);
    }
  }

  private static void updateText(TextView view, String value) {
    if (!value.contentEquals(view.getText())) view.setText(value);
  }

  private void toggleAuto() {
    if (E2SyncJob.enabled(activity)) {
      pauseAuto(activity);
    } else if (activeBucket != null) {
      if (!E2Settings.hasMediaAccess(activity)) {
        new GalleryUi.Sheet(activity)
            .setTitle("写真と動画の読み取りを許可してください")
            .setMessage("自動バックアップには、端末のすべての写真・動画とオリジナルの読み取り許可が必要です。")
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("許可", (dialog, which) -> activity.requestPhotoAccess())
            .show();
        return;
      }
      new GalleryUi.Sheet(activity)
          .setTitle("自動バックアップを開始しますか？")
          .setMessage(
              "今あるRAW・JPEG・動画と今後追加するオリジナルをIDrive e2（東京）に保存し、読み戻して照合します。一時領域にオリジナルのサイズに応じた空き容量が必要です。"
                  + "\n保存済みのオリジナルもクラウドの復元一覧に反映します。\n保存先バケット "
                  + activeBucket)
          .setNegativeButton("キャンセル", null)
          .setPositiveButton("開始", (dialog, which) -> setAuto(activity, true))
          .show();
    }
  }

  private void pauseAuto(Context context) {
    boolean cleaning = E2Cleanup.enabled(context, activeBucket);
    if (setAuto(context, false) && cleaning)
      message("端末オリジナルの整理も停止しました。再開後に設定できます", GalleryUi.TEXT);
  }

  private boolean setAuto(Context context, boolean enabled) {
    try {
      E2SyncJob.setEnabled(context, enabled, enabled ? activeBucket : null);
      return true;
    } catch (E2Cleanup.UnknownConsentException unknown) {
      message(unknown.getMessage(), 0xffffb4a8);
      return false;
    } catch (RuntimeException failed) {
      message(
          enabled ? "自動バックアップを開始できません。保存先や端末の自動削除の設定を確認してください。" : "自動バックアップを停止できませんでした",
          0xffffb4a8);
      return false;
    } finally {
      refreshAuto();
    }
  }

  private void connect() {
    String name = bucket.getText().toString().trim();
    String id = access.getText().toString().trim();
    String key = secret.getText().toString().trim();
    if (name.isEmpty()) bucket.setError("入力してください");
    if (id.isEmpty()) access.setError("入力してください");
    if (key.isEmpty()) secret.setError("入力してください");
    if (name.isEmpty() || id.isEmpty() || key.isEmpty()) return;
    connecting = true;
    run(
        "接続を確認しています",
        () -> {
          OperationBreadcrumbs.record(Phase.CLOUD_CONNECTION, Result.STARTED);
          try {
            photos.settings.connect(name, id, key);
          } catch (Exception failure) {
            if (cancelled) OperationBreadcrumbs.record(Phase.CLOUD_CONNECTION, Result.CANCELLED);
            else OperationBreadcrumbs.failure(Phase.CLOUD_CONNECTION, Result.FAILED);
            throw failure;
          }
          OperationBreadcrumbs.record(Phase.CLOUD_CONNECTION, Result.SUCCEEDED);
          post(
              () -> {
                access.setText("");
                secret.setText("");
                connect.setText("接続して保存");
                message("接続しました", 0xff9fe0b5);
              });
          refresh();
        });
  }

  private void pick() {
    Intent intent =
        new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_LOCAL_ONLY, true);
    pickerBucket = activeBucket;
    activity.startActivityForResult(intent, PICK);
  }

  void result(int request, int result, Intent intent) {
    Uri uri = intent == null ? null : intent.getData();
    if (request == PICK) {
      if (result == Activity.RESULT_OK && uri != null && "content".equals(uri.getScheme())) {
        pendingPick = uri;
        consumePick();
      } else pickerBucket = null;
    } else if (request == CREATE) {
      if (!restorePicker.isWaiting()) {
        if (result == Activity.RESULT_OK) showRestorePickerUnavailable();
      } else if (result != Activity.RESULT_OK || uri == null) {
        restorePicker.cancel();
        message("復元先の選択を中止しました", GalleryUi.TEXT);
        reloadAfterExport();
      } else runExport(restorePicker.take(), uri);
    }
  }

  private void showRestorePickerUnavailable() {
    OperationBreadcrumbs.failure(Phase.CLOUD_RESTORE, Result.UNAVAILABLE);
    message("復元を再開できませんでした。オリジナルをもう一度選んでください", 0xffffb4a8);
  }

  private void consumePick() {
    if (busy || pendingPick == null) return;
    Uri uri = pendingPick;
    String target = pickerBucket;
    pendingPick = null;
    pickerBucket = null;
    if (target == null) {
      message("保存先を確認して写真を選び直してください", 0xffffb4a8);
      return;
    }
    run(
        "写真を確認しています",
        () -> {
          String name = photos.name(uri);
          post(
              () ->
                  new GalleryUi.Sheet(activity)
                      .setTitle("オリジナルを保存しますか？")
                      .setMessage(
                          name + "\nIDrive e2（東京） · " + target + "\n保存済みのオリジナルもクラウドの復元一覧に反映します。")
                      .setNegativeButton("キャンセル", null)
                      .setPositiveButton(
                          "保存",
                          (dialog, which) -> {
                            long started = SystemClock.elapsedRealtime();
                            runTransfer(
                                "オリジナルを保存しています",
                                E2TransferStatus.Kind.MANUAL_UPLOAD,
                                target,
                                -1,
                                transfer -> {
                                  long put = photos.save(uri, name, target, transfer);
                                  transfer.publishing(true);
                                  boolean catalogSaved;
                                  try {
                                    photos.publishCatalog(target);
                                    catalogSaved = true;
                                  } catch (Exception publicationFailed) {
                                    catalogSaved = false;
                                  }
                                  if (!cancelled) {
                                    if (catalogSaved) transfer.complete(-1);
                                    else transfer.fail();
                                  }
                                  refresh();
                                  boolean recovered = catalogSaved;
                                  post(
                                      () -> {
                                        message(
                                            recovered
                                                ? "オリジナルと復元一覧を保存しました"
                                                : "オリジナルは保存しました。復元一覧を保存できませんでした。「復元一覧をクラウドに保存」で再試行してください",
                                            recovered ? 0xff9fe0b5 : 0xffffb4a8);
                                        timing(
                                            "save "
                                                + (name.toLowerCase(java.util.Locale.ROOT)
                                                        .endsWith(".orf")
                                                    ? "orf"
                                                    : "other"),
                                            started,
                                            " put_ms=" + put);
                                      });
                                });
                          })
                      .show());
        });
  }

  private void reloadAfterExport() {
    setBusy(false);
    if (activeBucket == null && photos.settings.configured()) run("保存先を読み込んでいます", this::refresh);
  }

  private static final class Export {
    E2Panel panel;
    Boolean outcome;
    final long started = SystemClock.elapsedRealtime();
    long bytes;

    Export(E2Panel panel) {
      this.panel = panel;
    }

    void copy(E2Photos photos, E2Photos.PreparedRestore file, Uri destination) {
      OperationBreadcrumbs.record(Phase.CLOUD_RESTORE, Result.STARTED);
      boolean ok = false;
      try {
        bytes = file.size();
        E2TransferStatus.beginLocalRestore();
        try {
          photos.export(file, destination);
        } finally {
          E2TransferStatus.endLocalRestore();
        }
        ok = true;
      } catch (Exception failure) {
        try {
          OperationBreadcrumbs.failure(Phase.CLOUD_RESTORE, Result.FAILED);
          DiagnosticLog.exception("e2.restore.export", "failed", failure);
        } catch (RuntimeException | Error ignored) {
          // Recorder failure cannot prevent the panel from reporting the failed export.
        }
      } finally {
        E2Photos.discard(file.file());
      }
      boolean success = ok;
      if (success) OperationBreadcrumbs.record(Phase.CLOUD_RESTORE, Result.SUCCEEDED);
      new Handler(Looper.getMainLooper())
          .post(
              () -> {
                outcome = success;
                if (panel != null) panel.exportFinished(this, success);
              });
    }
  }

  private void runExport(E2Photos.PreparedRestore file, Uri uri) {
    Export current = new Export(this);
    export = current;
    setBusy(true);
    message("オリジナルを書き出しています", GalleryUi.TEXT);
    E2Photos transfer = photos;
    worker.execute(() -> current.copy(transfer, file, uri));
  }

  private void exportFinished(Export current, boolean success) {
    if (export != current) return;
    current.panel = null;
    export = null;
    setBusy(false);
    if (activeBucket == null && photos.settings.configured()) {
      run(
          "保存先を読み込んでいます",
          () -> {
            refresh();
            post(() -> showExportResult(current, success));
          });
    } else showExportResult(current, success);
  }

  private void showExportResult(Export current, boolean success) {
    message(success ? "オリジナルを復元しました" : "復元先にオリジナルを書き出せませんでした", success ? 0xff9fe0b5 : 0xffffb4a8);
    if (success) timing("restore_export", current.started, " bytes=" + current.bytes);
  }

  private void restore(JSONObject record) {
    long started = SystemClock.elapsedRealtime();
    runTransfer(
        "オリジナルを取得しています",
        E2TransferStatus.Kind.ORIGINAL_DOWNLOAD,
        record.optString("bucket"),
        record.optLong("size", -1),
        transfer -> {
          long size = record.getLong("size");
          String sha = record.getString("sha");
          File file = photos.downloadRecord(record, transfer);
          E2Photos.PreparedRestore prepared;
          try {
            prepared = new E2Photos.PreparedRestore(file, size, sha);
            E2Photos.holdForPicker(file);
            if (!cancelled) transfer.complete(-1);
          } catch (java.io.IOException | IllegalArgumentException failure) {
            E2Photos.discard(file);
            throw failure;
          }
          activity.runOnUiThread(
              () -> {
                if (activity.isDestroyed() || cancelled) {
                  E2Photos.discard(file);
                  return;
                }
                if (!restorePicker.open(
                    prepared,
                    record.optString("mime"),
                    record.optString("name"),
                    intent -> activity.startActivityForResult(intent, CREATE))) {
                  showRestorePickerUnavailable();
                  return;
                }
                timing("restore_fetch", started, " bytes=" + file.length());
              });
        });
  }

  private void catalog(boolean save) {
    String bucket = activeBucket;
    if (bucket == null) return;
    if (save) {
      new GalleryUi.Sheet(activity)
          .setTitle("復元一覧を保存しますか？")
          .setMessage(bucket + " に保存します。機種変更後にこの一覧からオリジナルを選べます。")
          .setNegativeButton("キャンセル", null)
          .setPositiveButton("保存", (dialog, which) -> transferCatalog(bucket, true))
          .show();
    } else transferCatalog(bucket, false);
  }

  private void transferCatalog(String bucket, boolean save) {
    String progress = save ? "復元一覧を保存しています" : "復元一覧を取得しています";
    showCatalogStatus(progress);
    runTransfer(
        progress,
        save ? E2TransferStatus.Kind.MANUAL_UPLOAD : E2TransferStatus.Kind.CATALOG_DOWNLOAD,
        bucket,
        -1,
        transfer -> {
          try {
            if (save) transfer.publishing(false);
            E2RecoveryCatalog.Snapshot result =
                save ? photos.publishCatalog(bucket) : photos.loadCatalog(bucket);
            if (!cancelled)
              transfer.complete(save ? -1 : result == null ? 0 : result.records().size());
            int rows = result == null ? 0 : result.records().size();
            long created = result == null ? 0 : result.created();
            boolean previous = result != null && result.previous();
            // Reuse the validated download instead of decoding every SQLite row again.
            if (result != null) refresh(save ? null : result);
            post(
                () -> {
                  String outcome = "クラウドに復元一覧がありません";
                  if (rows > 0) {
                    String time =
                        java.text.DateFormat.getDateTimeInstance()
                            .format(new java.util.Date(created));
                    outcome =
                        (save ? "復元一覧を保存しました" : previous ? "前の復元一覧を読み込みました" : "復元一覧を読み込みました")
                            + "\n"
                            + rows
                            + "件 · "
                            + time;
                  }
                  showCatalogStatus(outcome);
                  message(outcome, GalleryUi.TEXT);
                  if (!save && rows > 0) revealRecoveryList();
                });
          } catch (Exception failure) {
            post(() -> showCatalogStatus(save ? "復元一覧を保存できませんでした" : "復元一覧を取得できませんでした"));
            throw failure;
          }
        });
  }

  private void showCatalogStatus(String label) {
    catalogStatus.setText(label);
    catalogStatus.setVisibility(View.VISIBLE);
  }

  private void revealRecoveryList() {
    View first = searchBox.getVisibility() == View.VISIBLE ? searchBox : list.getChildAt(0);
    if (first == null) return;
    Runnable reveal =
        () -> {
          if (!first.isAttachedToWindow() || first.getVisibility() != View.VISIBLE) return;
          android.graphics.Rect bounds = new android.graphics.Rect();
          first.getDrawingRect(bounds);
          scroll.offsetDescendantRectToMyCoords(first, bounds);
          scroll.scrollTo(0, Math.max(0, bounds.top - dp(64)));
        };
    if (first.isLaidOut() && !first.isLayoutRequested()) {
      first.post(reveal);
      return;
    }
    first.addOnLayoutChangeListener(
        new View.OnLayoutChangeListener() {
          @Override
          public void onLayoutChange(
              View row,
              int left,
              int top,
              int right,
              int bottom,
              int oldLeft,
              int oldTop,
              int oldRight,
              int oldBottom) {
            row.removeOnLayoutChangeListener(this);
            row.post(reveal);
          }
        });
  }

  private void timing(String phase, long start, String detail) {
    if ((activity.getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)
        != 0)
      android.util.Log.i(
          "LoupeE2Timing", phase + " ms=" + (SystemClock.elapsedRealtime() - start) + detail);
  }

  private void refresh() throws Exception {
    refresh(null);
  }

  private void refresh(E2RecoveryCatalog.Snapshot loaded) throws Exception {
    String name = photos.settings.configuration().getString("bucket");
    E2RecoveryCatalog.SavedRows rows = photos.saved(name, loaded);
    boolean pending = photos.catalogPending(name);
    post(
        () -> {
          if (!name.equals(activeBucket)) bucket.setText(name);
          catalogPending = pending;
          showSaved(name, rows);
          if (status.getText().toString().equals("保存先を読み込んでいます")) message("接続済み", 0xff9fe0b5);
        });
  }

  private void showSaved(String name, E2RecoveryCatalog.SavedRows rows) {
    boolean changedBucket = !Objects.equals(name, activeBucket);
    if (changedBucket) catalogStatus.setVisibility(View.GONE);
    activeBucket = name;
    savedRows = rows;
    boolean available = rows != null && !rows.isEmpty();
    searchBox.setVisibility(available ? View.VISIBLE : View.GONE);
    setBusy(busy);
    if ((changedBucket || !available) && searchInput.length() > 0) searchInput.setText("");
    else searchSaved(searchInput.getText().toString());
  }

  private void searchSaved(String query) {
    int generation = ++searchGeneration;
    if (pendingSearch != null) main.removeCallbacks(pendingSearch);
    pendingSearch = null;
    savedPage = 0;
    E2RecoveryCatalog.SavedRows source = savedRows;
    // A short result or the empty list between keystrokes must not clamp the scroll
    // position to the settings above it. Leave a viewport for the results while filtering.
    list.setMinimumHeight(query.isEmpty() ? 0 : Math.max(0, scroll.getHeight() - dp(144)));
    if (source == null || source.isEmpty() || query.isEmpty()) {
      showSearchResults(source == null ? Collections.emptyList() : source);
      return;
    }
    // Keep previous matches out of the restore flow while their replacement is being computed.
    list.removeAllViews();
    searchCount.setVisibility(View.VISIBLE);
    searchCount.setText("検索中…");
    pendingSearch =
        () -> {
          pendingSearch = null;
          worker.execute(
              () -> {
                if (generation != searchGeneration) return;
                E2RecoveryCatalog.SavedRows matches = source.matchingFilename(query);
                activity.runOnUiThread(
                    () -> {
                      if (!activity.isDestroyed() && generation == searchGeneration)
                        showSearchResults(matches);
                    });
              });
        };
    main.postDelayed(pendingSearch, SEARCH_DELAY_MS);
  }

  private void showSearchResults(List<JSONObject> matches) {
    visibleRows = matches;
    boolean available = savedRows != null && !savedRows.isEmpty();
    searchCount.setVisibility(available ? View.VISIBLE : View.GONE);
    if (available) {
      searchCount.setText(matches.isEmpty() ? "一致するファイル名はありません（0件）" : matches.size() + "件");
    }
    drawSavedPage();
  }

  private void drawSavedPage() {
    list.removeAllViews();
    if (savedRows == null || savedRows.isEmpty()) add(list, text("まだありません", 14));
    int start = savedPage * PAGE_SIZE;
    int end = Math.min(start + PAGE_SIZE, visibleRows.size());
    for (JSONObject row : visibleRows.subList(start, end)) {
      LinearLayout item = new LinearLayout(activity);
      item.setGravity(android.view.Gravity.CENTER_VERTICAL);
      item.setMinimumHeight(dp(64));
      LinearLayout detail = column();
      item.addView(detail, new LinearLayout.LayoutParams(0, -2, 1));
      detail.addView(text(row.optString("name"), 14));
      String size =
          android.text.format.Formatter.formatShortFileSize(activity, row.optLong("size"));
      long verifiedAt = row.optLong("verifiedAt");
      String verification =
          verifiedAt > 0
              ? " · " + android.text.format.DateFormat.format("yyyy/MM/dd", verifiedAt)
              : "";
      detail.addView(text(size + verification, 12));
      Button restore = new SyncSettingsUi.ActionButton(activity, "復元", () -> restore(row));
      restore.setContentDescription(row.optString("name") + "を復元");
      restore.setMinWidth(dp(72));
      restore.setMinHeight(dp(48));
      restore.setEnabled(!busy);
      item.addView(restore, new LinearLayout.LayoutParams(-2, -2));
      add(list, item);
    }
    if (visibleRows.size() > PAGE_SIZE) {
      add(list, text((start + 1) + "〜" + end + " / " + visibleRows.size(), 14));
      if (savedPage > 0)
        button(
            list,
            "前の写真",
            48,
            () -> {
              savedPage--;
              drawSavedPage();
            });
      if (end < visibleRows.size())
        button(
            list,
            "次の写真",
            48,
            () -> {
              savedPage++;
              drawSavedPage();
            });
    }
  }

  private interface Task {
    void run() throws Exception;
  }

  private interface ObservedTask {
    void run(E2TransferStatus transfer) throws Exception;
  }

  private void runTransfer(
      String label, E2TransferStatus.Kind kind, String target, long totalBytes, ObservedTask task) {
    run(
        label,
        () -> {
          try (E2TransferStatus transfer = E2TransferStatus.begin(kind, target, totalBytes)) {
            try {
              task.run(transfer);
            } finally {
              if (cancelled) transfer.cancel();
            }
          }
        });
  }

  private void run(String label, Task task) {
    if (busy) return;
    start(label, task);
  }

  private void start(String label, Task task) {
    cancelled = false;
    loadingRecords = label.equals("保存先を読み込んでいます");
    cancel.setText(loadingRecords ? "一覧の読み込みを中止" : "中止");
    setBusy(true);
    message(label, GalleryUi.TEXT);
    worker.execute(
        () -> {
          operation = Thread.currentThread();
          try {
            if (!cancelled) task.run();
          } catch (Exception e) {
            post(
                () -> {
                  message(
                      E2Archive.isLowSpace(e)
                          ? E2Archive.LOW_SPACE_MESSAGE
                          : "処理に失敗しました。設定や通信を確認してもう一度お試しください",
                      0xffffb4a8);
                  if (label.equals("接続を確認しています")) connect.setText("再試行");
                });
          } finally {
            operation = null;
            activity.runOnUiThread(
                () -> {
                  if (activity.isDestroyed()) return;
                  connecting = false;
                  if (cancelled)
                    message(loadingRecords ? "一覧の読み込みを中止しました" : "中止しました", GalleryUi.TEXT);
                  loadingRecords = false;
                  if (!restorePicker.isWaiting()) {
                    setBusy(false);
                    consumePick();
                  }
                });
          }
        });
  }

  private void post(Runnable action) {
    activity.runOnUiThread(
        () -> {
          if (!activity.isDestroyed() && !cancelled) action.run();
        });
  }

  private void setBusy(boolean value) {
    busy = value;
    refreshAuto();
    bucket.setEnabled(!value);
    access.setEnabled(!value);
    secret.setEnabled(!value);
    searchBox.setEnabled(!value);
    save.setEnabled(!value && activeBucket != null);
    catalogLoad.setEnabled(!value && activeBucket != null);
    catalogSave.setEnabled(!value && activeBucket != null);
    cancel.setVisibility(
        value && !connecting && export == null && !restorePicker.isWaiting()
            ? View.VISIBLE
            : View.GONE);
    for (int i = 0; i < list.getChildCount(); i++) {
      if (list.getChildAt(i) instanceof LinearLayout) {
        LinearLayout row = (LinearLayout) list.getChildAt(i);
        row.getChildAt(1).setEnabled(!value);
      }
    }
  }

  boolean confirmBack() {
    if (!busy) return false;
    if (export != null || connecting) return true;
    new GalleryUi.Sheet(activity)
        .setTitle("処理を中止して戻りますか？")
        .setNegativeButton("続ける", null)
        .setPositiveButton("中止して戻る", (dialog, which) -> activity.finish())
        .show();
    return true;
  }

  void close() {
    cancelled = true;
    countRequest++;
    searchGeneration++;
    if (pendingSearch != null) main.removeCallbacks(pendingSearch);
    restorePicker.close(activity.isFinishing(), activity.isChangingConfigurations());
    worker.execute(photos::close);
    Thread thread = operation;
    if (export != null) export.panel = null;
    if (thread != null) thread.interrupt();
    worker.shutdown();
  }

  private EditText field(String hint, boolean masked) {
    EditText edit = new EditText(activity);
    edit.setSingleLine(true);
    edit.setHint(hint);
    edit.setContentDescription(hint);
    edit.setTextColor(GalleryUi.TEXT);
    edit.setHintTextColor(0xffb9b9bd);
    edit.setMinHeight(dp(48));
    edit.setPadding(dp(12), 0, dp(12), 0);
    edit.setInputType(
        InputType.TYPE_CLASS_TEXT
            | (masked
                ? InputType.TYPE_TEXT_VARIATION_PASSWORD
                : InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
    edit.setSaveEnabled(false);
    edit.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
    background(edit, 0xff232327, 12);
    add(card, edit);
    return edit;
  }

  private void message(String label, int color) {
    status.setText(label);
    status.setTextColor(color);
  }

  private Button button(LinearLayout parent, String name, int height, Runnable action) {
    Button button = new SyncSettingsUi.ActionButton(activity, name, action);
    button.setMinHeight(dp(height));
    add(parent, button);
    return button;
  }

  private void add(LinearLayout parent, View child) {
    LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
    size.topMargin = dp(8);
    parent.addView(child, size);
  }

  private TextView text(String label, int size) {
    TextView view = new TextView(activity);
    view.setText(label);
    view.setTextSize(size);
    view.setTextColor(GalleryUi.TEXT);
    return view;
  }

  private LinearLayout column() {
    LinearLayout layout = new LinearLayout(activity);
    layout.setOrientation(LinearLayout.VERTICAL);
    return layout;
  }

  private void background(View view, int color, int radius) {
    GradientDrawable shape = new GradientDrawable();
    shape.setColor(color);
    shape.setCornerRadius(dp(radius));
    view.setBackground(shape);
  }

  private int dp(int value) {
    return GalleryUi.dp(activity, value);
  }
}
