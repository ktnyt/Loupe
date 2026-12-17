package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.spi.ToolProvider;
import jp.nano.rawgallery.camera.CameraDocumentSource;
import jp.nano.rawgallery.camera.CameraImportLedger;
import jp.nano.rawgallery.camera.CameraPhotoImporter;
import jp.nano.rawgallery.camera.CameraPhotoPublisher;
import jp.nano.rawgallery.camera.MountedCameraCard;
import jp.nano.rawgallery.camera.SdUsbReprobeController;
import org.junit.jupiter.api.Test;

/** Guard the direct references removed from the Android layer, including nested types. */
class DependencyBoundaryTest {
  @Test
  void separatedFeaturesDoNotReferBackToTheirCallers() throws Exception {
    var classes =
        Path.of(GalleryRemount.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    var output = new StringWriter();
    var writer = new PrintWriter(output);
    int result =
        ToolProvider.findFirst("jdeps")
            .orElseThrow()
            .run(writer, writer, "-verbose:class", "-filter:none", classes.toString());
    assertEquals(0, result, output::toString);
    var dependencies = new HashMap<String, Set<String>>();
    for (String line : output.toString().lines().toList()) {
      var parts = line.strip().split("\\s+");
      if (parts.length < 4 || !parts[1].equals("->") || !parts[0].startsWith("jp.nano.rawgallery."))
        continue;
      dependencies
          .computeIfAbsent(outer(parts[0]), ignored -> new HashSet<>())
          .add(outer(parts[2]));
    }
    Map<Class<?>, Set<Class<?>>> rules =
        Map.ofEntries(
            Map.entry(GalleryRemount.class, Set.of(StorageDiagnostics.class)),
            Map.entry(StorageDiagnostics.class, Set.of(GalleryRemount.class)),
            Map.entry(
                StorageChangeMonitor.class, Set.of(GalleryRemount.class, StorageDiagnostics.class)),
            Map.entry(PhotoRepository.class, Set.of(TagStore.class, CameraPhotoPublisher.class)),
            Map.entry(DiagnosticLog.class, Set.of(PhotoRepository.class)),
            Map.entry(
                SdImportLatency.class,
                Set.of(PhotoRepository.class, PhotoMoveStore.class, CameraImportLedger.class)),
            Map.entry(CameraPhotoPublisher.class, Set.of(CameraPhotoImporter.class)),
            Map.entry(
                StagedPhotoTransfer.class,
                Set.of(PhotoStorageActivity.class, StagedTransferNotification.class)),
            Map.entry(PhotoMove.class, Set.of(PhotoMoveService.class, CameraPhotoPublisher.class)),
            Map.entry(PhotoMoveStatus.class, Set.of(PhotoMoveService.class)),
            Map.entry(CameraImportLedger.class, Set.of(PhotoRepository.class)),
            Map.entry(RankingStore.class, Set.of(PhotoRepository.class)),
            Map.entry(
                MountedCameraCard.class,
                Set.of(SdUsbReprobeController.class, CameraPhotoPublisher.class)),
            Map.entry(CameraDocumentSource.class, Set.of(CameraPhotoPublisher.class)),
            Map.entry(
                Class.forName(
                    "jp.nano.rawgallery.camera.SdSavedPhotoRevision",
                    false,
                    getClass().getClassLoader()),
                Set.of(CameraPhotoPublisher.class)));
    rules.forEach(
        (source, forbidden) -> {
          var actual = dependencies.get(source.getName());
          assertNotNull(actual, source.getName());
          for (var target : forbidden)
            assertFalse(
                actual.contains(target.getName()),
                () -> source.getName() + " -> " + target.getName());
        });
  }

  private static String outer(String name) {
    int suffix = name.indexOf('$');
    return suffix < 0 ? name : name.substring(0, suffix);
  }
}
