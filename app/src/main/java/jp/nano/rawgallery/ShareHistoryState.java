package jp.nano.rawgallery;

import java.io.IOException;
import java.util.*;

/** Main-thread state for the last readable history and one deferred refresh. */
final class ShareHistoryState {
  record Update(boolean animate, boolean added) {}

  private Map<String, List<ShareHistoryUi.Item>> items = Collections.emptyMap();
  private boolean loaded, failed, reading, reload;

  boolean loaded() {
    return loaded;
  }

  boolean failed() {
    return failed;
  }

  boolean reading() {
    return reading;
  }

  boolean beginRead() {
    if (reading) {
      reload = true;
      return false;
    }
    reading = true;
    return true;
  }

  // A failed read keeps the last good snapshot. An empty result replaces it.
  Update finishRead(Map<String, List<ShareHistoryUi.Item>> result) {
    reading = false;
    failed = result == null;
    if (failed) return new Update(false, false);
    boolean animate = loaded;
    boolean added = false;
    if (animate) {
      for (var entry : result.entrySet()) {
        if (ShareHistoryUi.added(
            items.getOrDefault(entry.getKey(), Collections.emptyList()), entry.getValue())) {
          added = true;
          break;
        }
      }
    }
    items = result;
    loaded = true;
    return new Update(animate, added);
  }

  boolean takeReload() {
    boolean requested = reload;
    reload = false;
    return requested;
  }

  List<ShareHistoryUi.Item> itemsFor(PhotoRepository.Photo photo) {
    try {
      var current = items.getOrDefault(photo.historyId(), Collections.emptyList());
      if (photo.records == null || !photo.recordsCurrent()) return current;
      for (String key : photo.records.aliases()) {
        if (!key.equals(photo.records.history()) && items.containsKey(key))
          current = ShareHistoryUi.merge(items.get(key), current);
      }
      return current;
    } catch (IOException unavailable) {
      return Collections.emptyList();
    }
  }
}
