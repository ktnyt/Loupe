package jp.nano.rawgallery;

import static jp.nano.rawgallery.DrawComparison.*;

import android.app.Instrumentation;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.util.LruCache;
import android.view.*;
import android.widget.BaseAdapter;
import java.io.*;
import java.lang.reflect.*;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

/** The product's gallery adapter supplies the draw state, thumbnails and actual scrolling rows. */
final class GalleryDraw implements DrawComparison.Scene {
  private final MainActivity app;
  private final boolean fade;
  private final Bitmap tile = tile();
  private final String nonce = "gpu-" + UUID.randomUUID();
  private final List<PhotoRepository.Photo> photos = new ArrayList<>();
  private final List<List<Integer>> groups = new ArrayList<>();
  private final Map<String, List<ShareHistoryUi.Item>> history = new HashMap<>();
  private final List<String> keys = new ArrayList<>();
  private final List<ShareHistoryUi.Item> one, two;
  private final Field appeared;
  private Path directory;
  private boolean ownPreferences;
  private RankingStore rankings;
  private ScrollingGrid grid;
  private ThumbnailCell subject;
  private BaseAdapter adapter;
  private final Rect visible = new Rect();
  private int startPosition, finalPosition, requestedPx, sentPx, lastFade = -1, transitions;
  private int intermediate, opaque, selectedFrames, rankFrames, videoFrames, preDraws;
  private boolean lastOpaque, baselineChecked;
  private int startRow, startTop;

  GalleryDraw(MainActivity app, String scene) throws Exception {
    this.app = app;
    fade = scene.equals("fade");
    appeared = field(ThumbnailCell.Badges.class, "shareAppeared");
    var first =
        new ShareHistoryUi.Item(
            new ShareHistoryStore.Entry("fixture.first", "A", 1),
            new ShareHistoryUi.App(tile, true));
    var second =
        new ShareHistoryUi.Item(
            new ShareHistoryStore.Entry("fixture.second", "B", 2),
            new ShareHistoryUi.App(tile, true));
    one = List.of(first);
    two = List.of(first, second);
  }

  @Override
  public void prepare(Instrumentation test) throws Exception {
    directory = Files.createTempDirectory(app.getCacheDir().toPath(), nonce);
    Path prefs = app.getDataDir().toPath().resolve("shared_prefs");
    require(
        Files.notExists(prefs.resolve(nonce + ".xml"), LinkOption.NOFOLLOW_LINKS)
            && Files.notExists(prefs.resolve(nonce + ".xml.bak"), LinkOption.NOFOLLOW_LINKS));
    ownPreferences = true;
    rankings = new RankingStore(app.getSharedPreferences(nonce, Context.MODE_PRIVATE));
    rankings.awaitReady();
    for (int i = 0; i < 120; i++) {
      String name = String.format(Locale.ROOT, "tile-%03d.%s", i, i % 6 == 5 ? "mp4" : "jpg");
      // A synthetic, never-opened URI. Every real adapter request must hit the prepared memory
      // tile.
      var photo =
          new PhotoRepository.Photo(
              Uri.fromFile(directory.resolve(name).toFile()),
              name,
              nonce + "/",
              100,
              i + 1,
              1000 - i);
      photos.add(photo);
      groups.add(List.of(i));
      String key = ArchiveStore.key(photo);
      keys.add(key);
      history.put(key, one);
      if (i % 6 == 0)
        require(
            rankings
                    .submitSingleBest(key, false, true)
                    .toCompletableFuture()
                    .get(4, TimeUnit.SECONDS)
                    .outcome()
                == RankingStore.Outcome.SAVED);
    }
    File scratch = directory.toFile();
    var repository =
        new PhotoRepository(
            new ContextWrapper(app) {
              @Override
              public Context getApplicationContext() {
                return this;
              }

              @Override
              public File getCacheDir() {
                return scratch;
              }

              @Override
              public File getFilesDir() {
                return scratch;
              }
            });
    ui(
        test,
        () -> {
          require(protectedWindow(app));
          set(app, "repository", repository);
          set(app, "photos", photos);
          set(app, "bundles", groups);
          set(app, "rankingStore", rankings);
          set(app, "filter", "すべて");
          set(app, "rankFilter", 0);
          set(app, "albumFolder", null);
          set(app, "burstMembers", null);
          set(app, "selecting", true);
          set(app, "pendingRestore", null);
          set(app, "shareHistory", history);
          set(app, "historyLoaded", true);
          set(app, "historyReadFailed", false);
          set(
              app,
              "indexedBurstGapMillis",
              BurstGapSettings.readMillis(SettingsRepository.open(app)));
          @SuppressWarnings("unchecked")
          Set<String> selected = (Set<String>) get(app, "selectedPhotos");
          @SuppressWarnings("unchecked")
          LruCache<String, Bitmap> thumbs = (LruCache<String, Bitmap>) get(app, "thumbs");
          for (int i = 0; i < photos.size(); i++) {
            var p = photos.get(i);
            thumbs.put(PreviewPlaceholders.key(p) + ":400", tile);
            if (i % 6 == 0) selected.add(p.uri.toString());
          }
          Method gallery = MainActivity.class.getDeclaredMethod("gallery");
          gallery.setAccessible(true);
          gallery.invoke(app);
          grid = (ScrollingGrid) get(app, "grid");
          adapter = (BaseAdapter) get(app, "adapter");
        });
  }

  private ThumbnailCell first(View v) {
    if (v instanceof ThumbnailCell cell
        && String.valueOf(cell.getContentDescription()).startsWith(photos.get(0).name + "、"))
      return cell;
    if (v instanceof ViewGroup g)
      for (int i = 0; i < g.getChildCount(); i++) {
        var found = first(g.getChildAt(i));
        if (found != null) return found;
      }
    return null;
  }

  @Override
  public boolean ready() throws Exception {
    subject = first(grid);
    boolean ready =
        grid.isShown()
            && grid.isHardwareAccelerated()
            && grid.getHeight() > 0
            && subject != null
            && subject.badges.shared == one
            && subject.badges.selected
            && "1位".equals(subject.badges.rank)
            && subject.image.getDrawable() instanceof BitmapDrawable b
            && b.getBitmap() == tile;
    if (ready && !fade && !baselineChecked) {
      scan(grid);
      baselineChecked = true;
    }
    return ready;
  }

  @Override
  public void begin() {
    startPosition = grid.firstCellPosition();
    startRow = grid.getFirstVisiblePosition();
    startTop = grid.getChildAt(0).getTop();
    requestedPx = Math.round(1440 * app.getResources().getDisplayMetrics().density);
  }

  @Override
  public void step(float progress) {
    if (!fade) {
      int target = Math.round(progress * requestedPx), delta = target - sentPx;
      if (delta > 0) grid.scrollListBy(delta);
      sentPx = target;
      return;
    }
    // Reset/extend the same attached, same-key item through the product adapter. Its
    // shared() starts the ordinary 180 ms animation only when the item list grows.
    int cycle = Math.min(4, (int) (progress * 5));
    if (cycle == lastFade) return;
    lastFade = cycle;
    history.put(keys.get(0), one);
    require(adapter.getView(0, subject, (ViewGroup) subject.getParent()) == subject);
    history.put(keys.get(0), two);
    require(
        adapter.getView(0, subject, (ViewGroup) subject.getParent()) == subject
            && subject.badges.shared == two);
    transitions++;
  }

  @Override
  public void observe() throws Exception {
    require(grid.isShown() && grid.isHardwareAccelerated());
    preDraws++;
    if (fade) {
      require(subject.isShown() && subject.getGlobalVisibleRect(visible));
      int alpha = ShareHistoryUi.alpha(appeared.getLong(subject.badges));
      if (alpha > 0 && alpha < 255) intermediate++;
      lastOpaque = alpha == 255;
      if (lastOpaque) opaque++;
    }
  }

  private void scan(View v) throws Exception {
    if (v instanceof ThumbnailCell cell) {
      if (!cell.isShown() || !cell.getGlobalVisibleRect(visible)) return;
      require(cell.image.getDrawable() instanceof BitmapDrawable b && b.getBitmap() == tile);
      var badges = cell.badges;
      if (badges.selected) selectedFrames++;
      if (!badges.rank.isEmpty()) rankFrames++;
      if (badges.video) videoFrames++;
      require(!badges.shared.isEmpty() && ShareHistoryUi.alpha(appeared.getLong(badges)) == 255);
      opaque++;
    } else if (v instanceof ViewGroup g)
      for (int i = 0; i < g.getChildCount(); i++) scan(g.getChildAt(i));
  }

  @Override
  public void check(JSONObject report) throws Exception {
    finalPosition = grid.firstCellPosition();
    if (!fade) scan(grid);
    report
        .put("hardware_window_predraws", preDraws)
        .put("opaque_badge_observations", opaque)
        .put("fade_mid_observations", intermediate)
        .put("same_key_transitions", transitions)
        .put("selected_cell_observations", selectedFrames)
        .put("rank_cell_observations", rankFrames)
        .put("video_cell_observations", videoFrames)
        .put("first_row_start", startRow)
        .put("first_row_end", grid.getFirstVisiblePosition())
        .put("row_top_start_px", startTop)
        .put("row_top_end_px", grid.getChildAt(0).getTop())
        .put("first_cell_start", startPosition)
        .put("first_cell_end", finalPosition)
        .put("scroll_requested_px", fade ? 0 : requestedPx)
        .put("scroll_sent_px", sentPx);
    require(preDraws >= 3 && opaque > 0);
    if (fade) require(transitions == 5 && intermediate > 0 && lastOpaque);
    else
      require(
          selectedFrames > 0
              && rankFrames > 0
              && videoFrames > 0
              && sentPx == requestedPx
              && finalPosition > startPosition);
  }

  @Override
  public void cleanup() throws Exception {
    if (ownPreferences) require(app.deleteSharedPreferences(nonce));
    if (directory != null) {
      for (String dir : List.of("previews", "prepared-previews"))
        Files.deleteIfExists(directory.resolve(dir));
      Files.delete(
          directory); // Unexpected source or cache files are retained, never recursively removed.
    }
  }
}
