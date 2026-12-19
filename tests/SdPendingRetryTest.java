package jp.nano.rawgallery.camera;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

public final class SdPendingRetryTest {
  public static void main(String[] args) throws Exception {
    AtomicLong clock = new AtomicLong();
    List<Integer> waiting = new ArrayList<>();
    for (int i = 0; i < 745; i++) waiting.add(i);
    int[] saves = new int[745];
    SdPendingRetry.run(
        waiting,
        i -> {
          long registration = i < 298 ? 5 * 60_000 : 17 * 60_000;
          if (clock.get() < registration) return false;
          if (++saves[i] != 1) throw new AssertionError("repeated resolved entry");
          return true;
        },
        clock::get,
        clock::addAndGet);
    for (int n : saves) if (n != 1) throw new AssertionError("missed delayed entry");

    clock.set(0);
    SdPendingRetry.run(List.of(1), i -> false, clock::get, clock::addAndGet);
    if (clock.get() != 900_000) throw new AssertionError("idle deadline");
    clock.set(0);
    SdPendingRetry.run(
        waiting,
        i -> {
          if (clock.get() >= 900_000) throw new AssertionError("probe after deadline");
          clock.addAndGet(3000);
          return false;
        },
        clock::get,
        clock::addAndGet);
    if (clock.get() != 902_000) throw new AssertionError("slow probe deadline");
    SdPendingRetry.run(
        List.of(),
        i -> false,
        clock::get,
        ms -> {
          throw new AssertionError();
        });
    try {
      SdPendingRetry.run(
          List.of(1),
          i -> {
            throw new AssertionError();
          },
          clock::get,
          ms -> {
            throw new InterruptedIOException();
          });
      throw new AssertionError("cancel ignored");
    } catch (InterruptedIOException expected) {
      // No probe after cancellation.
    }
    IOException changed = new IOException("source changed");
    try {
      SdPendingRetry.run(
          List.of(1, 2),
          i -> {
            throw changed;
          },
          clock::get,
          clock::addAndGet);
      throw new AssertionError("source failure ignored");
    } catch (IOException expected) {
      if (expected != changed) throw expected;
    }
  }
}
