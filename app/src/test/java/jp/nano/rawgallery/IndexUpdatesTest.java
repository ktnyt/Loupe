package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import jp.nano.rawgallery.gallery.LibraryScreen;
import org.junit.jupiter.api.Test;

final class IndexUpdatesTest {
  @Test
  void earlierReadCannotConsumeLaterArrival() {
    var updates = new IndexUpdates();
    assertFalse(updates.canApply(LibraryScreen.ALBUMS));
    updates.published();
    long read = updates.version();
    updates.published();
    updates.applied(read);
    assertTrue(updates.pending());
    updates.applied(updates.version());
    assertFalse(updates.pending());
  }

  @Test
  void keepingAnUpdateForTheParentDoesNotPublishANewVersion() {
    var updates = new IndexUpdates();
    long read = updates.version();
    updates.retain();
    assertEquals(read, updates.version());
    for (LibraryScreen screen : LibraryScreen.values()) {
      boolean visible =
          switch (screen) {
            case ALBUMS, BURST, ALL_PHOTOS, ALBUM_PHOTOS -> true;
            case PHOTO, SELECTION, RANKING -> false;
          };
      assertEquals(visible, updates.canApply(screen), screen.name());
    }
    updates.applied(read);
    assertFalse(updates.pending());
  }
}
