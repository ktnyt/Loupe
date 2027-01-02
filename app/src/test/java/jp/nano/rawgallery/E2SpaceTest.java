package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class E2SpaceTest {
  @Test
  void protectsUnknownCaptureRecentCaptureAndRecentImports() {
    long now = 500 * SyncPolicy.DAY;
    long old = now - 30 * SyncPolicy.DAY;
    assertTrue(E2Space.old(old, old, now, 30));
    assertFalse(E2Space.old(old, old + 1, now, 30));
    assertFalse(E2Space.old(old + 1, old, now, 30));
    assertFalse(E2Space.old(0, old, now, 30));
    assertFalse(E2Space.old(old, 0, now, 30));
    assertFalse(E2Space.old(now + 1, old, now, 30));
  }

  @Test
  void captureOnlyRequiresMediaDateAndSevenFullDaysEvenForRecentlyIndexedPhotos() {
    long now = 500 * SyncPolicy.DAY;
    var zone = ZoneId.of("Asia/Tokyo");
    long boundary = now - 7 * SyncPolicy.DAY;
    assertFalse(E2Space.old(boundary, now, now, 7));
    assertTrue(E2Space.oldCapture(boundary, 0, now, 7, zone));
    assertTrue(E2Space.oldCapture(boundary, boundary, now, 7, zone));
    assertFalse(E2Space.oldCapture(0, boundary, now, 7, zone));
    assertFalse(E2Space.oldCapture(boundary + 1, boundary, now, 7, zone));
    assertFalse(E2Space.oldCapture(boundary, boundary + 1, now, 7, zone));
    assertFalse(E2Space.oldCapture(now + 1, 0, now, 7, zone));
    assertFalse(E2Space.oldCapture(boundary, 0, now, 0, zone));
  }

  @Test
  void oldestDayDoesNotFillRemainderWithTheNextDay() throws Exception {
    var zone = ZoneId.of("Asia/Tokyo");
    long midnight = Instant.parse("2026-11-06T15:00:00Z").toEpochMilli();
    var sorted = new ArrayList<E2Space.Item>();
    for (int i = 101; i >= 0; i--)
      sorted.add(new E2Space.Item(null, null, "item" + i, midnight - i));
    var day = E2Space.oldestDay(sorted, zone, item -> false);
    assertEquals(101, day.size());
    assertEquals(LocalDate.of(2026, 11, 6), E2Space.day(day.get(0).date(), zone));
    assertEquals(100, E2Space.LIMIT);
    assertEquals(
        List.of(sorted.get(100)), E2Space.oldestDay(sorted.subList(100, 102), zone, item -> false));
    assertEquals(
        List.of(sorted.get(101)), E2Space.oldestDay(sorted.subList(101, 102), zone, item -> false));
    assertTrue(E2Space.oldestDay(List.of(), zone, item -> false).isEmpty());
  }

  @Test
  void calendarDayCanBeLongerThanTwentyFourHours() throws Exception {
    var zone = ZoneId.of("America/New_York");
    long start = LocalDate.of(2026, 11, 1).atStartOfDay(zone).toInstant().toEpochMilli();
    var first = new E2Space.Item(null, null, "a", start);
    var last = new E2Space.Item(null, null, "b", start + SyncPolicy.DAY);
    var next = new E2Space.Item(null, null, "c", start + SyncPolicy.DAY + 3600000);
    assertEquals(
        List.of(first, last), E2Space.oldestDay(List.of(first, last, next), zone, item -> false));
  }

  @Test
  void bothSourcesMustAgreeOnTheCalendarDayWhenKnown() {
    var zone = ZoneId.of("Asia/Tokyo");
    long midnight = Instant.parse("2026-11-06T15:00:00Z").toEpochMilli();
    long now = midnight + 10 * SyncPolicy.DAY;
    assertTrue(E2Space.oldCapture(midnight, midnight + 60000, now, 7, zone));
    assertFalse(E2Space.oldCapture(midnight - 1, midnight, now, 7, zone));
    assertFalse(E2Space.oldCapture(midnight, midnight - 1, now, 7, zone));
  }

  @Test
  void skipsProtectedDaysAndStopsBeforeTheFollowingDay() throws Exception {
    var zone = ZoneId.of("Asia/Tokyo");
    var first = new E2Space.Item(null, null, "restored", SyncPolicy.DAY);
    var second = new E2Space.Item(null, null, "available", 2 * SyncPolicy.DAY);
    var third = new E2Space.Item(null, null, "also restored", 2 * SyncPolicy.DAY + 1);
    var last = new E2Space.Item(null, null, "later", 3 * SyncPolicy.DAY);
    var items = List.of(first, second, third, last);
    assertEquals(
        List.of(second),
        E2Space.oldestDay(
            items,
            zone,
            item -> {
              assertNotSame(last, item);
              return item == first || item == third;
            }));
    assertTrue(E2Space.oldestDay(items, zone, item -> true).isEmpty());
  }

  @Test
  void anyMismatchAbortsTheEntireDayBatchBeforeConfirmation(@TempDir Path folder) throws Exception {
    var first = new E2Space.Item(null, null, "first", 1);
    var second = new E2Space.Item(null, null, "second", 2);
    var third = new E2Space.Item(null, null, "third", 3);
    var items = List.of(first, second, third);
    var card = new E2Cleanup.Card(null, null, null, null);
    var visited = new ArrayList<E2Space.Item>();
    E2SpaceDownloads.Prepare<E2Space.Item, E2Space.Item> bind =
        item -> {
          visited.add(item);
          return item == second ? null : item;
        };
    E2SpaceDownloads.Fetch<E2Space.Item> fetch =
        item ->
            Files.createFile(Files.createTempDirectory(folder, "e2-export-").resolve("original"))
                .toFile();
    assertThrows(
        E2Space.Problem.class,
        () -> E2Space.prepareBatch(items, true, () -> false, bind, fetch, (row, file, n) -> card));
    assertEquals(List.of(first, second), visited);
    assertThrows(
        IOException.class,
        () ->
            E2Space.prepareBatch(
                items,
                true,
                () -> false,
                item -> item,
                item -> {
                  if (item == second) throw new IOException("download failed");
                  return fetch.fetch(item);
                },
                (row, file, n) -> card));
    var caller = Thread.currentThread();
    var ordinals = new ArrayList<Integer>();
    assertEquals(
        List.of(card, card),
        E2Space.prepareBatch(
            items,
            false,
            () -> false,
            bind,
            item -> {
              assertSame(caller, Thread.currentThread());
              return fetch.fetch(item);
            },
            (row, file, n) -> {
              ordinals.add(n);
              return card;
            }));
    assertEquals(List.of(1, 3), ordinals);
    try (var paths = Files.list(folder)) {
      assertEquals(0, paths.count());
    }
  }
}
