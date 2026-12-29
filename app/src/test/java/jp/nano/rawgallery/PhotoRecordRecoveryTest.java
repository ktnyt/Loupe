package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class PhotoRecordRecoveryTest {
  @Test
  void newPublicationCannotReuseOldRecordsBeforeVerification() throws Exception {
    var id = new PhotoIdentity("folder", "tag");
    var photo = new PhotoRepository.Photo(null, "a.jpg", "DCIM/", 3, 32, 0, 0, 0, id);
    var verified =
        new PhotoRecordRecovery.Verified(
            photo.snapshotCacheKey(),
            new PhotoRecordRecovery.Link("original", true, false),
            "digest",
            null);
    long mount = GalleryRemount.state.stableGeneration();
    try {
      PhotoRecordRecovery.publishVerified(mount, Map.of("folder", verified));
      var displayed = photo.withTaken(1);
      assertEquals("original", displayed.selectionId());
      assertEquals("original", displayed.historyId());
      assertEquals("folder", displayed.archiveKey());
      assertTrue(PhotoRecordRecovery.invalidatePublication());
      assertFalse(displayed.recordsCurrent());
      assertThrows(java.io.IOException.class, displayed::selectionId);
      assertEquals("folder", displayed.historyId());
      var sameMetadata = photo.withTaken(1);
      assertEquals("folder", sameMetadata.selectionId());
      assertEquals("folder", sameMetadata.historyId());
      assertNull(sameMetadata.records);
      PhotoRecordRecovery.publishVerified(mount, Map.of("folder", verified));
      assertFalse(sameMetadata.recordsCurrent());
      assertThrows(java.io.IOException.class, sameMetadata::selectionId);
      assertEquals("original", sameMetadata.withTaken(1).selectionId());
    } finally {
      PhotoRecordRecovery.publishVerified(mount, Map.of());
    }
  }

  @Test
  void bothDirectionsKeepExplicitClearsAndReselection() throws Exception {
    var original = "original";
    var detached = "folder";
    var oldFlag = "select-v1-" + PhotoKeyDigest.sha256(original);
    var newFlag = "select-v1-" + PhotoKeyDigest.sha256(detached);
    var ranks = RankingStore.Snapshot.loaded(this, Map.of(oldFlag, "1"));
    for (String value : List.of("0", "1")) {
      ranks = ranks.changed(Map.of(oldFlag, value));
      assertEquals(
          original, PhotoRecordRecovery.link(detached, original, false, ranks).selection(detached));
      ranks = ranks.changed(Map.of(newFlag, value));
      var reverse = PhotoRecordRecovery.link(original, detached, true, ranks);
      assertEquals(detached, reverse.selection(original));
      assertEquals(original, reverse.history(original));
      assertEquals(
          detached, PhotoRecordRecovery.link(detached, original, false, ranks).selection(detached));
      assertEquals(value.equals("1"), ranks.selected(reverse.selection(original)));
      ranks = RankingStore.Snapshot.loaded(this, Map.of(oldFlag, value));
    }
    var links = Map.of(original, detached);
    assertTrue(PhotoRecordRecovery.notifyChange(4, 5, links, links));
    assertFalse(PhotoRecordRecovery.notifyChange(5, 5, links, links));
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
