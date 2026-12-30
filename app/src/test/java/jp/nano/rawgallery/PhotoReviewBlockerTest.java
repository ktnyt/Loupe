package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class PhotoReviewBlockerTest {
  private final PhotoReviewBlocker.Estimate estimate = new PhotoReviewBlocker.Estimate();

  @Test
  void estimatesOnlyFromObservedProgressAndExpiresWhenUpdatesStop() {
    assertTrue(estimate.sample("写真を移動中", 80, 100, 0).contains("測定中"));
    String moving = estimate.sample("写真を移動中", 85, 100, 2000);
    assertTrue(moving.contains("85 / 100件"));
    assertTrue(moving.contains("あと約6秒"));
    String stalled = estimate.sample("写真を移動中", 85, 100, 12000);
    assertTrue(stalled.contains("10秒間、進捗の更新なし"));
    assertFalse(stalled.contains("あと約"));
  }

  @Test
  void restartsMeasurementWhenStageTotalOrBatchChanges() {
    estimate.sample("転送中", 0, 120, 0);
    assertTrue(estimate.sample("転送中", 1, 120, 1000).contains("あと約2分"));
    assertTrue(estimate.sample("確認中", 20, 120, 2000).contains("測定中"));
    assertTrue(estimate.sample("確認中", 21, 130, 3000).contains("測定中"));
    assertTrue(estimate.sample("確認中", 10, 130, 4000).contains("測定中"));
    assertTrue(estimate.sample("確認中", 130, 130, 5000).contains("終了処理中"));
  }

  @Test
  void distinguishesUnknownTotalFromUnavailableProgress() {
    assertTrue(estimate.sample("復元中", -1, -1, 0).contains("進捗を取得できません"));
    String listing = estimate.sample("一覧を確認中", 14, -1, 1000);
    assertTrue(listing.contains("14件"));
    assertTrue(listing.contains("総数を確認中"));
    assertFalse(listing.contains("あと約"));
  }
}
