package jp.nano.rawgallery;

import android.content.Context;
import android.net.Uri;
import android.os.Process;
import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import jp.nano.rawgallery.ImportedPhotoPreviews.Alias;

/** Only receipts enter the queue. Never hold camera files, bitmaps or the transfer thread. */
public final class ImportPreparation {
  private ImportPreparation() {}

  // Confined to the sole worker. Reuse the detector while a batch is draining.
  private static final ThreadLocal<ReviewPreparation> review = new ThreadLocal<>();

  private static final ThreadPoolExecutor worker =
      new ThreadPoolExecutor(
          0,
          1,
          3,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(32),
          work ->
              new Thread(
                  () -> {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                    try {
                      work.run();
                    } finally {
                      var session = review.get();
                      review.remove();
                      if (session != null) session.close();
                    }
                  },
                  "ImportPreparation"),
          new ThreadPoolExecutor.DiscardPolicy());

  public static void enqueue(
      Context context,
      Uri uri,
      long bytes,
      String sha,
      String epoch,
      long added,
      long modified,
      boolean staged) {
    try {
      Context app = context.getApplicationContext();
      worker.execute(
          () -> {
            try {
              if (pause(app)) return;
              if (review.get() == null) review.set(new ReviewPreparation(app));
              prepare(
                  app, new Alias(uri, epoch, added, modified, bytes, sha, staged), review.get());
            } catch (IOException | RuntimeException | OutOfMemoryError | LinkageError error) {
              DiagnosticLog.exception("import.preparation", "deferred", error);
            }
          });
    } catch (RuntimeException | OutOfMemoryError ignored) {
      // The ordinary preparation job discovers every missing output.
    }
  }

  private static boolean pause(Context context) {
    return Thread.currentThread().isInterrupted()
        || PreviewPreparationJob.thermalPaused(context)
        || PreviewPreparationJob.lowSpace(context)
        || context.getSystemService(android.os.PowerManager.class).isPowerSaveMode();
  }

  static void prepare(Context context, Alias alias, ReviewPreparation analysis) throws IOException {
    var cache = new ImportedPhotoPreviews(context);
    var viewer = cache.viewer(alias.contentKey());
    if (viewer == null) return;
    var photo = cache.snapshot(alias);
    if (photo == null) return;
    var repository = new PhotoRepository(context, true);
    if (!repository.promoteImport(
        photo, viewer, alias.sha(), alias.staged(), Thread.currentThread()::isInterrupted)) return;
    if (pause(context)) return;
    var placeholders = PreviewPlaceholders.get(context);
    if (!placeholders.has(photo)) {
      var tile = cache.tile(alias.contentKey(), 64);
      if (tile != null) {
        try {
          placeholders.store(photo, tile);
        } finally {
          tile.recycle();
        }
      }
    }
    // Burst membership is not final yet. Store reusable per-frame features when available.
    if (!pause(context)) {
      boolean measured = analysis.prepare(photo, ReviewModel.verifyLocal(context));
      DiagnosticLog.event("import.prepared", 0, "analyzed", measured);
    }
  }
}
