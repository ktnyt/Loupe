package jp.nano.rawgallery;

import java.util.function.BooleanSupplier;

/** Route one return to the import screen after manual entry and card refresh. */
enum ImportResume {
  USB,
  SD,
  ATTACHED_SD,
  QUICK_INTENT;

  static ImportResume next(
      boolean resumeUsb,
      boolean pendingUsbPermission,
      boolean permissionOpen,
      boolean resumeSd,
      boolean quickConsumed,
      BooleanSupplier hasAttachment) {
    if (resumeUsb || (pendingUsbPermission && !permissionOpen)) return USB;
    if (resumeSd) return SD;
    if (!quickConsumed && hasAttachment.getAsBoolean()) return ATTACHED_SD;
    return QUICK_INTENT;
  }
}
