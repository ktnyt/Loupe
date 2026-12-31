package jp.nano.rawgallery;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.Map;
import org.tensorflow.lite.Interpreter;

/** One offline EfficientDet-Lite0 interpreter per review worker. */
final class ReviewBirdDetector implements AutoCloseable {
  private static final int SIZE = 320;
  private static final int BIRD = 15; // Zero-based index in the bundled labelmap.txt.
  private static final float POSSIBLE = 0.20f;
  private static final float RELIABLE = 0.50f;
  private static final int LIMIT = 25;

  private final ByteBuffer rgb =
      ByteBuffer.allocateDirect(SIZE * SIZE * 3).order(ByteOrder.nativeOrder());
  private final float[][][] boxes = new float[1][LIMIT][4];
  private final float[][] classes = new float[1][LIMIT];
  private final float[][] scores = new float[1][LIMIT];
  private final float[] count = new float[1];
  private final Map<Integer, Object> outputs = Map.of(0, boxes, 1, classes, 2, scores, 3, count);
  private Interpreter interpreter;
  private boolean completed;

  ReviewBirdDetector(Context context) {
    try (AssetFileDescriptor asset = context.getAssets().openFd("efficientdet_lite0.tflite");
        FileInputStream stream = asset.createInputStream()) {
      ByteBuffer model =
          stream
              .getChannel()
              .map(FileChannel.MapMode.READ_ONLY, asset.getStartOffset(), asset.getLength());
      interpreter = new Interpreter(model, new Interpreter.Options().setNumThreads(2));
    } catch (IOException | RuntimeException | LinkageError unavailable) {
      close();
    }
  }

  /** Returns normalized left, top, right, bottom, score. Empty means absent, null means unknown. */
  synchronized float[] detect(int[] argb, int width, int height) {
    completed = false;
    if (interpreter == null
        || argb == null
        || width <= 0
        || height <= 0
        || (long) width * height > argb.length) return null;
    rgb.clear();
    // Stretch the whole frame. The inverse transform preserves normalized box coordinates.
    for (int y = 0; y < SIZE; y++) {
      int row = (2 * y + 1) * height / (2 * SIZE) * width;
      for (int x = 0; x < SIZE; x++) {
        int color = argb[row + (2 * x + 1) * width / (2 * SIZE)];
        rgb.put((byte) (color >> 16)).put((byte) (color >> 8)).put((byte) color);
      }
    }
    rgb.rewind();
    try {
      interpreter.runForMultipleInputsOutputs(new Object[] {rgb}, outputs);
      float[] result = select(boxes[0], classes[0], scores[0], count[0]);
      completed = true;
      return result;
    } catch (RuntimeException | LinkageError failure) {
      return null;
    }
  }

  // A successful invocation can abstain, for example when several birds overlap.
  boolean completed() {
    return completed;
  }

  static float[] select(float[][] boxes, float[] classes, float[] scores, float count) {
    if (!(count >= 0 && count <= LIMIT) || count != (int) count) return null;
    float[] result = new float[0];
    for (int i = 0; i < count; i++) {
      float score = scores[i];
      if (!Float.isFinite(classes[i]) || !(score >= 0 && score <= 1)) return null;
      if (classes[i] != BIRD || score < POSSIBLE) continue;
      if (score < RELIABLE || result.length != 0) return null;
      // Detection_PostProcess emits ymin, xmin, ymax, xmax, sometimes just outside the frame.
      float[] box = boxes[i];
      float left = Math.max(0, box[1]);
      float top = Math.max(0, box[0]);
      float right = Math.min(1, box[3]);
      float bottom = Math.min(1, box[2]);
      if (!(left < right && top < bottom)) return null;
      result = new float[] {left, top, right, bottom, score};
    }
    return result;
  }

  @Override
  public synchronized void close() {
    if (interpreter != null) {
      interpreter.close();
      interpreter = null;
    }
  }
}
