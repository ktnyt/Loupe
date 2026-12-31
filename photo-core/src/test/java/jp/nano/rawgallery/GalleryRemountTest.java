package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class GalleryRemountTest {
  private final RemountState state = new RemountState();
  private final Set<String> both = Set.of("a", "b");
  private final RemountState.Inventory full = inventory(both);
  private final RemountState.Inventory internal = inventory(Set.of());
  private final RemountState.Inventory one = inventory(Set.of("b"));

  private static RemountState.Inventory inventory(Set<String> mounted) {
    return new RemountState.Inventory(mounted, mounted, true);
  }

  @Test
  void briefReaderResetNeedsSameMountedAndListedCard() {
    state.change("a", RemountState.Change.EJECTING, 0);
    state.detached(1, 0, 100);
    assertTrue(state.waiting(full, 200));
    state.attached(900);
    assertTrue(state.waiting(internal, 4000));
    assertTrue(state.waiting(one, 11000));
    state.change("a", RemountState.Change.READABLE, 12500);
    assertFalse(
        state.shortReturn(new RemountState.Inventory(both, Set.of(), true), 12600, Set.of()));
    assertTrue(state.shortReturn(full, 13000, Set.of()));
    assertFalse(state.shortReturn(full, 13000, Set.of("tree")));
    state.attached(14000);
    assertFalse(state.shortReturn(full, 20100, Set.of()));
    state.published(state.generation());
    assertFalse(state.shortReturn(full, 20101, Set.of()));
  }

  @Test
  void removalOnlyWaitsThreeSecondsEvenWithRepeatedCallbacks() {
    state.change("a", RemountState.Change.EJECTING, 0);
    state.detached(1, 0, 100);
    state.detached(1, 0, 2000);
    assertTrue(state.waiting(internal, 3099));
    state.attached(3100);
    assertFalse(state.waiting(internal, 3100));
  }

  @Test
  void delayedUsbReturnCannotReplaceTheGalleryWithInternalPhotos() {
    state.begin(both, 0);
    state.change("a", RemountState.Change.EJECTING, 300);
    state.change("b", RemountState.Change.EJECTING, 400);
    assertTrue(state.waiting(internal, 15_000));
    assertFalse(state.valid(state.generation(), internal, internal, Set.of(), 15_000));
    state.change("a", RemountState.Change.READABLE, 17_000);
    state.change("b", RemountState.Change.READABLE, 17_001);
    assertTrue(state.valid(state.generation(), full, full, both, 17_002));
    assertEquals(both, state.recovering(17_002));
  }

  @Test
  void ordinaryEjectKeepsItsShortDeadline() {
    state.change("a", RemountState.Change.EJECTING, 0);
    assertTrue(state.waiting(internal, 11_999));
    assertFalse(state.waiting(internal, 12_000));
  }

  @Test
  void onlyListsReadAfterPublicationMatchTheCurrentMount() {
    long prior = state.stableGeneration();
    state.begin(both, 100);
    long inFlight = state.stableGeneration();
    assertEquals(-1, inFlight);
    state.published(prior);
    assertEquals(-1, state.stableGeneration());
    state.published(state.generation());
    assertNotEquals(prior, state.stableGeneration());
    assertNotEquals(inFlight, state.stableGeneration());
    state.detached(1, 0, 0);
    assertEquals(-1, state.stableGeneration());
  }

  @Test
  void bothCardsDisappearThenOnlyOneReturns() {
    state.begin(both, 100);
    assertTrue(state.waiting(full, 101));
    assertTrue(state.waiting(internal, 300));
    assertTrue(state.waiting(one, 700));
    assertTrue(state.waiting(new RemountState.Inventory(both, Set.of("b"), true), 800));
    long scan = state.generation();
    assertFalse(state.valid(scan, internal, internal, Set.of(), 900));
    assertFalse(state.valid(scan, one, full, Set.of("b"), 1_200));
    assertFalse(state.valid(scan, full, full, Set.of("a"), 1_500));
    assertTrue(state.valid(scan, full, full, both, 2_000));
    state.published(scan);
    assertFalse(state.pending());
  }

  @Test
  void freshMountWaitsForItsOwnMediaStoreListingAndCompleteQuery() {
    state.change("a", RemountState.Change.READABLE, 10);
    state.change("a", RemountState.Change.READABLE, 500);
    var lag = new RemountState.Inventory(both, Set.of("b"), true);
    assertTrue(state.waiting(lag, 600));
    assertFalse(state.valid(state.generation(), lag, lag, Set.of(), 601));
    assertFalse(state.valid(state.generation(), full, full, Set.of("b"), 602));
    assertTrue(state.valid(state.generation(), full, full, both, 603));
    assertFalse(state.waiting(lag, 12010));
  }

  @Test
  void callbacksInvalidateAnIdenticalLookingScanAndOldCompletion() {
    long scan = state.generation();
    state.change("a", RemountState.Change.EJECTING, 100);
    state.change("a", RemountState.Change.READABLE, 200);
    assertFalse(state.valid(scan, full, full, both, 201));
    state.published(scan);
    assertTrue(state.pending());
    assertTrue(state.valid(state.generation(), full, full, both, 202));
  }

  @Test
  void unrelatedUsbDetachCannotPublishHalfOfTheGallery() {
    state.begin(both, 0);
    assertTrue(state.waiting(one, 200));
    long scan = state.generation();
    state.detached(0, 1, 0);
    assertEquals(scan, state.generation());
    assertFalse(state.valid(scan, one, one, Set.of("b"), 300));
    state.detached(1, 1, 0);
    assertNotEquals(scan, state.generation());
    assertTrue(state.waiting(one, 400));
    state.detached(-1, 0, 0);
    assertTrue(state.waiting(one, 500));
    state.detached(1, -1, 0);
    assertTrue(state.waiting(one, 29_999));
    assertFalse(state.waiting(one, 30_000));
    assertTrue(state.valid(state.generation(), full, full, both, 30_001));
  }

  @Test
  void realRemovalAndDeadlineReleaseTheWait() {
    state.begin(both, 0);
    state.change("a", RemountState.Change.EJECTING, 100);
    state.change("a", RemountState.Change.EJECTING, 11_000);
    assertTrue(state.waiting(one, 29_999));
    assertTrue(state.valid(state.generation(), one, one, Set.of("b"), 30_000));
    state.begin(both, 31_000);
    state.detached(1, 0, 0);
    assertTrue(state.valid(state.generation(), internal, internal, Set.of(), 31_010));
  }

  @Test
  void inventoryChangesWithoutCallbacksAlsoInvalidateTheScan() {
    assertFalse(state.valid(state.generation(), one, full, Set.of("b"), 0));
    assertFalse(state.valid(state.generation(), full, internal, both, 0));
  }

  @Test
  void partialCountsAndIncompleteGrantsNeedAnotherScan() {
    var previous = Map.of("a", 100, "b", 20);
    var grants = Map.of("tree", "a");
    assertFalse(RemountState.recovered(both, previous, Map.of("b", 20), grants, Set.of("tree")));
    assertFalse(
        RemountState.recovered(both, previous, Map.of("a", 20, "b", 100), grants, Set.of("tree")));
    assertFalse(RemountState.recovered(both, previous, previous, grants, Set.of()));
    assertTrue(RemountState.recovered(both, previous, previous, grants, Set.of("tree")));
    assertTrue(RemountState.recovered(both, previous, previous, Map.of(), Set.of()));
  }

  @Test
  void normalizeFatKeysAndUseScanStartForRecoveryDeadline() {
    assertEquals("1234-abcd", VolumeUuid.key("1234ABCD"));
    state.begin(both, 0);
    state.change("a", RemountState.Change.EJECTING, 1);
    assertEquals(both, state.recovering(29_999));
    assertTrue(state.recovering(30_000).isEmpty());
    assertFalse(state.valid(state.generation(), full, full, Set.of("b"), 29_999));
  }
}
