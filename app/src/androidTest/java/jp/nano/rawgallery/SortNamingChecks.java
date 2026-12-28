package jp.nano.rawgallery;

import android.app.Instrumentation;

/** Keep the instrumentation entry point for devices that invoke the existing mode by name. */
final class SortNamingChecks {
  static String run(Instrumentation t) throws Exception {
    return run(t, 0, 1f);
  }

  static String run(Instrumentation t, int width, float font) throws Exception {
    return BurstPreviewChecks.runGrid(t, width, font, "back");
  }
}
