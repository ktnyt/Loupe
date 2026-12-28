package jp.nano.rawgallery;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** In-memory scroll positions for the lifetime of one library activity. */
final class LibraryPositions {
  private final Map<String, GalleryPosition> saved = new HashMap<>();
  private String shown;
  private int albumCell, albumTop;
  private boolean albumHeader = true;

  void bind(String folder, String filter, int rankFilter, List<Integer> burst) {
    // Snapshot the scope shown by the grid before navigation changes the Activity fields.
    shown = folder + "|" + filter + "|" + rankFilter + "|" + burst;
  }

  void remember(
      ScrollingGrid grid, List<PhotoRepository.Photo> photos, List<List<Integer>> displayed) {
    if (grid == null || !grid.isAttachedToWindow() || shown == null || photos.isEmpty()) return;
    GalleryPosition position = GalleryPosition.capture(grid, photos, displayed);
    if (position != null) saved.put(shown, position);
  }

  void restore(
      ScrollingGrid grid, List<PhotoRepository.Photo> photos, List<List<Integer>> displayed) {
    GalleryPosition position = saved.get(shown);
    if (position != null && !displayed.isEmpty()) position.restore(grid, photos, displayed);
    else grid.selectCell(0);
  }

  void rememberAlbums(ScrollingGrid grid) {
    if (grid == null || !grid.isAttachedToWindow() || grid.getChildCount() == 0) return;
    albumCell = grid.firstCellPosition();
    albumTop = grid.getChildAt(0).getTop();
    albumHeader = grid.getFirstVisiblePosition() < grid.getHeaderViewsCount();
  }

  void restoreAlbums(ScrollingGrid grid) {
    grid.restoreCell(albumCell, albumTop, albumHeader);
  }
}
