package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jp.nano.rawgallery.StagedTransferState.Phase;
import org.junit.jupiter.api.Test;

class StagedTransferStateTest {
  @Test
  void emptyCountsNormalizeToIdleOrCompleteRegardlessOfRequestedPhase() {
    for (Phase requested : Phase.values()) {
      var idle = StagedTransferState.of(0, 0, requested);
      assertEquals(Phase.IDLE, idle.phase());
      assertEquals("", idle.message());
      assertFalse(idle.showsStatus(true));
      assertFalse(idle.showsStatus(false));

      var complete = StagedTransferState.of(0, 3, requested);
      assertEquals(Phase.COMPLETE, complete.phase());
      assertEquals("外部ストレージへの転送が完了しました。", complete.message());
      assertFalse(complete.showsStatus(true));
      assertTrue(complete.showsStatus(false));
      assertFalse(complete.showsRetry());
      assertFalse(complete.showsPause());
    }
  }

  @Test
  void refreshPreservesActiveAndWaitingPhasesAndRespectsPause() {
    for (Phase phase : Phase.values()) {
      var state = StagedTransferState.of(2, 1, phase);
      assertEquals(phase, state.phase());
      Phase refreshed =
          switch (phase) {
            case IDLE, PAUSED, COMPLETE -> Phase.QUEUED;
            default -> phase;
          };
      assertEquals(refreshed, state.phaseAfterRefresh(false));
      assertEquals(Phase.PAUSED, state.phaseAfterRefresh(true));
    }
  }

  @Test
  void activeTransferKeepsPauseAndProgressVisibleBetweenFiles() {
    var state = StagedTransferState.of(2, 1, Phase.TRANSFERRING);
    assertTrue(state.showsStatus(true));
    assertTrue(state.showsStatus(false));
    assertTrue(state.transferring());
    assertTrue(state.showsNotificationProgress(false));
    assertFalse(state.showsRetry());
    assertTrue(state.showsPause());
    assertEquals(3, state.total());
    assertEquals("転送済み 1枚 · 待ち 2枚", state.countsLabel());
  }

  @Test
  void pendingTransferShowsTheActionForItsPhase() {
    var queued = StagedTransferState.of(2, 1, Phase.QUEUED);
    assertEquals("転送を開始", queued.retryLabel(false));
    assertFalse(queued.showsNotificationProgress(false));
    assertTrue(queued.showsNotificationProgress(true));

    var permission = StagedTransferState.of(2, 1, Phase.PERMISSION_NEEDED);
    assertTrue(permission.needsPermission());
    assertTrue(permission.showsRetry());
    assertTrue(permission.showsPause());
    assertEquals("USBアクセスを許可", permission.retryLabel(false));
    assertEquals("確認しています", permission.retryLabel(true));

    var paused = StagedTransferState.of(2, 1, Phase.PAUSED);
    assertFalse(paused.needsPermission());
    assertTrue(paused.showsRetry());
    assertFalse(paused.showsPause());
    assertEquals("転送を再開", paused.retryLabel(false));

    var retry = StagedTransferState.of(2, 1, Phase.RETRY_WAIT);
    assertEquals("再試行", retry.retryLabel(false));
  }

  @Test
  void compactDescriptionAndNotificationPreserveTextAndFallbacks() {
    var idle = StagedTransferState.of(0, 0, Phase.IDLE);
    assertEquals("転送を準備しています。", idle.notificationMessage());
    assertEquals("転送状況を開く", StagedTransferState.detailsDescription(idle.message()));

    var waiting = StagedTransferState.of(2, 1, Phase.WAITING_DESTINATION);
    assertEquals("転送先のmicroSDカードを接続してください。", waiting.notificationMessage());
    assertEquals(
        "転送先のmicroSDカードを接続してください。転送状況を開く",
        StagedTransferState.detailsDescription(waiting.message()));
    assertEquals("転送待ち。転送状況を開く", StagedTransferState.detailsDescription("転送待ち"));
  }
}
