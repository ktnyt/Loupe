package jp.nano.rawgallery.camera;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.*;
import android.net.wifi.*;
import android.os.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import jp.nano.rawgallery.CameraImportActivity;
import jp.nano.rawgallery.ImportHistoryGuard;
import jp.nano.rawgallery.OperationBreadcrumbs;
import jp.nano.rawgallery.OperationBreadcrumbs.Phase;
import jp.nano.rawgallery.OperationBreadcrumbs.Result;
import jp.nano.rawgallery.PhotoStorage;
import jp.nano.rawgallery.SdImportLatency;
import jp.nano.rawgallery.SdImportTrace;
import jp.nano.rawgallery.StagedPhotoTransfer;

/** Read-only Wi-Fi and mounted SD imports, serialized with the existing USB importer. */
public final class CameraDifferentialService extends Service {
  private static final String WIFI = "wifi",
      PAIRED = "paired",
      SD = "sd",
      WATCH = "watch",
      CHANNEL = "camera-differential";
  private static final String CONFIRMED_SD = "confirmed-sd";
  private static final String SD_FROM_SCREEN = "sd_from_screen";
  private static final String BUSY = "別の取り込みが実行中です。処理が終わってからやり直してください。";
  private static final String SD_INDEX_RETRY = "SDカードを接続したまま、Androidへの登録を待ってから、もう一度取り込んでください。";
  private static final String SOURCE_CHANGED = "カードの接続または保存先が変わりました。取り込み元を確認してください。";
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private volatile boolean running, destroyed;
  private int lastStartId;
  private volatile CameraPairedSession pairedSession;
  private CameraImportMetrics runMetrics;
  private SdImportWake sdWake;
  private AutomaticSdImport completedAutomaticSd;
  private static volatile FailedReader failedReader;

  record FailedReader(Uri tree, long generation) {
    boolean recovered(Uri source, long currentGeneration, int saved) {
      return saved > 0 && generation == currentGeneration && tree.equals(source);
    }
  }

  public static boolean sdReaderRecheckRequired() {
    FailedReader failure = failedReader;
    return failure != null && failure.generation == MountedCameraCard.detachGeneration();
  }

  public static void clearSdReaderRecheck() {
    failedReader = null;
  }

  private record AutomaticSdImport(Uri tree, String destination, long generation) {}

  private final CameraRegisteredQueue registeredQueue = new CameraRegisteredQueue();
  private ConnectivityManager.NetworkCallback networkCallback;
  private BroadcastReceiver mediaReceiver;
  private static volatile boolean watchingSdMounts;

  static boolean isWatchingSdMounts() {
    return watchingSdMounts && MountedCameraCard.isObserving();
  }

  private final BooleanSupplier cancelled =
      () -> destroyed || ImportProgress.INSTANCE.getStopRequested();

  public static void startWifi(Context c, boolean verifyAll) {
    start(
        c,
        new Intent(c, CameraDifferentialService.class)
            .setAction(WIFI)
            .putExtra("verify", verifyAll));
  }

  public static void startRegistered(Context c, String profileId, boolean verifyAll) {
    start(
        c,
        new Intent(c, CameraDifferentialService.class)
            .setAction(PAIRED)
            .putExtra("profile_id", profileId)
            .putExtra("verify", verifyAll));
  }

  private static final String EXPECTED_CARD = "sd_expected_destination", SD_KINDS = "sd_kinds";
  private static final String SD_GENERATION = "sd_detach_generation",
      SD_DESTINATION = "sd_confirmed_destination";

  private static final String SD_CONFIRMATION = "sd_local_confirmation";
  private static final String SD_PICKED = "sd_picked_tree", SD_REGISTER_ONLY = "sd_register_only";
  private static final String SD_PRIOR_TREE = "sd_prior_tree";
  private static final String SD_REMEMBER_FORMATS = "sd_remember_formats";

  /** A one-shot authorization carried only to the non-exported service in this process. */
  public static final class SdConfirmation extends Binder {
    private enum State {
      OPEN,
      CLAIMED,
      CANCELLED,
      FINISHED
    }

    private final java.util.concurrent.atomic.AtomicReference<State> state =
        new java.util.concurrent.atomic.AtomicReference<>(State.OPEN);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final java.util.function.BiConsumer<SdConfirmation, String> response;
    private final SdImportLatency.Attempt latency;
    private java.lang.ref.WeakReference<CameraOperationDelivery> pendingDelivery;
    private final CameraOperationTask.Cancellation cancellation =
        new CameraOperationTask.Cancellation();

    public SdConfirmation(java.util.function.BiConsumer<SdConfirmation, String> response) {
      this(null, response);
    }

    public SdConfirmation(
        SdImportLatency.Attempt latency,
        java.util.function.BiConsumer<SdConfirmation, String> response) {
      this.latency = latency;
      this.response = response;
    }

    public void cancel() {
      CameraOperationDelivery delivery;
      synchronized (this) {
        if (!state.compareAndSet(State.OPEN, State.CANCELLED)) return;
        delivery = pendingDelivery == null ? null : pendingDelivery.get();
        pendingDelivery = null;
      }
      SdImportLatency.end(latency, SdImportLatency.End.CANCELLED, 0);
      if (delivery != null) delivery.discardPending();
      cancellation.cancel();
    }

    private synchronized boolean attachDelivery(CameraOperationDelivery delivery) {
      if (!isOpen() || pendingDelivery != null) {
        delivery.discardPending();
        return false;
      }
      pendingDelivery = new java.lang.ref.WeakReference<>(delivery);
      return true;
    }

    boolean isOpen() {
      return state.get() == State.OPEN;
    }

    boolean claim() {
      if (!state.compareAndSet(State.OPEN, State.CLAIMED)) return false;
      SdImportLatency.stage(latency, SdImportLatency.Stage.CLAIMED);
      return true;
    }

    void complete(String failure) {
      State previous = state.getAndSet(State.FINISHED);
      if (previous != State.CANCELLED && previous != State.FINISHED) {
        if (failure != null) SdImportLatency.end(latency, SdImportLatency.End.REJECTED, 0);
        main.post(() -> response.accept(this, failure));
      }
    }
  }

  public static void submitConfirmedSd(
      Context context,
      Uri tree,
      boolean verifyAll,
      String expectedCard,
      String kinds,
      long generation,
      String destination,
      boolean picked,
      boolean registerOnly,
      String priorTree,
      boolean rememberFormats,
      SdConfirmation confirmation) {
    Intent request =
        sdRequest(context, tree, destination, generation)
            .setAction(CONFIRMED_SD)
            .putExtra("verify", verifyAll)
            .putExtra(SD_PICKED, picked)
            .putExtra(SD_REGISTER_ONLY, registerOnly)
            .putExtra(SD_PRIOR_TREE, priorTree)
            .putExtra(SD_REMEMBER_FORMATS, rememberFormats);
    if (expectedCard != null) request.putExtra(EXPECTED_CARD, expectedCard);
    if (kinds != null) request.putExtra(SD_KINDS, kinds);
    Bundle extras = new Bundle();
    extras.putBinder(SD_CONFIRMATION, confirmation);
    request.putExtras(extras);
    CameraImportGate.Admission admission = CameraImportGate.tryAdmit();
    if (admission == null) {
      confirmation.complete(BUSY);
      return;
    }
    var delivery = CameraOperationDelivery.prepare(request, admission, null);
    if (delivery != null && confirmation.attachDelivery(delivery)) {
      if (!delivery.start(context, request)) confirmation.complete(BUSY);
      else if (!registerOnly && !"VIDEO".equals(kinds) && !PhotoStorage.PRIMARY.equals(destination))
        StagedPhotoTransfer.promote(context);
    }
  }

  private static SdConfirmation confirmationOf(Intent request) {
    try {
      Bundle extras = request.getExtras();
      return extras != null
              && extras.getBinder(SD_CONFIRMATION) instanceof SdConfirmation confirmation
          ? confirmation
          : null;
    } catch (BadParcelableException malformed) {
      return null;
    }
  }

  private static Intent sdRequest(Context context, Uri tree, String destination, long generation) {
    return new Intent(context, CameraDifferentialService.class)
        .setAction(SD)
        .setData(tree)
        .putExtra(SD_DESTINATION, destination)
        .putExtra(SD_GENERATION, generation);
  }

  /** Runs the same registered-source import as an automatic mount event. */
  public static boolean startAutomaticSdFromScreen(
      Context context, Uri tree, String destination, long generation) {
    if (!automaticSdEnabled(context)
        || generation != MountedCameraCard.detachGeneration()
        || sdReaderRecheckRequired()) return false;
    CameraImportGate.Admission admission = CameraImportGate.tryAdmit();
    if (admission == null) return false;
    try {
      return CameraOperationDelivery.submit(
          context,
          sdRequest(context, tree, destination, generation).putExtra(SD_FROM_SCREEN, true),
          admission,
          null);
    } catch (IllegalStateException | SecurityException unavailable) {
      return false;
    }
  }

  private static boolean automaticSdEnabled(Context context) {
    return context.getSharedPreferences("camera_import", 0).getBoolean("sd_auto", false);
  }

  public static void updateAuto(Context c) {
    c.startForegroundService(new Intent(c, CameraDifferentialService.class).setAction(WATCH));
  }

  private static void start(Context context, Intent request) {
    CameraImportGate.Admission admission = CameraImportGate.tryAdmit();
    if (admission == null || !CameraOperationDelivery.submit(context, request, admission, null))
      throw new IllegalStateException(BUSY);
  }

  @Override
  public IBinder onBind(Intent i) {
    return null;
  }

  @Override
  public void onCreate() {
    super.onCreate();
    MountedCameraCard.startObserving(this);
    getSystemService(NotificationManager.class)
        .createNotificationChannel(
            new NotificationChannel(CHANNEL, "写真の取り込み", NotificationManager.IMPORTANCE_LOW));
  }

  private PendingIntent progressPendingIntent() {
    Intent intent =
        CameraImportActivity.showProgressIntent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    return PendingIntent.getActivity(
        this, 0, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
  }

  private Notification notification(String text) {
    return new Notification.Builder(this, CHANNEL)
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle("Loupe")
        .setContentText(text)
        .setOngoing(true)
        .setContentIntent(progressPendingIntent())
        .build();
  }

  @Override
  public synchronized int onStartCommand(Intent i, int flags, int id) {
    lastStartId = id;
    CameraOperationDelivery.Request delivery =
        CameraOperationDelivery.claim(i, new ComponentName(this, CameraDifferentialService.class));
    boolean handedOff = false;
    try {
      if (!running) startForeground(781, notification("カメラの接続を待っています"));
      if (delivery != null) {
        handedOff = true;
        enqueue(i, delivery.admission(), false);
      }
      configureWatch();
      if (!watching() && !running) stopSelf(id);
      return START_NOT_STICKY;
    } finally {
      if (delivery != null && !handedOff) delivery.admission().close();
    }
  }

  private boolean watching() {
    android.content.SharedPreferences p = getSharedPreferences("camera_import", 0);
    return p.getBoolean("wifi_auto", false) || p.getBoolean("sd_auto", false);
  }

  private void configureWatch() {
    android.content.SharedPreferences p = getSharedPreferences("camera_import", 0);
    ConnectivityManager cm = getSystemService(ConnectivityManager.class);
    if (p.getBoolean("wifi_auto", false) && networkCallback == null) {
      networkCallback =
          new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network n) {
              enqueue(new Intent().setAction(WIFI));
            }
          };
      cm.registerNetworkCallback(
          new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
          networkCallback);
    } else if (!p.getBoolean("wifi_auto", false) && networkCallback != null) {
      cm.unregisterNetworkCallback(networkCallback);
      networkCallback = null;
    }
    if (p.getBoolean("sd_auto", false) && mediaReceiver == null) {
      mediaReceiver =
          new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent event) {
              String uuid = MountedCameraCard.notifiedVolumeUuid(event);
              String destination = PhotoStorage.selected(context);
              if (SdMountAttribution.suppressAutomaticMount(uuid, destination)) return;
              Uri tree = MountedCameraCard.registeredMountSource(context, uuid, destination);
              if (tree == null || !SdSourceRegistrations.hasReadGrant(context, tree)) return;
              enqueue(sdRequest(context, tree, destination, MountedCameraCard.detachGeneration()));
            }
          };
      IntentFilter f = new IntentFilter(Intent.ACTION_MEDIA_MOUNTED);
      f.addDataScheme("file");
      if (Build.VERSION.SDK_INT >= 33)
        registerReceiver(mediaReceiver, f, Context.RECEIVER_NOT_EXPORTED);
      else registerReceiver(mediaReceiver, f);
      watchingSdMounts = true;
    } else if (!p.getBoolean("sd_auto", false) && mediaReceiver != null) {
      unregisterReceiver(mediaReceiver);
      mediaReceiver = null;
      watchingSdMounts = false;
    }
  }

  private void enqueue(Intent request) {
    CameraImportGate.Admission admission = CameraImportGate.tryAdmit();
    if (admission != null) enqueue(request, admission, false);
  }

  private synchronized void enqueue(
      Intent request, CameraImportGate.Admission admission, boolean continuation) {
    boolean handedOff = false;
    try {
      String action = request.getAction();
      boolean confirmedRequest = CONFIRMED_SD.equals(action);
      boolean sdRequest = confirmedRequest || SD.equals(action);
      SdConfirmation confirmation = confirmedRequest ? confirmationOf(request) : null;
      if (confirmedRequest && (confirmation == null || !confirmation.isOpen())) return;
      if (sdRequest && !MountedCameraCard.isObserving()) {
        if (confirmation != null) confirmation.complete(SdUsbReprobeController.REOPEN_IMPORT);
        return;
      }
      String profile = PAIRED.equals(action) ? request.getStringExtra("profile_id") : null;
      if (!sdRequest && !WIFI.equals(action) && (profile == null || profile.isBlank())) return;
      if (destroyed || running) {
        if (!destroyed && profile != null && !cancelled.getAsBoolean())
          registeredQueue.offer(profile, request.getBooleanExtra("verify", false));
        if (confirmation != null) confirmation.complete(BUSY);
        return;
      }
      if (continuation && cancelled.getAsBoolean()) return;
      String queuedVolume = request.getStringExtra(SD_DESTINATION);
      long sdGeneration = request.getLongExtra(SD_GENERATION, -1);
      if (sdRequest && (request.getData() == null || queuedVolume == null || sdGeneration < 0)) {
        if (confirmation != null) confirmation.complete(SOURCE_CHANGED);
        return;
      }
      String requestedCard = request.getStringExtra(EXPECTED_CARD);
      String pinnedCard =
          requestedCard != null || !sdRequest
              ? requestedCard
              : MountedCameraCard.targetWithGenericReader(this, queuedVolume);
      running = true;
      registeredQueue.started(profile);
      CameraOperationTask task =
          new CameraOperationTask(
              () -> {
                if (confirmation != null) confirmation.cancellation.clear();
                try {
                  boolean acquired =
                      CameraImportOperationGate.runIfAvailable(
                          CameraImportGate.lock,
                          () ->
                              CameraImportGate.tryLockAfterBackground(
                                  () ->
                                      destroyed || confirmation != null && !confirmation.isOpen()),
                          () ->
                              runOwnedRequest(
                                  request,
                                  confirmation,
                                  continuation,
                                  sdRequest,
                                  queuedVolume,
                                  pinnedCard,
                                  sdGeneration));
                  if (!acquired) {
                    OperationBreadcrumbs.record(Phase.CAMERA_ADMISSION, Result.BUSY);
                    if (confirmation != null) confirmation.complete(BUSY);
                    else if (!destroyed)
                      getSystemService(NotificationManager.class)
                          .notify(
                              783,
                              new Notification.Builder(this, CHANNEL)
                                  .setSmallIcon(android.R.drawable.stat_sys_download)
                                  .setContentTitle("取り込みを開始できませんでした")
                                  .setContentText(BUSY)
                                  .setContentIntent(progressPendingIntent())
                                  .setAutoCancel(true)
                                  .build());
                  }
                } finally {
                  operationFinished(admission);
                }
              },
              () -> {
                if (confirmation != null) {
                  confirmation.cancellation.clear();
                  confirmation.complete(BUSY);
                }
                operationFinished(admission);
              });
      handedOff = true;
      if (confirmation != null && !confirmation.cancellation.bind(task)) return;
      try {
        worker.execute(task);
      } catch (RejectedExecutionException stopped) {
        task.discardBeforeStart();
      }
    } finally {
      if (!handedOff) admission.close();
    }
  }

  private void beginImport(boolean continuation, boolean sdRequest) {
    String message = sdRequest ? "SDカードを確認しています" : "写真を確認しています";
    if (continuation) ImportProgress.INSTANCE.handoffConnection(message);
    else ImportProgress.INSTANCE.connecting(message);
    runMetrics = new CameraImportMetrics(this, sdRequest ? "saf-sd" : "wifi");
    runMetrics.setSavingListener(this::notifyProgress);
    if (sdRequest) protectSdIntake();
  }

  private synchronized void protectSdIntake() {
    if (destroyed) return;
    try {
      var lock =
          getSystemService(PowerManager.class)
              .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, getPackageName() + ":sd-intake");
      lock.setReferenceCounted(false);
      sdWake =
          new SdImportWake(
              lock::acquire,
              () -> {
                if (lock.isHeld()) lock.release();
              });
      runMetrics.intakeProgress = sdWake::progress;
      sdWake.progress(SystemClock.elapsedRealtime());
    } catch (RuntimeException unavailable) {
      // Power protection is optional. The foreground import still owns the camera gate.
      releaseSdWake();
    }
  }

  private synchronized void releaseSdWake() {
    if (sdWake == null) return;
    sdWake.close();
    sdWake = null;
  }

  private void runOwnedRequest(
      Intent request,
      SdConfirmation confirmation,
      boolean continuation,
      boolean sdRequest,
      String queuedVolume,
      String pinnedCard,
      long generation) {
    if (destroyed) {
      if (confirmation != null) confirmation.complete(BUSY);
      return;
    }
    if (confirmation != null && !confirmation.isOpen()) return;
    AutomaticSdImport automaticSd =
        SD.equals(request.getAction())
            ? new AutomaticSdImport(request.getData(), queuedVolume, generation)
            : null;
    if (automaticSd != null
        && (!automaticSdEnabled(this)
            || generation != MountedCameraCard.detachGeneration()
            || sdReaderRecheckRequired()
            || automaticSd.equals(completedAutomaticSd))) return;
    boolean automaticScreen = automaticSd != null && request.getBooleanExtra(SD_FROM_SCREEN, false);
    SdImportLatency.Attempt latency =
        confirmation != null
            ? confirmation.latency
            : automaticSd != null
                ? SdImportLatency.accept(
                    SdImportLatency.input(), SdImportLatency.Action.AUTOMATIC_SD)
                : null;
    Phase operation = sdRequest ? Phase.CAMERA_SD_IMPORT : Phase.CAMERA_WIFI_IMPORT;
    String end = "FAILED";
    if (sdRequest) SdImportTrace.start();
    boolean progressStarted = false;
    boolean stagingPhotos = false;
    // A prior operation's stop flag must not cancel a new, explicitly confirmed request.
    BooleanSupplier preparing =
        confirmation == null ? cancelled : () -> destroyed || !confirmation.isOpen();
    try {
      OperationBreadcrumbs.record(operation, Result.STARTED);
      if (confirmation == null) {
        beginImport(continuation, sdRequest);
        progressStarted = true;
        if (automaticSd != null) {
          runMetrics.latency = latency;
          SdImportLatency.expectedDestination(latency, queuedVolume);
          SdImportLatency.stage(latency, SdImportLatency.Stage.WORKER_STARTED);
        }
      }
      CameraImportStorage.checkCancellation(preparing);
      Uri tree = request.getData();
      boolean picked = confirmation != null && request.getBooleanExtra(SD_PICKED, false);
      boolean registerOnly =
          confirmation != null && request.getBooleanExtra(SD_REGISTER_ONLY, false);
      if (registerOnly && !picked) throw new MountedCameraCard.Unavailable(SOURCE_CHANGED);
      if (!registerOnly) {
        requirePhotoLibraryPermission();
        if (sdRequest) CameraDocumentSource.requireOriginalPermission(this);
        ImportHistoryGuard.requireReady(this);
      }
      String volume = PhotoStorage.selected(this);
      String source = null;
      Set<MediaTypes.Kind> kinds =
          automaticSd == null
              ? sdKinds(request.getStringExtra(SD_KINDS))
              : automaticKinds(SdManualFormats.saved(this, tree, volume));
      if (sdRequest) {
        requireRequestDestination(queuedVolume, volume, latency);
        if (picked) {
          source = preparePickedSource(request, volume, generation, preparing, latency);
        } else {
          requireSdSource(tree, null, volume, generation, latency);
          // A second registered source can mount while an automatic request is queued.
          requireUnambiguousSdSource(tree, volume);
          String expectedCard =
              pinnedCard != null
                  ? pinnedCard
                  : MountedCameraCard.targetWithGenericReader(this, volume);
          BooleanSupplier preflight = sdStopped(tree, volume, generation, preparing, latency);
          try {
            source =
                expectedCard != null
                    ? MountedCameraCard.requireDistinctSource(
                        this, tree, expectedCard, volume, true, preflight)
                    : automaticScreen
                        ? MountedCameraCard.requireRemovableSource(this, tree, volume)
                        : MountedCameraCard.mountedSourceVolume(this, tree);
            requireSdSource(tree, source, volume, generation, latency);
          } catch (InterruptedIOException interrupted) {
            if (!preparing.getAsBoolean())
              requireSdSource(tree, source, volume, generation, latency);
            throw interrupted;
          }
        }
      }
      boolean videoOnly = sdRequest && kinds.equals(Set.of(MediaTypes.Kind.VIDEO));
      boolean staged = sdRequest && !videoOnly && !PhotoStorage.PRIMARY.equals(volume);
      if (!registerOnly) PhotoStorage.requireWritable(this, staged ? PhotoStorage.PRIMARY : volume);
      if (confirmation != null) {
        String mountedSource = source;
        if (!claimSd(
            confirmation,
            () -> {
              if (picked) commitPickedSource(request, volume, generation, mountedSource, latency);
              else {
                requireSdSource(tree, mountedSource, volume, generation, latency);
                requireUnambiguousSdSource(tree, volume);
              }
            })) {
          OperationBreadcrumbs.record(operation, Result.CANCELLED);
          end = destroyed ? "SERVICE_DESTROYED" : "ADMISSION_CANCELLED";
          return;
        }
        if (registerOnly) {
          OperationBreadcrumbs.record(operation, Result.SUCCEEDED);
          confirmation.complete(null);
          end = "REGISTERED";
          return;
        }
        if (request.getBooleanExtra(SD_REMEMBER_FORMATS, false)
            && SdSourceRegistrations.mountedVolume(this, tree) != null)
          SdManualFormats.remember(this, tree, volume, request.getStringExtra(SD_KINDS));
        beginImport(false, true);
        runMetrics.latency = latency;
        SdImportLatency.stage(latency, SdImportLatency.Stage.WORKER_STARTED);
        progressStarted = true;
        confirmation.complete(null);
      }
      BooleanSupplier stopped =
          sdRequest ? sdStopped(tree, volume, generation, cancelled, latency) : cancelled;
      CameraImportLedger ledger = CameraImportLedger.get(this);
      stagingPhotos = staged;
      if (staged) StagedPhotoTransfer.prepareIntake(this);
      CameraPhotoImporter importer =
          staged
              ? new CameraPhotoImporter(
                  this, ledger, new CameraImportLedger.StagingTarget(volume, source))
              : new CameraPhotoImporter(this, ledger, volume);
      importer.setMetrics(runMetrics);
      if (!videoOnly) importer.recover(stopped);
      if (sdRequest) {
        boolean finished =
            sd(
                importer,
                tree,
                request.getBooleanExtra(
                    "verify",
                    getSharedPreferences("camera_import", 0).getBoolean("sd_verify_all", false)),
                source,
                kinds,
                volume,
                generation,
                latency);
        if (automaticSd != null && finished) completedAutomaticSd = automaticSd;
        end =
            runMetrics.failedItems > 0
                ? "PARTIAL"
                : runMetrics.indexPending > 0
                    ? "INDEX_PENDING"
                    : finished ? "COMPLETE" : "NO_CANDIDATES";
        if (runMetrics.indexPending > 0 || runMetrics.failedItems > 0)
          OperationBreadcrumbs.failure(operation, Result.PARTIAL);
        else if (!finished) OperationBreadcrumbs.record(operation, Result.REJECTED);
        else OperationBreadcrumbs.record(operation, Result.SUCCEEDED);
      } else if (PAIRED.equals(request.getAction()))
        paired(
            importer,
            request.getStringExtra("profile_id"),
            request.getBooleanExtra(
                "verify",
                getSharedPreferences("camera_import", 0).getBoolean("wifi_verify_all", false)));
      else if (WIFI.equals(request.getAction()))
        wifi(
            importer,
            request.getBooleanExtra(
                "verify",
                getSharedPreferences("camera_import", 0).getBoolean("wifi_verify_all", false)));
      else throw new IOException("接続元がありません");
      if (!sdRequest) OperationBreadcrumbs.record(operation, Result.SUCCEEDED);
    } catch (Exception failure) {
      if (sdRequest) {
        if (destroyed) end = "SERVICE_DESTROYED";
        else if (!progressStarted && confirmation != null && !confirmation.isOpen())
          end = "ADMISSION_CANCELLED";
        else if (progressStarted && ImportProgress.INSTANCE.getStopRequested())
          end = "STOP_REQUESTED";
        else if (generation != MountedCameraCard.detachGeneration()) end = "DETACHED";
        else {
          end = SdItemFailure.reason(failure);
          if (failure instanceof SdItemFailure.ReadLimitReached)
            failedReader = new FailedReader(request.getData(), generation);
        }
      }
      if (preparing.getAsBoolean() || (progressStarted && cancelled.getAsBoolean()))
        OperationBreadcrumbs.record(operation, Result.CANCELLED);
      else {
        Result result =
            failure instanceof CameraDocumentSource.OriginalAccessException
                    || failure instanceof SdItemFailure.ReadLimitReached
                    || failure instanceof MountedCameraCard.Unavailable
                    || failure instanceof PhotoStorage.Unavailable
                ? Result.UNAVAILABLE
                : failure instanceof IOException ? Result.IO : Result.FAILED;
        OperationBreadcrumbs.failure(operation, result);
      }
      String message =
          failure instanceof CameraPairedSession.MissingWifiException
                  || failure instanceof SdItemFailure.ReadLimitReached
                  || failure instanceof CameraDocumentSource.OriginalAccessException
                  || failure instanceof CameraDocumentSource.ListingException
                  || failure instanceof SavedPhotoConflict
                  || failure instanceof MountedCameraCard.Unavailable
                  || failure instanceof PhotoStorage.Unavailable
              ? failure.getMessage()
              : "取り込みを完了できませんでした。接続とファイルへのアクセスを確認してください";
      if (progressStarted) {
        if (sdRequest) runMetrics.traceProgress();
        if (failure instanceof SdItemFailure.ReadLimitReached && !cancelled.getAsBoolean()) {
          runMetrics.terminal("failed", message);
          showSdResult(stagingPhotos, "");
        } else {
          runMetrics.terminal(cancelled.getAsBoolean() ? "cancelled" : "failed");
          ImportProgress.INSTANCE.finish(cancelled.getAsBoolean() ? "取り込みを中断しました" : message);
        }
      } else if (confirmation != null) {
        confirmation.complete(message);
      }
      android.util.Log.w(
          "CameraDifferential", "Import failed: " + failure.getClass().getSimpleName());
    } finally {
      if (sdRequest) {
        releaseSdWake();
        if (progressStarted) runMetrics.pendingOrdinals.clear();
        SdImportTrace.end(end);
      }
      if (stagingPhotos)
        StagedPhotoTransfer.intakeFinished(
            this, runMetrics.saved - runMetrics.savedVideos, runMetrics.indexPending);
    }
  }

  @FunctionalInterface
  interface SdCommit {
    void run() throws IOException;
  }

  static boolean claimSd(SdConfirmation confirmation, SdCommit commit) throws IOException {
    if (!CameraImportGate.lock.isHeldByCurrentThread())
      throw new IllegalStateException("The SD admission worker must own the camera gate");
    if (!confirmation.claim()) return false;
    commit.run();
    return true;
  }

  private String preparePickedSource(
      Intent request,
      String target,
      long generation,
      BooleanSupplier stopped,
      SdImportLatency.Attempt latency)
      throws IOException {
    requirePickedSelection(request, target, generation, latency);
    Uri tree = request.getData();
    String source = MountedCameraCard.requireRemovableSource(this, tree, target);
    if (!CameraDocumentSource.isReachableDirectory(getContentResolver(), tree, stopped))
      throw new MountedCameraCard.Unavailable("選んだフォルダを確認できません。接続を確認するか、フォルダを選び直してください。");
    return source;
  }

  private void requirePickedSelection(
      Intent request, String target, long generation, SdImportLatency.Attempt latency)
      throws IOException {
    MountedCameraCard.requireGeneration(generation);
    requireRequestDestination(target, PhotoStorage.selected(this), latency);
    String previous = request.getStringExtra(SD_PRIOR_TREE);
    String current = SdSourceRegistrations.latest(this);
    if (destroyed
        || !Objects.equals(previous, current)
        || !CameraDocumentSource.isImportTree(request.getData(), false))
      throw new MountedCameraCard.Unavailable(SOURCE_CHANGED);
  }

  private void commitPickedSource(
      Intent request,
      String target,
      long generation,
      String source,
      SdImportLatency.Attempt latency)
      throws IOException {
    requirePickedSelection(request, target, generation, latency);
    Uri tree = request.getData();
    if (!source.equals(MountedCameraCard.requireRemovableSource(this, tree, target)))
      throw new MountedCameraCard.Unavailable(SOURCE_CHANGED);
    var resolver = getContentResolver();
    boolean hadGrant =
        resolver.getPersistedUriPermissions().stream()
            .anyMatch(grant -> grant.isReadPermission() && grant.getUri().equals(tree));
    try {
      resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
    } catch (SecurityException | IllegalArgumentException denied) {
      throw new MountedCameraCard.Unavailable("フォルダの読み取り許可を保存できませんでした。選び直してください。");
    }
    boolean saved = false;
    try {
      requirePickedSelection(request, target, generation, latency);
      if (!source.equals(MountedCameraCard.requireRemovableSource(this, tree, target)))
        throw new MountedCameraCard.Unavailable(SOURCE_CHANGED);
      saved = SdSourceRegistrations.save(this, tree);
      if (!saved) throw new MountedCameraCard.Unavailable("取り込み元のフォルダを保存できませんでした。");
    } finally {
      if (!saved && !hadGrant) {
        try {
          resolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException | IllegalArgumentException unavailable) {
          android.util.Log.w("CameraDifferential", "Could not release uncommitted SD permission");
        }
      }
    }
  }

  private synchronized void operationFinished(CameraImportGate.Admission admission) {
    CameraRegisteredQueue.Request next = registeredQueue.finished(cancelled.getAsBoolean());
    running = false;
    if (next != null) {
      // The active admission also covers the pending paired request until the queue is idle.
      enqueue(
          new Intent()
              .setAction(PAIRED)
              .putExtra("profile_id", next.profileId)
              .putExtra("verify", next.verify),
          admission,
          true);
      if (running) return;
    } else {
      admission.close();
    }
    if (destroyed) return;
    if (watching())
      getSystemService(NotificationManager.class).notify(781, notification("カメラの接続を待っています"));
    else stopSelf(lastStartId);
  }

  private static final class WifiSession {
    final Network network;
    final Ep7WifiClient client;

    WifiSession(Network network, Ep7WifiClient client) {
      this.network = network;
      this.client = client;
    }
  }

  private void paired(CameraPhotoImporter importer, String profileId, boolean verify)
      throws IOException {
    OperationBreadcrumbs.record(Phase.CAMERA_WIFI_CONNECT, Result.STARTED);
    try (CameraPairedSession session =
        CameraPairedSession.connect(
            this, profileId, cancelled, text -> ImportProgress.INSTANCE.waiting(text))) {
      OperationBreadcrumbs.record(Phase.CAMERA_WIFI_CONNECT, Result.SUCCEEDED);
      pairedSession = session;
      wifi(
          importer,
          new WifiSession(session.network, session.client),
          verify,
          session::isCancelled,
          System.nanoTime());
    } finally {
      pairedSession = null;
    }
  }

  private void wifi(CameraPhotoImporter importer, boolean verify) throws IOException {
    ConnectivityManager cm = getSystemService(ConnectivityManager.class);
    long start = System.nanoTime();
    OperationBreadcrumbs.record(Phase.CAMERA_WIFI_CONNECT, Result.STARTED);
    WifiSession session =
        CameraConnectionWait.await(
            15000,
            waitingCancelled -> {
              Network selected = CameraWifiNetwork.select(cm);
              if (selected == null) return null;
              final Network network = selected;
              // The short deadline applies to discovery; a validated session keeps its bound
              // Network for the import.
              java.util.concurrent.atomic.AtomicBoolean connecting =
                  new java.util.concurrent.atomic.AtomicBoolean(true);
              Ep7WifiClient client =
                  new Ep7WifiClient(
                      url ->
                          (HttpURLConnection) network.openConnection(url, java.net.Proxy.NO_PROXY),
                      () ->
                          cancelled.getAsBoolean()
                              || (connecting.get() && waitingCancelled.getAsBoolean()));
              client.probe();
              connecting.set(false);
              return new WifiSession(network, client);
            },
            cancelled);
    OperationBreadcrumbs.record(Phase.CAMERA_WIFI_CONNECT, Result.SUCCEEDED);
    wifi(importer, session, verify, cancelled, start);
  }

  private void wifi(
      CameraPhotoImporter importer,
      WifiSession session,
      boolean verify,
      BooleanSupplier sessionCancelled,
      long start)
      throws IOException {
    ConnectivityManager cm = getSystemService(ConnectivityManager.class);
    CameraImportStorage.checkCancellation(sessionCancelled);
    ImportProgress.INSTANCE.begin("E-P7 Wi-Fi");
    ImportProgress.INSTANCE.photoListing(0, -1);
    notifyProgress();
    long listStart = android.os.SystemClock.elapsedRealtime();
    Ep7WifiClient client = session.client;
    OperationBreadcrumbs.record(Phase.CAMERA_WIFI_LIST, Result.STARTED);
    Ep7WifiClient.Listing listing = client.list();
    OperationBreadcrumbs.record(Phase.CAMERA_WIFI_LIST, Result.SUCCEEDED);
    runMetrics.listingMs = android.os.SystemClock.elapsedRealtime() - listStart;
    runMetrics.listed = listing.photos.size();
    runMetrics.candidates = listing.photos.size();
    ImportProgress.INSTANCE.photoListing(listing.photos.size(), listing.photos.size());
    String identity = CameraSourceIdentity.wifi(this, session.network);
    boolean stable = identity != null;
    String source = stable ? identity : "wifi-session:" + session.network.getNetworkHandle();
    int added = 0, done = 0;
    long bytes = 0;
    runMetrics.content();
    notifyProgress();
    for (Ep7WifiClient.Entry e : listing.photos) {
      CameraImportStorage.checkCancellation(sessionCancelled);
      if (cm.getNetworkCapabilities(session.network) == null)
        throw new IOException("Camera disconnected");
      String currentIdentity = CameraSourceIdentity.wifi(this, session.network);
      if (stable && currentIdentity != null && !identity.equals(currentIdentity))
        throw new IOException("Camera connection changed");
      boolean verifiedIdentity = stable && currentIdentity != null;
      CameraImportFile file =
          new CameraImportFile(
              verifiedIdentity ? source : "wifi-session:" + session.network.getNetworkHandle(),
              e.path.substring(1),
              e.bytes,
              e.date + ":" + e.time,
              fatTime(e.date, e.time));
      CameraPhotoImporter.Result r =
          retry(
              importer,
              file,
              out -> client.copyOriginal(e, out),
              verifiedIdentity,
              verify,
              sessionCancelled);
      if (r.imported) {
        added++;
        runMetrics.saved++;
      } else runMetrics.matches++;
      bytes += r.sourceBytesRead;
      runMetrics.processed++;
      runMetrics.content();
      ImportProgress.INSTANCE.update(++done, listing.photos.size());
      notifyProgress();
    }
    CameraImportStorage.checkCancellation(sessionCancelled);
    runMetrics.terminal("complete");
    logResult(added, done, bytes, start);
    ImportProgress.INSTANCE.finish(added + "枚追加・" + (done - added) + "枚取り込み済み");
  }

  private CameraPhotoImporter.Result retry(
      CameraPhotoImporter importer,
      CameraImportFile f,
      CameraImportCopy.Copy copy,
      boolean stable,
      boolean verify)
      throws IOException {
    return retry(importer, f, copy, stable, verify, cancelled);
  }

  private CameraPhotoImporter.Result retry(
      CameraPhotoImporter importer,
      CameraImportFile f,
      CameraImportCopy.Copy copy,
      boolean stable,
      boolean verify,
      BooleanSupplier operationCancelled)
      throws IOException {
    return retry(
        importer, f, copy, stable, verify, operationCancelled, false, null, CameraCommitCheck.NONE);
  }

  CameraPhotoImporter.Result retry(
      CameraPhotoImporter importer,
      CameraImportFile f,
      CameraImportCopy.Copy copy,
      boolean stable,
      boolean verify,
      BooleanSupplier operationCancelled,
      boolean sdOriginal,
      CameraCommitCheck check,
      CameraCommitCheck beforeCommit)
      throws IOException {
    IOException first = null;
    var attempt = new CameraPhotoImporter.Attempt();
    for (int i = 0; i < 2; i++)
      try {
        if (sdOriginal) {
          runMetrics.itemPhase = SdItemFailure.Phase.SOURCE_CHECK;
          CameraDocumentSource.requireOriginalPermission(this);
        }
        if (check != null) check.check();
        return importer.importPhoto(
            f,
            copy,
            null,
            stable,
            verify,
            operationCancelled,
            beforeCommit,
            attempt,
            sdOriginal && stable);
      } catch (IOException e) {
        if (sdOriginal && e.getSuppressed().length != 0) throw e;
        if (!CameraImportRetry.canRetry(e, importer.staged())) throw e;
        if (first == null) first = e;
        var failedPhase = sdOriginal ? runMetrics.itemPhase : null;
        CameraImportStorage.checkCancellation(operationCancelled);
        if (sdOriginal) {
          CameraDocumentSource.requireOriginalPermission(this);
          runMetrics.itemPhase = SdItemFailure.Phase.RECOVER;
        }
        importer.recover(operationCancelled);
        if (sdOriginal && i == 1) {
          runMetrics.itemPhase = failedPhase;
          throw e;
        }
      }
    throw first;
  }

  private static long fatTime(int date, int time) {
    try {
      return java.time.LocalDateTime.of(
              1980 + (date >> 9),
              (date >> 5) & 15,
              date & 31,
              time >> 11,
              (time >> 5) & 63,
              (time & 31) * 2)
          .atZone(java.time.ZoneId.systemDefault())
          .toEpochSecond();
    } catch (Exception e) {
      return 0;
    }
  }

  static Set<MediaTypes.Kind> sdKinds(String value) throws MountedCameraCard.Unavailable {
    if (value == null) return Set.of(MediaTypes.Kind.JPEG, MediaTypes.Kind.RAW);
    Set<MediaTypes.Kind> kinds = MediaTypes.INSTANCE.kindsFromString(value);
    if (!MediaTypes.INSTANCE.kindsToString(kinds).equals(value))
      throw new MountedCameraCard.Unavailable("取り込む形式を選び直してください。");
    return kinds;
  }

  static Set<MediaTypes.Kind> automaticKinds(String saved) throws MountedCameraCard.Unavailable {
    return sdKinds(saved).contains(MediaTypes.Kind.VIDEO)
        ? java.util.EnumSet.allOf(MediaTypes.Kind.class)
        : sdKinds(null);
  }

  static List<CameraDocumentSource.Entry> selectedPhotos(
      List<CameraDocumentSource.Entry> photos, Set<MediaTypes.Kind> kinds) {
    return photos.stream()
        .filter(entry -> kinds.contains(MediaTypes.INSTANCE.kindOf(entry.file.name)))
        .collect(java.util.stream.Collectors.toList());
  }

  static List<CameraDocumentSource.Entry> selectSdFiles(
      CameraDocumentSource.Listing listing, Set<MediaTypes.Kind> kinds)
      throws MountedCameraCard.Unavailable {
    var selected = selectedPhotos(listing.photos, kinds);
    if (kinds.contains(MediaTypes.Kind.VIDEO)) {
      selected.addAll(listing.videos);
      if (selected.isEmpty() && listing.invalidVideo)
        throw new MountedCameraCard.Unavailable("動画のサイズやファイル情報を確認できません。SDカードを確認してください。");
    }
    return selected;
  }

  static String noSdCandidates(CameraDocumentSource.Listing listing, int selectedCount) {
    if (selectedCount > 0) return null;
    if (!listing.photos.isEmpty() || !listing.videos.isEmpty())
      return "選んだ種類のファイルがありません。取り込む形式を確認してください。";
    return "選んだフォルダに取り込める写真や動画がありません。";
  }

  static void requireSdDestination(String requested, String current)
      throws MountedCameraCard.Unavailable {
    requireRequestDestination(requested, current, null);
  }

  private static void requireRequestDestination(
      String requested, String current, SdImportLatency.Attempt latency)
      throws MountedCameraCard.Unavailable {
    if (requested == null || !requested.equals(current)) {
      SdImportLatency.destinationChanged(latency);
      throw new MountedCameraCard.Unavailable(
          "保存先が変わりました。取り込み元と保存先を確認してください。",
          MountedCameraCard.Unavailable.Reason.DESTINATION_CHANGED);
    }
  }

  private void requirePhotoLibraryPermission() throws MountedCameraCard.Unavailable {
    String permission =
        Build.VERSION.SDK_INT >= 33
            ? Manifest.permission.READ_MEDIA_IMAGES
            : Manifest.permission.READ_EXTERNAL_STORAGE;
    if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED)
      throw new MountedCameraCard.Unavailable("重複を確認するため写真全体へのアクセスを許可してください。");
  }

  private void requireSdSource(
      Uri tree, String source, String target, long generation, SdImportLatency.Attempt latency)
      throws IOException {
    requireSdBinding(tree, source, target, generation, latency);
    MountedCameraCard.requireGrant(this, tree);
  }

  private void requireUnambiguousSdSource(Uri tree, String destination)
      throws MountedCameraCard.Unavailable {
    try {
      requireQueuedSource(
          tree,
          SdSourceRegistrations.mountedSources(
              this, SdSourceRegistrations.registrations(this), destination));
    } catch (RuntimeException unavailable) {
      throw new MountedCameraCard.Unavailable("取り込むSDカードを選び直してください。");
    }
  }

  static void requireQueuedSource(Uri queued, SdSourceRegistrations.MountedSources current)
      throws MountedCameraCard.Unavailable {
    if (queued == null || !queued.equals(current.unambiguousTree()))
      throw new MountedCameraCard.Unavailable("取り込むSDカードを選び直してください。");
  }

  private void requireSdBinding(
      Uri tree, String source, String target, long generation, SdImportLatency.Attempt latency)
      throws IOException {
    MountedCameraCard.requireGeneration(generation);
    requireRequestDestination(target, PhotoStorage.selected(this), latency);
    if (!SdSourceRegistrations.contains(this, tree))
      throw new MountedCameraCard.Unavailable(
          "取り込み元のフォルダが変わりました。DCIMフォルダを選び直してください。",
          MountedCameraCard.Unavailable.Reason.SOURCE_REMOVED);
    if (!CameraDocumentSource.isImportTree(tree, true))
      throw new MountedCameraCard.Unavailable(MountedCameraCard.CHOOSE_SOURCE);
    if (MountedCameraCard.isSameMountedCard(this, tree, target))
      throw new MountedCameraCard.Unavailable("取り込み元と保存先が同じカードです。別のカードを選んでください。");
    if (source != null) MountedCameraCard.requireMountedSource(this, tree, source);
    else if (MountedCameraCard.isUnmountedRemovableTree(this, tree))
      throw new MountedCameraCard.Unavailable("登録したSDカードが接続されていません。取り込み元を確認してください。");
  }

  private BooleanSupplier sdStopped(
      Uri tree,
      String target,
      long generation,
      BooleanSupplier stopping,
      SdImportLatency.Attempt latency) {
    var registered = SdSourceRegistrations.membership(this, tree);
    var currentDestination = PhotoStorage.selectionReader(this);
    return () -> {
      if (stopping.getAsBoolean() || MountedCameraCard.detachGeneration() != generation)
        return true;
      if (!target.equals(currentDestination.get())) {
        SdImportLatency.destinationChanged(latency);
        return true;
      }
      return !registered.getAsBoolean();
    };
  }

  /** Poll grants during streaming, but never substitute a cached check at a commit boundary. */
  static final class SdGrantCheck {
    private static final long POLL_INTERVAL_MS = 100;

    @FunctionalInterface
    interface Reader {
      void require() throws MountedCameraCard.Unavailable;
    }

    private final Reader reader;
    private final java.util.function.LongSupplier clock;
    private long nextPoll;
    private MountedCameraCard.Unavailable lost;

    SdGrantCheck(Reader reader, java.util.function.LongSupplier clock) {
      this.reader = reader;
      this.clock = clock;
    }

    synchronized void requireFresh() throws MountedCameraCard.Unavailable {
      if (lost != null) throw lost;
      try {
        reader.require();
        nextPoll = clock.getAsLong() + POLL_INTERVAL_MS;
      } catch (MountedCameraCard.Unavailable unavailable) {
        lost = unavailable;
        throw unavailable;
      }
    }

    synchronized boolean stopped() {
      if (lost != null) return true;
      if (clock.getAsLong() < nextPoll) return false;
      try {
        requireFresh();
        return false;
      } catch (MountedCameraCard.Unavailable unavailable) {
        return true;
      }
    }
  }

  static List<CameraDocumentSource.Entry> classifySd(
      List<CameraDocumentSource.Entry> selected,
      boolean useHistory,
      BooleanSupplier stopped,
      CameraImportMetrics metrics,
      Function<String, Map<String, CameraImportLedger.Content>> readHistory,
      CameraCommitCheck requireFreshSource,
      Runnable notifyProgress)
      throws IOException {
    return classifySd(
        selected,
        useHistory,
        stopped,
        metrics,
        readHistory,
        requireFreshSource,
        notifyProgress,
        receipt -> CameraPhotoImporter.ReceiptStorage.HISTORY);
  }

  static List<CameraDocumentSource.Entry> classifySd(
      List<CameraDocumentSource.Entry> selected,
      boolean useHistory,
      BooleanSupplier stopped,
      CameraImportMetrics metrics,
      Function<String, Map<String, CameraImportLedger.Content>> readHistory,
      CameraCommitCheck requireFreshSource,
      Runnable notifyProgress,
      Function<CameraImportLedger.Content, CameraPhotoImporter.ReceiptStorage> receiptStorage)
      throws IOException {
    long historyStart = SystemClock.elapsedRealtime();
    var candidates = new ArrayList<CameraDocumentSource.Entry>();
    try {
      requireFreshSource.check();
      ImportProgress.INSTANCE.photoHistory(0, selected.size(), 0, useHistory);
      notifyProgress.run();
      var history =
          useHistory && !selected.isEmpty()
              ? readHistory.apply(selected.get(0).file.sourceId)
              : Map.<String, CameraImportLedger.Content>of();
      for (CameraDocumentSource.Entry entry : selected) {
        CameraImportStorage.checkCancellation(stopped);
        CameraImportFile file = entry.file;
        var receipt =
            !MediaTypes.INSTANCE.isVideo(file.name)
                    && !history.isEmpty()
                    && SdSavedPhotoRevision.eligibleSource(file)
                ? history.get(file.sourceKey())
                : null;
        // A source receipt records an import. The old destination's current state is independent.
        if (receipt != null
            && receipt.sourceBytes == file.bytes
            && receipt.preservesRequiredOriginal(file)) {
          switch (receiptStorage.apply(receipt)) {
            case ABSENT -> metrics.savedOffline++;
            case HISTORY -> metrics.known++;
            case VERIFY -> candidates.add(entry);
          }
        } else {
          candidates.add(entry);
        }
        metrics.checked++;
        metrics.advanced();
      }
      CameraImportStorage.checkCancellation(stopped);
      requireFreshSource.check();
      metrics.candidates = candidates.size();
      ImportProgress.INSTANCE.photoHistory(
          metrics.checked, selected.size(), metrics.known, useHistory);
      notifyProgress.run();
      return candidates;
    } finally {
      metrics.historyMs = SystemClock.elapsedRealtime() - historyStart;
    }
  }

  private static boolean isUnindexed(CameraDocumentSource.OriginalAccessException failure) {
    // A failed cleanup may be attached to the source exception by the staged copy.
    return failure.reason == CameraDocumentSource.OriginalAccessException.Reason.INDEX_PENDING
        && failure.getSuppressed().length == 0;
  }

  @FunctionalInterface
  interface SdImport {
    CameraPhotoImporter.Result importEntry(CameraDocumentSource.Entry entry) throws IOException;
  }

  static List<CameraDocumentSource.Entry> importSdCandidates(
      List<CameraDocumentSource.Entry> candidates,
      BooleanSupplier stopped,
      CameraImportMetrics metrics,
      SdImport importer,
      CameraCommitCheck requireFreshSource,
      Runnable notifyProgress)
      throws IOException {
    metrics.content();
    notifyProgress.run();
    var pending = new ArrayList<CameraDocumentSource.Entry>();
    int ordinal = 0;
    for (CameraDocumentSource.Entry entry : candidates) {
      CameraImportStorage.checkCancellation(stopped);
      ordinal++;
      if (!processSdItem(entry, ordinal, false, metrics, importer, requireFreshSource)) {
        pending.add(entry);
        metrics.pendingOrdinals.put(entry, ordinal);
        metrics.indexPending++;
      }
      metrics.advanced();
      metrics.traceProgress();
      metrics.content();
      ImportProgress.INSTANCE.update(metrics.processed, candidates.size());
      metrics.sdReads.check();
      notifyProgress.run();
    }
    return pending;
  }

  // Only an explicit missing registration remains in the retry queue. A failed original is
  // processed once and stays absent from the ledger, so a later import can try it again.
  private static boolean processSdItem(
      CameraDocumentSource.Entry entry,
      int ordinal,
      boolean retry,
      CameraImportMetrics metrics,
      SdImport importer,
      CameraCommitCheck fresh)
      throws IOException {
    metrics.itemPhase = retry ? SdItemFailure.Phase.INDEX_RETRY : SdItemFailure.Phase.SOURCE_CHECK;
    try {
      if (retry) fresh.check();
      try {
        recordSdResult(metrics, importer.importEntry(entry));
        metrics.sdReads.reset();
      } catch (IOException failure) {
        if (failure instanceof CameraDocumentSource.OriginalAccessException original
            && isUnindexed(original)) {
          fresh.check();
          return false;
        }
        if (!SdItemFailure.isolated(failure)) throw failure;
        fresh.check();
        traceItemFailure(entry, ordinal, metrics, failure);
        metrics.sdReads.failed(failure);
        metrics.failedItems++;
        metrics.processed++;
      }
      return true;
    } catch (IOException | RuntimeException fatal) {
      traceItemFailure(entry, ordinal, metrics, fatal);
      throw fatal;
    }
  }

  private static void traceItemFailure(
      CameraDocumentSource.Entry entry,
      int ordinal,
      CameraImportMetrics metrics,
      Exception failure) {
    SdImportTrace.item(
        ordinal,
        MediaTypes.INSTANCE.isVideo(entry.file.name) ? "VIDEO" : "PHOTO",
        metrics.itemPhase.name(),
        SdItemFailure.reason(failure));
  }

  private static void recordSdResult(
      CameraImportMetrics metrics, CameraPhotoImporter.Result result) {
    if (result.imported) metrics.savedPhoto();
    else if (result.savedOffline) metrics.savedOffline++;
    else if (result.contentChecked) metrics.matches++;
    metrics.processed++;
  }

  static boolean retryPendingEntry(
      CameraDocumentSource.Entry entry,
      CameraImportMetrics metrics,
      SdImport importer,
      CameraCommitCheck fresh,
      Runnable notifyProgress)
      throws IOException {
    SdImportTrace.stage(SdImportTrace.Stage.INDEX_RETRY);
    int ordinal = metrics.pendingOrdinals.getOrDefault(entry, metrics.processed + 1);
    if (!processSdItem(entry, ordinal, true, metrics, importer, fresh)) return false;
    metrics.pendingOrdinals.remove(entry);
    metrics.indexPending--;
    metrics.advanced();
    metrics.traceProgress();
    metrics.content();
    ImportProgress.INSTANCE.update(metrics.processed, metrics.candidates);
    metrics.sdReads.check();
    notifyProgress.run();
    return true;
  }

  private static void waitForIndex(long ms, BooleanSupplier stopped, CameraCommitCheck fresh)
      throws IOException {
    fresh.check();
    SdImportTrace.stage(SdImportTrace.Stage.INDEX_WAIT);
    SdImportTrace.waitForIndex(ms);
    long deadline = SystemClock.elapsedRealtime() + ms;
    long left;
    while ((left = deadline - SystemClock.elapsedRealtime()) > 0) {
      CameraImportStorage.checkCancellation(stopped);
      try {
        Thread.sleep(Math.min(left, 200));
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new InterruptedIOException("SD import interrupted");
      }
    }
  }

  private boolean sd(
      CameraPhotoImporter importer,
      Uri tree,
      boolean verify,
      String sourceVolume,
      Set<MediaTypes.Kind> kinds,
      String target,
      long generation,
      SdImportLatency.Attempt latency)
      throws IOException {
    CameraDocumentSource.requireOriginalPermission(this);
    requireSdSource(tree, sourceVolume, target, generation, latency);
    BooleanSupplier bindingStopped = sdStopped(tree, target, generation, cancelled, latency);
    SdGrantCheck grant =
        new SdGrantCheck(
            () -> MountedCameraCard.requireGrant(this, tree), SystemClock::elapsedRealtime);
    BooleanSupplier stopped = () -> bindingStopped.getAsBoolean() || grant.stopped();
    CameraCommitCheck requireFreshSource =
        () -> {
          CameraImportStorage.checkCancellation(bindingStopped);
          requireSdBinding(tree, sourceVolume, target, generation, latency);
          grant.requireFresh();
          CameraDocumentSource.requireOriginalPermission(this);
        };
    CameraCommitCheck requireDeferralAllowed =
        () -> {
          requireFreshSource.check();
          requirePhotoLibraryPermission();
        };
    CameraCommitCheck requireContinuationAllowed =
        () -> {
          requireDeferralAllowed.check();
          PhotoStorage.requireWritable(this, importer.staged() ? PhotoStorage.PRIMARY : target);
          CameraImportStorage.checkCancellation(stopped);
        };
    long start = System.nanoTime();
    SdImportTrace.stage(SdImportTrace.Stage.LISTING);
    ImportProgress.INSTANCE.begin("SDカード");
    ImportProgress.INSTANCE.photoListing(0, -1);
    notifyProgress();
    try {
      long listingStart = SystemClock.elapsedRealtime();
      CameraDocumentSource.Listing listing;
      try {
        String listingVolume =
            sourceVolume == null
                ? MountedCameraCard.mountedListingVolume(this, tree)
                : sourceVolume;
        if (listingVolume == null) {
          listing = CameraDocumentSource.list(this, tree, stopped);
          requireFreshSource.check();
        } else {
          CameraCommitCheck requireFreshListingSource =
              () -> {
                requireDeferralAllowed.check();
                if (sourceVolume == null
                    && !listingVolume.equals(MountedCameraCard.mountedListingVolume(this, tree)))
                  throw new MountedCameraCard.Unavailable(SOURCE_CHANGED);
              };
          requireFreshListingSource.check();
          listing =
              CameraDocumentSource.listMounted(
                  this, tree, listingVolume, stopped, requireFreshListingSource);
          requireFreshListingSource.check();
        }
      } finally {
        runMetrics.listingMs = SystemClock.elapsedRealtime() - listingStart;
      }
      List<CameraDocumentSource.Entry> selected = selectSdFiles(listing, kinds);
      runMetrics.listed = listing.photos.size() + listing.videos.size();
      runMetrics.advanced();
      SdImportLatency.listing(runMetrics.latency, runMetrics.listed, runMetrics.listingMs);
      String noCandidates = noSdCandidates(listing, selected.size());
      if (noCandidates != null) {
        CameraImportStorage.checkCancellation(stopped);
        runMetrics.candidates = 0;
        runMetrics.traceProgress();
        runMetrics.terminal("no_candidates");
        ImportProgress.INSTANCE.finish(noCandidates);
        return false;
      }
      ImportProgress.INSTANCE.photoListing(selected.size(), selected.size());
      boolean stable =
          listing.stable && sourceVolume != null && !kinds.equals(Set.of(MediaTypes.Kind.VIDEO));
      SdImportTrace.stage(SdImportTrace.Stage.CLASSIFY);
      var candidates =
          classifySd(
              selected,
              !verify && stable,
              stopped,
              runMetrics,
              importer::sourceSnapshot,
              requireDeferralAllowed,
              this::notifyProgress,
              !verify && stable
                  ? importer.receiptStorage()
                  : receipt -> CameraPhotoImporter.ReceiptStorage.VERIFY);
      SdImportLatency.classified(
          runMetrics.latency,
          runMetrics.checked,
          runMetrics.known,
          candidates.size(),
          runMetrics.historyMs);
      var indexRecovery = new SdIndexRecovery(this, tree, sourceVolume);
      SdImport importOriginal =
          entry -> {
            if (MediaTypes.INSTANCE.isVideo(entry.file.name)) {
              CameraCommitCheck current =
                  () -> {
                    requireFreshSource.check();
                    if (sourceVolume != null)
                      CameraDocumentSource.requireCurrentDocument(
                          getContentResolver(),
                          entry,
                          sourceVolume,
                          stopped,
                          CameraDocumentSource.DocumentCheck.SCAN);
                    requireFreshSource.check();
                  };
              current.check();
              boolean added =
                  SdVideoImporter.importVideo(
                      this, entry, target, stopped, current, SdVideoImporter.FOLDER, runMetrics);
              if (added) runMetrics.savedVideos++;
              return new CameraPhotoImporter.Result(null, added, true, entry.file.bytes);
            }
            boolean stableReceipt = stable && SdSavedPhotoRevision.eligibleSource(entry.file);
            CameraCommitCheck check =
                () -> {
                  requireFreshSource.check();
                  if (sourceVolume != null)
                    CameraDocumentSource.requireMappedOriginal(this, entry, sourceVolume, stopped);
                };
            return retry(
                importer,
                entry.file,
                out -> {
                  requireFreshSource.check();
                  runMetrics.itemPhase = SdItemFailure.Phase.COPY;
                  CameraDocumentSource.copy(this, entry, out, stopped, sourceVolume);
                  runMetrics.itemPhase = SdItemFailure.Phase.PREPARE;
                  requireFreshSource.check();
                },
                stableReceipt,
                verify,
                stopped,
                true,
                check,
                () -> {
                  if (stableReceipt)
                    CameraDocumentSource.requireCurrentReceiptDocument(
                        getContentResolver(), entry, sourceVolume, stopped);
                  requireFreshSource.check();
                });
          };
      SdImportTrace.stage(SdImportTrace.Stage.COPY);
      var pending =
          importSdCandidates(
              candidates,
              stopped,
              runMetrics,
              entry -> {
                try {
                  return importOriginal.importEntry(entry);
                } catch (CameraDocumentSource.OriginalAccessException failure) {
                  if (!isUnindexed(failure)) throw failure;
                  runMetrics.itemPhase = SdItemFailure.Phase.INDEX_RECOVERY;
                  if (!indexRecovery.recover(entry, stopped, requireDeferralAllowed)) throw failure;
                  runMetrics.itemPhase = SdItemFailure.Phase.SOURCE_CHECK;
                  return importOriginal.importEntry(entry);
                }
              },
              requireContinuationAllowed,
              this::notifyProgress);
      SdImportTrace.stage(SdImportTrace.Stage.INDEX_RETRY);
      SdPendingRetry.run(
          pending,
          entry ->
              retryPendingEntry(
                  entry,
                  runMetrics,
                  candidate -> {
                    // Probe before opening a new destination for a still-unregistered file.
                    CameraDocumentSource.requireMappedOriginal(
                        this, candidate, sourceVolume, stopped);
                    CameraDocumentSource.requireCurrentDocument(
                        getContentResolver(),
                        candidate,
                        sourceVolume,
                        stopped,
                        CameraDocumentSource.DocumentCheck.RETRY);
                    return importOriginal.importEntry(candidate);
                  },
                  requireContinuationAllowed,
                  this::notifyProgress),
          SystemClock::elapsedRealtime,
          ms -> waitForIndex(ms, stopped, requireDeferralAllowed));
      SdImportTrace.stage(SdImportTrace.Stage.FINISH);
      CameraDocumentSource.requireOriginalPermission(this);
      // Every item has already passed its last source check. A later grant change
      // belongs to the next import, not the outcome of this completed batch.
      CameraImportStorage.checkCancellation(bindingStopped);
      requireSdBinding(tree, sourceVolume, target, generation, latency);
      if (listing.invalidVideo && kinds.contains(MediaTypes.Kind.VIDEO)) {
        String message = "ファイル情報を確認できない動画を除いて取り込みました。SDカードを確認してください。";
        if (runMetrics.failedItems > 0)
          message += "ほかに読み取れなかったファイルが" + runMetrics.failedItems + "件あります。";
        if (runMetrics.indexPending > 0) message += SD_INDEX_RETRY;
        throw new MountedCameraCard.Unavailable(message);
      }
      // The screen refreshes the source when finishSd publishes the terminal state.
      FailedReader priorFailure = failedReader;
      if (priorFailure != null && priorFailure.recovered(tree, generation, runMetrics.saved))
        clearSdReaderRecheck();
      finishSd(selected.size(), start, !PhotoStorage.PRIMARY.equals(target));
      return runMetrics.indexPending == 0 && runMetrics.failedItems == 0;
    } catch (InterruptedIOException interrupted) {
      if (!cancelled.getAsBoolean()) {
        requireSdBinding(tree, sourceVolume, target, generation, latency);
        grant.requireFresh();
      }
      throw interrupted;
    }
  }

  private void notifyProgress() {
    getSystemService(NotificationManager.class)
        .notify(
            781,
            notification(jp.nano.rawgallery.ImportProgressPresentation.current().accessibility()));
  }

  private void finishSd(int count, long start, boolean staged) {
    String offline =
        runMetrics.savedOffline == 0
            ? ""
            : "。保存先が未接続のため既存の" + runMetrics.savedOffline + "枚は照合を保留しました";
    runMetrics.traceProgress();
    boolean pending = runMetrics.indexPending > 0;
    if (runMetrics.failedItems > 0) {
      String message = "SDカードから" + runMetrics.failedItems + "件を読み取れませんでした。カードを確認して、もう一度取り込んでください。";
      if (pending) message += SD_INDEX_RETRY;
      runMetrics.terminal("failed", message + offline);
    } else if (pending) {
      runMetrics.terminal("index_pending", SD_INDEX_RETRY + offline);
    } else {
      String matches = runMetrics.matches > 0 ? "・内容一致 " + runMetrics.matches + "件" : "";
      String history = runMetrics.known > 0 ? "・取り込み履歴あり " + runMetrics.known + "枚" : "";
      String saved =
          runMetrics.savedVideos > 0
              ? runMetrics.saved + "件追加"
              : runMetrics.saved + (staged ? "枚を内部ストレージに保存" : "枚追加");
      runMetrics.terminal("complete", saved + history + matches + offline + "。カメラへカードを戻しましたか");
    }
    logResult(runMetrics.saved, count, runMetrics.sourceBytes, start);
    showSdResult(staged, offline);
  }

  private void showSdResult(boolean staged, String offline) {
    var notification =
        new Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(progressPendingIntent())
            .setAutoCancel(true);
    if (runMetrics.indexPending > 0 || runMetrics.failedItems > 0) {
      var presentation = jp.nano.rawgallery.ImportProgressPresentation.current();
      notification
          .setContentTitle(presentation.primary)
          .setContentText(presentation.secondary)
          .setStyle(new Notification.BigTextStyle().bigText(presentation.text()));
    } else {
      notification
          .setContentTitle("SDカードの取り込みが完了しました")
          .setContentText(
              staged && runMetrics.saved > 0 && runMetrics.savedVideos == 0
                  ? runMetrics.saved + "枚を内部ストレージに保存しました" + offline
                  : "カメラへカードを戻しましたか" + offline);
    }
    getSystemService(NotificationManager.class).notify(782, notification.build());
  }

  private static void logResult(int added, int count, long bytes, long start) {
    double seconds = (System.nanoTime() - start) / 1e9;
    android.util.Log.i(
        "CameraDifferential",
        String.format(
            Locale.ROOT,
            "files=%d added=%d readBytes=%d seconds=%.3f",
            count,
            added,
            bytes,
            seconds));
  }

  @Override
  public void onDestroy() {
    synchronized (this) {
      destroyed = true;
      releaseSdWake();
      SdImportTrace.serviceDestroyed();
      registeredQueue.clear();
    }
    for (Runnable task : worker.shutdownNow()) ((CameraOperationTask) task).discardBeforeStart();
    CameraPairedSession session = pairedSession;
    if (session != null) session.close();
    if (networkCallback != null)
      getSystemService(ConnectivityManager.class).unregisterNetworkCallback(networkCallback);
    if (mediaReceiver != null) unregisterReceiver(mediaReceiver);
    watchingSdMounts = false;
    super.onDestroy();
  }
}
