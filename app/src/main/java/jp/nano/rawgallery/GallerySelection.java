package jp.nano.rawgallery;

import java.io.IOException;
import java.util.*;

/** Matches temporary selections and open bursts against a refreshed gallery. */
final class GallerySelection {
  private GallerySelection() {}

  static List<Integer> restoreBurstKeys(
      List<String> keys, List<PhotoRepository.Photo> available, List<List<Integer>> groups) {
    if (keys.size() < 2 || new HashSet<>(keys).size() != keys.size()) return null;
    Set<String> expected = new HashSet<>(keys);
    var moved = relocationKeys(keys);
    for (List<Integer> members : groups) {
      if (members.size() != keys.size()) continue;
      Set<String> current = new HashSet<>();
      for (int member : members) current.add(restoredKey(available.get(member), moved));
      if (current.equals(expected)) return new ArrayList<>(members);
    }
    return null;
  }

  static ArrayList<String> selectionKeys(
      Collection<String> chosen, List<PhotoRepository.Photo> available) {
    Set<String> selected = new HashSet<>(chosen);
    ArrayList<String> keys = new ArrayList<>();
    if (selected.isEmpty()) return keys;
    for (PhotoRepository.Photo photo : available)
      if (selected.contains(photo.uri.toString())) keys.add(selectionKey(photo));
    return keys;
  }

  static Set<String> restoreSelection(
      List<String> keys, Collection<String> legacy, List<PhotoRepository.Photo> available) {
    Set<String> result = new LinkedHashSet<>();
    if (keys == null) {
      if (legacy == null) return result;
      Set<String> old = new HashSet<>(legacy);
      for (PhotoRepository.Photo photo : available)
        if (photo.shareSourceRevision == null && old.contains(photo.uri.toString()))
          result.add(photo.uri.toString());
      return result;
    }
    if (keys.isEmpty()) return result;
    Set<String> wanted = new HashSet<>(keys);
    var moved = relocationKeys(keys);
    Map<String, String> matches = new LinkedHashMap<>();
    Set<String> ambiguous = new HashSet<>();
    for (PhotoRepository.Photo photo : available) {
      String key = restoredKey(photo, moved);
      if (!wanted.contains(key)) continue;
      if (matches.putIfAbsent(key, photo.uri.toString()) != null) ambiguous.add(key);
    }
    for (var match : matches.entrySet())
      if (!ambiguous.contains(match.getKey())) result.add(match.getValue());
    return result;
  }

  // Only a recorded move can carry a previous selection across provider rows.
  static Map<String, String> relocationKeys(List<String> keys) {
    Map<String, String> moved = new HashMap<>();
    for (String key : keys) {
      int separator = key.indexOf(':');
      String identity = separator < 0 ? key : key.substring(0, separator);
      moved.merge(identity, key, (a, b) -> "");
    }
    return moved;
  }

  static String restoredKey(PhotoRepository.Photo photo, Map<String, String> moved) {
    String key = selectionKey(photo);
    int separator = key.indexOf(':');
    if (photo.movedIdentity == null || separator < 0) return key;
    String identity = key.substring(0, separator);
    String previous = moved.get(identity);
    if (previous == null) return key;
    // A failed epoch lookup is not a storage transition. Require observations
    // on both sides in addition to the preserved logical identity.
    boolean toSd = key.endsWith(":sd") && previous.startsWith(identity + ":primary:");
    boolean toPhone = key.startsWith(identity + ":primary:") && previous.endsWith(":sd");
    return toSd || toPhone ? previous : key;
  }

  static String selectionKey(PhotoRepository.Photo photo) {
    try {
      if (E2GalleryMetadata.digest(photo) != null) return photo.uri.getQueryParameter("selection");
      String identity = PhotoKeyDigest.sha256(photo.tagSource());
      var revision = photo.shareSourceRevision;
      if (photo.mediaRevision != null) {
        var pin = photo.mediaRevision;
        if (!PhotoStorage.PRIMARY.equals(PhotoStorage.volumeOf(pin.canonical())))
          return identity + ":sd";
        revision = new ShareSourceRevision(pin.epoch(), pin.added(), pin.modified());
      }
      if (revision == null) return identity;
      boolean primary =
          photo.mediaRevision != null
              || PhotoStorage.PRIMARY.equals(PhotoStorage.volumeOf(photo.uri));
      return identity
          + (primary ? ":primary:" : ":volume:")
          + PhotoKeyDigest.sha256(revision.toString());
    } catch (IOException unavailable) {
      throw new IllegalStateException("Could not identify selected photo", unavailable);
    }
  }

  static List<Integer> restoreLegacyBurst(
      List<String> scope, List<PhotoRepository.Photo> photos, List<List<Integer>> bundles) {
    if (scope == null || scope.size() < 2) return null;
    Set<String> expected = new HashSet<>(scope);
    for (List<Integer> members : bundles) {
      if (members.size() != scope.size()) continue;
      Set<String> current = new HashSet<>();
      for (int member : members) current.add(photos.get(member).uri.toString());
      if (current.equals(expected)) return new ArrayList<>(members);
    }
    return null;
  }
}
