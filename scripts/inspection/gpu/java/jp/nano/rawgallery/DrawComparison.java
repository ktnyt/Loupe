package jp.nano.rawgallery;

import android.app.*;
import android.content.*;
import android.database.ContentObserver;
import android.graphics.*;
import android.os.*;
import android.view.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.json.JSONObject;

/** Compare four synthetic workloads in a real, protected, hardware-accelerated clone window. */
public final class DrawComparison {
  public record Result(boolean pass, String json) {}

  interface Scene {
    void prepare(Instrumentation test) throws Exception;

    boolean ready() throws Exception;

    void begin() throws Exception;

    void step(float progress) throws Exception;

    void observe() throws Exception;

    void check(JSONObject report) throws Exception;

    default void cleanup() throws Exception {}
  }

  public static Result run(Instrumentation test, String name) {
    JSONObject report = new JSONObject();
    MainActivity activity = null;
    Run run = null;
    Scene scene = null;
    WindowSamples samples = null;
    boolean pass = false;
    int phase = 1;
    try {
      Context context = test.getTargetContext();
      require(screen(context));
      activity =
          (MainActivity)
              test.startActivitySync(
                  new Intent(context, MainActivity.class)
                      .addFlags(
                          Intent.FLAG_ACTIVITY_NEW_TASK
                              | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS));
      MainActivity app = activity;
      ui(
          test,
          () -> {
            app.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            if (Build.VERSION.SDK_INT >= 33) app.setRecentsScreenshotEnabled(false);
          });
      await(test, () -> protectedWindow(app));
      require(app.getWindow().getDecorView().isHardwareAccelerated());
      settle(test, app);
      phase = 2;
      scene =
          name.equals("scroll") || name.equals("fade")
              ? new GalleryDraw(app, name)
              : new EditorDraw(app, name);
      Scene active = scene;
      scene.prepare(test);
      await(
          test,
          () -> {
            require(protectedWindow(app));
            return active.ready();
          });
      samples = new WindowSamples(app.getWindow());
      WindowSamples metrics = samples;
      ui(
          test,
          () -> {
            View decor = app.getWindow().getDecorView();
            report
                .put("window_width_px", decor.getWidth())
                .put("window_height_px", decor.getHeight())
                .put("density_dpi", app.getResources().getDisplayMetrics().densityDpi)
                .put("font_scale", app.getResources().getConfiguration().fontScale);
            metrics.listen();
          });
      metrics.awaitWarm();
      Run session = new Run(app, active, metrics);
      run = session;
      phase = 3;
      ui(test, session::start);
      boolean completed = session.done.await(10, TimeUnit.SECONDS);
      if (session.calibration != null && !session.armed) phase = 8;
      require(completed && !session.failed);
      metrics.awaitFence();
      phase = 4;
      ui(
          test,
          () -> {
            require(protectedWindow(app));
            active.check(report);
          });
      pass = true;
      phase = 0;
    } catch (Exception | AssertionError ignored) {
      // Only anonymous numeric results leave the clone.
    } finally {
      boolean safe = true;
      if (run != null) {
        Run active = run;
        try {
          ui(test, active::close);
        } catch (Exception e) {
          safe = false;
        }
      }
      if (samples != null) {
        WindowSamples metrics = samples;
        try {
          ui(test, metrics::detach);
          metrics.join();
          if (metrics.started() && !metrics.summarize(report)) {
            pass = false;
            if (phase == 0) phase = 5;
          }
        } catch (Exception e) {
          safe = false;
        }
      }
      if (activity != null) {
        MainActivity app = activity;
        try {
          ui(test, app::finish);
          test.waitForIdleSync();
          for (String key : List.of("images", "actions", "scans", "historyReads"))
            require(((ExecutorService) get(app, key)).awaitTermination(12, TimeUnit.SECONDS));
        } catch (Exception | AssertionError e) {
          safe = false;
        }
      }
      if (scene != null && safe) {
        try {
          scene.cleanup();
        } catch (Exception | AssertionError e) {
          safe = false;
        }
      }
      if (!safe) {
        pass = false;
        phase = 6;
      }
    }
    try {
      report
          .put("pass", pass ? 1 : 0)
          .put("phase", phase)
          .put("scene_code", List.of("scroll", "fade", "curve", "detail").indexOf(name) + 1);
      return new Result(pass, report.toString());
    } catch (Exception ignored) {
      return new Result(false, "{\"pass\":0,\"phase\":7}");
    }
  }

  // Editor gesture updates are 40 ms apart. Observe that presentation cadence for at
  // least two trial lengths and require the final trial length at one sampled display mode.
  static final class DisplayCalibration {
    private static final long STEP_NS = 40_000_000L;
    private long first, next, last, stableSince;
    private int mode;
    private float hz;

    boolean due(long ns) {
      return ns >= next;
    }

    boolean matches(int currentMode, float currentHz) {
      return mode == currentMode && hz == currentHz;
    }

    boolean sample(long ns, int currentMode, float currentHz) {
      require(ns > last && currentMode > 0 && Float.isFinite(currentHz) && currentHz > 0);
      if (first == 0) first = ns;
      require(ns - first < 6_000_000_000L);
      if (last == 0 || ns - last > 3 * STEP_NS || !matches(currentMode, currentHz))
        stableSince = ns;
      last = ns;
      mode = currentMode;
      hz = currentHz;
      next = first + ((ns - first) / STEP_NS + 1) * STEP_NS;
      return ns - first >= 3_200_000_000L && ns - stableSince >= 1_600_000_000L;
    }
  }

  private static final class Run
      implements Choreographer.FrameCallback, ViewTreeObserver.OnPreDrawListener {
    final MainActivity app;
    final Scene scene;
    final WindowSamples samples;
    final CountDownLatch done = new CountDownLatch(1);
    long first, lastCheck;
    final DisplayCalibration calibration;
    volatile boolean armed;
    boolean failed, active, ended;

    Run(MainActivity app, Scene scene, WindowSamples samples) {
      this.app = app;
      this.scene = scene;
      this.samples = samples;
      calibration = scene instanceof EditorDraw ? new DisplayCalibration() : null;
    }

    void start() throws Exception {
      require(protectedWindow(app) && scene.ready());
      app.getWindow().getDecorView().getViewTreeObserver().addOnPreDrawListener(this);
      Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    public void doFrame(long ns) {
      try {
        if (!app.hasWindowFocus() || ns - lastCheck >= 200_000_000L) {
          require(protectedWindow(app));
          lastCheck = ns;
        }
        if (!armed) {
          if (calibration != null) {
            View decor = app.getWindow().getDecorView();
            boolean settled = false;
            if (calibration.due(ns)) {
              Display display = decor.getDisplay();
              settled =
                  calibration.sample(ns, display.getMode().getModeId(), display.getRefreshRate());
              if (!settled) decor.invalidate();
            }
            if (!settled) {
              Choreographer.getInstance().postFrameCallback(this);
              return;
            }
            require(protectedWindow(app) && scene.ready());
            Display display = decor.getDisplay();
            require(calibration.matches(display.getMode().getModeId(), display.getRefreshRate()));
          }
          // The current traversal's intended vsync precedes this callback. Start the
          // counters now and deliver the first scene input in the following traversal.
          samples.begin();
          armed = true;
          Choreographer.getInstance().postFrameCallback(this);
          return;
        }
        if (first == 0) {
          first = ns;
          active = true;
          scene.begin();
        }
        if (ended) {
          samples.end();
          active = false;
          done.countDown();
          return;
        }
        float progress = Math.min(1f, (ns - first) / 1_600_000_000f);
        scene.step(progress);
        ended = progress >= 1;
        Choreographer.getInstance().postFrameCallback(this);
      } catch (Exception | AssertionError failure) {
        failed = true;
        active = false;
        done.countDown();
      }
    }

    @Override
    public boolean onPreDraw() {
      if (active)
        try {
          scene.observe();
        } catch (Exception | AssertionError failure) {
          failed = true;
        }
      return true;
    }

    void close() {
      active = false;
      Choreographer.getInstance().removeFrameCallback(this);
      var tree = app.getWindow().getDecorView().getViewTreeObserver();
      if (tree.isAlive()) tree.removeOnPreDrawListener(this);
    }
  }

  static Bitmap tile() {
    Bitmap b = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888);
    Canvas c = new Canvas(b);
    c.drawColor(0xff517a92);
    Paint p = new Paint();
    p.setColor(0xffffba38);
    c.drawRect(6, 3, 18, 17, p);
    return b;
  }

  static void touch(View v, long down, int action, float x, float y) {
    MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
    try {
      require(v.dispatchTouchEvent(event));
    } finally {
      event.recycle();
    }
  }

  private static void settle(Instrumentation t, MainActivity app) throws Exception {
    ui(
        t,
        () -> {
          app.getContentResolver()
              .unregisterContentObserver((ContentObserver) get(app, "mediaObserver"));
          ((Handler) get(app, "main")).removeCallbacks((Runnable) get(app, "mediaChanged"));
          app.getSharedPreferences(ShareHistoryReceiver.PREFS, 0)
              .unregisterOnSharedPreferenceChangeListener(
                  (SharedPreferences.OnSharedPreferenceChangeListener) get(app, "historyChanges"));
        });
    long until = SystemClock.elapsedRealtime() + 15000;
    do {
      GalleryIndex.WORKER.submit(() -> {}).get(8, TimeUnit.SECONDS);
      for (String key : List.of("scans", "historyReads"))
        ((ExecutorService) get(app, key)).submit(() -> {}).get(8, TimeUnit.SECONDS);
      t.waitForIdleSync();
      boolean[] done = {false};
      ui(
          t,
          () -> {
            require(protectedWindow(app));
            done[0] =
                !(Boolean) get(get(app, "refreshRequests"), "running")
                    && !(Boolean) get(app, "historyReading");
          });
      if (done[0]) return;
      Thread.sleep(20);
    } while (SystemClock.elapsedRealtime() < until);
    throw new IllegalStateException();
  }

  private static boolean screen(Context c) {
    return c.getSystemService(PowerManager.class).isInteractive()
        && !c.getSystemService(KeyguardManager.class).isKeyguardLocked();
  }

  static boolean protectedWindow(MainActivity a) {
    int flags = a.getWindow().getAttributes().flags;
    return screen(a)
        && a.hasWindowFocus()
        && !a.isDestroyed()
        && !a.isFinishing()
        && (flags & WindowManager.LayoutParams.FLAG_SECURE) != 0
        && (flags & WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) == 0
        && (a.getIntent().getFlags() & Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS) != 0;
  }

  interface Action {
    void run() throws Exception;
  }

  interface Check {
    boolean ready() throws Exception;
  }

  static void ui(Instrumentation t, Action action) throws Exception {
    var failure = new AtomicReference<Throwable>();
    t.runOnMainSync(
        () -> {
          try {
            action.run();
          } catch (Exception | AssertionError e) {
            failure.set(e);
          }
        });
    if (failure.get() != null) throw new IllegalStateException();
  }

  static void await(Instrumentation t, Check condition) throws Exception {
    long until = SystemClock.elapsedRealtime() + 15000;
    do {
      boolean[] ready = {false};
      ui(t, () -> ready[0] = condition.ready());
      if (ready[0]) return;
      Thread.sleep(25);
    } while (SystemClock.elapsedRealtime() < until);
    throw new IllegalStateException();
  }

  static Field field(Class<?> cls, String key) throws Exception {
    Field f = cls.getDeclaredField(key);
    f.setAccessible(true);
    return f;
  }

  static Object get(Object target, String key) throws Exception {
    return field(target.getClass(), key).get(target);
  }

  static void set(Object target, String key, Object value) throws Exception {
    field(target.getClass(), key).set(target, value);
  }

  static void require(boolean ok) {
    if (!ok) throw new IllegalStateException();
  }
}
