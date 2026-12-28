package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import jp.nano.rawgallery.camera.CameraImportLedger.StagedTransfer;
import org.junit.jupiter.api.Test;

class StagedPhotoTransferSelectionTest {
  private static final String ABSENT = "aa00-bb11";
  private static final String SETTLING = "cc22-dd33";
  private static final String WRITABLE = "ee44-ff55";

  @Test
  void knownMountOnlyWakesItsOwnQueueWithoutProbing() {
    var queue = List.of(item("1", SETTLING), item("2", WRITABLE));
    assertTrue(StagedTransferQueue.matchesMount(queue, "EE44-FF55", v -> fail("known volume")));
    assertFalse(StagedTransferQueue.matchesMount(queue, ABSENT, v -> fail("wrong volume")));
    assertTrue(StagedTransferQueue.matchesMount(queue, null, WRITABLE::equals));
    assertFalse(StagedTransferQueue.matchesMount(queue, null, v -> false));
  }

  @Test
  void selectsFirstVisibleDestinationWhenNoneIsWritable() throws IOException {
    var firstVisible = item("3", SETTLING);
    var checked = new ArrayList<String>();
    var selected =
        StagedTransferQueue.next(
            List.of(
                item("1", ABSENT),
                item("2", ABSENT),
                firstVisible,
                item("4", WRITABLE),
                item("5", SETTLING)),
            null,
            volume -> {
              checked.add(volume);
              return false;
            },
            () -> Set.of(SETTLING, WRITABLE));
    assertSame(firstVisible, selected.orElseThrow());
    assertEquals(List.of(ABSENT, SETTLING, WRITABLE), checked);
  }

  @Test
  void selectsFirstWritableDestinationBeforeLookingForVisibleCards() throws IOException {
    var firstWritable = item("2", WRITABLE);
    var selected =
        StagedTransferQueue.next(
            List.of(item("1", SETTLING), firstWritable, item("3", WRITABLE)),
            null,
            WRITABLE::equals,
            () -> fail("A writable destination already exists"));
    assertSame(firstWritable, selected.orElseThrow());
  }

  @Test
  void preservesFifoFallbackWhenNoPendingDestinationIsVisible() throws IOException {
    var oldest = item("1", ABSENT);
    var selected =
        StagedTransferQueue.next(
            List.of(oldest, item("2", SETTLING)), null, volume -> false, () -> Set.of(WRITABLE));
    assertSame(oldest, selected.orElseThrow());
  }

  @Test
  void skipsVisibleInventoryForASingleDestination() throws IOException {
    var oldest = item("1", SETTLING);
    var checked = new ArrayList<String>();
    var selected =
        StagedTransferQueue.next(
            List.of(oldest, item("2", SETTLING)),
            null,
            volume -> {
              checked.add(volume);
              return false;
            },
            () -> fail("One destination needs no visibility comparison"));
    assertSame(oldest, selected.orElseThrow());
    assertEquals(List.of(SETTLING), checked);
  }

  @Test
  void resumesTheExactReceiptEvenWhenAnotherDestinationIsWritable() throws IOException {
    var active = item("2", ABSENT);
    var pending = List.of(item("1", WRITABLE), active, item("3", ABSENT));
    assertSame(
        active, StagedTransferQueue.next(pending, "2", v -> fail(), () -> fail()).orElseThrow());
    assertSame(active, StagedTransferQueue.receipt(pending, "2").orElseThrow());
  }

  @Test
  void missingReceiptIsSafeOnlyAfterCompletion() {
    for (var pending : List.of(List.<StagedTransfer>of(), List.of(item("1", WRITABLE)))) {
      assertTrue(StagedTransferQueue.receipt(pending, "2").isEmpty());
      assertThrows(
          IOException.class,
          () -> StagedTransferQueue.next(pending, "2", v -> fail(), () -> fail()));
    }
  }

  @Test
  void emptyQueueNeedsNoStorageQueries() throws IOException {
    assertTrue(StagedTransferQueue.next(List.of(), null, v -> fail(), () -> fail()).isEmpty());
  }

  private static StagedTransfer item(String id, String volume) {
    return new StagedTransfer(id, "source", "source-sha", "uri", "sha", 1, volume, null, "1", 1, 1);
  }
}
