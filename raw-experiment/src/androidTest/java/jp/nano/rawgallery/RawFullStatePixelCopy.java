package jp.nano.rawgallery;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.util.Log;
import android.view.PixelCopy;
import android.view.Surface;
import java.util.EnumMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** One fullstates attempt. A pending framework write owns the destination after abandonment. */
final class RawFullStatePixelCopy implements AutoCloseable {
  private static final String TAG = "RawFullStatePixelCopy";
  private static final Handler MAIN = new Handler(Looper.getMainLooper());

  private enum Phase {
    START,
    FRAME_COMMITTED,
    REQUEST_STARTED,
    REQUEST_RETURNED,
    REQUEST_REJECTED,
    FRAMEWORK_ENQUEUED,
    ENQUEUE_REJECTED,
    CALLBACK,
    ABANDONED,
    RECYCLED
  }

  interface Request {
    void submit(PixelCopy.OnPixelCopyFinishedListener listener, Handler handler);
  }

  private final String state;
  private final int attempt;
  private final long deadline;
  private final long started = SystemClock.uptimeMillis();
  private final EnumMap<Phase, Long> phases = new EnumMap<>(Phase.class);
  private final CountDownLatch delivered = new CountDownLatch(1);
  private Bitmap bitmap;
  private Integer status;
  private boolean closed;

  RawFullStatePixelCopy(String state, int attempt, long deadline) {
    this.state = state;
    this.attempt = attempt;
    this.deadline = deadline;
    mark(Phase.START);
  }

  private void mark(Phase phase) {
    long time = SystemClock.uptimeMillis();
    if (phases.putIfAbsent(phase, time) == null) {
      Log.i(
          TAG,
          identity()
              + " phase="
              + phase
              + " +"
              + (time - started)
              + "ms"
              + (phase == Phase.CALLBACK ? " androidStatus=" + status : ""));
    }
  }

  private String identity() {
    return "state=" + state + " attempt=" + attempt + " budgetMs=" + (deadline - started);
  }

  synchronized String evidence() {
    StringBuilder evidence = new StringBuilder(identity());
    phases.forEach(
        (phase, time) ->
            evidence.append(' ').append(phase).append('=').append(time - started).append("ms"));
    return evidence
        .append(" androidStatus=")
        .append(status == null ? "undelivered" : status)
        .toString();
  }

  void recordPixels(String probes) {
    Log.i(
        TAG,
        identity()
            + " phase=PIXEL_PROBES +"
            + (SystemClock.uptimeMillis() - started)
            + "ms "
            + probes);
  }

  synchronized void frameCommitted() {
    mark(Phase.FRAME_COMMITTED);
  }

  void onMain(Runnable action) throws Exception {
    try {
      onMainUntil(action, deadline);
    } catch (TimeoutException timeout) {
      throw deadlineFailure();
    }
  }

  static void onMainUntil(Runnable action, long deadline) throws Exception {
    FutureTask<Void> task = new FutureTask<>(action, null);
    if (SystemClock.uptimeMillis() >= deadline) throw new TimeoutException("main Handler deadline");
    if (!MAIN.post(task)) throw new AssertionError("full state main Handler rejected");
    try {
      task.get(Math.max(0, deadline - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS);
    } catch (ExecutionException failed) {
      Throwable cause = failed.getCause();
      if (cause instanceof Error) throw (Error) cause;
      throw (Exception) cause;
    } finally {
      task.cancel(false);
    }
  }

  void awaitFrame(CountDownLatch frame) throws InterruptedException {
    frame.await(Math.max(0, deadline - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS);
    synchronized (this) {
      if (phases.getOrDefault(Phase.FRAME_COMMITTED, Long.MAX_VALUE) > deadline) {
        throw deadlineFailure();
      }
    }
  }

  synchronized Bitmap destination(int width, int height) {
    bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    return bitmap;
  }

  void submit(Request request, long callbackDelayMs) {
    synchronized (this) {
      if (closed || SystemClock.uptimeMillis() >= deadline) throw deadlineFailure();
      mark(Phase.REQUEST_STARTED);
    }
    // Legacy PixelCopy posts its framework completion to this Handler. Keep the main looper and
    // its normal queue semantics. Only the explicit controls change the message delivery time.
    Handler handler =
        new Handler(Looper.getMainLooper()) {
          @Override
          public boolean sendMessageAtTime(Message message, long when) {
            synchronized (RawFullStatePixelCopy.this) {
              boolean enqueued = super.sendMessageAtTime(message, when + callbackDelayMs);
              mark(enqueued ? Phase.FRAMEWORK_ENQUEUED : Phase.ENQUEUE_REJECTED);
              if (!enqueued) {
                if (closed) recycle();
                delivered.countDown();
              }
              return enqueued;
            }
          }
        };
    try {
      request.submit(this::callback, handler);
    } catch (IllegalArgumentException rejected) {
      // The legacy API throws this while validating inputs, before handing off the bitmap.
      synchronized (this) {
        mark(Phase.REQUEST_REJECTED);
        if (closed) recycle();
      }
      throw rejected;
    }
    synchronized (this) {
      mark(Phase.REQUEST_RETURNED);
    }
  }

  private synchronized void callback(int result) {
    status = result;
    mark(Phase.CALLBACK);
    if (closed) recycle();
    delivered.countDown();
  }

  int awaitStatus() throws InterruptedException {
    delivered.await(Math.max(0, deadline - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS);
    synchronized (this) {
      if (phases.getOrDefault(Phase.CALLBACK, Long.MAX_VALUE) <= deadline) return status;
      if (phases.containsKey(Phase.ENQUEUE_REJECTED)) {
        throw new AssertionError("full state PixelCopy callback queue rejected " + evidence());
      }
      throw deadlineFailure();
    }
  }

  private synchronized AssertionError deadlineFailure() {
    mark(Phase.ABANDONED);
    String stage;
    if (!byDeadline(Phase.REQUEST_STARTED)) {
      stage = "prelude exhausted";
    } else if (!byDeadline(Phase.FRAMEWORK_ENQUEUED)) {
      stage = "framework result not enqueued by deadline";
    } else {
      stage = "callback queue deadline";
    }
    AssertionError failure = new AssertionError("full state PixelCopy " + stage + " " + evidence());
    close();
    return failure;
  }

  private boolean byDeadline(Phase phase) {
    return phases.getOrDefault(phase, Long.MAX_VALUE) <= deadline;
  }

  @Override
  public synchronized void close() {
    if (closed) return;
    closed = true;
    if (phases.containsKey(Phase.REQUEST_STARTED)
        && !phases.containsKey(Phase.CALLBACK)
        && !phases.containsKey(Phase.ENQUEUE_REJECTED)
        && !phases.containsKey(Phase.REQUEST_REJECTED)) {
      mark(Phase.ABANDONED);
    } else {
      recycle();
    }
  }

  private void recycle() {
    if (bitmap == null) return;
    bitmap.recycle();
    bitmap = null;
    mark(Phase.RECYCLED);
  }

  private static void check(boolean condition, RawFullStatePixelCopy copy) {
    if (!condition) throw new AssertionError("fullstates control failed " + copy.evidence());
  }

  static void runControls() throws Exception {
    try (RawFullStatePixelCopy copy =
        new RawFullStatePixelCopy("no-copy", 1, SystemClock.uptimeMillis() + 2000)) {
      Bitmap destination = copy.destination(16, 16);
      copy.close();
      check(
          destination.isRecycled()
              && !copy.phases.containsKey(Phase.REQUEST_STARTED)
              && !copy.phases.containsKey(Phase.CALLBACK),
          copy);
    }
    try (RawFullStatePixelCopy copy =
        new RawFullStatePixelCopy("exhausted-prelude", 1, SystemClock.uptimeMillis())) {
      AssertionError failure = null;
      copy.frameCommitted();
      try {
        copy.submit(
            (listener, handler) -> {
              throw new IllegalStateException("expired control must not submit");
            },
            0);
      } catch (AssertionError expected) {
        failure = expected;
      }
      check(
          failure != null
              && failure.getMessage().contains("prelude exhausted")
              && copy.phases.containsKey(Phase.FRAME_COMMITTED)
              && !copy.phases.containsKey(Phase.REQUEST_STARTED),
          copy);
    }
    SurfaceTexture texture = new SurfaceTexture(false);
    texture.setDefaultBufferSize(16, 16);
    Surface surface = new Surface(texture);
    try {
      try (RawFullStatePixelCopy copy =
          new RawFullStatePixelCopy("android-error", 1, SystemClock.uptimeMillis() + 2000)) {
        Bitmap bitmap = copy.destination(16, 16);
        copy.onMain(
            () ->
                copy.submit(
                    (listener, handler) -> PixelCopy.request(surface, bitmap, listener, handler),
                    0));
        check(
            copy.awaitStatus() == PixelCopy.ERROR_SOURCE_NO_DATA
                && copy.byDeadline(Phase.FRAMEWORK_ENQUEUED)
                && copy.byDeadline(Phase.CALLBACK),
            copy);
      }
      Canvas canvas = surface.lockCanvas(null);
      try {
        canvas.drawColor(Color.MAGENTA);
      } finally {
        surface.unlockCanvasAndPost(canvas);
      }
      try (RawFullStatePixelCopy copy =
          new RawFullStatePixelCopy("delayed-callback", 1, SystemClock.uptimeMillis() + 2000)) {
        Bitmap bitmap = copy.destination(16, 16);
        copy.onMain(
            () ->
                copy.submit(
                    (listener, handler) -> PixelCopy.request(surface, bitmap, listener, handler),
                    150));
        check(
            copy.awaitStatus() == PixelCopy.SUCCESS
                && bitmap.getPixel(8, 8) == Color.MAGENTA
                && copy.phases.get(Phase.CALLBACK) - copy.phases.get(Phase.FRAMEWORK_ENQUEUED)
                    >= 140,
            copy);
      }
      try (RawFullStatePixelCopy copy =
          new RawFullStatePixelCopy(
              "late-abandoned-callback", 1, SystemClock.uptimeMillis() + 800)) {
        Bitmap bitmap = copy.destination(16, 16);
        copy.onMain(
            () ->
                copy.submit(
                    (listener, handler) -> PixelCopy.request(surface, bitmap, listener, handler),
                    1200));
        AssertionError failure = null;
        try {
          copy.awaitStatus();
        } catch (AssertionError expected) {
          failure = expected;
        }
        check(
            failure != null
                && failure.getMessage().contains("callback queue deadline")
                && !bitmap.isRecycled(),
            copy);
        check(
            copy.delivered.await(2, TimeUnit.SECONDS)
                && bitmap.isRecycled()
                && copy.status == PixelCopy.SUCCESS
                && copy.byDeadline(Phase.FRAMEWORK_ENQUEUED)
                && !copy.byDeadline(Phase.CALLBACK)
                && copy.phases.get(Phase.ABANDONED) < copy.phases.get(Phase.CALLBACK)
                && copy.phases.get(Phase.CALLBACK) <= copy.phases.get(Phase.RECYCLED),
            copy);
      }
    } finally {
      surface.release();
      texture.release();
    }
  }
}
