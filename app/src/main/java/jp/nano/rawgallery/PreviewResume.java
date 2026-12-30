package jp.nano.rawgallery;

import android.os.BatteryManager;

final class PreviewResume {
  private PreviewResume() {}

  static boolean canPrepare(boolean charging, boolean storageLow) {
    return charging && !storageLow;
  }

  static boolean stillPending(int observedStarts, int currentStarts, int running) {
    return observedStarts == currentStarts && running == 0;
  }

  static boolean powered(int plugged, int status) {
    return plugged != 0
        && (status == BatteryManager.BATTERY_STATUS_CHARGING
            || status == BatteryManager.BATTERY_STATUS_FULL);
  }

  // The cursor is a starting hint only. A changed index still gets a complete pass.
  static int position(int start, int visited, int size) {
    return (int) (((long) Math.max(0, start) + visited) % size);
  }
}
