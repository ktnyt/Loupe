package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class E2CatalogReadsTest {
  private static final List<Integer> PARTS = List.of(0, 1, 2, 3, 4, 5, 6, 7, 8);

  @Test
  void limitsReadAheadEvenWhenTheFirstPartIsSlowAndVerifiesInIndexOrder() throws Exception {
    var otherParts = new CountDownLatch(3);
    Set<Integer> started = ConcurrentHashMap.newKeySet();
    var verified = new ArrayList<Integer>();
    var caller = Thread.currentThread();
    E2CatalogReads.inOrder(
        PARTS,
        () -> false,
        part -> {
          assertTrue(started.add(part));
          if (part == 0) assertTrue(otherParts.await(5, TimeUnit.SECONDS));
          else otherParts.countDown();
          return "part-" + part;
        },
        (part, body) -> {
          assertSame(caller, Thread.currentThread());
          if (part == 0) assertEquals(Set.of(0, 1, 2, 3), started);
          assertEquals("part-" + part, body);
          verified.add(part);
        });
    assertEquals(PARTS, verified);
  }

  @Test
  void failedLaterReadInterruptsBlockedFirstReadAndPropagatesOriginalFailure() {
    var entered = new CountDownLatch(1);
    var exited = new AtomicBoolean();
    var failure = new IOException("denied");
    var thrown =
        assertThrows(
            IOException.class,
            () ->
                E2CatalogReads.inOrder(
                    PARTS,
                    () -> false,
                    part -> {
                      if (part == 0) {
                        entered.countDown();
                        try {
                          new CountDownLatch(1).await();
                        } finally {
                          exited.set(true);
                        }
                      }
                      assertTrue(entered.await(5, TimeUnit.SECONDS));
                      if (part == 2) throw failure;
                      return part;
                    },
                    (part, body) -> fail()));
    assertSame(failure, thrown);
    assertTrue(exited.get());
  }

  @Test
  void invalidPartStopsVerificationAndKeepsTheNextWindowClosed() {
    var reads = new AtomicInteger();
    var invalid = new IOException("invalid");
    var thrown =
        assertThrows(
            IOException.class,
            () ->
                E2CatalogReads.inOrder(
                    PARTS,
                    () -> false,
                    part -> {
                      reads.incrementAndGet();
                      return part;
                    },
                    (part, body) -> {
                      assertEquals(0, part);
                      throw invalid;
                    }));
    assertSame(invalid, thrown);
    assertTrue(reads.get() <= 4);
  }

  @Test
  void stopWhileWaitingInterruptsAllActiveReadsBeforeReturning() {
    var stopped = new AtomicBoolean();
    var active = new AtomicInteger();
    assertThrows(
        InterruptedIOException.class,
        () ->
            E2CatalogReads.inOrder(
                PARTS,
                stopped::get,
                part -> {
                  active.incrementAndGet();
                  try {
                    stopped.set(true);
                    new CountDownLatch(1).await();
                    return part;
                  } finally {
                    active.decrementAndGet();
                  }
                },
                (part, body) -> fail()));
    assertTrue(stopped.get());
    assertEquals(0, active.get());
  }

  @Test
  void serialCallersReadOnTheirOwnThreadAndStoppedCallsNeverStart() throws Exception {
    var caller = Thread.currentThread();
    E2CatalogReads.inOrder(
        PARTS, null, part -> Thread.currentThread(), (part, thread) -> assertSame(caller, thread));
    assertThrows(
        InterruptedIOException.class,
        () -> E2CatalogReads.inOrder(List.of(1), () -> true, part -> fail(), (p, v) -> fail()));
  }
}
