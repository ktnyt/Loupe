package jp.nano.rawgallery;

import static jp.nano.rawgallery.PhotoQuality.Reason.BLUR;
import static jp.nano.rawgallery.PhotoQuality.Reason.BRIGHT;
import static jp.nano.rawgallery.PhotoQuality.Reason.DARK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

class PhotoQualityTest {
  private static final int WIDTH = 384;
  private static final int HEIGHT = 256;

  @Test
  void requiresNearClippingInEveryChannel() {
    assertEquals(DARK, detect(solid(0xff000000)));
    assertEquals(BRIGHT, detect(solid(0xffffffff)));
    assertEquals(DARK, detect(solid(gray(10))));
    assertEquals(BRIGHT, detect(solid(gray(245))));
    assertNull(detect(solid(0xff000055)));
    assertNull(detect(solid(0xffffff9a)));
    assertNull(detect(solid(gray(128))));
  }

  @Test
  void preservesSmallSubjectsAndDarkContours() {
    for (int background : new int[] {0, 255}) {
      int[] pixels = solid(gray(background));
      for (int y = 50; y < 56; y++) {
        Arrays.fill(pixels, y * WIDTH + 50, y * WIDTH + 56, gray(70));
      }
      assertNull(detect(pixels));
    }
    int[] night = solid(gray(2));
    for (int y = 0; y < HEIGHT; y++) {
      night[y * WIDTH + WIDTH / 2] = gray(30);
    }
    assertNull(detect(night));
  }

  @Test
  void identifiesDefocusAndDirectionalSmear() {
    assertEquals(BLUR, detect(defocused()));
    int[] smeared = new int[WIDTH * HEIGHT];
    // A 16-pixel horizontal box exposure over alternating 16-pixel bars.
    for (int i = 0; i < smeared.length; i++) {
      smeared[i] = gray(48 + 10 * Math.abs(i % 32 - 16));
    }
    assertEquals(BLUR, detect(smeared));
    int[] vertical = new int[smeared.length];
    Arrays.setAll(vertical, i -> smeared[(i % HEIGHT) * WIDTH + i / HEIGHT]);
    assertEquals(BLUR, PhotoQuality.detect(vertical, HEIGHT, WIDTH));
  }

  @Test
  void sharpDetailsInEitherDirectionVetoBlur() {
    int[] pixels = defocused();
    for (int y = 12; y < 20; y++) {
      for (int x = 12; x < 20; x++) {
        pixels[y * WIDTH + x] = gray((x + y) % 2 == 0 ? 220 : 40);
      }
    }
    assertNull(detect(pixels));

    int[] streaks = defocused();
    Arrays.fill(streaks, WIDTH * 30, WIDTH * 31, gray(200));
    assertNull(detect(streaks));
  }

  @Test
  void avoidsGuessingOnNoiseOrFeaturelessGradients() {
    Random random = new Random(515);
    int[] pixels = new int[WIDTH * HEIGHT];
    Arrays.setAll(pixels, i -> gray(128 + random.nextInt(41) - 20));
    assertNull(detect(pixels));
    Arrays.setAll(pixels, i -> gray(i / WIDTH));
    assertNull(detect(pixels));
  }

  @Test
  void ignoresUnusedTailOfRecycledPreviewBuffer() {
    int[] buffer = Arrays.copyOf(solid(gray(255)), WIDTH * WIDTH);
    assertEquals(BRIGHT, detect(buffer));
  }

  @Test
  void skipsMalformedTinyAndTransparentPreviews() {
    assertNull(PhotoQuality.detect(null, WIDTH, HEIGHT));
    assertNull(PhotoQuality.detect(new int[0], 0, 0));
    assertNull(PhotoQuality.detect(new int[1], Integer.MAX_VALUE, Integer.MAX_VALUE));
    assertNull(PhotoQuality.detect(solid(gray(0)), WIDTH, HEIGHT + 1));
    assertNull(PhotoQuality.detect(new int[16 * 16], 16, 16));
    int[] pixels = solid(gray(0));
    pixels[pixels.length - 1] = 0x7f000000;
    assertNull(detect(pixels));
  }

  private static int[] defocused() {
    int[] pixels = new int[WIDTH * HEIGHT];
    Arrays.setAll(
        pixels, i -> gray(128 + (int) Math.round(86 * Math.cos((i % WIDTH) * Math.PI / 20))));
    return pixels;
  }

  private static int[] solid(int color) {
    int[] pixels = new int[WIDTH * HEIGHT];
    Arrays.fill(pixels, color);
    return pixels;
  }

  private static int gray(int value) {
    return 0xff000000 | value * 0x010101;
  }

  private static PhotoQuality.Reason detect(int[] pixels) {
    return PhotoQuality.detect(pixels, WIDTH, HEIGHT);
  }
}
