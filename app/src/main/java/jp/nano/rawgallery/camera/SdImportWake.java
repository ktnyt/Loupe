package jp.nano.rawgallery.camera;

import java.util.function.LongConsumer;

/** One SD worker. A stalled provider must not keep the CPU awake indefinitely. */
final class SdImportWake implements AutoCloseable {
  private final LongConsumer acquire;
  private final Runnable release;
  private long renewAfter;
  private boolean closed;

  SdImportWake(LongConsumer acquire, Runnable release) {
    this.acquire = acquire;
    this.release = release;
  }

  synchronized void progress(long now) {
    if (closed || now < renewAfter) return;
    try {
      acquire.accept(180_000);
      renewAfter = now + 60_000;
    } catch (RuntimeException unavailable) {
      // A failed renewal must not abort a copy or repeatedly call a failing power service.
      close();
    }
  }

  @Override
  public synchronized void close() {
    if (closed) return;
    closed = true;
    try {
      release.run();
    } catch (RuntimeException unavailable) {
      // The timed acquisition also bounds the hold when the power service fails.
    }
  }
}
