package jp.nano.rawgallery;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.SystemClock;
import android.view.View;
import android.widget.*;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Deterministic ordering/error tests; optional read-only real RAW6 reproduction. */
final class BurstPreviewChecks {
  static String run(Instrumentation test, boolean real) throws Exception {
    MainActivity a =
        (MainActivity)
            test.startActivitySync(
                new Intent(test.getTargetContext(), MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    Thread.sleep(700);
    if (real) return real(test, a);
    List<PhotoRepository.Photo> photos = new ArrayList<>();
    for (int i = 0; i < 50; i++)
      photos.add(
          new PhotoRepository.Photo(
              Uri.parse("file:///synthetic-" + i + ".jpg"), "synthetic.jpg", "", 1, i, 0));
    List<Integer> edges = new ArrayList<>();
    List<Integer> indices = new ArrayList<>();
    HorizontalScrollView[] scroll = new HorizontalScrollView[1];
    boolean[] memoryHits = {false};
    List<Consumer<Boolean>> replies = new ArrayList<>();
    BurstPreviews[] controller = new BurstPreviews[1];
    Button[] retry = new Button[1];
    boolean[] active = {true};
    Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
    bitmap.eraseColor(Color.BLUE);
    test.runOnMainSync(
        () -> {
          LinearLayout root = new LinearLayout(a);
          root.setOrientation(1);
          FrameLayout stage = new FrameLayout(a);
          ImageView hero = new DiagnosticImageView(a);
          stage.addView(hero, new FrameLayout.LayoutParams(-1, -1));
          root.addView(stage, new LinearLayout.LayoutParams(-1, 200));
          LinearLayout strip = new LinearLayout(a);
          scroll[0] = new HorizontalScrollView(a);
          scroll[0].addView(strip);
          int width = 3 * Math.round(56 * a.getResources().getDisplayMetrics().density);
          root.addView(scroll[0], new LinearLayout.LayoutParams(width, -2));
          StatusView progress = new StatusView(a);
          root.addView(progress);
          retry[0] = new Button(a);
          root.addView(retry[0]);
          a.setContentView(root);
          controller[0] =
              new BurstPreviews(
                  a,
                  hero,
                  stage,
                  strip,
                  progress,
                  retry[0],
                  photos,
                  (v, p, e, done) -> {
                    if (e == 200 && ((DiagnosticImageView) v).stripIndex != photos.indexOf(p))
                      throw new AssertionError("strip diagnostic index");
                    edges.add(e);
                    indices.add(photos.indexOf(p));
                    if (memoryHits[0]) {
                      v.setImageBitmap(bitmap);
                      done.accept(true);
                      return;
                    }
                    replies.add(
                        success -> {
                          if (success) v.setImageBitmap(bitmap);
                          done.accept(success);
                        });
                  },
                  () -> active[0],
                  i -> controller[0].select(i));
          controller[0].select(0);
          if (!edges.equals(Arrays.asList(1600))) throw new AssertionError("strip before hero");
          replies.get(0).accept(true);
          if (edges.size() != 1) throw new AssertionError("strip before draw");
        });
    DiagnosticChecks.waitFor(test, () -> edges.size() >= 3);
    test.runOnMainSync(
        () -> {
          if (!edges.equals(Arrays.asList(1600, 200, 200))
              || !indices.equals(Arrays.asList(0, 0, 1)))
            throw new AssertionError("expected two initial thumbnails " + indices);
          // Keep photo 2 pending. Its neighbour must be able to finish and free another slot.
          replies.get(1).accept(true);
        });
    DiagnosticChecks.waitFor(test, () -> edges.size() >= 4);
    test.runOnMainSync(
        () -> {
          if (edges.size() != 4 || indices.get(3) != 2)
            throw new AssertionError("slow second thumbnail blocked strip or exceeded limit");
          scroll[0].scrollTo(scroll[0].getChildAt(0).getWidth(), 0);
          replies.get(3).accept(true);
        });
    DiagnosticChecks.waitFor(test, () -> edges.size() >= 5);
    test.runOnMainSync(
        () -> {
          if (edges.size() != 5 || indices.get(4) < 47)
            throw new AssertionError("visible cells did not take priority " + indices);
          DiagnosticImageView pending =
              (DiagnosticImageView)
                  ((FrameLayout)
                          ((LinearLayout) scroll[0].getChildAt(0)).getChildAt(indices.get(4)))
                      .getChildAt(0);
          int selection = pending.selectionVersion();
          controller[0].select(3);
          if (pending.selectionVersion() == selection
              || !pending.getGlobalVisibleRect(new android.graphics.Rect()))
            throw new AssertionError("pending visible cell selection");
          if (edges.get(5) != 1600) throw new AssertionError("new selection not prioritized");
          replies.get(4).accept(false);
        });
    test.waitForIdleSync();
    test.runOnMainSync(
        () -> {
          if (edges.size() != 6) throw new AssertionError("strip continued while hero waiting");
          replies.get(5).accept(false);
          if (edges.size() != 7 || edges.get(6) != 200 || indices.get(6) != 3)
            throw new AssertionError("selected thumbnail did not take priority");
          if (retry[0].getVisibility() != android.view.View.VISIBLE)
            throw new AssertionError("missing retry");
          try {
            Field f = BurstPreviews.class.getDeclaredField("progress");
            f.setAccessible(true);
            StatusView status = (StatusView) f.get(controller[0]);
            if (status.isClickable())
              throw new AssertionError("compact failure status must not be a small retry target");
          } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
          }
          int beforeRetry = edges.size();
          retry[0].performClick();
          if (edges.size() != beforeRetry + 1 || edges.get(edges.size() - 1) != 1600)
            throw new AssertionError("failed hero not retried");
          memoryHits[0] = true;
          replies.get(6).accept(true);
          replies.get(7).accept(true);
          if (edges.size() != 8) throw new AssertionError("retry strip before draw");
        });
    // The slow second thumbnail still owns one slot. All 49 others must finish exactly once
    // except the one retried failure. Three hero requests are separate.
    DiagnosticChecks.waitFor(test, () -> edges.size() >= 54);
    test.runOnMainSync(
        () -> {
          Set<Integer> loaded = new HashSet<>();
          for (int i = 0; i < edges.size(); i++)
            if (edges.get(i) == 200) loaded.add(indices.get(i));
          if (edges.size() != 54 || loaded.size() != 50)
            throw new AssertionError("incorrect strip retries " + indices);
          if (retry[0].getVisibility() != View.GONE)
            throw new AssertionError("retry still visible after recovery");
          memoryHits[0] = false;
          controller[0].select(4);
          active[0] = false;
          replies.get(2).accept(false);
          replies.get(8).accept(true);
        });
    test.waitForIdleSync();
    test.runOnMainSync(
        () -> {
          if (edges.size() != 55 || retry[0].getVisibility() != View.GONE)
            throw new AssertionError("left screen still loads or shows stale failure");
        });
    long stripFadeMs = checkStripVisibility(test, controller[0]);
    checkWarmStrip(test, a, photos, bitmap);
    PhotoRepository repository = new PhotoRepository(a);
    if (repository.prepare(photos.get(0), () -> true))
      throw new AssertionError("cancelled background generated");
    if (PreviewPreparationJob.local(
        new PhotoRepository.Photo(Uri.parse("archive://id"), "x", "", 1, 1, 0)))
      throw new AssertionError("archive included");
    String backgroundResult = BackgroundPreviewChecks.run(a);
    String listResult = GalleryLoadingChecks.run(test, a);
    test.runOnMainSync(a::finish);
    return listResult
        + backgroundResult
        + "PASS strip running-to-ready minimum visibility (fade after "
        + stripFadeMs
        + " ms), hero-before-strip/draw, 50 photos with slow second thumbnail, viewport and selection priority, failure/retry visibility, stale screen, cancelled preparation, local-only\n";
  }

  private static void checkWarmStrip(
      android.app.Instrumentation test,
      MainActivity a,
      List<PhotoRepository.Photo> photos,
      Bitmap bitmap)
      throws Exception {
    int[] loads = {0}, queued = {0}, peak = {0};
    test.runOnMainSync(
        () -> {
          LinearLayout root = new LinearLayout(a);
          root.setOrientation(1);
          FrameLayout stage = new FrameLayout(a);
          ImageView hero =
              new ImageView(a) {
                @Override
                public boolean post(Runnable task) {
                  peak[0] = Math.max(peak[0], ++queued[0]);
                  return super.post(
                      () -> {
                        queued[0]--;
                        task.run();
                      });
                }
              };
          stage.addView(hero);
          root.addView(stage, new LinearLayout.LayoutParams(-1, 200));
          LinearLayout strip = new LinearLayout(a);
          root.addView(strip);
          a.setContentView(root);
          new BurstPreviews(
                  a,
                  hero,
                  stage,
                  strip,
                  new StatusView(a),
                  new Button(a),
                  photos,
                  (v, p, e, done) -> {
                    if (e == 200) loads[0]++;
                    v.setImageBitmap(bitmap);
                    done.accept(true);
                  },
                  () -> true,
                  i -> {})
              .select(0);
        });
    DiagnosticChecks.waitFor(test, () -> loads[0] == photos.size());
    test.waitForIdleSync();
    test.runOnMainSync(
        () -> {
          if (peak[0] != 1 || queued[0] != 0 || loads[0] != 50)
            throw new AssertionError("warm strip queue peak " + peak[0]);
        });
  }

  private static long checkStripVisibility(Instrumentation test, BurstPreviews controller)
      throws Exception {
    Field states = BurstPreviews.class.getDeclaredField("states");
    states.setAccessible(true);
    Field spinners = BurstPreviews.class.getDeclaredField("spinners");
    spinners.setAccessible(true);
    Method render = BurstPreviews.class.getDeclaredMethod("render");
    render.setAccessible(true);
    int[] timingStates = (int[]) states.get(controller);
    StatusView timing = (StatusView) ((List<?>) spinners.get(controller)).get(0);
    AlbumTagEntryChecks.main(
        test,
        () -> {
          timingStates[0] = 1;
          render.invoke(controller);
          return true;
        });
    GenerationIndicatorChecks.await(
        test, "strip loading becomes visible", () -> timing.getVisibility() == View.VISIBLE);
    return checkMinimumStatusVisibility(
        test,
        timing,
        () -> {
          timingStates[0] = 2;
          render.invoke(controller);
          return true;
        });
  }

  static long checkMinimumStatusVisibility(
      Instrumentation test, StatusView timing, AlbumTagEntryChecks.Check finish) throws Exception {
    Field visibleAt = StatusView.class.getDeclaredField("visibleAt");
    visibleAt.setAccessible(true);
    CountDownLatch sampled = new CountDownLatch(1);
    boolean[] stillOpaque = {false};
    long[] visibleSince = {0}, fadeStarted = {0};
    try {
      AlbumTagEntryChecks.main(
          test,
          () -> {
            visibleSince[0] = visibleAt.getLong(timing);
            timing
                .animate()
                .setListener(
                    new AnimatorListenerAdapter() {
                      @Override
                      public void onAnimationStart(Animator animation) {
                        fadeStarted[0] = SystemClock.uptimeMillis();
                      }
                    });
            // Place the sample before the fade in the same Looper queue even if instrumentation
            // stalls.
            TagDetailChecks.require(
                timing
                    .getHandler()
                    .postAtTime(
                        () -> {
                          stillOpaque[0] =
                              timing.getVisibility() == View.VISIBLE && timing.getAlpha() == 1f;
                          sampled.countDown();
                        },
                        visibleSince[0] + 599),
                "minimum visibility sample scheduled");
            finish.run();
            return true;
          });
      TagDetailChecks.require(
          sampled.await(10, TimeUnit.SECONDS), "minimum visibility sample observed");
      GenerationIndicatorChecks.await(
          test, "strip success eventually hides", () -> timing.getVisibility() != View.VISIBLE);
      long elapsed = fadeStarted[0] - visibleSince[0];
      android.util.Log.i(
          "LoupeBurstFixture", "opaqueBeforeFade=" + stillOpaque[0] + " fadeAfterMs=" + elapsed);
      TagDetailChecks.require(
          stillOpaque[0] && elapsed >= 600, "strip remains fully visible for at least 600ms");
      return elapsed;
    } finally {
      TagDetailChecks.ui(test, () -> timing.animate().setListener(null));
    }
  }

  private static void set(Object o, String name, Object value) throws Exception {
    Field f = o.getClass().getDeclaredField(name);
    f.setAccessible(true);
    f.set(o, value);
  }

  private static String real(Instrumentation test, MainActivity a) throws Exception {
    GalleryIndex.Snapshot snapshot;
    try (GalleryIndex index = new GalleryIndex(a)) {
      snapshot = index.load(null, "すべて");
    }
    List<PhotoRepository.Photo> chosen = null;
    File old = new File(a.getCacheDir(), "previews");
    PhotoRepository repository = new PhotoRepository(a);
    for (List<Integer> group : snapshot.bundles) {
      if (group.size() != 6) continue;
      List<PhotoRepository.Photo> candidate = new ArrayList<>();
      boolean suitable = true;
      for (int j = 0; j < 6; j++) {
        PhotoRepository.Photo p = snapshot.photos.get(group.get(j));
        candidate.add(p);
        if (p.isJpeg() || !PreviewPreparationJob.local(p)) {
          suitable = false;
          break;
        }
        if (j > 0
            && (repository.prepared(p)
                || new File(old, PhotoRepository.previewKey(p) + ".webp").isFile())) {
          suitable = false;
          break;
        }
      }
      if (suitable) {
        chosen = candidate;
        break;
      }
    }
    if (chosen == null)
      throw new AssertionError("No RAW6 with five uncached remaining photos; no cache deleted");
    repository.preview(
        chosen.get(0)); // Same investigated condition: hero hit, five remaining misses.
    List<PhotoRepository.Photo> members = chosen;
    long openedAt = android.os.SystemClock.elapsedRealtimeNanos();
    long[] burstId = {0};
    Method gallery = MainActivity.class.getDeclaredMethod("gallery");
    gallery.setAccessible(true);
    test.runOnMainSync(
        () -> {
          try {
            set(a, "photos", members);
            set(a, "burstMembers", Arrays.asList(0, 1, 2, 3, 4, 5));
            set(a, "burstPosition", 0);
            long id = DiagnosticLog.id();
            burstId[0] = id;
            set(a, "burstRequest", id);
            DiagnosticLog.event("test.raw6.open", id);
            DiagnosticLog.event("burst.open", id, "count", 6);
            gallery.invoke(a);
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        });
    long deadline = android.os.SystemClock.elapsedRealtime() + 6000;
    while (android.os.SystemClock.elapsedRealtime() < deadline) {
      long hero = 0;
      File log = new File(a.getFilesDir(), "diagnostics/events.jsonl");
      if (log.isFile())
        for (String line : java.nio.file.Files.readAllLines(log.toPath())) {
          org.json.JSONObject event;
          try {
            event = new org.json.JSONObject(line);
          } catch (org.json.JSONException partial) {
            continue;
          }
          if (event.optLong("ns") < openedAt) continue;
          if ("image.request".equals(event.optString("event"))
              && event.optInt("size") == 1600
              && event.optLong("burst") == burstId[0]) hero = event.optLong("request");
          if (hero != 0
              && event.optLong("request") == hero
              && "image.frame_commit".equals(event.optString("event")))
            return "PASS RAW6 real-image frame committed: hero cached, remaining five compact misses; originals untouched. Instrumentation finish closes the test process; use recording for visual confirmation.\n";
        }
      Thread.sleep(100);
    }
    throw new AssertionError("RAW6 first real-image frame did not commit within 6s");
  }
}
