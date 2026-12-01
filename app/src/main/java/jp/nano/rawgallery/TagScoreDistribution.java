package jp.nano.rawgallery;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;

/** Immutable raw-score counts for the current photo inventory. Build on a worker. */
final class TagScoreDistribution {
  static final int BIN_COUNT = 20;
  private static final double[] BIN_BOUNDARIES = new double[BIN_COUNT - 1];

  static {
    for (int i = 0; i < BIN_BOUNDARIES.length; i++) {
      BIN_BOUNDARIES[i] = (i + 1) / (double) BIN_COUNT;
    }
  }

  final int total, scored, unscored;
  private final int[] bins = new int[BIN_COUNT];
  private final double[] sorted;

  TagScoreDistribution(Collection<String> inventory, Map<String, Double> scores) {
    HashSet<String> unique = new HashSet<>(inventory);
    if (unique.contains(null) || unique.contains(""))
      throw new IllegalArgumentException("Invalid photo reference");
    total = unique.size();
    double[] values = new double[total];
    int found = 0;
    for (String source : unique) {
      Double score = scores.get(source);
      if (score == null) continue;
      TagConfidence.requireScore(score);
      values[found++] = score;
      int boundary = Arrays.binarySearch(BIN_BOUNDARIES, score);
      bins[boundary >= 0 ? boundary + 1 : -boundary - 1]++;
    }
    scored = found;
    unscored = total - scored;
    sorted = Arrays.copyOf(values, scored);
    Arrays.sort(sorted);
  }

  int count(int bin) {
    return bins[bin];
  }

  int maximum() {
    int max = 0;
    for (int count : bins) max = Math.max(max, count);
    return max;
  }

  /** Exact inclusive threshold, independent of the histogram's coarser bins. */
  int atOrAbove(double threshold) {
    TagConfidence.requireScore(threshold);
    int left = 0, right = sorted.length;
    while (left < right) {
      int middle = (left + right) >>> 1;
      if (sorted[middle] < threshold) left = middle + 1;
      else right = middle;
    }
    return sorted.length - left;
  }
}
