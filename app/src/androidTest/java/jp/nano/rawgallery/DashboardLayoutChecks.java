package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.util.DisplayMetrics;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.lang.reflect.*;

/**
 * Synthetic display captures. Overrides only this process's resources, restores them in finally.
 */
final class DashboardLayoutChecks {
  static String run(Instrumentation t) throws Exception {
    String file = "dashboard-layout-" + java.util.UUID.randomUUID();
    SharedPreferences p = t.getTargetContext().getSharedPreferences(file, 0);
    DashboardActivity a =
        (DashboardActivity)
            t.startActivitySync(
                new Intent(t.getTargetContext(), DashboardActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    Configuration original = new Configuration(a.getResources().getConfiguration());
    DisplayMetrics originalMetrics = new DisplayMetrics();
    originalMetrics.setTo(a.getResources().getDisplayMetrics());
    File output = new File(a.getCacheDir(), "dashboard-checks");
    output.mkdirs();
    int captures = 0;
    StringBuilder measured = new StringBuilder();
    try {
      onMain(
          t,
          () -> {
            a.onPause();
            a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
          });
      String[] cases = {
        "unknown",
        "running",
        "lost",
        "waiting",
        "transfer",
        "paused",
        "partial",
        "complete",
        "zero",
        "failed",
        "unmeasured-failed",
        "read-fail-prior",
        "read-fail-first"
      };
      for (int width : new int[] {320, 400})
        for (float scale : new float[] {1f, 1.3f}) {
          onMain(
              t,
              () -> {
                Configuration configuration = new Configuration(original);
                configuration.fontScale = scale;
                configuration.screenWidthDp = width;
                DisplayMetrics metrics = new DisplayMetrics();
                metrics.setTo(originalMetrics);
                metrics.scaledDensity = metrics.density * scale;
                a.getResources().updateConfiguration(configuration, metrics);
                View root = (View) get(a, "root");
                ViewGroup.LayoutParams params = root.getLayoutParams();
                params.width = GalleryUi.dp(a, width);
                root.setLayoutParams(params);
                ((TextView) get(a, "heading"))
                    .setTextSize(
                        android.util.TypedValue.COMPLEX_UNIT_PX,
                        android.util.TypedValue.applyDimension(
                            android.util.TypedValue.COMPLEX_UNIT_SP,
                            22,
                            a.getResources().getDisplayMetrics()));
                measured
                    .append(width)
                    .append("/")
                    .append(scale)
                    .append(" headingPx=")
                    .append(((TextView) get(a, "heading")).getTextSize())
                    .append("; ");
              });
          for (String kind : cases) {
            DashboardObservation value = sample(p, kind);
            onMain(
                t,
                () -> {
                  set(a, "observation", value);
                  set(a, "detail", -1);
                  invoke(a, "screen");
                  ((ScrollView) get(a, "scroll")).scrollTo(0, 0);
                });
            t.waitForIdleSync();
            Thread.sleep(120);
            onMain(
                t,
                () -> {
                  View content = (View) get(a, "content");
                  checkBounds(content);
                  checkStatus(content, kind);
                });
            capture(t, output, width + "-" + scale + "-" + kind + ".png");
            captures++;
          }
          for (int detail = 0; detail < 2; detail++) {
            final int index = detail;
            DashboardObservation value = sample(p, "lost");
            onMain(
                t,
                () -> {
                  set(a, "observation", value);
                  set(a, "detail", index);
                  invoke(a, "screen");
                  ((ScrollView) get(a, "scroll")).scrollTo(0, 0);
                });
            t.waitForIdleSync();
            Thread.sleep(120);
            onMain(t, () -> checkBounds((View) get(a, "content")));
            capture(t, output, width + "-" + scale + "-detail" + detail + ".png");
            captures++;
          }
        }
      return "PASS "
          + measured
          + captures
          + " synthetic real-device captures: 13 list states + 2 details at 320/400dp and font 1/1.3. Child horizontal bounds checked. Visual and TalkBack review separate. Output "
          + output
          + "\n";
    } finally {
      onMain(
          t,
          () -> {
            a.getResources().updateConfiguration(original, originalMetrics);
            a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            a.finish();
          });
      p.edit().clear().commit();
      t.getTargetContext().deleteSharedPreferences(file);
    }
  }

  static DashboardObservation sample(SharedPreferences p, String name) {
    p.edit().clear().commit();
    if (name.equals("unknown") || name.equals("read-fail-first")) {
      DashboardObservation empty =
          new DashboardObservation(JobState.read(p, "p", false, true), true);
      return name.equals("unknown") ? empty : empty.unreadable();
    }
    JobState.Kind kind =
        name.equals("running") || name.equals("lost")
            ? JobState.Kind.RUNNING
            : name.equals("waiting") || name.equals("transfer")
                ? JobState.Kind.WAITING
                : name.equals("paused")
                    ? JobState.Kind.PAUSED
                    : name.equals("partial")
                        ? JobState.Kind.PARTIAL
                        : name.contains("failed") ? JobState.Kind.FAILED : JobState.Kind.COMPLETE;
    JobState.write(p.edit(), "p", kind, 1792978920000L)
        .putBoolean("pCountsKnown", !name.equals("unmeasured-failed"))
        .putInt(
            "ready",
            name.equals("zero")
                ? 0
                : kind == JobState.Kind.WAITING || name.equals("running") ? 902 : 1284)
        .putInt("total", name.equals("zero") ? 0 : 1284)
        .putInt(
            "failed",
            name.equals("partial")
                    || name.equals("failed")
                    || name.equals("lost")
                    || name.equals("read-fail-prior")
                ? 3
                : 0)
        .commit();
    DashboardObservation value =
        new DashboardObservation(
            JobState.read(p, "p", !name.equals("lost"), true),
            false,
            !name.equals("waiting"),
            name.equals("transfer"),
            name.equals("zero") || name.equals("unmeasured-failed") ? -1 : 12,
            120_000);
    return name.equals("read-fail-prior") ? value.unreadable() : value;
  }

  private static void checkStatus(View content, String kind) {
    String expected =
        switch (kind) {
          case "running" -> "準備中";
          case "waiting" -> "充電待ち";
          case "transfer" -> "取り込み・転送中のため一時停止";
          case "complete" -> "準備完了";
          default -> null;
        };
    if (expected == null) return;
    View status = content.findViewWithTag("preparation-status");
    android.graphics.Rect bounds = new android.graphics.Rect();
    if (status == null
        || !status.getGlobalVisibleRect(bounds)
        || bounds.width() != status.getWidth()
        || bounds.height() != status.getHeight())
      throw new AssertionError("preparation status outside the captured viewport: " + kind);
    StringBuilder visible = new StringBuilder();
    collectText(status, visible);
    String spoken = String.valueOf(status.getContentDescription());
    if (!visible.toString().contains(expected) || !spoken.contains(expected))
      throw new AssertionError("missing visual or accessible status: " + kind);
    if (kind.equals("running")
        && (!visible.toString().contains("今回 +12枚")
            || !visible.toString().contains("6.0枚/分")
            || !visible.toString().contains("最終更新")))
      throw new AssertionError("missing current progress, rate or update time");
  }

  private static void collectText(View v, StringBuilder visible) {
    if (v.getVisibility() != View.VISIBLE) return;
    if (v instanceof TextView text) {
      visible.append(text.getText()).append('\n');
      android.text.Layout layout = text.getLayout();
      if (layout == null || layout.getHeight() > text.getHeight())
        throw new AssertionError("clipped status text");
      for (int line = 0; line < layout.getLineCount(); line++)
        if (layout.getEllipsisCount(line) != 0) throw new AssertionError("ellipsized status text");
    } else if (v instanceof ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++) collectText(group.getChildAt(i), visible);
    }
  }

  private static void checkBounds(View v) {
    if (v instanceof ViewGroup) {
      ViewGroup g = (ViewGroup) v;
      for (int i = 0; i < g.getChildCount(); i++) {
        View child = g.getChildAt(i);
        if (child.getVisibility() != View.VISIBLE) continue;
        if (child.getLeft() < 0 || child.getRight() > g.getWidth() + 1)
          throw new AssertionError("horizontal overflow " + child.getClass().getSimpleName());
        checkBounds(child);
      }
    }
  }

  private static void capture(Instrumentation t, File dir, String name) throws Exception {
    Bitmap image = t.getUiAutomation().takeScreenshot();
    if (image == null) throw new AssertionError("capture unavailable");
    try (FileOutputStream out = new FileOutputStream(new File(dir, name))) {
      image.compress(Bitmap.CompressFormat.PNG, 100, out);
    } finally {
      image.recycle();
    }
  }

  private static Object get(Object o, String name) {
    try {
      Field f = o.getClass().getDeclaredField(name);
      f.setAccessible(true);
      return f.get(o);
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private static void set(Object o, String name, Object value) {
    try {
      Field f = o.getClass().getDeclaredField(name);
      f.setAccessible(true);
      f.set(o, value);
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private static void invoke(Object o, String name) {
    try {
      Method m = o.getClass().getDeclaredMethod(name);
      m.setAccessible(true);
      m.invoke(o);
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private static void onMain(Instrumentation t, Runnable action) {
    final Throwable[] failure = {null};
    t.runOnMainSync(
        () -> {
          try {
            action.run();
          } catch (Throwable e) {
            failure[0] = e;
          }
        });
    if (failure[0] != null) throw new AssertionError(failure[0]);
  }
}
