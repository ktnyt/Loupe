package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.ProviderInfo;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.os.UserManager;
import android.util.LruCache;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/** The same synthetic gallery comparison is used by both instrumentation APKs. */
public final class ForegroundPreviewChecks {
  private static final String AUTHORITY = "jp.nano.rawgallery.foreground-fixture";
  private static final int WIDTH = 96, HEIGHT = 64, TIMEOUT_SECONDS = 10;

  /** The runner may only report these fixed fixture assertions to the caller. */
  public static final class Failure extends AssertionError {
    private Failure(String phase) {
      super(phase);
    }
  }

  public static String run(Instrumentation test, boolean expectedSerial) throws Exception {
    return run(test, expectedSerial, false);
  }

  public static String run(Instrumentation test, boolean expectedSerial, boolean failHeldOpen)
      throws Exception {
    return run(test, expectedSerial, failHeldOpen, StartupProbe.NONE);
  }

  static String runStartupControl(Instrumentation test, boolean settled) throws Exception {
    requireDebugClone(test);
    return run(test, false, false, settled ? StartupProbe.SETTLED : StartupProbe.LEGACY);
  }

  static void requireDebugClone(Instrumentation test) {
    Context target = test.getTargetContext();
    require(
        "jp.nano.rawgallery.foreground339".equals(target.getPackageName())
            && (target.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0
            && "ranchu".equals(Build.HARDWARE)
            && target.getSystemService(UserManager.class).isSystemUser(),
        "foreground control requires the debug clone on an emulator in user 0");
  }

  private static String run(
      Instrumentation test, boolean expectedSerial, boolean failHeldOpen, StartupProbe startupProbe)
      throws Exception {
    require("ranchu".equals(Build.HARDWARE), "synthetic viewer requires a dedicated AVD");
    Context target = test.getTargetContext();
    try (Directories directories =
        new Directories(
            Files.createTempDirectory(target.getCacheDir().toPath(), "foreground-preview-"))) {
      File a = directories.writeRaw("held.tiff");
      File b = directories.writeRaw("selected.tiff");
      File c = directories.writeRaw("normal.tiff");
      Uri root = Uri.parse("content://" + AUTHORITY + "/" + directories.work.getFileName());
      var held = photo(Uri.withAppendedPath(root, "held"), a);
      var selected = photo(Uri.fromFile(b), b);
      var normal = photo(Uri.withAppendedPath(root, "normal"), c);
      File originals = new File(target.getCacheDir(), "originals");
      String originalKey = ArchiveStore.key(selected);
      File original =
          new File(originals, originalKey + "." + RawFormats.originalExtension(selected.name));
      File partial = new File(originals, originalKey + ".part");
      require(!original.exists() && !partial.exists(), "selected original cache miss");
      directories.original = original;
      directories.partial = partial;

      var sources =
          new Sources(
              held.uri,
              normal.uri,
              failHeldOpen,
              Map.of(
                  held.uri, a, selected.uri, b, normal.uri, c, Uri.fromFile(original), original));
      ProviderInfo info = new ProviderInfo();
      info.authority = AUTHORITY;
      sources.attachInfo(target, info);
      ContentResolver resolver = ContentResolver.wrap(sources);
      Context fixture =
          new ContextWrapper(target) {
            @Override
            public Context getApplicationContext() {
              return this;
            }

            @Override
            public ContentResolver getContentResolver() {
              return resolver;
            }

            @Override
            public File getFilesDir() {
              return directories.work.toFile();
            }

            @Override
            public File getCacheDir() {
              return directories.work.toFile();
            }
          };
      var repository = new PhotoRepository(fixture);
      if (startupProbe != StartupProbe.NONE)
        return controlStartup(test, repository, sources, held, selected, startupProbe).name();
      try (Recording recording = new Recording(target, fixture)) {
        recording.start();
        return compare(
            test, repository, sources, recording, held, selected, normal, expectedSerial);
      }
    }
  }

  private static String compare(
      Instrumentation test,
      PhotoRepository repository,
      Sources sources,
      Recording recording,
      PhotoRepository.Photo held,
      PhotoRepository.Photo selected,
      PhotoRepository.Photo normal,
      boolean expectedSerial)
      throws Exception {
    MainActivity activity =
        (MainActivity)
            test.startActivitySync(
                new Intent(test.getTargetContext(), MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    long normalOwner = DiagnosticLog.id();
    FutureTask<PhotoRepository.Preview> normalResult =
        new FutureTask<>(
            () -> {
              long previous = DiagnosticLog.use(normalOwner);
              try {
                return repository.preview(normal);
              } finally {
                DiagnosticLog.use(previous);
              }
            });
    Thread normalWorker = new Thread(normalResult, "foreground-fixture-normal");
    Bitmap tile = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
    tile.eraseColor(Color.GREEN);
    String seedKey = PreviewPlaceholders.key(selected) + ":400";
    long[] seedEpoch = {-1};
    try {
      ui(test, () -> stopObservingMedia(activity));
      settleInitialIndex(test, activity);
      recording.requireCold(repository, held);
      recording.requireCold(repository, selected);
      recording.requireCold(repository, normal);
      long startNs = SystemClock.elapsedRealtimeNanos();
      ui(
          test,
          () ->
              seedEpoch[0] =
                  seedSettledGallery(activity, repository, held, selected, seedKey, tile));
      require(
          sources.aEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
          "gallery RAW reached provider");
      await(
          "held provider is inside real gallery generation",
          () -> waitingInRepository(sources.aThread.get()));
      normalWorker.start();
      await(
          "second normal RAW actually waits",
          () -> {
            require(
                sources.normalEntered.getCount() == 1 && !normalResult.isDone(),
                "normal cache miss bypassed the occupied normal generation slot");
            return waitingInRepository(normalWorker)
                && recording.events(startNs).stream()
                    .anyMatch(
                        e ->
                            event(e, "repository.preview.start")
                                && e.optLong("parent") == normalOwner);
          });
      recording.requireCold(repository, selected);
      require(sources.selectedEntered.getCount() == 1, "gallery tile did not open selected RAW");

      long request = tapSeededCell(test, activity, selected, tile, seedKey, seedEpoch[0], sources);

      if (expectedSerial) {
        await(
            "serial viewer actually waits in admission",
            () -> {
              ViewerEvents viewer = new ViewerEvents(recording.events(startNs), request);
              require(
                  !viewer.committed() && sources.selectedEntered.getCount() == 1,
                  "serial viewer started source generation while A held admission");
              return viewer.serialWaiting() && sources.aFinished.getCount() == 1;
            });
        sources.releaseHeld();
        await(
            "serial viewer commits a real RAW image after release",
            () -> new ViewerEvents(recording.events(startNs), request).committed());
      } else {
        await(
            "reserved viewer commits real RAW image before normal release",
            () -> new ViewerEvents(recording.events(startNs), request).committed());
        require(
            sources.aFinished.getCount() == 1
                && sources.normalEntered.getCount() == 1
                && !normalResult.isDone(),
            "viewer commit occurred while the normal slot remained occupied");
        sources.releaseHeld();
      }
      require(sources.selectedEntered.getCount() == 0, "the selected RAW descriptor was opened");
      PhotoRepository.Preview follower = normalResult.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      require(
          sources.normalEntered.getCount() == 0 && follower.file.isFile(),
          "normal follower generated a preview after release");
      require(
          sources.aFinished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "held RAW provider returned");
      require(
          sources.releasedByTest && sources.heldOutcome == HeldOutcome.DESCRIPTOR_RETURNED,
          "held RAW descriptor did not return after deliberate release; viewer and follower succeeded"
              + " released="
              + sources.releasedByTest
              + " outcome="
              + sources.heldOutcome);
      return "PASS foreground preview: "
          + (expectedSerial ? "serial waited, then committed" : "viewer committed before release")
          + "; normal slot held; grid tile seeded; selected RAW cold; natural hardware frame.\n";
    } finally {
      sources.releaseA.countDown();
      normalWorker.interrupt();
      try {
        stopActivity(test, activity);
      } finally {
        normalWorker.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        tile.recycle();
        require(!normalWorker.isAlive(), "fixture normal worker stopped");
      }
    }
  }

  private enum StartupProbe {
    NONE,
    LEGACY,
    SETTLED
  }

  private enum StartupControl {
    CONTROL_REPRODUCED,
    CONTROL_NOT_REPRODUCED
  }

  private static StartupControl controlStartup(
      Instrumentation test,
      PhotoRepository repository,
      Sources sources,
      PhotoRepository.Photo held,
      PhotoRepository.Photo selected,
      StartupProbe startupProbe)
      throws Exception {
    boolean settled = startupProbe == StartupProbe.SETTLED;
    CountDownLatch releaseWorker = new CountDownLatch(1);
    CountDownLatch releaseScans = new CountDownLatch(1);
    CountDownLatch scansHeld = new CountDownLatch(1);
    Future<Boolean> workerHold =
        GalleryIndex.WORKER.submit(() -> releaseWorker.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    MainActivity activity = null;
    FutureTask<Boolean> scanHold =
        new FutureTask<>(
            () -> {
              scansHeld.countDown();
              return releaseScans.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            });
    Bitmap tile = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
    tile.eraseColor(Color.GREEN);
    String seedKey = PreviewPlaceholders.key(selected) + ":400";
    try {
      MainActivity started =
          (MainActivity)
              test.startActivitySync(
                  new Intent(test.getTargetContext(), MainActivity.class)
                      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      activity = started;
      var scans = (ThreadPoolExecutor) field(started, "scans");
      var images = (ThreadPoolExecutor) field(started, "images");
      var before = new AtomicReference<Bundle>();
      ui(
          test,
          () -> {
            stopObservingMedia(started);
            require((boolean) field(started, "albumHome"), "startup reached the albums screen");
            // Keep Main in this turn as WORKER posts its real refresh completion. The old
            // fixture's scans fence then runs ahead of the completion's catalog read.
            releaseWorker.countDown();
            fence(GalleryIndex.WORKER, "startup refresh reached the main queue");
            fence(scans, "old scans fence completed before the main handoff");
            scans.execute(scanHold);
            before.set(startupSnapshot(started, sources, selected, tile));
          });
      require(workerHold.get(TIMEOUT_SECONDS, TimeUnit.SECONDS), "startup worker hold expired");
      require(scansHeld.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "startup scans hold entered");
      Bundle pre = before.get();
      reportStartup(test, "before_handoff", pre);
      require(running(pre) && !pending(pre), "startup completion still queued on main");

      Bundle handoff = captureStartup(test, started, sources, selected, tile);
      reportStartup(test, "after_handoff", handoff);
      require(
          !running(handoff)
              && pending(handoff)
              && handoff.getLong("foreground_startup_version")
                  == pre.getLong("foreground_startup_version") + 1
              && handoff.getInt("foreground_startup_generation")
                  == pre.getInt("foreground_startup_generation")
              && !scans.getQueue().isEmpty()
              && !scanHold.isDone()
              && images.getQueue().isEmpty()
              && images.getActiveCount() == 0,
          "startup main handoff enqueued a late catalog read");

      if (settled) {
        releaseScans.countDown();
        require(scanHold.get(TIMEOUT_SECONDS, TimeUnit.SECONDS), "startup scans hold expired");
        settleInitialIndex(test, started);
        ui(test, () -> seedSettledGallery(started, repository, held, selected, seedKey, tile));
      } else {
        ui(test, () -> seedGallery(started, repository, held, selected, seedKey, tile));
      }
      awaitGalleryDraw(test, started);
      Bundle seeded = captureStartup(test, started, sources, selected, tile);
      reportStartup(test, "fixture_seeded", seeded);
      require(
          pending(seeded) != settled
              && seeded.getLong("foreground_startup_version")
                  == handoff.getLong("foreground_startup_version")
              && seeded.getInt("foreground_startup_generation")
                  == handoff.getInt("foreground_startup_generation") + 1
              && seeded.getBoolean("foreground_startup_grid_attached")
              && seeded.getBoolean("foreground_startup_photos_selected")
              && seeded.getBoolean("foreground_startup_displayed_selected")
              && seeded.getBoolean("foreground_startup_cell_selected")
              && seeded.getBoolean("foreground_startup_cache_seeded")
              && seeded.getBoolean("foreground_startup_source_unopened")
              && scanHold.isDone() == settled,
          "selected tile was seeded at the intended startup phase");

      if (!settled) {
        releaseScans.countDown();
        require(scanHold.get(TIMEOUT_SECONDS, TimeUnit.SECONDS), "startup scans hold expired");
      }
      fence(scans, "late catalog reads completed");
      awaitGalleryDraw(test, started);
      Bundle applied = captureStartup(test, started, sources, selected, tile);
      reportStartup(test, "after_scan", applied);
      require(
          !running(applied)
              && !pending(applied)
              && applied.getLong("foreground_startup_version")
                  == seeded.getLong("foreground_startup_version")
              && applied.getInt("foreground_startup_generation")
                  == seeded.getInt("foreground_startup_generation")
              && applied.getBoolean("foreground_startup_grid_attached"),
          "authoritative read applied to the seeded gallery generation");
      if (settled) {
        require(
            !applied.getBoolean("foreground_startup_catalog_selected")
                && applied.getBoolean("foreground_startup_photos_selected")
                && applied.getBoolean("foreground_startup_displayed_selected")
                && applied.getBoolean("foreground_startup_cell_selected")
                && applied.getBoolean("foreground_startup_cache_seeded")
                && applied.getBoolean("foreground_startup_source_unopened"),
            "settled startup preserves the seeded tile and leaves the selected source unopened");
        return StartupControl.CONTROL_NOT_REPRODUCED;
      }
      return !applied.getBoolean("foreground_startup_catalog_selected")
              && !applied.getBoolean("foreground_startup_photos_selected")
              && !applied.getBoolean("foreground_startup_displayed_selected")
              && !applied.getBoolean("foreground_startup_cell_selected")
              && applied.getBoolean("foreground_startup_cache_seeded")
              && applied.getBoolean("foreground_startup_source_unopened")
          ? StartupControl.CONTROL_REPRODUCED
          : StartupControl.CONTROL_NOT_REPRODUCED;
    } finally {
      releaseWorker.countDown();
      releaseScans.countDown();
      sources.releaseA.countDown();
      try {
        if (activity != null) stopActivity(test, activity);
        fence(GalleryIndex.WORKER, "startup worker drained during cleanup");
      } finally {
        tile.recycle();
      }
    }
  }

  private static void fence(ExecutorService pool, String phase) {
    try {
      pool.submit(() -> {}).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new Failure(phase);
    } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
      throw new Failure(phase);
    }
  }

  private static void awaitGalleryDraw(Instrumentation test, MainActivity activity)
      throws InterruptedException {
    CountDownLatch preDraw = new CountDownLatch(1);
    ui(
        test,
        () -> {
          View grid = (View) field(activity, "grid");
          require(grid != null && grid.isAttachedToWindow(), "startup control grid attached");
          View decor = activity.getWindow().getDecorView();
          decor
              .getViewTreeObserver()
              .addOnPreDrawListener(
                  new ViewTreeObserver.OnPreDrawListener() {
                    @Override
                    public boolean onPreDraw() {
                      decor.getViewTreeObserver().removeOnPreDrawListener(this);
                      preDraw.countDown();
                      return true;
                    }
                  });
          decor.postInvalidateOnAnimation();
        });
    require(preDraw.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "startup control grid laid out");
  }

  private static Bundle captureStartup(
      Instrumentation test,
      MainActivity activity,
      Sources sources,
      PhotoRepository.Photo selected,
      Bitmap tile) {
    var snapshot = new AtomicReference<Bundle>();
    ui(test, () -> snapshot.set(startupSnapshot(activity, sources, selected, tile)));
    return snapshot.get();
  }

  @SuppressWarnings("unchecked")
  private static Bundle startupSnapshot(
      MainActivity activity, Sources sources, PhotoRepository.Photo selected, Bitmap tile) {
    var photos = (List<PhotoRepository.Photo>) field(activity, "photos");
    var displayed = (List<List<Integer>>) field(activity, "displayed");
    int selectedIndex = -1;
    for (int i = 0; i < photos.size(); i++) {
      if (photos.get(i).uri.equals(selected.uri)) {
        selectedIndex = i;
        break;
      }
    }
    int position = selectedIndex;
    ViewGroup grid = (ViewGroup) field(activity, "grid");
    Bundle result = new Bundle();
    result.putBoolean(
        "foreground_startup_running",
        (boolean) field(field(activity, "refreshRequests"), "running"));
    result.putBoolean(
        "foreground_startup_pending", (boolean) field(activity, "pendingIndexUpdate"));
    result.putLong("foreground_startup_version", (long) field(activity, "indexUpdateVersion"));
    result.putInt("foreground_startup_generation", (int) field(activity, "generation"));
    result.putBoolean(
        "foreground_startup_grid_attached", grid != null && grid.isAttachedToWindow());
    result.putInt("foreground_startup_grid_children", grid == null ? 0 : grid.getChildCount());
    result.putBoolean("foreground_startup_photos_selected", position >= 0);
    result.putBoolean(
        "foreground_startup_displayed_selected",
        position >= 0 && displayed.stream().anyMatch(group -> group.contains(position)));
    result.putBoolean("foreground_startup_cell_selected", findCell(grid, selected.name) != null);
    try (GalleryIndex catalog = new GalleryIndex(activity)) {
      result.putBoolean(
          "foreground_startup_catalog_selected",
          catalog.load(null, "すべて").photos.stream().anyMatch(p -> p.uri.equals(selected.uri)));
    }
    result.putBoolean(
        "foreground_startup_cache_seeded",
        thumbnailCache(activity).get(imageKey(activity, selected)) == tile);
    result.putBoolean(
        "foreground_startup_source_unopened", sources.selectedEntered.getCount() == 1);
    return result;
  }

  private static boolean running(Bundle state) {
    return state.getBoolean("foreground_startup_running");
  }

  private static boolean pending(Bundle state) {
    return state.getBoolean("foreground_startup_pending");
  }

  private static void reportStartup(Instrumentation test, String phase, Bundle snapshot) {
    snapshot.putString("foreground_startup_phase", phase);
    test.sendStatus(0, snapshot);
  }

  private static long seedSettledGallery(
      MainActivity activity,
      PhotoRepository repository,
      PhotoRepository.Photo held,
      PhotoRepository.Photo selected,
      String seedKey,
      Bitmap tile) {
    require(initialIndexReady(activity), "initial index still active at gallery seed");
    return seedGallery(activity, repository, held, selected, seedKey, tile);
  }

  private static long seedGallery(
      MainActivity activity,
      PhotoRepository repository,
      PhotoRepository.Photo held,
      PhotoRepository.Photo selected,
      String seedKey,
      Bitmap tile) {
    activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    set(activity, "repository", repository);
    set(activity, "photos", List.of(held, selected));
    set(activity, "bundles", List.of(List.of(0), List.of(1)));
    set(activity, "albumFolder", null);
    set(activity, "filter", "すべて");
    set(activity, "rankFilter", 0);
    set(activity, "burstMembers", null);
    set(activity, "selecting", false);
    set(activity, "pendingRestore", null);
    set(
        activity,
        "indexedBurstGapMillis",
        BurstGapSettings.readMillis(SettingsRepository.open(activity)));
    require(seedKey.equals(imageKey(activity, selected)), "fixture tile uses the real 400px key");
    long seedEpoch = (Long) field(activity, "thumbCacheEpoch");
    thumbnailCache(activity).put(seedKey, tile);
    call(activity, "gallery");
    return seedEpoch;
  }

  private static void stopActivity(Instrumentation test, MainActivity activity)
      throws InterruptedException {
    ui(test, activity::finish);
    test.waitForIdleSync();
    for (String pool : List.of("images", "scans", "actions")) {
      require(
          ((ExecutorService) field(activity, pool))
              .awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS),
          "activity workers stopped");
    }
  }

  private static void stopObservingMedia(MainActivity activity) {
    activity
        .getContentResolver()
        .unregisterContentObserver((ContentObserver) field(activity, "mediaObserver"));
    ((Handler) field(activity, "main")).removeCallbacks((Runnable) field(activity, "mediaChanged"));
  }

  private static boolean initialIndexReady(MainActivity activity) {
    return !((boolean) field(field(activity, "refreshRequests"), "running"))
        && !((boolean) field(activity, "pendingIndexUpdate"));
  }

  private static void settleInitialIndex(Instrumentation test, MainActivity activity) {
    ExecutorService scans = (ExecutorService) field(activity, "scans");
    ThreadPoolExecutor images = (ThreadPoolExecutor) field(activity, "images");
    long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
    do {
      fence(GalleryIndex.WORKER, "initial index worker drained");
      // A refresh completion on Main can enqueue a catalog read after a scans fence.
      test.waitForIdleSync();
      fence(scans, "initial catalog reads drained");
      boolean[] ready = {false};
      ui(test, () -> ready[0] = initialIndexReady(activity));
      if (ready[0] && images.getQueue().isEmpty() && images.getActiveCount() == 0) return;
    } while (SystemClock.uptimeMillis() < deadline);
    throw new Failure("initial index and images did not settle");
  }

  private static boolean waitingInRepository(Thread thread) {
    if (thread == null) return false;
    Thread.State state = thread.getState();
    return (state == Thread.State.BLOCKED
            || state == Thread.State.TIMED_WAITING
            || state == Thread.State.WAITING)
        && java.util.Arrays.stream(thread.getStackTrace())
            .anyMatch(
                x ->
                    PhotoRepository.class.getName().equals(x.getClassName())
                        && "preview".equals(x.getMethodName()));
  }

  private static long tapSeededCell(
      Instrumentation test,
      MainActivity activity,
      PhotoRepository.Photo selected,
      Bitmap tile,
      String seedKey,
      long seedEpoch,
      Sources sources)
      throws InterruptedException {
    long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
    long[] request = {0};
    String[] observation = {""};
    do {
      ui(
          test,
          () -> {
            View grid = (View) field(activity, "grid");
            ThumbnailCell cell = findCell(grid, selected.name);
            boolean visible =
                cell != null
                    && cell.isAttachedToWindow()
                    && cell.isShown()
                    && cell.getGlobalVisibleRect(new Rect());
            boolean bitmapDrawable =
                cell != null && cell.image.getDrawable() instanceof BitmapDrawable;
            boolean sameBitmap =
                bitmapDrawable && ((BitmapDrawable) cell.image.getDrawable()).getBitmap() == tile;
            boolean sameKey = seedKey.equals(imageKey(activity, selected));
            boolean inCache = thumbnailCache(activity).get(seedKey) == tile;
            boolean sameEpoch = (Long) field(activity, "thumbCacheEpoch") == seedEpoch;
            boolean unopened = sources.selectedEntered.getCount() == 1;
            observation[0] =
                "found="
                    + (cell != null)
                    + " visible="
                    + visible
                    + " bitmapDrawable="
                    + bitmapDrawable
                    + " sameBitmap="
                    + sameBitmap
                    + " key="
                    + sameKey
                    + " cache="
                    + inCache
                    + " epoch="
                    + sameEpoch
                    + " unopened="
                    + unopened;
            require(unopened, "selected RAW opened before gallery tap; " + observation[0]);
            if (!visible || !sameBitmap || !sameKey || !inCache || !sameEpoch) return;
            require(cell.performClick(), "actual gallery cell listener accepted the selection");
            require(
                Boolean.TRUE.equals(field(activity, "detail"))
                    && ((Integer) field(activity, "index")) == 1,
                "the viewer opened the selected photo");
            Object trace = field(activity, "viewerTrace");
            require(trace != null, "gallery viewer has an active trace");
            request[0] = (Long) field(trace, "request");
          });
      if (request[0] != 0) return request[0];
      Thread.sleep(25);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new Failure("selected gallery tile was not ready; " + observation[0]);
  }

  private static String imageKey(MainActivity activity, PhotoRepository.Photo photo) {
    try {
      var method =
          MainActivity.class.getDeclaredMethod("imageKey", PhotoRepository.Photo.class, int.class);
      method.setAccessible(true);
      return (String) method.invoke(activity, photo, 400);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError("missing image key fixture entry", error);
    }
  }

  private static ThumbnailCell findCell(View view, String name) {
    if (view instanceof ThumbnailCell cell
        && cell.getContentDescription() != null
        && cell.getContentDescription().toString().startsWith(name + "、")) return cell;
    if (view instanceof ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++) {
        var result = findCell(group.getChildAt(i), name);
        if (result != null) return result;
      }
    }
    return null;
  }

  private record ViewerEvents(List<JSONObject> rows, long request) {
    private JSONObject open() {
      return rows.stream()
          .filter(
              e ->
                  e.optLong("request") == request
                      && event(e, "viewer.open")
                      && "grid".equals(e.optString("origin")))
          .findFirst()
          .orElse(null);
    }

    boolean serialWaiting() {
      JSONObject open = open();
      if (open == null) return false;
      List<JSONObject> session =
          rows.stream()
              .filter(e -> open.optString("session").equals(e.optString("session")))
              .toList();
      JSONObject started =
          session.stream()
              .filter(
                  e ->
                      e.optLong("request") == request
                          && event(e, "viewer.start")
                          && "preview".equals(e.optString("stage")))
              .findFirst()
              .orElse(null);
      if (started == null) return false;
      long owner = started.optLong("parent");
      if (owner <= 0
          || session.stream()
              .noneMatch(
                  e ->
                      e.optLong("request") == owner
                          && event(e, "task.start")
                          && "MainActivity.actions".equals(e.optString("pool")))) return false;
      for (JSONObject span : session) {
        if (!event(span, "repository.preview.start")
            || span.optLong("parent") != owner
            || span.optLong("seq") <= started.optLong("seq")) continue;
        for (JSONObject attempt : session) {
          if (event(attempt, "repository.admission_start")
              && "serial".equals(attempt.optString("lane"))
              && attempt.optLong("parent") == span.optLong("request")
              && session.stream()
                  .noneMatch(
                      e ->
                          event(e, "repository.admission_end")
                              && e.optLong("request") == attempt.optLong("request"))) {
            return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(
                    thread ->
                        thread.getId() == started.optLong("thread")
                            && thread.getState() == Thread.State.BLOCKED
                            && waitingInRepository(thread));
          }
        }
      }
      return false;
    }

    boolean committed() {
      JSONObject open = open();
      if (open == null) return false;
      for (String stage : List.of("preview", "original")) {
        long decoded = 0, bound = 0, drawn = 0;
        for (JSONObject e : rows) {
          long seq = e.optLong("seq");
          if (e.optLong("request") != request
              || seq <= open.optLong("seq")
              || !open.optString("session").equals(e.optString("session"))
              || !stage.equals(e.optString("stage"))) continue;
          if (event(e, "viewer.decoded")
              && e.optInt("width") == WIDTH
              && e.optInt("height") == HEIGHT) decoded = seq;
          if (event(e, "viewer.bind") && decoded > 0 && seq > decoded) bound = seq;
          if (event(e, "viewer.draw") && e.optBoolean("hardware") && bound > 0 && seq > bound)
            drawn = seq;
          if (event(e, "viewer.frame_commit")
              && drawn > 0
              && seq > drawn
              && e.optLong("dropped") == open.optLong("dropped")) return true;
        }
      }
      return false;
    }
  }

  private static final class Recording implements AutoCloseable {
    private final Context target, fixture;
    private final SharedPreferences settings;
    private final boolean hadSetting, previousSetting;
    private DiagnosticLog.Recorder recorder;
    private String session;
    private File folder;
    private boolean attempted;

    Recording(Context target, Context fixture) {
      this.target = target;
      this.fixture = fixture;
      settings = target.getSharedPreferences("diagnostics", Context.MODE_PRIVATE);
      hadSetting = settings.contains("record");
      previousSetting = settings.getBoolean("record", false);
    }

    void start() {
      recorder = DiagnosticLog.currentRecorder();
      folder = new File(target.getFilesDir(), "diagnostics");
      if (recorder == null) {
        attempted = true;
        require(DiagnosticLog.startRecording(fixture), "start isolated diagnostic record");
        recorder = DiagnosticLog.currentRecorder();
        folder = new File(fixture.getFilesDir(), "diagnostics");
      }
      require(recorder != null, "fixture recorder active");
      try {
        var sessionField = DiagnosticLog.class.getDeclaredField("SESSION");
        sessionField.setAccessible(true);
        session = (String) sessionField.get(null);
      } catch (ReflectiveOperationException error) {
        throw new AssertionError("missing process diagnostic session", error);
      }
      require(session != null && !session.isEmpty(), "fixture diagnostic session available");
      checkRetainedRows(session);
    }

    List<JSONObject> events(long since) throws Exception {
      require(DiagnosticLog.currentRecorder() == recorder, "the same fixture recorder is active");
      List<String> lines = new ArrayList<>();
      synchronized (DiagnosticLog.FILES) {
        for (String name : List.of("previous.jsonl", "events.jsonl")) {
          File log = new File(folder, name);
          if (log.isFile()) lines.addAll(Files.readAllLines(log.toPath()));
        }
      }
      require(
          DiagnosticLog.currentRecorder() == recorder,
          "fixture recorder stayed active after reading");
      return eventsFromSession(lines, session, since);
    }

    private static List<JSONObject> eventsFromSession(
        List<String> lines, String session, long since) throws Exception {
      List<JSONObject> result = new ArrayList<>();
      for (String line : lines) {
        if (!line.contains("\"viewer.")
            && !line.contains("\"repository.")
            && !line.contains("\"task.start\"")) continue;
        JSONObject event = new JSONObject(line);
        if (session.equals(event.optString("session")) && event.optLong("ns") >= since)
          result.add(event);
      }
      return result;
    }

    private static void checkRetainedRows(String session) {
      try {
        List<String> lines = new ArrayList<>();
        for (String event : List.of("viewer.open", "repository.preview.start")) {
          JSONObject row =
              new JSONObject()
                  .put("event", event)
                  .put("request", 25)
                  .put("parent", 41)
                  .put("session", "retained-other-process")
                  .put("ns", 990000);
          lines.add(row.toString());
          lines.add(row.put("session", session).put("ns", 51).toString());
        }
        List<JSONObject> current = eventsFromSession(lines, session, 50);
        require(
            current.size() == 2 && current.stream().allMatch(row -> row.optLong("ns") == 51),
            "discard newer retained rows with colliding IDs from another process");
      } catch (Exception error) {
        throw new AssertionError("fixture retained-row check failed", error);
      }
    }

    void requireCold(PhotoRepository repo, PhotoRepository.Photo photo) throws IOException {
      String key = PhotoRepository.previewKey(photo);
      File cache = new File(fixture.getCacheDir(), "previews");
      require(
          !repo.prepared(photo)
              && !new File(cache, key + ".webp").exists()
              && !new File(cache, key + ".webp.json").exists()
              && !new File(cache, key + ".jpg").exists()
              && !new File(cache, key + ".json").exists(),
          "fixture compact and source are cold");
    }

    @Override
    public void close() {
      if (!attempted) return;
      try {
        if (recorder != null)
          require(DiagnosticLog.stopRecording(fixture, recorder), "stop isolated recorder");
      } finally {
        var restore = settings.edit();
        if (hadSetting) restore.putBoolean("record", previousSetting);
        else restore.remove("record");
        require(restore.commit(), "restore recording preference");
      }
    }
  }

  private static final class Directories implements AutoCloseable {
    final Path work;
    File original, partial;

    Directories(Path work) {
      this.work = work;
    }

    File writeRaw(String name) throws IOException {
      Path output = work.resolve(name);
      Bitmap bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
      try (var jpeg = new ByteArrayOutputStream()) {
        bitmap.eraseColor(Color.MAGENTA);
        require(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, jpeg), "encode synthetic pixels");
        Files.write(output, ExifParityData.embedded(1, jpeg.toByteArray()));
      } finally {
        bitmap.recycle();
      }
      return output.toFile();
    }

    @Override
    public void close() throws IOException {
      try {
        if (original != null) Files.deleteIfExists(original.toPath());
        if (partial != null) Files.deleteIfExists(partial.toPath());
      } finally {
        try (var paths = Files.walk(work)) {
          for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
            Files.deleteIfExists(path);
        }
      }
    }
  }

  private enum HeldOutcome {
    WAITING,
    DESCRIPTOR_RETURNED,
    INTERRUPTED,
    DEADLINE,
    OPEN_FAILED
  }

  private static final class Sources extends ContentProvider {
    private final Map<Uri, File> files;
    private final Uri heldUri, normalUri;
    private final boolean failHeldOpen;
    final CountDownLatch aEntered = new CountDownLatch(1), releaseA = new CountDownLatch(1);
    final CountDownLatch aFinished = new CountDownLatch(1), normalEntered = new CountDownLatch(1);
    final CountDownLatch selectedEntered = new CountDownLatch(1);
    final AtomicReference<Thread> aThread = new AtomicReference<>();
    volatile HeldOutcome heldOutcome = HeldOutcome.WAITING;
    volatile boolean releasedByTest;

    Sources(Uri heldUri, Uri normalUri, boolean failHeldOpen, Map<Uri, File> files) {
      this.heldUri = heldUri;
      this.normalUri = normalUri;
      this.failHeldOpen = failHeldOpen;
      this.files = files;
    }

    void releaseHeld() {
      releasedByTest = true;
      releaseA.countDown();
    }

    @Override
    public boolean onCreate() {
      return true;
    }

    @Override
    public String getType(Uri uri) {
      return "application/octet-stream";
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
      File file = files.get(uri);
      require(
          file != null && "r".equals(mode),
          "fixture provider permits only owned, read-only sources");
      if (heldUri.equals(uri)) {
        if (aThread.compareAndSet(null, Thread.currentThread())) return openHeld(file);
      } else if (normalUri.equals(uri)) normalEntered.countDown();
      else selectedEntered.countDown();
      return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private ParcelFileDescriptor openHeld(File file) throws FileNotFoundException {
      aEntered.countDown();
      try {
        if (!releaseA.await(TIMEOUT_SECONDS * 4L, TimeUnit.SECONDS)) {
          heldOutcome = HeldOutcome.DEADLINE;
          throw new FileNotFoundException("fixture release deadline");
        }
        try {
          if (failHeldOpen) throw new FileNotFoundException("injected held source open failure");
          ParcelFileDescriptor result =
              ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
          heldOutcome = HeldOutcome.DESCRIPTOR_RETURNED;
          return result;
        } catch (FileNotFoundException | RuntimeException failure) {
          heldOutcome = HeldOutcome.OPEN_FAILED;
          throw failure;
        }
      } catch (InterruptedException error) {
        heldOutcome = HeldOutcome.INTERRUPTED;
        Thread.currentThread().interrupt();
        throw new FileNotFoundException("fixture source interrupted");
      } finally {
        aFinished.countDown();
      }
    }

    @Override
    public Cursor query(
        Uri uri, String[] projection, String selection, String[] args, String order) {
      throw new UnsupportedOperationException("fixture provider is file-only");
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
      throw new UnsupportedOperationException();
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
      throw new UnsupportedOperationException();
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
      throw new UnsupportedOperationException();
    }
  }

  private static PhotoRepository.Photo photo(Uri uri, File source) {
    return new PhotoRepository.Photo(
        uri, source.getName(), source.getParentFile().getName() + "/", source.length(), 1, 0);
  }

  private static void ui(Instrumentation test, Runnable operation) {
    AtomicReference<Throwable> failure = new AtomicReference<>();
    test.runOnMainSync(
        () -> {
          try {
            operation.run();
          } catch (RuntimeException | AssertionError error) {
            failure.set(error);
          }
        });
    if (failure.get() instanceof RuntimeException error) throw error;
    if (failure.get() instanceof AssertionError error) throw error;
  }

  private static void await(String phase, Callable<Boolean> ready) throws Exception {
    long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
    do {
      if (ready.call()) return;
      Thread.sleep(25);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new Failure(phase);
  }

  private static boolean event(JSONObject row, String name) {
    return name.equals(row.optString("event"));
  }

  private static void require(boolean ok, String phase) {
    if (!ok) throw new Failure(phase);
  }

  @SuppressWarnings("unchecked")
  private static LruCache<String, Bitmap> thumbnailCache(MainActivity activity) {
    return (LruCache<String, Bitmap>) field(activity, "thumbs");
  }

  private static Object field(Object owner, String name) {
    try {
      var field = owner.getClass().getDeclaredField(name);
      field.setAccessible(true);
      return field.get(owner);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError("missing fixture field", error);
    }
  }

  private static void set(MainActivity activity, String name, Object value) {
    try {
      var field = MainActivity.class.getDeclaredField(name);
      field.setAccessible(true);
      field.set(activity, value);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError("missing gallery fixture field", error);
    }
  }

  private static void call(MainActivity activity, String name) {
    try {
      var method = MainActivity.class.getDeclaredMethod(name);
      method.setAccessible(true);
      method.invoke(activity);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError("missing gallery fixture entry", error);
    }
  }
}
