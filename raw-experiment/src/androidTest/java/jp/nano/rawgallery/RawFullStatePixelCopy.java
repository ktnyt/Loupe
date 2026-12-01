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
    FRAMEWORK_ENQUEUE_ENTRY,
    FRAMEWORK_ENQUEUED,
    ENQUEUE_REJECTED,
    CALLBACK,
    ABANDONED,
    RECYCLED
  }

  interface Request {
    void submit(PixelCopy.OnPixelCopyFinishedListener listener, Handler handler);
  }

  private record EnqueueResult(long returnedAt, boolean accepted) {}

  private record CallbackResult(long enteredAt, int status) {}

  private record DeliverySnapshot(
      long enqueueEntry, EnqueueResult enqueue, CallbackResult callback) {}

  private final String state;
  private final int attempt;
  private final long deadline;
  private final long started = SystemClock.uptimeMillis();
  private final EnumMap<Phase, Long> phases = new EnumMap<>(Phase.class);
  private final CountDownLatch enqueueObserved = new CountDownLatch(1);
  private final CountDownLatch delivered = new CountDownLatch(1);
  private final Runnable afterCallbackIngress;
  private volatile long enqueueEntry = Long.MAX_VALUE;
  private volatile EnqueueResult enqueueResult;
  private volatile CallbackResult callbackResult;
  private Bitmap bitmap;
  private boolean closed;

  RawFullStatePixelCopy(String state, int attempt, long deadline) {
    this(state, attempt, deadline, null);
  }

  private RawFullStatePixelCopy(
      String state, int attempt, long deadline, Runnable afterCallbackIngress) {
    this.state = state;
    this.attempt = attempt;
    this.deadline = deadline;
    this.afterCallbackIngress = afterCallbackIngress;
    phases.put(Phase.START, started);
  }

  private void mark(Phase phase) {
    phases.putIfAbsent(phase, SystemClock.uptimeMillis());
  }

  private String identity() {
    return "state=" + state + " attempt=" + attempt + " budgetMs=" + (deadline - started);
  }

  private DeliverySnapshot deliverySnapshot() {
    EnqueueResult enqueue = enqueueResult;
    return new DeliverySnapshot(enqueueEntry, enqueue, callbackResult);
  }

  synchronized String evidence() {
    return evidence(deliverySnapshot());
  }

  private String evidence(DeliverySnapshot delivery) {
    EnumMap<Phase, Long> snapshot = new EnumMap<>(phases);
    // Acceptance brackets the actual MessageQueue insertion with entry and return.
    CallbackResult callback = delivery.callback();
    EnqueueResult enqueue = delivery.enqueue();
    long entry = delivery.enqueueEntry();
    if (entry != Long.MAX_VALUE) snapshot.put(Phase.FRAMEWORK_ENQUEUE_ENTRY, entry);
    if (enqueue != null) {
      snapshot.put(
          enqueue.accepted() ? Phase.FRAMEWORK_ENQUEUED : Phase.ENQUEUE_REJECTED,
          enqueue.returnedAt());
    }
    if (callback != null) snapshot.put(Phase.CALLBACK, callback.enteredAt());
    StringBuilder evidence = new StringBuilder(identity());
    snapshot.forEach(
        (phase, time) ->
            evidence.append(' ').append(phase).append('=').append(time - started).append("ms"));
    return evidence
        .append(" androidStatus=")
        .append(callback == null ? "undelivered" : callback.status())
        .toString();
  }

  private void logEvidence() {
    String snapshot = evidence();
    Log.i(TAG, snapshot);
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

  static void finishOnMain(Runnable action) throws Exception {
    onMainUntil(action, SystemClock.uptimeMillis() + 5000, false);
  }

  private static void onMainUntil(Runnable action, long deadline) throws Exception {
    onMainUntil(action, deadline, true);
  }

  private static void onMainUntil(Runnable action, long deadline, boolean cancelIfLate)
      throws Exception {
    FutureTask<Void> task =
        new FutureTask<>(
            () -> {
              if (cancelIfLate && SystemClock.uptimeMillis() >= deadline) {
                throw new TimeoutException("main Handler deadline before action");
              }
              action.run();
              return null;
            });
    if (cancelIfLate && SystemClock.uptimeMillis() >= deadline) {
      throw new TimeoutException("main Handler deadline");
    }
    if (!MAIN.post(task)) throw new AssertionError("full state main Handler rejected");
    try {
      task.get(Math.max(0, deadline - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS);
    } catch (ExecutionException failed) {
      Throwable cause = failed.getCause();
      if (cause instanceof Error) throw (Error) cause;
      throw (Exception) cause;
    } finally {
      if (cancelIfLate) task.cancel(false);
    }
  }

  void awaitFrame(CountDownLatch frame) throws InterruptedException {
    frame.await(Math.max(0, deadline - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS);
    synchronized (this) {
      if (phaseTime(Phase.FRAME_COMMITTED) <= deadline) return;
    }
    throw deadlineFailure();
  }

  synchronized Bitmap destination(int width, int height) {
    bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    return bitmap;
  }

  void submit(Request request, long callbackDelayMs) {
    // Legacy PixelCopy posts its framework completion to this Handler. Keep the main looper and
    // its normal queue semantics. Only the explicit controls change the message delivery time.
    Handler handler =
        new Handler(Looper.getMainLooper()) {
          @Override
          public boolean sendMessageAtTime(Message message, long when) {
            enqueueEntry = SystemClock.uptimeMillis();
            boolean enqueued = super.sendMessageAtTime(message, when + callbackDelayMs);
            enqueueResult = new EnqueueResult(SystemClock.uptimeMillis(), enqueued);
            enqueueObserved.countDown();
            boolean log;
            synchronized (RawFullStatePixelCopy.this) {
              log = closed;
              if (!enqueued && closed) recycle();
            }
            if (!enqueued) delivered.countDown();
            if (log) logEvidence();
            return enqueued;
          }
        };
    PixelCopy.OnPixelCopyFinishedListener listener = this::callback;
    boolean ready;
    synchronized (this) {
      ready = !closed && SystemClock.uptimeMillis() < deadline;
      if (ready) mark(Phase.REQUEST_STARTED);
    }
    if (!ready) throw deadlineFailure();
    try {
      request.submit(listener, handler);
    } catch (IllegalArgumentException rejected) {
      // The legacy API throws this while validating inputs, before handing off the bitmap.
      synchronized (this) {
        mark(Phase.REQUEST_REJECTED);
        if (closed) recycle();
      }
      throw rejected;
    }
    long returned = SystemClock.uptimeMillis();
    synchronized (this) {
      phases.putIfAbsent(Phase.REQUEST_RETURNED, returned);
    }
  }

  private void callback(int result) {
    callbackResult = new CallbackResult(SystemClock.uptimeMillis(), result);
    if (afterCallbackIngress != null) afterCallbackIngress.run();
    boolean log;
    synchronized (this) {
      log = closed;
      if (closed) recycle();
    }
    delivered.countDown();
    if (log) logEvidence();
  }

  int awaitStatus() throws InterruptedException {
    delivered.await(Math.max(0, deadline - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS);
    AssertionError failure;
    synchronized (this) {
      DeliverySnapshot delivery = deliverySnapshot();
      CallbackResult callback = delivery.callback();
      if (callback != null && callback.enteredAt() <= deadline) return callback.status();
      EnqueueResult enqueue = delivery.enqueue();
      if (enqueue != null && !enqueue.accepted()) {
        throw new AssertionError(
            "full state PixelCopy callback queue rejected " + evidence(delivery));
      }
      failure = abandonAtDeadline(delivery);
    }
    logEvidence();
    throw failure;
  }

  private AssertionError deadlineFailure() {
    AssertionError failure;
    synchronized (this) {
      failure = abandonAtDeadline(deliverySnapshot());
    }
    logEvidence();
    return failure;
  }

  private AssertionError abandonAtDeadline(DeliverySnapshot delivery) {
    mark(Phase.ABANDONED);
    String stage;
    EnqueueResult enqueue = delivery.enqueue();
    if (phaseTime(Phase.REQUEST_STARTED) > deadline) {
      stage = "prelude exhausted";
    } else if (delivery.enqueueEntry() > deadline) {
      stage = "framework result did not reach callback Handler by deadline";
    } else if (enqueue == null || enqueue.returnedAt() > deadline) {
      stage = "framework enqueue outcome crossed deadline";
    } else {
      stage = "callback queue deadline";
    }
    AssertionError failure =
        new AssertionError("full state PixelCopy " + stage + " " + evidence(delivery));
    closeLocked();
    return failure;
  }

  private long phaseTime(Phase phase) {
    return phases.getOrDefault(phase, Long.MAX_VALUE);
  }

  @Override
  public void close() {
    synchronized (this) {
      if (closed) return;
      closeLocked();
    }
    logEvidence();
  }

  private void closeLocked() {
    closed = true;
    EnqueueResult enqueue = enqueueResult;
    if (phases.containsKey(Phase.REQUEST_STARTED)
        && callbackResult == null
        && (enqueue == null || enqueue.accepted())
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
              && copy.callbackResult == null,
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
                && copy.enqueueObserved.await(2, TimeUnit.SECONDS)
                && copy.enqueueResult.accepted()
                && copy.enqueueResult.returnedAt() <= copy.deadline
                && copy.callbackResult.enteredAt() <= copy.deadline,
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
                && copy.callbackResult.enteredAt() - copy.enqueueEntry >= 140,
            copy);
      }
      checkLateCallback(surface);
      checkDelayedCallbackPublication(surface);
      checkCallbackVisibleAtClassification();
      checkMainQueueDeadline();
    } finally {
      surface.release();
      texture.release();
    }
  }

  private static void hold(CountDownLatch entered, CountDownLatch release) {
    entered.countDown();
    try {
      release.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void checkLateCallback(Surface surface) throws Exception {
    CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
    try (RawFullStatePixelCopy copy =
        new RawFullStatePixelCopy("late-abandoned-callback", 1, SystemClock.uptimeMillis() + 800)) {
      Bitmap bitmap = copy.destination(16, 16);
      AssertionError failure = null;
      try {
        copy.onMain(
            () -> {
              check(MAIN.post(() -> hold(held, release)), copy);
              copy.submit(
                  (listener, handler) -> PixelCopy.request(surface, bitmap, listener, handler), 0);
            });
        check(held.await(2, TimeUnit.SECONDS), copy);
        try {
          copy.awaitStatus();
        } catch (AssertionError expected) {
          failure = expected;
        }
        check(
            failure != null
                && failure.getMessage().contains("callback queue deadline")
                && copy.callbackResult == null
                && !bitmap.isRecycled(),
            copy);
      } finally {
        release.countDown();
      }
      check(
          copy.delivered.await(2, TimeUnit.SECONDS)
              && bitmap.isRecycled()
              && copy.callbackResult.status() == PixelCopy.SUCCESS
              && copy.enqueueResult.returnedAt() <= copy.deadline
              && copy.callbackResult.enteredAt() > copy.deadline
              && copy.phaseTime(Phase.ABANDONED) <= copy.callbackResult.enteredAt()
              && copy.callbackResult.enteredAt() <= copy.phaseTime(Phase.RECYCLED),
          copy);
    }
  }

  private static void checkDelayedCallbackPublication(Surface surface) throws Exception {
    CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
    try (RawFullStatePixelCopy copy =
        new RawFullStatePixelCopy(
            "delayed-callback-publication",
            1,
            SystemClock.uptimeMillis() + 800,
            () -> hold(held, release))) {
      Bitmap bitmap = copy.destination(16, 16);
      try {
        copy.onMain(
            () ->
                copy.submit(
                    (listener, handler) -> PixelCopy.request(surface, bitmap, listener, handler),
                    0));
        check(held.await(2, TimeUnit.SECONDS), copy);
        // The callback has entered but publication remains stalled until after the deadline.
        check(
            copy.awaitStatus() == PixelCopy.SUCCESS
                && copy.callbackResult.enteredAt() <= copy.deadline
                && SystemClock.uptimeMillis() >= copy.deadline
                && copy.delivered.getCount() == 1
                && bitmap.getPixel(8, 8) == Color.MAGENTA,
            copy);
        copy.close();
        check(bitmap.isRecycled(), copy);
      } finally {
        release.countDown();
      }
      check(copy.delivered.await(2, TimeUnit.SECONDS), copy);
    }
  }

  private static void checkCallbackVisibleAtClassification() throws Exception {
    try (RawFullStatePixelCopy copy =
        new RawFullStatePixelCopy(
            "callback-visible-at-classification", 1, SystemClock.uptimeMillis() + 800)) {
      // Model an already accepted framework send and a callback whose on-time receipt is
      // published after the wait deadline, while the classifier is waiting for its monitor.
      copy.submit((listener, handler) -> {}, 0);
      long ingress = SystemClock.uptimeMillis();
      copy.enqueueEntry = ingress;
      copy.enqueueResult = new EnqueueResult(ingress, true);
      CallbackResult receipt = new CallbackResult(ingress, PixelCopy.SUCCESS);
      FutureTask<Integer> status = new FutureTask<>(copy::awaitStatus);
      Thread waiter = new Thread(status, "fullstates-status-classification");
      synchronized (copy) {
        waiter.start();
        long until = copy.deadline + 2000;
        while (SystemClock.uptimeMillis() < until && waiter.getState() != Thread.State.BLOCKED) {
          SystemClock.sleep(5);
        }
        check(
            waiter.getState() == Thread.State.BLOCKED
                && SystemClock.uptimeMillis() >= copy.deadline
                && ingress <= copy.deadline
                && copy.callbackResult == null,
            copy);
        copy.callbackResult = receipt;
      }
      check(
          status.get(2, TimeUnit.SECONDS) == PixelCopy.SUCCESS
              && copy.phaseTime(Phase.ABANDONED) == Long.MAX_VALUE,
          copy);
    }
  }

  private static void checkMainQueueDeadline() throws Exception {
    CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
    CountDownLatch captureRan = new CountDownLatch(1), cleanupRan = new CountDownLatch(1);
    try (RawFullStatePixelCopy copy =
        new RawFullStatePixelCopy("main-queue-deadline", 1, SystemClock.uptimeMillis() + 5000)) {
      try {
        check(MAIN.post(() -> hold(held, release)) && held.await(2, TimeUnit.SECONDS), copy);
        try {
          onMainUntil(captureRan::countDown, SystemClock.uptimeMillis() + 100);
          check(false, copy);
        } catch (TimeoutException expected) {
          // A capture action can expire while queued.
        }
        try {
          onMainUntil(cleanupRan::countDown, SystemClock.uptimeMillis() + 100, false);
          check(false, copy);
        } catch (TimeoutException expected) {
          // The waiter can give up while the required Activity close remains queued.
        }
      } finally {
        release.countDown();
      }
      check(cleanupRan.await(2, TimeUnit.SECONDS) && captureRan.getCount() == 1, copy);
    }
  }
}
