package jp.nano.rawgallery;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.HashSet;
import java.util.Set;
import java.util.function.ObjLongConsumer;

/** Batch receipts without delaying the first update until an import goes quiet. */
final class EarlyDisplay {
  private static final Handler MAIN = new Handler(Looper.getMainLooper());
  private static final Set<Runnable> listeners = new HashSet<>();
  private static final Batch batch = new Batch();
  private static long version;

  static final class Batch {
    private static final long INTERVAL_MS = 350;
    private long lastDispatch = -INTERVAL_MS;
    private boolean queued;

    synchronized void schedule(long now, ObjLongConsumer<Runnable> post, Runnable update) {
      if (queued) return;
      queued = true;
      post.accept(update, Math.max(0, INTERVAL_MS - (now - lastDispatch)));
    }

    synchronized void dispatched(long now) {
      lastDispatch = now;
      queued = false;
    }
  }

  static void changed() {
    batch.schedule(SystemClock.uptimeMillis(), MAIN::postDelayed, EarlyDisplay::dispatch);
  }

  private static void dispatch() {
    batch.dispatched(SystemClock.uptimeMillis());
    version++;
    for (Runnable callback : Set.copyOf(listeners)) callback.run();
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
