package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class PhotoMoveRevisionTest {
  private static final String STORED = "a.jpg\nDCIM/\nimage/jpeg\n123\n34\n-1\n0\n51\n64";
  private final PhotoMoveRevision current =
      new PhotoMoveRevision("a.jpg", "DCIM/", "image/jpeg", 123, 34, -1, 0, 51, 64);

  @Test
  void onlyUnambiguousPublishedLocationsCanBeProbed() {
    assertEquals(current, PhotoMoveRevision.decodePublished(STORED));
    for (String malformed :
        List.of(
            STORED.replace("a.jpg", "old\na.jpg"), STORED.replace("a.jpg", "../a.jpg"),
            STORED.replace("DCIM/", "DCIM/../"), STORED.replace("DCIM/", "/DCIM/"),
            STORED.replace("123", "0123"), STORED.replace("64", "unknown")))
      org.junit.jupiter.api.Assertions.assertNull(PhotoMoveRevision.decodePublished(malformed));
  }

  @Test
  void preservesJournalValuesAndLabels() {
    assertEquals(STORED, current.encode());
    assertEquals(0, current.differences(64L, STORED));
    assertEquals("target_pin", PhotoMoveState.FailureReason.TARGET_PIN.code());
    assertEquals(
        List.of(0, 1, 2, 3, 4, 5),
        List.of(
            PhotoMoveState.QUEUED,
            PhotoMoveState.COPYING,
            PhotoMoveState.VERIFIED,
            PhotoMoveState.UPDATING_HISTORY,
            PhotoMoveState.REMAPPED,
            PhotoMoveState.DONE));
  }

  @Test
  void permitsOnlyStrictGenerationAdvancesOverAnExactJournalRevision() {
    String previous = STORED.replace("64", "63");
    assertTrue(current.onlyGenerationAdvanced(63L, previous));
    assertFalse(current.onlyGenerationAdvanced(64L, STORED));
    assertFalse(current.onlyGenerationAdvanced(65L, STORED.replace("64", "65")));
    assertFalse(current.onlyGenerationAdvanced(50L, STORED.replace("64", "50")));
    assertFalse(current.onlyGenerationAdvanced(null, null));
    assertFalse(current.onlyGenerationAdvanced(62L, previous));
    String[] fields = previous.split("\n");
    for (int i = 0; i < fields.length; i++) {
      String[] altered = fields.clone();
      altered[i] += "0";
      assertFalse(current.onlyGenerationAdvanced(63L, String.join("\n", altered)));
    }
    var ambiguous = new PhotoMoveRevision("a\nb", "DCIM/", "image/jpeg", 123, 34, -1, 0, 51, 64);
    assertFalse(ambiguous.onlyGenerationAdvanced(63L, ambiguous.encode().replace("64", "63")));
  }

  @Test
  void identifiesIndividualFieldsWithStableTimelineBits() {
    var labels =
        List.of(
            "display_name",
            "relative_path",
            "mime_type",
            "size",
            "date_modified",
            "date_added",
            "date_taken",
            "generation_added",
            "generation_modified");
    for (int i = 0; i < labels.size(); i++) {
      String[] parts = STORED.split("\n");
      parts[i] = i < 3 ? "private" : "987";
      int diff = current.differences(64L, String.join("\n", parts));
      assertEquals(1 << (i < 3 ? i + 1 : i + 2), diff);
      assertEquals(List.of(labels.get(i)), PhotoMoveRevision.fieldNames(diff));
    }
    assertEquals(1, current.differences(63L, STORED));
    assertEquals(
        List.of("pin_generation_modified", "generation_modified"),
        PhotoMoveRevision.fieldNames(current.differences(63L, STORED.replace("64", "63"))));
  }

  @Test
  void avoidsGuessingTextBoundariesAndStillComparesNumericSuffix() {
    var embedded = new PhotoMoveRevision("a\nb", "DCIM/", "image/jpeg", 123, 34, -1, 0, 51, 64);
    assertEquals(0, embedded.differences(64L, embedded.encode()));
    assertEquals(
        List.of("version_text_ambiguous", "size"),
        PhotoMoveRevision.fieldNames(
            current.differences(64L, embedded.encode().replace("123", "999"))));
  }

  @Test
  void distinguishesReadbackFromJournalComparison() {
    var before = new PhotoMoveRevision("a.jpg", "DCIM/", "image/jpeg", 123, 34, -1, 0, 51, 63);
    assertEquals(
        List.of("generation_modified", "is_pending"),
        PhotoMoveRevision.fieldNames(current.readbackDifferences(before, true)));
    assertEquals(
        List.of("is_pending"),
        PhotoMoveRevision.fieldNames(current.readbackDifferences(current, true)));
  }

  @Test
  void rejectsMalformedNumbersWithoutInventingChanges() {
    for (String version :
        List.of(
            "",
            "short",
            STORED + "\nsecret",
            STORED.replace("123", "0123"),
            STORED.replace("64", "9223372036854775808"))) {
      assertEquals(
          List.of("version_unavailable"),
          PhotoMoveRevision.fieldNames(current.differences(64L, version)));
    }
    assertEquals(
        List.of("pin_generation_modified", "version_unavailable"),
        PhotoMoveRevision.fieldNames(current.differences(null, null)));
  }
}
