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
import jp.nano.rawgallery.ForegroundPreviewChecks;
import jp.nano.rawgallery.PhysicalViewerChecks;

public final class IsolationInstrumentation extends Instrumentation {
  private static final String TARGET = "jp.nano.rawgallery.healthcheck";
  private static final String TEST = TARGET + ".test";
  private boolean validMode, foreground, physicalViewer, expectedSerial, failHeldOpen;
  private SyntheticHandoffChecks.Operation handoff;
  private PhysicalRawInputChecks.Operation rawInput;
  private String session;

  @Override
  public void onCreate(Bundle arguments) {
    super.onCreate(arguments);
    if (arguments != null) {
      String mode = arguments.getString("mode");
      String serial = arguments.getString("expectedSerial");
      failHeldOpen = arguments.size() == 3 && "true".equals(arguments.getString("failHeldOpen"));
      foreground =
          (arguments.size() == 2 || failHeldOpen)
              && "foreground-preview-lanes".equals(mode)
              && ("true".equals(serial) || "false".equals(serial));
      expectedSerial = "true".equals(serial);
      session = arguments.getString("session");
      if (SyntheticHandoffChecks.validSession(session)) {
        if (arguments.size() == 2) {
          handoff = SyntheticHandoffChecks.operation(mode);
          rawInput = PhysicalRawInputChecks.operation(mode);
        }
        physicalViewer =
            arguments.size() == 3
                && "physical-viewer".equals(mode)
                && (expectedSerial || "false".equals(serial));
      }
      validMode =
          foreground
              || physicalViewer
              || handoff != null
              || rawInput != null
              || (arguments.size() == 1 && "isolation".equals(mode));
    }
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
    if (pass && (handoff != null || rawInput != null)) {
      runHandoff(result);
      return;
    }
    if (pass && physicalViewer) {
      runPhysicalViewer(result);
      return;
    }
    if (pass && foreground) {
      try {
        result.putString("stream", ForegroundPreviewChecks.run(this, expectedSerial, failHeldOpen));
        finish(Activity.RESULT_OK, result);
      } catch (ForegroundPreviewChecks.Failure failure) {
        result.putString("stream", "FAIL foreground preview: " + failure.getMessage() + "\n");
        finish(Activity.RESULT_CANCELED, result);
      } catch (Exception | AssertionError failure) {
        result.putString("stream", "FAIL foreground preview: fixture error\n");
        finish(Activity.RESULT_CANCELED, result);
      }
      return;
    }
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

  private void runPhysicalViewer(Bundle result) {
    try {
      handoffCaches(getTargetContext());
      var outcome = PhysicalViewerChecks.run(this, session, expectedSerial);
      result.putString("stream", outcome.report());
      finish(outcome.pass() ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    } catch (Exception | AssertionError failure) {
      result.putString("stream", "FAIL physical-viewer\n");
      finish(Activity.RESULT_CANCELED, result);
    }
  }

  record HandoffCaches(Path external, Path internal) {}

  static HandoffCaches handoffCaches(Context target) throws IOException {
    if (!TARGET.equals(target.getPackageName())
        || Process.myUid() != target.getApplicationInfo().uid) {
      throw new IOException("Handoff isolation failed");
    }
    File externalCache = target.getExternalCacheDir();
    Path expected =
        Environment.getExternalStorageDirectory()
            .getCanonicalFile()
            .toPath()
            .resolve(Path.of("Android", "data", TARGET, "cache"));
    Path privateCache = target.getCacheDir().getCanonicalFile().toPath();
    Path expectedPrivate = target.getDataDir().getCanonicalFile().toPath().resolve("cache");
    if (externalCache == null
        || !expected.equals(externalCache.toPath())
        || !expectedPrivate.equals(privateCache)
        || !target.getContentResolver().getPersistedUriPermissions().isEmpty()) {
      throw new IOException("Handoff isolation failed");
    }
    return new HandoffCaches(expected, privateCache);
  }

  private void runHandoff(Bundle result) {
    String mode = handoff != null ? handoff.mode : rawInput.mode;
    try {
      HandoffCaches caches = handoffCaches(getTargetContext());
      String facts = "";
      if (handoff != null) {
        SyntheticHandoffChecks.run(handoff, session, caches.external, caches.internal);
      } else {
        var verified = PhysicalRawInputChecks.run(rawInput, session, caches.external, caches.internal);
        if (verified != null) {
          facts =
              " bytes="
                  + verified.bytes()
                  + " jpeg_width="
                  + verified.jpegWidth()
                  + " jpeg_height="
                  + verified.jpegHeight()
                  + " orientation="
                  + verified.orientation();
        }
      }
      result.putString("stream", "PASS " + mode + facts + "\n");
      finish(Activity.RESULT_OK, result);
    } catch (IOException | RuntimeException failure) {
      result.putString("stream", "FAIL " + mode + "\n");
      finish(Activity.RESULT_CANCELED, result);
    }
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
