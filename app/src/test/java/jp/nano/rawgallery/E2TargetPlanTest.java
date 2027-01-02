package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import jp.nano.rawgallery.E2TargetPlan.Pin;
import org.junit.jupiter.api.Test;

final class E2TargetPlanTest {
  private static final ZoneId JST = ZoneId.of("Asia/Tokyo");
  private static final long MIDNIGHT = Instant.parse("2026-12-09T15:00:00Z").toEpochMilli();

  private static Pin pin(int id, long date, long bytes) {
    return new Pin("key" + id, date, bytes, "v1", "0".repeat(64), id, 1);
  }

  private static E2Target.Proposal plan(List<Pin> pins) {
    return new E2Target.Proposal("secondary", "epoch", "bucket", JST, 7, 1000, 250, pins);
  }

  @Test
  void selectsTheShortestApprovedPrefixForEachGoalAndNeverAddsNewPhotos() {
    var pins = new ArrayList<>(List.of(pin(1, 10, 20), pin(2, 20, 80), pin(3, 30, 90)));
    var p = plan(pins);
    pins.clear();
    pins.add(pin(4, 15, 270));
    assertEquals(0, p.preview(25).count());
    assertEquals(0, p.preview(1).bytes());
    assertEquals(1, p.preview(26).count());
    assertEquals(2, p.preview(35).count());
    assertEquals(100, p.preview(35).bytes());
    assertEquals(20, p.preview(35).last());
    assertEquals(3, p.preview(36).count());
    assertEquals(190, p.preview(99).bytes());
    assertEquals(990, p.preview(99).target());
    assertEquals(10, p.preview(99).first());
    assertEquals(30, p.preview(99).last());
    assertEquals(0, plan(List.of()).preview(50).count());
  }

  @Test
  void goalsRoundUpAndCannotOverflow() {
    assertEquals(501, E2TargetPlan.goal(1001, 50));
    assertEquals(1, E2TargetPlan.goal(1, 1));
    for (int i = 1; i <= 99; i++) {
      var expected =
          java.math.BigInteger.valueOf(Long.MAX_VALUE)
              .multiply(java.math.BigInteger.valueOf(i))
              .add(java.math.BigInteger.valueOf(99))
              .divide(java.math.BigInteger.valueOf(100));
      assertEquals(expected.longValueExact(), E2TargetPlan.goal(Long.MAX_VALUE, i));
    }
    assertThrows(IllegalArgumentException.class, () -> E2TargetPlan.goal(800, 0));
    assertThrows(IllegalArgumentException.class, () -> E2TargetPlan.goal(800, 100));
    assertThrows(IllegalArgumentException.class, () -> E2TargetPlan.goal(0, 50));
    assertThrows(
        ArithmeticException.class, () -> plan(List.of(pin(1, 10, Long.MAX_VALUE), pin(2, 11, 1))));
    assertThrows(IllegalArgumentException.class, () -> plan(List.of(pin(2, 20, 1), pin(1, 10, 1))));
  }

  @Test
  void eachGroupHasAtMostAHundredWithOneLocalCaptureDay() {
    var pins = new ArrayList<Pin>();
    for (int i = 0; i < 101; i++) pins.add(pin(i, MIDNIGHT - 1, 10));
    pins.add(pin(101, MIDNIGHT, 10));
    assertEquals(100, E2TargetPlan.end(pins, 0, JST));
    assertEquals(101, E2TargetPlan.end(pins, 100, JST));
    assertEquals(102, E2TargetPlan.end(pins, 101, JST));
    assertEquals(102, E2TargetPlan.end(pins, 100, ZoneId.of("UTC")));
  }

  @Test
  void estimatesUseActiveTimeAndStopAtTheFirstLimit() {
    assertEquals(-1, E2TargetPlan.remaining(30000, 0, 1000, 250, 500));
    assertEquals(60000, E2TargetPlan.remaining(30000, 100, 1000, 300, 500));
    assertEquals(30000, E2TargetPlan.remaining(30000, 100, 200, 300, 500));
    assertEquals(-1, E2TargetPlan.remaining(30000, 100, 200, 500, 500));
    assertEquals(-1, E2TargetPlan.remaining(30000, 200, 200, 300, 500));
  }
}
