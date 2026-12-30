package jp.nano.rawgallery;

import android.net.Uri;
import java.io.IOException;
import java.util.*;

/** A live view may grow only when one new bundle still contains every original frame. */
record LiveBurst(List<Integer> members, Map<Uri, Uri> locations) {
  static LiveBurst match(
      List<PhotoRepository.Photo> before, List<Integer> open, GalleryIndex.Snapshot next)
      throws IOException {
    Map<String, PhotoRepository.Photo> previous = new HashMap<>();
    Set<Uri> locations = new HashSet<>();
    List<String> keys = new ArrayList<>();
    for (int i : open) {
      var photo = before.get(i);
      if (!locations.add(photo.uri) || previous.put(photo.archiveKey(), photo) != null) return null;
      keys.add(GallerySelection.selectionKey(photo));
    }
    var moves = GallerySelection.relocationKeys(keys);
    List<Integer> found = null;
    Map<Uri, Uri> mapped = new HashMap<>();
    for (var group : next.bundles) {
      for (int index : group) {
        var photo = next.photos.get(index);
        if (!locations.contains(photo.uri) && photo.movedIdentity == null) continue;
        var old = previous.get(photo.archiveKey());
        if (old == null) continue;
        if (!GallerySelection.selectionKey(old).equals(GallerySelection.restoredKey(photo, moves)))
          return null;
        if (found != null && found != group || mapped.put(old.uri, photo.uri) != null) return null;
        found = group;
      }
    }
    if (found == null || mapped.size() != open.size()) return null;
    // A duplicated archive identity would make selecting one frame affect another.
    Set<String> ids = new HashSet<>();
    for (int index : found) if (!ids.add(next.photos.get(index).archiveKey())) return null;
    return new LiveBurst(List.copyOf(found), mapped);
  }
}
