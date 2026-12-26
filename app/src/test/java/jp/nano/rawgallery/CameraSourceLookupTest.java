package jp.nano.rawgallery;

import static android.Manifest.permission.ACCESS_MEDIA_LOCATION;
import static android.Manifest.permission.READ_EXTERNAL_STORAGE;
import static android.Manifest.permission.READ_MEDIA_IMAGES;
import static android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import jp.nano.rawgallery.CameraQuickImportSources.Profile;
import jp.nano.rawgallery.CameraQuickImportSources.SdSource;
import jp.nano.rawgallery.CameraQuickImportSources.SdState;
import jp.nano.rawgallery.CameraQuickImportSources.Sources;
import jp.nano.rawgallery.CameraSourceLookup.Route;
import org.junit.jupiter.api.Test;

class CameraSourceLookupTest {
  private final CameraSourceLookup normal = new CameraSourceLookup("dst", null, 7, false);
  private final Profile wifi = new Profile("first", "camera");

  @Test
  void sdRequestsDoNotFallBackToUsbOrWifi() {
    assertTrue(normal.preferUsb(true));
    assertFalse(normal.preferUsb(false));
    for (var lookup :
        List.of(
            new CameraSourceLookup("dst", "dst", 7, false),
            new CameraSourceLookup("dst", null, 7, true))) {
      assertFalse(lookup.preferUsb(true));
      assertEquals(
          Route.PICK_SD,
          new CameraSourceLookup.Result(lookup, new Sources(null, List.of(wifi)), null, null)
              .route(null));
    }
  }

  @Test
  void recheckDestinationAndAttachmentBeforeStarting() {
    assertTrue(normal.matchesDestination("dst", null));
    assertFalse(normal.matchesDestination("other", null));
    assertFalse(normal.matchesDestination("dst", "previous"));
    assertFalse(
        new CameraSourceLookup("dst", "previous", 7, false).matchesDestination("dst", "dst"));
    var picked = new SdImportRequest(null, null, "dst", "JPEG", 7, true, "old");
    assertTrue(picked.matchesSelection("dst", 7, "old"));
    assertFalse(picked.matchesSelection("dst", 8, "old"));
    assertFalse(picked.matchesSelection("other", 7, "old"));
    assertFalse(picked.matchesSelection("dst", 7, "new"));
  }

  @Test
  void ambiguityAtEitherCheckRequiresSelection() {
    var ambiguous = new SdSource(SdState.AMBIGUOUS, null, "dst");
    var absent = new SdSource(SdState.DISCONNECTED, null, "dst");
    assertEquals(Route.PICK_SD, result(Sources.fromSd(ambiguous, List.of(wifi))).route(absent));
    assertEquals(Route.PICK_SD, result(Sources.fromSd(absent, List.of(wifi))).route(ambiguous));
    assertEquals(Route.WIFI, result(Sources.fromSd(absent, List.of(wifi))).route(absent));
  }

  private CameraSourceLookup.Result result(Sources sources) {
    return new CameraSourceLookup.Result(normal, sources, null, null);
  }

  @Test
  void missingRegistryDiffersFromNoProfiles() {
    assertEquals(Route.LOOKUP_FAILED, result(null).route(null));
    assertEquals(Route.REGISTER, result(new Sources(null, List.of())).route(null));
    assertEquals(Route.WIFI, result(new Sources(null, List.of(wifi))).route(null));
    assertEquals(
        Route.CHOOSE_WIFI,
        result(new Sources(null, List.of(wifi, new Profile("2", "second")))).route(null));
  }

  @Test
  void partialPhotoAccessIsInsufficientForOriginals() {
    var legacy = new SdImportAccess.Permissions(READ_EXTERNAL_STORAGE, null);
    var images = new SdImportAccess.Permissions(READ_MEDIA_IMAGES, null);
    var selectable =
        new SdImportAccess.Permissions(READ_MEDIA_IMAGES, READ_MEDIA_VISUAL_USER_SELECTED);
    assertArrayEquals(
        new String[] {READ_EXTERNAL_STORAGE, ACCESS_MEDIA_LOCATION}, legacy.missing(p -> -1));
    assertArrayEquals(
        new String[] {READ_MEDIA_IMAGES, ACCESS_MEDIA_LOCATION}, images.missing(p -> -1));
    assertArrayEquals(
        new String[] {READ_MEDIA_IMAGES, READ_MEDIA_VISUAL_USER_SELECTED},
        selectable.missing(p -> READ_MEDIA_IMAGES.equals(p) ? -1 : 0));
    assertEquals(
        SdImportAccess.NEED_PHOTOS, selectable.check(p -> READ_MEDIA_IMAGES.equals(p) ? -1 : 0));
    assertEquals(
        SdImportAccess.NEED_ORIGINALS,
        selectable.check(p -> ACCESS_MEDIA_LOCATION.equals(p) ? -1 : 0));
    assertEquals(SdImportAccess.GRANTED, selectable.check(p -> 0));
    assertEquals(0, selectable.missing(p -> 0).length);
  }
}
