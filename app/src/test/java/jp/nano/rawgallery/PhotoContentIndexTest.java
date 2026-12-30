package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class PhotoContentIndexTest {
  @Test
  void newPublicationCannotReuseOldRecordsBeforeVerification() throws Exception {
    var id = new PhotoIdentity("folder", "tag");
    var photo = new PhotoRepository.Photo(null, "a.jpg", "DCIM/", 3, 32, 0, 0, 0, id);
    var verified = new PhotoContents.Identity("hash", 3, "original", "original", "folder");
    long mount = GalleryRemount.state.stableGeneration();
    try {
      PhotoContentIndex.publishVerified(mount, Map.of(photo.snapshotCacheKey(), verified));
      var displayed = photo.withTaken(1);
      assertEquals("original", displayed.selectionId());
      assertEquals("original", displayed.historyId());
      assertEquals("folder", displayed.archiveKey());
      assertTrue(PhotoContentIndex.invalidatePublication());
      assertFalse(displayed.recordsCurrent());
      assertThrows(java.io.IOException.class, displayed::selectionId);
      assertEquals("folder", displayed.historyId());
      var sameMetadata = photo.withTaken(1);
      assertEquals("folder", sameMetadata.selectionId());
      assertEquals("folder", sameMetadata.historyId());
      assertNull(sameMetadata.records);
      PhotoContentIndex.publishVerified(mount, Map.of(photo.snapshotCacheKey(), verified));
      assertFalse(sameMetadata.recordsCurrent());
      assertThrows(java.io.IOException.class, sameMetadata::selectionId);
      assertEquals("original", sameMetadata.withTaken(1).selectionId());
    } finally {
      PhotoContentIndex.publishVerified(mount, Map.of());
    }
  }

  @Test
  void renamedCopiesKeepOneBindingAndReplacementsCannotBorrowItsFlag() throws Exception {
    var known = new HashMap<String, PhotoContents.Identity>();
    var first = PhotoContentIndex.bind("sha-a", 3, known);
    assertSame(first, PhotoContentIndex.bind("sha-a", 3, known));
    assertEquals("sha-b", PhotoContentIndex.bind("sha-b", 3, known).selection());
    assertNull(PhotoContentIndex.bind("sha-a", 9, known));
    assertEquals(2, known.size());
  }

  @Test
  void earlyEditsAndHistorySurviveEitherCopyOrderAndReload() throws Exception {
    var id = new PhotoContents.Identity("sha", 7, "sha", "sha", "sha");
    String a = PhotoKeyDigest.sha256("a"), b = PhotoKeyDigest.sha256("b");
    for (var order : List.of(List.of("a", "b"), List.of("b", "a"))) {
      var flags = new HashMap<String, String>();
      flags.put("select-v1-" + b, "1");
      var keys = new LinkedHashSet<>(order);
      assertEquals("b", id.resolved(keys, RankingStore.Snapshot.loaded(this, flags)).selection());
      flags.put("select-v1-" + a, "0");
      flags.put("selection-order-" + a, "1");
      var cleared = id.resolved(keys, RankingStore.Snapshot.loaded(this, flags));
      assertEquals("a", cleared.selection());
      assertEquals(Set.of("a", "b", "sha"), cleared.aliases());
      flags.put("selection-order-" + b, "2");
      assertEquals("b", id.resolved(keys, RankingStore.Snapshot.loaded(this, flags)).selection());
    }
  }

  @Test
  void sameLengthReplacementAndHiddenRowsCannotReuseImportReceipt() {
    var r = new PhotoContentIndex.Revision("volume", "epoch", 12, 40, 3, 5);
    assertTrue(r.matches("volume", "epoch", 12, 40, 3, 5, 0, 0));
    assertFalse(r.matches("volume", "epoch", 12, 40, 3, 6, 0, 0));
    assertFalse(r.matches("volume", "epoch", 12, 40, 4, 5, 0, 0));
    assertFalse(r.matches("volume", "epoch2", 12, 40, 3, 5, 0, 0));
    assertFalse(r.matches("volume", "epoch", 12, 40, 3, 5, 0, 1));
    assertFalse(r.matches("volume", "epoch", 12, 40, 3, 5, 1, 0));
  }

  @Test
  void readsWholeFileEvenWhenSizesAndPrefixesAreEqual() throws Exception {
    byte[] data = new byte[200000];
    String sha =
        PhotoMove.hash(new java.io.ByteArrayInputStream(data), null, data.length, () -> false);
    data[150000] = 1;
    assertNotEquals(
        sha,
        PhotoMove.hash(new java.io.ByteArrayInputStream(data), null, data.length, () -> false));
    assertThrows(
        java.io.IOException.class,
        () ->
            PhotoMove.hash(
                new java.io.ByteArrayInputStream(data), null, data.length + 1, () -> false));
  }

  private static ShareHistoryUi.Item item(String app, long time) {
    return new ShareHistoryUi.Item(new ShareHistoryStore.Entry(app, app, time), null);
  }

  @Test
  void mergedHistoryKeepsLatestPerPackageAndBothSetsOfApps() {
    var old = item("A", 1);
    var keep = item("B", 2);
    var newer = item("A", 4);
    var recent = item("C", 3);
    assertEquals(
        List.of(newer, recent, keep),
        ShareHistoryUi.merge(List.of(keep, old), List.of(newer, recent)));
  }

  @Test
  void explicitZeroWinsAndKeylessPhotoUsesRegularSelection() throws Exception {
    var photo = new PhotoRepository.Photo(null, "a.jpg", "DCIM/", 3, 32, 0);
    assertEquals(photo.archiveKey(), photo.selectionId());
    assertEquals(photo.archiveKey(), photo.historyId());
    var key = PhotoKeyDigest.sha256(photo.archiveKey());
    var ranks =
        RankingStore.Snapshot.loaded(
            this, Map.of("select-v1-" + key, "0", "single-best-v1-" + key, "1"));
    assertTrue(ranks.hasFlag(photo.archiveKey()));
    assertFalse(ranks.selected(photo.selectionId()));
    assertFalse(ranks.hasFlag("other"));
  }
}
