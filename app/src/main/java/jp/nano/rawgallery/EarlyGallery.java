package jp.nano.rawgallery;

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

  // The durable catalog remains authoritative until the complete folder scan commits.
  private record Mounted(
      android.app.Application owner,
      long generation,
      List<Entry> entries,
      Set<PhotoRepository.Photo> photos) {}

  private static volatile Mounted mounted;

  static void showMounted(
      Context context, long generation, Map<String, PhotoRepository.Photo> media, long request) {
    if (!(context.getApplicationContext() instanceof android.app.Application app)) return;
    List<Entry> entries = new ArrayList<>(media.size());
    media.forEach((path, photo) -> entries.add(new Entry(photo, path, album(photo), null)));
    Set<PhotoRepository.Photo> photos =
        Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    photos.addAll(media.values());
    if (generation != GalleryRemount.state.generation()) return;
    mounted = new Mounted(app, generation, entries, photos);
    DiagnosticLog.event("index.mounted_ready", request, "count", entries.size());
    EarlyDisplay.changed();
  }

  static void clearMounted(Context context, long generation) {
    Mounted current = mounted;
    if (current == null
        || current.owner != context.getApplicationContext()
        || current.generation != generation) return;
    mounted = null;
    EarlyDisplay.changed();
  }

  static boolean readable(PhotoRepository.Photo photo) {
    Mounted current = mounted;
    return current != null
        && current.generation == GalleryRemount.state.generation()
        && current.photos.contains(photo)
        && RemovableGalleryAlbums.canRetainMedia(current.owner);
  }

  private static Changes combine(Context context, String folder, String camera, Changes changes) {
    Mounted current = mounted;
    if (current == null
        || current.owner != context.getApplicationContext()
        || current.generation != GalleryRemount.state.generation()
        || !RemovableGalleryAlbums.canRetainMedia(context)) return changes;
    List<Entry> entries = new ArrayList<>();
    for (Entry entry : current.entries) {
      if ((folder == null || folder.equals(entry.folder))
          && ("すべて".equals(camera) || camera.equals(entry.photo.cameraGroup()))
          && changes.suppressions.source(entry.photo) == null) entries.add(entry);
    }
    entries.addAll(changes.entries);
    return new Changes(entries, changes.suppressions);
  }

  // Retain the source stream while a numbered burst spans staging and external storage.
  record Capture(PhotoRepository.Photo source, ArchiveStore.RawMetadata metadata) {}

  private record Entry(PhotoRepository.Photo photo, String path, String folder, Capture capture) {
    Entry(PhotoRepository.Photo photo, Capture capture) {
      this(photo, PhotoIdentityIndex.path(photo), album(photo), capture);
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
              photo.mediaRevision),
          capture);
    }

    boolean sameRevision(PhotoRepository.Photo indexed) {
      return indexed.size == photo.size
          && (indexed.mediaRevision == null
              ? indexed.modified == photo.modified
                  && (indexed.added == 0 || indexed.added == photo.added)
              : indexed.mediaRevision.equals(photo.mediaRevision));
    }
  }

  private record Moved(Uri source, MediaRevision revision, PhotoIdentity identity, Entry target) {}

  // The index can publish between two receipts, or before the first staged move.
  // Keep a bounded history of metadata only, never pixels or unverified path aliases.
  private static final LinkedHashMap<MediaRevision, Capture> recent = new LinkedHashMap<>();

  static synchronized Map<MediaRevision, Capture> recentCaptures() {
    return new HashMap<>(recent);
  }

  private static void remember(MediaRevision revision, Capture capture) {
    if (capture == null) recent.remove(revision);
    else recent.put(revision, capture);
    if (recent.size() > 2048) recent.remove(recent.keySet().iterator().next());
  }

  static Capture captureFor(PhotoRepository.Photo photo, Map<MediaRevision, Capture> captures) {
    if (captures.isEmpty()) return null;
    MediaRevision revision = photo.mediaRevision;
    if (revision == null
        && photo.shareSourceRevision != null
        && "media".equals(photo.uri.getAuthority())
        && photo.folder.startsWith("Pictures/CameraSync/")
        && (photo.isJpeg() || RawFormats.extension(photo.name).equals("orf"))
        && PhotoStorage.PRIMARY.equals(PhotoStorage.volumeOf(photo.uri))) {
      var share = photo.shareSourceRevision;
      revision =
          new MediaRevision(
              android.content.ContentUris.withAppendedId(
                  MediaStore.Images.Media.getContentUri(PhotoStorage.PRIMARY),
                  android.content.ContentUris.parseId(photo.uri)),
              share.epoch(),
              share.added(),
              share.modified());
    }
    return revision == null ? null : captures.get(revision);
  }

  static MediaRevision verifiedDocumentRevision(
      Context context, PhotoRepository.Photo file, PhotoRepository.Photo document) {
    if (file == null
        || file.size != document.size
        || file.modified != document.modified
        || file.shareSourceRevision == null
        || !PhotoRepository.isPrimaryStagedDocument(document)) return null;
    Capture capture;
    synchronized (EarlyGallery.class) {
      capture = captureFor(file, recent);
    }
    if (capture == null) return null;
    var revision = capture.source.mediaRevision;
    return PhotoRepository.matchesStagedDocument(context, revision.canonical(), document)
        ? revision
        : null;
  }

  private EarlyGallery() {}

  static void add(PhotoRepository.Photo photo) {
    add(photo, null);
  }

  static synchronized void add(PhotoRepository.Photo photo, ArchiveStore.RawMetadata metadata) {
    var capture = metadata == null ? null : new Capture(photo, metadata);
    remember(photo.mediaRevision, capture);
    pending.put(photo.mediaRevision.canonical(), new Entry(photo, capture));
  }

  static boolean current(Context context, PhotoRepository.Photo photo) {
    var valid = new ArrayList<Entry>();
    validate(context, List.of(new Entry(photo, null)), valid, new ArrayList<>());
    return !valid.isEmpty();
  }

  // A background EXIF read may finish after a verified transfer or an index commit. Keep
  // the exact generation as the lookup key in both cases, without re-adding a retired row.
  static synchronized boolean captured(
      PhotoRepository.Photo source, ArchiveStore.RawMetadata metadata) {
    var capture = new Capture(source, metadata);
    var handoff = handoffs.get(source.uri);
    MediaRevision target =
        handoff != null && handoff.revision.equals(source.mediaRevision)
            ? handoff.target
            : source.mediaRevision;
    Entry entry = pending.get(target.canonical());
    if (entry != null && !entry.photo.mediaRevision.equals(target)) return false;
    remember(source.mediaRevision, capture);
    if (!target.equals(source.mediaRevision)) remember(target, capture);
    if (entry != null) pending.put(target.canonical(), new Entry(entry.photo, capture));
    return true;
  }

  // The index may retire its suppression before the screen refreshes the old row.
  // Keep only a bounded identity hint. Bitmap reuse still requires both read proofs.
  private record Handoff(MediaRevision revision, PhotoIdentity identity, MediaRevision target) {}

  private static final LinkedHashMap<Uri, Handoff> handoffs = new LinkedHashMap<>();

  static synchronized PhotoIdentity movedSource(PhotoRepository.Photo photo) {
    var active = moved.get(photo.uri);
    if (active != null) return active.revision.equals(photo.mediaRevision) ? active.identity : null;
    var move = handoffs.get(photo.uri);
    return move != null && move.revision.equals(photo.mediaRevision) ? move.identity : null;
  }

  static synchronized void move(
      Uri source, MediaRevision revision, PhotoIdentity identity, PhotoRepository.Photo target) {
    Entry old = pending.get(revision.canonical());
    Capture capture = recent.get(revision);
    if (old != null && revision.equals(old.photo.mediaRevision)) {
      pending.remove(revision.canonical());
      capture = old.capture;
    }
    remember(target.mediaRevision, capture);
    Entry entry = new Entry(target, capture);
    pending.put(target.mediaRevision.canonical(), entry);
    moved.put(source, new Moved(source, revision, identity, entry));
    handoffs.remove(source);
    handoffs.put(source, new Handoff(revision, identity, target.mediaRevision));
    if (handoffs.size() > 2048) handoffs.remove(handoffs.keySet().iterator().next());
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

  static List<GalleryIndex.Album> albums(
      Context context,
      android.database.sqlite.SQLiteDatabase catalog,
      List<GalleryIndex.Album> albums) {
    Changes changes = combine(context, null, "すべて", changes(context, null, "すべて"));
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
    for (String folder : affected) {
      var album =
          summarize(
              catalog, folder, additions.getOrDefault(folder, List.of()), changes.suppressions);
      if (album != null) {
        result.add(album);
      } else if (unavailable.containsKey(folder)) {
        result.add(unavailable.get(folder));
      }
    }
    result.sort(
        Comparator.comparingLong((GalleryIndex.Album album) -> album.position)
            .reversed()
            .thenComparing(album -> album.folder));
    return result;
  }

  /** Observe only the final list, including any verified arrivals not indexed yet. */
  static GalleryIndex.Snapshot load(
      Context context,
      GalleryIndex catalog,
      String folder,
      String camera,
      SdImportLatency.IndexObservations observations) {
    GalleryIndex.Snapshot snapshot = catalog.load(folder, camera);
    merge(context, snapshot, folder, camera, observations);
    return snapshot;
  }

  static void merge(
      Context context,
      GalleryIndex.Snapshot snapshot,
      String folder,
      String camera,
      SdImportLatency.IndexObservations observations) {
    String normalized = GalleryIndex.normalizedAlbumFolder(folder);
    Changes changes = combine(context, normalized, camera, changes(context, normalized, camera));
    if (!changes.empty()) merge(context, snapshot, changes.entries, changes.suppressions);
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
      for (var iterator = valid.listIterator(); iterator.hasNext(); ) {
        Entry entry = iterator.next();
        Uri key = entry.photo.mediaRevision.canonical();
        Entry current = pending.get(key);
        if (current == null || !entry.photo.mediaRevision.equals(current.photo.mediaRevision)) {
          iterator.remove();
          continue;
        }
        // A capture may have arrived while MediaStore was returning dates.
        if (current.capture != entry.capture) {
          entry = new Entry(entry.photo, current.capture);
          iterator.set(entry);
        }
        pending.put(key, entry);
      }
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
    final Map<String, Moved> byTag = new HashMap<>();
    final Map<MediaRevision, Moved> byRevision = new HashMap<>();

    private final Set<String> locations = new HashSet<>();

    boolean mightMatch(String uri, String canonical) {
      if (byUri.isEmpty()) return false;
      if (canonical != null) return locations.contains(canonical);
      // A document alias can carry a staged identity even when its URI differs.
      return locations.contains(uri)
          || !byTag.isEmpty() && uri.startsWith("content://com.android.externalstorage.documents/");
    }

    Suppressions(Iterable<Moved> moves) {
      for (Moved move : moves) {
        byUri.put(move.source, move);
        locations.add(move.source.toString());
        locations.add(move.revision.canonical().toString());
        byRevision.put(move.revision, move);
        if (move.identity != null) byTag.put(move.identity.tagSource(), move);
      }
    }

    Moved source(PhotoRepository.Photo photo) {
      if (byUri.isEmpty() || photo.isArchived()) return null;
      if (photo.mediaRevision != null) return byRevision.get(photo.mediaRevision);
      // Ordinary primary index rows have no generation. A path alone can be reused.
      if (PhotoRepository.isPrimaryStagedDocument(photo)) return byTag.get(photo.tagSource());
      Moved move = byUri.get(photo.uri);
      return move != null
              && move.identity != null
              && move.identity.tagSource().equals(photo.tagSource())
          ? move
          : null;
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

  /** One reconciliation rule for both the cover/count query and the full gallery. */
  private static final class Overlay {
    final Map<String, Entry> byPath;
    final Set<String> names;
    final Map<String, Entry> byUri = new HashMap<>();
    final List<PhotoRepository.Photo> extra = new ArrayList<>();
    final Suppressions suppressions;

    Overlay(List<Entry> entries, Suppressions suppressions) {
      this.suppressions = suppressions;
      byPath = entriesByPath(entries);
      names = names(entries);
      for (Entry entry : entries) byUri.put(entry.photo.uri.toString(), entry);
    }

    boolean keep(PhotoRepository.Photo photo) {
      if (suppressions.source(photo) != null) return false;
      Entry row = byUri.get(photo.uri.toString());
      if (row == null && !names.contains(photo.name)) return true;
      String path = PhotoIdentityIndex.path(photo);
      Entry entry = byPath.remove(path);
      if (entry != null && !entry.sameRevision(photo)) {
        extra.add(entry.photo);
        return false;
      }
      if (row != null && !row.path.equals(path)) return false;
      // A receipt can arrive between committing an index and reading it.
      if (entry != null && entry.photo.mediaRevision != null) {
        synchronized (EarlyGallery.class) {
          pending.remove(entry.photo.mediaRevision.canonical(), entry);
        }
      }
      return true;
    }

    List<PhotoRepository.Photo> additions() {
      for (Entry entry : byPath.values()) extra.add(entry.photo);
      return extra;
    }
  }

  // Index order already puts the newest retained row first. Do not construct a second
  // gallery (including burst lists and a sort) just to show an album's cover and count.
  private static GalleryIndex.Album summarize(
      android.database.sqlite.SQLiteDatabase catalog,
      String folder,
      List<Entry> entries,
      Suppressions suppressions) {
    Overlay overlay = new Overlay(entries, suppressions);
    int count = 0;
    PhotoRepository.Photo cover = null;
    try (Cursor rows = GalleryIndex.albumRows(catalog, folder)) {
      int name = rows.getColumnIndexOrThrow("name");
      int uri = rows.getColumnIndexOrThrow("uri");
      int media = rows.getColumnIndexOrThrow("media_uri");
      while (rows.moveToNext()) {
        if (cover != null
            && !overlay.names.contains(rows.getString(name))
            && !overlay.byUri.containsKey(rows.getString(uri))
            && !suppressions.mightMatch(rows.getString(uri), rows.getString(media))) {
          count++;
          continue;
        }
        var photo = GalleryIndex.photo(rows, 0);
        if (!overlay.keep(photo)) continue;
        if (cover == null) cover = photo;
        count++;
      }
    }
    for (var photo : overlay.additions()) {
      if (cover == null || ORDER.compare(photo, cover) < 0) cover = photo;
      count++;
    }
    return cover == null ? null : new GalleryIndex.Album(folder, count, cover);
  }

  private static void merge(
      Context context,
      GalleryIndex.Snapshot snapshot,
      List<Entry> entries,
      Suppressions suppressions) {
    Overlay overlay = new Overlay(entries, suppressions);
    List<Integer> order = new ArrayList<>(snapshot.photos.size() + entries.size());
    for (int i = 0; i < snapshot.photos.size(); i++)
      if (overlay.keep(snapshot.photos.get(i))) order.add(i);
    List<PhotoRepository.Photo> extra = overlay.additions();
    if (extra.isEmpty() && order.size() == snapshot.photos.size()) return;

    int indexed = snapshot.photos.size();
    int[] groups = new int[indexed + extra.size()];
    for (int i = 0; i < snapshot.bundles.size(); i++)
      for (int member : snapshot.bundles.get(i)) groups[member] = i;
    List<PhotoRepository.Photo> all = new ArrayList<>(snapshot.photos);
    all.addAll(extra);
    for (int i = indexed; i < all.size(); i++) order.add(i);
    order.sort((left, right) -> ORDER.compare(all.get(left), all.get(right)));
    for (int i = indexed; i < all.size(); i++) groups[i] = snapshot.bundles.size() + i;
    if (!extra.isEmpty()) {
      int gap = snapshot.burstGapMillis;
      if (indexed == 0) {
        gap = BurstGapSettings.readMillis(SettingsRepository.open(context));
        snapshot.burstGapMillis = gap;
      }
      if (gap > 0) {
        Map<MediaRevision, Capture> captures = recentCaptures();
        for (Entry entry : entries)
          if (entry.capture != null) captures.put(entry.photo.mediaRevision, entry.capture);
        groupPending(context, all, order, indexed, gap, groups, captures);
      }
    }
    snapshot.photos.clear();
    Map<Integer, List<Integer>> bundles = new LinkedHashMap<>();
    for (int item : order) {
      int group = groups[item];
      bundles.computeIfAbsent(group, ignored -> new ArrayList<>()).add(snapshot.photos.size());
      snapshot.photos.add(all.get(item));
    }
    snapshot.bundles.clear();
    snapshot.bundles.addAll(bundles.values());
  }

  // A moved photo keeps its original archive key. Never open originals on the gallery read path.
  static void groupPending(
      Context context,
      List<PhotoRepository.Photo> photos,
      List<Integer> order,
      int indexed,
      int gap,
      int[] groups,
      Map<MediaRevision, Capture> captures) {
    int count = photos.size() - indexed;
    List<String> keys = new ArrayList<>(count);
    Map<String, ArchiveStore.RawMetadata> metadata = Map.of();
    // A legacy key from the path and dates alone could belong to an older file.
    for (int i = indexed; i < photos.size(); i++) {
      var photo = photos.get(i);
      if (photo.movedIdentity != null
          && (photo.mediaRevision == null || !captures.containsKey(photo.mediaRevision)))
        keys.add(photo.movedIdentity.archiveKey());
    }
    if (!keys.isEmpty()) {
      try (ArchiveStore store = new ArchiveStore(context)) {
        metadata = store.cachedMetadata(keys);
      } catch (android.database.sqlite.SQLiteException unavailable) {
        DiagnosticLog.event("index.early_bursts", 0, "count", count, "failed", keys.size());
        if (captures.isEmpty()) return;
      }
    }

    // Only a revision-matched header may bridge an already indexed row.
    // Merge links between groups without splitting any previously published bundle.
    List<BurstGroups.Entry> run = new ArrayList<>();
    int ready = 0, numbered = 0;
    Map<Integer, Integer> links = new HashMap<>();
    for (int item : order) {
      var photo = photos.get(item);
      Capture capture = captureFor(photo, captures);
      if (item >= indexed || capture != null) {
        var entry =
            capture != null
                ? GalleryIndex.burstEntry(item, capture.source, capture.metadata)
                : GalleryIndex.burstEntry(
                    item,
                    photo,
                    photo.movedIdentity == null
                        ? null
                        : metadata.get(photo.movedIdentity.archiveKey()));
        if (entry.time > 0 && !entry.stream.isEmpty()) {
          if (item >= indexed) {
            ready++;
            if (entry.frame > 0) numbered++;
          }
          run.add(entry);
          continue;
        }
      }
      assignRun(run, gap, groups, links);
    }
    assignRun(run, gap, groups, links);
    Set<Integer> pendingGroups = new HashSet<>();
    for (int item : order) {
      groups[item] = root(groups[item], links);
      if (item >= indexed) pendingGroups.add(groups[item]);
    }
    DiagnosticLog.event(
        "index.early_bursts",
        0,
        "count",
        count,
        "ready",
        ready,
        "numbered",
        numbered,
        "groups",
        pendingGroups.size());
  }

  private static int root(int group, Map<Integer, Integer> links) {
    int result = group;
    while (links.containsKey(result)) result = links.get(result);
    if (result != group) links.put(group, result);
    return result;
  }

  private static void assignRun(
      List<BurstGroups.Entry> run, int gap, int[] groups, Map<Integer, Integer> links) {
    if (run.isEmpty()) return;
    for (var bundle : BurstGroups.group(run, gap)) {
      int group = root(groups[bundle.get(0)], links);
      for (int item : bundle) {
        int current = root(groups[item], links);
        if (current != group) links.put(current, group);
      }
    }
    run.clear();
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
