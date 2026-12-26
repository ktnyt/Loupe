package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.spi.ToolProvider;
import jp.nano.rawgallery.camera.CameraDifferentialService;
import jp.nano.rawgallery.camera.CameraDocumentSource;
import jp.nano.rawgallery.camera.CameraImportLedger;
import jp.nano.rawgallery.camera.CameraImportLegacy;
import jp.nano.rawgallery.camera.CameraPhotoImporter;
import jp.nano.rawgallery.camera.CameraPhotoPublisher;
import jp.nano.rawgallery.camera.MountedCameraCard;
import jp.nano.rawgallery.camera.SdUsbReprobeController;
import org.junit.jupiter.api.Test;

/** Guard the direct references removed from the Android layer, including nested types. */
class DependencyBoundaryTest {
  @Test
  void separatedFeaturesDoNotReferBackToTheirCallers() throws Exception {
    var roots = new LinkedHashSet<String>();
    for (var type : List.of(GalleryRemount.class, CameraImportLegacy.class)) {
      roots.add(
          Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
    }
    var args = new ArrayList<>(List.of("-verbose:class", "-filter:none"));
    args.addAll(roots);
    var output = new StringWriter();
    var writer = new PrintWriter(output);
    int result =
        ToolProvider.findFirst("jdeps")
            .orElseThrow()
            .run(writer, writer, args.toArray(String[]::new));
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
            Map.entry(
                OperationTimeline.class,
                Set.of(
                    PhotoMove.class,
                    PhotoMoveStore.class,
                    StagedPhotoTransfer.class,
                    jp.nano.rawgallery.camera.StagedDestinationProbe.class)),
            Map.entry(DiagnosticLog.class, Set.of(PhotoRepository.class)),
            Map.entry(
                SdImportLatency.class,
                Set.of(PhotoRepository.class, PhotoMoveStore.class, CameraImportLedger.class)),
            Map.entry(CameraPhotoPublisher.class, Set.of(CameraPhotoImporter.class)),
            Map.entry(
                StagedPhotoTransfer.class,
                Set.of(PhotoStorageActivity.class, StagedTransferNotification.class)),
            Map.entry(
                StagedTransferQueue.class,
                Set.of(StagedPhotoTransfer.class, PhotoMove.class, PhotoMoveStore.class)),
            Map.entry(PhotoMove.class, Set.of(PhotoMoveService.class, CameraPhotoPublisher.class)),
            Map.entry(PhotoMoveStatus.class, Set.of(PhotoMoveService.class)),
            Map.entry(CameraImportLedger.class, Set.of(PhotoRepository.class)),
            Map.entry(RankingStore.class, Set.of(PhotoRepository.class)),
            Map.entry(
                MountedCameraCard.class,
                Set.of(SdUsbReprobeController.class, CameraPhotoPublisher.class)),
            Map.entry(CameraDocumentSource.class, Set.of(CameraPhotoPublisher.class)),
            Map.entry(MainActivity.class, Set.of(PhotoMoveService.class)),
            Map.entry(PhotoStorageInventoryActivity.class, Set.of(PhotoMoveService.class)),
            Map.entry(ImportedPhotoPreviews.class, Set.of(CameraPhotoPublisher.class)),
            Map.entry(CameraDifferentialService.class, Set.of(CameraPhotoPublisher.class)),
            Map.entry(CameraImportLegacy.class, Set.of(CameraPhotoPublisher.class)),
            Map.entry(cameraClass("SdIndexRecovery"), Set.of(CameraPhotoPublisher.class)),
            Map.entry(cameraClass("SdSavedPhotoRevision"), Set.of(CameraPhotoPublisher.class)));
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

  // Resolve package-private types without initializing Android code on the host.
  private static Class<?> cameraClass(String name) throws ClassNotFoundException {
    return Class.forName(
        "jp.nano.rawgallery.camera." + name, false, DependencyBoundaryTest.class.getClassLoader());
  }

  private static String outer(String name) {
    int suffix = name.indexOf('$');
    return suffix < 0 ? name : name.substring(0, suffix);
  }
}
