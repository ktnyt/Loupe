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
  void renamedCopiesKeepOneBindingAndReplacementsCannotBorrowItsFlag() {
    var known = new HashMap<String, PhotoContents.Identity>();
    var used = new HashSet<String>();
    var first = PhotoContentIndex.bind("sha-a", 3, "old", known, used, true);
    assertEquals(first, PhotoContentIndex.bind("sha-a", 3, "new", known, used, false));
    assertEquals("old", first.selection());
    var replacement = PhotoContentIndex.bind("sha-b", 3, "old", known, used, true);
    assertEquals("sha-b", replacement.selection());
    assertNull(PhotoContentIndex.bind("sha-a", 9, "old", known, used, false));
    assertEquals(2, known.size());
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
