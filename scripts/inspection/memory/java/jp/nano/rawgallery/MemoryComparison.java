package jp.nano.rawgallery;

import android.app.*;
import android.content.*;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.*;
import android.util.LruCache;
import android.view.*;
import java.io.*;
import java.lang.ref.WeakReference;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.json.JSONObject;

/** Synthetic measurement of the selected chart's bound bitmap and the window's frame submission. */
public final class MemoryComparison {
  private static final AtomicBoolean USED = new AtomicBoolean();
  private static final long TIMEOUT = 30_000;
  private static final String PREVIEW = "プレビューを表示しています。元のファイルを読み込んでいます";
  private static final String ORIGINAL = "元のファイルを表示しています";

  public record Result(boolean pass, String json) {}

  public static Result run(Instrumentation test, int orientation, boolean bounded, boolean pose) {
    var report = new JSONObject();
    MainActivity activity = null;
    Trial trial = null;
    Observer observer = null;
    var memory = new Memory();
    int phase = 1;
    boolean pass = false;
    try {
      require(USED.compareAndSet(false, true));
      require(screen(test.getTargetContext()));
      activity =
          (MainActivity)
              test.startActivitySync(
                  new Intent(test.getTargetContext(), MainActivity.class)
                      .addFlags(
                          Intent.FLAG_ACTIVITY_NEW_TASK
                              | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS));
      MainActivity app = activity;
      test.runOnMainSync(
          () -> {
            if (Build.VERSION.SDK_INT >= 33) app.setRecentsScreenshotEnabled(false);
            app.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
          });
      await(test, () -> ready(app));
      settle(test, app);
      phase = 2;
      ui(test, () -> require(ready(app)));
      trial = new Trial(app);
      trial.prepare(test, orientation);
      Trial data = trial;
      Bitmap tile = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
      tile.eraseColor(Color.GRAY);
      ui(
          test,
          () -> {
            require(ready(app));
            set(app, "repository", data.repository);
            set(app, "photos", List.of(data.photo));
            set(app, "bundles", List.of(List.of(0)));
            set(app, "albumFolder", null);
            set(app, "filter", "すべて");
            set(app, "rankFilter", 0);
            set(app, "burstMembers", null);
            set(app, "selecting", false);
            set(app, "pendingRestore", null);
            set(
                app,
                "indexedBurstGapMillis",
                BurstGapSettings.readMillis(SettingsRepository.open(app)));
            cache(app).put(key(app, data.photo), tile);
            Method gallery = MainActivity.class.getDeclaredMethod("gallery");
            gallery.setAccessible(true);
            gallery.invoke(app);
          });
      await(
          test,
          () -> {
            require(ready(app));
            return selectedCell(app, data.photo, tile) != null;
          });
      require(data.cold());
      phase = 3;
      Observer frames = new Observer(app, data.photo);
      observer = frames;
      if (pose) {
        // This product monitor is acquired after preview publication in both versions.
        synchronized (OriginalCache.class) {
          click(test, frames, data, tile);
          await(
              test,
              () -> {
                require(ready(app) && !frames.invalid);
                return frames.preview.ns > 0;
              });
          ui(
              test,
              () -> {
                require(corners(frames.bitmap(), orientation));
                frames.zoomAndPan();
              });
        }
      } else {
        memory.start();
        click(test, frames, data, tile);
      }
      phase = 4;
      await(
          test,
          () -> {
            require(ready(app) && !frames.invalid);
            return frames.original.ns > 0;
          });
      if (!pose) memory.finish(frames.clickNs, frames.original.ns);
      phase = 5;
      ui(
          test,
          () -> {
            require(ready(app) && !frames.invalid);
            Bitmap b = frames.bitmap();
            require(ORIGINAL.contentEquals(frames.image.getStateDescription()));
            int width = bounded ? 2600 : 5200, height = bounded ? 1800 : 3600;
            require(
                b.getWidth() == (orientation == 6 ? height : width)
                    && b.getHeight() == (orientation == 6 ? width : height));
            require(corners(b, orientation));
            if (frames.preview.ns > 0) {
              int expectedWidth = orientation == 1 ? 1280 : 886;
              int expectedHeight = orientation == 1 ? 886 : 1280;
              require(
                  Math.abs(frames.preview.w - expectedWidth) <= 1
                      && Math.abs(frames.preview.h - expectedHeight) <= 1);
            }
            if (pose) {
              RectF after = frames.image.photoBounds(), before = frames.poseBefore;
              boolean retained =
                  frames.image.isZoomed()
                      && Math.abs(after.width() - before.width()) < 2
                      && Math.abs(after.centerX() - before.centerX()) < 2
                      && Math.abs(after.centerY() - before.centerY()) < 2;
              report.put("pose_retained", retained ? 1 : 0);
              require(bounded ? retained : !frames.image.isZoomed());
            }
          });
      if (pose) {
        phase = 8;
        homeReturn(test, frames, orientation, report);
      }
      pass = true;
      phase = 0;
    } catch (Exception | AssertionError ignored) {
      // Report fixed numeric phase only.
    } finally {
      boolean safe = true;
      if (!memory.stop()) {
        pass = false;
        safe = false;
        phase = 6;
      }
      if (activity != null) {
        MainActivity app = activity;
        Observer frames = observer;
        try {
          ui(
              test,
              () -> {
                if (frames != null) frames.close();
                app.finish();
              });
          test.waitForIdleSync();
          for (String pool : List.of("images", "scans", "actions", "historyReads"))
            require(((ExecutorService) get(app, pool)).awaitTermination(15, TimeUnit.SECONDS));
        } catch (Exception | AssertionError e) {
          safe = false;
          pass = false;
          phase = 6;
        }
      }
      if (trial != null && safe) {
        try {
          trial.cleanup();
        } catch (Exception | AssertionError e) {
          pass = false;
          phase = 6;
        }
      }
    }
    try {
      report
          .put("pass", pass ? 1 : 0)
          .put("phase", phase)
          .put("orientation", orientation)
          .put("bounded", bounded ? 1 : 0)
          .put("held_pose_trial", pose ? 1 : 0);
      if (observer != null) observer.report(report);
      memory.report(report);
    } catch (Exception e) {
      return new Result(false, "{\"pass\":0,\"phase\":7}");
    }
    return new Result(pass, report.toString());
  }

  private static void click(Instrumentation test, Observer observer, Trial data, Bitmap tile)
      throws Exception {
    ui(
        test,
        () -> {
          require(ready(observer.app) && data.cold());
          ThumbnailCell cell = selectedCell(observer.app, data.photo, tile);
          require(cell != null && cache(observer.app).get(key(observer.app, data.photo)) == tile);
          observer.clickNs = SystemClock.elapsedRealtimeNanos();
          require(cell.performClick());
          require(
              (Boolean) get(observer.app, "detail") && (Integer) get(observer.app, "index") == 0);
          observer.attach();
        });
  }

  private static final class Stage {
    int w, h, bytes, argb;
    long ns;

    void commit(Bitmap b) {
      ns = SystemClock.elapsedRealtimeNanos();
      w = b.getWidth();
      h = b.getHeight();
      bytes = b.getAllocationByteCount();
      argb = b.getConfig() == Bitmap.Config.ARGB_8888 ? 1 : 0;
    }

    void report(JSONObject r, String prefix) throws Exception {
      r.put(prefix + "_window_commit_ns", ns)
          .put(prefix + "_width", w)
          .put(prefix + "_height", h)
          .put(prefix + "_bitmap_bytes", bytes)
          .put(prefix + "_argb8888", argb);
    }
  }

  private static final class Observer implements ViewTreeObserver.OnPreDrawListener {
    final MainActivity app;
    final PhotoRepository.Photo photo;
    final Stage preview = new Stage(), original = new Stage();
    final Field bitmapField;
    ZoomImageView image;
    ViewTreeObserver tree;
    Runnable pending;
    WeakReference<Bitmap> pendingBitmap;
    long clickNs;
    boolean invalid;
    RectF poseBefore;

    Observer(MainActivity app, PhotoRepository.Photo photo) throws Exception {
      this.app = app;
      this.photo = photo;
      bitmapField = ZoomImageView.class.getDeclaredField("bitmap");
      bitmapField.setAccessible(true);
    }

    void attach() throws Exception {
      ViewGroup root = (ViewGroup) get(app, "root");
      image = ((PhotoViewerUi) root.getChildAt(0)).image;
      tree = app.getWindow().getDecorView().getViewTreeObserver();
      tree.addOnPreDrawListener(this);
    }

    Bitmap bitmap() throws IllegalAccessException {
      return (Bitmap) bitmapField.get(image);
    }

    @Override
    public boolean onPreDraw() {
      try {
        require(ready(app) && image.isAttachedToWindow() && image.isHardwareAccelerated());
        String state = String.valueOf(image.getStateDescription());
        Stage stage = ORIGINAL.equals(state) ? original : PREVIEW.equals(state) ? preview : null;
        Bitmap bound = bitmap();
        if (stage == null
            || stage.ns != 0
            || bound == null
            || !image.isShown()
            || !image.getGlobalVisibleRect(new Rect())) return true;
        if (pending != null && bound == pendingBitmap.get()) return true;
        // A traversal may supersede an outstanding submission. A late callback cannot win.
        if (pending != null) tree.unregisterFrameCommitCallback(pending);
        pendingBitmap = new WeakReference<>(bound);
        pending =
            new Runnable() {
              @Override
              public void run() {
                if (pending != this) return;
                Bitmap submitted = pendingBitmap.get();
                pending = null;
                pendingBitmap = null;
                if (submitted == null) return;
                try {
                  require(ready(app));
                  if (image.isAttachedToWindow()
                      && image.isShown()
                      && state.contentEquals(image.getStateDescription())
                      && bitmap() == submitted
                      && (Boolean) get(app, "detail")
                      && (Integer) get(app, "index") == 0
                      && ((List<?>) get(app, "photos")).get(0) == photo) stage.commit(submitted);
                } catch (Exception | AssertionError e) {
                  invalid = true;
                }
              }
            };
        tree.registerFrameCommitCallback(pending);
      } catch (Exception | AssertionError e) {
        invalid = true;
      }
      return true;
    }

    void zoomAndPan() throws Exception {
      require(ready(app) && PREVIEW.contentEquals(image.getStateDescription()));
      PhotoViewerUi viewer = (PhotoViewerUi) ((ViewGroup) get(app, "root")).getChildAt(0);
      require(viewer.actionButton("拡大").performClick());
      float center = image.getWidth() / 2f;
      long down = SystemClock.uptimeMillis();
      for (int i = 0; i < 3; i++) {
        int action =
            i == 0
                ? MotionEvent.ACTION_DOWN
                : i == 1 ? MotionEvent.ACTION_MOVE : MotionEvent.ACTION_UP;
        MotionEvent e =
            MotionEvent.obtain(
                down,
                down + 30L * i,
                action,
                center + (i == 0 ? 0 : 40),
                image.getHeight() / 2f,
                0);
        try {
          image.dispatchTouchEvent(e);
        } finally {
          e.recycle();
        }
      }
      poseBefore = image.photoBounds();
      require(image.isZoomed() && poseBefore.centerX() > center + 10);
    }

    void close() {
      if (tree != null && tree.isAlive()) {
        tree.removeOnPreDrawListener(this);
        if (pending != null) tree.unregisterFrameCommitCallback(pending);
      }
      pending = null;
      pendingBitmap = null;
    }

    void report(JSONObject r) throws Exception {
      r.put("accepted_click_ns", clickNs);
      preview.report(r, "preview");
      original.report(r, "original");
      long first = preview.ns > 0 ? preview.ns : original.ns;
      r.put("first_bound_window_submission_ms", first > 0 ? (first - clickNs) / 1_000_000 : -1);
    }
  }

  /** Untimed. Observe only the clone window while the system handles the fixed Home intent. */
  private static void homeReturn(
      Instrumentation t, Observer frames, int orientation, JSONObject report) throws Exception {
    MainActivity app = frames.app;
    report.put("home_hidden", 0).put("return_window_commit", 0).put("return_pose_matched", 0);
    ActivityManager.AppTask ownTask = null;
    for (var task : app.getSystemService(ActivityManager.class).getAppTasks()) {
      if (task.getTaskInfo().taskId == app.getTaskId()) ownTask = task;
    }
    require(ownTask != null);
    RectF[] before = new RectF[1];
    int[] dimensions = new int[2];
    ui(
        t,
        () -> {
          require(ready(app));
          frames.close();
          before[0] = frames.image.photoBounds();
          dimensions[0] = frames.bitmap().getWidth();
          dimensions[1] = frames.bitmap().getHeight();
          app.startActivity(
              new Intent(Intent.ACTION_MAIN)
                  .addCategory(Intent.CATEGORY_HOME)
                  .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        });
    await(
        t,
        () -> {
          require(screen(app) && !app.isDestroyed());
          return !app.hasWindowFocus()
              && app.getWindow().getDecorView().getWindowVisibility() != View.VISIBLE;
        });
    report.put("home_hidden", 1);
    boolean[] submitted = {false};
    ViewTreeObserver[] returnTree = new ViewTreeObserver[1];
    ui(t, () -> returnTree[0] = app.getWindow().getDecorView().getViewTreeObserver());
    ViewTreeObserver tree = returnTree[0];
    ViewTreeObserver.OnPreDrawListener listener =
        () -> {
          if (ready(app)
              && frames.image.isShown()
              && frames.image.isHardwareAccelerated()
              && ORIGINAL.contentEquals(frames.image.getStateDescription())) {
            try {
              Bitmap bound = frames.bitmap();
              if (bound != null) {
                var candidate = new WeakReference<>(bound);
                tree.registerFrameCommitCallback(
                    () -> {
                      try {
                        Bitmap current = frames.bitmap();
                        submitted[0] =
                            ready(app)
                                && frames.image.isShown()
                                && current != null
                                && current == candidate.get();
                      } catch (Exception ignored) {
                        frames.invalid = true;
                      }
                    });
              }
            } catch (Exception failure) {
              frames.invalid = true;
            }
          }
          return true;
        };
    try {
      ui(t, () -> tree.addOnPreDrawListener(listener));
      ownTask.moveToFront();
      await(
          t,
          () -> {
            require(screen(app) && !app.isDestroyed() && !frames.invalid);
            return submitted[0];
          });
      report.put("return_window_commit", 1);
      ui(
          t,
          () -> {
            require(
                ready(app)
                    && ((Boolean) get(app, "detail"))
                    && ((Integer) get(app, "index")) == 0
                    && ((List<?>) get(app, "photos")).get(0) == frames.photo);
            Bitmap b = frames.bitmap();
            require(
                b.getWidth() == dimensions[0]
                    && b.getHeight() == dimensions[1]
                    && corners(b, orientation));
            RectF now = frames.image.photoBounds();
            require(
                Math.abs(now.width() - before[0].width()) < 2
                    && Math.abs(now.centerX() - before[0].centerX()) < 2
                    && Math.abs(now.centerY() - before[0].centerY()) < 2);
          });
      report.put("return_pose_matched", 1);
    } finally {
      ui(
          t,
          () -> {
            if (tree.isAlive()) tree.removeOnPreDrawListener(listener);
          });
    }
  }

  private static final class Trial {
    final Path root;
    final Context app;
    final PhotoRepository repository;
    final Set<Path> owned = new LinkedHashSet<>();
    Path original, partial;
    PhotoRepository.Photo photo;

    Trial(Context app) throws IOException {
      this.app = app;
      root = Files.createTempDirectory(app.getCacheDir().toPath(), "memory-chart-");
      repository =
          new PhotoRepository(
              new ContextWrapper(app) {
                @Override
                public Context getApplicationContext() {
                  return this;
                }

                @Override
                public File getCacheDir() {
                  return root.toFile();
                }

                @Override
                public File getFilesDir() {
                  return root.toFile();
                }
              });
    }

    void prepare(Instrumentation test, int orientation) throws Exception {
      Path file = root.resolve("chart.jpg");
      require(Files.notExists(file, LinkOption.NOFOLLOW_LINKS));
      owned.add(file);
      try (InputStream in = test.getContext().getAssets().open("chart-" + orientation + ".jpg")) {
        Files.copy(in, file);
      }
      photo =
          new PhotoRepository.Photo(
              Uri.fromFile(file.toFile()),
              "chart.jpg",
              root.getFileName() + "/",
              Files.size(file),
              1,
              1);
      Path dir = app.getCacheDir().toPath().resolve("originals");
      if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
        require(Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS));
        try (var files = Files.list(dir)) {
          require(files.findAny().isEmpty());
        }
      }
      String key = ArchiveStore.key(photo);
      original = dir.resolve(key + ".jpg");
      partial = dir.resolve(key + ".part");
      // Preflight both the content identity and OriginalCache.local's file identity.
      var local =
          new PhotoRepository.Photo(
              Uri.fromFile(original.toFile()),
              photo.name,
              photo.folder,
              photo.size,
              photo.modified,
              photo.taken,
              photo.added,
              photo.created);
      var expected = new LinkedHashSet<Path>();
      expected.add(original);
      expected.add(partial);
      for (var identity : List.of(photo, local)) {
        String id = PhotoRepository.previewKey(identity);
        for (String suffix : List.of(".jpg", ".jpg.part", ".json", ".webp", ".webp.json"))
          expected.add(root.resolve("previews").resolve(id + suffix));
        expected.add(root.resolve("prepared-previews").resolve(id + ".webp"));
        expected.add(root.resolve("prepared-previews").resolve(id + ".webp.json"));
      }
      for (Path path : expected) require(Files.notExists(path, LinkOption.NOFOLLOW_LINKS));
      owned.addAll(expected);
      Files.write(
          root.resolve("owned.txt"),
          owned.stream().map(Path::toString).toList(),
          StandardOpenOption.CREATE_NEW);
    }

    boolean cold() throws IOException {
      for (Path path : owned) {
        if (!path.equals(root.resolve("chart.jpg"))
            && !Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return false;
      }
      return !repository.prepared(photo);
    }

    void cleanup() throws IOException {
      for (Path path : owned) Files.deleteIfExists(path);
      for (String dir : List.of("previews", "prepared-previews"))
        Files.deleteIfExists(root.resolve(dir));
      Files.deleteIfExists(root.resolve("owned.txt"));
      Files.delete(root);
    }
  }

  private static final class Memory {
    ScheduledExecutorService executor;
    long first, last, requiredEnd, maxPss = -1, nativeKb = -1, dalvikKb = -1, graphicsKb = -1;
    int samples, failures;
    boolean terminated, covered;

    void start() {
      executor = Executors.newSingleThreadScheduledExecutor();
      sample();
      executor.scheduleAtFixedRate(this::sample, 200, 200, TimeUnit.MILLISECONDS);
    }

    synchronized void sample() {
      try {
        long time = SystemClock.elapsedRealtimeNanos();
        Debug.MemoryInfo info = new Debug.MemoryInfo();
        Debug.getMemoryInfo(info);
        require(info.getTotalPss() > 0);
        maxPss = Math.max(maxPss, info.getTotalPss());
        nativeKb = Math.max(nativeKb, info.nativePss);
        dalvikKb = Math.max(dalvikKb, info.dalvikPss);
        String value = info.getMemoryStat("summary.graphics");
        if (value != null && !value.isEmpty()) {
          try {
            graphicsKb = Math.max(graphicsKb, Long.parseLong(value));
          } catch (NumberFormatException ignored) {
          }
        }
        if (samples++ == 0) first = time;
        last = time;
      } catch (RuntimeException | AssertionError e) {
        failures++;
      }
    }

    void finish(long start, long end) throws Exception {
      requiredEnd = end;
      sample();
      require(stop());
      covered = samples >= 2 && failures == 0 && first <= start && last >= end && end >= start;
      require(covered);
    }

    boolean stop() {
      if (executor == null || terminated) return true;
      executor.shutdownNow();
      try {
        terminated = executor.awaitTermination(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return terminated;
    }

    void report(JSONObject r) throws Exception {
      long hwm = -1;
      try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/status"))) {
        String line;
        while ((line = reader.readLine()) != null) {
          if (line.startsWith("VmHWM:")) {
            String[] fields = line.substring(6).trim().split("\\s+");
            if (fields.length == 2 && fields[1].equals("kB")) hwm = Long.parseLong(fields[0]);
          }
        }
      } catch (IOException | NumberFormatException ignored) {
      }
      r.put("sample_interval_ms", 200)
          .put("sample_count", samples)
          .put("sample_failures", failures)
          .put("first_sample_ns", first)
          .put("last_sample_ns", last)
          .put("required_end_ns", requiredEnd)
          .put("coverage_complete", covered ? 1 : 0)
          .put("sampler_terminated", terminated ? 1 : 0)
          .put("max_total_pss_kb", maxPss)
          .put("max_native_pss_kb", nativeKb)
          .put("max_dalvik_pss_kb", dalvikKb)
          .put("max_summary_graphics_kb", graphicsKb)
          .put("process_lifetime_vm_hwm_kb", hwm);
    }
  }

  private static boolean corners(Bitmap bitmap, int orientation) {
    int[] expected =
        orientation == 1
            ? new int[] {0xee2211, 0x22cc33, 0x284cdf, 0xf5d32a}
            : new int[] {0x284cdf, 0xee2211, 0xf5d32a, 0x22cc33};
    for (int i = 0; i < 4; i++) {
      int color =
          bitmap.getPixel(
              bitmap.getWidth() * (i % 2 == 0 ? 1 : 3) / 4,
              bitmap.getHeight() * (i / 2 == 0 ? 1 : 3) / 4);
      for (int shift : new int[] {0, 8, 16})
        if (Math.abs(((color >>> shift) & 255) - ((expected[i] >>> shift) & 255)) > 24)
          return false;
    }
    return true;
  }

  private static ThumbnailCell selectedCell(MainActivity a, PhotoRepository.Photo p, Bitmap tile)
      throws Exception {
    var cell = find((View) get(a, "grid"), p.name + "、");
    return cell != null
            && cell.isAttachedToWindow()
            && cell.isShown()
            && cell.getGlobalVisibleRect(new Rect())
            && cell.image.getDrawable() instanceof BitmapDrawable drawable
            && drawable.getBitmap() == tile
        ? cell
        : null;
  }

  private static ThumbnailCell find(View view, String label) {
    if (view instanceof ThumbnailCell cell
        && String.valueOf(cell.getContentDescription()).startsWith(label)) return cell;
    if (view instanceof ViewGroup group)
      for (int i = 0; i < group.getChildCount(); i++) {
        ThumbnailCell child = find(group.getChildAt(i), label);
        if (child != null) return child;
      }
    return null;
  }

  @SuppressWarnings("unchecked")
  private static LruCache<String, Bitmap> cache(MainActivity a) throws Exception {
    return (LruCache<String, Bitmap>) get(a, "thumbs");
  }

  private static String key(MainActivity a, PhotoRepository.Photo p) throws Exception {
    Method method =
        MainActivity.class.getDeclaredMethod("imageKey", PhotoRepository.Photo.class, int.class);
    method.setAccessible(true);
    return (String) method.invoke(a, p, 400);
  }

  private static void settle(Instrumentation t, MainActivity a) throws Exception {
    ui(
        t,
        () -> {
          require(ready(a));
          a.getContentResolver()
              .unregisterContentObserver((ContentObserver) get(a, "mediaObserver"));
          ((Handler) get(a, "main")).removeCallbacks((Runnable) get(a, "mediaChanged"));
        });
    long deadline = SystemClock.elapsedRealtime() + TIMEOUT;
    do {
      GalleryIndex.WORKER.submit(() -> {}).get(10, TimeUnit.SECONDS);
      ((ExecutorService) get(a, "scans")).submit(() -> {}).get(10, TimeUnit.SECONDS);
      t.waitForIdleSync();
      boolean[] done = {false};
      ui(
          t,
          () -> {
            require(ready(a));
            ThreadPoolExecutor pool = (ThreadPoolExecutor) get(a, "images");
            done[0] =
                !(Boolean) get(get(a, "refreshRequests"), "running")
                    && pool.getActiveCount() == 0
                    && pool.getQueue().isEmpty();
          });
      if (done[0]) return;
      Thread.sleep(25);
    } while (SystemClock.elapsedRealtime() < deadline);
    throw new IOException();
  }

  private static boolean screen(Context c) {
    return c.getSystemService(PowerManager.class).isInteractive()
        && !c.getSystemService(KeyguardManager.class).isKeyguardLocked();
  }

  private static boolean ready(MainActivity a) {
    int flags = a.getWindow().getAttributes().flags;
    return screen(a)
        && !a.isDestroyed()
        && !a.isFinishing()
        && a.hasWindowFocus()
        && (flags & WindowManager.LayoutParams.FLAG_SECURE) != 0
        && (flags & WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) == 0
        && (a.getIntent().getFlags() & Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS) != 0;
  }

  private interface Action {
    void run() throws Exception;
  }

  private interface Condition {
    boolean ready() throws Exception;
  }

  private static void ui(Instrumentation t, Action action) throws Exception {
    AtomicReference<Throwable> failure = new AtomicReference<>();
    t.runOnMainSync(
        () -> {
          try {
            action.run();
          } catch (Exception | AssertionError e) {
            failure.set(e);
          }
        });
    if (failure.get() != null) throw new IOException("UI check");
  }

  private static void await(Instrumentation t, Condition condition) throws Exception {
    long deadline = SystemClock.elapsedRealtime() + TIMEOUT;
    do {
      boolean[] done = {false};
      ui(t, () -> done[0] = condition.ready());
      if (done[0]) return;
      Thread.sleep(20);
    } while (SystemClock.elapsedRealtime() < deadline);
    throw new IOException();
  }

  private static Object get(Object owner, String name) throws Exception {
    Field field = owner.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.get(owner);
  }

  private static void set(Object owner, String name, Object value) throws Exception {
    Field field = owner.getClass().getDeclaredField(name);
    field.setAccessible(true);
    field.set(owner, value);
  }

  private static void require(boolean ok) {
    if (!ok) throw new AssertionError();
  }
}
