package jp.nano.rawgallery;

import java.util.List;
import java.util.function.BooleanSupplier;

/** Decide whether a completed read still belongs to the displayed photo list. */
enum PhotoListUpdate {
  DISCARD,
  RETRY_PENDING,
  KEEP_FOR_PARENT,
  APPLY;

  static PhotoListUpdate decide(
      boolean currentList,
      List<Integer> requestedBurst,
      List<Integer> displayedBurst,
      boolean changedMatch,
      BooleanSupplier gapStillCurrent) {
    if (!currentList) return DISCARD;
    if (requestedBurst == null) return APPLY;
    // Each binding owns its member list, even if another binding has equal indices.
    if (requestedBurst != displayedBurst) return RETRY_PENDING;
    if (!changedMatch || !gapStillCurrent.getAsBoolean()) return KEEP_FOR_PARENT;
    return APPLY;
  }
}
