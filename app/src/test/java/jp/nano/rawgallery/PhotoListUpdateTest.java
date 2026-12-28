package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

final class PhotoListUpdateTest {
  private final List<Integer> open = List.of(0, 1);
  private final BooleanSupplier noRead = () -> fail("unexpected preference read");

  @Test
  void obsoleteReadCannotScheduleWork() {
    assertEquals(PhotoListUpdate.DISCARD, PhotoListUpdate.decide(false, open, null, true, noRead));
    assertEquals(PhotoListUpdate.DISCARD, PhotoListUpdate.decide(false, null, null, false, noRead));
  }

  @Test
  void ordinaryListDoesNotDependOnBurstSettings() {
    assertEquals(PhotoListUpdate.APPLY, PhotoListUpdate.decide(true, null, null, false, noRead));
  }

  @Test
  void replacedBindingRetriesEvenWithEqualIndices() {
    assertEquals(
        PhotoListUpdate.RETRY_PENDING,
        PhotoListUpdate.decide(true, open, new ArrayList<>(open), true, noRead));
    assertEquals(
        PhotoListUpdate.RETRY_PENDING, PhotoListUpdate.decide(true, open, null, false, noRead));
  }

  @Test
  void updateOnlyChangedFramesOfCurrentBurstWithCurrentGap() {
    assertEquals(
        PhotoListUpdate.KEEP_FOR_PARENT, PhotoListUpdate.decide(true, open, open, false, noRead));
    assertEquals(
        PhotoListUpdate.KEEP_FOR_PARENT,
        PhotoListUpdate.decide(true, open, open, true, () -> false));
    assertEquals(PhotoListUpdate.APPLY, PhotoListUpdate.decide(true, open, open, true, () -> true));
  }
}
