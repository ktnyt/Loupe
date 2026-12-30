package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class ExactRecordMigrationTest {
  private static final String LOCATION = "storage://sd/Pictures/a.raw\n100:1234";
  private static final PhotoContents.Identity ID =
      new PhotoContents.Identity("content", 100, "primary", "primary", "primary");

  @Test
  void matchesOnlyCompleteLocationAndRetainsDistinctHistoryKeys() {
    var matches = new ExactRecordMigration.Matches();
    matches.source(LOCATION, "selection", true, false);
    matches.source(LOCATION, "both", true, true);
    matches.source(LOCATION, "history", false, true);
    matches.source(LOCATION, "none", false, false);
    for (String different :
        List.of(
            LOCATION.replace("sd", "other"),
            LOCATION.replace("Pictures", "other"),
            LOCATION.replace("a.raw", "b.raw"),
            LOCATION.replace("100", "101"),
            LOCATION.replace("1234", "1235"))) {
      assertFalse(matches.observe(different, "other", "other"));
    }
    assertTrue(matches.observe(LOCATION, "current", "snapshot"));
    assertEquals(
        Map.of("selection", "content", "both", "content", "history", "content"),
        matches.additions(Map.of("snapshot", ID), Map.of()));
    assertTrue(matches.additions(Map.of(), Map.of()).isEmpty());
    assertEquals(
        Map.of("history", "content"),
        matches.additions(
            Map.of("snapshot", ID), Map.of("selection", "another", "both", "content")));
  }

  @Test
  void skipsStillVisibleOrAmbiguousKeys() {
    var matches = new ExactRecordMigration.Matches();
    matches.source(LOCATION, "old", true, true);
    matches.source("second", "old", true, true);
    matches.observe(LOCATION, "current", "snapshot");
    matches.observe("second", "other", "second");
    assertTrue(matches.additions(Map.of("snapshot", ID), Map.of()).isEmpty());
    var visible = new ExactRecordMigration.Matches();
    visible.source(LOCATION, "old", true, true);
    visible.observe(LOCATION, "current", "snapshot");
    visible.observe("elsewhere", "old", "another");
    assertTrue(visible.additions(Map.of("snapshot", ID), Map.of()).isEmpty());
  }
}
