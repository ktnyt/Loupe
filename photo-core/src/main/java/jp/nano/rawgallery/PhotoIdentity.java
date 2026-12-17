package jp.nano.rawgallery;

/** Persisted logical identity that survives changes to a photo's location. */
record PhotoIdentity(String archiveKey, String tagSource, long sortTime) {
  PhotoIdentity(String archiveKey, String tagSource) {
    this(archiveKey, tagSource, 0);
  }

  static String legacyArchiveInput(String folder, String name, long size, long modified) {
    return folder + name + ":" + size + ":" + modified;
  }

  static String tagLocationVersion(
      String location, long size, long modified, long added, long created) {
    return location + "\n" + size + ":" + modified + ":" + added + ":" + created;
  }

  static long sortTime(long taken, long storedSortTime, long modified) {
    if (taken > 0) return taken;
    if (storedSortTime > 0) return storedSortTime;
    return modified * 1000;
  }
}
