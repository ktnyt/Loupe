package jp.nano.rawgallery;

import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** Traces FIFO work and supports removal of explicitly removable queued tasks. */
final class DiagnosticExecutor extends ThreadPoolExecutor {
  private final String name;

  DiagnosticExecutor(String name, int workers) {
    super(workers, workers, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
    this.name = name;
  }

  @Override
  public void execute(Runnable command) {
    enqueue(command, false);
  }

  BooleanSupplier executeRemovable(Runnable command) {
    return enqueue(command, true);
  }

  private BooleanSupplier enqueue(Runnable command, boolean removable) {
    long request = DiagnosticLog.id(), parent = DiagnosticLog.parent();
    if (DiagnosticLog.currentRecorder() != null)
      DiagnosticLog.event("task.enqueue", request, "pool", name, "queued", getQueue().size());
    Runnable task =
        () -> {
          long old = DiagnosticLog.use(parent);
          if (DiagnosticLog.currentRecorder() != null)
            DiagnosticLog.event("task.start", request, "pool", name);
          DiagnosticLog.use(request);
          try {
            command.run();
            if (command instanceof Future<?>) {
              Future<?> result = (Future<?>) command;
              if (result.isCancelled()) {
                if (DiagnosticLog.currentRecorder() != null)
                  DiagnosticLog.event("task.cancel", request);
              } else if (result.isDone()) {
                try {
                  result.get();
                } catch (ExecutionException e) {
                  if (DiagnosticLog.currentRecorder() != null)
                    DiagnosticLog.event(
                        "task.fail",
                        request,
                        "pool",
                        name,
                        "error",
                        e.getCause().getClass().getSimpleName());
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              }
            }
          } catch (RuntimeException | Error e) {
            if (DiagnosticLog.currentRecorder() != null)
              DiagnosticLog.event(
                  "task.fail", request, "pool", name, "error", e.getClass().getSimpleName());
            throw e;
          } finally {
            if (DiagnosticLog.currentRecorder() != null)
              DiagnosticLog.event("task.end", request, "pool", name);
            DiagnosticLog.use(old);
          }
        };
    super.execute(task);
    if (!removable) return null;
    return () -> {
      if (!remove(task)) return false;
      long old = DiagnosticLog.use(parent);
      try {
        if (DiagnosticLog.currentRecorder() != null) DiagnosticLog.event("task.cancel", request);
      } finally {
        DiagnosticLog.use(old);
      }
      return true;
    };
  }
}
