package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class TagScoreDistributionTest {
  @Test
  void allTwentyBinsOwnTheirLowerEdgeAndOnlyTheLastIncludesOne() {
    assertEquals(20, TagScoreDistribution.BIN_COUNT);
    for (int bin = 0; bin < 20; bin++) {
      double edge = bin / 20d;
      assertBin(edge, bin);
      assertBin(Math.nextUp(edge), bin);
      if (bin > 0) assertBin(Math.nextDown(edge), bin - 1);
    }
    // Multiplying these immediate predecessors by 20 rounds onto the wrong edge.
    assertBin(Math.nextDown(.45), 8);
    assertBin(Math.nextDown(.90), 17);
    assertBin(Math.nextDown(1d), 19);
    assertBin(1d, 19);
  }

  @Test
  void thresholdIsExactAndInclusiveEvenWithinOneBin() {
    var scores =
        Map.of(
            "zero",
            0d,
            "below",
            Math.nextDown(.45),
            "equal",
            .45,
            "above",
            Math.nextUp(.45),
            "one",
            1d);
    var result = new TagScoreDistribution(scores.keySet(), scores);

    assertEquals(5, result.atOrAbove(0d));
    assertEquals(4, result.atOrAbove(Math.nextDown(.45)));
    assertEquals(3, result.atOrAbove(.45));
    assertEquals(2, result.atOrAbove(Math.nextUp(.45)));
    assertEquals(1, result.atOrAbove(1d));
  }

  @Test
  void onlyUniqueCurrentPhotosContributeAndUnknownIsSeparateFromZero() {
    var inventory = new ArrayList<>(List.of("manual-yes", "manual-no", "zero", "unknown", "zero"));
    var scores =
        new HashMap<>(
            Map.of("manual-yes", .025, "manual-no", .975, "zero", 0d, "removed-from-library", .95));
    var result = new TagScoreDistribution(inventory, scores);
    Collections.reverse(inventory);
    var reversed = new TagScoreDistribution(inventory, scores);
    inventory.clear();
    scores.clear();

    assertEquals(4, result.total);
    assertEquals(3, result.scored);
    assertEquals(1, result.unscored);
    assertEquals(2, result.count(0));
    assertEquals(1, result.count(19));
    assertEquals(2, result.maximum());
    assertEquals(1, result.atOrAbove(.6));
    for (int bin = 0; bin < 20; bin++) assertEquals(result.count(bin), reversed.count(bin));
  }

  @Test
  void knownEmptyAndPhotosWithoutScoresRemainDistinct() {
    var empty = new TagScoreDistribution(List.of(), Map.of());
    assertEquals(0, empty.total);
    assertEquals(0, empty.maximum());
    var unavailable = new TagScoreDistribution(List.of("a", "b"), Map.of());
    assertEquals(2, unavailable.total);
    assertEquals(2, unavailable.unscored);
    assertEquals(0, unavailable.count(0));
    assertEquals(0, unavailable.atOrAbove(0d));
  }

  @Test
  void invalidPresentScoresAndInvalidThresholdsAreRejected() {
    var valid = new TagScoreDistribution(List.of("photo"), Map.of("photo", .5));
    for (double invalid :
        new double[] {Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, -.01, 1.01}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new TagScoreDistribution(List.of("photo"), Map.of("photo", invalid)));
      assertThrows(IllegalArgumentException.class, () -> valid.atOrAbove(invalid));
    }
  }

  private static void assertBin(double score, int expected) {
    var result = new TagScoreDistribution(List.of("photo"), Map.of("photo", score));
    for (int bin = 0; bin < 20; bin++) {
      assertEquals(bin == expected ? 1 : 0, result.count(bin), score + " in bin " + bin);
    }
  }
}
