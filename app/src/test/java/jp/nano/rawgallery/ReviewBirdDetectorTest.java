package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class ReviewBirdDetectorTest {
  private final float[][] boxes = {{0.1f, 0.2f, 0.85f, 1.02f}, {0, 0, 0.2f, 0.2f}};
  private final float[] classes = {15, 15};

  @Test
  void returnsClippedXyxyAndScoreOnlyForOneReliableBird() {
    assertArrayEquals(
        new float[] {0.2f, 0.1f, 1, 0.85f, 0.72f},
        ReviewBirdDetector.select(boxes, classes, new float[] {0.72f, 0.08f}, 2));
    assertNull(ReviewBirdDetector.select(boxes, classes, new float[] {0.72f, 0.3f}, 2));
    assertNull(ReviewBirdDetector.select(boxes, classes, new float[] {0.72f, 0.6f}, 2));
  }

  @Test
  void distinguishesWeakEvidenceFromNoBirdAndRejectsInvalidOutputs() {
    assertNull(ReviewBirdDetector.select(boxes, classes, new float[] {0.4f}, 1));
    assertArrayEquals(
        new float[0],
        ReviewBirdDetector.select(boxes, new float[] {0, 15}, new float[] {0.9f, 0.08f}, 2));
    assertNull(ReviewBirdDetector.select(boxes, classes, new float[] {Float.NaN}, 1));
    assertNull(ReviewBirdDetector.select(boxes, classes, new float[] {0.85f}, Float.NaN));
    boxes[0][2] = 0;
    assertNull(ReviewBirdDetector.select(boxes, classes, new float[] {0.8f}, 1));
  }
}
