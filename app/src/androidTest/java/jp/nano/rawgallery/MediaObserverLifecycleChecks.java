package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.Intent;
import android.database.ContentObserver;
import android.database.DataSetObserver;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.widget.ImageView;
import android.widget.ListAdapter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class MediaObserverLifecycleChecks {
  static String run(Instrumentation test) throws Exception {
    MainActivity activity =
        (MainActivity)
            test.startActivitySync(
                new Intent(test.getTargetContext(), MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    Handler handler = (Handler) RankingResultChecks.get(activity, "main");
    ContentObserver observer = (ContentObserver) RankingResultChecks.get(activity, "mediaObserver");
    Runnable refresh = (Runnable) RankingResultChecks.get(activity, "mediaChanged");
    ThreadPoolExecutor scans = (ThreadPoolExecutor) RankingResultChecks.get(activity, "scans");
    try {
      GalleryScreenChecks.finishInitialIndex(test, activity);
      assertStableRefresh(test, activity, handler, observer, refresh, scans, "albumGridView");
      TagDetailChecks.ui(
          test,
          () -> {
            View root = (View) RankingResultChecks.get(activity, "root");
            ExpressiveUiChecks.find(root, LibraryTabs.class).destinationView(0).performClick();
          });
      GalleryScreenChecks.settle(test, activity);
      assertStableRefresh(test, activity, handler, observer, refresh, scans, "grid");
      assertManualMoveRefresh(test, activity, handler, observer, refresh, scans);
      assertRelocatedThumbnail(test, activity);

      TagDetailChecks.ui(
          test,
          () -> {
            handler.removeCallbacks(refresh);
            handler.postDelayed(refresh, 60_000);
            TagDetailChecks.require(
                handler.hasCallbacks(refresh), "refresh queued before destruction");
            activity.finish();
          });
      awaitDestruction(test, activity);

      TagDetailChecks.ui(
          test,
          () -> {
            TagDetailChecks.require(scans.isShutdown(), "activity shuts down scans");
            TagDetailChecks.require(
                !handler.hasCallbacks(refresh), "destruction removes queued refresh");
            observer.onChange(false);
            boolean requeued = handler.hasCallbacks(refresh);
            handler.removeCallbacks(refresh);
            boolean rejected = false;
            try {
              refresh.run();
            } catch (RejectedExecutionException expectedOnUnfixedBuilds) {
              rejected = true;
            }
            if (requeued || rejected) {
              Log.e(
                  "LoupeMediaFixture",
                  "destroyed media refresh: requeued=" + requeued + ", rejected=" + rejected);
              throw new AssertionError("destroyed activity accepts late media refresh");
            }
          });
      return "PASS media-observer-lifecycle: refresh preserves unchanged grids, coalesces manual moves, renders relocated thumbnails, and ignores callbacks after destruction\n";
    } finally {
      TagDetailChecks.ui(
          test,
          () -> {
            handler.removeCallbacks(refresh);
            if (!activity.isFinishing()) activity.finish();
          });
    }
  }

  private static void assertStableRefresh(
      Instrumentation test,
      MainActivity activity,
      Handler handler,
      ContentObserver observer,
      Runnable refresh,
      ThreadPoolExecutor scans,
      String gridField)
      throws Exception {
    long[] previousTasks = new long[1];
    int[] redraws = new int[1];
    ScrollingGrid grid = (ScrollingGrid) RankingResultChecks.get(activity, gridField);
    ListAdapter adapter = grid.getAdapter();
    DataSetObserver changes =
        new DataSetObserver() {
          @Override
          public void onChanged() {
            redraws[0]++;
          }

          @Override
          public void onInvalidated() {
            redraws[0]++;
          }
        };
    TagDetailChecks.ui(
        test,
        () -> {
          adapter.registerDataSetObserver(changes);
          handler.removeCallbacks(refresh);
          observer.onChange(false);
          observer.onChange(false);
          TagDetailChecks.require(
              handler.hasCallbacks(refresh), "live media notifications schedule refresh");
          handler.removeCallbacks(refresh);
          previousTasks[0] = scans.getTaskCount();
          refresh.run();
          TagDetailChecks.require(
              scans.getTaskCount() == previousTasks[0], "refresh does not read the old index");
        });
    GalleryIndex.WORKER.submit(() -> {}).get(30, TimeUnit.SECONDS);
    test.waitForIdleSync();
    TagDetailChecks.require(
        scans.getTaskCount() > previousTasks[0], "live refresh reads the index");
    GalleryScreenChecks.settle(test, activity);
    TagDetailChecks.ui(
        test,
        () -> {
          adapter.unregisterDataSetObserver(changes);
          StatusView status = (StatusView) RankingResultChecks.get(activity, "listStatus");
          TagDetailChecks.require(
              grid == RankingResultChecks.get(activity, gridField)
                  && adapter == grid.getAdapter()
                  && redraws[0] == 0
                  && !status.isClickable()
                  && !(boolean) RankingResultChecks.get(activity, "pendingIndexUpdate"),
              "unchanged " + gridField + " keeps its adapter and does not redraw");
        });
  }

  /** Simulates service state transitions without starting a move or touching an original. */
  private static void assertManualMoveRefresh(
      Instrumentation test,
      MainActivity activity,
      Handler handler,
      ContentObserver observer,
      Runnable refresh,
      ThreadPoolExecutor scans)
      throws Exception {
    Field state = PhotoMoveService.class.getDeclaredField("state");
    state.setAccessible(true);
    PhotoMoveService.State before = PhotoMoveService.state();
    TagDetailChecks.require(!before.running(), "manual move fixture starts idle");
    long indexVersion = (long) RankingResultChecks.get(activity, "indexUpdateVersion");
    try {
      state.set(null, runningManualMove(0));
      TagDetailChecks.ui(
          test,
          () -> {
            observer.onChange(false);
            handler.removeCallbacks(refresh);
            refresh.run();
            TagDetailChecks.require(
                handler.hasCallbacks(refresh), "manual move delays media refresh");
            observer.onChange(false);
            observer.onChange(false);
            long tasks = scans.getTaskCount();
            View root = (View) RankingResultChecks.get(activity, "root");
            ExpressiveUiChecks.find(root, LibraryTabs.class).destinationView(1).performClick();
            TagDetailChecks.require(
                (boolean) RankingResultChecks.get(activity, "albumHome")
                    && scans.getTaskCount() > tasks,
                "album tab navigation and its list load stay available during a move");
          });
      assertSameManualMoveVersion(test, activity, handler, refresh, indexVersion);
      state.set(null, runningManualMove(1));
      assertAppliedManualMoveVersion(test, activity, handler, refresh, indexVersion + 1, true);
      TagDetailChecks.ui(
          test,
          () -> {
            observer.onChange(false);
            observer.onChange(false);
          });
      assertSameManualMoveVersion(test, activity, handler, refresh, indexVersion + 1);
      // A slow file must not hide unrelated MediaStore changes until the file completes.
      assertAppliedManualMoveVersion(test, activity, handler, refresh, indexVersion + 2, true);
      state.set(null, runningManualMove(2));
      assertAppliedManualMoveVersion(test, activity, handler, refresh, indexVersion + 3, true);
      state.set(null, before);
      assertAppliedManualMoveVersion(test, activity, handler, refresh, indexVersion + 4, false);
    } finally {
      state.set(null, before);
    }
  }

  private static PhotoMoveService.State runningManualMove(int completed) {
    return new PhotoMoveService.State(
        true, new PhotoMoveStore.Batch("fixture-volume", 3, 0, completed), null);
  }

  private static void assertSameManualMoveVersion(
      Instrumentation test, MainActivity activity, Handler handler, Runnable refresh, long version)
      throws Exception {
    SystemClock.sleep(1_150);
    TagDetailChecks.ui(
        test,
        () ->
            TagDetailChecks.require(
                handler.hasCallbacks(refresh)
                    && (long) RankingResultChecks.get(activity, "indexUpdateVersion") == version,
                "notifications for the same completed count do not trigger repeated refreshes"));
  }

  private static void assertAppliedManualMoveVersion(
      Instrumentation test,
      MainActivity activity,
      Handler handler,
      Runnable refresh,
      long version,
      boolean running)
      throws Exception {
    DiagnosticChecks.waitFor(
        test,
        () ->
            PhotoMoveService.state().running() == running
                && handler.hasCallbacks(refresh) == running
                && (long) RankingResultChecks.get(activity, "indexUpdateVersion") == version
                && !(boolean) RankingResultChecks.get(activity, "pendingIndexUpdate"));
  }

  /** Builds synthetic read pins and exercises the actual asynchronous thumbnail binder. */
  private static void assertRelocatedThumbnail(Instrumentation test, MainActivity activity)
      throws Exception {
    File source = File.createTempFile("move-source-", ".jpg", activity.getCacheDir());
    File target = File.createTempFile("move-target-", ".jpg", activity.getCacheDir());
    File edited = File.createTempFile("move-edited-", ".jpg", activity.getCacheDir());
    try {
      writeThumbnailFixture(source, Color.RED);
      Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
      writeThumbnailFixture(edited, Color.BLUE);
      Uri originalUri = Uri.fromFile(source);
      Uri relocatedUri = Uri.fromFile(target);
      var old =
          new PhotoMove.StagedRead(
              originalUri,
              null,
              "primary",
              1,
              2,
              "source",
              source.length(),
              "same",
              PhotoMove.FailureReason.SOURCE_IDENTITY);
      var moved =
          new PhotoMove.StagedRead(
              relocatedUri,
              null,
              "sd",
              5,
              6,
              "target",
              target.length(),
              "same",
              PhotoMove.FailureReason.TARGET_PIN);
      var pin = new PhotoRepository.MediaRevision(relocatedUri, "sd", 5, 6);
      var editedPin = new PhotoRepository.MediaRevision(relocatedUri, "sd", 5, 7);
      TagDetailChecks.require(
          MainActivity.verifiedRelocation(old, moved, pin), "verified relocation");
      TagDetailChecks.require(
          !MainActivity.verifiedRelocation(old, moved, editedPin),
          "same logical photo at an edited revision cannot reuse the earlier thumbnail");
      var different =
          new PhotoMove.StagedRead(
              relocatedUri,
              null,
              "sd",
              5,
              6,
              "target",
              target.length(),
              "different",
              PhotoMove.FailureReason.TARGET_PIN);
      TagDetailChecks.require(
          !MainActivity.verifiedRelocation(old, different, pin),
          "different contents cannot reuse pixels");

      PhotoRepository repository =
          (PhotoRepository) RankingResultChecks.get(activity, "repository");
      var original = new PhotoRepository.Photo(originalUri, "move.jpg", "", source.length(), 1, 0);
      Bitmap previous = repository.thumbnailForDisplay(original, 400, () -> false);
      var movedPhoto =
          new PhotoRepository.Photo(relocatedUri, "move.jpg", "", target.length(), 2, 0);
      var editedPhoto =
          new PhotoRepository.Photo(Uri.fromFile(edited), "move.jpg", "", edited.length(), 3, 0);
      ImageView image = new ImageView(activity);
      TagDetailChecks.ui(test, () -> activity.setContentView(image));
      bindWithBlockedDecode(test, activity, image, movedPhoto, previous, Color.RED);
      bindWithBlockedDecode(test, activity, image, editedPhoto, null, Color.BLUE);
    } finally {
      source.delete();
      target.delete();
      edited.delete();
    }
  }

  private static void bindWithBlockedDecode(
      Instrumentation test,
      MainActivity activity,
      ImageView image,
      PhotoRepository.Photo photo,
      Bitmap previous,
      int expectedColor)
      throws Exception {
    Method binder =
        MainActivity.class.getDeclaredMethod(
            "scrollingThumbnailInto",
            ImageView.class,
            PhotoRepository.Photo.class,
            int.class,
            Consumer.class);
    binder.setAccessible(true);
    Method key =
        MainActivity.class.getDeclaredMethod("imageKey", PhotoRepository.Photo.class, int.class);
    key.setAccessible(true);
    Map<String, Bitmap> provisional = new HashMap<>();
    if (previous != null) provisional.put((String) key.invoke(activity, photo, 400), previous);
    CountDownLatch entered = new CountDownLatch(2), release = new CountDownLatch(1);
    ThreadPoolExecutor images = (ThreadPoolExecutor) RankingResultChecks.get(activity, "images");
    Runnable blocker =
        () -> {
          entered.countDown();
          try {
            release.await();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
        };
    images.execute(blocker);
    images.execute(blocker);
    try {
      TagDetailChecks.require(entered.await(5, TimeUnit.SECONDS), "destination decoder blocked");
      TagDetailChecks.ui(
          test,
          () -> {
            RankingResultChecks.set(activity, "relocatedThumbnails", provisional);
            try {
              binder.invoke(activity, image, photo, 400, (Consumer<Boolean>) success -> {});
            } catch (ReflectiveOperationException error) {
              throw new AssertionError(error);
            }
          });
      SystemClock.sleep(350);
      TagDetailChecks.ui(
          test,
          () ->
              TagDetailChecks.require(
                  pixel(image) == (previous == null ? Color.TRANSPARENT : Color.RED),
                  "only verified moves retain their visible image through a delayed decode"));
    } finally {
      release.countDown();
    }
    DiagnosticChecks.waitFor(
        test,
        () ->
            pixel(image) == expectedColor
                && image.getDrawable() instanceof BitmapDrawable drawable
                && drawable.getBitmap() != previous);
  }

  private static int pixel(ImageView image) {
    if (!(image.getDrawable() instanceof BitmapDrawable drawable)) return Color.TRANSPARENT;
    int color = drawable.getBitmap().getPixel(0, 0);
    if (Color.red(color) > 180 && Color.green(color) < 70 && Color.blue(color) < 70)
      return Color.RED;
    if (Color.blue(color) > 180 && Color.red(color) < 70 && Color.green(color) < 70)
      return Color.BLUE;
    return color;
  }

  private static void writeThumbnailFixture(File file, int color) throws IOException {
    Bitmap bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888);
    bitmap.eraseColor(color);
    try (var output = new FileOutputStream(file)) {
      if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 100, output))
        throw new IOException("Could not create thumbnail fixture");
    } finally {
      bitmap.recycle();
    }
  }

  private static void awaitDestruction(Instrumentation test, MainActivity activity) {
    long deadline = SystemClock.uptimeMillis() + 5000;
    boolean[] destroyed = {false};
    do {
      TagDetailChecks.ui(test, () -> destroyed[0] = activity.isDestroyed());
      if (destroyed[0]) return;
      SystemClock.sleep(20);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("real Activity destruction did not finish");
  }
}
