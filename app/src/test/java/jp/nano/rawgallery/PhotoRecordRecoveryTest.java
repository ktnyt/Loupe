package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class PhotoRecordRecoveryTest {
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
