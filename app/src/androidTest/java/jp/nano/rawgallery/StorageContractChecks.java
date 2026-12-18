package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import java.util.List;

/** Each check owns its fixtures. Restart and activity lifecycle checks run separately. */
final class StorageContractChecks {
  private static final List<String> MODES =
      List.of(
          "camera-history-migration",
          "confidence-store",
          "camera-ledger",
          "camera-ledger-teardown",
          "index-signature",
          "removable-album-persistence",
          "tags",
          "automatic");

  static String runIfRequested(Instrumentation test, String mode) throws Exception {
    if (!"storage-contracts".equals(mode)) {
      return MODES.contains(mode) ? run(test, mode) : null;
    }
    StringBuilder completed = new StringBuilder("PASS");
    for (String member : MODES) {
      Bundle progress = new Bundle();
      progress.putString("storage_check", member);
      test.sendStatus(0, progress);
      String result = run(test, member);
      progress.putString("stream", result);
      test.sendStatus(0, progress);
      completed.append(' ').append(member);
    }
    return completed.toString();
  }

  private static String run(Instrumentation test, String mode) throws Exception {
    Context context = test.getTargetContext();
    String result =
        switch (mode) {
          case "camera-history-migration" -> CameraSyncHistoryMigrationCheck.run(context);
          case "confidence-store" -> ConfidenceStoreChecks.run(context);
          case "camera-ledger" -> CameraImportLedgerChecks.run(test);
          case "camera-ledger-teardown" -> CameraImportLedgerChecks.checkTeardown(test);
          case "index-signature" -> IndexSignatureChecks.run(context);
          case "removable-album-persistence" ->
              "PASS removable album persistence: " + RemovableAlbumPersistenceChecks.run(context);
          case "tags" -> "PASS " + TagStoreChecks.run(context);
          case "automatic" ->
              "PASS " + AutomaticTagChecks.run(context) + BatchTagChecks.run(context);
          default -> throw new AssertionError(mode);
        };
    boolean passed =
        switch (mode) {
          case "camera-history-migration" -> result.equals("PASS CameraSync history migration");
          case "confidence-store" -> result.startsWith("PASS confidence SQLite:");
          case "camera-ledger" -> result.startsWith("PASS camera ledger:");
          case "camera-ledger-teardown" -> result.startsWith("PASS camera ledger teardown:");
          default -> result.startsWith("PASS ");
        };
    if (!passed) throw new AssertionError(mode);
    return result;
  }
}
