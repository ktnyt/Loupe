package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Set;
import org.junit.jupiter.api.Test;

class GalleryRemountTest {
  private final GalleryRemount.State state = new GalleryRemount.State();
  private final Set<String> both = Set.of("a", "b");
  private final GalleryRemount.Inventory full = inventory(both);
  private final GalleryRemount.Inventory internal = inventory(Set.of());
  private final GalleryRemount.Inventory one = inventory(Set.of("b"));

  private static GalleryRemount.Inventory inventory(Set<String> mounted) {
    return new GalleryRemount.Inventory(mounted, mounted, true);
  }

  @Test
  void bothCardsDisappearThenOnlyOneReturns() {
    state.begin(both, 100);
    assertTrue(state.waiting(full, 101));
    assertTrue(state.waiting(internal, 300));
    assertTrue(state.waiting(one, 700));
    assertTrue(state.waiting(new GalleryRemount.Inventory(both, Set.of("b"), true), 800));
    long scan = state.generation();
    assertFalse(state.valid(scan, internal, internal, Set.of(), 900));
    assertFalse(state.valid(scan, one, full, Set.of("b"), 1_200));
    assertFalse(state.valid(scan, full, full, Set.of("a"), 1_500));
    assertTrue(state.valid(scan, full, full, both, 2_000));
    state.published(scan);
    assertFalse(state.pending());
  }

  @Test
  void callbacksInvalidateAnIdenticalLookingScanAndOldCompletion() {
    long scan = state.generation();
    state.change("a", "ejecting", 100);
    state.change("a", "mounted", 200);
    assertFalse(state.valid(scan, full, full, both, 201));
    state.published(scan);
    assertTrue(state.pending());
    assertTrue(state.valid(state.generation(), full, full, both, 202));
  }

  @Test
  void realRemovalAndDeadlineReleaseTheWait() {
    state.begin(both, 0);
    state.change("a", "ejecting", 100);
    state.change("a", "ejecting", 11_000);
    assertTrue(state.waiting(one, 11_999));
    assertTrue(state.valid(state.generation(), one, one, Set.of("b"), 12_000));
    state.begin(both, 13_000);
    state.detached();
    assertTrue(state.valid(state.generation(), internal, internal, Set.of(), 13_010));
  }

  @Test
  void inventoryChangesWithoutCallbacksAlsoInvalidateTheScan() {
    assertFalse(state.valid(state.generation(), one, full, Set.of("b"), 0));
    assertFalse(state.valid(state.generation(), full, internal, both, 0));
  }
}
