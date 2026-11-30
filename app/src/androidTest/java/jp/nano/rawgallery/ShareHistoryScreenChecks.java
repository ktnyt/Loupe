package jp.nano.rawgallery;

import static jp.nano.rawgallery.RankingResultChecks.call;
import static jp.nano.rawgallery.RankingResultChecks.get;
import static jp.nano.rawgallery.RankingResultChecks.set;
import static jp.nano.rawgallery.TagDetailChecks.require;
import static jp.nano.rawgallery.TagDetailChecks.ui;

import android.app.Instrumentation;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Shader;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.util.LruCache;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inspector.WindowInspector;
import android.widget.ScrollView;
import android.widget.TextView;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercises the actual screen views with generated photos and a process-local history snapshot. */
final class ShareHistoryScreenChecks {
  private static final String LONG_LABEL = "削除済みの共有アプリに保存された長い表示名を、文字を大きくした情報画面でも最後まで確認するための合成ラベル";
  private static final long DATE = 1792298040000L;

  static String run(Instrumentation test, int width, float font) throws Exception {
    MainActivity activity =
        (MainActivity)
            test.startActivitySync(
                new Intent(test.getTargetContext(), MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    File scratch =
        Files.createTempDirectory(activity.getCacheDir().toPath(), "share-history-ui-").toFile();
    File captures = new File(activity.getCacheDir(), "consistency-checks");
    require(captures.isDirectory() || captures.mkdirs(), "Capture directory");
    List<Bitmap> bitmaps = new ArrayList<>();
    String prefix = "share-history-" + width + "-" + font;
    RankingFixture rankings = new RankingFixture(activity);
    try {
      GalleryScreenChecks.portraitFixture(test, activity, width, font);
      GalleryScreenChecks.finishInitialIndex(test, activity);
      freezeHistory(test, activity);
      List<PhotoRepository.Photo> photos = new ArrayList<>();
      List<String> keys = new ArrayList<>();
      for (int i = 0; i < 7; i++) {
        Bitmap bitmap = fixtureBitmap(i);
        bitmaps.add(bitmap);
        File file = new File(scratch, i + ".jpg");
        try (FileOutputStream out = new FileOutputStream(file)) {
          require(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out), "Generated JPEG");
        }
        Uri uri =
            i == 5
                ? Uri.parse("archive://share-history-fixture/" + UUID.randomUUID())
                : Uri.fromFile(file);
        PhotoRepository.Photo photo =
            new PhotoRepository.Photo(
                uri, "合成写真 " + i + ".jpg", scratch.toString(), file.length(), DATE + i, DATE + i);
        photos.add(photo);
        keys.add(ArchiveStore.key(photo));
      }
      List<ShareHistoryUi.Item> items = items(bitmaps);
      checkThumbnailShareFade(test, activity, items.subList(1, 4));
      ShareHistoryUi.Item other =
          new ShareHistoryUi.Item(
              new ShareHistoryStore.Entry("fixture.member", "代表以外の共有アプリ", DATE),
              new ShareHistoryUi.App(null, false));
      Map<String, List<ShareHistoryUi.Item>> history = new LinkedHashMap<>();
      history.put(keys.get(1), items.subList(1, 2));
      history.put(keys.get(2), items.subList(1, 3));
      history.put(keys.get(3), items);
      history.put(keys.get(4), List.of(other));
      history.put(keys.get(5), items);
      List<Integer> burst = List.of(3, 4);
      List<Integer> cloudBurst = List.of(5, 6);
      rankings.save(rank(rankings, keys, burst));
      rankings.save(rank(rankings, keys, cloudBurst));
      ui(
          test,
          () -> {
            activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            set(activity, "photos", photos);
            set(
                activity,
                "bundles",
                List.of(List.of(0), List.of(1), List.of(2), burst, cloudBurst));
            set(activity, "rankingStore", rankings.store);
            set(activity, "selecting", false);
            set(activity, "rankFilter", 0);
            set(activity, "burstMembers", null);
            set(activity, "filter", "すべて");
            set(activity, "albumFolder", "/synthetic/共有履歴");
            set(activity, "shareHistory", history);
            set(activity, "historyLoaded", true);
            set(activity, "historyReadFailed", false);
            @SuppressWarnings("unchecked")
            LruCache<String, Bitmap> thumbs = (LruCache<String, Bitmap>) get(activity, "thumbs");
            // Supply the generated cloud photo's preview without opening its archive URI.
            thumbs.put(PreviewPlaceholders.key(photos.get(5)) + ":400", bitmaps.get(5));
            call(activity, "gallery");
          });
      GalleryScreenChecks.settle(test, activity);
      checkGrid(test, activity, false);
      capture(test, activity, captures, prefix + "-grid", null, width, font);

      ui(test, () -> TagDetailChecks.button(root(activity), "選択").performClick());
      GalleryScreenChecks.settle(test, activity);
      tap(test, () -> cell(activity, 3), 0.86f, 0.82f);
      tap(test, () -> cell(activity, 5), 0.83f, 0.81f);
      checkGrid(test, activity, true);
      capture(test, activity, captures, prefix + "-selection", null, width, font);
      ui(test, activity::onBackPressed);
      GalleryScreenChecks.settle(test, activity);

      tap(test, () -> cell(activity, 3), 0.86f, 0.82f);
      GalleryScreenChecks.settle(test, activity);
      ui(
          test,
          () -> {
            require(
                burst.equals(get(activity, "burstMembers")), "Badge-area tap opens original burst");
            View hero = described(root(activity), "合成写真 3.jpg、タップで写真を拡大");
            require(
                description(hero).contains("共有したアプリ 7件") && !description(hero).contains("代表以外"),
                "Burst hero reads only active photo history");
            for (ShareHistoryUi.Overlay overlay :
                views(root(activity), ShareHistoryUi.Overlay.class)) decoration(overlay);
            require(
                views(root(activity), ShareHistoryUi.Overlay.class).size() >= 3,
                "Hero and two thumbnail badges");
          });
      capture(test, activity, captures, prefix + "-burst", null, width, font);
      tap(test, () -> described(root(activity), "合成写真 3.jpg、タップで写真を拡大"), 0.90f, 0.86f);
      awaitViewer(test, activity);
      ui(
          test,
          () -> {
            require((int) get(activity, "index") == 3, "Hero badge-area tap opens the same photo");
            PhotoViewerUi viewer = ViewerScreenChecks.viewer(activity);
            require(
                description(viewer.image).contains("共有したアプリ 7件")
                    && description(viewer.image).contains("ほか5件"),
                "Viewer accessibility count");
            decoration(viewer.shared);
          });
      capture(test, activity, captures, prefix + "-viewer-many", null, width, font);
      clickZoomWithoutSheetAnimation(test, activity);
      ui(
          test,
          () -> require(ViewerScreenChecks.viewer(activity).image.isZoomed(), "Viewer zoomed"));
      capture(test, activity, captures, prefix + "-viewer-zoom", null, width, font);
      clickZoomWithoutSheetAnimation(test, activity);
      information(test, activity, captures, prefix + "-info-many", width, font, true);
      ui(
          test,
          () -> {
            activity.onBackPressed();
            activity.onBackPressed();
          });
      GalleryScreenChecks.settle(test, activity);

      for (int i = 0; i <= 2; i++) {
        int count = i;
        tap(test, () -> cell(activity, count), 0.84f, 0.82f);
        awaitViewer(test, activity);
        ui(
            test,
            () -> {
              require(
                  (int) get(activity, "index") == count,
                  "Tap selects photo for history count " + count);
              String description = description(ViewerScreenChecks.viewer(activity).image);
              require(
                  count == 0
                      ? !description.contains("共有したアプリ")
                      : description.contains("共有したアプリ " + count + "件"),
                  "Viewer history count " + count);
            });
        capture(test, activity, captures, prefix + "-viewer-" + count, null, width, font);
        if (i == 0)
          information(test, activity, captures, prefix + "-info-empty", width, font, false);
        ui(test, activity::onBackPressed);
        GalleryScreenChecks.settle(test, activity);
      }
      return "PASS share-history screens: generated photos, actual gallery/selection/burst/viewer/info, "
          + "0/1/2/7 apps, rank and cached cloud preview, photo taps near the badges (shifted inward for system gestures if needed), AX labels and decoration, "
          + "removed long label, zoom, hardware captures with geometry. No handoffs or history writes.\n";
    } finally {
      try (rankings) {
        ui(test, activity::finish);
        test.waitForIdleSync();
        for (File file : scratch.listFiles()) file.delete();
        scratch.delete();
      }
    }
  }

  private static void freezeHistory(Instrumentation test, MainActivity activity) throws Exception {
    ui(
        test,
        () ->
            activity
                .getSharedPreferences(ShareHistoryReceiver.PREFS, 0)
                .unregisterOnSharedPreferenceChangeListener(
                    (SharedPreferences.OnSharedPreferenceChangeListener)
                        get(activity, "historyChanges")));
    for (int i = 0; i < 8; i++) {
      ((ExecutorService) get(activity, "historyReads")).submit(() -> {}).get(15, TimeUnit.SECONDS);
      test.waitForIdleSync();
      boolean[] reading = {true};
      ui(test, () -> reading[0] = (boolean) get(activity, "historyReading"));
      if (!reading[0]) return;
    }
    throw new AssertionError("Startup history did not settle before fixture");
  }

  private static Bitmap fixtureBitmap(int i) {
    int[] sky = {
      0xff496a88, 0xff65547e, 0xff856c59, 0xff5e7c8b, 0xff7b5e77, 0xff656c90, 0xff627556
    };
    Bitmap bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(bitmap);
    Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    paint.setShader(new LinearGradient(0, 0, 540, 480, sky[i], 0xff161f28, Shader.TileMode.CLAMP));
    canvas.drawRect(0, 0, 640, 480, paint);
    paint.setShader(null);
    paint.setColor(0xffdac9a2);
    canvas.drawCircle(150 + 60 * i, 155 + 16 * i, 54, paint);
    return bitmap;
  }

  private static List<ShareHistoryUi.Item> items(List<Bitmap> bitmaps) {
    String[] labels = {LONG_LABEL, "合成メッセージ", "合成ノート", "合成アルバム", "合成ドライブ", "合成メール", "合成ファイル"};
    int[] colors = {0, 0xff2767bd, 0xff1e9f84, 0xffcc775a, 0xffaa73c9, 0xffb94e68, 0xff4a809d};
    List<ShareHistoryUi.Item> result = new ArrayList<>();
    for (int i = 0; i < labels.length; i++) {
      Bitmap icon = null;
      if (i > 0) {
        icon = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888);
        icon.eraseColor(colors[i]);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(0xfff4f1ea);
        if (i % 2 == 0) new Canvas(icon).drawCircle(16, 16, 8, paint);
        else new Canvas(icon).drawRoundRect(8, 10, 24, 22, 4, 4, paint);
        bitmaps.add(icon);
      }
      result.add(
          new ShareHistoryUi.Item(
              new ShareHistoryStore.Entry("fixture.app" + i, labels[i], DATE - i * 60000L),
              new ShareHistoryUi.App(icon, i > 0)));
    }
    return result;
  }

  private static void checkThumbnailShareFade(
      Instrumentation test, MainActivity activity, List<ShareHistoryUi.Item> items)
      throws Exception {
    var appeared = ThumbnailCell.Badges.class.getDeclaredField("shareAppeared");
    appeared.setAccessible(true);
    ui(
        test,
        () -> {
          ThumbnailCell.Badges badges = new ThumbnailCell.Badges(activity);
          badges.shared("share-fade-fixture", items);
          float density = activity.getResources().getDisplayMetrics().density;
          int side = GalleryUi.dp(activity, 96);
          float size = side / density;
          badges.layout(0, 0, side, side);
          Bitmap actual = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
          Bitmap reference = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
          int[] alpha = {-1};
          Canvas observed =
              new Canvas(actual) {
                @Override
                public int saveLayerAlpha(float l, float t, float r, float b, int opacity) {
                  require(alpha[0] == -1, "At most one thumbnail share layer");
                  alpha[0] = opacity;
                  return super.saveLayerAlpha(l, t, r, b, opacity);
                }
              };
          ShareHistoryUi.Painter painter = new ShareHistoryUi.Painter(activity);
          try {
            for (int opacity : new int[] {0, 128, 255}) {
              actual.eraseColor(0);
              reference.eraseColor(0);
              alpha[0] = -1;
              observed.save();
              observed.scale(density, density);
              badges.drawShareBadge(observed, size, size, 5, 0, opacity);
              require(
                  alpha[0] == (opacity < 255 ? opacity : -1),
                  "Thumbnail share layer follows the requested opacity");
              require(observed.getSaveCount() == 2, "Share pill restores its canvas state");
              observed.restore();

              // Compare with the old composite, which always drew the whole pill into one layer.
              Canvas layered = new Canvas(reference);
              layered.scale(density, density);
              int save = layered.saveLayerAlpha(0, 0, size, size, opacity);
              painter.draw(
                  layered, items, size - 5, size - 5, size - 10, size - 10, 14, 20, 2, false,
                  false);
              layered.restoreToCount(save);
              require(actual.sameAs(reference), "Thumbnail share pill preserves grouped pixels");
            }
            actual.eraseColor(0);
            alpha[0] = -1;
            appeared.setLong(badges, SystemClock.uptimeMillis() - 1000);
            badges.onDraw(observed);
            require(alpha[0] == -1, "A completed fade leaves no thumbnail share layer");
            require(observed.getSaveCount() == 1, "Thumbnail leaves no saved canvas states");
            require(actual.sameAs(reference), "Thumbnail draws the settled share pill");
          } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
          } finally {
            actual.recycle();
            reference.recycle();
          }
        });
  }

  private static PhotoRanking rank(RankingFixture store, List<String> keys, List<Integer> members)
      throws java.io.IOException {
    String winner = keys.get(members.get(0));
    PhotoRanking ranking = store.startBurst(List.of(winner, keys.get(members.get(1))), "A:");
    return ranking.choose(ranking.upper().equals(winner));
  }

  private static void checkGrid(Instrumentation test, MainActivity activity, boolean selected)
      throws Exception {
    ui(
        test,
        () -> {
          int[] counts = {0, 1, 2, 7, 7};
          int[] photoIndices = {0, 1, 2, 3, 5};
          for (int i = 0; i < counts.length; i++) {
            ThumbnailCell cell = cell(activity, photoIndices[i]);
            require(
                cell != null && cell.badges.shared.size() == counts[i],
                "Bound grid history count " + counts[i]);
            String description = description(cell);
            require(
                counts[i] == 0
                    ? !description.contains("共有したアプリ")
                    : description.contains("共有したアプリ " + counts[i] + "件"),
                "Grid history AX count");
            require(
                !description.contains("代表以外の共有アプリ"),
                "Representative does not inherit other member history");
            decoration(cell.badges);
            if (i >= 3)
              require(
                  cell.badges.selected == selected && cell.badges.rank.equals("1位"),
                  "Rank preserved alongside share history");
            if (i == 4)
              require(cell.badges.cloud, "Cloud mark preserved alongside rank and share history");
          }
        });
  }

  private static void information(
      Instrumentation test,
      MainActivity activity,
      File directory,
      String name,
      int width,
      float font,
      boolean many)
      throws Exception {
    ViewerScreenChecks.clickSecondary(test, activity, "情報");
    View[] dialog = new View[1];
    TextView[] expected = new TextView[1];
    for (int i = 0; i < 100 && expected[0] == null; i++) {
      ui(
          test,
          () -> {
            for (View window : WindowInspector.getGlobalWindowViews()) {
              for (TextView label : views(window, TextView.class)) {
                if ((many ? LONG_LABEL : "まだありません").contentEquals(label.getText())
                    && window.hasWindowFocus()) {
                  expected[0] = label;
                  dialog[0] = window;
                  break;
                }
              }
            }
          });
      if (expected[0] == null) Thread.sleep(30);
    }
    require(expected[0] != null, "Information sheet shows expected history");
    ConsistencyLayoutChecks.frame(test, dialog[0]);
    List<TextView> dates = new ArrayList<>();
    if (many)
      ui(
          test,
          () -> {
            require(expected[0].getLineCount() > 1, "Long removed-app label wraps");
            List<TextView> labels = views(dialog[0], TextView.class);
            require(
                labels.stream().anyMatch(view -> view.getText().toString().contains("・使えないアプリ")),
                "Removed app explanation retained");
            for (TextView label : labels)
              if (label.getText().toString().startsWith("2026/")) dates.add(label);
            require(dates.size() == 7, "Information sheet contains all seven dated destinations");
          });
    capture(test, activity, directory, name, dialog[0], width, font);
    if (many) {
      ScrollView[] scroll = new ScrollView[1];
      ui(
          test,
          () -> {
            for (android.view.ViewParent parent = dates.get(0).getParent();
                parent != null;
                parent = parent.getParent()) {
              if (parent instanceof ScrollView) {
                scroll[0] = (ScrollView) parent;
                break;
              }
            }
            require(scroll[0] != null, "Information history has a scroll container");
          });
      for (TextView date : dates) {
        ui(
            test,
            () ->
                date.requestRectangleOnScreen(
                    new Rect(0, 0, date.getWidth(), date.getHeight()), true));
        ConsistencyLayoutChecks.frame(test, dialog[0]);
        ui(
            test,
            () -> {
              Rect visible = new Rect();
              require(
                  date.getLocalVisibleRect(visible) && visible.height() >= date.getHeight() - 1,
                  "Each history timestamp is reachable by scrolling");
            });
      }
      ui(
          test,
          () -> require(scroll[0].getScrollY() > 0, "Information fixture exercises scrolling"));
      capture(test, activity, directory, name + "-scrolled", dialog[0], width, font);
    }
    test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
    test.waitForIdleSync();
  }

  private static void awaitViewer(Instrumentation test, MainActivity activity) throws Exception {
    test.waitForIdleSync();
    Future<?> viewing = (Future<?>) get(activity, "viewing");
    require(viewing != null, "Photo tap launched viewer");
    viewing.get(30, TimeUnit.SECONDS);
    test.waitForIdleSync();
    ConsistencyLayoutChecks.frame(test, root(activity));
    ui(
        test,
        () ->
            require(
                (boolean) get(activity, "detail") && get(activity, "activePreview") != null,
                "Generated photo loaded"));
  }

  private static void clickZoomWithoutSheetAnimation(Instrumentation test, MainActivity activity)
      throws Exception {
    PhotoViewerUi viewer = ViewerScreenChecks.viewer(activity);
    var actionSheet = PhotoViewerUi.class.getDeclaredField("actionSheet");
    actionSheet.setAccessible(true);
    ui(
        test,
        () -> {
          viewer.openActions();
          try {
            BottomSheetDialog sheet = (BottomSheetDialog) actionSheet.get(viewer);
            require(sheet != null && sheet.isShowing(), "Viewer zoom action sheet opened");
            sheet.getWindow().setWindowAnimations(0);
            sheet.setDismissWithAnimation(false);
          } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
          }
        });
    View menu = ShareScreenChecks.modal(test, activity);
    ConsistencyLayoutChecks.frame(test, menu);
    test.waitForIdleSync();
    ui(
        test,
        () -> {
          var zoom = viewer.actionButton("拡大");
          Rect visible = new Rect();
          require(
              zoom != null
                  && zoom.isShown()
                  && zoom.getRootView() == menu
                  && zoom.getGlobalVisibleRect(visible)
                  && visible.width() == zoom.getWidth()
                  && visible.height() == zoom.getHeight(),
              "Zoom action is visible in the focused sheet");
          require(zoom.performClick(), "Viewer zoom action clicked");
        });
    awaitZoomActionDismissal(test, activity);
  }

  private static void awaitZoomActionDismissal(Instrumentation test, MainActivity activity)
      throws InterruptedException {
    long deadline = SystemClock.uptimeMillis() + 5000;
    boolean[] dismissed = {false};
    do {
      ui(
          test,
          () -> {
            PhotoViewerUi viewer = ViewerScreenChecks.viewer(activity);
            dismissed[0] =
                !viewer.actionButton("拡大").isAttachedToWindow() && viewer.hasWindowFocus();
          });
      if (dismissed[0]) return;
      Thread.sleep(16);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("Viewer zoom action sheet did not detach and return focus");
  }

  private static View root(MainActivity activity) {
    return (View) get(activity, "root");
  }

  private static ThumbnailCell cell(MainActivity activity, int index) {
    return (ThumbnailCell)
        described(root(activity), "合成写真 " + index + ".jpg、", ThumbnailCell.class);
  }

  private static View described(View root, String prefix) {
    return described(root, prefix, View.class);
  }

  private static View described(View root, String prefix, Class<? extends View> type) {
    for (View view : views(root, type)) if (description(view).startsWith(prefix)) return view;
    return null;
  }

  private static String description(View view) {
    require(view != null, "View with photo description");
    return String.valueOf(view.getContentDescription());
  }

  private static <T extends View> List<T> views(View view, Class<T> type) {
    List<T> result = new ArrayList<>();
    append(view, type, result);
    return result;
  }

  private static <T extends View> void append(View view, Class<T> type, List<T> result) {
    if (type.isInstance(view)) result.add(type.cast(view));
    if (view instanceof ViewGroup) {
      ViewGroup parent = (ViewGroup) view;
      for (int i = 0; i < parent.getChildCount(); i++) append(parent.getChildAt(i), type, result);
    }
  }

  private static void decoration(View view) {
    require(
        !view.isClickable()
            && !view.isFocusable()
            && view.getImportantForAccessibility() == View.IMPORTANT_FOR_ACCESSIBILITY_NO,
        "Badge adds no accessibility or touch target");
  }

  private static void tap(
      Instrumentation test, java.util.function.Supplier<View> find, float x, float y)
      throws Exception {
    View[] target = new View[1];
    ui(
        test,
        () -> {
          target[0] = find.get();
          require(target[0] != null, "Photo pointer target");
        });
    ConsistencyLayoutChecks.frame(test, target[0]);
    boolean[] reveal = {false};
    ui(
        test,
        () -> {
          View view = target[0];
          int localX = Math.round(view.getWidth() * x), localY = Math.round(view.getHeight() * y);
          Rect visible = new Rect();
          if (!view.getLocalVisibleRect(visible) || !visible.contains(localX, localY)) {
            Log.i(
                "LoupeShareFixtureTouch",
                "Revealing clipped photo: "
                    + touchWindowState(view)
                    + " photo="
                    + java.util.Arrays.toString(bounds(view))
                    + " localVisible="
                    + visible.toShortString()
                    + " localTap=("
                    + localX
                    + ","
                    + localY
                    + ")");
            view.requestRectangleOnScreen(new Rect(0, 0, view.getWidth(), view.getHeight()), true);
            reveal[0] = true;
          }
        });
    if (reveal[0]) {
      test.waitForIdleSync();
      ui(
          test,
          () -> {
            target[0] = find.get();
            require(target[0] != null, "Photo pointer target after scrolling");
          });
      ConsistencyLayoutChecks.frame(test, target[0]);
    }
    MotionEvent.PointerProperties finger = new MotionEvent.PointerProperties();
    finger.id = 0;
    finger.toolType = MotionEvent.TOOL_TYPE_FINGER;
    MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
    coords.size = 1f;
    int[] display = {-1};
    String[] windowState = new String[1];
    ui(
        test,
        () -> {
          View view = target[0];
          int[] origin = new int[2];
          view.getLocationOnScreen(origin);
          int localX = Math.round(view.getWidth() * x), localY = Math.round(view.getHeight() * y);
          Rect visible = new Rect();
          boolean photoVisible = view.getLocalVisibleRect(visible);
          int requestedX = origin[0] + localX;
          WindowManager windowManager = view.getContext().getSystemService(WindowManager.class);
          Rect screen = windowManager.getMaximumWindowMetrics().getBounds();
          WindowInsets insets = view.getRootWindowInsets();
          Insets gestures =
              insets == null
                  ? Insets.NONE
                  : insets.getInsets(
                      WindowInsets.Type.systemGestures()
                          | WindowInsets.Type.mandatorySystemGestures());
          // OEM gesture windows can extend past the inset they report to a narrowed app window.
          int edgeGuard = GalleryUi.dp(view.getContext(), 24);
          int safeLeft =
              Math.max(origin[0] + visible.left, screen.left + Math.max(edgeGuard, gestures.left));
          int safeRight =
              Math.min(
                  origin[0] + visible.right, screen.right - Math.max(edgeGuard, gestures.right));
          int safeX = Math.max(safeLeft, Math.min(requestedX, safeRight - 1));
          boolean inPhoto =
              photoVisible && safeLeft < safeRight && visible.contains(safeX - origin[0], localY);
          coords.x = safeX;
          coords.y = origin[1] + localY;
          if (view.getDisplay() != null) display[0] = view.getDisplay().getDisplayId();
          windowState[0] =
              touchWindowState(view)
                  + " photo="
                  + java.util.Arrays.toString(bounds(view))
                  + " localVisible="
                  + visible.toShortString()
                  + " localTap=("
                  + localX
                  + ","
                  + localY
                  + ")"
                  + " safeScreenX="
                  + safeX
                  + " safeRange=["
                  + safeLeft
                  + ","
                  + safeRight
                  + ")"
                  + " screen="
                  + screen.toShortString()
                  + " gestures="
                  + gestures;
          if (safeX != requestedX)
            Log.i("LoupeShareFixtureTouch", "Tap moved inward: " + windowState[0]);
          if (!inPhoto || view != find.get() || !view.hasWindowFocus() || display[0] < 0) {
            Log.e("LoupeShareFixtureTouch", "Target not ready: " + windowState[0]);
            throw new AssertionError(
                "Tap requires the same visible photo in the focused app window");
          }
        });

    long down = SystemClock.uptimeMillis();
    for (int action : new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
      coords.pressure = action == MotionEvent.ACTION_DOWN ? 1f : 0f;
      long time = SystemClock.uptimeMillis();
      MotionEvent.PointerProperties[] pointers = {finger};
      MotionEvent.PointerCoords[] positions = {coords};
      MotionEvent event =
          Build.VERSION.SDK_INT >= 35
              ? MotionEvent.obtain(
                  down,
                  time,
                  action,
                  1,
                  pointers,
                  positions,
                  0,
                  0,
                  1,
                  1,
                  0,
                  0,
                  InputDevice.SOURCE_TOUCHSCREEN,
                  display[0],
                  0,
                  MotionEvent.CLASSIFICATION_NONE)
              : MotionEvent.obtain(
                  down,
                  time,
                  action,
                  1,
                  pointers,
                  positions,
                  0,
                  0,
                  1,
                  1,
                  0,
                  0,
                  InputDevice.SOURCE_TOUCHSCREEN,
                  0);
      require(event != null, "Touch event constructed");
      try {
        test.sendPointerSync(event);
      } catch (RuntimeException rejected) {
        Log.e(
            "LoupeShareFixtureTouch",
            "Injection rejected: "
                + event
                + " explicitDisplay="
                + (Build.VERSION.SDK_INT >= 35 ? display[0] : "platform default")
                + " "
                + windowState[0]);
        ui(
            test,
            () ->
                Log.e(
                    "LoupeShareFixtureTouch",
                    "Window after rejection: " + touchWindowState(target[0])));
        throw rejected;
      } finally {
        event.recycle();
      }
      if (action == MotionEvent.ACTION_DOWN) SystemClock.sleep(40);
    }
    test.waitForIdleSync();
  }

  private static String touchWindowState(View target) {
    StringBuilder state =
        new StringBuilder("attached=")
            .append(target.isAttachedToWindow())
            .append(" shown=")
            .append(target.isShown())
            .append(" focus=")
            .append(target.hasWindowFocus())
            .append(" display=")
            .append(target.getDisplay() == null ? -1 : target.getDisplay().getDisplayId())
            .append(" decor=")
            .append(java.util.Arrays.toString(bounds(target.getRootView())));
    for (android.view.ViewParent parent = target.getParent();
        parent != null;
        parent = parent.getParent()) {
      if (parent instanceof ScrollingGrid) {
        ScrollingGrid grid = (ScrollingGrid) parent;
        state
            .append(" grid=")
            .append(java.util.Arrays.toString(bounds(grid)))
            .append(" firstRow=")
            .append(grid.getFirstVisiblePosition())
            .append(" lastRow=")
            .append(grid.getLastVisiblePosition());
        break;
      }
    }
    for (View window : WindowInspector.getGlobalWindowViews()) {
      if (window.isShown()) {
        state
            .append(" window=")
            .append(window.getClass().getSimpleName())
            .append(java.util.Arrays.toString(bounds(window)))
            .append(" focus=")
            .append(window.hasWindowFocus());
      }
    }
    return state.toString();
  }

  private static void capture(
      Instrumentation test,
      MainActivity activity,
      File directory,
      String name,
      View focusedWindow,
      int width,
      float font)
      throws Exception {
    View root = root(activity);
    ConsistencyLayoutChecks.frame(test, focusedWindow == null ? root : focusedWindow);
    int[][] bounds = new int[4][];
    Insets[] systemBars = new Insets[1];
    ui(
        test,
        () -> {
          View decor = activity.getWindow().getDecorView();
          bounds[0] = bounds(decor);
          bounds[1] = bounds(decor.findViewById(android.R.id.content));
          bounds[2] = bounds(root);
          bounds[3] = bounds(focusedWindow == null ? decor : focusedWindow);
          WindowInsets insets = decor.getRootWindowInsets();
          if (insets != null) systemBars[0] = insets.getInsets(WindowInsets.Type.systemBars());
          require(
              root.getWidth() == GalleryUi.dp(activity, width),
              "Rendered width equals requested fixture width");
          require(
              Math.abs(activity.getResources().getConfiguration().fontScale - font) < .001f,
              "Fixture font scale");
        });
    Bitmap screen = test.getUiAutomation().takeScreenshot();
    require(screen != null, "Hardware screenshot");
    Bitmap cropped = null;
    try {
      int[] decor = bounds[0];
      int left = Math.max(0, decor[0]), top = Math.max(0, decor[1]);
      require(
          decor[0] >= 0
              && decor[1] >= 0
              && decor[0] + decor[2] <= screen.getWidth()
              && decor[1] + decor[3] <= screen.getHeight(),
          "Fixture window must fit physical display for complete capture");
      int right = Math.min(screen.getWidth(), decor[0] + decor[2]);
      int bottom = Math.min(screen.getHeight(), decor[1] + decor[3]);
      cropped = Bitmap.createBitmap(screen, left, top, right - left, bottom - top);
      try (FileOutputStream out = new FileOutputStream(new File(directory, name + ".png"))) {
        require(cropped.compress(Bitmap.CompressFormat.PNG, 100, out), "Screenshot output");
      }
      Insets bars = systemBars[0];
      JSONObject metadata =
          new JSONObject()
              .put("decor", new JSONArray(bounds[0]))
              .put("content", new JSONArray(bounds[1]))
              .put("root", new JSONArray(bounds[2]))
              .put("focusedWindow", new JSONArray(bounds[3]))
              .put("crop", new JSONArray(new int[] {left, top, right - left, bottom - top}))
              .put(
                  "display", new JSONArray(new int[] {0, 0, screen.getWidth(), screen.getHeight()}))
              .put("density", activity.getResources().getDisplayMetrics().density)
              .put("densityDpi", activity.getResources().getDisplayMetrics().densityDpi)
              .put("widthDp", width)
              .put("fontScale", font)
              .put(
                  "systemBars",
                  bars == null
                      ? JSONObject.NULL
                      : new JSONObject()
                          .put("left", bars.left)
                          .put("top", bars.top)
                          .put("right", bars.right)
                          .put("bottom", bars.bottom));
      Files.write(
          new File(directory, name + ".json").toPath(),
          metadata.toString(2).getBytes(StandardCharsets.UTF_8));
    } finally {
      if (cropped != null && cropped != screen) cropped.recycle();
      screen.recycle();
    }
  }

  private static int[] bounds(View view) {
    int[] at = new int[2];
    view.getLocationOnScreen(at);
    return new int[] {at[0], at[1], view.getWidth(), view.getHeight()};
  }
}
