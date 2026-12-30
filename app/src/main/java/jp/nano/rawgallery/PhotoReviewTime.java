package jp.nano.rawgallery;

/** One measured stage. Preparation and interruptions are excluded from the measured rate. */
final class PhotoReviewTime {
  private long first, last;
  private int initial, visited, total;

  void update(long now, int count, int target) {
    if (total == 0) {
      first = now;
      initial = count;
    }
    if (count != visited) last = now;
    visited = count;
    total = target;
  }

  String remaining(long now) {
    long idle = (now - last) / 1000;
    if (idle >= 10) return idle + "秒間、確認枚数に変化がないため残り時間は未定です。";
    long elapsed = last - first;
    if (elapsed < 2000 || visited <= initial) return "残り時間を見積もるため、確認速度を計測中です。";
    return "残り約" + duration(total - visited, elapsed, visited - initial);
  }

  static String duration(int left, long elapsed, int processed) {
    long seconds = Math.max(1, (long) Math.ceil((double) left * elapsed / processed / 1000));
    return (seconds < 60 ? seconds + "秒" : ((seconds + 59) / 60) + "分");
  }
}
