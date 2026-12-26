package jp.nano.rawgallery;

import java.util.Locale;

/** Stable journal stage numbers and labels shared by photo moves and exported diagnostics. */
final class PhotoMoveState {
  private PhotoMoveState() {}

  static final int QUEUED = 0,
      COPYING = 1,
      VERIFIED = 2,
      UPDATING_HISTORY = 3,
      REMAPPED = 4,
      DONE = 5;

  enum FailureReason {
    MOVE_FAILED,
    LEDGER_OR_HISTORY_CONFLICT,
    HISTORY_MISSING_OR_DUPLICATE,
    HISTORY_IDENTITY,
    HISTORY_FINGERPRINT,
    HISTORY_RELOCATION,
    SOURCE_IDENTITY,
    SOURCE_ALIAS,
    COMPLETED_PROOF,
    SHA_MISMATCH,
    TARGET_PIN,
    TARGET_METADATA;

    String code() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  enum TargetDiagnostic {
    REVISION_MISMATCH,
    READBACK_CHANGED,
    PUBLISH_SECURITY_EXCEPTION,
    PUBLISH_ZERO_ROWS,
    TARGET_ALLOCATION_CHANGED,
    TARGET_BIRTH_CHANGED,
    TARGET_ROW_UNAVAILABLE,
    TARGET_NOT_OWNED,
    TARGET_TRASHED,
    TARGET_PENDING,
    TARGET_LOOKUP_FAILED,
    TARGET_RECORD_CONFLICT,
    TARGET_FILE_PRESENT,
    TARGET_PATH_UNAVAILABLE,
    TARGET_RECEIPT_CHANGED
  }
}
