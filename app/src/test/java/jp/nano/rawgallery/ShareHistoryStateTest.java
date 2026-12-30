package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class ShareHistoryStateTest {
  private static ShareHistoryUi.Item item(String pkg, long time) {
    return new ShareHistoryUi.Item(new ShareHistoryStore.Entry(pkg, pkg, time), null);
  }

  private static PhotoRepository.Photo photo() {
    return new PhotoRepository.Photo(
        null, "frame.jpg", "DCIM/", 76, 41, 0, 0, 0, new PhotoIdentity("local", "tag"));
  }

  @Test
  void overlappingRequestsQueueOneReadEvenOnFailure() {
    var state = new ShareHistoryState();
    assertTrue(state.beginRead());
    assertFalse(state.beginRead());
    assertFalse(state.beginRead());
    assertEquals(new ShareHistoryState.Update(false, false), state.finishRead(null));
    assertTrue(state.failed());
    assertFalse(state.loaded());
    assertTrue(state.takeReload());
    assertFalse(state.takeReload());
    assertTrue(state.beginRead());
    state.finishRead(Map.of());
    assertFalse(state.takeReload());
    assertFalse(state.failed());
    assertTrue(state.loaded());
  }

  @Test
  void failureRetainsItemsAndOnlyNewerHandoffsNotify() {
    var state = new ShareHistoryState();
    var old = List.of(item("a", 1));
    var history = Map.of("local", old);
    assertTrue(state.beginRead());
    assertEquals(new ShareHistoryState.Update(false, false), state.finishRead(history));
    state.beginRead();
    state.finishRead(null);
    assertTrue(state.loaded());
    assertTrue(state.failed());
    assertEquals(old, state.itemsFor(photo()));
    state.beginRead();
    assertEquals(new ShareHistoryState.Update(true, false), state.finishRead(history));
    state.beginRead();
    assertEquals(
        new ShareHistoryState.Update(true, true),
        state.finishRead(Map.of("local", List.of(item("a", 2)))));
    state.beginRead();
    assertEquals(new ShareHistoryState.Update(true, false), state.finishRead(Map.of()));
    assertTrue(state.itemsFor(photo()).isEmpty());
  }

  @Test
  void mergeUsesOnlyCurrentContentReferences() {
    var state = new ShareHistoryState();
    var recent = item("a", 5);
    var second = item("b", 3);
    var local = item("c", 2);
    state.beginRead();
    state.finishRead(
        Map.of(
            "local",
            List.of(local),
            "current",
            List.of(item("a", 1)),
            "prior",
            List.of(recent, second)));
    var source = photo();
    long mount = GalleryRemount.state.stableGeneration();
    try {
      var id =
          new PhotoContents.Identity(
              "hash", 76, "current", "current", "prior", Set.of("current", "prior"));
      PhotoContentIndex.publishVerified(mount, Map.of(source.snapshotCacheKey(), id));
      var shown = source.withTaken(1);
      assertEquals(List.of(recent, second), state.itemsFor(shown));
      PhotoContentIndex.invalidatePublication();
      assertEquals(List.of(local), state.itemsFor(shown));
    } finally {
      PhotoContentIndex.publishVerified(mount, Map.of());
    }
  }
}
