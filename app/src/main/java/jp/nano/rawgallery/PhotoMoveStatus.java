package jp.nano.rawgallery;

/** The latest photo-move snapshot shared by the service and its observers. */
record PhotoMoveStatus(boolean running, PhotoMoveStore.Batch batch, String message) {
  private static volatile PhotoMoveStatus current = new PhotoMoveStatus(false, null, null);

  static PhotoMoveStatus current() {
    return current;
  }

  static void publish(PhotoMoveStatus status) {
    current = status;
  }
}
