package jp.nano.rawgallery;

/** Conservative review hints for opaque, downsampled previews. */
final class PhotoQuality {
  enum Reason {
    DARK,
    BRIGHT,
    BLUR
  }

  private PhotoQuality() {}

  static Reason detect(int[] argb, int width, int height) {
    if (argb == null || width < 32 || height < 32 || (long) width * height > argb.length) {
      return null;
    }

    int count = width * height;
    return detect(argb, width, height, new short[count]);
  }

  static Reason detect(int[] argb, int width, int height, short[] luma) {
    if (width < 32 || height < 32) return null;
    int count = width * height;
    int dark = 0;
    int bright = 0;
    for (int i = 0; i < count; i++) {
      int pixel = argb[i];
      if ((pixel >>> 24) != 255) {
        return null;
      }
      int r = (pixel >> 16) & 255;
      int g = (pixel >> 8) & 255;
      int b = pixel & 255;
      if (Math.max(r, Math.max(g, b)) <= 12) {
        dark++;
      }
      if (Math.min(r, Math.min(g, b)) >= 243) {
        bright++;
      }
      luma[i] = (short) ((54 * r + 183 * g + 19 * b + 128) >> 8);
    }

    // Preserve even small subjects against an otherwise clipped background.
    int tolerance = Math.min(8, count / 1000);
    if (count - dark <= tolerance) {
      return Reason.DARK;
    }
    if (count - bright <= tolerance) {
      return Reason.BRIGHT;
    }

    // Seek broad transitions with little fine detail. Check both axes independently so
    // sharp edges perpendicular to a camera shake can veto a whole-frame blur hint.
    int broad = 0;
    int sharp = 0;
    int interior = (width - 8) * (height - 8);
    for (int y = 4; y < height - 4; y++) {
      for (int x = 4; x < width - 4; x++) {
        int i = y * width + x;
        int center = luma[i];
        int horizontal = Math.abs(luma[i - 1] + luma[i + 1] - 2 * center);
        int vertical = Math.abs(luma[i - width] + luma[i + width] - 2 * center);
        int across = Math.abs(luma[i - 4] + luma[i + 4] - 2 * center);
        int down = Math.abs(luma[i - 4 * width] + luma[i + 4 * width] - 2 * center);
        // A box smear can have an abrupt change in slope, but its contrast grows
        // with distance. A step edge retains the same contrast at both scales.
        if (isSharp(horizontal, across) || isSharp(vertical, down)) {
          sharp++;
          if (sharp > Math.min(16, interior / 2000)) {
            return null;
          }
        }
        if (Math.max(across, down) >= 14) {
          broad++;
        }
      }
    }
    return broad >= interior / 8 ? Reason.BLUR : null;
  }

  private static boolean isSharp(int fine, int coarse) {
    return fine >= 12 && coarse < 3 * fine;
  }
}
