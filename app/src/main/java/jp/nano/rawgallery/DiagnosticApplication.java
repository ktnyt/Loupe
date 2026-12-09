package jp.nano.rawgallery;

import android.app.Activity;
import android.app.Application;
import android.os.Build;
import android.os.Bundle;

public final class DiagnosticApplication extends Application implements RawEditLoadTrace.Host {
  @Override
  public RawEditLoadTrace beginRawEditLoad() {
    var recorder = DiagnosticLog.currentRecorder();
    if (recorder == null) return null;
    long request = DiagnosticLog.id();
    DiagnosticLog.event(recorder, RawEditLoadTrace.START, request);
    return outcome -> {
      if (DiagnosticLog.currentRecorder() == recorder)
        DiagnosticLog.event(recorder, RawEditLoadTrace.END, request, "outcome", outcome.name());
    };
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

  @Override
  public void onCreate() {
    super.onCreate();
    Thread.setDefaultUncaughtExceptionHandler(
        new DiagnosticCrashHandler(
            new java.io.File(getFilesDir(), "diagnostics"),
            BuildConfig.VERSION_CODE,
            Thread.getDefaultUncaughtExceptionHandler()));
    DiagnosticLog.init(this);
    GenerationIndicator.install(this);
    registerActivityLifecycleCallbacks(
        new ActivityLifecycleCallbacks() {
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
