package jp.nano.rawgallery;

import android.app.*;
import android.content.*;
import android.view.*;
import android.widget.*;
import java.util.*;

final class SystemBackChecks {
  private interface Work {
    void run() throws Exception;
  }

  private static void ui(Instrumentation t, Work w) throws Exception {
    Throwable[] error = {null};
    t.runOnMainSync(
        () -> {
          try {
            w.run();
          } catch (Throwable e) {
            error[0] = e;
          }
        });
    t.waitForIdleSync();
    if (error[0] != null) throw new AssertionError(error[0]);
  }

  private static void check(boolean ok, String message) {
    if (!ok) throw new AssertionError(message);
  }

  private static void back(Instrumentation t) {
    t.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
    t.waitForIdleSync();
  }

  private static void exited(Instrumentation t, Activity a) throws Exception {
    long until = android.os.SystemClock.uptimeMillis() + 4000;
    while (android.os.SystemClock.uptimeMillis() < until) {
      boolean[] inactive = {false};
      ui(t, () -> inactive[0] = a.isFinishing() || a.isDestroyed() || !a.hasWindowFocus());
      android.view.accessibility.AccessibilityNodeInfo node =
          t.getUiAutomation().getRootInActiveWindow();
      if (inactive[0] && node != null && !"jp.nano.rawgallery".contentEquals(node.getPackageName()))
        return;
      if (a.isFinishing() || a.isDestroyed()) return;
      Thread.sleep(50);
    }
    throw new AssertionError("Back did not leave " + a.getClass().getSimpleName());
  }

  private static void noBack(View v) {
    if (v instanceof Button) {
      String s = ((Button) v).getText().toString();
      check(
          !Arrays.asList("戻る", "写真に戻る", "一覧に戻る", "比較に戻る", "連写一覧", "選択へ戻る").contains(s),
          "navigation button remains: " + s);
    }
    if (v instanceof ViewGroup)
      for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++)
        noBack(((ViewGroup) v).getChildAt(i));
  }

  static String run(Instrumentation t) throws Exception {
    String result = SortNamingChecks.run(t) + ComparisonLabelChecks.run(t);
    Activity sync =
        t.startActivitySync(
            new Intent(t.getTargetContext(), E2SyncActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    try {
      ui(t, () -> noBack(sync.getWindow().getDecorView()));
      back(t);
      exited(t, sync);
    } finally {
      ui(t, sync::finish);
    }
    return result + "PASS system Back: IDrive e2 exit.\n";
  }
}
