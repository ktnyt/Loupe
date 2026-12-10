package jp.nano.rawgallery.scrollmeasure.sentinel;

/** Keeps uncertain outcomes outside the allowed write transitions. */
final class ForeignSentinelTransitions {
  enum Phase {
    PLANNED,
    PENDING,
    PUBLISHED,
    DELETE_INTENT,
    REMOVED
  }

  enum Presence {
    UNAVAILABLE,
    ABSENT,
    PRESENT
  }

  interface Lookup {
    Presence run() throws Exception;
  }

  interface Step {
    void run() throws Exception;
  }

  interface Delete {
    int run() throws Exception;
  }

  private ForeignSentinelTransitions() {}

  static void allowSeed(boolean hasLedger, Lookup lookup) throws Exception {
    require(!hasLedger, "sentinel-ledger-exists");
    require(lookup.run() == Presence.ABSENT, "sentinel-name-not-proven-vacant");
  }

  static void requirePublished(Phase phase) {
    require(phase == Phase.PUBLISHED, "sentinel-outcome-unresolved");
  }

  static void remove(
      Phase phase,
      Step verifyOwned,
      Step recordIntent,
      Delete delete,
      Lookup lookup,
      Step recordRemoved)
      throws Exception {
    requirePublished(phase);
    verifyOwned.run();
    recordIntent.run();
    verifyOwned.run();
    require(delete.run() == 1, "sentinel-delete-count");
    require(lookup.run() == Presence.ABSENT, "sentinel-absence-unproven");
    recordRemoved.run();
  }

  static void require(boolean condition, String reason) {
    if (!condition) throw new Failure(reason);
  }

  static final class Failure extends RuntimeException {
    Failure(String reason) {
      super(reason);
    }
  }
}
