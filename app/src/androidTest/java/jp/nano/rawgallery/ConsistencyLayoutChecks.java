package jp.nano.rawgallery;

import android.app.*;
import android.content.*;
import android.content.res.Configuration;
import android.graphics.*;
import android.util.DisplayMetrics;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.concurrent.atomic.AtomicInteger;

final class ConsistencyLayoutChecks {
  static String run(Instrumentation t) throws Exception {
    DashboardActivity a =
        (DashboardActivity)
            t.startActivitySync(
                new Intent(t.getTargetContext(), DashboardActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    Configuration original = new Configuration(a.getResources().getConfiguration());
    DisplayMetrics metrics = new DisplayMetrics();
    metrics.setTo(a.getResources().getDisplayMetrics());
    File dir = new File(a.getCacheDir(), "consistency-checks");
    dir.mkdirs();
    AtomicInteger actions = new AtomicInteger();
    int captures = 0;
    try {
      t.waitForIdleSync();
      t.runOnMainSync(() -> a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
      for (int width : new int[] {320, 400})
        for (float scale : new float[] {1f, 1.3f}) {
          final Context[] context = {null};
          t.runOnMainSync(
              () -> {
                Configuration config = new Configuration(original);
                config.fontScale = scale;
                config.screenWidthDp = width;
                context[0] =
                    new android.view.ContextThemeWrapper(
                        a.createConfigurationContext(config), R.style.AppTheme);
              });
          Context c = context[0];
          final LinearLayout[] albumScreen = {null};
          t.runOnMainSync(
              () -> {
                LinearLayout screen = column(c);
                screen.setBackgroundColor(GalleryUi.BG);
                LinearLayout header = column(c);
                screen.addView(
                    LibraryUi.toolbar(
                        c,
                        "アルバム",
                        LibraryUi.icon(
                            c, R.drawable.ic_settings, "設定とその他", actions::incrementAndGet)));
                TextView count = new TextView(c);
                count.setText("6件");
                StatusView status = new StatusView(c);
                status.finish();
                header.addView(LibraryUi.metadata(c, count, status));
                ScrollingGrid grid = new ScrollingGrid(c);
                grid.addHeaderView(header, null, false);
                AlbumListUi.configureGrid(c, grid);
                if (grid.getDividerHeight() != 0) throw new AssertionError("album header gap");
                grid.setCells(
                    new BaseAdapter() {
                      public int getCount() {
                        return 6;
                      }

                      public Object getItem(int p) {
                        return p;
                      }

                      public long getItemId(int p) {
                        return p;
                      }

                      public View getView(int p, View old, ViewGroup parent) {
                        LinearLayout cell = AlbumListUi.cell(c);
                        ((ImageView) cell.getChildAt(0))
                            .setImageDrawable(
                                new android.graphics.drawable.ColorDrawable(
                                    p % 2 == 0 ? 0xff718774 : 0xffa4b7c3));
                        ((TextView) cell.getChildAt(1)).setText(p == 0 ? "嵐山 10.18" : "カメラ");
                        ((TextView) cell.getChildAt(2)).setText("51枚");
                        return cell;
                      }
                    });
                screen.addView(grid, new LinearLayout.LayoutParams(-1, 0, 1));
                screen.addView(new LibraryTabs(c, true, true, value -> actions.incrementAndGet()));
                mount(a, screen, c, width);
                albumScreen[0] = screen;
              });
          t.waitForIdleSync();
          check(t, albumScreen[0]);
          capture(t, albumScreen[0], dir, "albums-full-" + width + "-" + scale);
          captures++;
          if (width == 400 && scale == 1f)
            captureHardware(t, a, albumScreen[0], dir, "albums-hardware");
        }
      return "PASS "
          + captures
          + " synthetic real-device captures at 320/400dp font 1/1.3. Text ellipsis/height, child horizontal bounds, minimum48dp controls checked. Output "
          + dir
          + "\n";
    } finally {
      t.runOnMainSync(
          () -> {
            a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            a.finish();
          });
    }
  }

  private static LinearLayout column(Context c) {
    LinearLayout l = new LinearLayout(c);
    l.setOrientation(1);
    return l;
  }

  private static void mount(Activity a, LinearLayout root, Context c, int width) {
    FrameLayout frame = new FrameLayout(a);
    frame.setBackgroundColor(GalleryUi.BG);
    frame.addView(root, new FrameLayout.LayoutParams(GalleryUi.dp(c, width), GalleryUi.dp(c, 760)));
    a.setContentView(frame);
  }

  private static void check(Instrumentation t, View root) {
    final Throwable[] error = {null};
    t.runOnMainSync(
        () -> {
          try {
            bounds(root);
          } catch (Throwable e) {
            error[0] = e;
          }
        });
    if (error[0] != null) throw new AssertionError(error[0]);
  }

  private static void bounds(View v) {
    if (v.getVisibility() != View.VISIBLE) return;
    if (v instanceof Button && v.getHeight() < GalleryUi.dp(v.getContext(), 48))
      throw new AssertionError("small control");
    if (v instanceof TextView) {
      TextView text = (TextView) v;
      android.text.Layout layout = text.getLayout();
      if (layout != null) {
        for (int i = 0; i < layout.getLineCount(); i++)
          if (layout.getEllipsisCount(i) > 0) throw new AssertionError("ellipsis");
        if (layout.getHeight()
            > v.getHeight() - text.getCompoundPaddingTop() - text.getCompoundPaddingBottom() + 1)
          throw new AssertionError("text height " + text.getText());
      }
    }
    if (v instanceof ViewGroup) {
      ViewGroup g = (ViewGroup) v;
      for (int i = 0; i < g.getChildCount(); i++) {
        View child = g.getChildAt(i);
        if (!(g instanceof HorizontalScrollView)
            && (child.getLeft() < 0 || child.getRight() > g.getWidth() + 1))
          throw new AssertionError("horizontal overflow " + child.getClass());
        bounds(child);
      }
    }
  }

  private static boolean processWindowFocused() {
    for (View root : android.view.inspector.WindowInspector.getGlobalWindowViews())
      if (root.isShown() && root.hasWindowFocus()) return true;
    return false;
  }

  static void frame(Instrumentation t, View view) throws Exception {
    java.util.concurrent.CountDownLatch committed = new java.util.concurrent.CountDownLatch(1);
    TagDetailChecks.ui(
        t,
        () -> {
          if (!view.isAttachedToWindow() || !view.isHardwareAccelerated())
            throw new AssertionError("synthetic frame requires attached hardware view");
          View decor = view.getRootView();
          decor.getViewTreeObserver().registerFrameCommitCallback(committed::countDown);
          decor.requestLayout();
          decor.postInvalidateOnAnimation();
        });
    if (!committed.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
      TagDetailChecks.ui(
          t,
          () ->
              android.util.Log.e(
                  "LoupeFixtureGeometry",
                  "frameTimeout attached="
                      + view.isAttachedToWindow()
                      + " shown="
                      + view.isShown()
                      + " focus="
                      + view.hasWindowFocus()
                      + " visibility="
                      + view.getWindowVisibility()
                      + " width="
                      + view.getWidth()
                      + " height="
                      + view.getHeight()
                      + " measured="
                      + view.getMeasuredHeight()
                      + " layoutRequested="
                      + view.isLayoutRequested()
                      + " decorWidth="
                      + view.getRootView().getWidth()
                      + " decorHeight="
                      + view.getRootView().getHeight()));
      throw new AssertionError("synthetic frame commit timeout");
    }
    long deadline = android.os.SystemClock.uptimeMillis() + 5000;
    boolean[] ready = {false};
    do {
      TagDetailChecks.ui(
          t,
          () ->
              ready[0] =
                  view.isLaidOut()
                      && view.getWidth() > 0
                      && view.getHeight() > 0
                      && view.isShown()
                      && processWindowFocused());
      if (ready[0]) return;
      Thread.sleep(16);
    } while (android.os.SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("synthetic frame layout or app focus timeout");
  }

  static void captureHardware(
      Instrumentation t, Activity activity, View view, File dir, String name) throws Exception {
    captureHardware(t, activity.getWindow(), view, dir, name);
  }

  static void captureHardware(Instrumentation t, Window window, View view, File dir, String name)
      throws Exception {
    frame(t, view);
    java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
    int[] result = {-1};
    Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
    t.runOnMainSync(
        () -> {
          int[] origin = new int[2];
          view.getLocationInWindow(origin);
          Rect region =
              new Rect(
                  origin[0], origin[1], origin[0] + view.getWidth(), origin[1] + view.getHeight());
          PixelCopy.request(
              window,
              region,
              bitmap,
              value -> {
                result[0] = value;
                done.countDown();
              },
              new android.os.Handler(android.os.Looper.getMainLooper()));
        });
    try {
      if (!done.await(5, java.util.concurrent.TimeUnit.SECONDS) || result[0] != PixelCopy.SUCCESS)
        throw new AssertionError("synthetic PixelCopy " + result[0]);
      try (FileOutputStream out = new FileOutputStream(new File(dir, name + ".png"))) {
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
      }
    } finally {
      bitmap.recycle();
    }
  }

  private static void capture(Instrumentation t, View view, File dir, String name)
      throws Exception {
    final Bitmap[] bitmap = {null};
    t.runOnMainSync(
        () -> {
          bitmap[0] =
              Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
          view.draw(new Canvas(bitmap[0]));
        });
    try (FileOutputStream out = new FileOutputStream(new File(dir, name + ".png"))) {
      bitmap[0].compress(Bitmap.CompressFormat.PNG, 100, out);
    } finally {
      bitmap[0].recycle();
    }
  }
}
