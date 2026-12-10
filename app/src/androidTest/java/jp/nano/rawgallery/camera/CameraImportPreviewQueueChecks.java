package jp.nano.rawgallery.camera;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exercises the local copy ownership and bounded hand-off used by camera publication. */
public final class CameraImportPreviewQueueChecks {
  private CameraImportPreviewQueueChecks() {}

  public static String run(Context context) throws Exception {
    var space = new AtomicBoolean(true);
    var queue = new CameraImportPreviewQueue(1, 13, dir -> space.get());
    byte[] cameraBytes = {1, 2, 3, 4, 5, 6};
    var firstStarted = new CompletableFuture<ParcelFileDescriptor>();
    var secondStarted = new CompletableFuture<ParcelFileDescriptor>();
    var firstRead = new CompletableFuture<byte[]>();
    var secondRead = new CompletableFuture<byte[]>();
    var thirdRead = new CompletableFuture<byte[]>();
    var releaseFirst = new CountDownLatch(1);
    var releaseSecond = new CountDownLatch(1);
    var rejectedRan = new AtomicBoolean();
    try {
      submit(
          context,
          queue,
          cameraBytes,
          descriptor -> {
            firstStarted.complete(descriptor);
            await(releaseFirst);
            read(descriptor, cameraBytes.length, firstRead);
          });
      var first = firstStarted.get(5, TimeUnit.SECONDS);
      space.set(false);
      submit(context, queue, cameraBytes, descriptor -> rejectedRan.set(true));
      space.set(true);
      submit(context, queue, new byte[8], descriptor -> rejectedRan.set(true));
      submit(
          context,
          queue,
          cameraBytes,
          descriptor -> {
            secondStarted.complete(descriptor);
            await(releaseSecond);
            read(descriptor, cameraBytes.length, secondRead);
          });
      submit(context, queue, new byte[1], descriptor -> rejectedRan.set(true));
      releaseFirst.countDown();
      var second = secondStarted.get(5, TimeUnit.SECONDS);
      if (first.getFileDescriptor().valid()) throw new AssertionError("First FD stayed open");
      submit(
          context,
          queue,
          cameraBytes,
          descriptor -> read(descriptor, cameraBytes.length, thirdRead));
      releaseSecond.countDown();
      for (var result : Arrays.asList(firstRead, secondRead, thirdRead)) {
        if (!Arrays.equals(cameraBytes, result.get(5, TimeUnit.SECONDS)))
          throw new AssertionError("Worker did not read the verified camera copy");
      }
      if (second.getFileDescriptor().valid()) throw new AssertionError("Second FD stayed open");
      if (rejectedRan.get()) throw new AssertionError("Worker exceeded queue capacity");
      return "PASS camera preview queue: asynchronous, background priority, unlinked input, byte"
          + " limit and queue limit\n";
    } finally {
      releaseFirst.countDown();
      releaseSecond.countDown();
    }
  }

  private static void submit(
      Context context,
      CameraImportPreviewQueue queue,
      byte[] bytes,
      CameraImportPreviewQueue.Preparation preparation)
      throws IOException {
    var file = new CameraImportFile("fixture", "fixture.JPG", bytes.length, "stamp", 0);
    File path;
    try (var prepared =
        CameraImportCopy.prepare(
            context.getCacheDir(), file, out -> out.write(bytes), () -> false)) {
      path = prepared.file;
      queue.submit(path, prepared.bytes, preparation);
    }
    if (path.exists()) throw new AssertionError("Import left its original copy linked");
  }

  private static void await(CountDownLatch release) throws IOException {
    try {
      if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("Worker release timed out");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IOException(interrupted);
    }
  }

  private static void read(
      ParcelFileDescriptor descriptor, int length, CompletableFuture<byte[]> result) {
    try {
      if (Process.getThreadPriority(Process.myTid()) < Process.THREAD_PRIORITY_BACKGROUND)
        throw new IOException("Preview worker was not at background priority");
      byte[] actual = new byte[length];
      if (Os.pread(descriptor.getFileDescriptor(), actual, 0, length, 0) != length)
        throw new IOException("Unlinked source read was incomplete");
      result.complete(actual);
    } catch (IOException | ErrnoException failure) {
      result.completeExceptionally(failure);
    }
  }
}
