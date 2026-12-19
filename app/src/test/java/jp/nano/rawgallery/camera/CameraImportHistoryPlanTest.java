package jp.nano.rawgallery.camera;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import jp.nano.rawgallery.camera.CameraImportHistoryPlan.Destination;
import jp.nano.rawgallery.camera.CameraImportHistoryPlan.Entry;
import org.junit.jupiter.api.Test;

class CameraImportHistoryPlanTest {
  private static final String FIRST = "content://media/external/images/media/1";
  private static final String SECOND = "content://media/external/images/media/2";
  private static final Entry PHOTO = new Entry("photo.JPG", 100, 20, FIRST, false);
  private static final Destination PUBLISHED = new Destination(100, true);

  @Test
  void onlyTheTwoNewFilesNeedContentAmong4802Candidates() {
    var entries = new ArrayList<Entry>();
    var destinations = new HashMap<String, Destination>();
    for (int i = 0; i < 4800; i++) {
      String uri = "content://media/external/images/media/" + (i + 1);
      entries.add(new Entry("photo" + i + ".JPG", 100, 20, uri, false));
      destinations.put(uri, PUBLISHED);
    }
    var plan = new CameraImportHistoryPlan(entries, destinations);
    var unknown = new ArrayList<Integer>();
    for (int i = 0; i < 4802; i++) {
      if (!plan.known("photo" + i + ".JPG", 100, 20, false, null, -1)) unknown.add(i);
    }
    assertEquals(List.of(4800, 4801), unknown);
  }

  @Test
  void stoppingAfterAPartialScanPreservesEvidenceForTheNextPass() {
    var rows = new ArrayList<Entry>();
    var destinations = new HashMap<String, Destination>();
    for (int i = 0; i < 20; i++) {
      String uri = "content://media/external/images/media/" + (i + 1);
      rows.add(new Entry(i + ".JPG", 100, 20, uri, false));
      destinations.put(uri, PUBLISHED);
    }
    var originalRows = List.copyOf(rows);
    var originalDestinations = Map.copyOf(destinations);
    var plan = new CameraImportHistoryPlan(rows, destinations);
    for (int i = 0; i < 19; i++) assertTrue(plan.known(i + ".JPG", 100, 20, false, null, -1));
    assertEquals(originalRows, rows);
    assertEquals(originalDestinations, destinations);
    var restarted = new CameraImportHistoryPlan(rows, destinations);
    for (int i = 0; i < 20; i++) assertTrue(restarted.known(i + ".JPG", 100, 20, false, null, -1));
  }

  @Test
  void strictVerificationAndChangedMetadataRequireContent() {
    var plan = new CameraImportHistoryPlan(List.of(PHOTO), Map.of(FIRST, PUBLISHED));
    assertTrue(plan.known("photo.JPG", 100, 20, false, null, -1));
    assertFalse(plan.known("photo.JPG", 100, 20, true, null, -1));
    assertFalse(plan.known("photo.JPG", 101, 20, false, null, -1));
    assertFalse(plan.known("photo.JPG", 100, 21, false, null, -1));
    assertFalse(plan.known("other.JPG", 100, 20, false, null, -1));
  }

  @Test
  void anExactPublishedDestinationIsRequiredEvenWhenAnotherHasTheSameSize() {
    var destinations = new HashMap<>(Map.of(FIRST, PUBLISHED, SECOND, PUBLISHED));
    var plan = new CameraImportHistoryPlan(List.of(PHOTO), destinations);
    assertTrue(plan.known("photo.JPG", 100, 20, false, null, -1));
    destinations.remove(FIRST);
    assertFalse(plan.known("photo.JPG", 100, 20, false, null, -1));
    destinations.put(FIRST, new Destination(100, false));
    assertFalse(plan.known("photo.JPG", 100, 20, false, null, -1));
    assertFalse(
        new CameraImportHistoryPlan(List.of(PHOTO), null)
            .known("photo.JPG", 100, 20, false, null, -1));
  }

  @Test
  void duplicateEvidenceIsSafeOnlyForOneUnambiguousUndeletedUri() {
    var destinations = Map.of(FIRST, PUBLISHED, SECOND, PUBLISHED);
    var placeholder = new Entry("photo.JPG", 100, 20, "existing", false);
    var duplicate = new Entry("photo.JPG", 100, 20, FIRST, false);
    var conflict = new Entry("photo.JPG", 100, 20, SECOND, false);
    var deleted = new Entry("photo.JPG", 100, 20, FIRST, true);
    for (var extra : List.of(duplicate, placeholder)) {
      assertTrue(
          new CameraImportHistoryPlan(List.of(PHOTO, extra), destinations)
              .known("photo.JPG", 100, 20, false, null, -1));
    }
    assertFalse(
        new CameraImportHistoryPlan(List.of(placeholder), destinations)
            .known("photo.JPG", 100, 20, false, null, -1));
    for (var extra : List.of(conflict, deleted)) {
      assertFalse(
          new CameraImportHistoryPlan(List.of(PHOTO, extra), destinations)
              .known("photo.JPG", 100, 20, false, null, -1));
    }
  }

  @Test
  void aRepairedJpegRequiresTheReceiptForItsOwnUriAndStoredSize() {
    var plan =
        new CameraImportHistoryPlan(
            List.of(PHOTO), Map.of(FIRST, new Destination(105, true), SECOND, PUBLISHED));
    assertFalse(plan.known("photo.JPG", 100, 20, false, null, -1));
    assertTrue(plan.known("photo.JPG", 100, 20, false, FIRST, 105));
    assertFalse(plan.known("photo.JPG", 100, 20, false, SECOND, 105));
    assertFalse(
        plan.known("photo.JPG", 100, 20, false, "content://media/external/images/media/3", 105));
    assertFalse(plan.known("photo.JPG", 100, 20, false, FIRST, 104));
  }
}
