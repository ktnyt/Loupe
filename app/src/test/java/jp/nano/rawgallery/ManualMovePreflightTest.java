package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class ManualMovePreflightTest {
  private static PhotoMoveStore.Item item(String id, long bytes, boolean historical) {
    var proof =
        historical
            ? new PhotoMoveStore.ArchiveProof(
                "0".repeat(32), "a".repeat(64), 1, 1, "epoch", "b".repeat(64))
            : null;
    return new PhotoMoveStore.Item(
        id,
        null,
        null,
        null,
        "1",
        bytes,
        null,
        null,
        null,
        PhotoMoveState.QUEUED,
        null,
        proof,
        null,
        null,
        null,
        null,
        null);
  }

  @Test
  void keepsProposalOrderAndOnlyCountsHistoricalReads() throws Exception {
    var first = item("current", 3, false);
    var rejected = item("changed", 11, true);
    var second = item("archive", 7, true);
    var last = item("other", 5, false);
    var observed = new ArrayList<PhotoMove.PreflightProgress>();
    var preflight = new ManualMovePreflight(List.of(first, rejected, second, last), observed::add);
    var reads = new ArrayList<String>();
    preflight.publish(false);
    var accepted =
        preflight.verify(
            () -> false,
            candidate -> {
              reads.add(candidate.source());
              if (candidate == rejected) {
                preflight.read(4);
                throw new IOException();
              }
              preflight.read(7);
            });
    preflight.publish(true);
    assertEquals(List.of("changed", "archive"), reads);
    assertEquals(List.of(first, second, last), accepted);
    assertThrows(UnsupportedOperationException.class, accepted::clear);
    assertEquals(7, preflight.verifiedBytes());
    assertEquals(
        List.of(
            new PhotoMove.PreflightProgress(2, 0, 0, 18, 0, false),
            new PhotoMove.PreflightProgress(2, 0, 0, 18, 4, false),
            new PhotoMove.PreflightProgress(2, 0, 1, 18, 4, false),
            new PhotoMove.PreflightProgress(2, 0, 1, 18, 11, false),
            new PhotoMove.PreflightProgress(2, 1, 1, 18, 11, false),
            new PhotoMove.PreflightProgress(2, 1, 1, 18, 11, true)),
        observed);
  }

  @Test
  void observerFailureCannotRejectOriginalAndProviderFailureOnlyRejectsOne() throws Exception {
    var kept = item("keep", 8, true);
    var preflight =
        new ManualMovePreflight(
            List.of(item("bad", 4, true), kept),
            p -> {
              throw new IllegalStateException();
            });
    assertEquals(
        List.of(kept),
        preflight.verify(
            () -> false,
            candidate -> {
              if (candidate != kept) throw new SecurityException();
              preflight.read(8);
            }));
    assertEquals(1, preflight.rejected());
    assertEquals(1, preflight.successful());
  }

  @Test
  void cancellationDuringOrAfterReadNeverProducesPartialConfirmation() {
    for (boolean interrupt : List.of(true, false)) {
      var cancelled = new AtomicBoolean();
      var preflight =
          new ManualMovePreflight(List.of(item("one", 3, true), item("two", 5, true)), null);
      assertThrows(
          InterruptedIOException.class,
          () ->
              preflight.verify(
                  cancelled::get,
                  candidate -> {
                    assertEquals("one", candidate.source());
                    if (interrupt) throw new InterruptedIOException();
                    cancelled.set(true);
                  }));
      assertEquals(0, preflight.successful());
      assertEquals(0, preflight.rejected());
    }
  }
}
