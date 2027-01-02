package jp.nano.rawgallery;

import java.time.ZoneId;
import java.util.List;

/** A confirmation covers only this prefix of the original oldest-first inventory. */
final class E2TargetPlan {
  private E2TargetPlan() {}

  record Pin(
      String key, long taken, long bytes, String version, String sha, long row, long generation) {
    Pin {
      if (key.isEmpty()
          || taken <= 0
          || bytes <= 0
          || version.isBlank()
          || sha.length() != 64
          || row < 0
          || generation <= 0) throw new IllegalArgumentException();
    }
  }

  static long goal(long total, int percent) {
    if (total <= 0 || percent < 1 || percent > 99) throw new IllegalArgumentException();
    return total / 100 * percent + (total % 100 * percent + 99) / 100;
  }

  static long[] prefix(List<Pin> pins) {
    long[] bytes = new long[pins.size() + 1];
    for (int i = 0; i < pins.size(); i++) {
      Pin pin = pins.get(i);
      if (i > 0 && pin.taken() < pins.get(i - 1).taken()) throw new IllegalArgumentException();
      bytes[i + 1] = Math.addExact(bytes[i], pin.bytes());
    }
    return bytes;
  }

  static int limit(long[] prefix, long gap) {
    if (gap <= 0) return 0;
    int position = java.util.Arrays.binarySearch(prefix, gap);
    return position >= 0 ? position : Math.min(-position - 1, prefix.length - 1);
  }

  static int end(List<Pin> pins, int start, ZoneId zone) {
    var day = E2Space.day(pins.get(start).taken(), zone);
    int i = start + 1;
    while (i < pins.size()
        && i - start < E2Space.LIMIT
        && day.equals(E2Space.day(pins.get(i).taken(), zone))) i++;
    return i;
  }

  static long remaining(long elapsed, long released, long approved, long free, long goal) {
    if (elapsed <= 0 || released <= 0 || approved <= released || free >= goal) return -1;
    long left = Math.min(approved - released, goal - free);
    return Math.max(1, Math.round((double) elapsed * left / released));
  }
}
