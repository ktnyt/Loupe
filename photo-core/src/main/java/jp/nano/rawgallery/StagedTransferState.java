package jp.nano.rawgallery;

/** Immutable state shared by transfer scheduling, the status view, and notifications. */
public record StagedTransferState(int pending, int moved, Phase phase, String message) {
  public enum Step {
    EMPTY,
    CONTINUE,
    PRIORITY_WAIT,
    HANDOFF_WAIT,
    RETRY,
    PAUSED
  }

  public enum Wake {
    ENSURE,
    REPLACE,
    INTAKE_FINISHED
  }

  public enum DestinationState {
    READY,
    WAITING,
    PERMISSION_NEEDED,
    WRONG_DEVICE,
    CANCELLED,
    RETRYABLE
  }

  public enum Phase {
    IDLE,
    QUEUED,
    TRANSFERRING,
    WAITING_DESTINATION,
    PERMISSION_NEEDED,
    RETRY_WAIT,
    PAUSED,
    COMPLETE
  }

  public static StagedTransferState of(int pending, int moved, Phase phase) {
    if (pending == 0) phase = moved == 0 ? Phase.IDLE : Phase.COMPLETE;
    String message =
        switch (phase) {
          case IDLE -> "";
          case QUEUED -> "内部に保存した写真の転送を待っています。";
          case TRANSFERRING -> "取り込んだ写真を外部ストレージに転送しています。";
          case WAITING_DESTINATION -> "転送先のmicroSDカードを接続してください。";
          case PERMISSION_NEEDED -> "カードリーダーへのアクセスを許可してください。";
          case RETRY_WAIT -> "内部ストレージの写真を保持しています。後でもう一度転送します。";
          case PAUSED -> "外部ストレージへの転送を一時停止しました。";
          case COMPLETE -> "外部ストレージへの転送が完了しました。";
        };
    return new StagedTransferState(pending, moved, phase, message);
  }

  public Phase phaseAfterRefresh(boolean paused) {
    if (paused) return Phase.PAUSED;
    return switch (phase) {
      case IDLE, PAUSED, COMPLETE -> Phase.QUEUED;
      default -> phase;
    };
  }

  public boolean hasPending() {
    return pending > 0;
  }

  public boolean showsStatus(boolean compact) {
    return hasPending() || !compact && moved > 0;
  }

  public boolean transferring() {
    return phase == Phase.TRANSFERRING;
  }

  public boolean needsPermission() {
    return phase == Phase.PERMISSION_NEEDED;
  }

  public boolean showsRetry() {
    return hasPending() && !transferring();
  }

  public boolean showsPause() {
    return hasPending() && phase != Phase.PAUSED;
  }

  public String retryLabel(boolean requestingPermission) {
    if (requestingPermission) return "確認しています";
    return switch (phase) {
      case PERMISSION_NEEDED -> "USBアクセスを許可";
      case PAUSED -> "転送を再開";
      case QUEUED -> "転送を開始";
      default -> "再試行";
    };
  }

  public String countsLabel() {
    return "転送済み " + moved + "枚 · 待ち " + pending + "枚";
  }

  public static String detailsDescription(String displayedMessage) {
    String separator = displayedMessage.isEmpty() || displayedMessage.endsWith("。") ? "" : "。";
    return displayedMessage + separator + "転送状況を開く";
  }

  public String notificationMessage() {
    return message.isEmpty() ? "転送を準備しています。" : message;
  }

  public boolean showsNotificationProgress(boolean foreground) {
    return foreground || transferring();
  }

  public int total() {
    return pending + moved;
  }
}
