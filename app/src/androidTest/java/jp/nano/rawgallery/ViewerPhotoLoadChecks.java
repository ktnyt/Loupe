package jp.nano.rawgallery;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentCallbacks2;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.LruCache;
import android.util.Size;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

final class ViewerPhotoLoadChecks {
  static String run(Instrumentation test, String largeFixture) throws Exception {
    var context = test.getTargetContext();
    File folder =
        Files.createTempDirectory(context.getCacheDir().toPath(), "viewer-load-fixture-").toFile();
    MainActivity original =
        (MainActivity)
            test.startActivitySync(
                new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    MainActivity[] recreated = {null};
    try {
      GalleryScreenChecks.finishInitialIndex(test, original);
      PhotoRepository.Photo first = jpg(folder, "first.jpg", 96, Color.RED);
      PhotoRepository.Photo second = jpg(folder, "second.jpg", 120, Color.GREEN);
      Files.copy(
          new File(folder, "second.jpg").toPath(),
          new File(context.getCacheDir(), "viewer-synthetic.jpg").toPath(),
          java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      PhotoRepository.Photo odd = jpg(folder, "odd-size.jpg", 801, 601, Color.CYAN);
      checkThumbnailLimit(original, odd);
      String providerResult = checkProviderThumbnailLimit(test, original, odd, folder.getName());
      String largeResult = checkLargeDecode(largeFixture);
      PhotoRepository.Photo missing =
          new PhotoRepository.Photo(
              Uri.fromFile(new File(folder, "missing.jpg")),
              "missing.jpg",
              folder.getPath(),
              128,
              0,
              0);
      checkStages(test, original, first);
      TagDetailChecks.ui(
          test,
          () -> {
            RankingResultChecks.set(original, "photos", List.of(first, second, missing));
            RankingResultChecks.set(
                original, "bundles", List.of(List.of(0), List.of(1), List.of(2)));
            RankingResultChecks.set(original, "albumFolder", folder.getPath());
            RankingResultChecks.set(original, "burstMembers", null);
            RankingResultChecks.set(original, "pendingRestore", null);
            RankingResultChecks.call(original, "gallery");
          });
      GalleryScreenChecks.settle(test, original);
      checkTrimAndReload(
          test, original, first, jpg(folder, "trim-in-flight.jpg", 144, Color.WHITE));

      PhotoViewerUi[] superseded = new PhotoViewerUi[3];
      TagDetailChecks.ui(
          test,
          () -> {
            View tile =
                GalleryScreenChecks.firstPhoto((View) RankingResultChecks.get(original, "grid"));
            require(tile != null && tile.performClick(), "normal gallery photo cell click");
            superseded[0] = viewer(original);
            awaitWorker(original);
            click(original, "次の写真");
          });
      waitForFrame(test, original, 120);
      TagDetailChecks.ui(
          test,
          () -> {
            require(
                bitmap(superseded[0]) == null,
                "superseded success did not publish to its old view");
            click(original, "次の写真");
            superseded[1] = viewer(original);
            awaitWorker(original);
            click(original, "前の写真");
          });
      waitForFrame(test, original, 120);
      TagDetailChecks.ui(
          test,
          () -> {
            require(
                superseded[1].stage.findViewWithTag("viewer-original-recovery") == null,
                "old failure did not change its detached view");
            click(original, "次の写真");
          });
      awaitWorker(original);
      test.waitForIdleSync();
      TagDetailChecks.ui(
          test,
          () -> {
            require(
                viewer(original).stage.findViewWithTag("viewer-original-recovery") != null,
                "current failure still offers retry");
            click(original, "前の写真");
          });
      waitForFrame(test, original, 120);
      ViewerExifChecks.longPress(test, viewer(original).image);
      TagDetailChecks.ui(
          test,
          () -> {
            click(original, "前の写真");
            superseded[2] = viewer(original);
            awaitWorker(original);
            original.onBackPressed();
          });
      test.waitForIdleSync();
      TagDetailChecks.ui(
          test,
          () ->
              require(
                  bitmap(superseded[2]) == null
                      && !(boolean) RankingResultChecks.get(original, "detail"),
                  "leaving the viewer discards its pending image"));
      checkZoomReplacement(test, original, jpg(folder, "zoom.jpg", 1800, 1200, Color.BLUE), second);
      checkRecreation(test, original, recreated);
      return "PASS viewer stages and gallery click, long-press EXIF, rapid next/previous, stale/current failure, Back, "
          + "recreation, rejected delivery, odd-edge thumbnail, cache trim with in-flight gallery and placeholder delivery, reload, zoom/pan across "
          + "original replacement and reset on paging"
          + providerResult
          + largeResult;
    } finally {
      TagDetailChecks.ui(
          test,
          () -> {
            if (recreated[0] != null) recreated[0].finish();
            if (!original.isDestroyed()) original.finish();
          });
      test.waitForIdleSync();
      File[] created = folder.listFiles();
      if (created != null) for (File file : created) Files.deleteIfExists(file.toPath());
      Files.deleteIfExists(folder.toPath());
    }
  }

  private static void checkThumbnailLimit(MainActivity activity, PhotoRepository.Photo photo)
      throws Exception {
    var repository = new PhotoRepository(activity);
    Bitmap thumbnail = repository.thumbnailForDisplay(photo, 400, () -> false);
    try {
      require(
          thumbnail.getWidth() > 190 && thumbnail.getWidth() <= 201 && thumbnail.getHeight() <= 151,
          "an 801×601 prepared thumbnail decodes with sample 4 at a 400px upper bound");
    } finally {
      thumbnail.recycle();
    }
  }

  private static String checkProviderThumbnailLimit(
      Instrumentation test, MainActivity activity, PhotoRepository.Photo source, String name)
      throws Exception {
    var resolver = activity.getContentResolver();
    String path = "Pictures/LoupeSyntheticChecks/" + name + "/";
    var values = new ContentValues();
    values.put(MediaStore.MediaColumns.DISPLAY_NAME, name + ".jpg");
    values.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
    values.put(MediaStore.MediaColumns.RELATIVE_PATH, path);
    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
    Uri row = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
    require(row != null, "stage a disposable MediaStore image");
    try {
      try (var output = resolver.openOutputStream(row)) {
        require(output != null, "write the MediaStore image");
        Files.copy(new File(source.uri.getPath()).toPath(), output);
      }
      values.clear();
      values.put(MediaStore.MediaColumns.IS_PENDING, 0);
      require(resolver.update(row, values, null, null) == 1, "publish the MediaStore fixture");
      var photo = new PhotoRepository.Photo(row, name + ".jpg", path, source.size, 0, 0);
      Bitmap provider = resolver.loadThumbnail(row, new Size(400, 400), null);
      int providerWidth = provider.getWidth(), providerHeight = provider.getHeight();
      provider.recycle();

      ScrollingGrid[] grid = {null};
      int[] generation = {0};
      TagDetailChecks.ui(
          test,
          () -> {
            RankingResultChecks.set(activity, "photos", List.of(photo));
            RankingResultChecks.set(activity, "bundles", List.of(List.of(0)));
            RankingResultChecks.set(activity, "albumFolder", path);
            RankingResultChecks.call(activity, "gallery");
            grid[0] = (ScrollingGrid) RankingResultChecks.get(activity, "grid");
            generation[0] = (int) RankingResultChecks.get(activity, "generation");
          });
      require(grid[0] != null, "MediaStore gallery attached a grid");
      int displayed =
          awaitProviderThumbnail(
              test, activity, grid[0], generation[0], photo, providerWidth, providerHeight);
      return "; MediaStore " + providerWidth + "×" + providerHeight + " → long edge " + displayed;
    } finally {
      resolver.delete(row, null, null);
    }
  }

  private static int awaitProviderThumbnail(
      Instrumentation test,
      MainActivity activity,
      ScrollingGrid grid,
      int generation,
      PhotoRepository.Photo photo,
      int providerWidth,
      int providerHeight)
      throws Exception {
    // One no-op can finish on the free worker while the current provider request is still active.
    Class<?> imageLoad = Class.forName(MainActivity.class.getName() + "$ImageLoad");
    Field request = imageLoad.getDeclaredField("request");
    Field complete = imageLoad.getDeclaredField("complete");
    Field cancelled = imageLoad.getDeclaredField("cancelled");
    for (Field field : List.of(request, complete, cancelled)) field.setAccessible(true);
    var images = (ThreadPoolExecutor) RankingResultChecks.get(activity, "images");
    long deadline = SystemClock.uptimeMillis() + 15000;
    String[] state = {"none"};
    int[] displayed = {0};
    do {
      TagDetailChecks.ui(
          test,
          () -> {
            int currentGeneration = (int) RankingResultChecks.get(activity, "generation");
            boolean currentGrid = RankingResultChecks.get(activity, "grid") == grid;
            ThumbnailCell tile = currentGrid ? GalleryScreenChecks.firstPhoto(grid) : null;
            boolean attached = tile != null && tile.isAttachedToWindow();
            int position = attached ? grid.getPositionForView(tile) : -1;
            boolean target = position >= 0 && grid.getItemAtPosition(position) == photo;
            Object load = attached ? tile.image.getTag() : null;
            boolean loaded, stopped;
            long loadId;
            try {
              boolean hasLoad = imageLoad.isInstance(load);
              loaded = hasLoad && complete.getBoolean(load);
              stopped = hasLoad && cancelled.getBoolean(load);
              loadId = hasLoad ? request.getLong(load) : -1;
            } catch (IllegalAccessException e) {
              throw new AssertionError("MediaStore load fields unavailable", e);
            }
            state[0] =
                "generation="
                    + currentGeneration
                    + "/"
                    + generation
                    + " gridCurrent="
                    + currentGrid
                    + " attached="
                    + attached
                    + " target="
                    + target
                    + " request="
                    + loadId
                    + " complete="
                    + loaded
                    + " cancelled="
                    + stopped
                    + " active="
                    + images.getActiveCount()
                    + " queued="
                    + images.getQueue().size();
            if (!target || currentGeneration != generation || !loaded || stopped) return;

            require(
                tile.image.getDrawable() instanceof BitmapDrawable,
                "bound MediaStore image: " + state[0]);
            Bitmap bitmap = ((BitmapDrawable) tile.image.getDrawable()).getBitmap();
            require(
                "表示済み".contentEquals(tile.image.getStateDescription()),
                "final MediaStore image is displayed: " + state[0]);
            displayed[0] = Math.max(bitmap.getWidth(), bitmap.getHeight());
            require(
                displayed[0] == Math.min(400, Math.max(providerWidth, providerHeight)),
                "visible gallery bounds the provider thumbnail");
            require(
                Math.abs(
                        bitmap.getHeight()
                            - (double) bitmap.getWidth() * providerHeight / providerWidth)
                    <= 1,
                "visible MediaStore thumbnail preserves aspect ratio");
          });
      if (displayed[0] != 0) return displayed[0];
      Thread.sleep(16);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("Timed out waiting for current MediaStore thumbnail: " + state[0]);
  }

  private static String checkLargeDecode(String filename) throws Exception {
    if (filename == null) return " (8000px fixture omitted)";
    File file = new File(filename);
    require(file.isFile(), "large JPEG fixture exists");
    // Deliberately stale metadata: the display limit needs to use the actual compressed file.
    Bitmap image =
        PhotoRepository.bitmapBounded(
            new PhotoRepository.Preview(file, "fixture", 20, 10, 6), 4000);
    try {
      require(
          image.getWidth() == 3000 && image.getHeight() == 4000,
          "8000×6000 JPEG sampled before orientation");
      require(
          image.getAllocationByteCount() <= 4000L * 3000 * 4,
          "decoded 4000×3000 bitmap allocation");
      return "; 8000×6000 JPEG rotated display bitmap allocation=" + image.getAllocationByteCount();
    } finally {
      image.recycle();
    }
  }

  private static void checkTrimAndReload(
      Instrumentation test,
      MainActivity activity,
      PhotoRepository.Photo photo,
      PhotoRepository.Photo pending)
      throws Exception {
    var thumbnails = (LruCache<?, ?>) RankingResultChecks.get(activity, "thumbs");
    var placeholders = PreviewPlaceholders.get(activity);
    Field cacheField = PreviewPlaceholders.class.getDeclaredField("decoded");
    cacheField.setAccessible(true);
    var decoded = (LruCache<?, ?>) cacheField.get(placeholders);
    String key = PreviewPlaceholders.key(photo);
    Bitmap before = (Bitmap) thumbnails.snapshot().get(key + ":400");
    require(before != null, "visible gallery thumbnail is cached");
    placeholders.store(photo, before);
    Bitmap placeholder = loadPlaceholder(placeholders, photo);
    require(decoded.snapshot().get(key) == placeholder, "placeholder cache is populated");

    var images = (ExecutorService) RankingResultChecks.get(activity, "images");
    Field readsField = PreviewPlaceholders.class.getDeclaredField("reads");
    readsField.setAccessible(true);
    var reads = (ExecutorService) readsField.get(placeholders);
    var photos = RankingResultChecks.get(activity, "photos");
    var bundles = RankingResultChecks.get(activity, "bundles");
    String pendingKey = PreviewPlaceholders.key(pending);
    placeholders.store(pending, before);
    CountDownLatch held = new CountDownLatch(3);
    CountDownLatch releaseImages = new CountDownLatch(1), releaseReads = new CountDownLatch(1);
    List<Future<?>> gates = new ArrayList<>();
    ThumbnailCell[] cell = {null};
    Object[] request = {null};
    try {
      gates.add(holdWorker(images, held, releaseImages));
      gates.add(holdWorker(images, held, releaseImages));
      gates.add(holdWorker(reads, held, releaseReads));
      require(
          held.await(5, TimeUnit.SECONDS), "both image workers and placeholder reader are held");
      TagDetailChecks.ui(
          test,
          () -> {
            RankingResultChecks.set(activity, "photos", List.of(pending));
            RankingResultChecks.set(activity, "bundles", List.of(List.of(0)));
            RankingResultChecks.call(activity, "gallery");
          });
      ConsistencyLayoutChecks.frame(test, (View) RankingResultChecks.get(activity, "root"));
      TagDetailChecks.ui(
          test,
          () -> {
            cell[0] =
                GalleryScreenChecks.firstPhoto((View) RankingResultChecks.get(activity, "grid"));
            require(cell[0] != null, "the gallery attached a cell for the pending request");
            request[0] = cell[0].image.getTag();
            require(
                request[0] != null && cell[0].image.getDrawable() == null,
                "new gallery request is queued and hasn't delivered");
            activity.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN);
            activity.getApplication().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN);
            require(
                thumbnails.size() == 0 && decoded.size() == 0, "trim evicts both bitmap caches");
            require(
                !before.isRecycled() && !placeholder.isRecycled(), "display references stay valid");
          });

      releaseReads.countDown();
      reads.submit(() -> {}).get(5, TimeUnit.SECONDS);
      test.waitForIdleSync();
      TagDetailChecks.ui(
          test,
          () -> {
            require(
                cell[0].isAttachedToWindow()
                    && cell[0].image.getTag() == request[0]
                    && "読み込み中".equals(cell[0].image.getStateDescription())
                    && cell[0].image.getDrawable() instanceof BitmapDrawable,
                "pre-trim placeholder reaches the current gallery cell");
            require(
                !decoded.snapshot().containsKey(pendingKey),
                "pre-trim placeholder stays out of the LRU");
          });

      releaseImages.countDown();
      drainImageWorkers(images);
      test.waitForIdleSync();
      TagDetailChecks.ui(
          test,
          () -> {
            require(
                cell[0].isAttachedToWindow()
                    && cell[0].image.getTag() == request[0]
                    && "表示済み".equals(cell[0].image.getStateDescription())
                    && cell[0].image.getDrawable() instanceof BitmapDrawable finalImage
                    && finalImage.getBitmap().getWidth() == 144,
                "pre-trim thumbnail reaches the same current gallery cell");
            require(
                !thumbnails.snapshot().containsKey(pendingKey + ":400"),
                "pre-trim thumbnail stays out of the LRU");
            RankingResultChecks.call(activity, "gallery");
          });

      ConsistencyLayoutChecks.frame(test, (View) RankingResultChecks.get(activity, "root"));
      drainImageWorkers(images);
      test.waitForIdleSync();
      TagDetailChecks.ui(
          test,
          () -> {
            ThumbnailCell next =
                GalleryScreenChecks.firstPhoto((View) RankingResultChecks.get(activity, "grid"));
            Object cached = thumbnails.snapshot().get(pendingKey + ":400");
            require(
                next != null
                    && next.image.getTag() != request[0]
                    && next.image.getDrawable() instanceof BitmapDrawable image
                    && image.getBitmap() == cached,
                "post-trim gallery request displays and caches the thumbnail");
          });
      Bitmap again = loadPlaceholder(placeholders, pending);
      require(decoded.snapshot().get(pendingKey) == again, "post-trim placeholder is cached");
    } finally {
      releaseReads.countDown();
      releaseImages.countDown();
      try {
        for (Future<?> gate : gates) gate.get(5, TimeUnit.SECONDS);
        drainImageWorkers(images);
        reads.submit(() -> {}).get(5, TimeUnit.SECONDS);
      } finally {
        TagDetailChecks.ui(
            test,
            () -> {
              RankingResultChecks.set(activity, "photos", photos);
              RankingResultChecks.set(activity, "bundles", bundles);
              RankingResultChecks.call(activity, "gallery");
            });
        GalleryScreenChecks.settle(test, activity);
      }
    }
  }

  private static void drainImageWorkers(ExecutorService images) throws Exception {
    // An empty submission can pass while the other image worker still owns earlier work.
    CountDownLatch ready = new CountDownLatch(2), release = new CountDownLatch(1);
    try {
      holdWorker(images, ready, release);
      holdWorker(images, ready, release);
      require(ready.await(5, TimeUnit.SECONDS), "both image workers drained their earlier work");
    } finally {
      release.countDown();
    }
  }

  private static Future<?> holdWorker(
      ExecutorService executor, CountDownLatch held, CountDownLatch release) {
    return executor.submit(
        () -> {
          held.countDown();
          release.await();
          return null;
        });
  }

  private static Bitmap loadPlaceholder(
      PreviewPlaceholders placeholders, PhotoRepository.Photo photo) throws Exception {
    CountDownLatch loaded = new CountDownLatch(1);
    Bitmap[] result = {null};
    placeholders.load(
        photo,
        () -> true,
        bitmap -> {
          result[0] = bitmap;
          loaded.countDown();
        });
    require(loaded.await(5, TimeUnit.SECONDS), "fixture placeholder was delivered");
    return result[0];
  }

  private static void checkZoomReplacement(
      Instrumentation test,
      MainActivity activity,
      PhotoRepository.Photo photo,
      PhotoRepository.Photo next)
      throws Exception {
    RectF[] before = {null};
    File captures = new File(activity.getCacheDir(), "consistency-checks");
    require(captures.isDirectory() || captures.mkdirs(), "viewer capture directory");
    TagDetailChecks.ui(
        test,
        () -> {
          RankingResultChecks.set(activity, "photos", List.of(photo, next));
          RankingResultChecks.set(activity, "bundles", List.of(List.of(0), List.of(1)));
          RankingResultChecks.call(activity, "gallery");
        });
    GalleryScreenChecks.settle(test, activity);
    // ViewerPhotoLoad publishes its preview before acquiring this existing original-cache monitor.
    synchronized (OriginalCache.class) {
      TagDetailChecks.ui(
          test,
          () -> {
            ThumbnailCell tile =
                GalleryScreenChecks.firstPhoto((View) RankingResultChecks.get(activity, "grid"));
            require(tile != null && tile.performClick(), "open the zoom fixture from the gallery");
          });
      long deadline = SystemClock.uptimeMillis() + 10000;
      boolean[] preview = {false};
      do {
        TagDetailChecks.ui(
            test,
            () ->
                preview[0] =
                    "プレビューを表示しています。元のファイルを読み込んでいます"
                        .equals(viewer(activity).image.getStateDescription()));
        if (preview[0]) break;
        Thread.sleep(20);
      } while (SystemClock.uptimeMillis() < deadline);
      require(preview[0], "preview appears while original delivery is delayed");
      ConsistencyLayoutChecks.frame(test, viewer(activity).image);
      TagDetailChecks.ui(
          test,
          () -> {
            PhotoViewerUi current = viewer(activity);
            float center = current.image.getWidth() / 2f;
            ViewerScreenChecks.toggleZoom(current);
            long start = SystemClock.uptimeMillis();
            touch(current.image, start, start, MotionEvent.ACTION_DOWN, center);
            touch(current.image, start, start + 30, MotionEvent.ACTION_MOVE, center + 40);
            touch(current.image, start, start + 60, MotionEvent.ACTION_UP, center + 40);
            require(
                current.image.isZoomed() && current.image.photoBounds().centerX() > center + 10,
                "user zoomed and panned the preview");
            before[0] = current.image.photoBounds();
          });
      ConsistencyLayoutChecks.frame(test, viewer(activity).image);
      ConsistencyLayoutChecks.captureHardware(
          test,
          activity,
          (View) RankingResultChecks.get(activity, "root"),
          captures,
          "viewer-memory-preview-zoom");
    }
    waitForFrame(test, activity, 1800);
    TagDetailChecks.ui(
        test,
        () -> {
          PhotoViewerUi current = viewer(activity);
          RectF after = current.image.photoBounds();
          require(
              current.image.isZoomed()
                  && Math.abs(after.width() - before[0].width()) < 2
                  && Math.abs(after.centerX() - before[0].centerX()) < 2
                  && Math.abs(after.centerY() - before[0].centerY()) < 2,
              "original callback preserves both zoom and pan");
          require(
              current.image.createAccessibilityNodeInfo().getActionList().stream()
                  .anyMatch(action -> "全体を表示".equals(action.getLabel())),
              "zoom accessibility state survives replacement");
        });
    ConsistencyLayoutChecks.captureHardware(
        test,
        activity,
        (View) RankingResultChecks.get(activity, "root"),
        captures,
        "viewer-memory-original-zoom");
    TagDetailChecks.ui(test, () -> click(activity, "次の写真"));
    waitForFrame(test, activity, 120);
    TagDetailChecks.ui(
        test,
        () -> {
          require(!viewer(activity).image.isZoomed(), "a different photo starts fitted");
          activity.onBackPressed();
        });
    ConsistencyLayoutChecks.frame(test, (View) RankingResultChecks.get(activity, "root"));
    TagDetailChecks.ui(
        test,
        () -> {
          var returned = (android.widget.BaseAdapter) RankingResultChecks.get(activity, "adapter");
          require(
              !(boolean) RankingResultChecks.get(activity, "detail") && returned.getCount() == 2,
              "Back renders both zoom fixtures in the gallery");
        });
  }

  private static void touch(View view, long down, long time, int action, float x) {
    MotionEvent event = MotionEvent.obtain(down, time, action, x, view.getHeight() / 2f, 0);
    try {
      view.dispatchTouchEvent(event);
    } finally {
      event.recycle();
    }
  }

  private static void checkStages(
      Instrumentation test, MainActivity activity, PhotoRepository.Photo photo) {
    List<String> stages = new ArrayList<>();
    List<Bitmap> images = new ArrayList<>();
    ViewerPhotoLoad.read(
        activity,
        new PhotoRepository(activity),
        photo,
        new Handler(activity.getMainLooper()),
        () -> true,
        new ViewerPhotoLoad.Display() {
          @Override
          public void preview(PhotoRepository.Preview source, Bitmap image) {
            stages.add("preview");
            images.add(image);
          }

          @Override
          public void previewUnavailable() {
            stages.add("preview failed");
          }

          @Override
          public void original(PhotoRepository.Preview source, Bitmap image) {
            stages.add("original");
            images.add(image);
          }

          @Override
          public void originalUnavailable(boolean legacy) {
            if (legacy) throw new AssertionError("Local failure reported as legacy");
            stages.add("original failed");
          }
        });
    test.waitForIdleSync();
    TagDetailChecks.ui(
        test,
        () -> {
          require(stages.equals(List.of("preview", "original")), "staged loading order");
          try {
            require(
                images.get(0) != images.get(1) && images.stream().noneMatch(Bitmap::isRecycled),
                "two live images transferred to the receiver");
          } finally {
            for (Bitmap image : images) if (!image.isRecycled()) image.recycle();
          }
        });
  }

  private static void checkRecreation(
      Instrumentation test, MainActivity old, MainActivity[] recreated) throws Exception {
    HandlerThread delivery = new HandlerThread("viewer-fixture-delivery");
    Bitmap delayed = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888);
    Bitmap rejected = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888);
    CountDownLatch release = new CountDownLatch(1), delivered = new CountDownLatch(1);
    AtomicBoolean attached = new AtomicBoolean();
    Instrumentation.ActivityMonitor monitor =
        test.addMonitor(MainActivity.class.getName(), null, false);
    delivery.start();
    Handler handler = new Handler(delivery.getLooper());
    try {
      handler.post(
          () -> {
            try {
              release.await();
            } catch (InterruptedException stop) {
              Thread.currentThread().interrupt();
            }
          });
      ViewerPhotoLoad.postImage(
          handler, () -> !old.isDestroyed(), delayed, image -> attached.set(true));
      handler.post(delivered::countDown);
      TagDetailChecks.ui(test, old::recreate);
      Activity next = test.waitForMonitorWithTimeout(monitor, 15000);
      require(next instanceof MainActivity && next != old, "recreation reached a new activity");
      recreated[0] = (MainActivity) next;
      test.waitForIdleSync();
      require(old.isDestroyed(), "old activity destroyed before delayed delivery");
      release.countDown();
      require(
          delivered.await(10, TimeUnit.SECONDS) && delayed.isRecycled() && !attached.get(),
          "destroyed activity discards its pending bitmap");
      delivery.quitSafely();
      delivery.join(10000);
      require(!delivery.isAlive(), "fixture delivery loop stopped");
      ViewerPhotoLoad.postImage(handler, () -> true, rejected, image -> attached.set(true));
      require(rejected.isRecycled() && !attached.get(), "failed handler post frees the bitmap");
    } finally {
      test.removeMonitor(monitor);
      release.countDown();
      delivery.quitSafely();
      delivery.join(10000);
      if (!delayed.isRecycled()) delayed.recycle();
      if (!rejected.isRecycled()) rejected.recycle();
    }
  }

  private static PhotoRepository.Photo jpg(File folder, String filename, int width, int color)
      throws Exception {
    return jpg(folder, filename, width, 80, color);
  }

  private static PhotoRepository.Photo jpg(
      File folder, String filename, int width, int height, int color) throws Exception {
    File file = new File(folder, filename);
    Bitmap image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    try (FileOutputStream out = new FileOutputStream(file)) {
      image.eraseColor(color);
      if (height > 80) {
        Canvas canvas = new Canvas(image);
        Paint mark = new Paint(Paint.ANTI_ALIAS_FLAG);
        mark.setColor(Color.WHITE);
        canvas.drawCircle(width * 0.36f, height * 0.45f, height * 0.065f, mark);
        mark.setColor(Color.YELLOW);
        canvas.drawRect(width * 0.54f, height * 0.43f, width * 0.62f, height * 0.57f, mark);
      }
      require(image.compress(Bitmap.CompressFormat.JPEG, 85, out), "synthetic JPEG");
    } finally {
      image.recycle();
    }
    if ("second.jpg".equals(filename)) ViewerExifChecks.seed(file);
    return new PhotoRepository.Photo(
        Uri.fromFile(file), filename, folder.getPath(), file.length(), 0, 0);
  }

  private static void waitForFrame(Instrumentation test, MainActivity activity, int width)
      throws Exception {
    awaitWorker(activity);
    test.waitForIdleSync();
    ConsistencyLayoutChecks.frame(test, (View) RankingResultChecks.get(activity, "root"));
    TagDetailChecks.ui(
        test,
        () -> {
          Bitmap image = bitmap(viewer(activity));
          require(
              image != null
                  && !image.isRecycled()
                  && image.getWidth() == width
                  && "元のファイルを表示しています".contentEquals(viewer(activity).image.getStateDescription()),
              "current viewer rendered the intended original, width=" + width);
        });
  }

  private static void awaitWorker(MainActivity activity) {
    try {
      ((Future<?>) RankingResultChecks.get(activity, "viewing")).get(10, TimeUnit.SECONDS);
    } catch (Exception error) {
      throw new AssertionError(error);
    }
  }

  private static PhotoViewerUi viewer(MainActivity activity) {
    return (PhotoViewerUi) ((ViewGroup) RankingResultChecks.get(activity, "root")).getChildAt(0);
  }

  private static Bitmap bitmap(PhotoViewerUi view) {
    try {
      Field field = ZoomImageView.class.getDeclaredField("bitmap");
      field.setAccessible(true);
      return (Bitmap) field.get(view.image);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError(error);
    }
  }

  private static void click(MainActivity activity, String action) {
    Button button = viewer(activity).actionButton(action);
    require(
        button != null && button.isEnabled() && button.performClick(), "viewer action " + action);
  }

  private static void require(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }
}
