package jp.nano.rawgallery;

import jp.nano.rawgallery.gallery.LibraryScreen;

/** Main-thread state shared by early arrivals and completed index refreshes. */
final class IndexUpdates {
  private long version;
  private boolean pending;

  long version() {
    return version;
  }

  boolean pending() {
    return pending;
  }

  void published() {
    pending = true;
    version++;
  }

  void retain() {
    pending = true;
  }

  void applied(long readVersion) {
    if (version == readVersion) pending = false;
  }

  boolean canApply(LibraryScreen screen) {
    return pending && (screen == LibraryScreen.ALBUMS || screen.showsPhotoList());
  }
}
