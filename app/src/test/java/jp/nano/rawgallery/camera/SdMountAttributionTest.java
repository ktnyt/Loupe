package jp.nano.rawgallery.camera;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import jp.nano.rawgallery.camera.SdUsbReprobe.MountCycle;
import jp.nano.rawgallery.camera.SdUsbReprobe.Reader;
import jp.nano.rawgallery.camera.SdUsbReprobe.Snapshot;
import org.junit.jupiter.api.Test;

class SdMountAttributionTest {
  private static final Snapshot INITIAL =
      new Snapshot(new Reader("usb-test", 14, 8644, 45152, 0), "abcd-1234", List.of(), true);

  @Test
  void destinationChangesEndUnpinnedSuppression() {
    SdMountAttribution.track(() -> INITIAL, new MountCycle(INITIAL), false);
    assertTrue(SdMountAttribution.suppressAutomaticMount("1234-5678", "ABCD1234"));
    assertFalse(SdMountAttribution.suppressAutomaticMount("1234-5678", "0000-1111"));
    assertFalse(SdMountAttribution.suppressAutomaticMount("1234-5678", "ABCD1234"));
  }

  @Test
  void expiredObservationCannotClearAReplacementCycle() {
    var clock = new AtomicLong(1);
    var replacement = new MountCycle(INITIAL, "1234-5678", clock::get, 5);
    SdMountAttribution.track(
        () -> {
          SdMountAttribution.track(() -> INITIAL, replacement, true);
          return Snapshot.unobserved("0000-1111");
        },
        new MountCycle(INITIAL),
        false);
    SdMountAttribution.observeMountCycle(false, null);
    assertTrue(SdMountAttribution.suppressAutomaticMount("1234-5678", "0000-1111"));
    clock.set(5);
    assertFalse(SdMountAttribution.suppressAutomaticMount("1234-5678", "0000-1111"));
  }
}
