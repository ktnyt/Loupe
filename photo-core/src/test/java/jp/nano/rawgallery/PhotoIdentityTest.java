package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

final class PhotoIdentityTest {
  @Test
  void archiveInputPreservesHistoricalPathAndNumericFields() {
    assertEquals(
        "BEEF/OM-1/É.JPG:2048:1700000000",
        PhotoIdentity.legacyArchiveInput("BEEF/OM-1/", "É.JPG", 2048, 1_700_000_000L));
    assertEquals("nullnull:0:0", PhotoIdentity.legacyArchiveInput(null, null, 0, 0));
  }

  @Test
  void tagLocationVersionPreservesHistoricalDelimitersAndFieldOrder() {
    assertEquals(
        "content://media/ABCD-1234/file/42\n2048:1700000000:1700000001:123456789",
        PhotoIdentity.tagLocationVersion(
            "content://media/ABCD-1234/file/42",
            2048,
            1_700_000_000L,
            1_700_000_001L,
            123_456_789L));
    assertEquals("null\n0:-1:0:0", PhotoIdentity.tagLocationVersion(null, 0, -1, 0, 0));
  }

  @Test
  void sortTimeUsesCaptureThenPersistedTimeThenModification() {
    assertEquals(12_345, PhotoIdentity.sortTime(12_345, 20_123, 17));
    assertEquals(20_123, PhotoIdentity.sortTime(0, 20_123, 17));
    assertEquals(17_000, PhotoIdentity.sortTime(-1, -2, 17));
    assertEquals(-17_000, PhotoIdentity.sortTime(0, 0, -17));
  }

  @Test
  void legacyBindingRetainsItsKeysAndDefaultsTheSortTimeToZero() {
    var binding = new PhotoIdentity(null, "");
    assertNull(binding.archiveKey());
    assertEquals("", binding.tagSource());
    assertEquals(0, binding.sortTime());
  }
}
