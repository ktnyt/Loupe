package jp.nano.rawgallery;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/** Batch receipts without delaying the first update until an import goes quiet. */
final class EarlyDisplay {
  private static final Handler MAIN = new Handler(Looper.getMainLooper());
  private static final Set<Runnable> listeners = new HashSet<>();
  private static final AtomicBoolean queued = new AtomicBoolean();
  private static final long INTERVAL_MS = 350;
  private static volatile long lastDispatch = -INTERVAL_MS;
  private static long version;

  static long delayMs(long now, long previous) {
    return Math.max(0, INTERVAL_MS - (now - previous));
  }

  static void changed() {
    if (queued.compareAndSet(false, true))
      MAIN.postDelayed(
          () -> {
            // Publish the next interval before another thread can schedule a receipt.
            lastDispatch = SystemClock.uptimeMillis();
            queued.set(false);
            version++;
            for (Runnable callback : Set.copyOf(listeners)) callback.run();
          },
          delayMs(SystemClock.uptimeMillis(), lastDispatch));
  }

  static long version() {
    return version;
  }

  static void listen(Runnable callback) {
    listeners.add(callback);
  }

  static void stop(Runnable callback) {
    listeners.remove(callback);
  }
}
