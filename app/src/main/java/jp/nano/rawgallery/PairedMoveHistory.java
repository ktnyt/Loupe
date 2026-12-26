package jp.nano.rawgallery;

import static jp.nano.rawgallery.PhotoMove.archiveMismatch;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import jp.nano.rawgallery.PhotoMoveState.FailureReason;
import jp.nano.rawgallery.camera.CameraImportLedger;
import jp.nano.rawgallery.camera.HistoryDb;

/** One checked pair of import records. Re-read after each database write. */
record PairedMoveHistory(
    String original,
    String target,
    String[] references,
    CameraImportLedger.MoveContent contents,
    HistoryDb.MoveEvidence history) {
  boolean ledgerMoved() {
    return contents != null && contents.uri().equals(target);
  }

  boolean historyMoved() {
    return history != null && history.getUri().equals(target);
  }

  boolean bothMoved() {
    return ledgerMoved() && historyMoved();
  }

  /** Match both reads from one checkpoint. Ending a batch may allow erased history. */
  static PairedMoveHistory match(
      PhotoMoveStore.Item item,
      boolean allowErased,
      String[] references,
      List<CameraImportLedger.MoveContent> ledgerRows,
      List<HistoryDb.MoveEvidence> historyRows)
      throws IOException {
    var witness = item.dualProof();
    String original = item.sourceAlias() == null ? item.source() : item.sourceAlias();
    String target = item.target();
    if (ledgerRows.size() > 1 || historyRows.size() > 1)
      throw archiveMismatch(FailureReason.LEDGER_OR_HISTORY_CONFLICT);
    if (!allowErased && (ledgerRows.isEmpty() || historyRows.isEmpty()))
      throw archiveMismatch(FailureReason.HISTORY_MISSING_OR_DUPLICATE);
    var content = ledgerRows.isEmpty() ? null : ledgerRows.get(0);
    var record = historyRows.isEmpty() ? null : historyRows.get(0);
    if (content != null
        && (!witness.contents().sourceSha().equals(content.sourceSha())
            || !witness.contents().fingerprint().equals(content.fingerprint())
            || !item.proofSha().equals(content.storedSha())
            || item.bytes() != content.storedBytes()
            || !original.equals(content.uri()) && !Objects.equals(target, content.uri())))
      throw archiveMismatch(FailureReason.HISTORY_IDENTITY);
    if (record != null
        && (record.getId() != item.historyId()
            || !original.equals(record.getUri()) && !Objects.equals(target, record.getUri())))
      throw archiveMismatch(FailureReason.HISTORY_IDENTITY);
    if (record != null
        && !item.historyFingerprint().equals(LegacyArchiveMoveProof.historyFingerprint(record)))
      throw archiveMismatch(FailureReason.HISTORY_FINGERPRINT);
    var state = new PairedMoveHistory(original, target, references, content, record);
    if (record != null && content != null && state.historyMoved() && !state.ledgerMoved()
        || item.stage() < PhotoMoveState.UPDATING_HISTORY
            && (state.historyMoved() || state.ledgerMoved())
        || !allowErased && item.stage() >= PhotoMoveState.REMAPPED && !state.bothMoved())
      throw archiveMismatch(FailureReason.HISTORY_RELOCATION);
    return state;
  }
}
