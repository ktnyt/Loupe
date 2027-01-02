package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(10)
class E2SpaceDownloadsTest {
  private static final List<Integer> ITEMS = List.of(1, 2, 3, 4, 5);
  @TempDir Path root;

  private File original(String source) throws IOException {
    var folder = Files.createDirectory(root.resolve(source));
    return Files.createFile(folder.resolve("original")).toFile();
  }

  @AfterEach
  void allDownloadsDiscarded() throws IOException {
    try (var paths = Files.list(root)) {
      assertEquals(List.of(), paths.toList());
    }
  }

  @Test
  void limitsReadAheadAndVerifiesEachSourceAndFileInSelectionOrder() throws Exception {
    var caller = Thread.currentThread();
    var prepared = new ArrayList<Integer>();
    var verified = new ArrayList<Integer>();
    var thirdReady = new CountDownLatch(1);
    var secondReady = new CountDownLatch(1);
    var results =
        E2SpaceDownloads.inOrder(
            ITEMS,
            () -> false,
            item -> {
              assertSame(caller, Thread.currentThread());
              prepared.add(item);
              return "source-" + item;
            },
            source -> {
              if (source.equals("source-1")) assertTrue(secondReady.await(5, TimeUnit.SECONDS));
              if (source.equals("source-2")) assertTrue(thirdReady.await(5, TimeUnit.SECONDS));
              var file = original(source);
              if (source.equals("source-3")) thirdReady.countDown();
              if (source.equals("source-2")) secondReady.countDown();
              return file;
            },
            (source, file, ordinal) -> {
              assertSame(caller, Thread.currentThread());
              if (ordinal == 1) assertEquals(List.of(1, 2, 3), prepared);
              assertEquals("source-" + ordinal, source);
              assertEquals(root.resolve(source).resolve("original"), file.toPath());
              assertTrue(file.isFile());
              verified.add(ordinal);
              return source;
            });
    assertEquals(ITEMS, prepared);
    assertEquals(ITEMS, verified);
    assertEquals(List.of("source-1", "source-2", "source-3", "source-4", "source-5"), results);
  }

  @Test
  void laterFailureInterruptsFirstDownloadAndDiscardsItsLateFile() {
    var started = new CountDownLatch(1);
    var exited = new AtomicBoolean();
    var failure = new IOException("denied");
    var thrown =
        assertThrows(
            IOException.class,
            () ->
                E2SpaceDownloads.inOrder(
                    ITEMS,
                    () -> false,
                    item -> item,
                    item -> {
                      if (item == 1) {
                        started.countDown();
                        try {
                          return finishAfterInterrupt(item);
                        } finally {
                          exited.set(true);
                        }
                      }
                      assertTrue(started.await(5, TimeUnit.SECONDS));
                      if (item == 2) throw failure;
                      return original(item.toString());
                    },
                    (source, file, ordinal) -> fail()));
    assertSame(failure, thrown);
    assertTrue(exited.get());
  }

  @Test
  void mismatchDiscardsCurrentAndPendingFilesWithoutOpeningAnotherSlot() {
    var ready = new CountDownLatch(3);
    var mismatch = new IOException("changed");
    var prepared = new ArrayList<Integer>();
    var thrown =
        assertThrows(
            IOException.class,
            () ->
                E2SpaceDownloads.inOrder(
                    ITEMS,
                    () -> false,
                    item -> {
                      prepared.add(item);
                      return item;
                    },
                    item -> {
                      var file = original(item.toString());
                      ready.countDown();
                      if (item == 1) assertTrue(ready.await(5, TimeUnit.SECONDS));
                      return file;
                    },
                    (source, file, ordinal) -> {
                      assertEquals(1, ordinal);
                      throw mismatch;
                    }));
    assertSame(mismatch, thrown);
    assertEquals(List.of(1, 2, 3), prepared);
  }

  @Test
  void preparationFailureDiscardsAlreadyStartedDownload() {
    var ready = new CountDownLatch(1);
    var failure = new IOException("missing");
    var thrown =
        assertThrows(
            IOException.class,
            () ->
                E2SpaceDownloads.inOrder(
                    ITEMS,
                    () -> false,
                    item -> {
                      if (item == 2) {
                        assertTrue(ready.await(5, TimeUnit.SECONDS));
                        throw failure;
                      }
                      return item;
                    },
                    item -> {
                      var file = original(item.toString());
                      ready.countDown();
                      return file;
                    },
                    (source, file, ordinal) -> fail()));
    assertSame(failure, thrown);
  }

  @Test
  void stopWhileWaitingDrainsAllDownloadsIncludingFilesReturnedAfterInterrupt() {
    var entered = new CountDownLatch(3);
    var exited = new AtomicInteger();
    assertThrows(
        InterruptedIOException.class,
        () ->
            E2SpaceDownloads.inOrder(
                ITEMS,
                () -> entered.getCount() == 0,
                item -> item,
                item -> {
                  entered.countDown();
                  try {
                    return finishAfterInterrupt(item);
                  } finally {
                    exited.incrementAndGet();
                  }
                },
                (source, file, ordinal) -> fail()));
    assertEquals(3, exited.get());
  }

  @Test
  void newReviewCannotStartWhileCancelledDownloadsAreStillDraining() throws Exception {
    var draining = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var started = new AtomicBoolean();
    var previous =
        new FutureTask<>(
            () -> {
              assertThrows(
                  InterruptedIOException.class,
                  () ->
                      E2SpaceDownloads.inOrder(
                          List.of(1),
                          started::get,
                          item -> item,
                          item -> {
                            started.set(true);
                            try {
                              new CountDownLatch(1).await(5, TimeUnit.SECONDS);
                              return fail("old transfer not cancelled");
                            } catch (InterruptedException expected) {
                              draining.countDown();
                              assertTrue(release.await(5, TimeUnit.SECONDS));
                              return original("old");
                            }
                          },
                          (item, file, n) -> fail()));
              return null;
            });
    new Thread(previous).start();
    try {
      assertTrue(draining.await(5, TimeUnit.SECONDS));
      var probes = new AtomicInteger();
      assertThrows(
          InterruptedIOException.class,
          () ->
              E2SpaceDownloads.inOrder(
                  List.of(1),
                  () -> probes.incrementAndGet() >= 5,
                  item -> fail("cannot bind during drain"),
                  item -> fail(),
                  (item, file, n) -> fail()));
    } finally {
      release.countDown();
      previous.get(5, TimeUnit.SECONDS);
    }
    assertEquals(
        List.of(1),
        E2SpaceDownloads.inOrder(
            List.of(1), () -> false, item -> item, item -> original("new"), (item, file, n) -> n));
  }

  private File finishAfterInterrupt(int item) throws IOException {
    try {
      new CountDownLatch(1).await(5, TimeUnit.SECONDS);
      return fail("download was not interrupted");
    } catch (InterruptedException expected) {
      return original(Integer.toString(item));
    }
  }
}
