package jp.nano.rawgallery;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import java.io.File;

public final class DiagnosticApplication extends Application {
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
    Context app = context.getApplicationContext();
    StorageDiagnostics.install(
        app,
        volume -> {
          GalleryRemount.volumeChanged(volume);
          String state = volume.getState();
          if (app instanceof DiagnosticApplication
              && (Environment.MEDIA_MOUNTED.equals(state)
                  || Environment.MEDIA_MOUNTED_READ_ONLY.equals(state)))
            GalleryIndexJob.mounted(app);
        },
        GalleryRemount::usbDetached,
        () -> GalleryRemount.state.attached(android.os.SystemClock.elapsedRealtime()));
  }

  @Override
  public void onCreate() {
    super.onCreate();
    DiagnosticProcessExit.registerBuild(this, DiagnosticBuild.current(BuildConfig.VERSION_CODE));
    DiagnosticLog.init(this);
    installStorageMonitoring(this);
    PreviewPreparationJob.upgradePending(this);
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
            if (!(a instanceof DashboardActivity)) PreviewPreparationJob.enter();
          }

          public void onActivityStopped(Activity a) {
            if (!(a instanceof DashboardActivity))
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
