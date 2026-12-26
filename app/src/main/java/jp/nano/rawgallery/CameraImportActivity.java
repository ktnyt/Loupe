package jp.nano.rawgallery;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.checkbox.MaterialCheckBox;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import java.io.Closeable;
import java.io.IOException;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import jp.nano.rawgallery.OperationBreadcrumbs.Phase;
import jp.nano.rawgallery.OperationBreadcrumbs.Result;
import jp.nano.rawgallery.camera.Camera;
import jp.nano.rawgallery.camera.CameraCardRouting;
import jp.nano.rawgallery.camera.CameraDifferentialService;
import jp.nano.rawgallery.camera.CameraDocumentSource;
import jp.nano.rawgallery.camera.CameraImportGate;
import jp.nano.rawgallery.camera.CameraImportLedger;
import jp.nano.rawgallery.camera.CameraOperationTask;
import jp.nano.rawgallery.camera.CameraUsb;
import jp.nano.rawgallery.camera.HistoryDb;
import jp.nano.rawgallery.camera.ImportProgress;
import jp.nano.rawgallery.camera.ImportService;
import jp.nano.rawgallery.camera.MediaTypes;
import jp.nano.rawgallery.camera.MountedCameraCard;
import jp.nano.rawgallery.camera.SdManualFormats;
import jp.nano.rawgallery.camera.SdSourceRegistrations;
import jp.nano.rawgallery.camera.SdUsbReprobeController;
import jp.nano.rawgallery.camera.UsbLaunchSettings;
import jp.nano.rawgallery.camera.UsbMassStorage;

public final class CameraImportActivity extends AppCompatActivity {
  static final String START_IMPORT_KEEP_ORIGINALS = "start_import_keep_originals";
  private static final String ATTACHED_SD_TARGET = "attached_sd_target";
  private static final String MANUAL_USB_ENTRY = "manual_usb_entry";
  private static final java.util.concurrent.atomic.AtomicReference<String> pendingManualEntry =
      new java.util.concurrent.atomic.AtomicReference<>();

  static Intent manualImportIntent(Context context, boolean keepOriginals) {
    String token = java.util.UUID.randomUUID().toString();
    pendingManualEntry.set(token);
    return new Intent(context, CameraImportActivity.class)
        .putExtra(MANUAL_USB_ENTRY, token)
        .putExtra(START_IMPORT_KEEP_ORIGINALS, keepOriginals);
  }

  public static Intent mountedReaderAttachIntent(Context context, String expectedTarget) {
    return new Intent(context, CameraImportActivity.class)
        .putExtra(ATTACHED_SD_TARGET, expectedTarget);
  }

  /** Return to import progress in the current task, or open it if it isn't there yet. */
  public static Intent showProgressIntent(Context context) {
    return new Intent(context, CameraImportActivity.class)
        .setAction("jp.nano.rawgallery.SHOW_IMPORT_PROGRESS")
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
  }

  private static final int PICK_DB = 401;
  private static final int PICK_SD_TREE = 405;
  private static final long SD_OPEN_RECHECK_MILLIS = 1500;
  private static final java.util.concurrent.Executor IO = Executors.newSingleThreadExecutor();
  private static final ImportProgress PROGRESS = ImportProgress.INSTANCE;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final Runnable refreshAfterMountChange = this::refreshSdAfterReprobe;
  private TextView connection, result, migrationResult, sdStatus, ledgerStatus;
  private MaterialSwitch sdVerify, sdAuto;
  private LinearProgressIndicator sdChecking;
  private Button sdStart, sdReprobeButton;
  private TextView sdReprobeStatus;
  private LinearProgressIndicator sdReprobeProgress;
  private SdUsbReprobeController sdReprobe;
  private SdUsbReprobeController.Display sdReprobeDisplay =
      new SdUsbReprobeController.Display("", false);
  private CameraQuickImportSources.SdState sdSourceState;
  private MaterialButton sdSettingsButton;
  private TextView sdSettingsStatus;
  private androidx.appcompat.app.AlertDialog sdSettingsDialog;
  private android.os.CancellationSignal sdStatusCancellation;
  private Runnable sdStatusIdleListener;
  private Runnable sdOpenRecheck, removeSdOpenSelectionObserver;
  private AutomaticSdOpen activeSdOpenLookup;
  private Runnable removeMountObserver;
  private androidx.appcompat.app.AlertDialog sdConfirmation;
  private ProgressBar progress;
  private TextView progressDetail;
  private Button run, stop, migrate, notifyButton;
  private LinearLayout cameras, importSettings;
  private MaterialButton settingsButton;
  private boolean settingsExpanded;
  private MaterialSwitch auto;
  private MaterialSwitch usbAutoOpen;
  private boolean updatingUsbAutoOpen;
  private Closeable permission;
  private static final String USB_OBSERVATION_UNAVAILABLE = "USBの接続を確認できませんでした。もう一度お試しください。";
  private UsbObservation usbObservation = new UsbObservation(null, false, false, false);
  private boolean migrating, starting, wasActive;
  private String connectionFailure;
  private Boolean manualEntryQuick;
  private boolean quickImportFlow;
  private String quickRequestId;
  private boolean quickConsumed,
      quickResumed,
      pendingSdPermission,
      resumeSd,
      pendingUsbPermission,
      resumeUsb;

  enum SdStartMode {
    MANUAL,
    ATTACH,
    REVIEW_FORMATS,
    OPEN_AUTO
  }

  private record SdPicker(
      String target,
      String destination,
      String kinds,
      long generation,
      boolean registrationOnly,
      String previousRegistration,
      SdStartMode mode) {}

  record SdStart(
      Uri tree,
      String target,
      String destination,
      String kinds,
      long generation,
      boolean picked,
      String previousRegistration,
      boolean rememberFormats,
      SdImportLatency.Attempt latency) {
    SdStart(
        Uri tree,
        String target,
        String destination,
        String kinds,
        long generation,
        boolean picked,
        String previousRegistration,
        boolean rememberFormats) {
      this(
          tree,
          target,
          destination,
          kinds,
          generation,
          picked,
          previousRegistration,
          rememberFormats,
          null);
    }

    SdStart(
        Uri tree,
        String target,
        String destination,
        String kinds,
        long generation,
        boolean picked,
        String previousRegistration) {
      this(tree, target, destination, kinds, generation, picked, previousRegistration, false);
    }

    SdStart withKinds(String kinds, boolean remember) {
      return new SdStart(
          tree,
          target,
          destination,
          kinds,
          generation,
          picked,
          previousRegistration,
          remember,
          latency);
    }

    SdStart withLatency(SdImportLatency.Attempt attempt) {
      return new SdStart(
          tree,
          target,
          destination,
          kinds,
          generation,
          picked,
          previousRegistration,
          rememberFormats,
          attempt);
    }
  }

  private SdImportLatency.Input sdCtaInput;
  private SdImportLatency.Attempt sdVerifyingLatency;
  private SdPicker sdPicker;
  private SdStart pendingSdStart;
  private CameraDifferentialService.SdConfirmation submittedSd;

  interface SdSubmission {
    void submit(
        SdStart request,
        boolean registrationOnly,
        CameraDifferentialService.SdConfirmation confirmation);
  }

  SdSubmission sdSubmission =
      (request, registrationOnly, confirmation) ->
          CameraDifferentialService.submitConfirmedSd(
              this,
              request.tree(),
              sdVerify.isChecked(),
              request.target(),
              request.kinds(),
              request.generation(),
              request.destination(),
              request.picked(),
              registrationOnly,
              request.previousRegistration(),
              request.rememberFormats(),
              confirmation);
  private int pendingUsbDeviceId = -1, pendingUsbVendorId = -1, pendingUsbProductId = -1;
  private String pendingUsbDeviceName, pendingUsbVolume;
  private static final String IMPORT_NOT_STARTED = "確認処理が混み合っています。取り込みは始まっていません。少し待ってからやり直してください。";
  private static final String SD_REGISTRATION_NOT_SAVED =
      "混雑のため登録できませんでした。少し待って、SDカード取り込み設定からフォルダを選び直してください。";
  private static final java.util.concurrent.Executor SOURCE_IO =
      new java.util.concurrent.ThreadPoolExecutor(
          0,
          2,
          30,
          java.util.concurrent.TimeUnit.SECONDS,
          new java.util.concurrent.SynchronousQueue<>());
  private final CameraSourceCheck sourceCheck = new CameraSourceCheck(handler, SOURCE_IO);
  private boolean discoveringUnboundSource;
  private static final java.util.concurrent.Executor SOURCE_STATUS_IO =
      new java.util.concurrent.ThreadPoolExecutor(
          0,
          2,
          30,
          java.util.concurrent.TimeUnit.SECONDS,
          new java.util.concurrent.SynchronousQueue<>());

  // Instance-scoped loader lets instrumentation supply metadata without touching registrations.
  interface WifiProfileLoader {
    List<CameraQuickImportSources.Profile> load(
        android.content.Context context, android.os.CancellationSignal cancellation)
        throws IOException;
  }

  WifiProfileLoader wifiProfileLoader = CameraQuickImportSources::wifiProfiles;

  private LinearLayout wifiActions;
  private TextView wifiStatus;
  private MaterialButton wifiSettings;
  private android.os.CancellationSignal wifiCancellation;
  private int wifiGeneration;
  private boolean wifiLaunching;
  private Runnable wifiTimeout;

  private SharedPreferences settings;
  private final Runnable refresh =
      new Runnable() {
        @Override
        public void run() {
          renderStatus();
          handler.postDelayed(this, 350);
        }
      };

  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    readManualEntry(getIntent(), state == null);
    settings = getSharedPreferences("camera_import", MODE_PRIVATE);
    if (state != null) {
      pendingUsbDeviceId = state.getInt("quick_usb_device_id", -1);
      pendingUsbDeviceName = state.getString("quick_usb_device_name");
      pendingUsbVolume = state.getString("quick_usb_volume");
      pendingUsbVendorId = state.getInt("quick_usb_vendor_id", -1);
      pendingUsbProductId = state.getInt("quick_usb_product_id", -1);
      pendingUsbPermission = state.getBoolean("quick_usb_permission");
      resumeUsb = state.getBoolean("quick_usb_resume");
      quickConsumed = state.getBoolean("quick_consumed");
      if (state.getBoolean("quick_source_pending"))
        connectionFailure = "取り込み元の確認を中止しました。もう一度長押ししてください。";
      String pendingTree = state.getString("quick_sd_tree");
      if (pendingTree != null) {
        Object retained = getLastCustomNonConfigurationInstance();
        pendingSdStart =
            new SdStart(
                Uri.parse(pendingTree),
                state.getString("quick_sd_target"),
                state.getString("quick_sd_destination"),
                state.getString("quick_sd_kinds"),
                state.getLong("quick_sd_generation"),
                state.getBoolean("quick_sd_picked"),
                state.getString("quick_sd_previous_registration"),
                state.getBoolean("quick_sd_remember_formats"),
                retained instanceof SdImportLatency.Attempt attempt ? attempt : null);
      }
      String pickerDestination = state.getString("sd_picker_destination");
      if (pickerDestination != null)
        sdPicker =
            new SdPicker(
                state.getString("sd_picker_target"),
                pickerDestination,
                state.getString("sd_picker_kinds"),
                state.getLong("sd_picker_generation"),
                state.getBoolean("sd_picker_registration"),
                state.getString("sd_picker_previous_registration"),
                SdStartMode.values()[state.getInt("sd_picker_mode", SdStartMode.MANUAL.ordinal())]);
      pendingSdPermission = state.getBoolean("quick_sd_permission");
      resumeSd = state.getBoolean("quick_sd_resume");
      quickImportFlow = state.getBoolean("quick_import_flow");
      quickRequestId = state.getString("quick_import_request");
      settingsExpanded = state.getBoolean("import_settings_expanded");
    }
    LinearLayout frame = new LinearLayout(this);
    frame.setOrientation(LinearLayout.VERTICAL);
    frame.setBackgroundColor(GalleryUi.BG);
    frame.setOnApplyWindowInsetsListener(
        (v, insets) -> {
          var bars = insets.getInsets(android.view.WindowInsets.Type.systemBars());
          v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
          return insets;
        });
    settingsButton =
        LibraryUi.icon(
            this,
            R.drawable.ic_settings,
            "取り込み設定",
            () -> {
              settingsExpanded = !settingsExpanded;
              renderSettingsVisibility();
            });
    settingsButton.setCheckable(true);
    settingsButton.setToggleCheckedStateOnClick(false);
    LinearLayout toolbar = LibraryUi.toolbar(this, "取り込み", settingsButton);
    toolbar.addView(
        LibraryUi.icon(this, R.drawable.ic_back, "戻る", this::finish),
        0,
        new LinearLayout.LayoutParams(-2, -2));
    frame.addView(toolbar);
    ScrollView scroll = new ScrollView(this);
    scroll.setFillViewport(true);
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(GalleryUi.BG);
    root.setPadding(dp(16), 0, dp(16), dp(16));
    scroll.addView(root);
    frame.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
    setContentView(frame);
    frame.post(
        () -> {
          var bars = getWindow().getInsetsController();
          if (bars != null)
            bars.setSystemBarsAppearance(
                0,
                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        });
    LinearLayout attached = card(root, "カメラ");
    TextView cameraHeading = (TextView) attached.getChildAt(0);
    cameraHeading.setCompoundDrawablesRelativeWithIntrinsicBounds(
        R.drawable.ic_camera_usb, 0, 0, 0);
    cameraHeading.setCompoundDrawablePadding(dp(10));
    connection = text("", 14, GalleryUi.TEXT);
    attached.addView(connection);
    LinearLayout importing = card(root, "取り込み状況");
    result = status(importing);
    result.setTag("camera-import-stage");
    result.setTextColor(GalleryUi.TEXT);
    result.setTextSize(16);
    progressDetail = text("", 14, GalleryUi.MUTED);
    progressDetail.setTag("camera-import-counts");
    importing.addView(progressDetail);
    progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
    progress.setContentDescription("取り込みの進捗");
    importing.addView(progress);
    run = button(importing, "今すぐ取り込む", this::startFromScreen);
    MaterialUi.filled(run);
    run.setMinHeight(dp(56));
    run.setMinimumHeight(dp(56));
    stop =
        button(
            importing,
            "中止",
            () -> {
              cancelSdOpenRecheck();
              SdImportTrace.stopButton();
              PROGRESS.requestStop();
              renderStatus();
            });
    StagedTransferStatusView transfer = new StagedTransferStatusView(this, false);
    LinearLayout.LayoutParams transferLayout = new LinearLayout.LayoutParams(-1, -2);
    transferLayout.topMargin = dp(12);
    root.addView(transfer, transferLayout);
    importSettings = new LinearLayout(this);
    importSettings.setOrientation(LinearLayout.VERTICAL);
    importSettings.setTag("import-settings");
    root.addView(importSettings, new LinearLayout.LayoutParams(-1, -2));
    LinearLayout preferences = card(importSettings, "取り込み設定");
    button(
        preferences,
        "写真・動画の保存先",
        () -> startActivity(new Intent(this, PhotoStorageActivity.class)));
    usbAutoOpen = new MaterialSwitch(this);
    usbAutoOpen.setText("USB接続時にLoupeを開く");
    usbAutoOpen.setTag("usb-auto-open");
    usbAutoOpen.setMinHeight(dp(48));
    usbAutoOpen.setChecked(UsbLaunchSettings.isEnabled(this));
    usbAutoOpen.setOnCheckedChangeListener(
        (v, checked) -> {
          if (updatingUsbAutoOpen) return;
          try {
            UsbLaunchSettings.setEnabled(this, checked);
          } catch (RuntimeException error) {
            updatingUsbAutoOpen = true;
            try {
              usbAutoOpen.setChecked(UsbLaunchSettings.isEnabled(this));
            } finally {
              updatingUsbAutoOpen = false;
            }
            Toast.makeText(this, "USB接続時の起動設定を変更できませんでした", Toast.LENGTH_LONG).show();
          }
          renderStatus();
        });
    preferences.addView(usbAutoOpen);
    preferences.addView(text("オンの場合、接続時にAndroidの起動確認が表示されることがあります。", 14, GalleryUi.MUTED));
    auto = new MaterialSwitch(this);
    auto.setText("開いたら自動で取り込む");
    auto.setMinHeight(dp(48));
    auto.setChecked(settings.getBoolean("auto", true));
    auto.setOnCheckedChangeListener(
        (v, checked) -> settings.edit().putBoolean("auto", checked).apply());
    preferences.addView(auto);
    if (Build.VERSION.SDK_INT >= 33
        && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) {
      notifyButton =
          button(
              preferences,
              "取り込みの通知を許可する",
              () -> requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 402));
    }
    LinearLayout wifiTrial = card(root, "Wi-Fi取り込み");
    wifiTrial.setTag("wifi-import-card");
    TextView wifiHeading = (TextView) wifiTrial.getChildAt(0);
    wifiTrial.removeView(wifiHeading);
    LinearLayout wifiHeader = new LinearLayout(this);
    wifiHeader.setGravity(android.view.Gravity.CENTER_VERTICAL);
    wifiHeader.addView(wifiHeading, new LinearLayout.LayoutParams(0, -2, 1));
    wifiSettings =
        LibraryUi.icon(this, R.drawable.ic_viewer_edit, "Wi-Fi取り込み設定", this::openWifiSettings);
    wifiSettings.setTag("wifi-import-settings");
    wifiHeader.addView(wifiSettings);
    wifiTrial.addView(wifiHeader);
    wifiStatus = status(wifiTrial);
    wifiStatus.setTag("wifi-import-status");
    wifiActions = new LinearLayout(this);
    wifiActions.setOrientation(LinearLayout.VERTICAL);
    wifiTrial.addView(wifiActions, new LinearLayout.LayoutParams(-1, -2));
    addSdImportCard(root);
    renderSdSource(CameraQuickImportSources.SdState.CHECKING);
    removeMountObserver = MountedCameraCard.observeMounts(this, this::onSdMountChange);
    if (removeMountObserver == null) {
      discardSdStatusForReprobe();
      sdPicker = null;
      setSdSourceStatus(SdUsbReprobeController.REOPEN_IMPORT);
    }
    LinearLayout ledger = card(root, "共通履歴");
    ledgerStatus = status(ledger);
    ledgerStatus.setText("件数を確認しています");
    cameras = card(importSettings, "カメラごとの設定");
    LinearLayout history = card(importSettings, "CameraSyncの記録");
    history.addView(
        text("取り込み済みの記録を引き継ぐと、同じファイルを再び取り込まずに済みます。CameraSyncと保存済みの写真は残ります。", 14, GalleryUi.MUTED));
    migrationResult = status(history);
    migrate =
        button(
            history,
            "記録のファイルを選ぶ",
            () -> {
              Intent intent =
                  new Intent(Intent.ACTION_OPEN_DOCUMENT)
                      .addCategory(Intent.CATEGORY_OPENABLE)
                      .setType("*/*");
              startActivityForResult(intent, PICK_DB);
            });
    MaterialUi.outlined(migrate);
    var migrationButtonLayout = (LinearLayout.LayoutParams) migrate.getLayoutParams();
    migrationButtonLayout.topMargin = dp(8);
    migrate.setLayoutParams(migrationButtonLayout);
    renderSettingsVisibility();
    renderStatus();
  }

  private void addSdImportCard(LinearLayout root) {
    LinearLayout sd = card(root, "SDカード取り込み");
    sd.setTag("sd-import-card");
    TextView heading = (TextView) sd.getChildAt(0);
    sd.removeView(heading);
    LinearLayout header = new LinearLayout(this);
    header.setGravity(android.view.Gravity.CENTER_VERTICAL);
    header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
    sdSettingsButton =
        LibraryUi.icon(this, R.drawable.ic_viewer_edit, "SDカード取り込み設定", this::openSdSettings);
    sdSettingsButton.setTag("sd-import-settings");
    header.addView(sdSettingsButton);
    sd.addView(header);
    sdStatus = status(sd);
    sdStatus.setTag("sd-import-status");
    sdChecking = new LinearProgressIndicator(this);
    sdChecking.setTag("sd-import-checking");
    sdChecking.setIndeterminate(true);
    sdChecking.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    sdChecking.setVisibility(View.GONE);
    sd.addView(sdChecking);
    sdStart = button(sd, "SDカードから取り込む", this::startSd);
    sdStart.setTag("sd-import-start");
    MaterialUi.filled(sdStart);
    sdReprobe =
        new SdUsbReprobeController(
            this, this::canStartSdReprobe, this::renderSdReprobe, this::discardSdStatusForReprobe);
    sdReprobe.importOpened();
    sdReprobeButton = button(sd, "SDカードを再認識", this::retrySdReprobe);
    sdReprobeButton.setTag("sd-reprobe-start");
    MaterialUi.outlined(sdReprobeButton);
    sdReprobeStatus = status(sd);
    sdReprobeStatus.setTag("sd-reprobe-status");
    sdReprobeStatus.setVisibility(View.GONE);
    sdReprobeProgress = new LinearProgressIndicator(this);
    sdReprobeProgress.setTag("sd-reprobe-progress");
    sdReprobeProgress.setIndeterminate(true);
    sdReprobeProgress.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    sdReprobeProgress.setVisibility(View.GONE);
    sd.addView(sdReprobeProgress);

    var scroll = new ScrollView(this);
    LinearLayout options = new LinearLayout(this);
    options.setOrientation(LinearLayout.VERTICAL);
    options.setPadding(dp(24), dp(8), dp(24), dp(12));
    scroll.addView(options);
    sdSettingsStatus = status(options);
    button(
        options,
        "SDカードのフォルダを選ぶ",
        () -> {
          sdSettingsDialog.dismiss();
          pickSdTree();
        });
    button(
        options,
        "形式を選んで取り込む",
        () -> {
          sdSettingsDialog.dismiss();
          startSd(SdStartMode.REVIEW_FORMATS);
        });
    sdVerify = new MaterialSwitch(this);
    sdVerify.setText("内容も確認する");
    sdVerify.setMinHeight(dp(48));
    sdVerify.setChecked(settings.getBoolean("sd_verify_all", false));
    sdVerify.setOnCheckedChangeListener(
        (v, checked) -> settings.edit().putBoolean("sd_verify_all", checked).apply());
    options.addView(sdVerify);
    options.addView(
        text("取り込み済みの写真の内容と保存先を確認し直します。動画は同じサイズの保存済み動画があれば、毎回内容を照合します。", 14, GalleryUi.MUTED));

    sdAuto = new MaterialSwitch(this);
    sdAuto.setText("SDカード接続時に自動で取り込む");
    sdAuto.setMinHeight(dp(48));
    sdAuto.setChecked(settings.getBoolean("sd_auto", false));
    sdAuto.setOnCheckedChangeListener(
        (v, checked) -> {
          if (checked && !ensureSdPermissions()) {
            sdAuto.setChecked(false);
            return;
          }
          if (checked && !SdSourceRegistrations.hasReadableRegistration(this)) {
            sdAuto.setChecked(false);
            showSdPermissionStatus("先に読み取り可能なフォルダを選んでください。");
            return;
          }
          settings.edit().putBoolean("sd_auto", checked).apply();
          CameraDifferentialService.updateAuto(this);
          if (checked
              && Build.VERSION.SDK_INT >= 33
              && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                  != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 403);
        });
    options.addView(sdAuto);
    options.addView(text("オリジナルをそのまま保存して重複を確認するため、写真すべてと写真の位置情報へのアクセスが必要です。", 14, GalleryUi.MUTED));
    button(options, "写真のアクセス権限を確認", this::ensureSdPermissions);
    button(
        options,
        "アプリの権限設定を開く",
        () ->
            startActivity(
                new Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null))));
    sdSettingsDialog =
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("SDカード取り込み設定")
            .setView(scroll)
            .setPositiveButton("閉じる", null)
            .create();
  }

  private void openSdSettings() {
    if (quickAvailable() && sdSettingsButton.isEnabled() && !sdSettingsDialog.isShowing()) {
      sdSettingsDialog.show();
    }
  }

  @Override
  protected void onStart() {
    super.onStart();
    SdImportTrace.importScreen(true);
    handler.post(refresh);
    loadCameras();
    loadLedgerCounts();
    loadWifiProfiles();
  }

  @Override
  protected void onStop() {
    SdImportTrace.importScreen(false);
    cancelSdOpenRecheck();
    sdReprobe.stop();
    handler.removeCallbacks(refresh);
    handler.removeCallbacks(refreshAfterMountChange);
    cancelWifiLoad();
    super.onStop();
  }

  @Override
  public void finish() {
    cancelSdOpenRecheck();
    if (sdReprobe != null) sdReprobe.stop();
    abandonSdSubmission();
    super.finish();
  }

  @Override
  protected void onDestroy() {
    sdReprobe.destroy();
    if (removeMountObserver != null) removeMountObserver.run();
    abandonSdSubmission();
    cancelSdStatusLoad();
    if (!isChangingConfigurations() && pendingSdStart != null)
      SdImportLatency.end(pendingSdStart.latency(), SdImportLatency.End.CANCELLED, 0);
    sdSettingsDialog.dismiss();
    if (permission != null) {
      try {
        permission.close();
      } catch (IOException ignored) {
      }
    }
    super.onDestroy();
  }

  @Override
  public Object onRetainCustomNonConfigurationInstance() {
    return pendingSdStart == null ? null : pendingSdStart.latency();
  }

  @Override
  protected void onSaveInstanceState(Bundle state) {
    super.onSaveInstanceState(state);
    state.putInt("quick_usb_device_id", pendingUsbDeviceId);
    state.putString("quick_usb_device_name", pendingUsbDeviceName);
    state.putString("quick_usb_volume", pendingUsbVolume);
    state.putInt("quick_usb_vendor_id", pendingUsbVendorId);
    state.putInt("quick_usb_product_id", pendingUsbProductId);
    state.putBoolean("quick_usb_permission", pendingUsbPermission);
    state.putBoolean("quick_usb_resume", resumeUsb);
    state.putBoolean("quick_source_pending", sourceCheck.isPending());
    state.putBoolean("quick_consumed", quickConsumed);
    if (pendingSdStart != null) {
      state.putString("quick_sd_tree", pendingSdStart.tree().toString());
      state.putString("quick_sd_target", pendingSdStart.target());
      state.putString("quick_sd_destination", pendingSdStart.destination());
      state.putString("quick_sd_kinds", pendingSdStart.kinds());
      state.putLong("quick_sd_generation", pendingSdStart.generation());
      state.putBoolean("quick_sd_picked", pendingSdStart.picked());
      state.putString("quick_sd_previous_registration", pendingSdStart.previousRegistration());
      state.putBoolean("quick_sd_remember_formats", pendingSdStart.rememberFormats());
    }
    if (sdPicker != null) {
      state.putString("sd_picker_target", sdPicker.target());
      state.putString("sd_picker_destination", sdPicker.destination());
      state.putString("sd_picker_kinds", sdPicker.kinds());
      state.putLong("sd_picker_generation", sdPicker.generation());
      state.putBoolean("sd_picker_registration", sdPicker.registrationOnly());
      state.putString("sd_picker_previous_registration", sdPicker.previousRegistration());
      state.putInt("sd_picker_mode", sdPicker.mode().ordinal());
    }
    state.putBoolean("quick_sd_permission", pendingSdPermission);
    state.putBoolean("quick_sd_resume", resumeSd);
    state.putBoolean("quick_import_flow", quickImportFlow);
    state.putString("quick_import_request", quickRequestId);
    state.putBoolean("import_settings_expanded", settingsExpanded);
  }

  @Override
  protected void onPostResume() {
    super.onPostResume();
    StagedPhotoTransfer.kick(this);
    quickResumed = true;
    wifiLaunching = false;
    sdReprobe.resume(removeMountObserver != null);
    renderStatus();
    if (handleManualEntry()) return;
    if (!sdReprobe.busy()
        && sdConfirmation == null
        && !starting
        && sdPicker == null
        && pendingSdStart == null) refreshSdSource();
    if (resumeUsb || (pendingUsbPermission && permission == null)) continuePendingUsb();
    else if (resumeSd) resumeSdStart();
    else if (!quickConsumed && getIntent().hasExtra(ATTACHED_SD_TARGET)) {
      quickConsumed = true;
      String target = getIntent().getStringExtra(ATTACHED_SD_TARGET);
      getIntent().removeExtra(ATTACHED_SD_TARGET);
      if (target != null) discoverQuickSource(false, target, SdStartMode.ATTACH);
    } else if (consumeQuickImportIntent()) discoverQuickSource(false);
  }

  private void readManualEntry(Intent intent, boolean fresh) {
    manualEntryQuick = null;
    String token = intent.getStringExtra(MANUAL_USB_ENTRY);
    if (token == null) return;
    boolean keepOriginals = intent.getBooleanExtra(START_IMPORT_KEEP_ORIGINALS, false);
    intent.removeExtra(MANUAL_USB_ENTRY);
    intent.removeExtra(START_IMPORT_KEEP_ORIGINALS);
    String outstanding =
        pendingManualEntry.getAndUpdate(current -> token.equals(current) ? null : current);
    if (fresh && token.equals(outstanding)) manualEntryQuick = keepOriginals;
  }

  private boolean handleManualEntry() {
    Boolean keepOriginals = manualEntryQuick;
    manualEntryQuick = null;
    if (keepOriginals == null) return false;
    cancelSdOpenRecheck();
    if (keepOriginals) {
      quickConsumed = true;
      quickImportFlow = true;
      if (requestSdReprobe(false, this::continueQuickAfterSdReprobe)) return true;
      discoverQuickSource(false);
      return true;
    }
    if (!settings.getBoolean("sd_auto", false))
      return requestSdReprobe(false, this::showRestoredSdSource);
    if (!canImportSdOnOpen()) return false;
    String destination = PhotoStorage.selected(this);
    if (sdReprobe.requestIfPermitted(
        this::refreshUsbObservation,
        removeMountObserver != null,
        this::continueAutomaticSdAfterReprobe,
        () -> discoverAutomaticSd(new AutomaticSdOpen(destination, null, true)))) return true;
    return discoverAutomaticSd(new AutomaticSdOpen(destination, null, true));
  }

  private record AutomaticSdOpen(
      String destination, SdUsbReprobeController.Restoration restored, boolean retryLookup) {}

  private void continueAutomaticSdAfterReprobe(SdUsbReprobeController.Restoration restored) {
    if (restored.sourceRequired()
        || !discoverAutomaticSd(new AutomaticSdOpen(PhotoStorage.selected(this), restored, false)))
      showRestoredSdSource(restored);
  }

  private boolean discoverAutomaticSd(AutomaticSdOpen open) {
    if (!canStartSourceAction()
        || !sdObserversReady()
        || !canImportSdOnOpen()
        || !open.destination().equals(PhotoStorage.selected(this))) return false;
    var restored = open.restored();
    if (restored != null
        && (restored.sourceUuid() == null
            || restored.detachGeneration() != MountedCameraCard.detachGeneration()
            || !restored
                .destination()
                .equals(SdSourceRegistrations.normalizeVolumeUuid(open.destination()))))
      return false;
    discoverQuickSource(true, null, SdStartMode.OPEN_AUTO, open.destination(), open);
    return true;
  }

  private void scheduleSdOpenRecheck(String destination, boolean boundSource) {
    cancelSdOpenRecheck();
    long generation = MountedCameraCard.detachGeneration();
    sdOpenRecheck =
        () -> {
          cancelSdOpenRecheck();
          if (!boundSource || generation == MountedCameraCard.detachGeneration())
            discoverAutomaticSd(new AutomaticSdOpen(destination, null, false));
        };
    removeSdOpenSelectionObserver = PhotoStorage.observeSelection(this, this::cancelSdOpenRecheck);
    handler.postDelayed(sdOpenRecheck, SD_OPEN_RECHECK_MILLIS);
  }

  private void cancelSdOpenRecheck() {
    if (sdOpenRecheck != null) handler.removeCallbacks(sdOpenRecheck);
    sdOpenRecheck = null;
    if (removeSdOpenSelectionObserver != null) removeSdOpenSelectionObserver.run();
    removeSdOpenSelectionObserver = null;
  }

  private boolean canImportSdOnOpen() {
    return settings.getBoolean("sd_auto", false)
        && checkSelfPermission(photoPermission()) == PackageManager.PERMISSION_GRANTED
        && checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION)
            == PackageManager.PERMISSION_GRANTED;
  }

  private void retrySdReprobe() {
    cancelSdOpenRecheck();
    if (!sdObserversReady()) return;
    requestSdReprobe(true, this::showRestoredSdSource);
  }

  private boolean requestSdReprobe(
      boolean explicitRetry,
      java.util.function.Consumer<SdUsbReprobeController.Restoration> restored) {
    return sdReprobe.request(
        explicitRetry, this::refreshUsbObservation, removeMountObserver != null, restored);
  }

  private boolean refreshUsbObservation() {
    usbObservation = observeUsb(this);
    return usbObservation.available();
  }

  private void showRestoredSdSource(SdUsbReprobeController.Restoration restored) {
    if (restored.sourceRequired()) {
      renderSdSource(CameraQuickImportSources.SdState.FOLDER_UNAVAILABLE);
    } else {
      refreshSdAfterReprobe();
    }
  }

  private void continueQuickAfterSdReprobe(SdUsbReprobeController.Restoration restored) {
    if (!canStartSourceAction()) return;
    String target = PhotoStorage.selected(this);
    if (!restored.destination().equals(SdSourceRegistrations.normalizeVolumeUuid(target))) return;
    if (restored.sourceRequired()) {
      renderSdSource(CameraQuickImportSources.SdState.FOLDER_UNAVAILABLE);
      UsbObservation observation = observeUsb(this);
      if (!observation.available()) {
        showSdFailure(USB_OBSERVATION_UNAVAILABLE);
        return;
      }
      UsbDevice usb = observation.device();
      pickSdTree(
          target,
          requestedUsbKinds(guardedSdTarget(usb) == null ? null : usb),
          false,
          SdStartMode.MANUAL);
    } else {
      discoverQuickSource(true, target, SdStartMode.MANUAL);
    }
  }

  private boolean consumeQuickImportIntent() {
    if (quickConsumed || !getIntent().getBooleanExtra(START_IMPORT_KEEP_ORIGINALS, false))
      return false;
    quickConsumed = true;
    getIntent().removeExtra(START_IMPORT_KEEP_ORIGINALS);
    quickImportFlow = true;
    return true;
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    readManualEntry(intent, true);
    sdReprobe.importOpened();
  }

  @Override
  protected void onPause() {
    cancelSdOpenRecheck();
    quickResumed = false;
    sdReprobe.pause();
    abandonSdSubmission();
    cancelSdStatusLoad();
    if (sourceCheck.cancel()) {
      cancelSdVerificationTrace();
      endSdCta(SdImportLatency.End.CANCELLED);
      discoveringUnboundSource = false;
      starting = false;
      connectionFailure = "取り込み元の確認を中止しました。もう一度長押ししてください。";
    }
    super.onPause();
  }

  private boolean quickAvailable() {
    return !sdReprobe.busy() && baseQuickAvailable();
  }

  private boolean baseQuickAvailable() {
    return quickResumed
        && !isFinishing()
        && !isDestroyed()
        && !PROGRESS.getActive()
        && !CameraImportGate.isForegroundIoLocked()
        && !migrating
        && submittedSd == null;
  }

  private void discoverQuickSource(boolean manualSd) {
    discoverQuickSource(manualSd, null, SdStartMode.MANUAL);
  }

  private void discoverQuickSource(boolean manualSd, String attachedSdTarget, SdStartMode mode) {
    discoverQuickSource(manualSd, attachedSdTarget, mode, null, null);
  }

  private void discoverQuickSource(
      boolean manualSd,
      String attachedSdTarget,
      SdStartMode mode,
      String retryDestination,
      AutomaticSdOpen automaticOpen) {
    if (automaticOpen == null) cancelSdOpenRecheck();
    if (!quickAvailable()
        || starting
        || sourceCheck.isPending()
        || sdConfirmation != null
        || removeMountObserver == null) return;
    var reservation = CameraImportGate.tryReservePreparation();
    if (reservation == null) {
      showSdFailure(IMPORT_NOT_STARTED);
      return;
    }
    boolean retryAfterRemount =
        retryDestination == null && reservation.getInterruptedStagedReader();
    starting = true;
    discoveringUnboundSource = true;
    activeSdOpenLookup = automaticOpen;
    cancelSdStatusLoad();
    if (manualSd || attachedSdTarget != null) {
      renderSdSource(CameraQuickImportSources.SdState.CHECKING);
    }
    connectionFailure = "取り込み元を確認しています…";
    renderStatus();
    sourceCheck.startAdmitted(
        reservation,
        cancellation -> lookUpSource(manualSd, attachedSdTarget, mode, cancellation),
        result -> {
          activeSdOpenLookup = null;
          discoveringUnboundSource = false;
          if (result == null) {
            starting = false;
            showSdFailure(USB_OBSERVATION_UNAVAILABLE);
          } else {
            finishSourceLookup(result, mode, retryDestination, retryAfterRemount, automaticOpen);
          }
        },
        () -> {
          activeSdOpenLookup = null;
          discoveringUnboundSource = false;
          starting = false;
          showSdFailure("取り込み元を確認できませんでした。接続を確認してからやり直してください。");
        },
        busy -> {
          DiagnosticLog.exception("camera.source_lookup", "busy", busy);
          activeSdOpenLookup = null;
          discoveringUnboundSource = false;
          starting = false;
          showSdFailure(IMPORT_NOT_STARTED);
        });
  }

  private record SourceLookup(
      String destination, String expectedTarget, long detachGeneration, boolean manualSd) {
    boolean sdOnly() {
      return manualSd || expectedTarget != null;
    }
  }

  private record SourceLookupResult(
      SourceLookup lookup,
      CameraQuickImportSources.Sources sources,
      String kinds,
      String destinationFailure) {}

  interface SdDiscovery {
    CameraQuickImportSources.Sources inspect(
        Context context, boolean sdOnly, android.os.CancellationSignal cancellation)
        throws IOException;
  }

  SdDiscovery sdDiscovery =
      (context, sdOnly, cancellation) ->
          sdOnly
              ? CameraQuickImportSources.Sources.fromSd(
                  CameraQuickImportSources.inspectSd(context, cancellation), List.of())
              : CameraQuickImportSources.resolve(context, cancellation);

  private SourceLookupResult lookUpSource(
      boolean manualSd,
      String attachedSdTarget,
      SdStartMode mode,
      android.os.CancellationSignal cancellation) {
    UsbObservation observation = observeUsb(this);
    if (!observation.available()) return null;
    String destination = PhotoStorage.selected(this);
    UsbDevice usb = observation.device();
    String expectedTarget =
        attachedSdTarget != null
            ? attachedSdTarget
            : manualSd
                ? observedSdTarget(observation, destination)
                : guardedSdTarget(usb, destination);
    SourceLookup lookup =
        new SourceLookup(
            destination, expectedTarget, MountedCameraCard.detachGeneration(), manualSd);
    if (!lookup.sdOnly() && usb != null) return new SourceLookupResult(lookup, null, null, null);
    CameraQuickImportSources.Sources sources = null;
    try {
      sources = sdDiscovery.inspect(getApplicationContext(), lookup.sdOnly(), cancellation);
    } catch (IOException | RuntimeException unavailable) {
      DiagnosticLog.exception(
          "camera.source_lookup", cancellation.isCanceled() ? "cancelled" : "failed", unavailable);
    }
    if (mode == SdStartMode.OPEN_AUTO) {
      String destinationFailure = null;
      if (sources != null && SdSourceRegistrations.volumeUuid(sources.sd) != null) {
        try {
          PhotoStorage.requireWritable(this, destination);
        } catch (PhotoStorage.Unavailable unavailable) {
          destinationFailure = unavailable.getMessage();
        }
      }
      return new SourceLookupResult(lookup, sources, null, destinationFailure);
    }
    String kinds;
    if (lookup.expectedTarget() != null) {
      kinds = requestedUsbKinds(guardedSdTarget(usb, lookup.destination()) != null ? usb : null);
    } else {
      kinds = lookup.manualSd() ? SdManualFormats.DEFAULT_KINDS : null;
    }
    return new SourceLookupResult(lookup, sources, kinds, null);
  }

  private void finishSourceLookup(
      SourceLookupResult result,
      SdStartMode mode,
      String retryDestination,
      boolean retryAfterRemount,
      AutomaticSdOpen automaticOpen) {
    SourceLookup lookup = result.lookup();
    starting = false;
    if (!quickAvailable()) return;
    if (!lookup.destination().equals(PhotoStorage.selected(this))
        || retryDestination != null && !retryDestination.equals(lookup.destination())
        || lookup.expectedTarget() != null
            && !lookup.expectedTarget().equals(lookup.destination())) {
      showSdFailure("カードの接続または保存先が変わりました。取り込み元を確認してください。");
      return;
    }
    if (lookup.detachGeneration() != MountedCameraCard.detachGeneration()) {
      if (automaticOpen != null && automaticOpen.retryLookup()) {
        scheduleSdOpenRecheck(automaticOpen.destination(), false);
      } else if (retryAfterRemount && lookup.sdOnly())
        discoverQuickSource(
            lookup.manualSd(), lookup.expectedTarget(), mode, lookup.destination(), null);
      else showSdFailure("カードの接続が変わりました。取り込み元を確認してください。");
      return;
    }
    UsbObservation observation = observeUsb(this);
    if (!observation.available()) {
      showSdFailure(USB_OBSERVATION_UNAVAILABLE);
      return;
    }
    if (!lookup.sdOnly() && observation.device() != null) {
      startFromScreen(true);
      return;
    }
    var outcome = result.sources();
    var inspected = outcome == null ? null : outcome.sdSource;
    var validated = inspected == null ? null : CameraQuickImportSources.recheckSd(this, inspected);
    Uri readyTree = validated == null ? null : validated.reachableTree();
    if (automaticOpen != null) {
      finishAutomaticSdLookup(
          automaticOpen, lookup, validated, readyTree, result.destinationFailure());
      return;
    }
    boolean chooseSd =
        inspected != null
            && (inspected.reachableTree() != null
                || inspected.state() == CameraQuickImportSources.SdState.AMBIGUOUS
                || validated.state() == CameraQuickImportSources.SdState.AMBIGUOUS);
    if (readyTree != null) {
      connectionFailure = null;
      renderSdSource(CameraQuickImportSources.SdState.READY);
      SdStart request =
          new SdStart(
              readyTree,
              lookup.expectedTarget(),
              lookup.destination(),
              result.kinds(),
              lookup.detachGeneration(),
              false,
              null);
      if (lookup.expectedTarget() == null
          && SdSourceRegistrations.volumeUuid(readyTree) == null
          && mode == SdStartMode.MANUAL) requestSdStart(acceptedSdButton(request));
      else confirmSdSource(request, false, mode);
    } else if (lookup.sdOnly() || chooseSd) {
      var state =
          validated == null
              ? CameraQuickImportSources.SdState.FOLDER_UNAVAILABLE
              : validated.state();
      renderSdSource(state);
      connectionFailure = state.message;
      renderStatus();
      pickSdTree(lookup.expectedTarget(), result.kinds(), false, mode);
    } else if (outcome == null) {
      connectionFailure = "登録情報を確認できませんでした。QRの登録を確認してください。";
      renderStatus();
    } else if (outcome.profiles.size() == 1) openQuickProfile(outcome.profiles.get(0).id);
    else if (outcome.profiles.size() > 1) {
      String[] names = outcome.profiles.stream().map(p -> p.name).toArray(String[]::new);
      new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
          .setTitle("取り込むカメラを選択")
          .setItems(names, (dialog, index) -> openQuickProfile(outcome.profiles.get(index).id))
          .setNegativeButton("キャンセル", (d, w) -> quickCancelled())
          .setOnCancelListener(d -> quickCancelled())
          .show();
    } else {
      new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
          .setTitle("取り込み元を登録")
          .setMessage("カメラのQRを登録するか、SDカードのフォルダを選んでください。Wi-Fi情報のない登録はQRの再登録が必要です。")
          .setPositiveButton(
              "カメラを登録",
              (d, w) -> {
                if (quickAvailable()) startActivity(new Intent(this, CameraBleActivity.class));
              })
          .setNeutralButton(
              "SDを選ぶ",
              (d, w) -> {
                if (quickAvailable()) pickSdTree();
              })
          .setNegativeButton("キャンセル", (d, w) -> quickCancelled())
          .setOnCancelListener(d -> quickCancelled())
          .show();
    }
  }

  private void finishAutomaticSdLookup(
      AutomaticSdOpen open,
      SourceLookup lookup,
      CameraQuickImportSources.SdSource source,
      Uri tree,
      String destinationFailure) {
    connectionFailure = null;
    var state =
        source == null ? CameraQuickImportSources.SdState.FOLDER_UNAVAILABLE : source.state();
    renderSdSource(state);
    if (destinationFailure != null) {
      showSdFailure(destinationFailure);
      return;
    }
    var restored = open.restored();
    String sourceUuid = SdSourceRegistrations.volumeUuid(tree);
    if (restored != null
        && (!restored.sourceUuid().equals(sourceUuid)
            || restored.detachGeneration() != lookup.detachGeneration())) {
      renderSdSource(CameraQuickImportSources.SdState.FOLDER_UNAVAILABLE);
    } else if (canImportSdOnOpen()) {
      if (sourceUuid != null) {
        boolean submitted =
            CameraDifferentialService.startAutomaticSdFromScreen(
                this, tree, lookup.destination(), lookup.detachGeneration());
        if (!submitted && open.retryLookup()) scheduleSdOpenRecheck(open.destination(), true);
        else if (!submitted && !PROGRESS.getActive()) showSdFailure(IMPORT_NOT_STARTED);
      } else if (open.retryLookup()
          && (state == CameraQuickImportSources.SdState.DISCONNECTED
              || state == CameraQuickImportSources.SdState.FOLDER_UNAVAILABLE)) {
        scheduleSdOpenRecheck(open.destination(), false);
      }
    }
    renderStatus();
  }

  private boolean sdObserversReady() {
    return removeMountObserver != null && sdReprobe.observersReady();
  }

  private boolean canStartSourceAction() {
    return !sdReprobe.busy() && canStartSdReprobe();
  }

  private boolean canStartSdReprobe() {
    return baseQuickAvailable()
        && !starting
        && sdPicker == null
        && sdConfirmation == null
        && !sourceCheck.isPending()
        && permission == null
        && !pendingSdPermission
        && !pendingUsbPermission
        && !resumeSd
        && !resumeUsb
        && !wifiLaunching;
  }

  private void openWifiSettings() {
    if (!canStartSourceAction()) return;
    wifiLaunching = true;
    renderWifiEnabled();
    try {
      startActivity(new Intent(this, Ep7WifiActivity.class));
    } catch (RuntimeException unavailable) {
      wifiLaunching = false;
      wifiStatus.setText("設定を開けませんでした。もう一度お試しください。");
      renderWifiEnabled();
    }
  }

  private void startWifiProfile(String id) {
    if (!canStartSourceAction() || wifiCancellation != null) return;
    wifiLaunching = true; // Consume before Activity launch, including two clicks in one UI turn.
    renderWifiEnabled();
    try {
      startActivity(
          new Intent(this, CameraBleActivity.class)
              .putExtra(CameraBleActivity.EXTRA_QUICK_PROFILE_ID, id));
    } catch (RuntimeException unavailable) {
      wifiLaunching = false;
      wifiStatus.setText("接続を開始できませんでした。設定を確認してもう一度お試しください。");
      renderWifiEnabled();
    }
  }

  private void renderWifiEnabled() {
    boolean enabled = canStartSourceAction();
    if (wifiSettings != null) wifiSettings.setEnabled(enabled);
    if (wifiActions != null)
      for (int i = 0; i < wifiActions.getChildCount(); i++)
        wifiActions.getChildAt(i).setEnabled(enabled && wifiCancellation == null);
  }

  private void cancelWifiLoad() {
    wifiGeneration++;
    if (wifiTimeout != null) handler.removeCallbacks(wifiTimeout);
    wifiTimeout = null;
    if (wifiCancellation != null) wifiCancellation.cancel();
    wifiCancellation = null;
  }

  private void loadWifiProfiles() {
    cancelWifiLoad();
    int generation = wifiGeneration;
    var cancellation = new android.os.CancellationSignal();
    wifiCancellation = cancellation;
    wifiActions.removeAllViews();
    wifiStatus.setText("登録カメラを確認しています…");
    renderWifiEnabled();
    wifiTimeout =
        () -> {
          if (wifiCancellation != cancellation || generation != wifiGeneration) return;
          cancelWifiLoad();
          showWifiProfiles(null);
        };
    handler.postDelayed(wifiTimeout, 3000);
    try {
      SOURCE_STATUS_IO.execute(
          () -> {
            List<CameraQuickImportSources.Profile> profiles = null;
            try {
              profiles = wifiProfileLoader.load(getApplicationContext(), cancellation);
            } catch (IOException | RuntimeException unavailable) {
              DiagnosticLog.exception(
                  "camera.wifi_profiles",
                  cancellation.isCanceled() ? "cancelled" : "failed",
                  unavailable);
            }
            var outcome = profiles;
            handler.post(
                () -> {
                  if (wifiCancellation != cancellation
                      || generation != wifiGeneration
                      || isFinishing()
                      || isDestroyed()) return;
                  handler.removeCallbacks(wifiTimeout);
                  wifiTimeout = null;
                  wifiCancellation = null;
                  showWifiProfiles(outcome);
                });
          });
    } catch (java.util.concurrent.RejectedExecutionException busy) {
      DiagnosticLog.exception("camera.wifi_profiles", "busy", busy);
      cancelWifiLoad();
      showWifiProfiles(null, CameraQuickImportSources.SdState.BUSY.message);
    }
  }

  private void showWifiProfiles(List<CameraQuickImportSources.Profile> profiles) {
    showWifiProfiles(profiles, "登録カメラを確認できませんでした。");
  }

  private void showWifiProfiles(List<CameraQuickImportSources.Profile> profiles, String failure) {
    wifiActions.removeAllViews();
    if (profiles == null) {
      wifiStatus.setText(failure);
      button(wifiActions, "もう一度確認する", this::loadWifiProfiles).setTag("wifi-import-retry");
    } else if (profiles.isEmpty()) {
      wifiStatus.setText("QRでカメラを登録すると、ここから取り込めます。");
      button(wifiActions, "カメラを登録・接続する", this::openWifiSettings).setTag("wifi-import-setup");
    } else {
      wifiStatus.setText("カメラをタップすると接続して取り込みます。");
      for (var profile : profiles) {
        Button action =
            button(wifiActions, profile.name + "から取り込む", () -> startWifiProfile(profile.id));
        action.setTag("wifi-import-profile:" + profile.id);
        MaterialUi.filled(action);
        action.setMinHeight(dp(56));
        if (wifiActions.getChildCount() > 1) {
          LinearLayout.LayoutParams spacing = (LinearLayout.LayoutParams) action.getLayoutParams();
          spacing.topMargin = dp(8);
          action.setLayoutParams(spacing);
        }
      }
    }
    renderWifiEnabled();
  }

  private void quickCancelled() {
    sdCtaInput = null;
    connectionFailure = "取り込みをキャンセルしました。";
    renderStatus();
  }

  private void openQuickProfile(String id) {
    if (!quickAvailable()) return;
    startActivity(
        new Intent(this, CameraBleActivity.class)
            .putExtra(CameraBleActivity.EXTRA_QUICK_PROFILE_ID, id));
  }

  private record UsbObservation(
      UsbDevice device, boolean granted, boolean genericReader, boolean available) {}

  private static UsbObservation observeUsb(Context context) {
    try {
      var devices = CameraUsb.devices(context).values();
      UsbDevice device =
          devices.stream()
              .filter(CameraUsb::supported)
              .min(
                  java.util.Comparator.<UsbDevice, Boolean>comparing(d -> !CameraUsb.knownCamera(d))
                      .thenComparing(UsbDevice::getDeviceName))
              .orElse(null);
      boolean genericReader =
          devices.stream()
              .anyMatch(
                  d -> !CameraUsb.knownCamera(d) && UsbMassStorage.Companion.isMassStorage(d));
      boolean granted = device != null && CameraUsb.hasPermission(context, device);
      return new UsbObservation(device, granted, genericReader, true);
    } catch (RuntimeException unavailable) {
      return new UsbObservation(null, false, false, false);
    }
  }

  static UsbDevice connected(Context context) {
    return observeUsb(context).device();
  }

  private static String observedSdTarget(UsbObservation observation, String selected) {
    return observation.genericReader() && !PhotoStorage.PRIMARY.equals(selected) ? selected : null;
  }

  private void rememberPendingUsb(UsbDevice device, String expectedVolume) {
    pendingUsbVolume = expectedVolume;
    pendingUsbDeviceId = device.getDeviceId();
    pendingUsbDeviceName = device.getDeviceName();
    pendingUsbVendorId = device.getVendorId();
    pendingUsbProductId = device.getProductId();
    pendingUsbPermission = true;
  }

  private boolean matchesPendingUsb(UsbDevice device) {
    return device != null
        && pendingUsbDeviceName != null
        && device.getDeviceId() == pendingUsbDeviceId
        && pendingUsbDeviceName.equals(device.getDeviceName())
        && device.getVendorId() == pendingUsbVendorId
        && device.getProductId() == pendingUsbProductId;
  }

  private void continuePendingUsb() {
    if (!quickAvailable() || permission != null || (!pendingUsbPermission && !resumeUsb)) return;
    continuePendingUsb(observeUsb(this));
  }

  private void continuePendingUsb(UsbObservation observation) {
    if (!observation.available()) {
      pendingUsbPermission = false;
      resumeUsb = false;
      connectionFailure = USB_OBSERVATION_UNAVAILABLE;
      return;
    }
    UsbDevice device = observation.device();
    if (!matchesPendingUsb(device)) {
      pendingUsbPermission = false;
      resumeUsb = false;
      connectionFailure = "許可を求めたカメラの接続が変わりました。もう一度操作してください。";
      return;
    }
    if (!observation.granted()) {
      connectionFailure = "USBの接続と使用許可を確認してください。許可を取り消した場合は、取り込みボタンで再試行できます。";
      return;
    }
    pendingUsbPermission = false;
    resumeUsb = false;
    String expectedVolume = pendingUsbVolume;
    pendingUsbVolume = null;
    if (expectedVolume == null || !expectedVolume.equals(PhotoStorage.selected(this))) {
      connectionFailure = "保存先が変わりました。保存先を確認して取り込み直してください。";
      return;
    }
    prepareImport(device, true, expectedVolume);
  }

  private void renderStatus() {
    // A USB permission broadcast can target the pre-recreation activity.
    // Recover only the original request, consuming it before any UI/import side effect.
    usbObservation = observeUsb(this);
    if ((pendingUsbPermission || resumeUsb) && permission == null && quickAvailable())
      continuePendingUsb(usbObservation);
    var completion = PROGRESS.getCompletion();
    if (quickRequestId != null
        && completion != null
        && quickRequestId.equals(completion.getRequestId())) {
      quickRequestId = null;
      starting = false;
      if (completion.getSucceeded()) {
        finish();
        return;
      }
    }
    UsbDevice device = usbObservation.device();
    boolean manualOnly = device != null && !CameraUsb.knownCamera(device);
    boolean mountedRoute = guardedSdTarget(device) != null;
    boolean granted = usbObservation.granted();
    boolean active = PROGRESS.getActive();
    if (wasActive && !active) {
      loadCameras();
      loadLedgerCounts();
      if (quickResumed
          && !starting
          && sdPicker == null
          && sdConfirmation == null
          && submittedSd == null) refreshSdSource();
    }
    wasActive = active;
    if (active) starting = false;
    setText(
        connection,
        !usbObservation.available()
            ? USB_OBSERVATION_UNAVAILABLE
            : device == null
                ? "USBケーブルでカメラをつないでください"
                : (device.getProductName() == null ? "カメラ" : device.getProductName())
                    + (mountedRoute
                        ? " · SDカードのフォルダを使用"
                        : granted ? (manualOnly ? " · 手動取り込み" : " · 接続済み") : " · USBの使用許可が必要です"));
    ImportProgressPresentation presentation = ImportProgressPresentation.current();
    setText(
        result, !active && connectionFailure != null ? connectionFailure : presentation.primary);
    setText(progressDetail, presentation.secondary);
    progressDetail.setVisibility(presentation.secondary.isEmpty() ? View.GONE : View.VISIBLE);
    progress.setVisibility(active ? View.VISIBLE : View.GONE);
    if (active) {
      progress.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
      progress.setContentDescription(presentation.accessibility());
      progress.setIndeterminate(presentation.total <= 0);
      if (presentation.total > 0) {
        progress.setMax(presentation.total);
        progress.setProgress(presentation.done);
      }
    }
    setText(
        run,
        device != null && !granted
            ? "USBの使用を許可する"
            : settings.getBoolean("configured", false) ? "今すぐ取り込む" : "取り込みの設定をする");
    run.setEnabled(
        device != null
            && !active
            && !starting
            && permission == null
            && !migrating
            && !sdReprobe.busy()
            && submittedSd == null);
    run.setVisibility(active || mountedRoute ? View.GONE : View.VISIBLE);
    if (notifyButton != null)
      notifyButton.setVisibility(
          checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                  != PackageManager.PERMISSION_GRANTED
              ? View.VISIBLE
              : View.GONE);
    stop.setVisibility(active ? View.VISIBLE : View.GONE);
    stop.setEnabled(active && !PROGRESS.getStopRequested());
    setText(stop, PROGRESS.getStopRequested() ? "中止しています" : "中止");
    renderWifiEnabled();
    auto.setEnabled(UsbLaunchSettings.isEnabled(this) && !active && !migrating && !manualOnly);
    migrate.setEnabled(!active && !starting && !migrating && !sdReprobe.busy());
    sdReprobeButton.setEnabled(
        sdObserversReady() && !sdReprobeDisplay.busy() && canStartSdReprobe());
    boolean sdAvailable =
        !sdReprobeDisplay.busy()
            && sdObserversReady()
            && usbObservation.available()
            && !active
            && !starting
            && !migrating
            && permission == null
            && sdConfirmation == null
            && sdPicker == null
            && submittedSd == null;
    sdStart.setEnabled(sdAvailable);
    sdSettingsButton.setEnabled(sdAvailable);
    if (active && sdSettingsDialog.isShowing()) sdSettingsDialog.dismiss();
  }

  private void renderSettingsVisibility() {
    importSettings.setVisibility(settingsExpanded ? View.VISIBLE : View.GONE);
    settingsButton.setChecked(settingsExpanded);
    androidx.core.view.ViewCompat.setStateDescription(
        settingsButton, settingsExpanded ? "開いています" : "閉じています");
  }

  private void startFromScreen() {
    startFromScreen(quickImportFlow);
  }

  private void startFromScreen(boolean keepOriginals) {
    if (sdReprobe.busy()) return;
    if (PROGRESS.getActive() || starting || migrating || permission != null) return;
    UsbObservation observation = observeUsb(this);
    if (!observation.available()) {
      showSdFailure(USB_OBSERVATION_UNAVAILABLE);
      return;
    }
    UsbDevice device = observation.device();
    if (device == null) return;
    String expectedVolume = PhotoStorage.selected(this);
    if (guardedSdTarget(device, expectedVolume) != null) {
      discoverQuickSource(false);
      return;
    }
    connectionFailure = null;
    if (observation.granted()) prepareImport(device, keepOriginals, expectedVolume);
    else {
      try {
        if (quickImportFlow) rememberPendingUsb(device, expectedVolume);
        permission =
            CameraUsb.request(
                this,
                device,
                granted -> {
                  // Consume before renderStatus: rendering also recovers recreated USB requests.
                  pendingUsbPermission = false;
                  permission = null;
                  if (granted && !isFinishing() && !isDestroyed()) {
                    if (quickImportFlow) {
                      resumeUsb = true;
                      continuePendingUsb();
                    } else {
                      UsbObservation currentObservation = observeUsb(this);
                      UsbDevice current = currentObservation.device();
                      if (!currentObservation.available())
                        connectionFailure = USB_OBSERVATION_UNAVAILABLE;
                      else if (current != null
                          && current.getDeviceId() == device.getDeviceId()
                          && current.getDeviceName().equals(device.getDeviceName()))
                        prepareImport(device, keepOriginals, expectedVolume);
                      else connectionFailure = "カメラの接続が変わりました。もう一度操作してください。";
                    }
                  } else {
                    resumeUsb = false;
                    connectionFailure = "USBの使用が許可されませんでした";
                  }
                  renderStatus();
                });
      } catch (RuntimeException failure) {
        pendingUsbPermission = false;
        resumeUsb = false;
        connectionFailure = "USBの使用許可を確認できませんでした";
        renderStatus();
      }
    }
  }

  private void prepareImport(UsbDevice device, boolean keepOriginals, String expectedVolume) {
    if (!expectedVolume.equals(PhotoStorage.selected(this))) {
      connectionFailure = "保存先が変わりました。保存先を確認して取り込み直してください。";
      renderStatus();
      return;
    }
    if (!settings.getBoolean("configured", false)) {
      String[] types = {"JPEG", "RAW", "動画"};
      boolean[] checked = {true, true, true};
      var dialog =
          new GalleryUi.Sheet(this)
              .setTitle("はじめての取り込み")
              .setMultiChoiceItems(types, checked, (d, i, on) -> checked[i] = on)
              .setNegativeButton("あとで", null)
              .setPositiveButton("取り込む", null)
              .create();
      dialog.setOnShowListener(
          d ->
              dialog
                  .getButton(-1)
                  .setOnClickListener(
                      v -> {
                        var kinds = EnumSet.noneOf(MediaTypes.Kind.class);
                        for (int i = 0; i < checked.length; i++)
                          if (checked[i]) kinds.add(MediaTypes.Kind.values()[i]);
                        if (kinds.isEmpty()) return;
                        settings
                            .edit()
                            .putBoolean("configured", true)
                            .putString("initial_kinds", MediaTypes.INSTANCE.kindsToString(kinds))
                            .apply();
                        dialog.dismiss();
                        launch(device, false, expectedVolume);
                      }));
      dialog.show();
      return;
    }
    if (keepOriginals) {
      launch(device, false, expectedVolume);
      return;
    }
    IO.execute(
        () -> {
          Camera camera = null;
          try {
            String model = device.getProductName();
            String serial = device.getSerialNumber();
            if (model != null && serial != null)
              camera = HistoryDb.Companion.get(this).findCamera(model, serial);
          } catch (RuntimeException ignored) {
          }
          boolean deletion =
              camera != null && camera.getDeleteAfterImport() && !camera.getMassStorage();
          runOnUiThread(
              () -> {
                if (isFinishing() || isDestroyed()) return;
                if (deletion)
                  new GalleryUi.Sheet(this)
                      .setTitle("取り込み後にカメラから削除しますか？")
                      .setMessage("今回保存できたファイルをカメラから削除します。カメラ側では元に戻せません。")
                      .setNegativeButton(
                          "削除せず取り込む", (d, w) -> launch(device, false, expectedVolume))
                      .setPositiveButton("取り込んで削除", (d, w) -> launch(device, true, expectedVolume))
                      .show();
                else launch(device, false, expectedVolume);
              });
        });
  }

  private void launch(UsbDevice device, boolean delete, String expectedVolume) {
    if (quickImportFlow && !quickAvailable()) return;
    if (starting || migrating || PROGRESS.getActive()) return;
    if (!expectedVolume.equals(PhotoStorage.selected(this))) {
      connectionFailure = "保存先が変わりました。保存先を確認して取り込み直してください。";
      renderStatus();
      return;
    }
    if (guardedSdTarget(device, expectedVolume) != null) {
      discoverQuickSource(false);
      return;
    }
    if (quickImportFlow) quickRequestId = java.util.UUID.randomUUID().toString();
    starting = true;
    try {
      ImportService.start(
          this, device, null, delete && !quickImportFlow, quickRequestId, expectedVolume);
    } catch (RuntimeException failure) {
      starting = false;
      quickRequestId = null;
      PROGRESS.finish("取り込みを開始できませんでした");
    }
    handler.postDelayed(
        () -> {
          starting = false;
          renderStatus();
        },
        4000);
    renderStatus();
  }

  private String guardedSdTarget(UsbDevice device) {
    return guardedSdTarget(device, PhotoStorage.selected(this));
  }

  private String guardedSdTarget(UsbDevice device, String selected) {
    if (device == null) return null;
    var route =
        CameraCardRouting.route(
            UsbMassStorage.Companion.isMassStorage(device),
            CameraUsb.knownCamera(device),
            !PhotoStorage.PRIMARY.equals(selected));
    return route == CameraCardRouting.Route.MOUNTED_SOURCE ? selected : null;
  }

  private void pickSdTree() {
    UsbObservation observation = observeUsb(this);
    if (!observation.available()) {
      showSdFailure(USB_OBSERVATION_UNAVAILABLE);
      return;
    }
    pickSdTree(
        observedSdTarget(observation, PhotoStorage.selected(this)), null, true, SdStartMode.MANUAL);
  }

  private void pickSdTree(
      String expectedTarget, String kinds, boolean registrationOnly, SdStartMode mode) {
    if (removeMountObserver == null
        || sdPicker != null
        || sdConfirmation != null
        || PROGRESS.getActive()
        || starting
        || migrating
        || submittedSd != null) return;
    sdCtaInput = null;
    Intent intent =
        new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
    sdPicker =
        new SdPicker(
            expectedTarget,
            PhotoStorage.selected(this),
            kinds,
            MountedCameraCard.detachGeneration(),
            registrationOnly,
            SdSourceRegistrations.latest(this),
            mode);
    try {
      startActivityForResult(intent, PICK_SD_TREE);
    } catch (RuntimeException failure) {
      sdPicker = null;
      showSdPermissionStatus("フォルダ選択を開けませんでした。");
    }
  }

  @Override
  protected void onActivityResult(int request, int code, Intent data) {
    super.onActivityResult(request, code, data);
    if (request == PICK_SD_TREE) {
      SdPicker picker = sdPicker;
      sdPicker = null;
      if (picker == null || removeMountObserver == null) return;
      if (code != RESULT_OK || data == null || data.getData() == null) {
        quickCancelled();
        return;
      }
      if ((data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) {
        showSdFailure("フォルダの読み取りが許可されませんでした。");
        return;
      }
      confirmSdSource(
          new SdStart(
              data.getData(),
              picker.target(),
              picker.destination(),
              picker.kinds(),
              picker.generation(),
              true,
              picker.previousRegistration()),
          picker.registrationOnly(),
          picker.mode());
      return;
    }
    if (request != PICK_DB || code != RESULT_OK || data == null || data.getData() == null) return;
    var document = data.getData();
    String busy = "取り込みが終わってから、もう一度ファイルを選んでください";
    migrating = true;
    setText(migrationResult, "記録を読み込んでいます");
    renderStatus();
    if (!enqueueCameraIo(
        () -> {
          String message;
          var lock = CameraImportGate.lock;
          if (!lock.tryLock()) {
            message = busy;
          } else {
            try {
              var migration =
                  CameraSyncHistoryMigration.mergeDocument(
                      this, document, HistoryDb.Companion.get(this).getWritableDatabase());
              if (migration.camerasAdded() > 0)
                settings.edit().putBoolean("configured", true).apply();
              message =
                  migration.importsAdded() > 0 || migration.camerasAdded() > 0
                      ? migration.camerasAdded()
                          + "台の設定と"
                          + migration.importsAdded()
                          + "件の記録を引き継ぎました"
                      : "新しい設定や記録はありませんでした";
            } catch (IOException | RuntimeException failure) {
              message = "記録を読み込めませんでした。設定と履歴は変わっていません";
            } finally {
              lock.unlock();
            }
          }
          String outcome = message;
          runOnUiThread(
              () -> {
                if (isFinishing() || isDestroyed()) return;
                migrating = false;
                setText(migrationResult, outcome);
                loadCameras();
                renderStatus();
              });
        })) {
      migrating = false;
      setText(migrationResult, busy);
      renderStatus();
    }
  }

  private boolean enqueueCameraIo(Runnable operation) {
    var admission = CameraImportGate.tryAdmit();
    return admission != null && CameraOperationTask.executeAdmitted(IO, admission, operation);
  }

  private String photoPermission() {
    return Build.VERSION.SDK_INT >= 33
        ? Manifest.permission.READ_MEDIA_IMAGES
        : Manifest.permission.READ_EXTERNAL_STORAGE;
  }

  private boolean ensureSdPermissions() {
    boolean photos = checkSelfPermission(photoPermission()) == PackageManager.PERMISSION_GRANTED;
    boolean originals =
        checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION)
            == PackageManager.PERMISSION_GRANTED;
    if (photos && originals) return true;
    showSdPermissionStatus(
        photos
            ? "オリジナルをそのまま保存するため、写真の位置情報へのアクセスを許可してください。許可後にもう一度操作してください。"
            : "写真すべてと写真の位置情報へのアクセスを許可してください。選択した写真のみでは取り込めません。許可後にもう一度操作してください。");
    java.util.ArrayList<String> permissions = new java.util.ArrayList<>();
    if (!photos) {
      permissions.add(photoPermission());
      if (Build.VERSION.SDK_INT >= 34)
        permissions.add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
    }
    if (!originals) permissions.add(Manifest.permission.ACCESS_MEDIA_LOCATION);
    requestPermissions(permissions.toArray(new String[0]), 406);
    return false;
  }

  @Override
  public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
    super.onRequestPermissionsResult(request, permissions, results);
    if (request != 406) return;
    if (checkSelfPermission(photoPermission()) != PackageManager.PERMISSION_GRANTED) {
      rejectPendingSdStart();
      showSdPermissionStatus("写真すべてへのアクセスが必要です。再度許可するか、アプリの権限設定を確認してください。");
    } else if (checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION)
        != PackageManager.PERMISSION_GRANTED) {
      rejectPendingSdStart();
      showSdPermissionStatus("オリジナルの保存には写真の位置情報へのアクセスが必要です。再度操作するか、アプリの権限設定を確認してください。");
    } else {
      showSdPermissionStatus("写真のオリジナルへのアクセスを許可しました。");
      if (pendingSdPermission) {
        resumeSd = true;
        if (quickResumed) resumeSdStart();
      }
    }
    pendingSdPermission = false;
  }

  void renderSdReprobe(SdUsbReprobeController.Display display) {
    sdReprobeDisplay = display;
    setText(sdReprobeStatus, display.message());
    sdReprobeStatus.setVisibility(display.message().isEmpty() ? View.GONE : View.VISIBLE);
    sdReprobeProgress.setVisibility(display.busy() ? View.VISIBLE : View.GONE);
    renderStatus();
  }

  private void discardSdStatusForReprobe() {
    cancelSdStatusLoad();
    discoveringUnboundSource = false;
    if (sourceCheck.cancel()) {
      cancelSdVerificationTrace();
      starting = false;
    }
    rejectPendingSdStart();
    sdSourceState = null;
    setSdSourceStatus("");
    sdChecking.setVisibility(View.GONE);
    updateSdStartLabel();
  }

  private void refreshSdAfterReprobe() {
    if (quickAvailable() && !starting && sdPicker == null && sdConfirmation == null)
      refreshSdSource();
  }

  void renderSdSource(CameraQuickImportSources.SdState state) {
    sdSourceState = state;
    setSdSourceStatus(state.message);
    updateSdStartLabel();
    sdChecking.setVisibility(
        state == CameraQuickImportSources.SdState.CHECKING ? View.VISIBLE : View.GONE);
  }

  private void updateSdStartLabel() {
    setText(
        sdStart,
        sdSourceState == CameraQuickImportSources.SdState.AMBIGUOUS ? "取り込み元を選ぶ" : "SDカードから取り込む");
  }

  private void cancelSdStatusLoad() {
    if (sdStatusCancellation != null) sdStatusCancellation.cancel();
    sdStatusCancellation = null;
    if (sdStatusIdleListener != null)
      CameraImportGate.removeBackgroundIdleListener(sdStatusIdleListener);
    sdStatusIdleListener = null;
  }

  private void refreshSdSource() {
    if (removeMountObserver == null || !usbObservation.available()) return;
    cancelSdStatusLoad();
    var cancellation = new android.os.CancellationSignal();
    sdStatusCancellation = cancellation;
    Runnable backgroundIdle = () -> handler.post(() -> refreshSdAfterBackground(cancellation));
    sdStatusIdleListener = backgroundIdle;
    renderSdSource(CameraQuickImportSources.SdState.CHECKING);
    Runnable timeout =
        () -> {
          if (sdStatusCancellation != cancellation) return;
          cancelSdStatusLoad();
          renderSdSource(CameraQuickImportSources.SdState.FOLDER_UNAVAILABLE);
        };
    handler.postDelayed(timeout, 3000);
    try {
      SOURCE_STATUS_IO.execute(
          () -> {
            CameraQuickImportSources.SdSource source;
            try (var read =
                CameraImportGate.tryBeginPassiveMetadataRead(
                    cancellation::isCanceled, backgroundIdle)) {
              source =
                  read == null
                      ? null
                      : CameraQuickImportSources.inspectSd(getApplicationContext(), cancellation);
            } catch (android.os.OperationCanceledException stopped) {
              DiagnosticLog.exception("camera.sd_status", "cancelled", stopped);
              return;
            } catch (RuntimeException failure) {
              DiagnosticLog.exception("camera.sd_status", "failed", failure);
              handler.post(timeout);
              return;
            }
            handler.post(
                () -> {
                  handler.removeCallbacks(timeout);
                  if (sdStatusCancellation != cancellation || isFinishing() || isDestroyed())
                    return;
                  if (source != null) {
                    cancelSdStatusLoad();
                    renderSdSource(CameraQuickImportSources.recheckSd(this, source).state());
                    return;
                  }
                  renderSdSource(CameraQuickImportSources.SdState.BUSY);
                });
          });
    } catch (java.util.concurrent.RejectedExecutionException busy) {
      DiagnosticLog.exception("camera.sd_status", "busy", busy);
      handler.removeCallbacks(timeout);
      renderSdSource(CameraQuickImportSources.SdState.BUSY);
      cancelSdStatusLoad();
    }
  }

  private void refreshSdAfterBackground(android.os.CancellationSignal cancellation) {
    if (sdStatusCancellation != cancellation) return;
    cancelSdStatusLoad();
    if (quickAvailable()
        && !starting
        && !sdReprobe.busy()
        && sdPicker == null
        && sdConfirmation == null
        && pendingSdStart == null) refreshSdSource();
  }

  private void onSdMountChange(MountedCameraCard.MountChange change) {
    if (change.detached()) {
      boolean checkingInsertion = Environment.MEDIA_CHECKING.equals(change.state());
      if (!checkingInsertion) cancelSdOpenRecheck();
      if (activeSdOpenLookup != null
          && (!checkingInsertion || activeSdOpenLookup.restored() != null)) {
        activeSdOpenLookup = null;
        discoveringUnboundSource = false;
      }
      boolean pending =
          sdConfirmation != null
              || pendingSdStart != null
              || sdPicker != null
              || sourceCheck.isPending() && !discoveringUnboundSource
              || submittedSd != null;
      abandonSdSubmission();
      if (sdConfirmation != null) sdConfirmation.dismiss();
      if (sdPicker != null) {
        sdPicker = null;
        finishActivity(PICK_SD_TREE);
      }
      // An unbound discovery has no captured source to invalidate. It takes the real mount
      // generation after the lower-priority USB session closes, then validates it normally.
      if (!discoveringUnboundSource && sourceCheck.cancel()) {
        cancelSdVerificationTrace();
        starting = false;
      }
      rejectPendingSdStart();
      if (pending) showSdFailure("カードの接続が変わりました。取り込み元を確認してください。");
    }
    handler.removeCallbacks(refreshAfterMountChange);
    handler.post(refreshAfterMountChange);
  }

  private void setSdSourceStatus(String message) {
    int visibility = message.isEmpty() ? View.GONE : View.VISIBLE;
    setText(sdStatus, message);
    sdStatus.setVisibility(visibility);
    setText(sdSettingsStatus, message);
    sdSettingsStatus.setVisibility(visibility);
  }

  private void showSdPermissionStatus(String message) {
    cancelSdStatusLoad();
    sdChecking.setVisibility(View.GONE);
    setSdSourceStatus(message);
    sdStatus.post(
        () -> {
          if (!isFinishing() && !isDestroyed())
            sdStatus.requestRectangleOnScreen(
                new android.graphics.Rect(0, 0, sdStatus.getWidth(), sdStatus.getHeight()), true);
        });
  }

  private void rejectPendingSdStart() {
    if (pendingSdStart != null)
      SdImportLatency.end(pendingSdStart.latency(), SdImportLatency.End.REJECTED, 0);
    clearPendingSdStart();
  }

  private void clearPendingSdStart() {
    pendingSdStart = null;
    pendingSdPermission = false;
    resumeSd = false;
  }

  private void resumeSdStart() {
    SdStart request = pendingSdStart;
    clearPendingSdStart();
    if (request != null) requestSdStart(request);
  }

  private void startSd() {
    startSd(SdStartMode.MANUAL);
  }

  private void startSd(SdStartMode mode) {
    if (!canStartSourceAction() || !sdObserversReady()) return;
    sdCtaInput = mode == SdStartMode.MANUAL ? SdImportLatency.input() : null;
    discoverQuickSource(true, null, mode);
  }

  private String requestedUsbKinds(UsbDevice device) {
    String configured = configuredUsbKinds(device);
    return configured == null
        ? settings.getString("initial_kinds", SdManualFormats.DEFAULT_KINDS)
        : configured;
  }

  private String configuredUsbKinds(UsbDevice device) {
    if (device != null)
      try {
        if (CameraUsb.hasPermission(this, device)) {
          String model = device.getProductName();
          String serial = device.getSerialNumber();
          Camera camera =
              HistoryDb.Companion.get(this)
                  .findCamera(model == null ? "USB Camera" : model, serial == null ? "" : serial);
          if (camera != null) return MediaTypes.INSTANCE.kindsToString(camera.getDefaultKinds());
        }
      } catch (RuntimeException unavailable) {
      }
    return null;
  }

  private boolean stillSelected(SdStart request) {
    return selectionContextMatches(request)
        && (request.picked()
            || CameraQuickImportSources.matchesRegisteredSelection(this, request.tree()));
  }

  private boolean selectionContextMatches(SdStart request) {
    return matchesSelection(
        request,
        PhotoStorage.selected(this),
        MountedCameraCard.detachGeneration(),
        request.picked() ? SdSourceRegistrations.latest(this) : null);
  }

  static boolean matchesSelection(
      SdStart request, String destination, long generation, String registration) {
    return request.generation() == generation
        && request.destination() != null
        && request.destination().equals(destination)
        && (!request.picked()
            || java.util.Objects.equals(request.previousRegistration(), registration));
  }

  static final String PICKED_FOLDER_UNAVAILABLE = "選んだフォルダを確認できません。接続を確認するか、フォルダを選び直してください。";

  record SdLocation(String sourceVolume, String summary) {}

  interface SdSourceProbe {
    SdLocation verify(SdStart request, android.os.CancellationSignal cancellation)
        throws IOException;
  }

  SdSourceProbe sdSourceProbe = this::verifySdSource;

  private SdLocation verifySdSource(SdStart request, android.os.CancellationSignal cancellation)
      throws IOException {
    String source;
    if (request.target() != null) {
      source =
          MountedCameraCard.requireDistinctSource(
              this,
              request.tree(),
              request.target(),
              PhotoStorage.selected(this),
              !request.picked(),
              cancellation::isCanceled);
    } else {
      source =
          request.picked()
              ? MountedCameraCard.requireRemovableSource(
                  this, request.tree(), request.destination())
              : SdSourceRegistrations.mountedVolume(this, request.tree());
      if (MountedCameraCard.isSameMountedCard(this, request.tree(), request.destination())
          || MountedCameraCard.isUnmountedRemovableTree(this, request.tree())
          || !CameraDocumentSource.isReachableDirectory(
              getContentResolver(), request.tree(), cancellation::isCanceled)) {
        return null;
      }
    }
    return new SdLocation(
        source,
        "取り込み元　"
            + (source == null ? "選んだSDカード" : exactCardLabel(source))
            + "\n保存先　"
            + exactCardLabel(request.destination()));
  }

  void confirmSdSource(SdStart request, boolean registrationOnly) {
    confirmSdSource(request, registrationOnly, SdStartMode.MANUAL);
  }

  void confirmSdSource(SdStart request, boolean registrationOnly, SdStartMode mode) {
    if (sdConfirmation != null) return;
    verifySdSourceAsync(
        request,
        mode,
        registrationOnly,
        location -> {
          connectionFailure = null;
          renderSdSource(CameraQuickImportSources.SdState.READY);
          renderStatus();
          if (registrationOnly) {
            confirmSdRegistration(request, location.summary());
            return;
          }
          String saved = SdManualFormats.saved(this, request.tree(), request.destination());
          SdStart selected = saved == null ? request : request.withKinds(saved, false);
          if (saved != null && mode == SdStartMode.MANUAL && !request.picked()) {
            requestSdStart(acceptedSdButton(selected));
          } else if (saved == null || mode != SdStartMode.ATTACH || request.picked()) {
            sdCtaInput = null;
            confirmSdKinds(selected, location.summary());
          }
          // A remembered USB attachment opens the screen. The user starts from its SD button.
        });
  }

  private void verifySdSourceAsync(
      SdStart request,
      SdStartMode reselectMode,
      boolean registrationOnly,
      java.util.function.Consumer<SdLocation> onVerified) {
    if (removeMountObserver == null
        || PROGRESS.getActive()
        || starting
        || migrating
        || sourceCheck.isPending()
        || submittedSd != null) {
      SdImportLatency.end(request.latency(), SdImportLatency.End.REJECTED, 0);
      return;
    }
    if (!CameraDocumentSource.isImportTree(request.tree(), !request.picked())) {
      SdImportLatency.end(request.latency(), SdImportLatency.End.REJECTED, 0);
      showSdFailure("取り込み元のSDカードのDCIMフォルダを選んでください。");
      return;
    }
    var reservation = CameraImportGate.tryReservePreparation();
    if (reservation == null) {
      SdImportLatency.end(request.latency(), SdImportLatency.End.REJECTED, 0);
      showSdFailure(registrationOnly ? SD_REGISTRATION_NOT_SAVED : IMPORT_NOT_STARTED);
      return;
    }
    sdVerifyingLatency = request.latency();
    starting = true;
    cancelSdStatusLoad();
    renderSdSource(CameraQuickImportSources.SdState.CHECKING);
    renderStatus();
    sourceCheck.startAdmitted(
        reservation,
        cancellation ->
            stillSelected(request)
                ? probeSdSource(request, reselectMode, cancellation)
                : new SdProbeResult(null, "カードの接続または保存先が変わりました。取り込み元を確認してください。", false),
        result -> {
          sdVerifyingLatency = null;
          starting = false;
          if (isFinishing() || isDestroyed()) return;
          if (!stillSelected(request)) {
            SdImportLatency.expectedDestination(request.latency(), null);
            SdImportLatency.end(request.latency(), SdImportLatency.End.REJECTED, 0);
            showSdFailure("カードの接続または保存先が変わりました。取り込み元を確認してください。");
          } else if (result.location() == null) {
            SdImportLatency.end(request.latency(), SdImportLatency.End.REJECTED, 0);
            showSdFailure(result.failure());
            if (result.chooseAgain())
              pickSdTree(request.target(), request.kinds(), false, reselectMode);
          } else {
            onVerified.accept(result.location());
          }
        },
        () -> {
          sdVerifyingLatency = null;
          starting = false;
          SdImportLatency.end(request.latency(), SdImportLatency.End.REJECTED, 0);
          showSdFailure("取り込み元のフォルダを確認できません。接続とフォルダを確認してください。");
        },
        busy -> {
          DiagnosticLog.exception("camera.sd_verify", "busy", busy);
          sdVerifyingLatency = null;
          starting = false;
          SdImportLatency.end(request.latency(), SdImportLatency.End.REJECTED, 0);
          showSdFailure(registrationOnly ? SD_REGISTRATION_NOT_SAVED : IMPORT_NOT_STARTED);
        });
  }

  private record SdProbeResult(SdLocation location, String failure, boolean chooseAgain) {}

  private SdProbeResult probeSdSource(
      SdStart request, SdStartMode reselectMode, android.os.CancellationSignal cancellation) {
    String failure =
        request.picked()
            ? PICKED_FOLDER_UNAVAILABLE
            : CameraQuickImportSources.SdState.FOLDER_UNAVAILABLE.message;
    try {
      return new SdProbeResult(sdSourceProbe.verify(request, cancellation), failure, false);
    } catch (MountedCameraCard.Unavailable unavailable) {
      DiagnosticLog.exception("camera.sd_verify", "unavailable", unavailable);
      return new SdProbeResult(
          null,
          unavailable.getMessage(),
          reselectMode != null && unavailable.canReselect() && !request.picked());
    } catch (IOException | RuntimeException unavailable) {
      DiagnosticLog.exception(
          "camera.sd_verify", cancellation.isCanceled() ? "cancelled" : "failed", unavailable);
      return new SdProbeResult(null, failure, false);
    }
  }

  private void showSdConfirmation(androidx.appcompat.app.AlertDialog dialog) {
    sdConfirmation = dialog;
    dialog.setOnCancelListener(ignored -> refreshSdSource());
    dialog.setOnDismissListener(
        ignored -> {
          if (sdConfirmation == dialog) {
            sdConfirmation = null;
            renderStatus();
          }
        });
    dialog.show();
  }

  private String sdAutoRegistrationNotice(boolean registering) {
    return registering && settings.getBoolean("sd_auto", false) ? "\n登録後は、カード接続時の自動取り込みに使います。" : "";
  }

  private void confirmSdRegistration(SdStart request, String locations) {
    showSdConfirmation(
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("取り込み元を登録")
            .setMessage(locations + sdAutoRegistrationNotice(true))
            .setNegativeButton("キャンセル", (dialog, which) -> refreshSdSource())
            .setPositiveButton(
                "登録する",
                (dialog, which) -> {
                  dialog.dismiss();
                  confirmPickedSubmission(request, true);
                })
            .create());
  }

  private void confirmPickedSubmission(SdStart request, boolean registrationOnly) {
    if (PROGRESS.getActive()) {
      showSdFailure("別の取り込みが実行中です。処理が終わってからやり直してください。");
      return;
    }
    verifySdSourceAsync(
        request,
        null,
        registrationOnly,
        ignored -> {
          markSdSourceVerified(request);
          submitSd(request, registrationOnly);
        });
  }

  private void abandonSdSubmission() {
    if (submittedSd != null) submittedSd.cancel();
    submittedSd = null;
  }

  private String exactCardLabel(String volume) {
    String label = PhotoStorage.label(this, volume);
    String id = volume.toUpperCase(Locale.ROOT);
    return label.toUpperCase(Locale.ROOT).contains(id) ? label : label + "（" + id + "）";
  }

  void confirmSdKinds(SdStart request, String locations) {
    var requested =
        MediaTypes.INSTANCE.kindsFromString(
            request.kinds() == null ? SdManualFormats.DEFAULT_KINDS : request.kinds());
    var scroll = new ScrollView(this);
    var content = new LinearLayout(this);
    content.setOrientation(LinearLayout.VERTICAL);
    content.setPadding(dp(24), 0, dp(24), 0);
    scroll.addView(content);
    content.addView(
        text(locations + sdAutoRegistrationNotice(request.picked()), 14, GalleryUi.TEXT));
    var formats = new EnumMap<MediaTypes.Kind, MaterialCheckBox>(MediaTypes.Kind.class);
    for (var kind : MediaTypes.Kind.values()) {
      var option = new MaterialCheckBox(this);
      option.setText(kind == MediaTypes.Kind.VIDEO ? "動画" : kind.name());
      option.setMinHeight(dp(48));
      option.setChecked(requested.contains(kind));
      content.addView(option);
      formats.put(kind, option);
    }
    var photoRoute = text("写真は内部ストレージに取り込んだあと、保存先へ転送します。", 14, GalleryUi.TEXT);
    var videoRoute = text("動画は保存先へ直接書き込みます。", 14, GalleryUi.TEXT);
    content.addView(photoRoute);
    content.addView(videoRoute);
    boolean externalDestination = !PhotoStorage.PRIMARY.equals(request.destination());
    var dialog =
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("SDカードから取り込む")
            .setView(scroll)
            .setNegativeButton("キャンセル", (ignored, which) -> refreshSdSource())
            .setPositiveButton("取り込む", null)
            .create();
    dialog.setOnShowListener(
        unused -> {
          Button confirm = dialog.getButton(-1);
          Runnable refresh =
              () -> {
                boolean photos =
                    formats.get(MediaTypes.Kind.JPEG).isChecked()
                        || formats.get(MediaTypes.Kind.RAW).isChecked();
                boolean video = formats.get(MediaTypes.Kind.VIDEO).isChecked();
                confirm.setEnabled(photos || video);
                photoRoute.setVisibility(externalDestination && photos ? View.VISIBLE : View.GONE);
                videoRoute.setVisibility(externalDestination && video ? View.VISIBLE : View.GONE);
              };
          for (var option : formats.values()) {
            option.setOnCheckedChangeListener((button, enabled) -> refresh.run());
          }
          refresh.run();
          confirm.setOnClickListener(
              button -> {
                var selected = EnumSet.noneOf(MediaTypes.Kind.class);
                formats.forEach(
                    (kind, option) -> {
                      if (option.isChecked()) selected.add(kind);
                    });
                if (selected.isEmpty()) return;
                var latency =
                    SdImportLatency.accept(
                        SdImportLatency.input(), SdImportLatency.Action.FORMAT_CONFIRMATION);
                dialog.dismiss();
                requestSdStart(
                    request
                        .withKinds(MediaTypes.INSTANCE.kindsToString(selected), true)
                        .withLatency(latency));
              });
        });
    showSdConfirmation(dialog);
  }

  private SdStart acceptedSdButton(SdStart request) {
    var latency = SdImportLatency.accept(sdCtaInput, SdImportLatency.Action.REMEMBERED_SD);
    sdCtaInput = null;
    SdStart accepted = request.withLatency(latency);
    markSdSourceVerified(accepted);
    return accepted;
  }

  private static void markSdSourceVerified(SdStart request) {
    SdImportLatency.expectedDestination(request.latency(), request.destination());
    SdImportLatency.stage(request.latency(), SdImportLatency.Stage.SOURCE_VERIFIED);
  }

  private void cancelSdVerificationTrace() {
    SdImportLatency.end(sdVerifyingLatency, SdImportLatency.End.CANCELLED, 0);
    sdVerifyingLatency = null;
  }

  private void endSdCta(SdImportLatency.End end) {
    var attempt = SdImportLatency.accept(sdCtaInput, SdImportLatency.Action.SD_BUTTON);
    sdCtaInput = null;
    SdImportLatency.end(attempt, end, 0);
  }

  private void showSdFailure(String message) {
    OperationBreadcrumbs.failure(Phase.CAMERA_SD_IMPORT, Result.UNAVAILABLE);
    endSdCta(SdImportLatency.End.REJECTED);
    connectionFailure = message;
    showSdPermissionStatus(message);
    renderStatus();
  }

  private void requestSdStart(SdStart request) {
    if (removeMountObserver == null || PROGRESS.getActive() || starting || migrating) {
      SdImportLatency.end(request.latency(), SdImportLatency.End.REJECTED, 0);
      return;
    }
    if (!selectionContextMatches(request)) {
      SdImportLatency.expectedDestination(request.latency(), null);
      SdImportLatency.end(request.latency(), SdImportLatency.End.REJECTED, 0);
      clearPendingSdStart();
      showSdFailure("カードの接続または保存先が変わりました。取り込み元を確認してください。");
      return;
    }
    if (!request.picked()
        && !CameraQuickImportSources.matchesRegisteredSelection(this, request.tree())) {
      SdImportLatency.end(request.latency(), SdImportLatency.End.REJECTED, 0);
      clearPendingSdStart();
      showSdFailure("取り込むSDカードのフォルダを選んでください。");
      pickSdTree(
          request.target(),
          request.kinds(),
          false,
          request.rememberFormats() ? SdStartMode.REVIEW_FORMATS : SdStartMode.MANUAL);
      return;
    }
    pendingSdStart = request;
    pendingSdPermission = true;
    if (!ensureSdPermissions()) return;
    clearPendingSdStart();
    if (request.picked()) confirmPickedSubmission(request, false);
    else {
      markSdSourceVerified(request);
      submitSd(request, false);
    }
  }

  void submitSd(SdStart request, boolean registrationOnly) {
    if (removeMountObserver == null || submittedSd != null || isFinishing() || isDestroyed()) {
      SdImportLatency.end(request.latency(), SdImportLatency.End.REJECTED, 0);
      return;
    }
    if (!stillSelected(request)) {
      SdImportLatency.expectedDestination(request.latency(), null);
      SdImportLatency.end(request.latency(), SdImportLatency.End.REJECTED, 0);
      showSdFailure("カードの接続または保存先が変わりました。取り込み元を確認してください。");
      return;
    }
    SdImportLatency.expectedDestination(request.latency(), request.destination());
    var confirmation =
        new CameraDifferentialService.SdConfirmation(
            request.latency(),
            (reply, failure) -> {
              if (submittedSd != reply || isFinishing() || isDestroyed()) return;
              submittedSd = null;
              if (failure != null) showSdFailure(failure);
              else {
                connectionFailure = null;
                // Acceptance updates the registered source. The progress panel owns operation
                // status.
                refreshSdSource();
                renderStatus();
              }
            });
    submittedSd = confirmation;
    renderSdSource(CameraQuickImportSources.SdState.CHECKING);
    renderStatus();
    try {
      SdImportLatency.stage(request.latency(), SdImportLatency.Stage.SUBMITTED);
      sdSubmission.submit(request, registrationOnly, confirmation);
    } catch (RuntimeException failure) {
      SdImportLatency.end(request.latency(), SdImportLatency.End.FAILED, 0);
      abandonSdSubmission();
      showSdFailure("取り込み元の確認を開始できませんでした。接続を確認してください。");
    }
  }

  private void loadLedgerCounts() {
    IO.execute(
        () -> {
          String counts;
          try {
            CameraImportLedger ledger = CameraImportLedger.get(this);
            counts = "オリジナル " + ledger.contentCount() + "件 · 受領記録 " + ledger.receiptCount() + "件";
          } catch (RuntimeException failure) {
            counts = "共通履歴の件数を確認できませんでした";
          }
          String result = counts;
          runOnUiThread(
              () -> {
                if (!isFinishing() && !isDestroyed()) ledgerStatus.setText(result);
              });
        });
  }

  private void loadCameras() {
    IO.execute(
        () -> {
          List<Camera> rows;
          try {
            rows = HistoryDb.Companion.get(this).listCameras();
          } catch (RuntimeException failure) {
            rows = List.of();
          }
          List<Camera> snapshot = rows;
          runOnUiThread(
              () -> {
                if (isFinishing() || isDestroyed()) return;
                cameras.removeViews(1, cameras.getChildCount() - 1);
                if (snapshot.isEmpty())
                  cameras.addView(text("カメラごとの設定は、最初の取り込み後に変更できます", 14, GalleryUi.MUTED));
                for (Camera camera : snapshot) {
                  button(
                      cameras,
                      camera.getModel() + " · " + camera.getFolder(),
                      () -> editCamera(camera));
                }
              });
        });
  }

  private void editCamera(Camera camera) {
    if (PROGRESS.getActive() || migrating) return;
    var body = new LinearLayout(this);
    body.setOrientation(LinearLayout.VERTICAL);
    body.setPadding(dp(16), 0, dp(16), 0);
    var folder = new EditText(this);
    folder.setSingleLine(true);
    folder.setHint("端末の保存先フォルダ名");
    folder.setContentDescription("端末の保存先フォルダ名");
    folder.setText(camera.getFolder());
    body.addView(folder);
    var kinds = EnumSet.copyOf(camera.getDefaultKinds());
    for (var kind : MediaTypes.Kind.values()) {
      var item = new android.widget.CheckBox(this);
      item.setText(kind == MediaTypes.Kind.VIDEO ? "動画" : kind.name());
      item.setChecked(kinds.contains(kind));
      item.setMinHeight(dp(48));
      item.setOnCheckedChangeListener(
          (v, checked) -> {
            if (checked) kinds.add(kind);
            else kinds.remove(kind);
          });
      body.addView(item);
    }
    var deletion = new MaterialSwitch(this);
    deletion.setText("手動取り込み後にカメラから削除する");
    deletion.setMinHeight(dp(48));
    deletion.setChecked(!camera.getMassStorage() && camera.getDeleteAfterImport());
    deletion.setEnabled(!camera.getMassStorage());
    body.addView(deletion);
    deletion.setOnCheckedChangeListener(
        (v, enabled) -> {
          if (!enabled || camera.getDeleteAfterImport()) return;
          var confirm =
              new GalleryUi.Sheet(this)
                  .setTitle("カメラ側の削除を有効にしますか？")
                  .setMessage("自動取り込みでは削除しません。手動取り込みの前に、もう一度確認します。")
                  .setNegativeButton("キャンセル", (d, w) -> deletion.setChecked(false))
                  .setPositiveButton("有効にする", null)
                  .create();
          confirm.setOnCancelListener(d -> deletion.setChecked(false));
          confirm.show();
        });
    var dialog =
        new GalleryUi.Sheet(this)
            .setTitle(camera.getModel())
            .setView(body)
            .setNegativeButton("キャンセル", null)
            .setNeutralButton("履歴を消去", (d, w) -> confirmReset(camera))
            .setPositiveButton("保存", null)
            .create();
    dialog.setOnShowListener(
        d ->
            dialog
                .getButton(-1)
                .setOnClickListener(
                    v -> {
                      if (kinds.isEmpty()) return;
                      Camera updated =
                          new Camera(
                              camera.getModel(),
                              camera.getSerial(),
                              ImportService.Companion.sanitizeFolder(folder.getText().toString()),
                              deletion.isChecked(),
                              kinds,
                              camera.getMassStorage());
                      dialog.dismiss();
                      if (!enqueueCameraIo(
                          () -> {
                            var lock = CameraImportGate.lock;
                            if (!lock.tryLock()) return;
                            try {
                              HistoryDb.Companion.get(this).saveCamera(updated);
                            } catch (RuntimeException failure) {
                              runOnUiThread(() -> setText(migrationResult, "設定を保存できませんでした"));
                            } finally {
                              lock.unlock();
                            }
                            loadCameras();
                          })) setText(migrationResult, "取り込みの完了後にもう一度お試しください");
                    }));
    dialog.show();
  }

  private void confirmReset(Camera camera) {
    new GalleryUi.Sheet(this)
        .setTitle("このカメラの取り込み履歴を消去しますか？")
        .setMessage("端末にある写真は残ります。次回は保存済みファイルを確認しながら取り込みます。")
        .setNegativeButton("キャンセル", null)
        .setPositiveButton(
            "履歴を消去",
            (d, w) -> {
              if (!enqueueCameraIo(
                  () -> {
                    var lock = CameraImportGate.lock;
                    if (!lock.tryLock()) {
                      runOnUiThread(() -> setText(migrationResult, "取り込みの完了後にもう一度お試しください"));
                      return;
                    }
                    try {
                      HistoryDb.Companion.get(this)
                          .resetHistory(camera.getModel(), camera.getSerial());
                      runOnUiThread(() -> setText(migrationResult, "取り込み履歴を消去しました"));
                    } catch (RuntimeException failure) {
                      runOnUiThread(() -> setText(migrationResult, "取り込み履歴を消去できませんでした"));
                    } finally {
                      lock.unlock();
                    }
                  })) setText(migrationResult, "取り込みの完了後にもう一度お試しください");
            })
        .show();
  }

  private LinearLayout card(LinearLayout parent, String name) {
    var card = new LinearLayout(this);
    card.setOrientation(LinearLayout.VERTICAL);
    var bg = new GradientDrawable();
    bg.setColor(GalleryUi.PANEL);
    bg.setCornerRadius(dp(20));
    card.setBackground(bg);
    card.setPadding(dp(16), dp(12), dp(16), dp(12));
    var lp = new LinearLayout.LayoutParams(-1, -2);
    lp.topMargin = dp(12);
    parent.addView(card, lp);
    var header = text(name, 16, GalleryUi.TEXT);
    header.setTypeface(null, Typeface.BOLD);
    header.setAccessibilityHeading(true);
    card.addView(header);
    return card;
  }

  private TextView status(LinearLayout parent) {
    TextView status = text("", 14, GalleryUi.MUTED);
    status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    parent.addView(status);
    return status;
  }

  private Button button(LinearLayout parent, String label, Runnable click) {
    Button button = MaterialUi.button(this);
    button.setAllCaps(false);
    button.setText(label);
    button.setMinHeight(dp(48));
    button.setOnClickListener(v -> click.run());
    parent.addView(button, new LinearLayout.LayoutParams(-1, -2));
    return button;
  }

  private TextView text(String label, int size, int color) {
    var view = new TextView(this);
    view.setText(label);
    view.setTextSize(size);
    view.setTextColor(color);
    return view;
  }

  private static void setText(TextView view, String label) {
    if (!android.text.TextUtils.equals(view.getText(), label)) view.setText(label);
  }

  private int dp(int value) {
    return Math.round(value * getResources().getDisplayMetrics().density);
  }
}
