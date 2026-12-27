package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.view.View;
import com.google.android.material.snackbar.Snackbar;
import java.io.File;
import java.io.FileOutputStream;
import java.util.*;
import java.util.concurrent.*;

final class GalleryWaitChecks {
  static void run(Instrumentation test, MainActivity activity) throws Exception {
    GalleryScreenChecks.settle(test, activity);
    capture(test, activity, "photos");
    CountDownLatch release = new CountDownLatch(1), entered = new CountDownLatch(1);
    var blocker =
        GalleryIndex.WORKER.submit(
            () -> {
              entered.countDown();
              return release.await(15, TimeUnit.SECONDS);
            });
    try {
      if (!entered.await(10, TimeUnit.SECONDS)) throw new AssertionError("index queue");
      TagDetailChecks.ui(
          test,
          () -> {
            View grid = (View) RankingResultChecks.get(activity, "grid");
            ThumbnailCell cell = GalleryScreenChecks.firstPhoto(grid);
            if (cell == null || !cell.isShown()) throw new AssertionError("visible fixture");
            Object binding = cell.image.getTag();
            try {
              var patch = MainActivity.class.getDeclaredMethod("refreshPhotoCells", List.class);
              patch.setAccessible(true);
              if (!Boolean.TRUE.equals(
                      patch.invoke(activity, RankingResultChecks.get(activity, "photos")))
                  || binding != cell.image.getTag())
                throw new AssertionError("unchanged cell rebound");
            } catch (ReflectiveOperationException e) {
              throw new AssertionError(e);
            }
            GalleryRemount.state.change(
                null, RemountState.Change.READABLE, android.os.SystemClock.elapsedRealtime());
            cell.performClick();
            Object wait = RankingResultChecks.get(activity, "galleryWait");
            cell.performClick();
            if (!(wait instanceof Snackbar)
                || wait != RankingResultChecks.get(activity, "galleryWait")
                || (boolean) RankingResultChecks.get(activity, "detail"))
              throw new AssertionError("blocked tap feedback");
          });
      AlbumTagEntryChecks.waitFor(
          test,
          "visible wait",
          () -> {
            Snackbar bar = (Snackbar) RankingResultChecks.get(activity, "galleryWait");
            return bar != null && bar.getView().isShown() && bar.getView().getHeight() > 0;
          });
      Thread.sleep(350);
      capture(test, activity, "photo-wait");
    } finally {
      release.countDown();
    }
    if (!blocker.get(10, TimeUnit.SECONDS)) throw new AssertionError("index gate timed out");
    AlbumTagEntryChecks.waitFor(
        test,
        "wait clears on refresh",
        () ->
            !GalleryRemount.state.pending()
                && RankingResultChecks.get(activity, "galleryWait") == null);
  }

  private static void capture(Instrumentation test, MainActivity activity, String name)
      throws Exception {
    Bitmap image = test.getUiAutomation().takeScreenshot();
    try (var output =
        new FileOutputStream(
            new File(activity.getCacheDir(), "album-regression-" + name + ".png"))) {
      if (!image.compress(Bitmap.CompressFormat.PNG, 100, output))
        throw new AssertionError("capture");
    } finally {
      image.recycle();
    }
  }
}
