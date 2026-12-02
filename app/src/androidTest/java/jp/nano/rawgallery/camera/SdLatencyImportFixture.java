package jp.nano.rawgallery.camera;

import android.content.ContentResolver;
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
    return publish(context, ledger, attempt, source, folder, bytes, stagedVolume, null);
  }

  public static CameraPhotoImporter.Result publish(
      Context context,
      CameraImportLedger ledger,
      SdImportLatency.Attempt attempt,
      CameraImportFile source,
      String folder,
      byte[] bytes,
      String stagedVolume,
      ContentResolver gatedWrites)
      throws IOException {
    CameraPhotoImporter importer =
        stagedVolume == null
            ? new CameraPhotoImporter(context, ledger, PhotoStorage.PRIMARY)
            : new CameraPhotoImporter(
                context, ledger, new CameraImportLedger.StagingTarget(stagedVolume, "feed-face"));
    if (gatedWrites != null) holdPublicationReturn(importer, gatedWrites);
    var metrics = new CameraImportMetrics(context, "sd");
    metrics.latency = attempt;
    importer.setMetrics(metrics);
    return importer.importPhoto(source, out -> out.write(bytes), folder, false, true, () -> false);
  }

  private static void holdPublicationReturn(
      CameraPhotoImporter importer, ContentResolver gatedWrites) {
    try {
      var publisher = CameraPhotoImporter.class.getDeclaredField("publisher");
      publisher.setAccessible(true);
      var resolver = CameraPhotoPublisher.class.getDeclaredField("resolver");
      resolver.setAccessible(true);
      // Keep the actual app context and version lookup on the real provider.
      resolver.set(publisher.get(importer), gatedWrites);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError("configure fixture-only publisher resolver", failure);
    }
  }
}
