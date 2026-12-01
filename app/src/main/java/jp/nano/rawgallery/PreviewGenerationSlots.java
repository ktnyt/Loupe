package jp.nano.rawgallery;

import java.io.InterruptedIOException;
import java.util.function.BooleanSupplier;

/** Foreground source generation: one normal slot and one slot reserved for the viewer. */
final class PreviewGenerationSlots {
  private static final int WAIT_MILLIS = 25;
  private static final int OWN_SLOT_OCCUPIED = 1;
  private static final int OTHER_SLOT_HAS_KEY = 2;
  private String normalKey;
  private String viewerKey;

  interface Observation {
    void waited(int flags);
  }

  void acquire(boolean viewer, String key, BooleanSupplier cancelled, Observation observation)
      throws InterruptedIOException {
    for (; ; ) {
      checkCancellation(cancelled);
      int reasons;
      boolean interrupted = false;
      synchronized (this) {
        String own = viewer ? viewerKey : normalKey;
        String other = viewer ? normalKey : viewerKey;
        reasons =
            (own == null ? 0 : OWN_SLOT_OCCUPIED) | (key.equals(other) ? OTHER_SLOT_HAS_KEY : 0);
        if (reasons == 0) {
          if (viewer) viewerKey = key;
          else normalKey = key;
          return;
        }
        try {
          wait(WAIT_MILLIS);
        } catch (InterruptedException error) {
          interrupted = true;
        }
      }
      if (observation != null) observation.waited(reasons);
      if (interrupted) {
        Thread.currentThread().interrupt();
        throw new InterruptedIOException("Preview preparation paused");
      }
    }
  }

  static void checkCancellation(BooleanSupplier cancelled) throws InterruptedIOException {
    if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())
      throw new InterruptedIOException("Preview preparation paused");
  }

  synchronized void release(boolean viewer) {
    if (viewer) viewerKey = null;
    else normalKey = null;
    notifyAll();
  }
}
