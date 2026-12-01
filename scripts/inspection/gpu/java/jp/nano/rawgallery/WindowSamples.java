package jp.nano.rawgallery;

import android.os.*;
import android.view.*;
import java.util.Arrays;
import java.util.concurrent.*;
import org.json.JSONObject;

/** Copies counters from the reusable framework callback before it returns. */
final class WindowSamples implements Window.OnFrameMetricsAvailableListener {
  private final long[][] values = new long[3][2048];
  private final int[] sizes = new int[3];
  private static final int[] METRICS = {
    FrameMetrics.TOTAL_DURATION, FrameMetrics.DRAW_DURATION, FrameMetrics.GPU_DURATION
  };
  private final CountDownLatch fence = new CountDownLatch(1), warm = new CountDownLatch(1);
  private final HandlerThread thread = new HandlerThread("gpu-frame-metrics");
  private long previous = -1;
  private int delivered, reportsLost, overflow, missingVsync;
  private volatile long start = Long.MAX_VALUE, end = Long.MAX_VALUE;
  private long bytesBefore, gcBefore, bytesDelta = -1, gcDelta = -1;
  private float refreshStart, refreshEnd;
  private int modeStart, modeEnd;
  private final Window window;

  WindowSamples(Window window) {
    this.window = window;
  }

  void listen() {
    thread.start();
    window.addOnFrameMetricsAvailableListener(this, new Handler(thread.getLooper()));
    window.getDecorView().postInvalidateOnAnimation(); // Untimed readiness frame.
  }

  void awaitWarm() throws Exception {
    if (!warm.await(5, TimeUnit.SECONDS)) throw new IllegalStateException();
  }

  void begin() {
    refreshStart = window.getDecorView().getDisplay().getRefreshRate();
    modeStart = window.getDecorView().getDisplay().getMode().getModeId();
    bytesBefore = stat("art.gc.bytes-allocated");
    gcBefore = stat("art.gc.gc-count");
    start = System.nanoTime();
  }

  void end() {
    end = System.nanoTime();
    bytesDelta = delta(bytesBefore, stat("art.gc.bytes-allocated"));
    gcDelta = delta(gcBefore, stat("art.gc.gc-count"));
    refreshEnd = window.getDecorView().getDisplay().getRefreshRate();
    modeEnd = window.getDecorView().getDisplay().getMode().getModeId();
    // end() runs inside an animation callback. Invalidate on the *next* vsync so
    // that an otherwise idle scene still delivers a strictly post-interval fence.
    View decor = window.getDecorView();
    decor.postOnAnimation(decor::invalidate);
  }

  private static long stat(String key) {
    String value = Debug.getRuntimeStat(key);
    try {
      return value == null ? -1 : Long.parseLong(value);
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  private static long delta(long first, long last) {
    return first >= 0 && last >= first ? last - first : -1;
  }

  @Override
  public void onFrameMetricsAvailable(Window w, FrameMetrics frame, int lost) {
    long vsync = frame.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP);
    if (vsync <= 0) {
      if (start != Long.MAX_VALUE && fence.getCount() != 0) missingVsync++;
      return;
    }
    warm.countDown();
    if (vsync >= start && previous < end) reportsLost += lost;
    previous = vsync;
    if (vsync >= end) {
      fence.countDown();
      return;
    }
    if (vsync < start) return;
    delivered++;
    for (int k = 0; k < METRICS.length; k++) {
      long duration = (k == 2 && Build.VERSION.SDK_INT < 31) ? -1 : frame.getMetric(METRICS[k]);
      if (duration < 0) continue;
      if (sizes[k] == values[k].length) {
        overflow++;
        continue;
      }
      values[k][sizes[k]++] = duration;
    }
  }

  boolean started() {
    return start != Long.MAX_VALUE && end != Long.MAX_VALUE;
  }

  void awaitFence() throws InterruptedException {
    if (!fence.await(5, TimeUnit.SECONDS)) throw new IllegalStateException();
  }

  void detach() {
    window.removeOnFrameMetricsAvailableListener(this);
    thread.quitSafely();
  }

  void join() throws InterruptedException {
    thread.join(5000);
    if (thread.isAlive()) throw new IllegalStateException();
  }

  boolean summarize(JSONObject r) throws Exception {
    boolean valid =
        delivered >= 3
            && sizes[0] == delivered
            && sizes[1] == delivered
            && reportsLost == 0
            && missingVsync == 0
            && overflow == 0
            && modeStart == modeEnd
            && refreshStart == refreshEnd;
    r.put("delivered_frames", delivered)
        .put("dropped_reports", reportsLost)
        .put("missing_vsync", missingVsync)
        .put("buffer_overflow", overflow)
        .put("interval_ns", end - start)
        .put("refresh_start_hz", refreshStart)
        .put("refresh_end_hz", refreshEnd)
        .put("display_mode_stable", modeStart == modeEnd ? 1 : 0)
        .put("managed_allocated_bytes_delta", bytesDelta)
        .put("gc_count_delta", gcDelta)
        .put(
            "managed_bytes_per_delivered_frame",
            bytesDelta < 0 || delivered == 0 ? -1 : (double) bytesDelta / delivered)
        .put(
            "gc_per_delivered_frame",
            gcDelta < 0 || delivered == 0 ? -1 : (double) gcDelta / delivered);
    String[] names = {"total", "draw", "gpu"};
    for (int k = 0; k < names.length; k++) {
      Arrays.sort(values[k], 0, sizes[k]);
      int n = sizes[k];
      boolean available = n > 0 && (k != 2 || values[k][n - 1] > 0);
      int usable = available ? n : 0;
      r.put(names[k] + "_returned_samples", n)
          .put(names[k] + "_valid_samples", usable)
          .put(names[k] + "_missing_samples", delivered - usable)
          .put(names[k] + "_available", available ? 1 : 0)
          .put(names[k] + "_p50_ns", available ? values[k][(n - 1) / 2] : -1)
          .put(names[k] + "_p95_ns", available ? values[k][(int) Math.ceil(n * .95) - 1] : -1);
    }
    r.put("frame_comparison_valid", valid ? 1 : 0)
        .put(
            "gpu_comparison_valid",
            valid && sizes[2] == delivered && values[2][delivered - 1] > 0 ? 1 : 0);
    return valid;
  }
}
