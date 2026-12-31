package jp.nano.rawgallery;

import android.content.SharedPreferences;

/** A pass always publishes against its immutable starting point, even on repeated status saves. */
record PreparationPeriod(long start, long activeMs, int placeholders, int previews, int analyses) {
  static PreparationPeriod begin(
      SharedPreferences prefs,
      long now,
      int total,
      int analysisTotal,
      int placeholderReady,
      int ready,
      int analysisReady) {
    long last = prefs.getLong("preparationStateAt", 0);
    var previous =
        new PreparationPeriod(
            prefs.getLong("periodStart", 0),
            prefs.getLong("periodActiveMs", 0),
            prefs.getInt("periodPlaceholders", -1),
            prefs.getInt("periodPreviews", -1),
            prefs.getInt("periodAnalyses", -1));
    // Inventory changes are not work performed by this job. Require continuity at every stage.
    if (prefs.getBoolean("preparationCountsKnown", false)
        && prefs.getInt("total", -1) == total
        && prefs.getInt("analysisTotal", -1) == analysisTotal
        && prefs.getInt("placeholderReady", -1) == placeholderReady
        && prefs.getInt("ready", -1) == ready
        && prefs.getInt("analysisReady", -1) == analysisReady
        && previous.continuesAt(last, now, placeholderReady, ready, analysisReady)) {
      return previous;
    }
    return new PreparationPeriod(now, 0, placeholderReady, ready, analysisReady);
  }

  boolean continuesAt(long last, long now, int placeholderReady, int ready, int analysisReady) {
    return start > 0
        && start <= last
        && last <= now
        && activeMs >= 0
        && activeMs <= last - start
        && placeholders >= 0
        && placeholders <= placeholderReady
        && previews >= 0
        && previews <= ready
        && analyses >= 0
        && analyses <= analysisReady;
  }

  void write(SharedPreferences.Editor edit, long passMs) {
    edit.putLong("periodStart", start)
        .putLong("periodActiveMs", activeMs + passMs)
        .putInt("periodPlaceholders", placeholders)
        .putInt("periodPreviews", previews)
        .putInt("periodAnalyses", analyses);
  }
}
