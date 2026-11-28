package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.cert.Certificate;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONObject;

/** Isolated timing and cancellation observations of the existing E2 transfer watcher. */
final class E2TransferWatchChecks {
  private static final long WAIT_SECONDS = 8;
  private static final long PERIOD_NS = TimeUnit.SECONDS.toNanos(1);
  private static final long AGED_MS = 31_000;
  private static final long HOLD_MS = 2300;
  private static final long QUIET_MS = 1250;

  private E2TransferWatchChecks() {}

  static String run(Instrumentation test, Bundle args) throws Exception {
    require("true".equals(args.getString("disposable-avd")), "dedicated offline AVD required");
    require("ranchu".equals(Build.HARDWARE), "Android emulator required");
    require(
        (test.getTargetContext().getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0,
        "non-debuggable target required");
    var handles = new Handles();
    JSONObject evidence =
        new JSONObject()
            .put("schema", 1)
            .put("api", Build.VERSION.SDK_INT)
            .put("limit_bytes", handles.limit)
            .put("period_ns", PERIOD_NS)
            .put("synthetic_progress_age_ms", AGED_MS)
            .put("natural_idle_deadline_measured", false)
            .put("real_socket_used", false)
            .put("small_and_progress", smallAndProgress(handles))
            .put("owner_interrupt", ownerInterrupt(handles))
            .put("in_flight_close", inFlightClose(handles))
            .put("controlled_overrun", overrun(handles));
    return "PASS e2-transfer-watch-baseline\ne2_transfer_watch " + evidence + "\n";
  }

  private static JSONObject smallAndProgress(Handles handles) throws Exception {
    try (var probe = new Probe(handles, false);
        var small = handles.open(probe, handles.limit)) {
      require(small.future() == null, "inclusive size boundary unexpectedly scheduled");
      handles.barrier(QUIET_MS);
      require(probe.count() == 0, "small watch disconnected");
    }
    try (var probe = new Probe(handles, false);
        var watch = handles.open(probe, handles.limit + 1)) {
      watch.close();
      // Stale state after close would trigger any overdue surviving timer.
      watch.age();
      handles.barrier(QUIET_MS);
      require(probe.count() == 0, "early-closed watch disconnected");
    }
    try (var probe = new Probe(handles, false);
        var watch = handles.open(probe, handles.limit + 1)) {
      ScheduledFuture<?> scheduled = watch.future();
      require(scheduled != null && !scheduled.isDone(), "large watch was not scheduled");
      AtomicLong progress = watch.lastProgress();
      long previous = SystemClock.elapsedRealtime() - 1000;
      progress.set(previous);
      long before = SystemClock.elapsedRealtime();
      watch.progress();
      long after = SystemClock.elapsedRealtime();
      long renewed = progress.get();
      require(
          renewed > previous && renewed >= before && renewed <= after,
          "production progress did not renew elapsed clock");
      handles.barrier(QUIET_MS);
      require(probe.count() == 0, "fresh large watch disconnected early");
      watch.close();
      require(scheduled.isCancelled(), "large watch future survived close");
      handles.barrier(QUIET_MS);
      require(probe.count() == 0, "closed fresh watch disconnected");
      return new JSONObject()
          .put("small_unscheduled", true)
          .put("early_close_quiet", true)
          .put("progress_renewal_ms", renewed - previous)
          .put("callback_count", 0)
          .put("cancelled", true);
    }
  }

  private static JSONObject ownerInterrupt(Handles handles) throws Exception {
    var ownerGate = new Object();
    var ready = new CountDownLatch(1);
    var failure = new AtomicReference<Throwable>();
    var ownerFuture = new AtomicReference<ScheduledFuture<?>>();
    try (var probe = new Probe(handles, false)) {
      Thread owner =
          new Thread(
              () -> {
                try (var watch = handles.open(probe, handles.limit + 1)) {
                  ownerFuture.set(watch.future());
                  ready.countDown();
                  // Monitor entry does not consume the interrupt bit that the real watch checks.
                  synchronized (ownerGate) {
                    require(Thread.currentThread().isInterrupted(), "owner lost interruption");
                  }
                } catch (Throwable error) {
                  failure.set(error);
                } finally {
                  ready.countDown();
                }
              },
              "transfer-watch-fixture-owner");
      long interruptedAt;
      // Unwind the monitor before joining, including when the observation fails.
      try (AutoCloseable join = () -> joinOwner(owner, failure)) {
        synchronized (ownerGate) {
          owner.start();
          require(ready.await(WAIT_SECONDS, TimeUnit.SECONDS), "watch owner did not initialize");
          require(
              ownerFuture.get() != null && owner.isAlive() && !owner.isInterrupted(),
              "watch owner not live before interruption");
          require(probe.count() == 0, "watch disconnected before owner interruption");
          interruptedAt = System.nanoTime();
          owner.interrupt();
          probe.awaitCompleted(1);
          require(owner.isInterrupted(), "watch owner interruption was consumed");
        }
      }
      require(ownerFuture.get().isCancelled(), "interrupted owner left a watch scheduled");
      handles.barrier(0);
      probe.checkHealthy();
      long first = probe.starts()[0];
      require(first >= interruptedAt, "disconnect preceded owner interruption");
      return new JSONObject()
          .put("interrupted_to_disconnect_ns", first - interruptedAt)
          .put("callbacks", probe.evidence())
          .put("owner_joined", true)
          .put("cancelled", true);
    }
  }

  private static void joinOwner(Thread owner, AtomicReference<Throwable> failure) throws Exception {
    owner.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
    require(!owner.isAlive(), "watch owner did not terminate");
    if (failure.get() != null) throw new AssertionError("watch owner failed", failure.get());
  }

  private static JSONObject inFlightClose(Handles handles) throws Exception {
    try (var probe = new Probe(handles, true);
        var watch = handles.open(probe, handles.limit + 1)) {
      long agedAt = watch.age();
      probe.awaitFirstEntry();
      long start = System.nanoTime();
      watch.close();
      long closed = System.nanoTime();
      require(watch.future().isCancelled(), "in-flight watch future was not cancelled");
      require(probe.completed() == 0, "close waited for or interrupted active disconnect");
      long released = probe.release();
      probe.awaitCompleted(1);
      handles.barrier(QUIET_MS);
      probe.checkHealthy();
      long[] starts = probe.starts();
      long[] ends = probe.ends();
      require(
          starts.length == 1 && starts[0] >= agedAt && closed <= released && ends[0] >= released,
          "in-flight close did not preserve the sole running callback");
      return new JSONObject()
          .put("aged_at_ns", agedAt)
          .put("close_start_ns", start)
          .put("close_return_ns", closed)
          .put("release_ns", released)
          .put("callbacks", probe.evidence())
          .put("cancelled", true)
          .put("interrupted_callback", false);
    }
  }

  private static JSONObject overrun(Handles handles) throws Exception {
    try (var probe = new Probe(handles, true)) {
      long installedAt;
      long agedAt;
      long released;
      try (var watch = handles.open(probe, handles.limit + 1)) {
        installedAt = watch.createdAt;
        agedAt = watch.age();
        probe.awaitFirstEntry();
        // The only deliberate hold makes two fixed-rate deadlines pass during one disconnect.
        require(
            !probe.firstFinished.await(HOLD_MS, TimeUnit.MILLISECONDS),
            "synthetic disconnect did not remain blocked");
        released = probe.release();
        probe.awaitCompleted(3);
      }
      handles.barrier(0);
      probe.checkHealthy();
      long[] starts = probe.starts();
      long[] ends = probe.ends();
      require(
          installedAt <= agedAt && agedAt <= starts[0] && ends[0] >= released,
          "overrun timestamps do not bound the controlled hold");
      int shortGaps = overdueGaps(starts, ends);
      return new JSONObject()
          .put("installed_at_ns", installedAt)
          .put("aged_at_ns", agedAt)
          .put("release_ns", released)
          .put("requested_hold_ms", HOLD_MS)
          .put("callbacks", probe.evidence())
          .put("post_release_sub_period_gaps", shortGaps)
          .put("catch_up_observed", shortGaps > 0);
    }
  }

  private static int overdueGaps(long[] starts, long[] ends) {
    require(starts.length == ends.length && starts.length >= 3, "overrun sample incomplete");
    require(ends[0] - starts[0] > 2 * PERIOD_NS, "overrun hold did not span two periods");
    int shortGaps = 0;
    for (int i = 0; i < starts.length; i++) {
      require(
          starts[i] <= ends[i] && (i == 0 || ends[i - 1] <= starts[i]),
          "overrun callback timing invalid");
      if (i > 0 && starts[i] - ends[i - 1] < PERIOD_NS) shortGaps++;
    }
    return shortGaps;
  }

  private static final class Handles {
    final long limit;
    final ScheduledExecutorService scheduler;
    final Constructor<?> constructor;
    final Field check;
    final Field lastProgress;
    final Method progress;

    Handles() throws ReflectiveOperationException {
      limit = field(E2Archive.class, "LIMIT").getLong(null);
      scheduler = (ScheduledExecutorService) field(E2Archive.class, "TRANSFER_WATCHER").get(null);
      Class<?> type = Class.forName(E2Archive.class.getName() + "$TransferWatch");
      constructor = type.getDeclaredConstructor(HttpsURLConnection.class, long.class);
      constructor.setAccessible(true);
      check = field(type, "check");
      lastProgress = field(type, "lastProgress");
      progress = type.getDeclaredMethod("progress");
      progress.setAccessible(true);
    }

    Watch open(Probe probe, long size) throws ReflectiveOperationException {
      long createdAt = System.nanoTime();
      return new Watch(this, (AutoCloseable) constructor.newInstance(probe, size), createdAt);
    }

    void barrier(long delayMs) throws Exception {
      var marker = scheduler.schedule(() -> {}, delayMs, TimeUnit.MILLISECONDS);
      try {
        marker.get(WAIT_SECONDS, TimeUnit.SECONDS);
      } finally {
        marker.cancel(false);
      }
    }
  }

  private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
    Field field = owner.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  private record Watch(Handles handles, AutoCloseable actual, long createdAt)
      implements AutoCloseable {
    ScheduledFuture<?> future() throws IllegalAccessException {
      return (ScheduledFuture<?>) handles.check.get(actual);
    }

    AtomicLong lastProgress() throws IllegalAccessException {
      return (AtomicLong) handles.lastProgress.get(actual);
    }

    void progress() throws ReflectiveOperationException {
      handles.progress.invoke(actual);
    }

    long age() throws IllegalAccessException {
      long agedAt = System.nanoTime();
      lastProgress().set(SystemClock.elapsedRealtime() - AGED_MS);
      return agedAt;
    }

    @Override
    public void close() throws Exception {
      actual.close();
      ScheduledFuture<?> scheduled = future();
      require(scheduled == null || scheduled.isCancelled(), "closed watch future survived");
    }
  }

  private static final class Probe extends HttpsURLConnection implements AutoCloseable {
    private static final int LIMIT = 12;

    private final Handles handles;
    private final CountDownLatch firstEntered = new CountDownLatch(1);
    private final CountDownLatch firstFinished = new CountDownLatch(1);
    private final CountDownLatch release;
    private final long[] starts = new long[LIMIT];
    private final long[] ends = new long[LIMIT];
    private int count;
    private int completed;
    private boolean overflow;
    private boolean timedOut;
    private boolean interrupted;

    Probe(Handles handles, boolean blockFirst) {
      super(null);
      this.handles = handles;
      release = new CountDownLatch(blockFirst ? 1 : 0);
    }

    @Override
    public void disconnect() {
      int index;
      synchronized (this) {
        if (count == LIMIT) {
          overflow = true;
          return;
        }
        index = count++;
        starts[index] = System.nanoTime();
      }
      try {
        if (index == 0) {
          firstEntered.countDown();
          if (!release.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
            synchronized (this) {
              timedOut = true;
            }
          }
        }
      } catch (InterruptedException error) {
        synchronized (this) {
          interrupted = true;
        }
        Thread.currentThread().interrupt();
      } finally {
        synchronized (this) {
          ends[index] = System.nanoTime();
          completed++;
          notifyAll();
        }
        if (index == 0) firstFinished.countDown();
      }
    }

    void awaitFirstEntry() throws InterruptedException {
      require(firstEntered.await(WAIT_SECONDS, TimeUnit.SECONDS), "watch did not call disconnect");
    }

    synchronized void awaitCompleted(int expected) throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
      while (completed < expected) {
        long remaining = deadline - System.nanoTime();
        require(remaining > 0, "watch callbacks did not complete");
        TimeUnit.NANOSECONDS.timedWait(this, remaining);
      }
    }

    long release() {
      long releasedAt = System.nanoTime();
      release.countDown();
      return releasedAt;
    }

    synchronized int count() {
      return count;
    }

    synchronized int completed() {
      return completed;
    }

    synchronized long[] starts() {
      return Arrays.copyOf(starts, count);
    }

    synchronized long[] ends() {
      return Arrays.copyOf(ends, count);
    }

    synchronized void checkHealthy() {
      require(
          !overflow && !timedOut && !interrupted && completed == count,
          "watch probe did not settle");
    }

    synchronized JSONArray evidence() throws Exception {
      var callbacks = new JSONArray();
      for (int i = 0; i < count; i++) {
        callbacks.put(
            new JSONObject()
                .put("start_ns", starts[i])
                .put("end_ns", ends[i])
                .put("duration_ns", ends[i] - starts[i])
                .put("gap_ns", i == 0 ? JSONObject.NULL : starts[i] - ends[i - 1]));
      }
      return callbacks;
    }

    @Override
    public void close() throws Exception {
      release();
      handles.barrier(0);
      checkHealthy();
    }

    @Override
    public void connect() {
      throw new AssertionError("fake connection cannot connect");
    }

    @Override
    public boolean usingProxy() {
      return false;
    }

    @Override
    public String getCipherSuite() {
      throw new AssertionError("fake connection has no TLS session");
    }

    @Override
    public Certificate[] getLocalCertificates() {
      throw new AssertionError("fake connection has no TLS session");
    }

    @Override
    public Certificate[] getServerCertificates() {
      throw new AssertionError("fake connection has no TLS session");
    }
  }

  private static void require(boolean condition, String reason) {
    if (!condition) throw new AssertionError(reason);
  }
}
