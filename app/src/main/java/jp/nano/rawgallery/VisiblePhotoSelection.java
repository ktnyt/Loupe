package jp.nano.rawgallery;

import java.util.List;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;

/** Temporary URI selection. Resolve indices against the current gallery on each operation. */
final class VisiblePhotoSelection {
  private final Set<String> selected;
  private final IntFunction<String> uri;
  private final IntPredicate video;
  private final IntPredicate pending;

  VisiblePhotoSelection(
      Set<String> selected, IntFunction<String> uri, IntPredicate video, IntPredicate pending) {
    this.selected = selected;
    this.uri = uri;
    this.video = video;
    this.pending = pending;
  }

  boolean tileSelected(List<Integer> members) {
    for (int member : members) if (!selected.contains(uri.apply(member))) return false;
    return !members.isEmpty();
  }

  // The caller checks availability for the whole tile before a single tap.
  boolean toggleTile(List<Integer> members) {
    if (video.test(members.get(0))) return false;
    boolean remove = tileSelected(members);
    for (int member : members) change(member, remove);
    return true;
  }

  boolean allSelected(List<List<Integer>> displayed) {
    boolean hasPhotos = false;
    for (List<Integer> members : displayed) {
      if (video.test(members.get(0))) continue;
      hasPhotos = true;
      if (!tileSelected(members)) return false;
    }
    return hasPhotos;
  }

  void toggleAll(List<List<Integer>> displayed) {
    boolean remove = allSelected(displayed);
    // Pending photos count towards the label, but cannot be changed by a bulk action.
    for (List<Integer> members : displayed)
      for (int member : members)
        if (!video.test(member) && !pending.test(member)) change(member, remove);
  }

  private void change(int member, boolean remove) {
    String key = uri.apply(member);
    if (remove) selected.remove(key);
    else selected.add(key);
  }
}
