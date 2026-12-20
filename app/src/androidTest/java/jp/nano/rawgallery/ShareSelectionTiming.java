package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.Intent;
import android.net.Uri;
import android.view.View;
import java.util.*;
import java.util.concurrent.*;

/** Times the actual select-all action through the first rendered share menu on a disposable AVD. */
final class ShareSelectionTiming {
  static String run(Instrumentation t) throws Exception {
    MainActivity a =
        (MainActivity)
            t.startActivitySync(
                new Intent(t.getTargetContext(), MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
    try (RankingFixture rankings = new RankingFixture(a)) {
      GalleryScreenChecks.finishInitialIndex(t, a);
      rankings.store.awaitReady();
      List<PhotoRepository.Photo> photos = new ArrayList<>();
      List<List<Integer>> groups = new ArrayList<>();
      for (int i = 0; i < 10000; i++) {
        photos.add(
            new PhotoRepository.Photo(
                Uri.parse("file:///synthetic/share/" + i + ".jpg"),
                i + ".jpg",
                "/synthetic/share/",
                1024,
                i,
                0));
        groups.add(List.of(i));
      }
      TagDetailChecks.ui(
          t,
          () -> {
            RankingResultChecks.set(a, "photos", photos);
            RankingResultChecks.set(a, "bundles", groups);
            RankingResultChecks.set(a, "rankingStore", rankings.store);
            RankingResultChecks.set(a, "rankFilter", 0);
            RankingResultChecks.set(a, "albumHome", false);
            RankingResultChecks.set(a, "albumFolder", "/synthetic/share/");
            RankingResultChecks.set(a, "bestOnly", false);
            RankingResultChecks.set(a, "selecting", true);
            RankingResultChecks.call(a, "gallery");
          });
      GalleryScreenChecks.settle(t, a);
      StringBuilder times = new StringBuilder();
      for (int i = 0; i < 6; i++) {
        CountDownLatch frame = new CountDownLatch(1);
        long[] stamp = new long[4];
        TagDetailChecks.ui(
            t,
            () -> {
              View all = (View) RankingResultChecks.get(a, "selectionAll");
              View share = (View) RankingResultChecks.get(a, "selectionShare");
              stamp[0] = System.nanoTime();
              TagDetailChecks.require(all.performClick(), "select all");
              stamp[1] = System.nanoTime();
              TagDetailChecks.require(share.isEnabled() && share.performClick(), "share enabled");
              stamp[2] = System.nanoTime();
              ShareUi.Menu menu = (ShareUi.Menu) RankingResultChecks.get(a, "shareDialog");
              TagDetailChecks.require(menu.photos.equals(photos), "preserve full selection order");
              View decor = menu.getWindow().getDecorView();
              decor
                  .getViewTreeObserver()
                  .registerFrameCommitCallback(
                      () -> {
                        stamp[3] = System.nanoTime();
                        frame.countDown();
                      });
              decor.invalidate();
            });
        TagDetailChecks.require(frame.await(10, TimeUnit.SECONDS), "first share frame");
        times
            .append("\nselect_ms=")
            .append((stamp[1] - stamp[0]) / 1000000)
            .append(" share_ms=")
            .append((stamp[2] - stamp[1]) / 1000000)
            .append(" total_ms=")
            .append((stamp[3] - stamp[0]) / 1000000);
        TagDetailChecks.ui(
            t,
            () -> {
              ((ShareUi.Menu) RankingResultChecks.get(a, "shareDialog")).dismiss();
              ((View) RankingResultChecks.get(a, "selectionAll")).performClick();
            });
        t.waitForIdleSync();
      }
      return "PASS share selection timing count=10000 first=warmup" + times;
    } finally {
      TagDetailChecks.ui(t, a::finishAndRemoveTask);
    }
  }
}
