package jp.nano.rawgallery;

import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Adds verified SD publications to browse results while the durable index inspects metadata. */
final class EarlyGallery {
  private static final int QUERY_BATCH = 128;
  private static final String[] COLUMNS = {
    MediaStore.MediaColumns._ID,
    MediaStore.MediaColumns.VOLUME_NAME,
    MediaStore.MediaColumns.DISPLAY_NAME,
    MediaStore.MediaColumns.RELATIVE_PATH,
    MediaStore.MediaColumns.SIZE,
    MediaStore.MediaColumns.DATE_MODIFIED,
    MediaStore.MediaColumns.GENERATION_ADDED,
    MediaStore.MediaColumns.GENERATION_MODIFIED,
    MediaStore.MediaColumns.IS_PENDING,
    MediaStore.MediaColumns.IS_TRASHED,
    MediaStore.MediaColumns.DATE_TAKEN,
    MediaStore.MediaColumns.DATE_ADDED,
    MediaStore.MediaColumns.OWNER_PACKAGE_NAME
  };

  private static final Comparator<PhotoRepository.Photo> ORDER =
      Comparator.comparingLong(PhotoRepository.Photo::sortTime)
          .reversed()
          .thenComparing(photo -> photo.name);
  private static final Map<Uri, Entry> pending = new LinkedHashMap<>();
  private static final Map<Uri, Moved> moved = new LinkedHashMap<>();

  private record Entry(PhotoRepository.Photo photo, String path, String folder) {
    Entry(PhotoRepository.Photo photo) {
      this(photo, PhotoIdentityIndex.path(photo), album(photo));
    }

    Entry withDates(Cursor row) {
      if (photo.modified != EarlyPublication.UNREAD_DATE) return this;
      long taken = row.getLong(10);
      return new Entry(
          new PhotoRepository.Photo(
              photo.uri,
              photo.name,
              photo.folder,
              photo.size,
              row.getLong(5),
              taken > 0 ? taken : photo.taken,
              SyncPolicy.secondsToMillis(row.getLong(11)),
              0,
              photo.movedIdentity,
              photo.mediaRevision));
    }

    boolean sameRevision(PhotoRepository.Photo indexed) {
      return indexed.size == photo.size
          && (indexed.mediaRevision == null
              ? indexed.modified == photo.modified
                  && (indexed.added == 0 || indexed.added == photo.added)
              : indexed.mediaRevision.equals(photo.mediaRevision));
    }
  }

  private record Moved(Uri source, String sourcePath, PhotoIdentity identity, Entry target) {}

  private EarlyGallery() {}

  static synchronized void add(PhotoRepository.Photo photo) {
    pending.put(photo.mediaRevision.canonical(), new Entry(photo));
  }

  static synchronized void move(Uri source, PhotoIdentity identity, PhotoRepository.Photo target) {
    Entry old = pending.remove(source);
    if (old == null)
      old =
          pending.remove(
              ContentUris.withAppendedId(
                  MediaStore.Images.Media.getContentUri(PhotoStorage.volumeOf(source)),
                  ContentUris.parseId(source)));
    if (old == null) {
      // Staged ORI uses the files collection for its canonical URI.
      old =
          pending.remove(
              ContentUris.withAppendedId(
                  MediaStore.Files.getContentUri(PhotoStorage.volumeOf(source)),
                  ContentUris.parseId(source)));
    }
    Entry entry = new Entry(target);
    pending.put(target.mediaRevision.canonical(), entry);
    moved.put(source, new Moved(source, old == null ? null : old.path, identity, entry));
  }

  /** Only retire entries represented in the committed index, including a SAF alias if selected. */
  static void published(List<PhotoRepository.Photo> photos) {
    List<Entry> entries;
    List<Moved> moves;
    synchronized (EarlyGallery.class) {
      if (pending.isEmpty() && moved.isEmpty()) return;
      entries = new ArrayList<>(pending.values());
      moves = new ArrayList<>(moved.values());
    }
    Map<String, Entry> byPath = entriesByPath(entries);
    Suppressions suppressed = new Suppressions(moves);
    Set<Entry> represented = new HashSet<>();
    Set<Moved> sources = new HashSet<>();
    Set<String> names = names(entries);
    for (var photo : photos) {
      Entry entry = names.contains(photo.name) ? byPath.get(PhotoIdentityIndex.path(photo)) : null;
      if (entry != null && entry.sameRevision(photo)) represented.add(entry);
      Moved move = suppressed.source(photo);
      if (move != null) sources.add(move);
    }
    synchronized (EarlyGallery.class) {
      for (Entry entry : represented) pending.remove(entry.photo.mediaRevision.canonical(), entry);
      // An inventory taken before a move may publish after it. Keep hiding its source until a
      // complete inventory represents the move or omits the source.
      for (Moved move : moves) if (!sources.contains(move)) moved.remove(move.source, move);
    }
  }

  static List<GalleryIndex.Album> albums(Context context, List<GalleryIndex.Album> albums) {
    Changes changes = changes(context, null, "すべて");
    if (changes.empty()) return albums;
    Map<String, List<Entry>> additions = new HashMap<>();
    for (Entry entry : changes.entries)
      additions.computeIfAbsent(entry.folder, ignored -> new ArrayList<>()).add(entry);
    Set<String> affected = new HashSet<>(additions.keySet());
    for (Moved move : changes.suppressions.byUri.values()) affected.add(move.target.folder);
    List<GalleryIndex.Album> result = new ArrayList<>(albums.size() + additions.size());
    Map<String, GalleryIndex.Album> unavailable = new HashMap<>();
    for (var album : albums) {
      if (!affected.contains(album.folder)) result.add(album);
      else if (album.cover == null) unavailable.put(album.folder, album);
    }
    try (GalleryIndex catalog = new GalleryIndex(context)) {
      for (String folder : affected) {
        GalleryIndex.Snapshot snapshot = catalog.load(folder, "すべて");
        merge(snapshot, additions.getOrDefault(folder, List.of()), changes.suppressions);
        if (!snapshot.photos.isEmpty()) {
          result.add(
              new GalleryIndex.Album(folder, snapshot.photos.size(), snapshot.photos.get(0)));
        } else if (unavailable.containsKey(folder)) {
          result.add(unavailable.get(folder));
        }
      }
    }
    result.sort(
        Comparator.comparingLong((GalleryIndex.Album album) -> album.position)
            .reversed()
            .thenComparing(album -> album.folder));
    return result;
  }

  static void merge(
      Context context,
      GalleryIndex.Snapshot snapshot,
      String folder,
      String camera,
      SdImportLatency.IndexObservations observations) {
    Changes changes = changes(context, GalleryIndex.normalizedAlbumFolder(folder), camera);
    if (!changes.empty()) merge(snapshot, changes.entries, changes.suppressions);
    if (observations != null) for (var photo : snapshot.photos) observations.read(photo);
  }

  // Invoked on the gallery read worker; there is no provider, filesystem or index I/O under lock.
  private static Changes changes(Context context, String folder, String camera) {
    List<Entry> entries;
    synchronized (EarlyGallery.class) {
      if (pending.isEmpty()) return new Changes(List.of(), new Suppressions(moved.values()));
      entries = new ArrayList<>(pending.values());
    }
    entries.removeIf(
        entry ->
            (folder != null && !folder.equals(entry.folder))
                || (!"すべて".equals(camera) && !camera.equals(entry.photo.cameraGroup())));
    List<Entry> valid = new ArrayList<>();
    List<Entry> invalid = new ArrayList<>();
    validate(context, entries, valid, invalid);
    synchronized (EarlyGallery.class) {
      for (Entry entry : invalid) pending.remove(entry.photo.mediaRevision.canonical(), entry);
      // Move/publish may have removed a row while validation was in progress.
      valid.removeIf(
          entry -> {
            Uri key = entry.photo.mediaRevision.canonical();
            Entry current = pending.get(key);
            if (current == null || !entry.photo.mediaRevision.equals(current.photo.mediaRevision))
              return true;
            pending.put(key, entry);
            return false;
          });
      return new Changes(valid, new Suppressions(moved.values()));
    }
  }

  private record Changes(List<Entry> entries, Suppressions suppressions) {
    boolean empty() {
      return entries.isEmpty() && suppressions.byUri.isEmpty();
    }
  }

  private static final class Suppressions {
    final Map<Uri, Moved> byUri = new HashMap<>();
    final Map<String, Moved> byPath = new HashMap<>();
    final Map<String, Moved> byIdentity = new HashMap<>();

    Suppressions(Iterable<Moved> moves) {
      for (Moved move : moves) {
        byUri.put(move.source, move);
        if (move.sourcePath != null) byPath.put(move.sourcePath, move);
        if (move.identity != null) byIdentity.put(move.identity.tagSource(), move);
      }
    }

    Moved source(PhotoRepository.Photo photo) {
      if (byUri.isEmpty() || photo.isArchived()) return null;
      Moved move = byUri.get(photo.uri);
      if (move == null && photo.movedIdentity != null)
        move = byIdentity.get(photo.movedIdentity.tagSource());
      if (move == null && !byPath.isEmpty()) move = byPath.get(PhotoIdentityIndex.path(photo));
      return move != null && !move.target.path.equals(PhotoIdentityIndex.path(photo)) ? move : null;
    }
  }

  private static String album(PhotoRepository.Photo photo) {
    return GalleryIndex.normalizedAlbumFolder(photo.albumFolder());
  }

  private static Map<String, Entry> entriesByPath(List<Entry> entries) {
    Map<String, Entry> result = new LinkedHashMap<>();
    for (Entry entry : entries) result.put(entry.path, entry);
    return result;
  }

  private static Set<String> names(List<Entry> entries) {
    Set<String> names = new HashSet<>();
    for (Entry entry : entries) names.add(entry.photo.name);
    return names;
  }

  /** Reuse indexed groups and make each extra row a single until metadata grouping publishes. */
  private static void merge(
      GalleryIndex.Snapshot snapshot, List<Entry> entries, Suppressions suppressions) {
    Map<String, Entry> byPath = entriesByPath(entries);
    Set<String> names = names(entries);
    Map<Uri, Entry> byUri = new HashMap<>();
    for (Entry entry : entries) byUri.put(entry.photo.uri, entry);
    List<PhotoRepository.Photo> extra = new ArrayList<>();
    List<Integer> order = new ArrayList<>(snapshot.photos.size() + entries.size());
    for (int i = 0; i < snapshot.photos.size(); i++) {
      var photo = snapshot.photos.get(i);
      if (suppressions.source(photo) != null) continue;
      Entry row = byUri.get(photo.uri);
      if (row == null && !names.contains(photo.name)) {
        order.add(i);
        continue;
      }
      String path = PhotoIdentityIndex.path(photo);
      Entry entry = byPath.remove(path);
      if (entry != null && !entry.sameRevision(photo)) extra.add(entry.photo);
      else if (row == null || row.path.equals(path)) {
        order.add(i);
        // A receipt can arrive between committing an index and reading it.
        if (entry != null) {
          synchronized (EarlyGallery.class) {
            pending.remove(entry.photo.mediaRevision.canonical(), entry);
          }
        }
      }
    }
    for (Entry entry : byPath.values()) extra.add(entry.photo);
    if (extra.isEmpty() && order.size() == snapshot.photos.size()) return;

    int indexed = snapshot.photos.size();
    int[] groups = new int[indexed];
    for (int i = 0; i < snapshot.bundles.size(); i++)
      for (int member : snapshot.bundles.get(i)) groups[member] = i;
    List<PhotoRepository.Photo> all = new ArrayList<>(snapshot.photos);
    all.addAll(extra);
    for (int i = indexed; i < all.size(); i++) order.add(i);
    order.sort((left, right) -> ORDER.compare(all.get(left), all.get(right)));
    snapshot.photos.clear();
    Map<Integer, List<Integer>> bundles = new LinkedHashMap<>();
    for (int item : order) {
      int group = item < indexed ? groups[item] : snapshot.bundles.size() + item;
      bundles.computeIfAbsent(group, ignored -> new ArrayList<>()).add(snapshot.photos.size());
      snapshot.photos.add(all.get(item));
    }
    snapshot.bundles.clear();
    snapshot.bundles.addAll(bundles.values());
  }

  private static void validate(
      Context context, List<Entry> entries, List<Entry> valid, List<Entry> invalid) {
    Map<String, List<Entry>> volumes = new HashMap<>();
    for (Entry entry : entries)
      volumes
          .computeIfAbsent(PhotoStorage.volumeOf(entry.photo.uri), ignored -> new ArrayList<>())
          .add(entry);
    for (var volume : volumes.entrySet()) {
      try {
        if (!MediaStore.getExternalVolumeNames(context).contains(volume.getKey())) continue;
        String epoch = MediaStore.getVersion(context, volume.getKey());
        List<Entry> candidates = volume.getValue();
        List<Entry> visible = new ArrayList<>();
        for (int offset = 0; offset < candidates.size(); offset += QUERY_BATCH) {
          int end = Math.min(offset + QUERY_BATCH, candidates.size());
          validateBatch(context, volume.getKey(), epoch, candidates.subList(offset, end), visible);
        }
        if (epoch == null
            || !epoch.equals(MediaStore.getVersion(context, volume.getKey()))
            || !MediaStore.getExternalVolumeNames(context).contains(volume.getKey())) continue;
        valid.addAll(visible);
        Set<MediaRevision> found = new HashSet<>();
        for (Entry entry : visible) found.add(entry.photo.mediaRevision);
        for (Entry entry : candidates)
          if (!found.contains(entry.photo.mediaRevision)) invalid.add(entry);
      } catch (IOException | RuntimeException unavailable) {
        // This volume is unavailable or changed while reading. Leave durable results usable.
      }
    }
  }

  private static void validateBatch(
      Context context, String volume, String epoch, List<Entry> entries, List<Entry> visible)
      throws IOException {
    Map<String, Entry> byId = new HashMap<>();
    for (Entry entry : entries) {
      MediaRevision revision = entry.photo.mediaRevision;
      if (revision.epoch().equals(epoch))
        byId.put(revision.canonical().getLastPathSegment(), entry);
    }
    if (byId.isEmpty()) return;
    try (Cursor cursor =
        context
            .getContentResolver()
            .query(
                MediaStore.Files.getContentUri(volume),
                COLUMNS,
                "_id IN (" + String.join(",", Collections.nCopies(byId.size(), "?")) + ")",
                byId.keySet().toArray(new String[0]),
                null)) {
      MediaStoreRow.requireComplete(cursor);
      while (cursor.moveToNext()) {
        Entry entry = byId.remove(cursor.getString(0));
        if (entry != null
            && matches(cursor, volume, entry.photo)
            && context.getPackageName().equals(cursor.getString(12)))
          visible.add(entry.withDates(cursor));
      }
      MediaStoreRow.requireComplete(cursor);
    }
  }

  private static boolean matches(Cursor row, String volume, PhotoRepository.Photo photo) {
    return volume.equals(row.getString(1))
        && photo.name.equals(row.getString(2))
        && photo.folder.equals(row.getString(3))
        && photo.size == row.getLong(4)
        && !row.isNull(5)
        && (photo.modified == EarlyPublication.UNREAD_DATE || photo.modified == row.getLong(5))
        && !row.isNull(6)
        && !row.isNull(7)
        && photo.mediaRevision.added() == row.getLong(6)
        && photo.mediaRevision.modified() == row.getLong(7)
        && !row.isNull(8)
        && !row.isNull(9)
        && row.getInt(8) == 0
        && row.getInt(9) == 0;
  }
}
