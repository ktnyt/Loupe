package jp.nano.rawgallery;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import java.io.File;
import jp.nano.rawgallery.OperationBreadcrumbs.Phase;
import jp.nano.rawgallery.OperationBreadcrumbs.Result;

public final class DiagnosticApplication extends Application implements RawEditLoadTrace.Host {
  private DiagnosticCrashHandler crashHandler;

  @Override
  protected void attachBaseContext(Context base) {
    super.attachBaseContext(base);
    // Install before content providers and Application.onCreate run.
    crashHandler =
        new DiagnosticCrashHandler(
            new File(base.getFilesDir(), "diagnostics"),
            BuildConfig.VERSION_CODE,
            Thread.getDefaultUncaughtExceptionHandler());
    Thread.setDefaultUncaughtExceptionHandler(crashHandler);
  }

  @Override
  public void recordRawEditAction(RawEditLoadTrace.Action action) {
    switch (action) {
      case FULL_PREVIEW_FAILED ->
          OperationBreadcrumbs.record(Phase.RAW_FULL_PREVIEW, Result.FAILED);
      case EXPORT_SUCCEEDED -> OperationBreadcrumbs.record(Phase.RAW_EXPORT, Result.SUCCEEDED);
      case EXPORT_FAILED -> OperationBreadcrumbs.failure(Phase.RAW_EXPORT, Result.FAILED);
      case EXPORT_CANCELLED -> OperationBreadcrumbs.record(Phase.RAW_EXPORT, Result.CANCELLED);
      case ADJUST_FAILED -> OperationBreadcrumbs.record(Phase.RAW_ADJUST, Result.FAILED);
      case EXPORT_STARTED -> OperationBreadcrumbs.record(Phase.RAW_EXPORT, Result.STARTED);
    }
  }

  @Override
  public RawEditLoadTrace beginRawEditLoad() {
    OperationBreadcrumbs.record(Phase.RAW_LOAD, Result.STARTED);
    var recorder = DiagnosticLog.currentRecorder();
    if (recorder == null) return BASELINE_RAW_LOAD;
    long request = DiagnosticLog.id();
    DiagnosticLog.event(recorder, RawEditLoadTrace.START, request);
    return outcome -> {
      recordRawLoadOutcome(outcome);
      if (DiagnosticLog.currentRecorder() == recorder)
        DiagnosticLog.event(recorder, RawEditLoadTrace.END, request, "outcome", outcome.name());
    };
  }

  private static final RawEditLoadTrace BASELINE_RAW_LOAD =
      DiagnosticApplication::recordRawLoadOutcome;

  private static void recordRawLoadOutcome(RawEditLoadTrace.Outcome outcome) {
    switch (outcome) {
      case PREVIEW_APPLIED -> OperationBreadcrumbs.record(Phase.RAW_LOAD, Result.SUCCEEDED);
      case CANCELLED -> OperationBreadcrumbs.record(Phase.RAW_LOAD, Result.CANCELLED);
      case IO -> OperationBreadcrumbs.failure(Phase.RAW_LOAD, Result.IO);
      case NATIVE -> OperationBreadcrumbs.failure(Phase.RAW_LOAD, Result.NATIVE);
      case MEMORY -> OperationBreadcrumbs.failure(Phase.RAW_LOAD, Result.MEMORY);
      case RUNTIME -> OperationBreadcrumbs.failure(Phase.RAW_LOAD, Result.RUNTIME);
    }
  }

  @SuppressWarnings("deprecation")
  static boolean shouldTrimBitmaps(int level) {
    // Android 14 stopped delivering foreground memory pressure levels.
    return level >= TRIM_MEMORY_UI_HIDDEN
        || (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            && level >= TRIM_MEMORY_RUNNING_LOW);
  }

  @Override
  public void onTrimMemory(int level) {
    super.onTrimMemory(level);
    if (shouldTrimBitmaps(level)) PreviewPlaceholders.trimDecodedMemory();
  }

  static void installStorageMonitoring(Context context) {
    StorageDiagnostics.install(context, GalleryRemount::volumeChanged, GalleryRemount::usbDetached);
  }

  @Override
  public void onCreate() {
    super.onCreate();
    DiagnosticProcessExit.registerBuild(this, DiagnosticBuild.current(BuildConfig.VERSION_CODE));
    DiagnosticLog.init(this);
    installStorageMonitoring(this);
    GenerationIndicator.install(this);
    registerActivityLifecycleCallbacks(
        new ActivityLifecycleCallbacks() {
          public void onActivityPreCreated(Activity a, Bundle b) {
            crashHandler.activity(a);
          }

          public void onActivityPreResumed(Activity a) {
            crashHandler.activity(a);
          }

          public void onActivityStarted(Activity a) {
            PreviewPreparationJob.enter();
          }

          public void onActivityStopped(Activity a) {
            PreviewPreparationJob.leave(DiagnosticApplication.this);
          }

          public void onActivityCreated(Activity a, Bundle b) {}

          public void onActivityResumed(Activity a) {
            E2SyncJob.recoverOnOpen(DiagnosticApplication.this);
          }

          public void onActivityPaused(Activity a) {}

          public void onActivitySaveInstanceState(Activity a, Bundle b) {}

          public void onActivityDestroyed(Activity a) {}
        });
  }
}
