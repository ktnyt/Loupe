package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class VisiblePhotoSelectionTest {
  private final Set<String> selected = new LinkedHashSet<>();
  private final List<String> photos = new ArrayList<>(List.of("a", "b", "movie", "pending"));
  private final VisiblePhotoSelection selection =
      new VisiblePhotoSelection(selected, photos::get, i -> i == 2, i -> i == 3);
  private final List<Integer> burst = List.of(0, 1);
  private final List<List<Integer>> visible = List.of(burst, List.of(2), List.of(3));

  @Test
  void partialBurstIsCompletedInOrderThenRemoved() {
    selected.addAll(List.of("outside", "b"));
    assertFalse(selection.tileSelected(burst));
    assertTrue(selection.toggleTile(burst));
    assertEquals(List.of("outside", "b", "a"), List.copyOf(selected));
    assertTrue(selection.tileSelected(burst));
    assertTrue(selection.toggleTile(burst));
    assertEquals(Set.of("outside"), selected);
  }

  @Test
  void emptyAndVideoOnlyAreNeverFullySelected() {
    assertFalse(selection.tileSelected(List.of()));
    assertFalse(selection.allSelected(List.of()));
    assertFalse(selection.allSelected(List.of(List.of(2))));
    assertFalse(selection.toggleTile(List.of(2)));
    selection.toggleAll(List.of(List.of(2)));
    assertTrue(selected.isEmpty());
  }

  @Test
  void pendingPhotosCountButBulkChangesSkipThemAndVideos() {
    selected.add("outside");
    selection.toggleAll(visible);
    assertEquals(List.of("outside", "a", "b"), List.copyOf(selected));
    assertFalse(selection.allSelected(visible));
    selected.add("pending");
    assertTrue(selection.allSelected(visible));
    selection.toggleAll(visible);
    assertEquals(Set.of("outside", "pending"), selected);
  }

  @Test
  void reorderingDoesNotMoveSelectionToAnotherPhoto() {
    selection.toggleTile(List.of(0));
    Collections.swap(photos, 0, 1);
    assertFalse(selection.tileSelected(List.of(0)));
    assertTrue(selection.tileSelected(List.of(1)));
  }
}
