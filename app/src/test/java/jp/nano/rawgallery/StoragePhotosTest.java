package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InterruptedIOException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StoragePhotosTest {
  private static final ZoneId TOKYO = ZoneId.of("Asia/Tokyo");

  private static PhotoRepository.Photo photo(String name, long bytes, long time) {
    return new PhotoRepository.Photo(null, name, "DCIM/", bytes, 0, time);
  }

  @Test
  void summarizesLocalStillsAndCountsBackedUpBytesOnlyForUnselectedPhotos() throws Exception {
    var chosen = photo("a.jpg", 7, Instant.parse("2025-12-31T15:00:00Z").toEpochMilli());
    var saved = photo("b.orf", 11, chosen.taken - 1);
    var unsaved = photo("c.ori", 13, chosen.taken + 1);
    var other = photo("d.jpg", 17, 0);
    var ranks =
        RankingStore.Snapshot.loaded(
            this, Map.of("select-v1-" + PhotoKeyDigest.sha256(chosen.archiveKey()), "1"));
    var totals =
        new StoragePhotos.Totals(
            TOKYO,
            ranks,
            p -> {
              assertNotSame(other, p);
              return p == saved || p == chosen
                  ? StorageBackup.Result.MATCH
                  : StorageBackup.Result.NO_MATCH;
            });
    totals.add(1, chosen, true);
    totals.add(2, unsaved, true);
    totals.add(1, saved, true);
    totals.add(1, other, false);
    totals.add(2, photo("clip.mp4", 101, chosen.taken), true);
    assertThrows(InterruptedIOException.class, () -> totals.summary(() -> true));
    var result = totals.summary();
    assertEquals(new StoragePhotos.Amount(3, 31, 0), result.all());
    assertEquals(new StoragePhotos.Amount(1, 7, 0), result.selected());
    assertEquals(new StoragePhotos.Amount(2, 24, 0), result.unselected());
    assertEquals(
        List.of(
            new StoragePhotos.Group("2026年1月", new StoragePhotos.Amount(2, 20, 0)),
            new StoragePhotos.Group("2025年12月", new StoragePhotos.Amount(1, 11, 0))),
        result.months());
    assertEquals(
        new StoragePhotos.Receipts(
            new StoragePhotos.Amount(2, 18, 0), new StoragePhotos.Amount(1, 11, 0), 1, 0),
        result.receipts());
  }

  @Test
  void separatesUnknownFromEmptyAndKeepsPartialBytes() throws Exception {
    var totals =
        new StoragePhotos.Totals(TOKYO, RankingStore.Snapshot.loaded(this, Map.of()), null);
    assertEquals(new StoragePhotos.Amount(0, 0, 0), totals.summary().all());
    long date = Instant.parse("2026-02-01T10:00:00Z").toEpochMilli();
    totals.add(0, photo("a.dng", 0, 0), true);
    totals.add(1, photo("b.jpeg", 19, date), true);
    totals.add(2, photo("c.jpeg", -1, date), true);
    var result = totals.summary();
    assertEquals(new StoragePhotos.Amount(3, 19, 2), result.all());
    assertEquals(result.all(), result.unselected());
    assertNull(result.receipts());
    assertEquals(
        List.of(
            new StoragePhotos.Group("2026年2月", new StoragePhotos.Amount(2, 19, 1)),
            new StoragePhotos.Group("日付不明", new StoragePhotos.Amount(1, 0, 1))),
        result.months());
  }

  @Test
  void unknownSelectedSizeDoesNotPoisonOtherTotals() throws Exception {
    var chosen = photo("selected.orf", 0, 0);
    var ranks =
        RankingStore.Snapshot.loaded(
            this, Map.of("select-v1-" + PhotoKeyDigest.sha256(chosen.archiveKey()), "1"));
    var totals =
        new StoragePhotos.Totals(
            TOKYO,
            ranks,
            p -> p.size <= 0 ? StorageBackup.Result.UNKNOWN : StorageBackup.Result.MATCH);
    totals.add(0, chosen, true);
    totals.add(0, photo("normal.orf", 25, 0), true);
    var result = totals.summary();
    assertEquals(new StoragePhotos.Amount(1, 0, 1), result.selected());
    assertEquals(new StoragePhotos.Amount(1, 25, 0), result.unselected());
    assertEquals(1, result.receipts().insufficient());
    assertEquals(25, result.receipts().unselected().bytes());
  }

  @Test
  void attributesManagedDocumentsToTheirPhysicalVolume() {
    assertEquals(
        "external_primary", StoragePhotos.documentVolume("primary:Pictures/CameraSync/a.orf"));
    assertEquals("abcd-1234", StoragePhotos.documentVolume("ABCD-1234:Pictures/CameraSync/b.ori"));
    assertNull(StoragePhotos.documentVolume("cloud:Pictures/c.jpg"));
    assertNull(StoragePhotos.documentVolume("a.jpg"));
  }

  @Test
  void distinguishesOtherVolumesAndMissingRecordsAndRespectsOverrides() throws Exception {
    var other = photo("other.jpg", 10, 0);
    var local = photo("local.jpg", 20, 0);
    String key = PhotoKeyDigest.sha256(local.archiveKey());
    var ranks =
        RankingStore.Snapshot.loaded(
            this,
            Map.of(
                "select-v1-" + key,
                "0",
                "single-best-v1-" + key,
                "1",
                "single-best-v1-" + PhotoKeyDigest.sha256(other.archiveKey()),
                "1",
                "select-v1-" + PhotoKeyDigest.sha256("old"),
                "1"));
    var totals = new StoragePhotos.Totals(TOKYO, ranks, null);
    totals.add(0, other, false);
    totals.add(1, local, true);
    var result = totals.summary();
    assertEquals(1, result.elsewhere());
    assertEquals(1, result.unmatched());
    assertEquals(0, result.selected().count());
  }

  @Test
  void damagedSelectionDoesNotHideTotalsOrInventUnselectedPhotos() throws Exception {
    var local = photo("local.jpg", 20, 0);
    var ranks =
        RankingStore.Snapshot.loaded(
            this, Map.of("select-v1-" + PhotoKeyDigest.sha256(local.archiveKey()), "broken"));
    var totals = new StoragePhotos.Totals(TOKYO, ranks, p -> StorageBackup.Result.MATCH);
    totals.add(1, local, true);
    var result = totals.summary();
    assertEquals(20, result.all().bytes());
    assertNull(result.selected());
    assertNull(result.unselected());
    assertNull(result.receipts().unselected());
    assertEquals(1, result.receipts().matched().count());
    assertEquals(-1, result.unmatched());
  }

  @Test
  void stopsBeforeOpeningAnyStore() {
    assertThrows(
        InterruptedIOException.class,
        () -> StoragePhotos.read(null, "external_primary", () -> true));
  }
}
