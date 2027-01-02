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
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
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
      assertPausedRefresh(test, activity, handler, observer, refresh);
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
      return "PASS media-observer-lifecycle: refresh defers changes until resume, preserves unchanged"
          + " grids, coalesces manual moves, renders relocated thumbnails, and ignores callbacks"
          + " after destruction\n";
    } finally {
      TagDetailChecks.ui(
          test,
          () -> {
            handler.removeCallbacks(refresh);
            if (!activity.isFinishing()) activity.finish();
          });
    }
  }

  private static void assertPausedRefresh(
      Instrumentation test,
      MainActivity activity,
      Handler handler,
      ContentObserver observer,
      Runnable refresh)
      throws Exception {
    var requests = (IndexRefreshRequests) RankingResultChecks.get(activity, "refreshRequests");
    long version = activity.indexUpdates.version();
    CountDownLatch releaseIndex = new CountDownLatch(1);
    try {
      holdWorker(GalleryIndex.WORKER, releaseIndex, "index worker before pause");
      TagDetailChecks.ui(
          test,
          () -> {
            refresh.run();
            refresh.run();
            TagDetailChecks.require(requests.running(), "foreground refresh queued behind worker");
            observer.onChange(false);
            TagDetailChecks.require(handler.hasCallbacks(refresh), "refresh queued before pause");
            activity.onPause();
            TagDetailChecks.require(!handler.hasCallbacks(refresh), "pause removes queued refresh");
            observer.onChange(false);
            observer.onChange(false);
            TagDetailChecks.require(
                !handler.hasCallbacks(refresh), "paused observer ignores changes");
          });
      releaseIndex.countDown();
      DiagnosticChecks.waitFor(test, () -> !requests.running());
      TagDetailChecks.ui(
          test,
          () -> {
            TagDetailChecks.require(
                activity.indexUpdates.version() == version,
                "neither the queued request nor its follow-up publishes while paused");
            refresh.run();
            TagDetailChecks.require(
                !requests.running(), "late callback cannot start a paused scan");
          });
    } finally {
      releaseIndex.countDown();
      TagDetailChecks.ui(
          test,
          () -> {
            if (!(boolean) RankingResultChecks.get(activity, "albumForeground"))
              activity.onResume();
          });
    }
    DiagnosticChecks.waitFor(
        test,
        () ->
            activity.indexUpdates.version() == version + 1
                && !requests.running()
                && !activity.indexUpdates.pending());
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
    long[] previousVersion = new long[1];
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
    CountDownLatch releaseIndex = new CountDownLatch(1), releaseScans = new CountDownLatch(1);
    TagDetailChecks.ui(test, () -> adapter.registerDataSetObserver(changes));
    try {
      // Keep each read visible in the queue until the test has checked its ordering.
      holdWorker(GalleryIndex.WORKER, releaseIndex, "index worker");
      holdWorker(scans, releaseScans, "list reader");
      TagDetailChecks.ui(
          test,
          () -> {
            handler.removeCallbacks(refresh);
            observer.onChange(false);
            observer.onChange(false);
            TagDetailChecks.require(
                handler.hasCallbacks(refresh), "live media notifications schedule refresh");
            handler.removeCallbacks(refresh);
            previousVersion[0] = activity.indexUpdates.version();
            TagDetailChecks.require(
                scans.getQueue().isEmpty(), gridField + " starts without reads");
            refresh.run();
          });
      TagDetailChecks.ui(
          test,
          () ->
              TagDetailChecks.require(
                  scans.getQueue().isEmpty(), gridField + " refresh does not read the old index"));
      releaseIndex.countDown();
      awaitQueuedRead(test, activity, scans, gridField, previousVersion[0]);
      releaseScans.countDown();
      scans.submit(() -> {}).get(15, TimeUnit.SECONDS);
      TagDetailChecks.ui(
          test,
          () -> {
            StatusView status = (StatusView) RankingResultChecks.get(activity, "listStatus");
            TagDetailChecks.require(
                grid == RankingResultChecks.get(activity, gridField)
                    && adapter == grid.getAdapter()
                    && redraws[0] == 0
                    && !status.isClickable()
                    && !activity.indexUpdates.pending(),
                "unchanged " + gridField + " keeps its adapter and does not redraw");
          });
    } finally {
      releaseIndex.countDown();
      releaseScans.countDown();
      TagDetailChecks.ui(test, () -> adapter.unregisterDataSetObserver(changes));
    }
  }

  private static void awaitQueuedRead(
      Instrumentation test,
      MainActivity activity,
      ThreadPoolExecutor scans,
      String gridField,
      long previousVersion) {
    long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(30);
    boolean[] ready = {false};
    do {
      TagDetailChecks.ui(
          test,
          () ->
              ready[0] =
                  activity.indexUpdates.version() > previousVersion
                      && activity.indexUpdates.pending()
                      && !scans.getQueue().isEmpty());
      if (ready[0]) return;
      SystemClock.sleep(20);
    } while (SystemClock.uptimeMillis() < deadline);
    TagDetailChecks.ui(
        test,
        () ->
            PhotoStorageChecks.require(
                false,
                gridField
                    + " refresh timeout: previousVersion="
                    + previousVersion
                    + ", currentVersion="
                    + activity.indexUpdates.version()
                    + ", pending="
                    + activity.indexUpdates.pending()
                    + ", queuedReads="
                    + scans.getQueue().size()));
  }

  private static void holdWorker(Executor executor, CountDownLatch release, String name)
      throws InterruptedException {
    CountDownLatch entered = new CountDownLatch(1);
    executor.execute(
        () -> {
          entered.countDown();
          try {
            release.await();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
        });
    TagDetailChecks.require(
        entered.await(15, TimeUnit.SECONDS), name + " did not reach the barrier");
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
    PhotoMoveStatus before = PhotoMoveStatus.current();
    TagDetailChecks.require(!before.running(), "manual move fixture starts idle");
    long indexVersion = activity.indexUpdates.version();
    CountDownLatch releaseScans = new CountDownLatch(1);
    try {
      holdWorker(scans, releaseScans, "list reader during manual move");
      PhotoMoveStatus.publish(runningManualMove(0));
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
            int queuedReads = scans.getQueue().size();
            View root = (View) RankingResultChecks.get(activity, "root");
            ExpressiveUiChecks.find(root, LibraryTabs.class).destinationView(1).performClick();
            TagDetailChecks.require(
                (boolean) RankingResultChecks.get(activity, "albumHome")
                    && scans.getQueue().size() > queuedReads,
                "album tab navigation and its list load stay available during a move");
          });
      releaseScans.countDown();
      assertSameManualMoveVersion(test, activity, handler, refresh, indexVersion);
      PhotoMoveStatus.publish(runningManualMove(1));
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
      PhotoMoveStatus.publish(runningManualMove(2));
      assertAppliedManualMoveVersion(test, activity, handler, refresh, indexVersion + 3, true);
      TagDetailChecks.ui(
          test,
          () -> {
            activity.onPause();
            TagDetailChecks.require(!handler.hasCallbacks(refresh), "pause stops move polling");
            activity.onResume();
            TagDetailChecks.require(handler.hasCallbacks(refresh), "resume restarts move polling");
            // Finish after the resume request, without a further MediaStore notification.
            PhotoMoveStatus.publish(before);
            handler.removeCallbacks(refresh);
            refresh.run();
          });
      assertAppliedManualMoveVersion(test, activity, handler, refresh, indexVersion + 5, false);
    } finally {
      releaseScans.countDown();
      PhotoMoveStatus.publish(before);
    }
  }

  private static PhotoMoveStatus runningManualMove(int completed) {
    return new PhotoMoveStatus(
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
                handler.hasCallbacks(refresh) && activity.indexUpdates.version() == version,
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
            PhotoMoveStatus.current().running() == running
                && handler.hasCallbacks(refresh) == running
                && activity.indexUpdates.version() == version
                && !activity.indexUpdates.pending());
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
              PhotoMoveState.FailureReason.SOURCE_IDENTITY);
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
              PhotoMoveState.FailureReason.TARGET_PIN);
      var pin = new MediaRevision(relocatedUri, "sd", 5, 6);
      var editedPin = new MediaRevision(relocatedUri, "sd", 5, 7);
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
              PhotoMoveState.FailureReason.TARGET_PIN);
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
