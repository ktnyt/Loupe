package jp.nano.rawgallery.camera;

import java.io.IOException;

/** A changed source or saved destination that requires a new import decision. */
final class SavedPhotoConflict extends IOException {
  private SavedPhotoConflict(String message) {
    super(message);
  }

  static SavedPhotoConflict originalMismatch() {
    return new SavedPhotoConflict("以前の保存版とORIの原本が一致しません。");
  }

  static SavedPhotoConflict sourceChanged() {
    return new SavedPhotoConflict("カード上の写真の内容が以前の取り込みと異なります。取り込み元を確認してください。");
  }

  static SavedPhotoConflict destinationChanged() {
    return new SavedPhotoConflict("以前の取り込み先が変わりました。保存先を確認してください。");
  }

  static SavedPhotoConflict transferExists() {
    return new SavedPhotoConflict("外部ストレージへの転送記録が残っています。保存先を確認してください。");
  }

  static SavedPhotoConflict destinationExists() {
    return new SavedPhotoConflict("以前の取り込み先に写真があります。保存先を確認してください。");
  }
}
