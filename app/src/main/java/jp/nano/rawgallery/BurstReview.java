package jp.nano.rawgallery;

import java.util.ArrayList;
import java.util.List;

/** Adjacent-frame review hints. The detector and these heuristics can both abstain. */
final class BurstReview {
  private static final int GRID = 12;
  static final int SCENE_BYTES = GRID * GRID;
  static final String SIMILAR = "似た構図";
  private static final String EXIT = "フレームアウトの可能性";
  private static final String EYE = "ほかのコマより目が不鮮明";
  private static final String BODY = "ほかのコマより鳥が不鮮明";
  private static final String BACKGROUND = "背景にピントが合っている可能性";
  private static final String WING = "翼のブレの可能性";

  record Group(List<Integer> indices, List<String> reasons) {
    int highlight() {
      int best = 0;
      for (int i = 1; i < reasons.size(); i++)
        if (priority(reasons.get(i)) > priority(reasons.get(best))) best = i;
      return best;
    }
  }

  private static int priority(String reason) {
    if (EXIT.equals(reason)) return 3;
    if (SIMILAR.equals(reason)) return 0;
    return WING.equals(reason) ? 1 : 2;
  }

  record Box(float x, float y, float w, float h) {
    boolean includes(float u, float v) {
      return Math.abs(u - x) <= w / 2 && Math.abs(v - y) <= h / 2;
    }

    boolean sameSize(Box b) {
      return Math.abs(w - b.w) <= .3f * Math.max(w, b.w)
          && Math.abs(h - b.h) <= .3f * Math.max(h, b.h);
    }
  }

  record Frame(
      byte[] scene,
      float aspect,
      Box box,
      boolean absent,
      float body,
      float sides,
      float background,
      float eyeX,
      float eyeY,
      float eyeDetail) {}

  /** Pixels and detector output are borrowed only for this call. */
  static Frame analyze(int[] argb, int width, int height, float[] bird) {
    if (width < GRID
        || height < GRID
        || width > 384
        || height > 384
        || argb == null
        || argb.length < width * height) return new Frame(null, 0, null, false, 0, 0, 0, -1, -1, 0);

    Box box = reliable(bird);
    int[] sums = new int[SCENE_BYTES];
    int[] counts = new int[sums.length];
    Detail body = new Detail(), sides = new Detail(), background = new Detail();
    for (int y = 0; y < height; y++) {
      float v = (y + .5f) / height;
      for (int x = 0; x < width; x++) {
        float u = (x + .5f) / width;
        int cell = y * GRID / height * GRID + x * GRID / width;
        int i = y * width + x;
        sums[cell] += luma(argb[i]);
        counts[cell]++;
        if (box == null || x == 0 || y == 0 || x == width - 1 || y == height - 1) continue;
        float dx = Math.abs(u - box.x) / box.w;
        float dy = Math.abs(v - box.y) / box.h;
        if (dx > .56f || dy > .56f) background.add(argb, i, width);
        else if (dx < .22f && dy < .28f) body.add(argb, i, width);
        else if (dx > .29f && dx < .46f && dy < .33f) sides.add(argb, i, width);
      }
    }
    byte[] scene = new byte[sums.length];
    for (int i = 0; i < scene.length; i++) scene[i] = (byte) (sums[i] / counts[i]);
    Eye eye = box == null ? null : eye(argb, width, height, box);
    return new Frame(
        scene,
        (float) width / height,
        box,
        bird != null && bird.length == 0,
        body.score(),
        sides.score(),
        background.score(),
        eye == null ? -1 : (eye.x + .5f) / width,
        eye == null ? -1 : (eye.y + .5f) / height,
        eye == null ? 0 : eye.detail);
  }

  private static Box reliable(float[] b) {
    if (b == null
        || b.length < 5
        || !(b[4] >= .7f && b[4] <= 1)
        || !(b[0] >= 0
            && b[1] >= 0
            && b[2] <= 1
            && b[3] <= 1
            && b[2] - b[0] >= .06f
            && b[3] - b[1] >= .06f)) return null;
    return new Box((b[0] + b[2]) / 2, (b[1] + b[3]) / 2, b[2] - b[0], b[3] - b[1]);
  }

  private static int luma(int p) {
    return (77 * ((p >> 16) & 255) + 150 * ((p >> 8) & 255) + 29 * (p & 255)) >> 8;
  }

  // Clipping limits the influence of a single outline crossing an otherwise featureless patch.
  private static class Detail {
    int count, sum;

    void add(int[] pixels, int i, int width) {
      int d =
          4 * luma(pixels[i])
              - luma(pixels[i - 1])
              - luma(pixels[i + 1])
              - luma(pixels[i - width])
              - luma(pixels[i + width]);
      sum += Math.min(100, Math.abs(d));
      count++;
    }

    float score() {
      return count < 64 ? 0 : (float) sum / count;
    }
  }

  private record Eye(int x, int y, int contrast, float detail) {}

  // A small dark disk needs a brighter surround in every direction and a unique location.
  private static Eye eye(int[] pixels, int width, int height, Box b) {
    int radius = Math.min(7, (int) (Math.min(b.w * width, b.h * height) / 10));
    if (radius < 2) return null;
    int left = Math.max(1, Math.round((b.x - .41f * b.w) * width)) + radius;
    int right = Math.round((b.x + .41f * b.w) * width) - radius;
    int top = Math.max(1, Math.round((b.y - .45f * b.h) * height)) + radius;
    int bottom = Math.round((b.y - .04f * b.h) * height) - radius;
    int best = 0, second = 0, bx = 0, by = 0, patchRadius = 0;
    for (int y = top; y <= bottom; y++) {
      for (int x = left; x <= right; x++) {
        int i = y * width + x;
        int center = luma(pixels[i]);
        if (center > 90
            || luma(pixels[i - 1]) > center + 35
            || luma(pixels[i + 1]) > center + 35
            || luma(pixels[i - width]) > center + 35
            || luma(pixels[i + width]) > center + 35) continue;
        for (int r = 2; r <= radius; r++) {
          int diagonal = Math.round(.707f * r);
          int contrast = 255;
          for (int sign = -1; sign <= 1; sign += 2) {
            int j = i + sign * diagonal * width;
            contrast = Math.min(contrast, luma(pixels[i + sign * r]));
            contrast = Math.min(contrast, luma(pixels[i + sign * r * width]));
            contrast = Math.min(contrast, luma(pixels[j + diagonal]));
            contrast = Math.min(contrast, luma(pixels[j - diagonal]));
          }
          contrast -= center;
          if (contrast < 32) continue;
          boolean distinct = Math.abs(bx - x) > radius || Math.abs(by - y) > radius;
          if (contrast > best) {
            if (distinct) second = best;
            best = contrast;
            bx = x;
            by = y;
            patchRadius = r;
          } else if (distinct) second = Math.max(second, contrast);
        }
      }
    }
    if (best < 32 || second > best * .75f) return null;
    Detail patch = new Detail();
    for (int y = by - patchRadius; y <= by + patchRadius; y++)
      for (int x = bx - patchRadius; x <= bx + patchRadius; x++)
        patch.add(pixels, y * width + x, width);
    return new Eye(bx, by, best, (float) patch.sum / patch.count);
  }

  static List<Group> groups(List<Frame> frames) {
    // Compare to the first frame too, so slow drift cannot bridge unrelated compositions.
    Frame[] input = frames.toArray(new Frame[0]);
    List<Group> result = new ArrayList<>();
    int start = 0;
    for (int i = 1; i <= input.length; i++) {
      boolean exit =
          i < input.length && i >= start + 2 && exits(input[i - 2], input[i - 1], input[i]);
      if (i < input.length
          && (exit || (similar(input[start], input[i]) && similar(input[i - 1], input[i]))))
        continue;
      if (i - start >= 2) {
        List<Integer> indices = new ArrayList<>();
        List<String> reasons = new ArrayList<>();
        for (int j = start; j < i; j++) {
          indices.add(j);
          String reason =
              j >= start + 2 && exits(input[j - 2], input[j - 1], input[j]) ? EXIT : SIMILAR;
          if (j > start) reason = prefer(reason, compare(input[j], input[j - 1]));
          if (j + 1 < i) reason = prefer(reason, compare(input[j], input[j + 1]));
          reasons.add(reason);
        }
        result.add(new Group(List.copyOf(indices), List.copyOf(reasons)));
      }
      start = i;
    }
    return result;
  }

  private static String prefer(String a, String b) {
    return priority(a) >= priority(b) ? a : b;
  }

  private static boolean similar(Frame a, Frame b) {
    if (a == null
        || b == null
        || a.scene == null
        || b.scene == null
        || Math.abs(a.aspect - b.aspect) > .03f) return false;
    boolean pair = a.box != null && b.box != null;
    if (pair
        && (!a.box.sameSize(b.box)
            || Math.abs(a.box.x - b.box.x) > .15f
            || Math.abs(a.box.y - b.box.y) > .15f)) return false;
    int sum = 0, min = 255, max = 0, count = 0;
    for (int i = 0; i < a.scene.length; i++) {
      float u = (i % GRID + .5f) / GRID, v = (i / GRID + .5f) / GRID;
      if (pair && (a.box.includes(u, v) || b.box.includes(u, v))) continue;
      int value = a.scene[i] & 255;
      min = Math.min(min, value);
      max = Math.max(max, value);
      sum += Math.abs(value - (b.scene[i] & 255));
      count++;
    }
    return count >= 32 && sum <= count * 12 && (pair || max - min >= 30);
  }

  private static boolean exits(Frame a, Frame b, Frame c) {
    if (a == null
        || b == null
        || c == null
        || !c.absent
        || a.box == null
        || b.box == null
        || !a.box.sameSize(b.box)
        || !similar(a, b)) return false;
    Box p = a.box, q = b.box;
    if (!outward(p.x, q.x, q.w) && !outward(p.y, q.y, q.h)) return false;
    int count = 0, change = 0, outside = 0, difference = 0, low = 255, high = 0;
    for (int i = 0; i < b.scene.length; i++) {
      float u = (i % GRID + .5f) / GRID, v = (i / GRID + .5f) / GRID;
      int value = b.scene[i] & 255;
      int delta = Math.abs(value - (c.scene[i] & 255));
      if (q.includes(u, v)) {
        change += delta;
        count++;
      } else {
        low = Math.min(low, value);
        high = Math.max(high, value);
        difference += delta;
        outside++;
      }
    }
    return Math.abs(b.aspect - c.aspect) < .03f
        && count >= 2
        && change >= count * 20
        && outside >= 48
        && high - low >= 30
        && difference <= outside * 7;
  }

  private static boolean outward(float previous, float current, float size) {
    float step = current - previous;
    return (current + size / 2 >= .97f && step >= .05f && current + step >= .97f)
        || (current - size / 2 <= .03f && step <= -.05f && current + step <= .03f);
  }

  private static String compare(Frame f, Frame ref) {
    if (f.box == null || ref.box == null || !similar(f, ref)) return SIMILAR;
    boolean eyes =
        f.eyeX >= 0
            && ref.eyeX >= 0
            && Math.abs((f.eyeX - f.box.x) / f.box.w - (ref.eyeX - ref.box.x) / ref.box.w) < .07f
            && Math.abs((f.eyeY - f.box.y) / f.box.h - (ref.eyeY - ref.box.y) / ref.box.h) < .07f;
    if (eyes && weaker(f.eyeDetail, ref.eyeDetail)) return EYE;
    if (weaker(f.body, ref.body)
        && weaker(f.sides, ref.sides)
        && (!eyes || f.eyeDetail < ref.eyeDetail * .8f)) {
      if (f.background > Math.max(12, f.body * 2) && f.background >= ref.background * .85f)
        return BACKGROUND;
      return BODY;
    }
    if (eyes
        && f.eyeDetail >= ref.eyeDetail * .85f
        && ref.eyeDetail >= 12
        && f.body >= Math.max(12, ref.body * .85f)
        && weaker(f.sides, ref.sides)) return WING;
    return SIMILAR;
  }

  private static boolean weaker(float detail, float reference) {
    return reference >= 15 && detail <= reference * .55f;
  }
}
