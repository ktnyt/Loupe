package jp.nano.rawgallery.inspection;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.*;
import java.io.File;
import java.util.List;
import jp.nano.rawgallery.MemoryComparison;

/** Historical-product inspection runner. Accepts only built-in synthetic charts. */
public final class IsolationInstrumentation extends Instrumentation {
  private static final String CLONE = "jp.nano.rawgallery.healthcheck";
  private int orientation;
  private boolean bounded, pose, valid;

  @Override
  public void onCreate(Bundle args) {
    super.onCreate(args);
    if (args != null && args.size() == 3) {
      String mode = args.getString("mode");
      pose = "memory-pose".equals(mode);
      String revision = args.getString("revision");
      bounded = "after".equals(revision);
      String value = args.getString("orientation");
      orientation = "1".equals(value) ? 1 : "6".equals(value) ? 6 : 0;
      valid =
          (pose || "memory-window".equals(mode))
              && orientation != 0
              && (bounded || "before".equals(revision));
    }
    start();
  }

  @Override
  public void onStart() {
    Bundle result = new Bundle();
    String report = "{\"pass\":0,\"phase\":1}";
    boolean passed = false;
    try {
      Context app = getTargetContext(), test = getContext();
      if (valid
          && CLONE.equals(app.getPackageName())
          && (CLONE + ".test").equals(test.getPackageName())
          && android.os.Process.myUid() == app.getApplicationInfo().uid
          && android.os.Process.myUid() != test.getApplicationInfo().uid
          && UserHandle.getUserHandleForUid(android.os.Process.myUid())
              .equals(UserHandle.getUserHandleForUid(test.getApplicationInfo().uid))
          && privateData(app)
          && privateData(test)
          && !app.getDataDir().getCanonicalFile().equals(test.getDataDir().getCanonicalFile())
          && !Environment.isExternalStorageManager()
          && app.getContentResolver().getPersistedUriPermissions().isEmpty()) {
        for (String permission :
            List.of(
                "READ_MEDIA_IMAGES",
                "READ_MEDIA_VIDEO",
                "READ_MEDIA_VISUAL_USER_SELECTED",
                "READ_EXTERNAL_STORAGE",
                "WRITE_EXTERNAL_STORAGE",
                "ACCESS_MEDIA_LOCATION",
                "INTERNET")) {
          if (app.checkSelfPermission("android.permission." + permission)
              != PackageManager.PERMISSION_DENIED) throw new IllegalStateException();
        }
        var measured = MemoryComparison.run(this, orientation, bounded, pose);
        report = measured.json();
        passed = measured.pass();
      }
    } catch (Exception | AssertionError failure) {
      // No paths, identifiers, source data or exception text leave the clone.
    }
    result.putString("stream", report + "\n");
    finish(passed ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
  }

  private static boolean privateData(Context c) throws java.io.IOException {
    File dir = c.getDataDir().getCanonicalFile();
    return c.getPackageName().equals(dir.getName())
        && dir.equals(new File(c.getApplicationInfo().dataDir).getCanonicalFile());
  }
}
