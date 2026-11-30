package jp.nano.rawgallery.inspection;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import android.os.Environment;
import android.os.Process;
import android.os.UserHandle;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

public final class IsolationInstrumentation extends Instrumentation {
  private static final String TARGET = "jp.nano.rawgallery.healthcheck";
  private static final String TEST = TARGET + ".test";
  private boolean validMode;

  @Override
  public void onCreate(Bundle arguments) {
    super.onCreate(arguments);
    validMode =
        arguments != null
            && arguments.size() == 1
            && "isolation".equals(arguments.getString("mode"));
    start();
  }

  @Override
  public void onStart() {
    Bundle result = new Bundle();
    boolean packages = false;
    boolean uids = false;
    boolean privateData = false;
    boolean mediaDenied = false;
    boolean scratch = false;
    try {
      if (validMode) {
        Context target = getTargetContext();
        Context test = getContext();
        packages = TARGET.equals(target.getPackageName()) && TEST.equals(test.getPackageName());
        if (packages) {
          int targetUid = target.getApplicationInfo().uid;
          int testUid = test.getApplicationInfo().uid;
          uids =
              targetUid != testUid
                  && Process.myUid() == targetUid
                  && UserHandle.getUserHandleForUid(targetUid)
                      .equals(UserHandle.getUserHandleForUid(testUid));
          File targetData = target.getDataDir().getCanonicalFile();
          File testData = test.getDataDir().getCanonicalFile();
          privateData =
              TARGET.equals(targetData.getName())
                  && TEST.equals(testData.getName())
                  && !targetData.equals(testData)
                  && targetData.equals(new File(target.getApplicationInfo().dataDir).getCanonicalFile())
                  && testData.equals(new File(test.getApplicationInfo().dataDir).getCanonicalFile());
          mediaDenied =
              !Environment.isExternalStorageManager()
                  && denied(target, "READ_MEDIA_IMAGES")
                  && denied(target, "READ_MEDIA_VIDEO")
                  && denied(target, "READ_MEDIA_VISUAL_USER_SELECTED")
                  && denied(target, "READ_EXTERNAL_STORAGE")
                  && denied(target, "WRITE_EXTERNAL_STORAGE")
                  && denied(target, "ACCESS_MEDIA_LOCATION")
                  && denied(target, "INTERNET");
          if (uids && privateData && mediaDenied) scratch = checkScratch(target);
        }
      }
    } catch (IOException | RuntimeException ignored) {
      // Instrumentation output carries only fixed labels and booleans.
    }
    boolean pass = validMode && packages && uids && privateData && mediaDenied && scratch;
    result.putString(
        "stream",
        (pass ? "PASS" : "FAIL")
            + " isolation mode=" + validMode
            + " packages=" + packages
            + " uids=" + uids
            + " privateData=" + privateData
            + " restricted=" + mediaDenied
            + " freshScratch=" + scratch + "\n");
    finish(pass ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
  }

  private static boolean denied(Context context, String permission) {
    return context.checkSelfPermission("android.permission." + permission)
        == android.content.pm.PackageManager.PERMISSION_DENIED;
  }

  private static boolean checkScratch(Context target) throws IOException {
    File externalCache = target.getExternalCacheDir();
    if (externalCache == null) return false;
    Path cache = externalCache.getCanonicalFile().toPath();
    Path expectedTail = Path.of("Android", "data", TARGET, "cache");
    if (!cache.endsWith(expectedTail) || !Files.isDirectory(cache)) return false;
    Path scratch = Files.createTempDirectory(cache, "loupe-isolation-");
    try (var entries = Files.list(scratch)) {
      return Files.isDirectory(scratch, LinkOption.NOFOLLOW_LINKS)
          && cache.equals(scratch.toRealPath().getParent())
          && entries.findAny().isEmpty();
    } finally {
      Files.delete(scratch);
    }
  }
}
