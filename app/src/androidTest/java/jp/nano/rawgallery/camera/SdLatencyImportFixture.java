package jp.nano.rawgallery.camera;

import android.content.Context;
import java.io.IOException;
import jp.nano.rawgallery.PhotoStorage;
import jp.nano.rawgallery.SdImportLatency;

/** Supplies synthetic SD bytes to the real importer and publication hook. */
public final class SdLatencyImportFixture {
  private SdLatencyImportFixture() {}

  public static CameraPhotoImporter.Result publish(
      Context context,
      CameraImportLedger ledger,
      SdImportLatency.Attempt attempt,
      CameraImportFile source,
      String folder,
      byte[] bytes,
      String stagedVolume)
      throws IOException {
    CameraPhotoImporter importer =
        stagedVolume == null
            ? new CameraPhotoImporter(context, ledger, PhotoStorage.PRIMARY)
            : new CameraPhotoImporter(
                context, ledger, new CameraImportLedger.StagingTarget(stagedVolume, "feed-face"));
    var metrics = new CameraImportMetrics(context, "sd");
    metrics.latency = attempt;
    importer.setMetrics(metrics);
    return importer.importPhoto(source, out -> out.write(bytes), folder, false, true, () -> false);
  }
}
