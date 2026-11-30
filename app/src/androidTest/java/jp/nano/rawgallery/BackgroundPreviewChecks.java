package jp.nano.rawgallery;

import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.SystemClock;
import java.io.*;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Holds a background operation open: foreground completion must not depend on its release. */
final class BackgroundPreviewChecks {
  static String run(Context context) throws Exception {
    File source = File.createTempFile("background-check-", ".jpg", context.getCacheDir());
    Bitmap bitmap = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888);
    bitmap.eraseColor(Color.BLUE);
    try (FileOutputStream out = new FileOutputStream(source)) {
      bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out);
    }
    bitmap.recycle();
    byte[] original = Files.readAllBytes(source.toPath());
    PhotoRepository foreground = new PhotoRepository(context);
    PhotoRepository background = new PhotoRepository(context, true);
    PhotoRepository.Photo first = photo(source, 1), concurrent = photo(source, 2);
    ExecutorService workers = Executors.newFixedThreadPool(2);
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    try {
      Future<Boolean> preparing =
          workers.submit(
              () ->
                  background.prepare(
                      first,
                      () -> {
                        entered.countDown();
                        try {
                          if (!release.await(5, TimeUnit.SECONDS))
                            throw new AssertionError("release timeout");
                        } catch (InterruptedException e) {
                          throw new RuntimeException(e);
                        }
                        return false;
                      }));
      if (!entered.await(5, TimeUnit.SECONDS)) throw new AssertionError("background did not start");
      try {
        Future<PhotoRepository.Preview> visible = workers.submit(() -> foreground.preview(first));
        // Deadline detects a dependency, not a performance target. Background is still blocked.
        PhotoRepository.Preview result = visible.get(3, TimeUnit.SECONDS);
        if (!result.file.isFile()) throw new AssertionError("foreground result missing");
        if (preparing.isDone()) throw new AssertionError("background was not held open");
      } finally {
        release.countDown();
      }
      if (!preparing.get(5, TimeUnit.SECONDS))
        throw new AssertionError("background did not finish");
      checkPreparedHitDuringForegroundWork(foreground, first, concurrent, workers);
      PhotoRepository.Preview cached = foreground.preview(first);
      File metadata = new File(cached.file.getPath() + ".json");
      Files.write(
          metadata.toPath(),
          "broken metadata".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
      Bitmap repaired = PhotoRepository.bitmap(foreground.preview(first), 200);
      repaired.recycle();
      checkLargeJpegPrefix(context, foreground, original);

      CountDownLatch together = new CountDownLatch(1);
      Future<?> a =
          workers.submit(
              () -> {
                together.await();
                return foreground.preview(concurrent);
              });
      Future<?> b =
          workers.submit(
              () -> {
                together.await();
                return background.prepare(concurrent, () -> false);
              });
      together.countDown();
      a.get(5, TimeUnit.SECONDS);
      b.get(5, TimeUnit.SECONDS);
      Bitmap decoded = PhotoRepository.bitmap(foreground.preview(concurrent), 200);
      decoded.recycle();
      checkCancellationAtPublication(context, source);
      PhotoRepository.Preview damaged = foreground.preview(first);
      try (FileOutputStream out = new FileOutputStream(damaged.file)) {
        out.write(new byte[] {1, 2, 3});
      }
      boolean rejected = false;
      try {
        PhotoRepository.bitmap(damaged, 200);
      } catch (IOException expected) {
        rejected = true;
      }
      if (!rejected || damaged.file.exists())
        throw new AssertionError("corrupt derived preview retained");
      Bitmap recovered = PhotoRepository.bitmap(foreground.preview(first), 200);
      recovered.recycle();
      // A Preview representing an original must never invalidate its file on decode failure.
      File badOriginal = File.createTempFile("bad-source-check-", ".jpg", context.getCacheDir());
      try {
        try (FileOutputStream out = new FileOutputStream(badOriginal)) {
          out.write(new byte[] {4, 5, 6});
        }
        try {
          PhotoRepository.bitmap(new PhotoRepository.Preview(badOriginal, "", 10, 10, 1), 200);
        } catch (IOException expected) {
        }
        if (!badOriginal.isFile() || badOriginal.length() != 3)
          throw new AssertionError("original invalidated");
      } finally {
        badOriginal.delete();
      }
      if (!Arrays.equals(original, Files.readAllBytes(source.toPath())))
        throw new AssertionError("source changed");
      return "PASS background held open while foreground miss completes, prepared hit while foreground is busy, large JPEG prefix, concurrent publication, cancellation at publish and prune, corrupt derived recovery, original unchanged\n";
    } finally {
      release.countDown();
      workers.shutdownNow();
      workers.awaitTermination(5, TimeUnit.SECONDS);
      source.delete();
      for (PhotoRepository.Photo p : new PhotoRepository.Photo[] {first, concurrent}) {
        String key = PhotoRepository.previewKey(p);
        new File(context.getFilesDir(), "prepared-previews/" + key + ".webp").delete();
        new File(context.getFilesDir(), "prepared-previews/" + key + ".webp.json").delete();
      }
    }
  }

  private static void checkCancellationAtPublication(Context context, File original)
      throws Exception {
    File directory =
        Files.createTempDirectory(context.getCacheDir().toPath(), "publish-cancel-").toFile();
    Context isolated =
        new ContextWrapper(context) {
          @Override
          public Context getApplicationContext() {
            return this;
          }

          @Override
          public File getCacheDir() {
            return directory;
          }

          @Override
          public File getFilesDir() {
            return directory;
          }
        };
    ExecutorService workers = Executors.newSingleThreadExecutor();
    try {
      var background = new PhotoRepository(isolated, true);
      var field = PhotoRepository.class.getDeclaredField("PUBLISH_LOCK");
      field.setAccessible(true);
      Object lock = field.get(null);
      var pending = photo(original, 3);
      String key = PhotoRepository.previewKey(pending);
      File sources = new File(directory, "preview-preparation-source");
      File publishDir = new File(directory, "prepared-previews");
      var stopped = new AtomicBoolean();
      var ready = new CountDownLatch(1);
      var continueToLock = new CountDownLatch(1);
      var writer = new AtomicReference<Thread>();
      Future<Boolean> publication =
          workers.submit(
              () -> {
                writer.set(Thread.currentThread());
                return background.prepare(
                    pending,
                    () -> {
                      if (stopped.get()) return true;
                      if (!Thread.holdsLock(lock)
                          && ready.getCount() != 0
                          && new File(sources, key + ".jpg").isFile()
                          && new File(sources, key + ".json").isFile()
                          && hasCompactPart(sources, false)
                          && hasCompactPart(sources, true)) {
                        ready.countDown();
                        awaitGate(continueToLock);
                      }
                      return false;
                    });
              });
      try {
        awaitGate(ready);
        synchronized (lock) {
          continueToLock.countDown();
          awaitPublishWait(writer, "compact");
          stopped.set(true);
        }
      } finally {
        continueToLock.countDown();
      }
      boolean refusedPublication =
          !publication.get(5, TimeUnit.SECONDS)
              && !new File(publishDir, key + ".webp").exists()
              && !new File(publishDir, key + ".webp.json").exists()
              && !hasCompactPart(sources, false)
              && !hasCompactPart(sources, true);

      var published = background.preview(photo(original, 4));
      File metadata = new File(published.file.getPath() + ".json");
      byte[] previousImage = Files.readAllBytes(published.file.toPath());
      byte[] previousMetadata = Files.readAllBytes(metadata.toPath());
      var cancelPrune = new AtomicBoolean();
      var pruner = new AtomicReference<Thread>();
      Future<?> pruning;
      synchronized (lock) {
        pruning =
            workers.submit(
                () -> {
                  pruner.set(Thread.currentThread());
                  background.prunePrepared(Set.of(key), cancelPrune::get);
                });
        awaitPublishWait(pruner, "prunePrepared");
        cancelPrune.set(true);
      }
      pruning.get(5, TimeUnit.SECONDS);
      boolean preservedPrune =
          published.file.isFile()
              && metadata.isFile()
              && Arrays.equals(previousImage, Files.readAllBytes(published.file.toPath()))
              && Arrays.equals(previousMetadata, Files.readAllBytes(metadata.toPath()));
      checkCancellationResults(refusedPublication, preservedPrune);
    } finally {
      workers.shutdownNow();
      if (!workers.awaitTermination(5, TimeUnit.SECONDS))
        throw new AssertionError("publication fixture worker did not finish");
      try (var files = Files.walk(directory.toPath())) {
        for (var file : files.sorted(Comparator.reverseOrder()).toList())
          Files.deleteIfExists(file);
      }
    }
  }

  private static void checkCancellationResults(boolean refusedPublication, boolean preservedPrune) {
    if (!refusedPublication && !preservedPrune)
      throw new AssertionError("cancelled writer published and cancelled prune deleted a pair");
    if (!refusedPublication) throw new AssertionError("cancelled writer published");
    if (!preservedPrune) throw new AssertionError("cancelled prune deleted a pair");
  }

  /** The isolated caller owns the only compact in this source directory. */
  static boolean hasCompactPart(File sources, boolean metadata) {
    File[] parts =
        sources.listFiles(
            (directory, name) ->
                name.endsWith(".part")
                    && (metadata
                        ? name.startsWith("compact-meta-")
                        : name.startsWith("compact-") && !name.startsWith("compact-meta-")));
    return parts != null
        && Arrays.stream(parts).anyMatch(file -> file.isFile() && file.length() > 0);
  }

  private static void awaitGate(CountDownLatch latch) {
    try {
      if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("publish latch timed out");
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw new AssertionError("publish latch interrupted", stopped);
    }
  }

  private static void awaitPublishWait(AtomicReference<Thread> worker, String method)
      throws InterruptedException {
    long deadline = SystemClock.uptimeMillis() + 5000;
    while (SystemClock.uptimeMillis() < deadline) {
      Thread thread = worker.get();
      if (thread != null
          && thread.getState() == Thread.State.BLOCKED
          && Arrays.stream(thread.getStackTrace())
              .anyMatch(
                  frame ->
                      PhotoRepository.class.getName().equals(frame.getClassName())
                          && method.equals(frame.getMethodName()))) return;
      Thread.sleep(5);
    }
    throw new AssertionError("worker did not reach the publication monitor");
  }

  private static void checkPreparedHitDuringForegroundWork(
      PhotoRepository repository,
      PhotoRepository.Photo prepared,
      PhotoRepository.Photo waitingPhoto,
      ExecutorService workers)
      throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var waiting =
        workers.submit(
            () ->
                repository.prepare(
                    waitingPhoto,
                    () -> {
                      entered.countDown();
                      try {
                        if (!release.await(5, TimeUnit.SECONDS))
                          throw new AssertionError("foreground gate timeout");
                      } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(error);
                      }
                      return true;
                    }));
    try {
      if (!entered.await(5, TimeUnit.SECONDS))
        throw new AssertionError("foreground gate not entered");
      var hit = workers.submit(() -> repository.preview(prepared));
      if (!hit.get(3, TimeUnit.SECONDS).file.isFile() || waiting.isDone())
        throw new AssertionError("prepared hit depended on foreground generation");
    } finally {
      release.countDown();
    }
    if (waiting.get(5, TimeUnit.SECONDS)) throw new AssertionError("cancelled probe published");
  }

  private static void checkLargeJpegPrefix(Context context, PhotoRepository repository, byte[] jpeg)
      throws Exception {
    File padded = File.createTempFile("jpeg-large-prefix-", ".jpg", context.getCacheDir());
    PhotoRepository.Photo photo = null;
    try {
      try (var out = new DataOutputStream(new FileOutputStream(padded))) {
        out.write(jpeg, 0, 2);
        for (int segment = 0; segment < 2; segment++) {
          out.writeShort(0xffef);
          out.writeShort(40002);
          out.write(new byte[40000]);
        }
        out.write(jpeg, 2, jpeg.length - 2);
      }
      photo = photo(padded, 1);
      byte[] before = Files.readAllBytes(padded.toPath());
      Bitmap decoded = PhotoRepository.bitmap(repository.preview(photo), 200);
      decoded.recycle();
      if (!Arrays.equals(before, Files.readAllBytes(padded.toPath())))
        throw new AssertionError("JPEG reopening modified its source");
    } finally {
      if (photo != null) repository.removePreparedPreview(photo);
      padded.delete();
    }
  }

  private static PhotoRepository.Photo photo(File f, long version) {
    return new PhotoRepository.Photo(Uri.fromFile(f), "synthetic.jpg", "", f.length(), version, 0);
  }
}
