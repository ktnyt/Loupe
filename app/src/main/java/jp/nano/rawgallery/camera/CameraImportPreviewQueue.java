package jp.nano.rawgallery.camera;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.StatFs;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;
import jp.nano.rawgallery.ImportPreparation;
import jp.nano.rawgallery.ImportedPhotoPreviews;

/** A single best-effort preview worker with bounded ownership of local camera copies. */
final class CameraImportPreviewQueue {
  private static final long FREE_SPACE_RESERVE = 1L << 30;
  static final CameraImportPreviewQueue SHARED =
      new CameraImportPreviewQueue(32, CameraImportFile.MAX_BYTES);

  @FunctionalInterface
  interface Preparation {
    void run(ParcelFileDescriptor descriptor) throws IOException;
  }

  private final ThreadPoolExecutor worker;
  private final ThreadPoolExecutor aliases =
      new ThreadPoolExecutor(
          1,
          1,
          0,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(32),
          work -> new Thread(work, "CameraImportPreviewAlias"));
  private final long maximumBytes;
  private final ToLongFunction<File> availableBytes;
  private long retainedBytes;

  CameraImportPreviewQueue(int waitingJobs, long maximumBytes) {
    this(waitingJobs, maximumBytes, dir -> new StatFs(dir.getPath()).getAvailableBytes());
  }

  CameraImportPreviewQueue(
      int waitingJobs, long maximumBytes, ToLongFunction<File> availableBytes) {
    this.availableBytes = availableBytes;
    this.maximumBytes = maximumBytes;
    worker =
        new ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.SECONDS,
            waitingJobs == 0 ? new SynchronousQueue<>() : new ArrayBlockingQueue<>(waitingJobs),
            work -> new Thread(work, "CameraImportPreview"));
  }

  void submit(File verifiedCopy, long bytes, Preparation preparation) {
    submit(verifiedCopy, bytes, 0, preparation);
  }

  private void submit(
      File verifiedCopy, long bytes, long upcomingWriteBytes, Preparation preparation) {
    if (!reserve(bytes)) return;
    ParcelFileDescriptor descriptor = null;
    boolean queued = false;
    try {
      // The worker can still read this inode after import unlinks its temporary copy or transfer
      // moves the MediaStore photo. Closing the FD releases the remaining disk blocks.
      File directory = verifiedCopy.getParentFile();
      if (!hasProjectedSpace(availableBytes.applyAsLong(directory), upcomingWriteBytes)) return;
      var owned = ParcelFileDescriptor.open(verifiedCopy, ParcelFileDescriptor.MODE_READ_ONLY);
      descriptor = owned;
      worker.execute(() -> prepare(directory, owned, bytes, preparation));
      queued = true;
    } catch (RejectedExecutionException saturated) {
      // The normal lazy loader can render a photo whose preparation did not fit in the queue.
    } catch (IOException | RuntimeException | OutOfMemoryError failure) {
      logFailure(failure);
    } finally {
      if (!queued) release(descriptor, bytes);
    }
  }

  CompletableFuture<CameraPhotoPublisher.PublishedPhoto> prepareEarly(
      Context context, File local, String name, long bytes, String sha, boolean staged) {
    var receipt = new CompletableFuture<CameraPhotoPublisher.PublishedPhoto>();
    Consumer<CameraPhotoPublisher.PublishedPhoto> bind =
        photo ->
            ImportedPhotoPreviews.bindPrepared(
                context,
                photo.uri(),
                photo.bytes(),
                photo.sha(),
                photo.epoch(),
                photo.added(),
                photo.modified(),
                staged);
    // Free space already accounts for the local copy. The publisher still needs to write the
    // original.
    submit(
        local,
        bytes,
        bytes,
        descriptor -> {
          ImportedPhotoPreviews.prepareAssets(
              context,
              descriptor,
              name,
              bytes,
              sha,
              () -> whenPublished(receipt, bind),
              () ->
                  Thread.currentThread().isInterrupted()
                      || receipt.isDone() && receipt.getNow(null) == null);
          // Both viewer and publication must be complete. Only enqueue on the publisher thread.
          receipt.thenAccept(
              photo -> {
                if (photo != null)
                  ImportPreparation.enqueue(
                      context,
                      photo.uri(),
                      photo.bytes(),
                      photo.sha(),
                      photo.epoch(),
                      photo.added(),
                      photo.modified(),
                      staged);
              });
        });
    return receipt;
  }

  // If the tile finished first, schedule alias I/O independently when import commits. If the
  // receipt finished first, the worker can bind immediately as soon as its tile is available.
  void whenPublished(
      CompletableFuture<CameraPhotoPublisher.PublishedPhoto> receipt,
      Consumer<CameraPhotoPublisher.PublishedPhoto> bind) {
    Consumer<CameraPhotoPublisher.PublishedPhoto> committed =
        photo -> {
          if (photo != null) bind.accept(photo);
        };
    if (receipt.isDone()) {
      committed.accept(receipt.getNow(null));
    } else {
      receipt.thenAcceptAsync(
          photo -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            committed.accept(photo);
          },
          aliases);
    }
  }

  private void prepare(
      File directory, ParcelFileDescriptor descriptor, long bytes, Preparation preparation) {
    try {
      Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
      if (hasProjectedSpace(availableBytes.applyAsLong(directory), 0)
          && descriptor.getStatSize() == bytes) preparation.run(descriptor);
    } catch (IOException | RuntimeException | OutOfMemoryError failure) {
      logFailure(failure);
    } finally {
      release(descriptor, bytes);
    }
  }

  static boolean hasProjectedSpace(long available, long upcomingWriteBytes) {
    return available >= FREE_SPACE_RESERVE
        && upcomingWriteBytes >= 0
        && upcomingWriteBytes <= available - FREE_SPACE_RESERVE;
  }

  private synchronized boolean reserve(long bytes) {
    if (bytes <= 0 || bytes > maximumBytes - retainedBytes) return false;
    retainedBytes += bytes;
    return true;
  }

  private void release(ParcelFileDescriptor descriptor, long bytes) {
    try {
      if (descriptor != null) descriptor.close();
    } catch (IOException failure) {
      logFailure(failure);
    } finally {
      synchronized (this) {
        retainedBytes -= bytes;
      }
    }
  }

  private static void logFailure(Throwable failure) {
    Log.w(
        "CameraImportPreview", "Preview preparation failed: " + failure.getClass().getSimpleName());
  }
}
