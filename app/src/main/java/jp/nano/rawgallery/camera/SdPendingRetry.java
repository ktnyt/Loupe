package jp.nano.rawgallery.camera;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/** Revisit only confirmed missing registrations within the original import. */
final class SdPendingRetry {
  private static final long IDLE_MS = 15 * 60_000L;

  interface Retry<T> {
    boolean resolved(T entry) throws IOException;
  }

  interface Wait {
    void pause(long ms) throws IOException;
  }

  static <T> void run(List<T> pending, Retry<T> retry, LongSupplier now, Wait wait)
      throws IOException {
    long lastProgress = now.getAsLong();
    long delay = 2_000;
    while (!pending.isEmpty()) {
      long remaining = IDLE_MS - (now.getAsLong() - lastProgress);
      if (remaining <= 0) return;
      wait.pause(Math.min(delay, remaining));
      List<T> next = new ArrayList<>();
      for (T entry : pending) {
        if (now.getAsLong() - lastProgress >= IDLE_MS) return;
        if (retry.resolved(entry)) {
          lastProgress = now.getAsLong();
        } else {
          next.add(entry);
        }
      }
      delay = next.size() == pending.size() ? Math.min(30_000, delay * 2) : 2_000;
      pending = next;
    }
  }
}
