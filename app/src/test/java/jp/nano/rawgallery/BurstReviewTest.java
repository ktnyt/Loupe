package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.List;
import jp.nano.rawgallery.BurstReview.Frame;
import jp.nano.rawgallery.BurstReview.Group;
import org.junit.jupiter.api.Test;

class BurstReviewTest {
  @Test
  void selectedPhotoGrantsCannotEstablishThatAllSavedMembersRemainReadable() {
    assertFalse(
        PhotoReviewSource.canReuse(
            new GalleryRemount.Access(false, true, true, false, java.util.Set.of())));
    assertTrue(
        PhotoReviewSource.canReuse(
            new GalleryRemount.Access(true, false, true, false, java.util.Set.of())));
  }

  @Test
  void requiresBirdEvidenceInTheSameBurstAndExplicitAbsence() {
    var pixels = scene(false);
    var seen = BurstReview.analyze(pixels, W, H, BIRD);
    var unknown = BurstReview.analyze(pixels, W, H, null);
    var weak = BurstReview.analyze(pixels, W, H, new float[] {.1f, .1f, .5f, .5f, .3f});
    var empty = BurstReview.analyze(pixels, W, H, new float[0]);
    assertTrue(PhotoReviewScan.missingBirds(List.of(empty)).isEmpty());
    assertTrue(PhotoReviewScan.missingBirds(List.of(weak, empty, unknown, empty)).isEmpty());
    var missing = PhotoReviewScan.missingBirds(List.of(empty, seen, unknown, weak, empty));
    assertArrayEquals(new int[] {0, 4}, missing.stream().toArray());
    var a = new PhotoReviewScan.Member(null, PhotoReviewScan.MISSING_BIRD, -1, -1);
    var b = new PhotoReviewScan.Member(null, BurstReview.SIMILAR, -1, -1);
    var matches =
        new PhotoReviewScan.Candidate(List.of(a, b, a), 0).matching(PhotoReviewScan.MISSING_BIRD);
    assertEquals(
        List.of(0, 2), matches.stream().map(PhotoReviewScan.Candidate::highlight).toList());
  }

  @Test
  void reasonFiltersKeepComparisonContextAndOpenTheMatchingFrame() {
    var first = new PhotoReviewScan.Member(null, BurstReview.SIMILAR, -1, -1);
    var second = new PhotoReviewScan.Member(null, "ブレ・ピンボケの疑い", -1, -1).withReason("ほかのコマより鳥が不鮮明");
    var group = new PhotoReviewScan.Candidate(List.of(first, second), 0);
    assertSame(second, group.featured());
    assertSame(first, group.matching(BurstReview.SIMILAR).get(0).featured());
    assertEquals(2, group.matching(BurstReview.SIMILAR).get(0).members().size());
    assertSame(second, group.matching("ブレ・ピンボケの疑い").get(0).featured());
    assertSame(second, group.matching("ほかのコマより鳥が不鮮明").get(0).featured());
    assertTrue(group.matching("ブレ").isEmpty());
    assertTrue(group.matching("明るすぎる").isEmpty());
  }

  @Test
  void featuresTheFlaggedMemberWhenComparisonAloneFindsNoDifference() {
    var clear = new PhotoReviewScan.Member(null, BurstReview.SIMILAR, -1, -1);
    var blurred = new PhotoReviewScan.Member(null, "ブレ・ピンボケの疑い・似た構図", -1, -1);
    assertSame(blurred, new PhotoReviewScan.Candidate(List.of(clear, blurred), 0).featured());
  }

  private static final int W = 160, H = 120;
  private static final float[] BIRD = {.25f, 1f / 6, .75f, 5f / 6, .95f};

  @Test
  void groupsWithoutDetectionAndDoesNotRetainBorrowedPixels() {
    int[] pixels = scene(false);
    Frame first = BurstReview.analyze(pixels, W, H, null);
    Frame same = BurstReview.analyze(pixels, W, H, new float[0]);
    for (int i = 0; i < pixels.length; i++) pixels[i] ^= 0xffffff;
    Frame other = BurstReview.analyze(pixels, W, H, null);
    List<Group> groups = BurstReview.groups(List.of(first, same, other, other));
    assertEquals(2, groups.size());
    assertEquals(List.of(0, 1), groups.get(0).indices());
    assertEquals(List.of(2, 3), groups.get(1).indices());
    assertEquals(List.of("似た構図", "似た構図"), groups.get(0).reasons());
    assertEquals(0, groups.get(0).highlight());
    assertEquals(-1f, first.eyeX());
    Frame flat = BurstReview.analyze(new int[W * H], W, H, null);
    assertTrue(BurstReview.groups(List.of(flat, flat)).isEmpty());
    assertTrue(BurstReview.groups(List.of()).isEmpty());
    assertTrue(BurstReview.groups(List.of(first)).isEmpty());
  }

  @Test
  void requiresOutwardMotionAChangedSubjectAndMatchingBackgroundForExit() {
    Frame before = moving(108, .95f);
    Frame edge = moving(128, .95f);
    Frame gone = BurstReview.analyze(scene(false), W, H, new float[0]);
    Group group = BurstReview.groups(List.of(before, edge, gone)).get(0);
    assertEquals(List.of(0, 1, 2), group.indices());
    assertEquals(2, group.highlight());
    assertTrue(group.reasons().get(2).contains("フレームアウト"));
    noExit(edge, edge, gone);
    noExit(before, moving(128, .55f), gone);
    noExit(before, edge, BurstReview.analyze(scene(false), W, H, null));
    noExit(before, edge, BurstReview.analyze(movingPixels(128), W, H, new float[0]));
    noExit(before, edge, BurstReview.analyze(new int[W * H], W, H, new float[0]));
    noExit(gone, gone, gone);
  }

  @Test
  void keepsGroupsDisjointAcrossAnEarlierCompositionBoundary() {
    Frame first = moving(80, .95f);
    List<Group> groups =
        BurstReview.groups(
            List.of(
                first,
                moving(100, .95f),
                moving(124, .95f),
                BurstReview.analyze(scene(false), W, H, new float[0])));
    assertEquals(List.of(0, 1), groups.get(0).indices());
    List<Integer> indices = groups.stream().flatMap(g -> g.indices().stream()).toList();
    assertEquals(indices.size(), indices.stream().distinct().count());
  }

  @Test
  void distinguishesBackgroundFocusFromGeneralSoftnessAndStableEyeWithSoftSides() {
    Frame sharp = bird(true, true, true, false);
    Frame soft = bird(false, false, false, false);
    Frame background = bird(false, false, true, false);
    Frame wings = bird(true, false, true, true);
    Frame steady = bird(true, true, true, true);
    assertTrue(reason(sharp, soft).contains("鳥"));
    assertTrue(reason(sharp, background).contains("背景"));
    assertTrue(reason(steady, wings).contains("翼"));
    assertEquals("似た構図", reason(sharp, bird(true, false, true, false)));
    assertEquals("似た構図", reason(sharp, sharp));
  }

  @Test
  void rejectsCompetingEyeCandidatesAndComparesCorrespondingEyePatches() {
    int[] pixels = birdPixels(true, true, true);
    disk(pixels, 57, 38, 10);
    Frame sharp = BurstReview.analyze(pixels, W, H, BIRD);
    assertEquals(57.5f / W, sharp.eyeX(), .01f);
    assertEquals(38.5f / H, sharp.eyeY(), .01f);
    disk(pixels, 103, 38, 10);
    assertEquals(-1f, BurstReview.analyze(pixels, W, H, BIRD).eyeX());
    pixels = birdPixels(true, true, true);
    for (int y = 32; y <= 44; y++)
      for (int x = 51; x <= 63; x++)
        pixels[y * W + x] =
            gray(Math.min(150, 10 + 5 * ((x - 57) * (x - 57) + (y - 38) * (y - 38))));
    Frame soft = BurstReview.analyze(pixels, W, H, BIRD);
    assertTrue(reason(sharp, soft).contains("目"));
    assertEquals(-1f, BurstReview.analyze(pixels, W, H, new float[] {0, 0, 1, 1, .2f}).eyeX());
  }

  private static String reason(Frame sharp, Frame other) {
    Group group = BurstReview.groups(List.of(sharp, other)).get(0);
    if (!group.reasons().get(1).equals("似た構図")) assertEquals(1, group.highlight());
    return group.reasons().get(1);
  }

  private static void noExit(Frame... frames) {
    for (Group group : BurstReview.groups(Arrays.asList(frames)))
      for (String reason : group.reasons()) assertFalse(reason.contains("フレームアウト"));
  }

  private static Frame moving(int x, float confidence) {
    return BurstReview.analyze(
        movingPixels(x), W, H, new float[] {(float) x / W, .3f, (x + 32f) / W, .7f, confidence});
  }

  private static int[] movingPixels(int x) {
    int[] pixels = scene(false);
    for (int y = 36; y < 84; y++) Arrays.fill(pixels, y * W + x, y * W + x + 32, gray(245));
    return pixels;
  }

  private static Frame bird(boolean body, boolean sides, boolean background, boolean eye) {
    int[] pixels = birdPixels(body, sides, background);
    if (eye) {
      for (int y = 30; y <= 46; y++) Arrays.fill(pixels, y * W + 49, y * W + 66, gray(150));
      disk(pixels, 57, 38, 10);
    }
    return BurstReview.analyze(pixels, W, H, BIRD);
  }

  private static int[] birdPixels(boolean body, boolean sides, boolean background) {
    int[] pixels = scene(background);
    for (int y = 20; y < 100; y++) {
      for (int x = 40; x < 120; x++) {
        boolean texture = Math.abs(x - 80) < 20 ? body : sides;
        pixels[y * W + x] = gray(150 + (texture ? checker(x, y) : 0));
      }
    }
    return pixels;
  }

  private static void disk(int[] pixels, int cx, int cy, int value) {
    for (int y = -2; y <= 2; y++)
      for (int x = -2; x <= 2; x++)
        if (x * x + y * y <= 4) pixels[(cy + y) * W + cx + x] = gray(value);
  }

  private static int[] scene(boolean textured) {
    int[] pixels = new int[W * H];
    for (int y = 0; y < H; y++)
      for (int x = 0; x < W; x++)
        pixels[y * W + x] = gray((y < H / 2 ? 60 : 130) + (textured ? checker(x, y) : 0));
    return pixels;
  }

  private static int checker(int x, int y) {
    return ((x + y) & 1) == 0 ? 25 : -25;
  }

  private static int gray(int value) {
    return 0xff000000 | (value * 0x010101);
  }
}
