package jp.nano.rawgallery;

import android.os.Handler;
import android.os.Looper;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/** Batch receipts without delaying the first update until an import goes quiet. */
final class EarlyDisplay {
  private static final Handler MAIN = new Handler(Looper.getMainLooper());
  private static final Set<Runnable> listeners = new HashSet<>();
  private static final AtomicBoolean queued = new AtomicBoolean();
  private static long version;

  static void changed() {
    if (queued.compareAndSet(false, true))
      MAIN.postDelayed(
          () -> {
            queued.set(false);
            version++;
            for (Runnable callback : Set.copyOf(listeners)) callback.run();
          },
          350);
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
