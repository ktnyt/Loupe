package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class PhotoReviewTimeTest {
  @Test
  void estimateExcludesSetupAndStopsWhenProgressStalls() {
    var time = new PhotoReviewTime();
    time.update(45000, 20, 120);
    assertTrue(time.remaining(45000).contains("計測中"));
    time.update(47000, 30, 120);
    assertEquals("残り約18秒", time.remaining(47500));
    assertTrue(time.remaining(58000).contains("11秒間"));
    time.update(59000, 40, 120);
    assertEquals("残り約56秒", time.remaining(59000));
  }

  @Test
  void longPassRoundsUpToMinutes() {
    var time = new PhotoReviewTime();
    time.update(1000, 1, 1000);
    time.update(3000, 3, 1000);
    assertEquals("残り約17分", time.remaining(3000));
  }
}
