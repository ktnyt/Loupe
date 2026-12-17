package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class VolumeUuidTest {
  @Test
  void aliasesUseTheSameKeyButOnlyValidUuidsMayIdentifyRegisteredCards() {
    assertEquals("abcd-0012", VolumeUuid.normalize("ABCD0012"));
    assertEquals(VolumeUuid.key("ABCD-0012"), VolumeUuid.key("abcd0012"));
    assertEquals(
        "12345678-1234-1234-1234-abcdef012345",
        VolumeUuid.normalize("12345678-1234-1234-1234-ABCDEF012345"));
    assertNull(VolumeUuid.normalize(null));
    assertNull(VolumeUuid.normalize("ABCD/0012"));
    assertNull(VolumeUuid.normalize("external_primary"));
    assertEquals("external_primary", VolumeUuid.key("EXTERNAL_PRIMARY"));
  }
}
