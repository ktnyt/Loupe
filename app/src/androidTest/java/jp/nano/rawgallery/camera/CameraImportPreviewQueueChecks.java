package jp.nano.rawgallery.camera;

import android.content.Context;
import android.net.Uri;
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
    checkProjectedSpace();
    var space = new AtomicBoolean(true);
    var queue = new CameraImportPreviewQueue(1, 13, dir -> space.get() ? Long.MAX_VALUE : 0);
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
      checkWithoutBacklog(context, cameraBytes);
      checkPublicationRendezvous(context, cameraBytes);
      return "PASS camera preview queue: asynchronous, background priority, unlinked input, byte"
                 + " limit, queue limit, projected space, zero backlog, and verified publication"
                 + " rendezvous\n";
    } finally {
      releaseFirst.countDown();
      releaseSecond.countDown();
    }
  }

  private static void checkProjectedSpace() {
    long reserve = 1L << 30;
    long upcoming = 48L << 20;
    if (!CameraImportPreviewQueue.hasProjectedSpace(reserve + upcoming, upcoming)
        || CameraImportPreviewQueue.hasProjectedSpace(reserve + upcoming - 1, upcoming)
        || !CameraImportPreviewQueue.hasProjectedSpace(reserve, 0)
        || CameraImportPreviewQueue.hasProjectedSpace(reserve - 1, 0)
        || CameraImportPreviewQueue.hasProjectedSpace(Long.MAX_VALUE, Long.MAX_VALUE))
      throw new AssertionError("Incorrect space reservation for a projected original write");
  }

  private static void checkPublicationRendezvous(Context context, byte[] cameraBytes)
      throws Exception {
    var queue = new CameraImportPreviewQueue(1, cameraBytes.length, dir -> Long.MAX_VALUE);
    var proof =
        new CameraPhotoPublisher.PublishedPhoto(
            Uri.parse("content://media/external_primary/images/media/1"),
            cameraBytes.length,
            "0".repeat(64),
            "test-epoch",
            1,
            2);
    var failed = new CompletableFuture<CameraPhotoPublisher.PublishedPhoto>();
    var pending = new CompletableFuture<CameraPhotoPublisher.PublishedPhoto>();
    var failedBound = new AtomicBoolean();
    var pendingBound = new CompletableFuture<Thread>();
    var registered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try {
      submit(
          context,
          queue,
          cameraBytes,
          descriptor -> {
            queue.whenPublished(failed, result -> failedBound.set(true));
            queue.whenPublished(
                pending,
                result -> {
                  if (proof.equals(result)) pendingBound.complete(Thread.currentThread());
                });
            registered.countDown();
            await(release);
          });
      if (!registered.await(5, TimeUnit.SECONDS)) throw new AssertionError("Tile did not register");
      if (pendingBound.isDone()) throw new AssertionError("Tile bound before receipt");
      failed.complete(null);
      pending.complete(proof);
      if (pendingBound.get(5, TimeUnit.SECONDS) == Thread.currentThread())
        throw new AssertionError("Alias ran on the publication thread");
      if (failedBound.get()) throw new AssertionError("Failed import exposed an alias");
    } finally {
      release.countDown();
    }
  }

  private static void checkWithoutBacklog(Context context, byte[] cameraBytes) throws Exception {
    var queue = new CameraImportPreviewQueue(0, cameraBytes.length * 2L, dir -> Long.MAX_VALUE);
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var queuedWhileBusy = new AtomicBoolean();
    try {
      submit(
          context,
          queue,
          cameraBytes,
          descriptor -> {
            started.countDown();
            await(release);
          });
      if (!started.await(5, TimeUnit.SECONDS)) throw new AssertionError("Worker did not start");
      submit(context, queue, cameraBytes, descriptor -> queuedWhileBusy.set(true));
    } finally {
      release.countDown();
    }

    var processedAfterRelease = new CompletableFuture<byte[]>();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!processedAfterRelease.isDone() && System.nanoTime() < deadline) {
      submit(
          context,
          queue,
          cameraBytes,
          descriptor -> read(descriptor, cameraBytes.length, processedAfterRelease));
      Thread.sleep(10);
    }
    if (!Arrays.equals(cameraBytes, processedAfterRelease.getNow(null)))
      throw new AssertionError("Idle worker could not accept a new copy");
    if (queuedWhileBusy.get())
      throw new AssertionError("Zero-backlog worker retained a waiting copy");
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
