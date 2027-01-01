package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class E2SpaceTest {
  @Test
  void protectsUnknownCaptureRecentCaptureAndRecentImports() {
    long now = 500 * SyncPolicy.DAY;
    long old = now - 30 * SyncPolicy.DAY;
    assertTrue(E2Space.old(old, old, now, 30));
    assertFalse(E2Space.old(old, old + 1, now, 30));
    assertFalse(E2Space.old(old + 1, old, now, 30));
    assertFalse(E2Space.old(0, old, now, 30));
    assertFalse(E2Space.old(old, 0, now, 30));
    assertFalse(E2Space.old(now + 1, old, now, 30));
  }
}
