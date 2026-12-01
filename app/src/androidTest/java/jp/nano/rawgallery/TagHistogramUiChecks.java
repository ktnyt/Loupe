package jp.nano.rawgallery;

import android.app.Dialog;
import android.app.Instrumentation;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Exercises the live teaching screen against a separate store and whole-library photo inventory.
 */
final class TagHistogramUiChecks {
  static void run(
      Instrumentation test, List<PhotoRepository.Photo> photos, File captures, String prefix)
      throws Exception {
    Context context = test.getTargetContext();
    IndexSignatureChecks.checkTagPhotoInventory(context);
    String db = "confidence-histogram-" + UUID.randomUUID() + ".db";
    String cache = "confidence-histogram-features-" + UUID.randomUUID() + ".db";
    var unknown = fixture(context, "confidence-synthetic-histogram-unscored.jpg");
    var video = fixture(context, "confidence-synthetic-histogram-video.mp4");
    var removed = fixture(context, "confidence-synthetic-histogram-removed.jpg");
    var inventory = new ArrayList<>(photos);
    inventory.addAll(List.of(unknown, video, photos.get(0)));
    TagActivity activity = null;
    try {
      TagStore.Tag tag;
      TagStore.Tag insufficient;
      try (TagStore store = new TagStore(context, db);
          PhotoFeatures.Cache features = new PhotoFeatures.Cache(context, cache)) {
        tag = store.create("ミカヅキインコ");
        insufficient = store.create("見本が足りないタグ");
        var ids = new ArrayList<String>();
        Map<String, Double> scores = new HashMap<>();
        for (int i = 0; i < photos.size(); i++) {
          var photo = photos.get(i);
          ids.add(store.photoId(photo, true));
          String source = TagStore.source(photo);
          scores.put(source, i % 2 == 0 ? .9 : .1);
          byte[] vector = new byte[1024];
          vector[i % 2] = 120;
          vector[1 - i % 2] = 10;
          ContentValues value = new ContentValues();
          value.put("source", source);
          value.put("pipeline", PhotoFeatures.PIPELINE);
          value.put("vector", vector);
          features.getWritableDatabase().insertOrThrow("features", null, value);
        }
        scores.put(TagStore.source(video), 1d);
        scores.put(TagStore.source(removed), 1d);
        store.record("histogram-yes", tag.id, ids.get(1), 0, TagJudgments.Value.ASSIGNED);
        store.record("histogram-no", tag.id, ids.get(0), 0, TagJudgments.Value.EXCLUDED);
        TagScores models = new TagScores(store);
        long epoch = models.enable(tag.id);
        try (PhotoFeatures cached = new PhotoFeatures(context, cache)) {
          var model = TagConfidence.fit(cached.allCached(), models.labels(tag.id), () -> false);
          require(
              models.publish(
                  tag.id, epoch, store.judgmentRevision(tag.id), model, scores, () -> false),
              "seed completed raw score snapshot");
        }
      }

      activity =
          (TagActivity)
              test.startActivitySync(
                  TagFixtureIsolation.intent(context, db, cache).putExtra("folder", "合成アルバム"));
      TagActivity a = activity;
      ConfidenceUiChecks.idle(test, a);
      TagFixtureIsolation.assertGuard(a);
      ui(
          test,
          () -> {
            a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            TagDetailChecks.set(a, "histogramFixturePhotos", inventory);
            TagDetailChecks.set(a, "tag", tag);
            ((List<PhotoRepository.Photo>) get(a, "photos")).addAll(photos.subList(0, 5));
            ((List<String>) get(a, "photoIds")).addAll(java.util.Collections.nCopies(5, null));
            call(a, "showTag");
          });
      ConfidenceUiChecks.idle(test, a);
      require(
          get(a, "histogramView") == null && data(a) == null,
          "ordinary tag detail has no histogram and loads no histogram data");
      enterTeaching(test, a);

      TagScoreHistogramUi.Data initial = data(a);
      require(
          initial != null
              && initial.hasModel
              && initial.raw.total == 13
              && initial.raw.scored == 12
              && initial.raw.unscored == 1,
          "whole-library photos include out-of-album and unknown entries, exclude video and stale"
              + " cache");
      require(
          initial.raw.count(2) == 6
              && initial.raw.count(18) == 6
              && initial.raw.atOrAbove(.6) == 6
              && initial.raw.atOrAbove(1) == 0,
          "manual inclusion/exclusion leaves raw low/high scores and exact counts intact");
      assertState(test, a, TagScoreHistogramUi.State.READY);
      checkPlacement(test, a);
      capture(test, a, captures, prefix + "-inline");
      openSheet(test, a);
      var detail = (TagScoreHistogramUi.Detail) get(a, "histogramDetail");
      ui(
          test,
          () -> {
            require(
                detail.values.length == 20
                    && "6".contentEquals(detail.values[2].getText())
                    && "6".contentEquals(detail.values[18].getText()),
                "detail presents real 20-bin counts");
            require(
                detail.above.getText().toString().contains("6枚"),
                "detail shows the threshold count");
            require(
                detail.count.getText().toString().contains("未計算 1枚"),
                "detail displays the exact number of unscored photos");
            for (View value : detail.values)
              require(
                  value.isAttachedToWindow() && value.getWidth() > 0 && value.getHeight() > 0,
                  "all 20 bin counts participate in the measured sheet layout");
            requireVisible(detail.values[2], "first row of bins");
            TagDetailChecks.inspect(detail);
          });
      captureSheet(test, a, captures, prefix + "-detail");
      captureDetailBottom(test, a, detail, captures, prefix + "-detail-bottom");
      closeSheet(test, a);

      int first = (int) get(a, "teachingIndex");
      tapTeaching(test, a, 1, "保留");
      require(
          (int) get(a, "teachingIndex") != first && data(a) == initial,
          "pass changes the candidate without recalculating or replacing the distribution");
      try (TagStore store = new TagStore(context, db)) {
        require(store.load().history.size() == 2, "pass records no judgment");
      }
      saveDuringHeldInventory(test, a, context, db, initial);
      TagScoreHistogramUi.Data assigned = assertLatest(context, db, a, tag);
      require(assigned.revision > initial.revision, "inclusion updates the completed model graph");
      tapTeaching(test, a, 3, "取り消し");
      TagScoreHistogramUi.Data undone = assertLatest(context, db, a, tag);
      require(undone.revision > assigned.revision, "undo updates the completed model graph");

      var unavailableInventory = new ArrayList<>(inventory);
      unavailableInventory.add(null);
      try {
        ui(
            test,
            () -> {
              TagDetailChecks.set(a, "histogramFixturePhotos", unavailableInventory);
              call(a, "requestHistogram");
            });
        waitForHistogram(test, a);
        assertState(test, a, TagScoreHistogramUi.State.FAILED);
        require(data(a) == undone, "failed read retains the last completed distribution");
      } finally {
        ui(test, () -> TagDetailChecks.set(a, "histogramFixturePhotos", inventory));
      }
      openSheet(test, a);
      waitForHistogram(test, a);
      require(
          !(boolean) get(a, "histogramReadFailed"), "tapping the chart retries the failed read");
      closeSheet(test, a);

      sql(
          context,
          db,
          "CREATE TRIGGER fixture_model_failure BEFORE INSERT ON confidence_models "
              + "BEGIN SELECT RAISE(ABORT,'fixture'); END");
      try {
        tapTeaching(test, a, 2, "含める");
        assertState(test, a, TagScoreHistogramUi.State.FAILED);
        require(
            data(a).revision == undone.revision,
            "failed model update retains the previous completed revision");
      } finally {
        sql(context, db, "DROP TRIGGER fixture_model_failure");
      }
      capture(test, a, captures, prefix + "-failed");

      int unchangedPhoto = (int) get(a, "teachingIndex");
      var release = new CountDownLatch(1);
      ((ExecutorService) get(a, "worker")).submit(() -> release.await(10, TimeUnit.SECONDS));
      try {
        ui(test, () -> call(a, "relearnCached"));
        assertState(test, a, TagScoreHistogramUi.State.COMPUTING);
        require(data(a).revision == undone.revision, "computing keeps the previous distribution");
        capture(test, a, captures, prefix + "-computing");
      } finally {
        release.countDown();
      }
      ConfidenceUiChecks.idle(test, a);
      waitForHistogram(test, a);
      TagScoreHistogramUi.Data recalculated = assertLatest(context, db, a, tag);
      require(
          recalculated.revision > undone.revision
              && (int) get(a, "teachingIndex") == unchangedPhoto,
          "refresh after successful learning updates the graph without changing the current photo");

      checkAllUnscored(test, a, unknown, captures, prefix);

      // Queue a read for the outgoing tag while the histogram worker is occupied.
      var histogramRelease = holdHistogram(a);
      CancellationSignal[] previousRead = new CancellationSignal[1];
      try {
        ui(
            test,
            () -> {
              call(a, "requestHistogram");
              previousRead[0] = (CancellationSignal) get(a, "histogramRead");
              TagDetailChecks.set(a, "tag", insufficient);
              call(a, "showTag");
              TagDetailChecks.set(a, "histogramFixturePhotos", inventory);
            });
        require(
            previousRead[0].isCanceled(), "leaving teaching cancels the outgoing inventory read");
      } finally {
        histogramRelease.countDown();
      }
      ConfidenceUiChecks.idle(test, a);
      require(get(a, "histogramView") == null, "tag switch returns to ordinary tag detail");
      enterTeaching(test, a);
      assertState(test, a, TagScoreHistogramUi.State.INSUFFICIENT);
      TagScoreHistogramUi.Data missing = data(a);
      require(
          missing != null
              && !missing.hasModel
              && missing.raw.scored == 0
              && missing.raw.unscored == 13
              && missing.raw.count(0) == 0,
          "another tag cannot inherit the old graph; unknown values are not zero scores");
      capture(test, a, captures, prefix + "-insufficient");
      checkExternalUpdatesBeforeTeaching(test, a, context, db, cache, photos);
    } finally {
      if (activity != null) {
        TagActivity a = activity;
        ui(
            test,
            () -> {
              Dialog dialog = (Dialog) get(a, "histogramDialog");
              if (dialog != null) dialog.dismiss();
              a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
              a.finish();
            });
        test.waitForIdleSync();
        TagFixtureIsolation.cleanup(a);
      }
      context.deleteDatabase(db);
      context.deleteDatabase(cache);
    }
  }

  private static void enterTeaching(Instrumentation test, TagActivity a) throws Exception {
    View root = root(a);
    tap(test, root, TagDetailChecks.button(root, "基準を教える"), "基準を教える");
    ConfidenceUiChecks.idle(test, a);
    waitForHistogram(test, a);
    require((int) get(a, "browseMode") == 3, "opened teaching using its visible entry point");
  }

  private static void checkExternalUpdatesBeforeTeaching(
      Instrumentation test,
      TagActivity a,
      Context context,
      String db,
      String cache,
      List<PhotoRepository.Photo> photos)
      throws Exception {
    TagStore.Tag external;
    try (TagStore store = new TagStore(context, db)) {
      external = store.create("別画面で更新したタグ");
    }
    ui(
        test,
        () -> {
          TagDetailChecks.set(a, "tag", external);
          call(a, "showTag");
        });
    ConfidenceUiChecks.idle(test, a);
    require((boolean) get(a, "learningUnavailable"), "detail cached insufficient examples");
    try (TagStore store = new TagStore(context, db);
        PhotoFeatures features = new PhotoFeatures(context, cache)) {
      String yes = store.photoId(photos.get(1), true);
      String no = store.photoId(photos.get(0), true);
      store.record("external-yes", external.id, yes, 0, TagJudgments.Value.ASSIGNED);
      store.record("external-no", external.id, no, 0, TagJudgments.Value.EXCLUDED);
      TagScores scores = new TagScores(store);
      scores.threshold(external.id, .95);
      long epoch = scores.enable(external.id);
      TagConfidence.Model model =
          TagConfidence.fit(features.allCached(), scores.labels(external.id), () -> false);
      require(
          scores.publish(
              external.id,
              epoch,
              store.judgmentRevision(external.id),
              model,
              Map.of(TagStore.source(photos.get(0)), .9, TagStore.source(photos.get(1)), .1),
              () -> false),
          "external connection publishes model while detail is visible");
    }
    enterTeaching(test, a);
    assertState(test, a, TagScoreHistogramUi.State.READY);
    var completed = data(a);
    require(
        completed.hasModel
            && !completed.stale
            && completed.threshold == .95
            && (double) get(a, "displayThreshold") == .6,
        "fresh persisted model supersedes cached insufficient detail without changing candidate threshold");
    ui(
        test,
        () ->
            require(
                graph(a).getContentDescription().toString().contains("0.95以上 0枚"),
                "graph uses the persisted threshold and exact zero count"));

    ui(test, a::onBackPressed);
    ConfidenceUiChecks.idle(test, a);
    try (TagStore store = new TagStore(context, db)) {
      store.record(
          "external-add",
          external.id,
          store.photoId(photos.get(2), true),
          0,
          TagJudgments.Value.ASSIGNED);
      new TagScores(store).threshold(external.id, .2);
    }
    enterTeaching(test, a);
    assertState(test, a, TagScoreHistogramUi.State.STALE);
    var stale = data(a);
    require(
        stale.stale
            && stale.revision == completed.revision
            && stale.threshold == .2
            && stale.raw.atOrAbove(.2) == 1,
        "external judgment without relearning marks the retained plot stale and updates its threshold");
    ui(
        test,
        () ->
            require(
                graph(a).getContentDescription().toString().contains("0.20以上 1枚"),
                "previous plot renders the current persisted threshold"));
  }

  private static void saveDuringHeldInventory(
      Instrumentation test,
      TagActivity a,
      Context context,
      String db,
      TagScoreHistogramUi.Data previous)
      throws Exception {
    var release = holdHistogram(a);
    try {
      ui(test, () -> call(a, "requestHistogram"));
      assertState(test, a, TagScoreHistogramUi.State.LOADING);
      tapTeaching(test, a, 2, "含める", false);
      try (TagStore store = new TagStore(context, db)) {
        require(
            store.load().history.size() == 3,
            "real judgment reaches SQLite even while histogram inventory is pending");
      }
      require(
          !(boolean) get(a, "busy") && (boolean) get(a, "histogramLoading") && data(a) == previous,
          "judgment completes and controls unlock without awaiting histogram publication");
    } finally {
      release.countDown();
    }
    waitForHistogram(test, a);
  }

  private static CountDownLatch holdHistogram(TagActivity a) throws Exception {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    histogramWorker(a)
        .submit(
            () -> {
              started.countDown();
              release.await();
              return null;
            });
    if (!started.await(5, TimeUnit.SECONDS)) {
      release.countDown();
      throw new AssertionError("histogram worker did not reach fixture gate");
    }
    return release;
  }

  private static ExecutorService histogramWorker(TagActivity a) {
    return (ExecutorService) get(a, "histogramWorker");
  }

  private static void waitForHistogram(Instrumentation test, TagActivity a) throws Exception {
    histogramWorker(a).submit(() -> {}).get(10, TimeUnit.SECONDS);
    test.waitForIdleSync();
  }

  private static void checkAllUnscored(
      Instrumentation test,
      TagActivity a,
      PhotoRepository.Photo unscored,
      File captures,
      String prefix)
      throws Exception {
    ui(
        test,
        () -> {
          TagDetailChecks.set(a, "histogramFixturePhotos", List.of(unscored));
          call(a, "requestHistogram");
        });
    waitForHistogram(test, a);
    assertState(test, a, TagScoreHistogramUi.State.READY);
    var result = data(a);
    require(
        result != null && result.hasModel && result.raw.unscored == 1 && result.raw.scored == 0,
        "completed model can have no score for any currently eligible photo");
    ui(
        test,
        () -> {
          String description = graph(a).getContentDescription().toString();
          require(
              description.contains("以上 0枚") && description.contains("未計算 1枚"),
              "inline accessibility distinguishes known threshold count zero and unscored photo");
          var labels = new ArrayList<View>();
          graph(a).findViewsWithText(labels, "以上 0枚", View.FIND_VIEWS_WITH_TEXT);
          require(
              labels.stream().anyMatch(View::isShown),
              "inline visibly reports zero above threshold");
        });
    capture(test, a, captures, prefix + "-all-unscored-inline");
    openSheet(test, a);
    var detail = (TagScoreHistogramUi.Detail) get(a, "histogramDetail");
    ui(
        test,
        () -> {
          require(
              detail.above.getText().toString().endsWith("0枚")
                  && detail.count.getText().toString().contains("未計算 1枚"),
              "sheet distinguishes zero above threshold and one unscored photo");
          require(
              detail.table.isShown() && "0".contentEquals(detail.values[19].getText()),
              "known zero bins remain available in detail");
          assertThresholdLine(detail.plot, (double) get(a, "displayThreshold"));
        });
    captureSheet(test, a, captures, prefix + "-all-unscored-detail");
    closeSheet(test, a);
  }

  private static void assertThresholdLine(View plot, double threshold) {
    require(
        plot.isShown() && plot.getWidth() > 0 && plot.getHeight() > 0,
        "the detail plot is laid out before checking its line");
    Bitmap bitmap = Bitmap.createBitmap(plot.getWidth(), plot.getHeight(), Bitmap.Config.ARGB_8888);
    try {
      plot.draw(new Canvas(bitmap));
      int x = (int) (threshold * bitmap.getWidth());
      int y = bitmap.getHeight() / 2;
      int margin = GalleryUi.dp(plot.getContext(), 5);
      require(
          bitmap.getPixel(x, y - margin) == GalleryUi.TEXT
              && bitmap.getPixel(x, y + margin) == GalleryUi.TEXT
              && bitmap.getPixel(x - margin, y) != GalleryUi.TEXT
              && bitmap.getPixel(x + margin, y) != GalleryUi.TEXT,
          "zero-score detail actually draws a vertical marker at the displayed threshold");
    } finally {
      bitmap.recycle();
    }
  }

  private static void checkPlacement(Instrumentation test, TagActivity a) {
    ui(
        test,
        () -> {
          var root = (ViewGroup) root(a);
          View photo = root.getChildAt(1);
          View graph = graph(a);
          View control = teachingButton(a, 0);
          Rect photoBounds = bounds(root, photo);
          Rect graphBounds = bounds(root, graph);
          Rect controlBounds = bounds(root, control);
          require(
              photo instanceof ZoomImageView && photo.getHeight() >= GalleryUi.dp(a, 96),
              "portrait teaching photo remains readable");
          require(
              graphBounds.top >= photoBounds.bottom && graphBounds.bottom <= controlBounds.top,
              "inline graph is between the photo and judgment controls");
          require(
              graph.getHeight() >= GalleryUi.dp(a, 48) && graph.isFocusable(),
              "inline histogram is an accessible 48dp control");
          TagDetailChecks.inspect(root);
        });
  }

  private static Rect bounds(ViewGroup root, View view) {
    Rect bounds = new Rect();
    view.getDrawingRect(bounds);
    root.offsetDescendantRectToMyCoords(view, bounds);
    return bounds;
  }

  private static void openSheet(Instrumentation test, TagActivity a) throws Exception {
    tap(test, root(a), graph(a), "スコアの分布");
    require(
        get(a, "histogramDialog") instanceof Dialog dialog && dialog.isShowing(),
        "actual histogram hit target opens its detail sheet");
    ConsistencyLayoutChecks.frame(test, (View) get(a, "histogramDetail"));
  }

  private static void closeSheet(Instrumentation test, TagActivity a) throws Exception {
    View detail = (View) get(a, "histogramDetail");
    tap(test, detail, TagDetailChecks.button(detail, "閉じる"), "閉じる");
    require(
        get(a, "histogramDialog") == null && (int) get(a, "browseMode") == 3,
        "visible sheet close returns to the same teaching screen");
  }

  private static Button teachingButton(TagActivity a, int index) {
    return ((List<Button>) get(a, "teachingButtons")).get(index);
  }

  private static void tapTeaching(Instrumentation test, TagActivity a, int index, String label)
      throws Exception {
    tapTeaching(test, a, index, label, true);
  }

  private static void tapTeaching(
      Instrumentation test, TagActivity a, int index, String label, boolean settleHistogram)
      throws Exception {
    Button button = teachingButton(a, index);
    String visibleLabel = button.getText().toString().trim();
    String accessibleName = String.valueOf(button.getContentDescription());
    require(label.equals(visibleLabel), "expected visible judgment control " + label);
    require(
        index == 3 ? accessibleName.equals("直前の判断を取り消す") : accessibleName.startsWith(label + "。"),
        "expected accessible judgment control " + label);
    tap(test, root(a), button, label);
    ConfidenceUiChecks.idle(test, a);
    if (settleHistogram) waitForHistogram(test, a);
  }

  private static void tap(Instrumentation test, View container, View target, String label)
      throws Exception {
    require(target != null, "control exists: " + label);
    ui(
        test,
        () ->
            target.requestRectangleOnScreen(
                new Rect(0, 0, target.getWidth(), target.getHeight()), true));
    ConsistencyLayoutChecks.frame(test, container);
    int[] point = new int[2];
    ui(
        test,
        () -> {
          Rect visible = new Rect();
          require(
              target.isEnabled()
                  && target.isShown()
                  && target.getGlobalVisibleRect(visible)
                  && visible.width() == target.getWidth()
                  && visible.height() == target.getHeight(),
              "whole target is enabled and reachable: " + label);
          target.getLocationOnScreen(point);
          point[0] += target.getWidth() / 2;
          point[1] += target.getHeight() / 2;
        });
    long time = SystemClock.uptimeMillis();
    MotionEvent down =
        MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, point[0], point[1], 0);
    MotionEvent up =
        MotionEvent.obtain(time, time + 50, MotionEvent.ACTION_UP, point[0], point[1], 0);
    try {
      test.sendPointerSync(down);
      test.sendPointerSync(up);
    } finally {
      down.recycle();
      up.recycle();
    }
    test.waitForIdleSync();
  }

  private static void capture(Instrumentation test, TagActivity a, File dir, String name)
      throws Exception {
    ConsistencyLayoutChecks.captureHardware(test, a, root(a), dir, name);
  }

  private static void captureSheet(Instrumentation test, TagActivity a, File dir, String name)
      throws Exception {
    Dialog dialog = (Dialog) get(a, "histogramDialog");
    ConsistencyLayoutChecks.captureHardware(
        test, dialog.getWindow(), dialog.getWindow().getDecorView(), dir, name);
  }

  private static void captureDetailBottom(
      Instrumentation test, TagActivity a, TagScoreHistogramUi.Detail detail, File dir, String name)
      throws Exception {
    View close = TagDetailChecks.button(detail, "閉じる");
    require(close != null, "detail close button exists");
    ui(
        test,
        () ->
            close.requestRectangleOnScreen(
                new Rect(0, 0, close.getWidth(), close.getHeight()), true));
    ConsistencyLayoutChecks.frame(test, detail);
    ui(
        test,
        () -> {
          requireVisible(detail.values[19], "last bin count");
          requireVisible(close, "detail close button after scrolling");
        });
    captureSheet(test, a, dir, name);
  }

  private static void requireVisible(View view, String label) {
    Rect visible = new Rect();
    require(
        view.isShown()
            && view.getWidth() > 0
            && view.getHeight() > 0
            && view.getGlobalVisibleRect(visible)
            && visible.width() == view.getWidth()
            && visible.height() == view.getHeight(),
        "whole view is visible: " + label);
  }

  private static void assertState(
      Instrumentation test, TagActivity a, TagScoreHistogramUi.State state) {
    ui(
        test,
        () -> {
          CharSequence actual = graph(a).getStateDescription();
          require(
              TagScoreHistogramUi.stateName(state).contentEquals(actual == null ? "" : actual),
              "expected visible graph state " + state + ", found " + actual);
        });
  }

  private static TagScoreHistogramUi.Data assertLatest(
      Context context, String db, TagActivity a, TagStore.Tag tag) {
    try (TagStore store = new TagStore(context, db)) {
      var snapshot = new TagScores(store).snapshot(tag.id);
      var latest = data(a);
      require(
          latest != null && latest.revision == snapshot.revision && !latest.stale,
          "histogram uses the same completed revision as the active tag snapshot");
      return latest;
    }
  }

  private static PhotoRepository.Photo fixture(Context context, String name) {
    return new PhotoRepository.Photo(
        Uri.fromFile(new File(context.getCacheDir(), name)), name, "別のアルバム", 1, 0, 0);
  }

  private static void sql(Context context, String db, String statement) {
    try (TagStore store = new TagStore(context, db)) {
      store.getWritableDatabase().execSQL(statement);
    }
  }

  private static View root(TagActivity a) {
    return (View) get(a, "root");
  }

  private static View graph(TagActivity a) {
    return (View) get(a, "histogramView");
  }

  private static TagScoreHistogramUi.Data data(TagActivity a) {
    return (TagScoreHistogramUi.Data) get(a, "histogramData");
  }

  private static Object get(TagActivity a, String name) {
    return TagDetailChecks.get(a, name);
  }

  private static void call(TagActivity a, String name) {
    TagDetailChecks.call(a, name);
  }

  private static void ui(Instrumentation test, Runnable action) {
    TagDetailChecks.ui(test, action);
  }

  private static void require(boolean condition, String message) {
    TagDetailChecks.require(condition, message);
  }
}
