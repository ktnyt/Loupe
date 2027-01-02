package jp.nano.rawgallery;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/** Only downloads run concurrently. A slot owns its file until ordered verification finishes. */
final class E2SpaceDownloads {
  private static final int WINDOW = 3;
  // A new Activity can start while the previous one is draining cancelled sockets.
  private static final ReentrantLock REVIEW = new ReentrantLock();

  interface Prepare<T, S> {
    S prepare(T item) throws Exception;
  }

  interface Fetch<S> {
    File fetch(S source) throws Exception;
  }

  interface Verify<S, R> {
    R verify(S source, File file, int ordinal) throws Exception;
  }

  private static final class Slot<S> {
    final S source;
    volatile File file;
    boolean ready;

    Slot(S source) {
      this.source = Objects.requireNonNull(source);
    }
  }

  static <T, S, R> List<R> inOrder(
      List<T> items,
      BooleanSupplier stopped,
      Prepare<T, S> prepare,
      Fetch<S> fetch,
      Verify<S, R> verify)
      throws Exception {
    E2CatalogReads.check(stopped);
    if (items.isEmpty()) return List.of();
    while (!REVIEW.tryLock(100, TimeUnit.MILLISECONDS)) E2CatalogReads.check(stopped);
    try {
      return collect(items, stopped, prepare, fetch, verify);
    } finally {
      REVIEW.unlock();
    }
  }

  private static <T, S, R> List<R> collect(
      List<T> items,
      BooleanSupplier stopped,
      Prepare<T, S> prepare,
      Fetch<S> fetch,
      Verify<S, R> verify)
      throws Exception {
    var pending = new ArrayDeque<Slot<S>>();
    var results = new ArrayList<R>();
    var pool = Executors.newFixedThreadPool(Math.min(WINDOW, items.size()));
    var completed = new ExecutorCompletionService<Slot<S>>(pool);
    try {
      int next = 0;
      while (results.size() < items.size()) {
        E2CatalogReads.check(stopped);
        for (var done = completed.poll(); done != null; done = completed.poll())
          done.get().ready = true;
        while (next < items.size() && pending.size() < WINDOW) {
          E2CatalogReads.check(stopped);
          var slot = new Slot<>(prepare.prepare(items.get(next++)));
          pending.addLast(slot);
          completed.submit(
              () -> {
                E2CatalogReads.check(stopped);
                slot.file = Objects.requireNonNull(fetch.fetch(slot.source));
                return slot;
              });
        }
        var first = pending.getFirst();
        // Observe failures behind a slow first request without publishing results out of order.
        while (!first.ready) {
          E2CatalogReads.check(stopped);
          var done = completed.poll(100, TimeUnit.MILLISECONDS);
          if (done != null) done.get().ready = true;
        }
        E2CatalogReads.check(stopped);
        results.add(
            Objects.requireNonNull(verify.verify(first.source, first.file, results.size() + 1)));
        E2Photos.discard(first.file);
        pending.removeFirst();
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
      // A socket may return a file despite cancellation. Drain writers before deleting or closing.
      while (!pool.isTerminated()) {
        try {
          pool.awaitTermination(1, TimeUnit.SECONDS);
        } catch (InterruptedException stop) {
          interrupted = true;
        }
      }
      for (var slot : pending) if (slot.file != null) E2Photos.discard(slot.file);
      if (interrupted) Thread.currentThread().interrupt();
    }
    E2CatalogReads.check(stopped);
    return List.copyOf(results);
  }

  private E2SpaceDownloads() {}
}
