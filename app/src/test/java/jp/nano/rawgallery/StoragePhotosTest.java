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
              return p == saved || p == chosen;
            });
    totals.add(1, chosen, true);
    totals.add(2, unsaved, true);
    totals.add(1, saved, true);
    totals.add(1, other, false);
    totals.add(2, photo("clip.mp4", 101, chosen.taken), true);
    assertThrows(InterruptedIOException.class, () -> totals.summary(() -> true));
    assertEquals(
        new StoragePhotos.Summary(
            3,
            31,
            1,
            7,
            List.of(
                new StoragePhotos.Group("2026年1月", 2, 20),
                new StoragePhotos.Group("2025年12月", 1, 11)),
            11),
        totals.summary());
  }

  @Test
  void distinguishesEmptyFromUnknownSizesAndKeepsDatesWithoutTimesLast() throws Exception {
    var totals =
        new StoragePhotos.Totals(TOKYO, RankingStore.Snapshot.loaded(this, Map.of()), null);
    assertEquals(new StoragePhotos.Summary(0, 0, 0, 0, List.of()), totals.summary());
    totals.add(0, photo("a.dng", 0, 0), true);
    totals.add(1, photo("b.jpeg", 19, Instant.parse("2026-02-01T10:00:00Z").toEpochMilli()), true);
    assertEquals(
        new StoragePhotos.Summary(
            2,
            -1,
            0,
            0,
            List.of(
                new StoragePhotos.Group("2026年2月", 1, 19), new StoragePhotos.Group("日付不明", 1, -1))),
        totals.summary());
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
  void stopsBeforeOpeningAnyStore() {
    assertThrows(
        InterruptedIOException.class,
        () -> StoragePhotos.read(null, "external_primary", () -> true));
  }
}
