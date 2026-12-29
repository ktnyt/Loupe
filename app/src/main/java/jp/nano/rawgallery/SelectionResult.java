package jp.nano.rawgallery;

import java.io.IOException;
import java.util.*;

/** The exact targets presented for sharing, resolved against one selection and star snapshot. */
final class SelectionResult {
  interface Stars {
    Set<String> read(RankingStore.Snapshot snapshot, List<Integer> group) throws IOException;
  }

  private final List<PhotoRepository.Photo> galleryPhotos;
  private final List<List<Integer>> galleryBundles;
  private final Set<String> chosen;
  private final boolean winnersOnly;
  final RankingStore.Snapshot ranks;
  final List<PhotoRepository.Photo> photos = new ArrayList<>();
  final List<List<Integer>> unresolved = new ArrayList<>();
  boolean retryRanking;

  SelectionResult(
      List<PhotoRepository.Photo> galleryPhotos,
      List<List<Integer>> galleryBundles,
      Set<String> selection,
      boolean winnersOnly,
      RankingStore.Snapshot ranks,
      Stars stars) {
    this.galleryPhotos = galleryPhotos;
    this.galleryBundles = galleryBundles;
    this.chosen = Set.copyOf(selection);
    this.winnersOnly = winnersOnly;
    this.ranks = ranks;

    Set<Integer> requested = new LinkedHashSet<>();
    for (int i = 0; i < galleryPhotos.size(); i++)
      if (!galleryPhotos.get(i).isVideo() && chosen.contains(galleryPhotos.get(i).uri.toString()))
        requested.add(i);
    BestShotSelection resolved =
        BestShotSelection.resolve(
            requested,
            galleryBundles,
            winnersOnly,
            group -> {
              try {
                Set<String> best = stars.read(ranks, group);
                Set<Integer> winners = new HashSet<>();
                for (int member : group)
                  if (best.contains(galleryPhotos.get(member).selectionId())) winners.add(member);
                return winners;
              } catch (IllegalArgumentException | IOException e) {
                retryRanking = true;
                return null;
              }
            });
    for (int member : resolved.members) photos.add(galleryPhotos.get(member));
    unresolved.addAll(resolved.unresolved);
  }

  boolean matchesSelection(
      List<PhotoRepository.Photo> photos,
      List<List<Integer>> bundles,
      Set<String> selection,
      boolean bestOnly) {
    return galleryPhotos == photos
        && galleryBundles == bundles
        && winnersOnly == bestOnly
        && chosen.equals(selection);
  }

  boolean sameTargets(SelectionResult other) {
    return !retryRanking
        && !other.retryRanking
        && photos.equals(other.photos)
        && unresolved.equals(other.unresolved);
  }
}
