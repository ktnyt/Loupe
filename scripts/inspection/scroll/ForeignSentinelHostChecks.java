package jp.nano.rawgallery.scrollmeasure.sentinel;

import java.util.ArrayList;
import java.util.List;
import jp.nano.rawgallery.scrollmeasure.sentinel.ForeignSentinelTransitions.Failure;
import jp.nano.rawgallery.scrollmeasure.sentinel.ForeignSentinelTransitions.Phase;
import jp.nano.rawgallery.scrollmeasure.sentinel.ForeignSentinelTransitions.Presence;
import jp.nano.rawgallery.scrollmeasure.sentinel.ForeignSentinelTransitions.Step;

final class ForeignSentinelHostChecks {
  public static void main(String[] args) throws Exception {
    ForeignSentinelTransitions.allowSeed(false, () -> Presence.ABSENT);
    refuses(
        "sentinel-name-not-proven-vacant",
        () -> ForeignSentinelTransitions.allowSeed(false, () -> Presence.UNAVAILABLE));
    refuses(
        "sentinel-name-not-proven-vacant",
        () -> ForeignSentinelTransitions.allowSeed(false, () -> Presence.PRESENT));
    refuses(
        "sentinel-ledger-exists",
        () ->
            ForeignSentinelTransitions.allowSeed(
                true,
                () -> {
                  throw new AssertionError(
                      "An existing PLANNED ledger must stop before provider access");
                }));

    for (Phase phase : List.of(Phase.PLANNED, Phase.PENDING, Phase.DELETE_INTENT, Phase.REMOVED)) {
      var actions = new ArrayList<String>();
      refuses("sentinel-outcome-unresolved", () -> remove(phase, 1, Presence.ABSENT, actions));
      equal(actions, List.of());
    }

    var actions = new ArrayList<String>();
    refuses("sentinel-delete-count", () -> remove(Phase.PUBLISHED, 0, Presence.ABSENT, actions));
    equal(actions, List.of("verify", "intent", "verify", "delete"));
    for (Presence observed : List.of(Presence.UNAVAILABLE, Presence.PRESENT)) {
      actions.clear();
      refuses("sentinel-absence-unproven", () -> remove(Phase.PUBLISHED, 1, observed, actions));
      equal(actions, List.of("verify", "intent", "verify", "delete", "files"));
    }
    actions.clear();
    remove(Phase.PUBLISHED, 1, Presence.ABSENT, actions);
    equal(actions, List.of("verify", "intent", "verify", "delete", "files", "removed"));
  }

  private static void remove(Phase phase, int deleted, Presence observed, List<String> actions)
      throws Exception {
    ForeignSentinelTransitions.remove(
        phase,
        () -> actions.add("verify"),
        () -> actions.add("intent"),
        () -> {
          actions.add("delete");
          return deleted;
        },
        () -> {
          actions.add("files");
          return observed;
        },
        () -> actions.add("removed"));
  }

  private static void refuses(String expected, Step operation) throws Exception {
    try {
      operation.run();
      throw new AssertionError("Accepted " + expected);
    } catch (Failure refused) {
      if (!expected.equals(refused.getMessage())) throw refused;
    }
  }

  private static void equal(List<String> actual, List<String> expected) {
    if (!actual.equals(expected)) throw new AssertionError(actual + " != " + expected);
  }
}
