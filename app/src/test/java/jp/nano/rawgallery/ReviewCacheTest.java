package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.List;
import jp.nano.rawgallery.ReviewCache.Result;
import org.junit.jupiter.api.Test;

class ReviewCacheTest {
  @Test
  void singlesIncludeClearFramesButCannotStandInForBurstAnalysis() {
    var reasons = PhotoQuality.Reason.values();
    for (int i = -1; i < reasons.length; i++) {
      var quality = i == -1 ? null : reasons[i];
      var restored = ReviewCache.decode(ReviewCache.encode(new Result(quality, null)));
      assertEquals(quality, restored.quality());
      assertTrue(restored.covers(false));
      assertFalse(restored.covers(true));
    }
  }

  @Test
  void restoredMeasurementsSupportFreshComparisonsAndKeepUncertainty() {
    byte[] scene = new byte[BurstReview.SCENE_BYTES];
    for (int i = 0; i < scene.length; i++) scene[i] = (byte) (i * 7);
    var box = new BurstReview.Box(.5f, .5f, .4f, .5f);
    var first = new BurstReview.Frame(scene, 1.5f, box, false, 23, 14, 12, .52f, .4f, 50);
    var next = new BurstReview.Frame(scene, 1.5f, box, false, 23, 14, 12, .52f, .4f, 10);
    var pair = List.of(restore(first), restore(next));
    assertEquals(BurstReview.groups(List.of(first, next)), BurstReview.groups(pair));
    assertTrue(BurstReview.groups(pair).get(0).reasons().get(1).contains("目"));
    assertTrue(BurstReview.groups(List.of(pair.get(1))).isEmpty());
    for (float[] bird : new float[][] {null, new float[0]}) {
      var frame = BurstReview.analyze(new int[32 * 32], 32, 32, bird);
      assertEquals(bird != null, restore(frame).absent());
    }
    assertNull(restore(BurstReview.analyze(new int[10], 1, 10, null)).scene());
  }

  private static BurstReview.Frame restore(BurstReview.Frame frame) {
    var result = new Result(PhotoQuality.Reason.BLUR, frame);
    var restored = ReviewCache.decode(ReviewCache.encode(result));
    assertTrue(restored.covers(true));
    assertEquals(PhotoQuality.Reason.BLUR, restored.quality());
    assertArrayEquals(frame.scene(), restored.frame().scene());
    assertEquals(frame.box(), restored.frame().box());
    assertEquals(frame.eyeX(), restored.frame().eyeX());
    assertEquals(frame.eyeY(), restored.frame().eyeY());
    return restored.frame();
  }

  @Test
  void damagedMeasurementsAreMisses() {
    var frame = BurstReview.analyze(new int[32 * 32], 32, 32, new float[0]);
    byte[] bytes = ReviewCache.encode(new Result(PhotoQuality.Reason.DARK, frame));
    for (int i = 0; i < bytes.length; i++) {
      assertNull(ReviewCache.decode(Arrays.copyOf(bytes, i)));
      bytes[i] ^= 1;
      assertNull(ReviewCache.decode(bytes));
      bytes[i] ^= 1;
    }
    assertNull(ReviewCache.decode(new byte[257]));
  }
}
