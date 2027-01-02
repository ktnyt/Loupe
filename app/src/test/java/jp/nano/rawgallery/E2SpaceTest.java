package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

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
    long boundary = now - 7 * SyncPolicy.DAY;
    assertFalse(E2Space.old(boundary, now, now, 7));
    assertTrue(E2Space.oldCapture(boundary, 0, now, 7));
    assertTrue(E2Space.oldCapture(boundary, boundary, now, 7));
    assertFalse(E2Space.oldCapture(0, boundary, now, 7));
    assertFalse(E2Space.oldCapture(boundary + 1, boundary, now, 7));
    assertFalse(E2Space.oldCapture(boundary, boundary + 1, now, 7));
    assertFalse(E2Space.oldCapture(now + 1, 0, now, 7));
    assertFalse(E2Space.oldCapture(boundary, 0, now, 0));
  }

  @Test
  void oldestDayDoesNotFillRemainderWithTheNextDay() {
    var zone = ZoneId.of("Asia/Tokyo");
    long midnight = Instant.parse("2026-11-06T15:00:00Z").toEpochMilli();
    var sorted = new ArrayList<E2Space.Item>();
    for (int i = 101; i >= 0; i--)
      sorted.add(new E2Space.Item(null, null, "item" + i, midnight - i));
    var day = E2Space.oldestDay(sorted, zone);
    assertEquals(101, day.size());
    assertEquals(LocalDate.of(2026, 11, 6), E2Space.day(day.get(0).date(), zone));
    assertEquals(100, E2Space.LIMIT);
    assertEquals(List.of(sorted.get(100)), E2Space.oldestDay(sorted.subList(100, 102), zone));
    assertEquals(List.of(sorted.get(101)), E2Space.oldestDay(sorted.subList(101, 102), zone));
    assertTrue(E2Space.oldestDay(List.of(), zone).isEmpty());
  }

  @Test
  void calendarDayCanBeLongerThanTwentyFourHours() {
    var zone = ZoneId.of("America/New_York");
    long start = LocalDate.of(2026, 11, 1).atStartOfDay(zone).toInstant().toEpochMilli();
    var first = new E2Space.Item(null, null, "a", start);
    var last = new E2Space.Item(null, null, "b", start + SyncPolicy.DAY);
    var next = new E2Space.Item(null, null, "c", start + SyncPolicy.DAY + 3600000);
    assertEquals(List.of(first, last), E2Space.oldestDay(List.of(first, last, next), zone));
  }
}
