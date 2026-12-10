package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.fail;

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
  void selectsFirstVisibleDestinationWhenNoneIsWritable() {
    var firstVisible = item("3", SETTLING);
    var checked = new ArrayList<String>();
    var selected =
        StagedPhotoTransfer.Attempt.selectPending(
            List.of(
                item("1", ABSENT),
                item("2", ABSENT),
                firstVisible,
                item("4", WRITABLE),
                item("5", SETTLING)),
            volume -> {
              checked.add(volume);
              return false;
            },
            () -> Set.of(SETTLING, WRITABLE));
    assertSame(firstVisible, selected);
    assertEquals(List.of(ABSENT, SETTLING, WRITABLE), checked);
  }

  @Test
  void selectsFirstWritableDestinationBeforeLookingForVisibleCards() {
    var firstWritable = item("2", WRITABLE);
    var selected =
        StagedPhotoTransfer.Attempt.selectPending(
            List.of(item("1", SETTLING), firstWritable, item("3", WRITABLE)),
            WRITABLE::equals,
            () -> fail("A writable destination already exists"));
    assertSame(firstWritable, selected);
  }

  @Test
  void preservesFifoFallbackWhenNoPendingDestinationIsVisible() {
    var oldest = item("1", ABSENT);
    var selected =
        StagedPhotoTransfer.Attempt.selectPending(
            List.of(oldest, item("2", SETTLING)), volume -> false, () -> Set.of(WRITABLE));
    assertSame(oldest, selected);
  }

  @Test
  void skipsVisibleInventoryForASingleDestination() {
    var oldest = item("1", SETTLING);
    var checked = new ArrayList<String>();
    var selected =
        StagedPhotoTransfer.Attempt.selectPending(
            List.of(oldest, item("2", SETTLING)),
            volume -> {
              checked.add(volume);
              return false;
            },
            () -> fail("One destination needs no visibility comparison"));
    assertSame(oldest, selected);
    assertEquals(List.of(SETTLING), checked);
  }

  private static StagedTransfer item(String id, String volume) {
    return new StagedTransfer(id, "source", "source-sha", "uri", "sha", 1, volume, null, "1", 1, 1);
  }
}
