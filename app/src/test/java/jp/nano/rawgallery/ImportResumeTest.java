package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

class ImportResumeTest {
  @Test
  void existingRequestTakesPrecedenceOverNewIntent() {
    BooleanSupplier unused = () -> fail("must not inspect attachment");
    assertEquals(ImportResume.USB, ImportResume.next(true, false, true, true, false, unused));
    assertEquals(ImportResume.USB, ImportResume.next(false, true, false, true, false, unused));
    assertEquals(ImportResume.SD, ImportResume.next(false, true, true, true, false, unused));
    assertEquals(
        ImportResume.QUICK_INTENT, ImportResume.next(false, false, false, false, true, unused));
    assertEquals(
        ImportResume.ATTACHED_SD, ImportResume.next(false, false, false, false, false, () -> true));
    assertEquals(
        ImportResume.QUICK_INTENT,
        ImportResume.next(false, false, false, false, false, () -> false));
  }
}
