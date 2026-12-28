package jp.nano.rawgallery;

import static jp.nano.rawgallery.RankingResultChecks.call;
import static jp.nano.rawgallery.RankingResultChecks.get;
import static jp.nano.rawgallery.RankingResultChecks.set;
import static jp.nano.rawgallery.TagDetailChecks.require;
import static jp.nano.rawgallery.TagDetailChecks.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.net.Uri;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import java.io.*;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Exercises the direct grid on generated JPEGs or a read-only six-frame RAW fixture. */
final class BurstPreviewChecks {
  static String run(Instrumentation t, boolean real) throws Exception {
    if (!real) return runGrid(t, 0, 1f, "burst");
    MainActivity a = start(t);
    try {
      GalleryScreenChecks.finishInitialIndex(t, a);
      return real(t, a);
    } finally {
      ui(t, a::finish);
    }
  }

  private static MainActivity start(Instrumentation t) {
    return (MainActivity)
        t.startActivitySync(
            new Intent(t.getTargetContext(), MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
  }

  private static void showFrames(
      Instrumentation t, MainActivity a, List<PhotoRepository.Photo> photos, List<Integer> members)
      throws Exception {
    ui(
        t,
        () -> {
          set(a, "albumHome", false);
          set(a, "albumFolder", "/synthetic");
          set(a, "photos", photos);
          set(a, "bundles", List.of(members));
          set(a, "rankFilter", 0);
          set(a, "filter", "すべて");
          set(a, "burstMembers", null);
          set(a, "selecting", false);
          call(a, "gallery");
        });
    GalleryScreenChecks.settle(t, a);
    ui(
        t,
        () ->
            require(
                GalleryScreenChecks.firstPhoto((View) get(a, "root")).performClick(),
                "open grouped tile"));
    GalleryScreenChecks.settle(t, a);
    ui(t, () -> require(members.equals(get(a, "burstMembers")), "original burst scope"));
  }

  private static ThumbnailCell frame(MainActivity a, int index) {
    List<?> photos = (List<?>) get(a, "photos");
    PhotoRepository.Photo photo = (PhotoRepository.Photo) photos.get(index);
    ThumbnailCell cell = tile((View) get(a, "root"), photo.name);
    require(cell != null && cell.isShown(), "visible frame " + index);
    return cell;
  }

  private static ThumbnailCell tile(View view, String prefix) {
    if (view instanceof ThumbnailCell cell
        && cell.getContentDescription() != null
        && cell.getContentDescription().toString().startsWith(prefix)) return cell;
    if (view instanceof ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++) {
        ThumbnailCell found = tile(group.getChildAt(i), prefix);
        if (found != null) return found;
      }
    }
    return null;
  }

  private static void doubleTap(Instrumentation t, MainActivity a, int index) throws Exception {
    ui(
        t,
        () -> {
          View tile = frame(a, index);
          long start = SystemClock.uptimeMillis() - 130;
          for (int i = 0; i < 2; i++) {
            long down = start + i * 100;
            for (int action : new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
              MotionEvent event =
                  MotionEvent.obtain(
                      down,
                      down + action * 30,
                      action,
                      tile.getWidth() / 2f,
                      tile.getHeight() / 2f,
                      0);
              try {
                require(tile.dispatchTouchEvent(event), "grid accepts tap stream");
              } finally {
                event.recycle();
              }
            }
          }
        });
  }

  private static void marked(
      Instrumentation t, MainActivity a, RankingStore store, List<String> ids, Set<String> expected)
      throws Exception {
    DiagnosticChecks.waitFor(
        t,
        () -> {
          try {
            return store.snapshot().selected(ids).equals(expected);
          } catch (IOException failure) {
            throw new AssertionError(failure);
          }
        });
    GalleryScreenChecks.settle(t, a);
    ui(
        t,
        () -> {
          require(!(boolean) get(a, "detail"), "marking does not open the viewer");
          for (int i = 0; i < 3; i++) {
            ThumbnailCell cell = frame(a, i);
            boolean active = expected.contains(ids.get(i));
            require(
                cell.badges.rank.equals(active ? "★" : "")
                    && cell.getContentDescription().toString().contains("セレクト済み") == active,
                "frame mark and accessibility agree at " + i);
          }
        });
  }

  static String runGrid(Instrumentation t, int width, float font, String mode) throws Exception {
    MainActivity a = start(t);
    List<File> files = new ArrayList<>();
    RankingFixture fixture = new RankingFixture(a);
    try {
      GalleryScreenChecks.finishInitialIndex(t, a);
      if (width > 0) GalleryScreenChecks.portraitFixture(t, a, width, font);
      List<PhotoRepository.Photo> photos = fixtures(a, files);
      List<Integer> members = new ArrayList<>();
      List<String> ids = new ArrayList<>();
      for (int i = 0; i < photos.size(); i++) {
        members.add(i);
        ids.add(ArchiveStore.key(photos.get(i)));
      }
      fixture.store.awaitReady();
      ui(t, () -> set(a, "rankingStore", fixture.store));
      showFrames(t, a, photos, members);
      ConsistencyLayoutChecks.frame(t, (View) get(a, "root"));
      ui(
          t,
          () -> {
            View root = (View) get(a, "root");
            require(
                frame(a, 0).getTop() == frame(a, 2).getTop()
                    && frame(a, 0).getLeft() < frame(a, 1).getLeft()
                    && frame(a, 2).getLeft() > frame(a, 1).getLeft(),
                "three independent frames on the first row");
            require(
                ((List<?>) get(a, "displayed")).size() == members.size(),
                "grid contains every frame");
            require(
                TagDetailChecks.button(root, "複数選択") != null
                    && TagDetailChecks.button(root, "比較") == null
                    && TagDetailChecks.button(root, "ソート") == null
                    && TagDetailChecks.button(root, "この写真を1位に") == null,
                "direct grid with no comparison, sorting or hero action");
            TagDetailChecks.inspect(root);
          });
      if (mode.equals("burst")) {
        var resumed = new java.util.concurrent.atomic.AtomicInteger();
        ui(
            t,
            () -> {
              ScrollingGrid grid = (ScrollingGrid) get(a, "grid");
              long down = SystemClock.uptimeMillis();
              for (int action : new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL}) {
                var event = MotionEvent.obtain(down, down, action, 1f, 1f, 0);
                try {
                  grid.dispatchTouchEvent(event);
                  require(
                      grid.deferBurstUpdate(resumed::incrementAndGet),
                      "hold updates through tap confirmation");
                } finally {
                  event.recycle();
                }
              }
              require(resumed.get() == 0, "no rebind during touch");
            });
        DiagnosticChecks.waitFor(t, () -> resumed.get() == 1);
        DiagnosticChecks.waitFor(t, () -> frame(a, 2).image.getDrawable() != null);
        ConsistencyLayoutChecks.captureHardware(
            t, a, (View) get(a, "root"), a.getCacheDir(), "select-grid");
        ui(t, () -> TagDetailChecks.button((View) get(a, "root"), "セレクトのみ").performClick());
        GalleryScreenChecks.settle(t, a);
        ui(
            t,
            () -> {
              require(((List<?>) get(a, "displayed")).isEmpty(), "empty selected filter");
              Button clear = TagDetailChecks.button((View) get(a, "root"), "すべて表示");
              require(clear.isShown() && clear.performClick(), "can leave the empty filter");
            });
        GalleryScreenChecks.settle(t, a);
        doubleTap(t, a, 1);
        marked(t, a, fixture.store, ids, Set.of(ids.get(1)));
        doubleTap(t, a, 0);
        marked(t, a, fixture.store, ids, Set.of(ids.get(0), ids.get(1)));
        doubleTap(t, a, 1);
        marked(t, a, fixture.store, ids, Set.of(ids.get(0)));
        ui(t, () -> TagDetailChecks.button((View) get(a, "root"), "セレクトのみ").performClick());
        GalleryScreenChecks.settle(t, a);
        ui(
            t,
            () -> {
              require(
                  List.of(List.of(0)).equals(get(a, "displayed")),
                  "filter shows only the selected frame");
              TagDetailChecks.button((View) get(a, "root"), "セレクトを共有").performClick();
              ShareUi.Menu menu = (ShareUi.Menu) get(a, "shareDialog");
              require(
                  menu.isShowing() && menu.previewPhotos.equals(List.of(photos.get(0))),
                  "direct share contains only starred photo");
              menu.dismiss();
              TagDetailChecks.button((View) get(a, "root"), "すべて表示").performClick();
            });
        GalleryScreenChecks.settle(t, a);
        marked(t, a, fixture.store, ids, Set.of(ids.get(0)));
      } else if (mode.equals("multi")) {
        ui(t, () -> TagDetailChecks.button((View) get(a, "root"), "複数選択").performClick());
        GalleryScreenChecks.settle(t, a);
        ui(
            t,
            () -> {
              require(
                  GalleryScreenChecks.findSwitch((View) get(a, "root")) == null,
                  "explicit frame choice has no parent switch");
              require(!((Button) get(a, "selectionSort")).isEnabled(), "no marks without a choice");
              frame(a, 0).performClick();
              frame(a, 2).performClick();
              require(
                  ((Set<?>) get(a, "selectedPhotos"))
                      .equals(Set.of(photos.get(0).uri.toString(), photos.get(2).uri.toString())),
                  "choose only tapped photos");
              require(((Button) get(a, "selectionSort")).performClick(), "mark both frames");
            });
        marked(t, a, fixture.store, ids, Set.of(ids.get(0), ids.get(2)));
        ui(
            t,
            () -> {
              Button action = (Button) get(a, "selectionSort");
              require(
                  "セレクトを解除".contentEquals(action.getText()) && action.performClick(),
                  "unmark the same chosen frames");
            });
        marked(t, a, fixture.store, ids, Set.of());
      } else if (mode.equals("viewer")) {
        ui(t, () -> require(frame(a, 2).performClick(), "open the third grid tile"));
        DiagnosticChecks.waitFor(t, () -> (boolean) get(a, "detail"));
        ui(
            t,
            () -> {
              require((int) get(a, "index") == 2, "viewer identity matches tapped frame");
              a.onBackPressed();
            });
        GalleryScreenChecks.settle(t, a);
        ui(
            t,
            () ->
                require(
                    members.equals(get(a, "burstMembers")) && frame(a, 2).isShown(),
                    "Back returns to the individual frames"));
      } else {
        ui(
            t,
            () -> {
              require(frame(a, 0).performLongClick(), "long press marks a temporary choice");
              require(
                  (boolean) get(a, "selecting") && ((Set<?>) get(a, "selectedPhotos")).size() == 1,
                  "long press selects only one frame");
              a.onBackPressed();
              require(
                  !(boolean) get(a, "selecting") && members.equals(get(a, "burstMembers")),
                  "Back closes multi-selection first");
              a.onBackPressed();
              require(get(a, "burstMembers") == null, "second Back restores parent gallery");
            });
      }
      String extra = "";
      if (mode.equals("burst")) {
        PhotoRepository repository = new PhotoRepository(a);
        require(
            !repository.prepare(photos.get(0), () -> true),
            "cancelled preparation does not generate a preview");
        require(
            !PreviewPreparationJob.local(
                new PhotoRepository.Photo(Uri.parse("archive://id"), "x", "", 1, 1, 0)),
            "no cloud archive preparation");
        extra = BackgroundPreviewChecks.run(a) + GalleryLoadingChecks.run(t, a);
      }
      return extra + "PASS direct burst grid mode=" + mode + " frames=" + members.size() + "\n";
    } finally {
      ui(t, a::finish);
      t.waitForIdleSync();
      fixture.close();
      for (File file : files) file.delete();
    }
  }

  private static String photoLabel(int index) {
    return "select-grid-" + index + ".jpg";
  }

  private static void check(boolean ok, String message) {
    if (!ok) throw new AssertionError(message);
  }

  private static List<PhotoRepository.Photo> fixtures(MainActivity a, List<File> files)
      throws Exception {
    String[][] colors = {
      {"#8D979E", "#586065"},
      {"#34443A", "#1C2419"},
      {"#A9C3D8", "#69736A"},
      {"#7B5B45", "#2A201B"},
      {"#C8B08A", "#6E5A44"},
      {"#3A3F45", "#8AB4F8"},
      {"#B6463C", "#E9C46A"},
      {"#5D6B58", "#C9A27E"}
    };
    List<PhotoRepository.Photo> photos = new ArrayList<>();
    for (int i = 0; i < 24; i++) {
      File file = new File(a.getCacheDir(), photoLabel(i));
      files.add(file);
      Bitmap bitmap = Bitmap.createBitmap(360, 480, Bitmap.Config.ARGB_8888);
      try (FileOutputStream out = new FileOutputStream(file)) {
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        String[] color = colors[i % colors.length];
        paint.setShader(
            new LinearGradient(
                0,
                0,
                360,
                480,
                Color.parseColor(color[0]),
                Color.parseColor(color[1]),
                Shader.TileMode.CLAMP));
        canvas.drawPaint(paint);
        paint.setShader(null);
        paint.setColor(0xd9ede2cd);
        canvas.drawOval(82 + (i * 9) % 100, 205, 185 + (i * 9) % 100, 375, paint);
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out), "Synthetic JPEG");
      } finally {
        bitmap.recycle();
      }
      photos.add(
          new PhotoRepository.Photo(Uri.fromFile(file), photoLabel(i), "", file.length(), i, 0));
    }
    return photos;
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
    showFrames(test, a, chosen, List.of(0, 1, 2, 3, 4, 5));
    DiagnosticChecks.waitFor(test, () -> frame(a, 0).image.getDrawable() != null);
    return "PASS RAW6 real-image burst grid rendered its first frame, originals untouched.\n";
  }
}
