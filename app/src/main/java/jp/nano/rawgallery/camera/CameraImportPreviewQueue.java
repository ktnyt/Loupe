package jp.nano.rawgallery.camera;

import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.StatFs;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/** A single best-effort preview worker shared by all camera imports. */
final class CameraImportPreviewQueue {
  static final CameraImportPreviewQueue SHARED =
      new CameraImportPreviewQueue(32, CameraImportFile.MAX_BYTES);

  @FunctionalInterface
  interface Preparation {
    void run(ParcelFileDescriptor descriptor) throws IOException;
  }

  private final ThreadPoolExecutor worker;
  private final long maximumBytes;
  private final Predicate<File> hasSpace;
  private long retainedBytes;

  CameraImportPreviewQueue(int waitingJobs, long maximumBytes) {
    this(
        waitingJobs,
        maximumBytes,
        dir -> new StatFs(dir.getPath()).getAvailableBytes() >= (1L << 30));
  }

  CameraImportPreviewQueue(int waitingJobs, long maximumBytes, Predicate<File> hasSpace) {
    this.hasSpace = hasSpace;
    this.maximumBytes = maximumBytes;
    worker =
        new ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(waitingJobs),
            work -> new Thread(work, "CameraImportPreview"));
  }

  void submit(File verifiedCopy, long bytes, Preparation preparation) {
    if (!reserve(bytes)) return;
    ParcelFileDescriptor descriptor = null;
    boolean queued = false;
    try {
      // The worker can still read this inode after import unlinks its temporary copy or transfer
      // moves the MediaStore photo. Closing the FD releases the remaining disk blocks.
      File directory = verifiedCopy.getParentFile();
      if (!hasSpace.test(directory)) return;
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

  private void prepare(
      File directory, ParcelFileDescriptor descriptor, long bytes, Preparation preparation) {
    try {
      Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
      if (hasSpace.test(directory) && descriptor.getStatSize() == bytes)
        preparation.run(descriptor);
    } catch (IOException | RuntimeException | OutOfMemoryError failure) {
      logFailure(failure);
    } finally {
      release(descriptor, bytes);
    }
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
