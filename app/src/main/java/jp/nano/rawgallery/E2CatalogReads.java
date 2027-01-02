package jp.nano.rawgallery;

import java.io.InterruptedIOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Prefetch only the next four pinned parts. One caller validates them in index order. */
final class E2CatalogReads {
  private static final int WINDOW = 4;

  interface Read<T, R> {
    R read(T part) throws Exception;
  }

  interface Verify<T, R> {
    void verify(T part, R result) throws Exception;
  }

  private record Result<R>(int index, R value) {}

  static void check(BooleanSupplier stopped) throws InterruptedIOException {
    if (stopped != null && (Thread.currentThread().isInterrupted() || stopped.getAsBoolean()))
      throw new InterruptedIOException("中止しました。");
  }

  static <T, R> void inOrder(
      List<T> parts, BooleanSupplier stopped, Read<T, R> read, Verify<T, R> verify)
      throws Exception {
    // Existing publish, restore and background checks keep their synchronous Storage contract.
    if (stopped == null) {
      for (T part : parts) {
        verify.verify(part, read.read(part));
      }
      return;
    }
    check(stopped);
    if (parts.isEmpty()) return;
    var pool = Executors.newFixedThreadPool(Math.min(WINDOW, parts.size()));
    var completed = new ExecutorCompletionService<Result<R>>(pool);
    Map<Integer, R> ready = new HashMap<>();
    try {
      int next = 0;
      int submitted = 0;
      while (next < parts.size()) {
        check(stopped);
        while (submitted < parts.size() && submitted - next < WINDOW) {
          int index = submitted++;
          completed.submit(
              () -> {
                check(stopped);
                return new Result<>(index, read.read(parts.get(index)));
              });
        }
        var finished = completed.poll(100, TimeUnit.MILLISECONDS);
        if (finished == null) continue;
        Result<R> result = finished.get();
        ready.put(result.index(), result.value());
        while (ready.containsKey(next)) {
          check(stopped);
          verify.verify(parts.get(next), ready.remove(next));
          next++;
        }
      }
    } catch (ExecutionException failed) {
      if (failed.getCause() instanceof Exception cause) throw cause;
      if (failed.getCause() instanceof Error error) throw error;
      throw new IllegalStateException(failed.getCause());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw interrupted;
    } finally {
      pool.shutdownNow();
      boolean interrupted = false;
      while (!pool.isTerminated()) {
        try {
          pool.awaitTermination(1, TimeUnit.SECONDS);
        } catch (InterruptedException stop) {
          interrupted = true;
        }
      }
      if (interrupted) Thread.currentThread().interrupt();
    }
    check(stopped);
  }
}
