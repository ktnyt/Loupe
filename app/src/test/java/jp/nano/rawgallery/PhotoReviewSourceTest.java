package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.*;
import org.junit.jupiter.api.Test;

class PhotoReviewSourceTest {
  private static PhotoRepository.Photo photo(String name, long bytes) {
    return new PhotoRepository.Photo(null, name, "DCIM/", bytes, 32, 0);
  }

  @Test
  void ignoresVideosEmptyRowsSelectionsAndHandoffs() throws Exception {
    var selected = photo("pick.orf", 17);
    var shared = photo("posted.jpg", 18);
    var other = photo("new.ori", 19);
    var ranks =
        RankingStore.Snapshot.loaded(
            this, Map.of("select-v1-" + PhotoKeyDigest.sha256(selected.archiveKey()), "1"));
    var sizes = new HashSet<Long>();
    assertEquals(
        List.of(other),
        PhotoReviewSource.unprotected(
            List.of(selected, shared, other, photo("video.mp4", 20), photo("empty.jpg", 0)),
            ranks,
            Set.of(shared.archiveKey()),
            sizes));
    assertEquals(Set.of(17L, 18L), sizes);
  }

  @Test
  void protectsHistoryAliasesAndUnresolvedCopiesDuringReindex() throws Exception {
    var ranks = RankingStore.Snapshot.loaded(this, Map.of());
    var record = new PhotoContents.Identity("digest", 44, "selection", "history", "old");
    var catalog = Map.of("digest", record);
    var aliases = Map.of("alias", "digest");
    assertEquals(
        Set.of(44L), PhotoReviewSource.protectedSizes(catalog, aliases, ranks, Set.of("alias")));
    var photo = photo("candidate.jpg", 44);
    long mount = GalleryRemount.state.stableGeneration();
    try {
      PhotoContentIndex.publishVerified(
          mount, Map.of(photo.snapshotCacheKey(), record.resolved(Set.of("alias"), ranks)));
      var copy = photo.withTaken(1);
      var sizes = new HashSet<Long>();
      assertTrue(
          PhotoReviewSource.unprotected(List.of(copy), ranks, Set.of("alias"), sizes).isEmpty());
      assertEquals(Set.of(44L), sizes);
      PhotoContentIndex.invalidatePublication();
      assertThrows(
          IOException.class,
          () -> PhotoReviewSource.unprotected(List.of(copy), ranks, Set.of(), sizes));
    } finally {
      PhotoContentIndex.publishVerified(mount, Map.of());
    }
  }

  @Test
  void corruptSelectionAndBrokenAliasCannotBeReadAsEmptyHistory() throws Exception {
    var photo = photo("a.jpg", 44);
    var ranks =
        RankingStore.Snapshot.loaded(
            this, Map.of("select-v1-" + PhotoKeyDigest.sha256(photo.archiveKey()), "broken"));
    assertThrows(
        IOException.class,
        () -> PhotoReviewSource.unprotected(List.of(photo), ranks, Set.of(), new HashSet<>()));
    assertThrows(
        IOException.class,
        () ->
            PhotoReviewSource.protectedSizes(Map.of(), Map.of("key", "missing"), ranks, Set.of()));
  }

  @Test
  void cancelledBeforeAnyStoreIsOpened() {
    assertThrows(
        InterruptedIOException.class, () -> new PhotoReviewSource(null).eligible(() -> true));
    assertThrows(
        InterruptedIOException.class,
        () -> new PhotoReviewSource(null).eligibleForSpace(() -> true));
  }
}
