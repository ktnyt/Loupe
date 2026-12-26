package jp.nano.rawgallery;

import static jp.nano.rawgallery.PhotoMoveState.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.List;
import jp.nano.rawgallery.camera.CameraImportLedger.MoveContent;
import jp.nano.rawgallery.camera.HistoryDb.MoveEvidence;
import org.junit.jupiter.api.Test;

class PairedMoveHistoryTest {
  private static final String ORIGINAL = "alias";
  private static final String TARGET = "target";
  private static final String SHA = "a".repeat(64);

  private static MoveContent ledger(String uri) {
    return new MoveContent(SHA, 42, SHA, 42, uri, "JPEG", "group", 1);
  }

  private static MoveEvidence history(String uri) {
    return new MoveEvidence(7, uri, "photo.jpg", 42, 1, 2);
  }

  private static PhotoMoveStore.Item item(int stage) throws IOException {
    var witness =
        new PhotoMoveStore.DualProof(
            new PhotoMoveStore.PairedContents(SHA, ledger(ORIGINAL).fingerprint()),
            LegacyArchiveMoveProof.historyFingerprint(history(ORIGINAL)),
            "epoch");
    return new PhotoMoveStore.Item(
        "source", ORIGINAL, null, SHA, "7", 42, null, TARGET, SHA, stage, null, null, null, null,
        null, witness, null);
  }

  private static PairedMoveHistory match(
      int stage, boolean allowErased, List<MoveContent> ledger, List<MoveEvidence> history)
      throws IOException {
    return PairedMoveHistory.match(
        item(stage),
        allowErased,
        new String[] {"source", ORIGINAL, TARGET, "target-alias"},
        ledger,
        history);
  }

  @Test
  void onlyLedgerCanMoveFirstAndBothMustMoveBeforeRemap() throws Exception {
    for (int stage : List.of(VERIFIED, UPDATING_HISTORY, REMAPPED, DONE)) {
      for (boolean current : List.of(false, true)) {
        for (boolean legacy : List.of(false, true)) {
          var rows = List.of(ledger(current ? TARGET : ORIGINAL));
          var old = List.of(history(legacy ? TARGET : ORIGINAL));
          boolean accepted =
              switch (stage) {
                case VERIFIED -> !current && !legacy;
                case UPDATING_HISTORY -> current || !legacy;
                default -> current && legacy;
              };
          if (accepted) {
            var pair = match(stage, false, rows, old);
            assertEquals(current, pair.ledgerMoved());
            assertEquals(legacy, pair.historyMoved());
            assertEquals(current && legacy, pair.bothMoved());
            assertEquals(ORIGINAL, pair.original());
          } else {
            assertEquals(
                FailureReason.HISTORY_RELOCATION.code(),
                assertThrows(PhotoMove.Failure.class, () -> match(stage, false, rows, old)).reason);
          }
        }
      }
    }
  }

  @Test
  void endingCanInspectErasedRecordsButCannotAcceptConflictingOnes() throws Exception {
    var old = List.of(history(TARGET));
    assertEquals(
        FailureReason.HISTORY_MISSING_OR_DUPLICATE.code(),
        assertThrows(PhotoMove.Failure.class, () -> match(REMAPPED, false, List.of(), old)).reason);
    var erased = match(REMAPPED, true, List.of(), old);
    assertTrue(erased.historyMoved());
    assertFalse(erased.bothMoved());
    assertTrue(match(REMAPPED, true, List.of(ledger(TARGET)), List.of()).ledgerMoved());
    assertEquals(
        FailureReason.LEDGER_OR_HISTORY_CONFLICT.code(),
        assertThrows(
                PhotoMove.Failure.class,
                () -> match(REMAPPED, true, List.of(ledger(TARGET), ledger(TARGET)), old))
            .reason);
    assertEquals(
        FailureReason.HISTORY_IDENTITY.code(),
        assertThrows(
                PhotoMove.Failure.class,
                () -> match(UPDATING_HISTORY, true, List.of(ledger("other")), old))
            .reason);
    assertEquals(
        FailureReason.HISTORY_FINGERPRINT.code(),
        assertThrows(
                PhotoMove.Failure.class,
                () ->
                    match(
                        UPDATING_HISTORY,
                        true,
                        List.of(ledger(TARGET)),
                        List.of(new MoveEvidence(7, TARGET, "changed", 42, 1, 2))))
            .reason);
  }
}
