package jp.nano.rawgallery;

import java.io.IOException;
import java.util.*;

/** One rank predicate for library rendering and the unapplied filter's result count. */
final class RankedPhotoGroups {
  static List<List<Integer>> filter(
      List<PhotoRepository.Photo> photos,
      List<List<Integer>> groups,
      boolean expanded,
      int filter,
      RankingStore.Snapshot ranks)
      throws IOException {
    if (filter != 0 && ranks.phase() != RankingStore.Phase.READY)
      throw new IllegalStateException("Rank filter requires a loaded snapshot");
    List<List<Integer>> result = new ArrayList<>();
    for (List<Integer> members : groups) {
      if (filter == 0) {
        add(result, members, expanded);
        continue;
      }
      if (members.size() == 1 && photos.get(members.get(0)).isVideo()) continue;
      List<String> ids = new ArrayList<>();
      for (int member : members) ids.add(photos.get(member).selectionId());
      Set<String> selected = ranks.selected(ids);
      for (int i = 0; i < members.size(); i++) {
        if (selected.contains(ids.get(i)) == (filter != 2)) result.add(List.of(members.get(i)));
      }
    }
    return result;
  }

  private static void add(List<List<Integer>> result, List<Integer> members, boolean expanded) {
    if (expanded) for (int member : members) result.add(List.of(member));
    else result.add(members);
  }
}
