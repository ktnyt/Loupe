package jp.nano.rawgallery;

import android.content.*;
import android.database.Cursor;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import android.provider.*;
import android.system.*;
import androidx.exifinterface.media.ExifInterface;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import jp.nano.rawgallery.camera.SdSourceRegistrations;
import org.json.*;

public final class PhotoRepository {
  private static final String EXTERNAL_DOCUMENTS = "com.android.externalstorage.documents";
  private static final Pattern PENDING_FILE = Pattern.compile("\\.pending-[0-9]+-[^/]+");

  public static final class Photo implements SdImportLatency.ObservedPhoto {
    @Override
    public Uri uri() {
      return uri;
    }

    @Override
    public MediaRevision mediaRevision() {
      return mediaRevision;
    }

    @Override
    public PhotoIdentity movedIdentity() {
      return movedIdentity;
    }

    @Override
    public boolean isCameraSyncDocument() {
      return cameraSyncDocumentPath(uri) != null;
    }

    private static final Pattern JPEG_NAME = Pattern.compile(".*\\.(jpg|jpeg)$");

    private record FolderRule(String part, String group) {}

    private static final FolderRule[] CAMERA_FOLDER_RULES = {
      new FolderRule("gr world", "GR"),
      new FolderRule("om-1", "OM-1"),
      new FolderRule("e-p7", "E-P7"),
      new FolderRule("camera/raw", "Leitz"),
    };

    public final Uri uri;
    public final String name, folder;
    public final long size, modified, taken, added, created;
    final PhotoIdentity movedIdentity;
    final MediaRevision mediaRevision;
    final ShareSourceRevision shareSourceRevision;
    final PhotoContents.Identity records;
    private volatile String cachedLegacyArchiveKey;

    public Photo(Uri u, String n, String f, long s, long m, long t) {
      this(u, n, f, s, m, t, 0, 0);
    }

    public Photo(Uri u, String n, String f, long s, long m, long t, long a, long birth) {
      this(u, n, f, s, m, t, a, birth, null);
    }

    Photo(
        Uri u,
        String n,
        String f,
        long s,
        long m,
        long t,
        long a,
        long birth,
        PhotoIdentity movedIdentity) {
      this(u, n, f, s, m, t, a, birth, movedIdentity, null);
    }

    Photo(
        Uri u,
        String n,
        String f,
        long s,
        long m,
        long t,
        long a,
        long birth,
        PhotoIdentity movedIdentity,
        MediaRevision mediaRevision) {
      this(u, n, f, s, m, t, a, birth, movedIdentity, mediaRevision, null);
    }

    Photo(
        Uri u,
        String n,
        String f,
        long s,
        long m,
        long t,
        long a,
        long birth,
        PhotoIdentity movedIdentity,
        MediaRevision mediaRevision,
        ShareSourceRevision shareSourceRevision) {
      uri = u;
      name = n;
      folder = f;
      size = s;
      modified = m;
      taken = t;
      added = a;
      created = birth;
      this.movedIdentity = movedIdentity;
      this.mediaRevision = mediaRevision;
      this.shareSourceRevision = shareSourceRevision;
      this.records = PhotoContentIndex.lookup(this);
    }

    String snapshotCacheKey() {
      String location = uri + ":" + size + ":" + modified;
      if (shareSourceRevision != null) location += ":" + shareSourceRevision;
      return mediaRevision == null
          ? location
          : location
              + ":"
              + mediaRevision.epoch()
              + ":"
              + mediaRevision.added()
              + ":"
              + mediaRevision.modified()
              + ":"
              + mediaRevision.canonical();
    }

    Photo withTaken(long capture) {
      return new Photo(
          uri,
          name,
          folder,
          size,
          modified,
          capture,
          added,
          created,
          movedIdentity,
          mediaRevision,
          shareSourceRevision);
    }

    Photo withIdentity(PhotoIdentity identity) {
      return new Photo(
          uri,
          name,
          folder,
          size,
          modified,
          taken,
          added,
          created,
          identity,
          mediaRevision,
          shareSourceRevision);
    }

    boolean recordsCurrent() {
      return java.util.Objects.equals(records, PhotoContentIndex.lookup(this));
    }

    String selectionId() throws IOException {
      if (!recordsCurrent()) throw new IOException("写真の記録を再確認しています");
      return records == null ? archiveKey() : records.selection();
    }

    String historyId() throws IOException {
      return records == null || !recordsCurrent() ? archiveKey() : records.history();
    }

    String archiveKey() throws IOException {
      if (movedIdentity != null) return movedIdentity.archiveKey();
      return legacyArchiveKey();
    }

    /**
     * Caches the successful legacy digest of this immutable snapshot; failures remain retryable.
     */
    private String legacyArchiveKey() throws IOException {
      String key = cachedLegacyArchiveKey;
      if (key != null) return key;
      synchronized (this) {
        key = cachedLegacyArchiveKey;
        if (key == null) {
          key =
              PhotoKeyDigest.sha256(PhotoIdentity.legacyArchiveInput(folder, name, size, modified));
          cachedLegacyArchiveKey = key;
        }
        return key;
      }
    }

    /** Location and observed version. */
    String tagSource() {
      if (movedIdentity != null) return movedIdentity.tagSource();
      return PhotoTagKey.legacySource(tagLocationSource());
    }

    String tagLocationSource() {
      return PhotoIdentity.tagLocationVersion(String.valueOf(uri), size, modified, added, created);
    }

    long sortTime() {
      long storedSortTime = movedIdentity == null ? 0 : movedIdentity.sortTime();
      return PhotoIdentity.sortTime(taken, storedSortTime, modified);
    }

    public boolean isVideo() {
      return VideoFormats.accepts(name);
    }

    public boolean isArchived() {
      return uri != null && ("archive".equals(uri.getScheme()) || E2Cleanup.archived(uri));
    }

    public boolean isJpeg() {
      return JPEG_NAME.matcher(name.toLowerCase(Locale.ROOT)).matches();
    }

    String albumFolder() {
      return cameraSyncAlbum(uri, folder);
    }

    public String cameraGroup() {
      String path = folder.toLowerCase(Locale.ROOT);
      for (FolderRule rule : CAMERA_FOLDER_RULES) {
        if (path.contains(rule.part())) return rule.group();
      }
      return "その他";
    }
  }

  public static final class Preview {
    public final File file;
    public final String model;
    public final int width, height, orientation;
    private final Runnable invalidate;

    Preview(File f, String m, int w, int h, int o) {
      this(f, m, w, h, o, null);
    }

    Preview(File f, String m, int w, int h, int o, Runnable invalidation) {
      file = f;
      model = m;
      width = w;
      height = h;
      orientation = o;
      invalidate = invalidation;
    }

    void invalidateFailedDecode() {
      if (invalidate != null) invalidate.run();
    }
  }

  public static final class DescriptorSource implements RawPreview.Source, AutoCloseable {
    private final ParcelFileDescriptor descriptor;
    private final long size;

    DescriptorSource(ContentResolver resolver, Uri uri, long expected) throws IOException {
      this(resolver.openFileDescriptor(uri, "r"), expected);
    }

    DescriptorSource(ParcelFileDescriptor descriptor, long expected) throws IOException {
      this.descriptor = descriptor;
      if (descriptor == null) throw new IOException("写真を開けません");
      long length = descriptor.getStatSize();
      size = length >= 0 ? length : expected;
    }

    public long length() {
      return size;
    }

    public void read(long offset, byte[] dst) throws IOException {
      readFully(offset, dst, dst.length);
    }

    private void readFully(long offset, byte[] dst, int length) throws IOException {
      try {
        int done = 0;
        while (done < length) {
          int n = Os.pread(descriptor.getFileDescriptor(), dst, done, length - done, offset + done);
          if (n <= 0) throw new EOFException();
          done += n;
        }
      } catch (ErrnoException e) {
        throw new IOException("この保存先はランダム読み取りに対応していません", e);
      }
    }

    // Keep extraction memory bounded even when two 32 MiB previews are being prepared.
    void copyPreview(RawPreview.Result result, OutputStream out) throws IOException {
      byte[] block = new byte[Math.min(256 * 1024, result.length)];
      for (int pos = 0; pos < result.length; pos += block.length) {
        if (Thread.currentThread().isInterrupted())
          throw new InterruptedIOException("RAW抽出を中断しました");
        int count = Math.min(block.length, result.length - pos);
        readFully(result.offset + pos, block, count);
        if (pos == 0 && result.repairedHeader) block[0] = (byte) 255;
        out.write(block, 0, count);
      }
    }

    InputStream rewindStream() throws IOException {
      try {
        Os.lseek(descriptor.getFileDescriptor(), 0, OsConstants.SEEK_SET);
      } catch (ErrnoException error) {
        throw new IOException("JPEGを読み直せません。", error);
      }
      return new ParcelFileDescriptor.AutoCloseInputStream(descriptor.dup());
    }

    public void close() throws IOException {
      descriptor.close();
    }
  }

  private final Context context;
  private final ImportedPhotoPreviews imported;
  private final File previews;
  private final File prepared;
  private static final PreviewGenerationSlots FOREGROUND = new PreviewGenerationSlots();
  // The preparation job limits concurrency. Only large sampled bitmaps need exclusive decode.
  private static final Object BACKGROUND_LARGE_JPEG = new Object();
  private static final Object[] BACKGROUND_KEYS = new Object[16];

  static {
    Arrays.setAll(BACKGROUND_KEYS, ignored -> new Object());
  }

  private static final Object PUBLISH_LOCK = new Object();
  // Shared by repositories that use the same source directory, separate from generation locks.
  private static final Map<File, Integer> SOURCE_READS = new HashMap<>();
  private static final Set<File> SOURCE_GENERATIONS = new HashSet<>();
  private final boolean background;
  private final File legacyPreviews;
  private final java.util.function.Supplier<PhotoMove> stagedReader;

  public PhotoRepository(Context c) {
    this(c, false);
  }

  PhotoRepository(Context c, boolean background) {
    this(c, background, () -> new PhotoMove(c.getApplicationContext()));
  }

  PhotoRepository(
      Context c, boolean background, java.util.function.Supplier<PhotoMove> stagedReader) {
    this.stagedReader = stagedReader;
    this.background = background;
    context = c.getApplicationContext();
    DiagnosticLog.init(context);
    imported = new ImportedPhotoPreviews(context);
    legacyPreviews = new File(context.getCacheDir(), "previews");
    previews =
        background ? new File(context.getCacheDir(), "preview-preparation-source") : legacyPreviews;
    previews.mkdirs();
    prepared = new File(context.getFilesDir(), "prepared-previews");
    prepared.mkdirs();
  }

  public List<Photo> scan(String filter) throws IOException {
    return scan(filter, null, 0);
  }

  List<Photo> scan(String filter, DiagnosticLog.Recorder recorder, long request)
      throws IOException {
    return scanWithVolumes(filter, recorder, request, () -> false).photos();
  }

  record Scan(
      List<Photo> photos,
      Set<String> completedRemovableVolumes,
      Set<String> completedRemovableTrees,
      boolean incomplete,
      Set<String> unavailableMedia) {
    Scan(List<Photo> photos, Set<String> volumes, Set<String> trees) {
      this(photos, volumes, trees, false, Set.of());
    }
  }

  /** A remount invalidates the entire traversal. Never expose a partial tree as a scan. */
  Scan scanWithVolumes(
      String filter, DiagnosticLog.Recorder recorder, long request, BooleanSupplier obsolete)
      throws IOException {
    return scanWithVolumes(filter, recorder, request, obsolete, null, null);
  }

  interface MediaReady {
    void show(Map<String, Photo> media, Set<String> complete, String moving, String staged);
  }

  Scan scanWithVolumes(
      String filter,
      DiagnosticLog.Recorder recorder,
      long request,
      BooleanSupplier obsolete,
      GalleryProgress.Run progress,
      MediaReady ready)
      throws IOException {
    StorageDiagnostics storage = StorageDiagnostics.begin(context, recorder, request);
    int photoCount = -1;
    boolean incomplete = false;
    try {
      Scan scan = scanWithVolumes(filter, recorder, request, storage, obsolete, progress, ready);
      if (scan != null) {
        photoCount = scan.photos().size();
        incomplete = scan.incomplete() || !scan.unavailableMedia().isEmpty();
      }
      return scan;
    } finally {
      if (storage != null) storage.finish(context, photoCount, incomplete);
    }
  }

  private Scan scanWithVolumes(
      String filter,
      DiagnosticLog.Recorder recorder,
      long request,
      StorageDiagnostics storage,
      BooleanSupplier obsolete,
      GalleryProgress.Run progress,
      MediaReady ready)
      throws IOException {
    if (obsolete.getAsBoolean()) return null;
    LinkedHashMap<String, Photo> result = new LinkedHashMap<>();
    boolean incomplete = false;
    Set<String> unavailableMedia = new HashSet<>();
    Set<String> completedRemovableVolumes = new HashSet<>();
    Set<String> completedRemovableTrees = new HashSet<>();
    ScanRows mediaRows = new ScanRows(progress, GalleryProgress.Stage.MEDIA);
    mediaRows.begin();
    long mediaStarted = startScanTime(recorder);
    try {
      var primaryQuery = storage == null ? null : storage.mediaQuery(PhotoStorage.PRIMARY);
      try {
        Map<String, Photo> primary = scanMedia(PhotoStorage.PRIMARY, primaryQuery, mediaRows);
        if (primary != null) result.putAll(primary);
        else incomplete = true;
      } catch (SecurityException denied) {
        // Explicit document grants can still be read.
      } finally {
        if (primaryQuery != null) primaryQuery.record();
      }
      Set<String> volumes;
      var volumeOutcome = StorageDiagnostics.Outcome.complete;
      try {
        volumes = MediaStore.getExternalVolumeNames(context);
      } catch (RuntimeException unavailable) {
        volumes = Set.of();
        unavailableMedia.add("*");
        volumeOutcome =
            unavailable instanceof SecurityException
                ? StorageDiagnostics.Outcome.denied
                : StorageDiagnostics.Outcome.failed;
      }
      if (storage != null) storage.mediaVolumes(volumes, volumeOutcome);
      for (String volume : new TreeSet<>(volumes)) {
        if (obsolete.getAsBoolean()) return null;
        if (PhotoStorage.PRIMARY.equals(volume)) continue;
        var read =
            readRemovableMedia(
                () -> mediaState(volume),
                observation -> scanMedia(volume, observation, mediaRows),
                () -> storage == null ? null : storage.mediaQuery(volume));
        if (read == null || !read.complete()) {
          unavailableMedia.add(volume);
          continue;
        }
        result.putAll(read.photos());
        completedRemovableVolumes.add(volume);
      }
    } finally {
      recordScanTime(recorder, request, "index.scan_mediastore", mediaStarted);
    }
    // Read the relocation journal after the media snapshot, so a just-published replacement
    // cannot become visible because this scan started before its journal entry was attached.
    PhotoMoveStore.Item moving;
    PhotoMoveStore.Item staged;
    try (PhotoMoveStore store = new PhotoMoveStore(context);
        PhotoMoveStore stagedStore = new PhotoMoveStore(context, true)) {
      moving = store.next();
      staged = stagedStore.next();
    }
    String hiddenMoveLocation = hiddenMoveLocation(result, moving);
    String hiddenStagedLocation = hiddenMoveLocation(result, staged);
    if (hiddenStagedLocation != null) {
      try (PhotoMove mover = new PhotoMove(context)) {
        if (!mover.currentStagedPair(staged)) hiddenStagedLocation = null;
      }
    }
    Map<String, Photo> media = new HashMap<>(result);
    if (ready != null && !completedRemovableVolumes.isEmpty() && !obsolete.getAsBoolean())
      ready.show(media, completedRemovableVolumes, hiddenMoveLocation, hiddenStagedLocation);
    ScanRows folderRows = new ScanRows(progress, GalleryProgress.Stage.FOLDERS);
    long safStarted = startScanTime(recorder);
    try {
      for (UriPermission grant : context.getContentResolver().getPersistedUriPermissions())
        if (grant.isReadPermission() && DocumentsContract.isTreeUri(grant.getUri())) {
          if (obsolete.getAsBoolean()) return null;
          Uri tree = grant.getUri();
          String root = DocumentsContract.getTreeDocumentId(tree);
          String uuid = SdSourceRegistrations.volumeUuid(tree);
          if (uuid != null) {
            String mounted = SdSourceRegistrations.mountedVolume(context, tree);
            if (mounted == null) {
              if (storage != null)
                storage.saf(uuid, true, StorageDiagnostics.Outcome.not_mounted, 0);
              continue;
            }
            Map<String, Photo> documents = new HashMap<>();
            var outcome = StorageDiagnostics.Outcome.incomplete;
            try {
              if (scanTree(tree, root, documents, result, 0, obsolete, folderRows)) {
                if (SdSourceRegistrations.mountedVolume(context, tree) != null) {
                  result.putAll(documents);
                  completedRemovableTrees.add(tree.toString());
                  outcome = StorageDiagnostics.Outcome.complete;
                } else {
                  outcome = StorageDiagnostics.Outcome.not_mounted;
                }
              }
            } catch (IOException | RuntimeException unavailable) {
              outcome =
                  unavailable instanceof SecurityException
                      ? StorageDiagnostics.Outcome.denied
                      : StorageDiagnostics.Outcome.failed;
              // Only an explicit loss of access may remove the granted source.
              DiagnosticLog.exception("index.scan_removable_tree", "unavailable", unavailable);
            } finally {
              if (storage != null) storage.saf(mounted, true, outcome, documents.size());
            }
            if (outcome == StorageDiagnostics.Outcome.incomplete
                || outcome == StorageDiagnostics.Outcome.failed
                || outcome == StorageDiagnostics.Outcome.not_mounted) incomplete = true;
          } else {
            try {
              if (!scanTree(tree, root, result, Map.of(), 0, obsolete, folderRows))
                incomplete = true;
            } catch (SecurityException denied) {
              throw new IOException("フォルダの読み取り許可が失効しています", denied);
            }
          }
        }
    } finally {
      recordScanTime(recorder, request, "index.scan_saf", safStarted);
    }
    if (obsolete.getAsBoolean()) return null;
    if (progress != null) progress.update(GalleryProgress.Stage.RECONCILE, -1, -1);
    if (hiddenMoveLocation != null) result.remove(hiddenMoveLocation);
    if (hiddenStagedLocation != null) result.remove(hiddenStagedLocation);
    try (PhotoMoveStore store = new PhotoMoveStore(context)) {
      PhotoIdentityIndex.resolve(context, store, result, media);
    }
    GalleryArchiveEntries.appendTo(context, result);
    List<Photo> photos = new ArrayList<>();
    for (Photo p : result.values())
      if (filter.equals("すべて") || p.cameraGroup().equals(filter)) photos.add(p);
    photos.sort(Comparator.comparingLong(Photo::sortTime).reversed().thenComparing(p -> p.name));
    return new Scan(
        photos,
        Set.copyOf(completedRemovableVolumes),
        Set.copyOf(completedRemovableTrees),
        incomplete,
        Set.copyOf(unavailableMedia));
  }

  record MediaState(String version, long generation) {}

  record RemovableMediaRead(Map<String, Photo> photos, boolean complete) {}

  static RemovableMediaRead readRemovableMedia(
      Supplier<MediaState> state,
      Function<StorageDiagnostics.MediaQuery, Map<String, Photo>> read,
      Supplier<StorageDiagnostics.MediaQuery> observe) {
    MediaState before = null;
    for (int attempt = 0; ; attempt++) {
      var query = observe.get();
      try {
        if (before == null) before = state.get();
        if (before == null) return null;
        if (query != null) query.validation = StorageDiagnostics.Outcome.not_attempted;
        Map<String, Photo> rows = read.apply(query);
        if (query != null) query.validation = StorageDiagnostics.Outcome.state_unavailable;
        MediaState after = state.get();
        if (after == null) return null;
        if (!before.version().equals(after.version())) {
          if (query != null) query.validation = StorageDiagnostics.Outcome.volume_changed;
          return null;
        }
        boolean stable = before.equals(after);
        if (query != null)
          query.validation =
              stable
                  ? StorageDiagnostics.Outcome.complete
                  : StorageDiagnostics.Outcome.generation_changed;
        if (rows == null) return null;
        if (stable || attempt > 0) return new RemovableMediaRead(rows, stable);
        // A generation change can make a real deletion look like a disconnected card.
        // Reread once in the same epoch before assigning unavailable albums their grace period.
        before = after;
      } catch (RuntimeException unavailable) {
        if (query != null && query.validation == StorageDiagnostics.Outcome.state_unavailable)
          query.validation =
              unavailable instanceof SecurityException
                  ? StorageDiagnostics.Outcome.denied
                  : StorageDiagnostics.Outcome.failed;
        DiagnosticLog.exception("index.scan_removable_media", "unavailable", unavailable);
        return null;
      } finally {
        if (query != null) query.record();
      }
    }
  }

  private MediaState mediaState(String volume) {
    String version = MediaStore.getVersion(context, volume);
    return version == null
        ? null
        : new MediaState(version, MediaStore.getGeneration(context, volume));
  }

  // Count cursor rows across volumes and recursive listings without querying the provider for
  // totals.
  private static final class ScanRows {
    private final GalleryProgress.Run progress;
    private final GalleryProgress.Stage stage;
    private int visited;

    ScanRows(GalleryProgress.Run progress, GalleryProgress.Stage stage) {
      this.progress = progress;
      this.stage = stage;
    }

    void begin() {
      if (progress != null) progress.update(stage, visited, -1);
    }

    void visit() {
      if (progress != null) progress.update(stage, ++visited, -1);
    }
  }

  private Map<String, Photo> scanMedia(
      String volume, StorageDiagnostics.MediaQuery observation, ScanRows rows) {
    Map<String, Photo> result = new LinkedHashMap<>();
    String[] cols = {
      MediaStore.Files.FileColumns._ID,
      MediaStore.Files.FileColumns.DISPLAY_NAME,
      MediaStore.Files.FileColumns.RELATIVE_PATH,
      MediaStore.Files.FileColumns.SIZE,
      MediaStore.Files.FileColumns.DATE_MODIFIED,
      MediaStore.Images.ImageColumns.DATE_TAKEN,
      MediaStore.MediaColumns.DATE_ADDED,
      MediaStore.MediaColumns.VOLUME_NAME,
      MediaStore.MediaColumns.GENERATION_ADDED,
      MediaStore.MediaColumns.GENERATION_MODIFIED
    };
    String epoch = scanEpoch(volume);
    try (Cursor c = GalleryMediaSelection.scan(context.getContentResolver(), volume, cols)) {
      if (c == null) {
        if (observation != null) observation.query = StorageDiagnostics.Outcome.null_cursor;
        return null;
      }
      while (c.moveToNext()) {
        rows.visit();
        if (observation != null) observation.visited++;
        String folder = c.getString(2), name = c.getString(1), rowVolume = c.getString(7);
        if (!volume.equals(rowVolume)) {
          if (observation != null) {
            observation.wrongVolume++;
            observation.query = StorageDiagnostics.Outcome.wrong_volume;
          }
          return null;
        }
        if (folder == null || name == null) {
          if (observation != null) observation.missing++;
          continue;
        }
        String galleryVolume = PhotoStorage.PRIMARY.equals(volume) ? "external" : volume;
        MediaRevision revision = null;
        ShareSourceRevision shareRevision = null;
        boolean ori = jp.nano.rawgallery.camera.MediaTypes.INSTANCE.isOri(name);
        if (RawFormats.accepts(name)
            && !epoch.isEmpty()
            && !c.isNull(8)
            && !c.isNull(9)
            && c.getLong(8) >= 0
            && c.getLong(9) >= c.getLong(8)) {
          if ((ori || !PhotoStorage.PRIMARY.equals(volume))
              && folder.startsWith("Pictures/CameraSync/")) {
            revision =
                new MediaRevision(
                    ori
                        ? jp.nano.rawgallery.camera.OriMediaStore.uri(volume, c.getLong(0))
                        : ContentUris.withAppendedId(
                            MediaStore.Images.Media.getContentUri(volume), c.getLong(0)),
                    epoch,
                    c.getLong(8),
                    c.getLong(9));
          } else {
            shareRevision = new ShareSourceRevision(epoch, c.getLong(8), c.getLong(9));
          }
        }
        Photo p =
            new Photo(
                ContentUris.withAppendedId(
                    MediaStore.Files.getContentUri(galleryVolume), c.getLong(0)),
                name,
                folder,
                c.getLong(3),
                c.getLong(4),
                c.getLong(5),
                SyncPolicy.secondsToMillis(c.getLong(6)),
                0,
                null,
                revision,
                shareRevision);
        result.put(PhotoIdentityIndex.path(p), p);
      }
      if (observation != null) observation.query = StorageDiagnostics.Outcome.complete;
      return result;
    } catch (RuntimeException unavailable) {
      if (observation != null)
        observation.query =
            unavailable instanceof SecurityException
                ? StorageDiagnostics.Outcome.denied
                : StorageDiagnostics.Outcome.failed;
      throw unavailable;
    } finally {
      if (observation != null) observation.accepted = result.size();
    }
  }

  private static long startScanTime(DiagnosticLog.Recorder recorder) {
    return recorder != null && DiagnosticLog.currentRecorder() == recorder
        ? SystemClock.elapsedRealtimeNanos()
        : -1;
  }

  private static void recordScanTime(
      DiagnosticLog.Recorder recorder, long request, String event, long started) {
    if (started >= 0 && DiagnosticLog.currentRecorder() == recorder)
      DiagnosticLog.event(
          recorder, event, request, "elapsed_ns", SystemClock.elapsedRealtimeNanos() - started);
  }

  private String scanEpoch(String volume) {
    try {
      String value = MediaStore.getVersion(context, volume);
      return value == null ? "" : value;
    } catch (RuntimeException unavailable) {
      return "";
    }
  }

  private boolean scanTree(
      Uri tree,
      String id,
      Map<String, Photo> result,
      Map<String, Photo> base,
      int depth,
      BooleanSupplier obsolete,
      ScanRows rows)
      throws IOException {
    if (obsolete.getAsBoolean()) return false;
    if (depth == 0) rows.begin();
    if (depth > 16) throw new IOException("フォルダの階層が深すぎます");
    Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id);
    String[] cols = {
      DocumentsContract.Document.COLUMN_DOCUMENT_ID,
      DocumentsContract.Document.COLUMN_DISPLAY_NAME,
      DocumentsContract.Document.COLUMN_MIME_TYPE,
      DocumentsContract.Document.COLUMN_SIZE,
      DocumentsContract.Document.COLUMN_LAST_MODIFIED
    };
    try (Cursor c = context.getContentResolver().query(children, cols, null, null, null)) {
      if (c == null) return false;
      boolean complete = completeDocumentListing(c);
      while (c.moveToNext()) {
        if (obsolete.getAsBoolean()) return false;
        rows.visit();
        String child = c.getString(0), name = c.getString(1), mime = c.getString(2);
        if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
          if (!scanTree(tree, child, result, base, depth + 1, obsolete, rows)) complete = false;
          continue;
        }
        if (pendingCameraSyncDocument(tree.getAuthority(), child)) continue;
        if (!RawFormats.accepts(name) && !VideoFormats.accepts(name)) continue;
        boolean external = EXTERNAL_DOCUMENTS.equals(tree.getAuthority()) && child.contains(":");
        int separator = external ? child.indexOf(':') : -1;
        String volume = external ? child.substring(0, separator).toLowerCase(Locale.ROOT) : "";
        String relative = child.substring(separator + 1);
        String folder = relative.substring(0, Math.max(0, relative.lastIndexOf('/') + 1));
        Uri document = DocumentsContract.buildDocumentUriUsingTree(tree, child);
        String key = PhotoIdentityIndex.path(document, folder, name);
        // Preexisting SAF rankings used the document ID's secondary-volume prefix as part of the
        // folder.
        String originalFolder =
            external && !"primary".equals(volume)
                ? child.substring(0, separator + 1) + folder
                : folder;
        Photo previous = result.getOrDefault(key, base.get(key));
        Photo p =
            new Photo(
                document,
                name,
                originalFolder,
                c.getLong(3),
                c.getLong(4) / 1000,
                previous != null
                        && (!jp.nano.rawgallery.camera.MediaTypes.INSTANCE.isOri(name)
                            || previous.size == c.getLong(3))
                    ? previous.taken
                    : 0,
                0,
                0,
                null,
                previous != null && previous.size == c.getLong(3) ? previous.mediaRevision : null);
        if (previous == null || !android.os.Environment.isExternalStorageManager()) {
          if (p.mediaRevision == null && "primary".equals(volume)) {
            var revision = EarlyGallery.verifiedDocumentRevision(context, previous, p);
            if (revision != null)
              p =
                  new Photo(
                      p.uri,
                      p.name,
                      p.folder,
                      p.size,
                      p.modified,
                      p.taken,
                      p.added,
                      p.created,
                      null,
                      revision);
          }
          result.put(key, p);
        }
      }
      return complete;
    }
  }

  /** The legacy identity keeps its original folder; only the browsing album uses this path. */
  static String cameraSyncAlbum(Uri uri, String folder) {
    String path = cameraSyncDocumentPath(uri);
    return path == null ? folder : path.substring(0, path.lastIndexOf('/') + 1);
  }

  static boolean pendingCameraSyncDocument(String authority, String document) {
    if (!EXTERNAL_DOCUMENTS.equals(authority)) return false;
    return isPendingCameraSyncPath(cameraSyncDocumentPath(document));
  }

  private static boolean isPendingCameraSyncPath(String path) {
    return path != null
        && PENDING_FILE.matcher(path.substring(path.lastIndexOf('/') + 1)).matches();
  }

  static final class PendingSafDocument extends IOException {
    private PendingSafDocument() {
      super("公開前のファイルは開けません。");
    }
  }

  static void requireReadableLibraryUri(Uri uri) throws PendingSafDocument {
    // A SAF open can trigger a media scan even when the provider refuses to read the pending file.
    if (isPendingCameraSyncPath(cameraSyncDocumentPath(uri))) throw new PendingSafDocument();
  }

  static String cameraSyncDocumentPath(Uri uri) {
    if (!EXTERNAL_DOCUMENTS.equals(uri.getAuthority())) return null;
    try {
      return cameraSyncDocumentPath(DocumentsContract.getDocumentId(uri));
    } catch (IllegalArgumentException invalidDocument) {
      return null;
    }
  }

  private static String cameraSyncDocumentPath(String document) {
    if (document == null) return null;
    int separator = document.indexOf(':');
    if (separator <= 0) return null;
    String path = document.substring(separator + 1);
    return path.startsWith("Pictures/CameraSync/") && path.lastIndexOf('/') < path.length() - 1
        ? path
        : null;
  }

  static boolean isPrimaryStagedDocument(Photo photo) {
    return cameraSyncDocumentPath(photo.uri) != null
        && DocumentsContract.getDocumentId(photo.uri).regionMatches(true, 0, "primary:", 0, 8);
  }

  /** Prefer the granted document representation when browsing with scoped storage. */
  static Photo preferredDocument(Context context, Photo photo) {
    if (Environment.isExternalStorageManager()) return photo;
    try {
      List<Photo> documents =
          grantedDocuments(context, photo, uri -> queryDocument(context, uri), false);
      return documents.isEmpty() ? photo : documents.get(documents.size() - 1);
    } catch (IOException | RuntimeException unavailable) {
      return photo;
    }
  }

  @FunctionalInterface
  interface DocumentRow {
    Cursor query(Uri document);
  }

  private static Cursor queryDocument(Context context, Uri document) {
    return context
        .getContentResolver()
        .query(
            document,
            new String[] {
              DocumentsContract.Document.COLUMN_SIZE,
              DocumentsContract.Document.COLUMN_LAST_MODIFIED
            },
            null,
            null,
            null);
  }

  private static List<Photo> grantedDocuments(
      Context context, Photo photo, DocumentRow documentRows, boolean required) throws IOException {
    String volume = PhotoStorage.volumeOf(photo.uri);
    String volumeId = PhotoStorage.PRIMARY.equals(volume) ? "primary" : volume;
    String path = photo.folder + photo.name;
    List<Photo> documents = new ArrayList<>();
    for (UriPermission grant : context.getContentResolver().getPersistedUriPermissions()) {
      Uri tree = grant.getUri();
      if (!grant.isReadPermission()
          || !DocumentsContract.isTreeUri(tree)
          || !"com.android.externalstorage.documents".equals(tree.getAuthority())) continue;
      String root = DocumentsContract.getTreeDocumentId(tree);
      int colon = root.indexOf(':');
      if (colon < 0 || !volumeId.equalsIgnoreCase(root.substring(0, colon))) continue;
      String directory = root.substring(colon + 1);
      if (!directory.isEmpty() && !path.startsWith(directory + "/")) continue;
      String prefix = root.substring(0, colon + 1);
      if (pendingCameraSyncDocument(tree.getAuthority(), prefix + path)) continue;
      Uri document = DocumentsContract.buildDocumentUriUsingTree(tree, prefix + path);
      try (Cursor row = documentRows.query(document)) {
        if (row == null
            || !row.moveToFirst()
            || row.isNull(0)
            || row.getLong(0) != photo.size
            || required && (row.isNull(1) || !completeDocumentListing(row))) {
          if (required) throw new IOException("移動前のフォルダの写真を確認できません。");
          continue;
        }
        String folder = PhotoStorage.PRIMARY.equals(volume) ? photo.folder : prefix + photo.folder;
        Photo representation =
            new Photo(document, photo.name, folder, photo.size, row.getLong(1) / 1000, photo.taken);
        if (!row.moveToNext()) documents.add(representation);
        else if (required) throw new IOException("移動前のフォルダの写真を一意に確認できません。");
      } catch (RuntimeException unavailable) {
        if (required) throw new IOException("移動前のフォルダの写真を確認できません。", unavailable);
        // The media row remains the normal visible source if its optional grant is inaccessible.
      }
    }
    return documents;
  }

  static List<Photo> stagedSourceReferences(Context context, Photo media) throws IOException {
    return stagedSourceReferences(context, media, uri -> queryDocument(context, uri));
  }

  static List<Photo> stagedSourceReferences(Context context, Photo media, DocumentRow documentRows)
      throws IOException {
    List<Photo> references = new ArrayList<>();
    references.add(media);
    List<Photo> documents = grantedDocuments(context, media, documentRows, true);
    if (documents.isEmpty()) return references;
    ContentResolver resolver = context.getContentResolver();
    try (var file = resolver.openFileDescriptor(MediaStore.setRequireOriginal(media.uri), "r")) {
      if (file == null) throw new IOException("移動元の写真を確認できません。");
      var actual = Os.fstat(file.getFileDescriptor());
      for (Photo photo : documents) {
        if (!isPrimaryStagedDocument(photo)) continue;
        try (var document = resolver.openFileDescriptor(photo.uri, "r")) {
          if (document == null) throw new IOException("移動前のフォルダを確認できません。");
          var view = Os.fstat(document.getFileDescriptor());
          if (actual.st_size != photo.size
              || actual.st_size != view.st_size
              || actual.st_dev != view.st_dev
              || actual.st_ino <= 0
              || actual.st_ino != view.st_ino) throw new IOException("移動元の写真とフォルダの参照が一致しません。");
          references.add(photo);
        }
      }
      return references;
    } catch (ErrnoException unavailable) {
      throw new IOException("移動元の写真の参照を確認できません。", unavailable);
    }
  }

  static boolean stagedDocumentExists(ContentResolver resolver, Uri reference) throws IOException {
    try {
      String document = DocumentsContract.getDocumentId(reference);
      String tree = DocumentsContract.getTreeDocumentId(reference);
      String parent = document.substring(0, document.lastIndexOf('/'));
      if (!parent.equals(tree) && !parent.startsWith(tree + "/"))
        throw new IOException("移動前のフォルダの範囲を確認できません。");
      // Opening a removed document can throw a generic provider error during tree validation.
      // Only a complete, authorized parent listing can prove that the old path is gone.
      Uri listing = DocumentsContract.buildChildDocumentsUriUsingTree(reference, parent);
      try (Cursor children =
          resolver.query(
              listing,
              new String[] {DocumentsContract.Document.COLUMN_DOCUMENT_ID},
              null,
              null,
              null)) {
        if (children == null) throw new IOException("移動前のフォルダを確認できません。");
        if (!completeDocumentListing(children)) throw new IOException("移動前のフォルダを確認できません。");
        while (children.moveToNext()) {
          if (children.isNull(0)) throw new IOException("移動前のフォルダを確認できません。");
          if (document.equals(children.getString(0))) return true;
        }
        return false;
      }
    } catch (IllegalArgumentException | SecurityException unavailable) {
      throw new IOException("移動前のフォルダを確認できません。", unavailable);
    }
  }

  static boolean matchesStagedDocument(Context context, Uri canonical, Photo document) {
    try {
      verifyStagedDocument(context, canonical, document);
      return true;
    } catch (IOException | RuntimeException unavailable) {
      return false;
    }
  }

  static void verifyStagedDocument(Context context, Uri canonical, Photo document)
      throws IOException {
    requireReadableLibraryUri(document.uri);
    ContentResolver resolver = context.getContentResolver();
    try (var media = resolver.openFileDescriptor(MediaStore.setRequireOriginal(canonical), "r");
        var view = resolver.openFileDescriptor(document.uri, "r")) {
      if (media == null || view == null) throw new IOException("Original document unavailable");
      var witness = StagedFileWitness.read(media, document.size);
      witness.requireSame(view);
      witness.requireSame(media);
    }
  }

  static boolean currentDocumentMatches(Context context, Photo photo) throws IOException {
    requireReadableLibraryUri(photo.uri);
    try (Cursor row = queryDocument(context, photo.uri)) {
      return MediaStoreRow.moveToOnlyRow(row)
          && row.getType(0) == Cursor.FIELD_TYPE_INTEGER
          && row.getType(1) == Cursor.FIELD_TYPE_INTEGER
          && photo.size > 0
          && photo.modified > 0
          && row.getLong(0) == photo.size
          && row.getLong(1) / 1000 == photo.modified;
    } catch (IllegalArgumentException | SecurityException unavailable) {
      throw new IOException("フォルダの写真を確認できません。", unavailable);
    }
  }

  private static boolean completeDocumentListing(Cursor rows) {
    var extras = rows.getExtras();
    return extras != null
        && !extras.getBoolean(DocumentsContract.EXTRA_LOADING)
        && !extras.containsKey(DocumentsContract.EXTRA_ERROR);
  }

  void stabilizeLocalIdentities(Map<String, Photo> local) throws IOException {
    try (PhotoMoveStore store = new PhotoMoveStore(context)) {
      PhotoIdentityIndex.resolve(context, store, local, Map.of());
    }
  }

  static PhotoIdentity moveIdentity(Context context, PhotoMoveStore store, Photo media)
      throws IOException {
    String path = PhotoIdentityIndex.path(media);
    Map<String, Photo> visible = new HashMap<>();
    visible.put(path, preferredDocument(context, media));
    PhotoIdentityIndex.resolve(context, store, visible, Map.of(path, media));
    Photo photo = visible.get(path);
    return new PhotoIdentity(photo.archiveKey(), photo.tagSource(), photo.sortTime());
  }

  private static String hiddenMoveLocation(Map<String, Photo> photos, PhotoMoveStore.Item move) {
    if (move == null || move.target() == null) return null;
    String source = findMovedPath(photos, move.source());
    String target = findMovedPath(photos, move.target());
    if (source == null || target == null) return null;
    return move.stage() == PhotoMoveState.REMAPPED ? source : target;
  }

  private static String findMovedPath(Map<String, Photo> photos, String imageUri) {
    Uri image = Uri.parse(imageUri);
    String volume = PhotoStorage.volumeOf(image);
    Uri file =
        ContentUris.withAppendedId(
            MediaStore.Files.getContentUri(
                PhotoStorage.PRIMARY.equals(volume) ? "external" : volume),
            ContentUris.parseId(image));
    for (var entry : photos.entrySet())
      if (file.equals(entry.getValue().uri)) return entry.getKey();
    return null;
  }

  /** Only a real birth-time attribute is accepted; ctime/mtime are not creation dates. */
  static long creationTime(Context c, Photo p) {
    try (Cursor cursor =
        c.getContentResolver()
            .query(p.uri, new String[] {MediaStore.MediaColumns.DATA}, null, null, null)) {
      if (cursor == null || !cursor.moveToFirst() || cursor.isNull(0)) return 0;
      Object value =
          java.nio.file.Files.getAttribute(
              java.nio.file.Paths.get(cursor.getString(0)), "unix:birthtime");
      return value instanceof java.nio.file.attribute.FileTime
          ? Math.max(0, ((java.nio.file.attribute.FileTime) value).toMillis())
          : 0;
    } catch (Exception unsupportedOrUnavailable) {
      return 0;
    }
  }

  static String previewKey(Photo p) throws IOException {
    return PhotoKeyDigest.sha256("raw-preview-v2:" + p.snapshotCacheKey());
  }

  /** Review never generates, repairs or invalidates a preview, even if decoding fails. */
  Preview reviewPreview(Photo p) throws IOException {
    String key = previewKey(p);
    File image = new File(prepared, key + ".webp"),
        metadata = new File(prepared, key + ".webp.json");
    if (!image.isFile() || !metadata.isFile()) return null;
    // A moved import may carry a verified digest. Never trust that marker alone.
    synchronized (PUBLISH_LOCK) {
      Preview normal = reviewCopy(image, metadata, null);
      if (normal != null || !mayHaveStagedProof(p)) return normal;
    }
    var proof = readProof(p);
    if (proof == null) return null;
    synchronized (PUBLISH_LOCK) {
      return reviewCopy(image, metadata, proof);
    }
  }

  private static Preview reviewCopy(File image, File metadata, PhotoMove.StagedRead proof) {
    Preview hit = readPreparedPreview(image, metadata, proof);
    if (hit == null || hit.width <= 0 || hit.height <= 0) return null;
    return new Preview(hit.file, hit.model, hit.width, hit.height, hit.orientation);
  }

  // Inventory can check both publication identities without parsing 30,000 JSON files.
  String reviewRevision(Photo photo) throws IOException {
    String key = previewKey(photo);
    synchronized (PUBLISH_LOCK) {
      var pair =
          PreparedIdentity.read(
              new File(prepared, key + ".webp"), new File(prepared, key + ".webp.json"));
      if (pair.image == null || pair.metadata == null) return null;
      return PhotoKeyDigest.sha256(key + ":" + pair);
    }
  }

  // Only a negative filter. A concurrent publication still goes through preparePublication.
  Set<String> preparedCandidates() {
    String[] names = prepared.list((dir, name) -> name.length() == 69 && name.endsWith(".webp"));
    if (names == null) return null;
    Set<String> result = new HashSet<>();
    for (String name : names) result.add(name.substring(0, 64));
    return result;
  }

  boolean prepared(Photo p) throws IOException {
    return prepared(p, previewKey(p), null);
  }

  // One ledger connection for an inventory, without caching a single proof across rows.
  boolean prepared(Photo p, String key, PhotoMove mover) throws IOException {
    File image = new File(prepared, key + ".webp");
    File metadata = new File(prepared, key + ".webp.json");
    if (!image.isFile() || !metadata.isFile()) return false;
    requireReadableLibraryUri(p.uri);
    var proof = mover != null && mayHaveStagedProof(p) ? mover.stagedRead(p) : readProof(p);
    synchronized (PUBLISH_LOCK) {
      return proof == null
          ? image.isFile() && metadata.isFile()
          : readPreparedPreview(image, metadata, proof) != null;
    }
  }

  boolean prepare(Photo p, BooleanSupplier cancelled) throws IOException {
    if (cancelled.getAsBoolean()) return false;
    if (DiagnosticLog.currentRecorder() != null)
      DiagnosticLog.event("preparation.item_start", 0, "photo", DiagnosticLog.photo(p.uri));
    try {
      preview(p, cancelled);
    } catch (InterruptedIOException e) {
      if (DiagnosticLog.currentRecorder() != null)
        DiagnosticLog.event("preparation.item_cancel", 0, "photo", DiagnosticLog.photo(p.uri));
      return false;
    }
    if (DiagnosticLog.currentRecorder() != null)
      DiagnosticLog.event("preparation.item_end", 0, "photo", DiagnosticLog.photo(p.uri));
    return true;
  }

  // Run only off the UI thread. Remove derived images whose indexed source/version is gone.
  void prunePrepared(java.util.Set<String> keep, java.util.function.BooleanSupplier cancelled) {
    prunePrepared(keep, cancelled, null);
  }

  void prunePrepared(
      java.util.Set<String> keep,
      java.util.function.BooleanSupplier cancelled,
      java.util.function.IntConsumer progress) {
    File[] files = prepared.listFiles();
    if (files == null) return;
    for (int index = 0; index < files.length; index++) {
      if (progress != null) progress.accept(index);
      if (cancelled.getAsBoolean()) return;
      File file = files[index];
      String name = file.getName();
      if (!name.endsWith(".webp") && !name.endsWith(".webp.json")) continue;
      String key = name.substring(0, name.indexOf(".webp"));
      if (!keep.contains(key))
        synchronized (PUBLISH_LOCK) {
          if (cancelled.getAsBoolean()) return;
          file.delete();
        }
    }
    if (progress != null) progress.accept(files.length);
  }

  Bitmap thumbnail(Photo p, int edge, java.util.function.BooleanSupplier cancelled)
      throws IOException {
    checkPreparation(cancelled);
    return thumbnail(p, edge, cancelled, false, null, readProof(p));
  }

  Bitmap thumbnailForDisplay(Photo p, int edge, java.util.function.BooleanSupplier cancelled)
      throws IOException {
    return thumbnailForDisplay(p, edge, cancelled, null);
  }

  Bitmap thumbnailForDisplay(
      Photo p, int edge, java.util.function.BooleanSupplier cancelled, CancellationSignal signal)
      throws IOException {
    ImportedThumbnail cached = importedThumbnailForDisplay(p, edge, cancelled, signal);
    if (cached != null) return cached.bitmap();
    var proof = readProof(p);
    if (proof != null) cached = importedThumbnail(p, edge, cancelled, signal, proof, false);
    return cached != null ? cached.bitmap() : thumbnail(p, edge, cancelled, true, signal, proof);
  }

  ImportedThumbnail gridImage(
      Photo photo, int size, BooleanSupplier cancelled, CancellationSignal signal)
      throws IOException {
    PhotoMove.StagedRead proof;
    try {
      proof = readProof(photo);
    } catch (PhotoMove.Failure unavailable) {
      return new ImportedThumbnail(
          recoverDisplay(photo, size, cancelled, unavailable).bitmap(), null, false);
    }
    return new ImportedThumbnail(thumbnailForDisplay(photo, size, cancelled, signal, proof), proof);
  }

  ViewerImage recoverDisplay(
      Photo photo, int edge, BooleanSupplier cancelled, PhotoMove.Failure failure)
      throws IOException {
    if (background) throw failure;
    return DisplayRecovery.read(context, stagedReader, photo, edge, cancelled, failure);
  }

  record ImportedThumbnail(Bitmap bitmap, PhotoMove.StagedRead proof, boolean reusable) {
    ImportedThumbnail(Bitmap bitmap, PhotoMove.StagedRead proof) {
      this(bitmap, proof, true);
    }
  }

  /** An in-process queue hint. Every hit still goes through the current row or staged proof. */
  boolean hasRecentImportPreview(Photo p) {
    return imported.recent(p);
  }

  ImportedThumbnail importedThumbnailForDisplay(
      Photo p, int edge, BooleanSupplier cancelled, CancellationSignal signal) throws IOException {
    return importedThumbnail(p, edge, cancelled, signal, null, true);
  }

  private ImportedThumbnail importedThumbnail(
      Photo p,
      int edge,
      BooleanSupplier cancelled,
      CancellationSignal signal,
      PhotoMove.StagedRead staged,
      boolean discoverStaged)
      throws IOException {
    checkDisplayCancellation(cancelled, signal);
    Bitmap cached = null;
    try (DiagnosticLog.Scope span = DiagnosticLog.span("repository.imported_tile")) {
      var read = importedRead(p, staged, discoverStaged);
      if (read == null) return null;
      cached = imported.tile(read.key(), edge);
      if (cached == null) return null;
      if (!currentImported(p, read, signal)) return null;
      checkDisplayCancellation(cancelled, signal);
      DiagnosticLog.event("cache.imported_tile", span.id, "hit", true);
      Bitmap completed = cached;
      cached = null;
      return new ImportedThumbnail(completed, read.proof());
    } catch (InterruptedIOException | OperationCanceledException cancelledRead) {
      throw cancelledRead;
    } catch (IOException | RuntimeException unavailable) {
      return null;
    } finally {
      if (cached != null) cached.recycle();
    }
  }

  private static void checkDisplayCancellation(BooleanSupplier cancelled, CancellationSignal signal)
      throws InterruptedIOException {
    checkPreparation(cancelled);
    if (signal != null) signal.throwIfCanceled();
  }

  private record ImportedRead(
      String key, PhotoMove.StagedRead proof, ImportedPhotoPreviews.Alias alias) {}

  private ImportedRead importedRead(Photo p, PhotoMove.StagedRead staged, boolean discoverStaged)
      throws IOException {
    if (p.isVideo() || p.isArchived()) return null;
    var alias = staged == null ? imported.candidate(p) : null;
    if (staged == null && discoverStaged && alias != null && alias.staged()) {
      if (!imported.hasAssets(alias.contentKey())) return null;
      staged = readProof(p);
    }
    if (staged != null) {
      String key = ImportedPhotoPreviews.contentKey(staged.bytes(), staged.sha());
      return key == null ? null : new ImportedRead(key, staged, null);
    }
    if (alias == null) return null;
    return new ImportedRead(alias.contentKey(), null, alias);
  }

  private boolean currentImported(Photo p, ImportedRead read, CancellationSignal signal)
      throws IOException {
    if (read.alias() != null) return imported.current(p, read.alias(), signal);
    // A SAF document must still refer to the same file as its verified MediaStore peer.
    if (read.proof().document() != null) {
      verifyStagedThumbnailDocument(read.proof());
    } else {
      try (var mover = stagedReader.get()) {
        mover.requireStagedReadCurrent(read.proof());
      }
    }
    return true;
  }

  Bitmap thumbnailForDisplay(
      Photo p,
      int edge,
      BooleanSupplier cancelled,
      CancellationSignal signal,
      PhotoMove.StagedRead staged)
      throws IOException {
    ImportedThumbnail cached = importedThumbnail(p, edge, cancelled, signal, staged, false);
    return cached != null ? cached.bitmap() : thumbnail(p, edge, cancelled, true, signal, staged);
  }

  private Bitmap thumbnail(
      Photo p,
      int edge,
      java.util.function.BooleanSupplier cancelled,
      boolean bounded,
      CancellationSignal signal,
      PhotoMove.StagedRead staged)
      throws IOException {
    checkPreparation(cancelled);
    if (staged != null) return thumbnailBitmap(preview(p, cancelled, staged), edge, bounded);
    Uri actual = p.uri;
    if ("media".equals(actual.getAuthority())) {
      long task = DiagnosticLog.parent();
      try (DiagnosticLog.Scope ignored = DiagnosticLog.span("thumbnail.provider")) {
        if (signal != null) {
          checkPreparation(cancelled);
          signal.throwIfCanceled();
        }
        Bitmap bitmap =
            loadProviderThumbnail(
                context.getContentResolver(),
                actual,
                new android.util.Size(edge, edge),
                signal,
                task);
        if (bitmap == null) throw new IOException("No provider thumbnail");
        boolean transferred = false;
        try {
          try {
            checkPreparation(cancelled);
            if (signal != null) signal.throwIfCanceled();
          } catch (InterruptedIOException | OperationCanceledException cancelledAfterReturn) {
            var recorder = DiagnosticLog.currentRecorder();
            if (recorder != null && task != 0)
              DiagnosticLog.event(
                  recorder, "thumbnail.discard", DiagnosticLog.parent(), "task", task);
            throw cancelledAfterReturn;
          }
          if (!actual.equals(currentMediaUri(context, p)))
            throw new IOException("サムネイルの参照が変わりました。");
          // Size is a hint to the provider. This bounds the retained image after Android decodes
          // it.
          int longest = Math.max(bitmap.getWidth(), bitmap.getHeight());
          if (bounded && longest > edge) {
            double scale = (double) edge / longest;
            Bitmap scaled =
                Bitmap.createScaledBitmap(
                    bitmap,
                    Math.max(1, (int) Math.round(bitmap.getWidth() * scale)),
                    Math.max(1, (int) Math.round(bitmap.getHeight() * scale)),
                    true);
            transferred = scaled == bitmap;
            return scaled;
          }
          transferred = true;
          return bitmap;
        } finally {
          if (!transferred) bitmap.recycle();
        }
      } catch (IOException | RuntimeException e) {
        if (signal != null && e instanceof OperationCanceledException aborted) throw aborted;
        checkPreparation(cancelled);
        if (signal != null) signal.throwIfCanceled();
        currentMediaUri(context, p);
      }
    }
    if (signal != null) {
      checkPreparation(cancelled);
      signal.throwIfCanceled();
    }
    if (p.isVideo()) return videoThumbnail(p, edge, cancelled);
    return thumbnailBitmap(preview(p, cancelled), edge, bounded);
  }

  private static Bitmap loadProviderThumbnail(
      ContentResolver resolver,
      Uri uri,
      android.util.Size size,
      CancellationSignal signal,
      long task)
      throws IOException {
    var recorder = DiagnosticLog.currentRecorder();
    if (recorder == null || task == 0) return resolver.loadThumbnail(uri, size, signal);
    long started = SystemClock.elapsedRealtimeNanos();
    long ended = 0;
    int outcome = 4;
    try {
      Bitmap bitmap = resolver.loadThumbnail(uri, size, signal);
      ended = SystemClock.elapsedRealtimeNanos();
      outcome = bitmap == null ? 2 : 1;
      return bitmap;
    } catch (OperationCanceledException cancelled) {
      ended = SystemClock.elapsedRealtimeNanos();
      outcome = 3;
      throw cancelled;
    } catch (IOException | RuntimeException failure) {
      ended = SystemClock.elapsedRealtimeNanos();
      throw failure;
    } finally {
      if (ended != 0)
        DiagnosticLog.event(
            recorder,
            "thumbnail.call",
            DiagnosticLog.parent(),
            "task",
            task,
            "started_ns",
            started,
            "ended_ns",
            ended,
            "outcome",
            outcome);
    }
  }

  private static Bitmap thumbnailBitmap(Preview preview, int edge, boolean bounded)
      throws IOException {
    return bounded ? bitmapBounded(preview, edge) : bitmap(preview, edge);
  }

  private Bitmap videoThumbnail(Photo p, int edge, java.util.function.BooleanSupplier cancelled)
      throws IOException {
    checkPreparation(cancelled);
    try (android.media.MediaMetadataRetriever retriever =
        new android.media.MediaMetadataRetriever()) {
      retriever.setDataSource(context, p.uri);
      Bitmap frame =
          retriever.getScaledFrameAtTime(
              0,
              android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
              Math.max(1, edge),
              Math.max(1, edge));
      if (frame == null) throw new IOException("動画のサムネイルを取得できません");
      if (cancelled.getAsBoolean()) {
        frame.recycle();
        checkPreparation(cancelled);
      }
      return frame;
    } catch (RuntimeException error) {
      throw new IOException("動画のサムネイルを取得できません", error);
    }
  }

  public Preview preview(Photo p) throws IOException {
    return preview(p, () -> false);
  }

  Preview preview(Photo p, java.util.function.BooleanSupplier cancelled) throws IOException {
    return preview(p, cancelled, readProof(p));
  }

  Preview previewForViewer(Photo p, BooleanSupplier cancelled) throws IOException {
    PreviewGenerationSlots.checkCancellation(cancelled);
    return preview(p, cancelled, readProof(p), true);
  }

  record ViewerImage(Preview preview, Bitmap bitmap) {}

  ViewerImage viewerImage(Photo p, BooleanSupplier cancelled) throws IOException {
    PreviewGenerationSlots.checkCancellation(cancelled);
    PhotoMove.StagedRead proof = null;
    boolean proofChecked = false;
    try {
      // A direct import alias can bypass the move journal on ordinary CameraSync photos.
      ImportedRead read = importedRead(p, null, true);
      if (read == null) {
        proof = readProof(p);
        proofChecked = true;
        if (proof != null) read = importedRead(p, proof, false);
      }
      if (read != null) {
        Preview hit = imported.viewer(read.key());
        if (hit != null) {
          PreviewGenerationSlots.checkCancellation(cancelled);
          Bitmap bitmap = bitmapBounded(hit, 1600);
          boolean accepted = false;
          try {
            if (currentImported(p, read, null)) {
              PreviewGenerationSlots.checkCancellation(cancelled);
              DiagnosticLog.event("cache.imported_viewer", DiagnosticLog.parent(), "hit", true);
              GenerationAdmission.bypass(lane(true), "imported_hit");
              accepted = true;
              return new ViewerImage(hit, bitmap);
            }
          } finally {
            if (!accepted) bitmap.recycle();
          }
        }
      }
    } catch (InterruptedIOException stopped) {
      throw stopped;
    } catch (IOException | RuntimeException unavailable) {
      // An invalid, evicted, or unreadable derivative falls through to the ordinary viewer.
    }
    Preview fallback = preview(p, cancelled, proofChecked ? proof : readProof(p), true);
    return new ViewerImage(fallback, bitmapBounded(fallback, 1600));
  }

  private Preview preview(Photo p, BooleanSupplier cancelled, PhotoMove.StagedRead staged)
      throws IOException {
    return preview(p, cancelled, staged, false);
  }

  private Preview preview(
      Photo p, BooleanSupplier cancelled, PhotoMove.StagedRead staged, boolean viewer)
      throws IOException {
    try (DiagnosticLog.Scope span = DiagnosticLog.span("repository.preview")) {
      try {
        if (p.isVideo() || p.isArchived()) return externalPreview(p);
        String key = previewKey(p);
        if (viewer) PreviewGenerationSlots.checkCancellation(cancelled);
        else checkPreparation(cancelled);
        Preview hit;
        synchronized (PUBLISH_LOCK) {
          hit =
              readPreparedPreview(
                  new File(prepared, key + ".webp"),
                  new File(prepared, key + ".webp.json"),
                  staged);
        }
        if (hit != null) {
          DiagnosticLog.event("cache.compact", span.id, "hit", true);
          GenerationAdmission.bypass(lane(viewer), "prepared_hit");
          return hit;
        }
        return generate(p, key, staged, cancelled, viewer, SourceUse.COMPACT, span.id);
      } catch (IOException | RuntimeException e) {
        DiagnosticLog.event("repository.fail", span.id, "error", e.getClass().getSimpleName());
        throw e;
      }
    }
  }

  /** The caller holds PUBLISH_LOCK. Repairs belong to the generation path. */
  private static Preview readPreparedPreview(
      File image, File metadata, PhotoMove.StagedRead staged) {
    if (!image.isFile() || !metadata.isFile()) return null;
    try {
      JSONObject j = new JSONObject(readText(metadata));
      if (!matchesStagedCache(j, staged)) return null;
      return preparedPreview(
          image, metadata, j.getString("model"), j.getInt("width"), j.getInt("height"));
    } catch (Exception invalid) {
      return null;
    }
  }

  private static void checkPreparation(BooleanSupplier cancelled) throws InterruptedIOException {
    if (cancelled.getAsBoolean()) throw new InterruptedIOException("Preview preparation paused");
  }

  private String lane(boolean viewer) {
    return background ? "background" : viewer ? "viewer" : "normal";
  }

  /** Record one observation per attempt, using the recorder captured before the wait. */
  private static final class GenerationAdmission implements PreviewGenerationSlots.Observation {
    private final DiagnosticLog.Recorder recorder;
    private final long id;
    private final long startedNs;
    private final String lane;
    private int reasons;

    private GenerationAdmission(DiagnosticLog.Recorder recorder, String lane) {
      this.recorder = recorder;
      this.lane = lane;
      id = DiagnosticLog.id();
      DiagnosticLog.event(recorder, "repository.admission_start", id, "lane", lane);
      startedNs = SystemClock.elapsedRealtimeNanos();
    }

    static GenerationAdmission start(String lane) {
      DiagnosticLog.Recorder recorder = DiagnosticLog.currentRecorder();
      return recorder == null ? null : new GenerationAdmission(recorder, lane);
    }

    static void bypass(String lane, String reason) {
      DiagnosticLog.Recorder recorder = DiagnosticLog.currentRecorder();
      if (recorder != null)
        DiagnosticLog.event(
            recorder,
            "repository.admission_bypass",
            DiagnosticLog.id(),
            "lane",
            lane,
            "reason",
            reason);
    }

    @Override
    public void waited(int flags) {
      reasons |= flags;
    }

    void finish(String outcome, long observedNs) {
      if (DiagnosticLog.currentRecorder() == recorder)
        DiagnosticLog.event(
            recorder,
            "repository.admission_end",
            id,
            "lane",
            lane,
            "outcome",
            outcome,
            "wait_ns",
            observedNs - startedNs,
            "reason_bits",
            reasons);
    }
  }

  private enum SourceUse {
    COMPACT,
    METADATA,
    BORROW
  }

  private Preview generate(
      Photo p,
      String key,
      PhotoMove.StagedRead proof,
      BooleanSupplier cancelled,
      boolean viewer,
      SourceUse use,
      long spanId)
      throws IOException {
    GenerationAdmission admission = GenerationAdmission.start(lane(viewer));
    if (admission != null) DiagnosticLog.event(admission.recorder, "repository.lock_wait", spanId);
    if (background) {
      synchronized (BACKGROUND_KEYS[Math.floorMod(key.hashCode(), BACKGROUND_KEYS.length)]) {
        observeAcquisition(cancelled, viewer, admission, spanId);
        return generateAdmitted(p, key, proof, cancelled, use);
      }
    }
    try {
      FOREGROUND.acquire(viewer, key, cancelled, admission);
    } catch (InterruptedIOException stopped) {
      observeAbortedAdmission(admission);
      throw stopped;
    }
    try {
      observeAcquisition(cancelled, true, admission, spanId);
      return generateAdmitted(p, key, proof, cancelled, use);
    } finally {
      FOREGROUND.release(viewer);
    }
  }

  private static void observeAcquisition(
      BooleanSupplier cancelled, boolean checkInterrupt, GenerationAdmission admission, long spanId)
      throws InterruptedIOException {
    long acquiredNs = admission == null ? 0 : SystemClock.elapsedRealtimeNanos();
    if (admission != null)
      DiagnosticLog.event(admission.recorder, "repository.lock_acquired", spanId);
    try {
      if (checkInterrupt) PreviewGenerationSlots.checkCancellation(cancelled);
      else checkPreparation(cancelled);
    } catch (InterruptedIOException stopped) {
      observeAbortedAdmission(admission);
      throw stopped;
    }
    if (admission != null) admission.finish("acquired", acquiredNs);
  }

  private static void observeAbortedAdmission(GenerationAdmission admission) {
    if (admission != null)
      admission.finish(
          Thread.currentThread().isInterrupted() ? "interrupted" : "cancelled",
          SystemClock.elapsedRealtimeNanos());
  }

  private Preview generateAdmitted(
      Photo p, String key, PhotoMove.StagedRead proof, BooleanSupplier cancelled, SourceUse use)
      throws IOException {
    if (use != SourceUse.COMPACT) {
      requireCurrentProof(p, proof);
      checkPreparation(cancelled);
    } else {
      Preview hit = preparePublication(p, key, proof, cancelled);
      DiagnosticLog.event("cache.compact", DiagnosticLog.parent(), "hit", hit != null);
      if (hit != null) return hit;
    }
    File jpg = new File(previews, key + ".jpg"), meta = new File(previews, key + ".json");
    synchronized (SOURCE_READS) {
      SOURCE_GENERATIONS.add(jpg);
    }
    boolean compactSource = false;
    try {
      if (use == SourceUse.COMPACT) {
        Preview source;
        try (DiagnosticLog.Scope span = DiagnosticLog.span("repository.sourcePreview")) {
          try {
            if (background) checkPreparation(cancelled);
            source = generateSource(p, proof, cancelled, jpg, meta);
          } catch (IOException | RuntimeException e) {
            DiagnosticLog.event("repository.fail", span.id, "error", e.getClass().getSimpleName());
            throw e;
          }
        }
        compactSource = true;
        return compact(p, key, proof, cancelled, source);
      }
      Preview source = generateSource(p, proof, cancelled, jpg, meta);
      if (use == SourceUse.BORROW) {
        synchronized (SOURCE_READS) {
          SOURCE_READS.merge(jpg, 1, Integer::sum);
        }
      }
      return source;
    } finally {
      synchronized (SOURCE_READS) {
        SOURCE_GENERATIONS.remove(jpg);
        if (compactSource && !SOURCE_READS.containsKey(jpg)) deleteSourcePair(jpg, meta);
      }
    }
  }

  private Preview externalPreview(Photo p) throws IOException {
    if (p.isVideo()) throw new IOException("動画は写真プレビューの対象外です");
    if (E2Cleanup.archived(p.uri)) return E2Cleanup.preview(context, p.uri);
    try (ArchiveStore store = new ArchiveStore(context)) {
      return store.preview(p.uri.getHost());
    } catch (Exception e) {
      throw new IOException("保存済みプレビューを読めません", e);
    }
  }

  // Use the verified import image, never fall back to opening the original here.
  boolean promoteImport(
      Photo photo, Preview viewer, String sha, boolean staged, BooleanSupplier stop)
      throws IOException {
    var proof = readProof(photo);
    if (proof == null ? staged : !sha.equals(proof.sha()) || photo.size != proof.bytes())
      return false;
    if (!prepared(photo)) compact(photo, previewKey(photo), proof, stop, viewer);
    return true;
  }

  private Preview compact(
      Photo p, String key, PhotoMove.StagedRead proof, BooleanSupplier cancelled, Preview source)
      throws IOException {
    File webp = new File(prepared, key + ".webp"), meta = new File(prepared, key + ".webp.json");
    File staged = null, stagedMeta = null;
    try {
      checkPreparation(cancelled);
      staged = File.createTempFile("compact-", ".part", previews);
      Preview compact;
      try (DiagnosticLog.Scope ignored = DiagnosticLog.span("preview.compact")) {
        compact = CompactPreview.save(source, staged);
      }
      checkPreparation(cancelled);
      stagedMeta = File.createTempFile("compact-meta-", ".part", previews);
      try (FileOutputStream out = new FileOutputStream(stagedMeta)) {
        JSONObject j =
            new JSONObject()
                .put("model", compact.model)
                .put("width", compact.width)
                .put("height", compact.height);
        markStagedCache(j, proof);
        out.write(j.toString().getBytes(StandardCharsets.UTF_8));
      } catch (JSONException e) {
        throw new IOException(e);
      }
      requireCurrentProof(p, proof);
      checkPreparation(cancelled);
      synchronized (PUBLISH_LOCK) {
        checkPreparation(cancelled);
        Preview winner = readPreparedPreview(webp, meta, proof);
        if (winner != null) return winner;
        if (webp.isFile() && meta.isFile()) throw new IOException("プレビューの参照が変わりました。");
        publishPreparedPair(staged, stagedMeta, webp, meta);
        return preparedPreview(webp, meta, compact.model, compact.width, compact.height);
      }
    } finally {
      if (staged != null) staged.delete();
      if (stagedMeta != null) stagedMeta.delete();
    }
  }

  /** Recheck an incompatible pair before deleting it; proof I/O stays outside the lock. */
  private Preview preparePublication(
      Photo p, String key, PhotoMove.StagedRead proof, BooleanSupplier cancelled)
      throws IOException {
    File webp = new File(prepared, key + ".webp"), meta = new File(prepared, key + ".webp.json");
    File old = new File(legacyPreviews, webp.getName()),
        oldMeta = new File(legacyPreviews, meta.getName());
    requireCurrentProof(p, proof);
    for (; ; ) {
      checkPreparation(cancelled);
      PreparedIdentity incompatible;
      synchronized (PUBLISH_LOCK) {
        checkPreparation(cancelled);
        if (!(webp.isFile() && meta.isFile()) && old.isFile() && oldMeta.isFile())
          publishPreparedPair(old, oldMeta, webp, meta);
        Preview hit = readPreparedPreview(webp, meta, proof);
        if (hit != null) return hit;
        if (!(webp.isFile() && meta.isFile())) return null;
        incompatible = PreparedIdentity.read(webp, meta);
      }
      requireCurrentProof(p, proof);
      checkPreparation(cancelled);
      synchronized (PUBLISH_LOCK) {
        checkPreparation(cancelled);
        if (!incompatible.equals(PreparedIdentity.read(webp, meta))) continue;
        java.nio.file.Files.delete(meta.toPath());
        java.nio.file.Files.delete(webp.toPath());
        return null;
      }
    }
  }

  private void requireCurrentProof(Photo p, PhotoMove.StagedRead proof) throws IOException {
    if (mayHaveStagedProof(p) && !Objects.equals(proof, readProof(p)))
      throw new IOException("プレビューの参照が変わりました。");
  }

  private record FileIdentity(
      long device, long inode, long length, long changed, long changedNanos) {
    static FileIdentity read(File file) throws IOException {
      try {
        var stat = Os.stat(file.getPath());
        return new FileIdentity(
            stat.st_dev, stat.st_ino, stat.st_size, stat.st_ctime, stat.st_ctim.tv_nsec);
      } catch (ErrnoException failure) {
        if (failure.errno == OsConstants.ENOENT) return null;
        throw new IOException(failure);
      }
    }
  }

  private record PreparedIdentity(FileIdentity image, FileIdentity metadata) {
    static PreparedIdentity read(File image, File metadata) throws IOException {
      return new PreparedIdentity(FileIdentity.read(image), FileIdentity.read(metadata));
    }
  }

  /** The metadata is the completion marker. A failed second move leaves an incomplete pair. */
  private static void publishPreparedPair(File image, File metadata, File webp, File meta)
      throws IOException {
    java.nio.file.Files.deleteIfExists(meta.toPath());
    java.nio.file.Files.move(
        image.toPath(),
        webp.toPath(),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    java.nio.file.Files.move(
        metadata.toPath(),
        meta.toPath(),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
  }

  void removePreparedPreview(Photo photo) throws IOException {
    String key =
        PhotoKeyDigest.sha256(
            "raw-preview-v2:" + photo.uri + ":" + photo.size + ":" + photo.modified);
    synchronized (PUBLISH_LOCK) {
      for (File root : new File[] {prepared, legacyPreviews}) {
        new File(root, key + ".webp").delete();
        new File(root, key + ".webp.json").delete();
      }
    }
  }

  /** Only derived prepared files receive invalidation; originals/archive previews never do. */
  private static Preview preparedPreview(File webp, File meta, String model, int width, int height)
      throws IOException {
    final StructStat identity;
    try {
      identity = Os.stat(webp.getPath());
    } catch (ErrnoException error) {
      throw new IOException(error);
    }
    return new Preview(
        webp,
        model,
        width,
        height,
        1,
        () -> {
          synchronized (PUBLISH_LOCK) {
            try {
              StructStat current = Os.stat(webp.getPath());
              // A concurrent publication may already have replaced the failed file.
              if (current.st_dev != identity.st_dev || current.st_ino != identity.st_ino) return;
              webp.delete();
              meta.delete();
              DiagnosticLog.event("cache.compact_invalidated", DiagnosticLog.parent());
            } catch (ErrnoException ignored) {
              /* Already removed; the next request regenerates it. */
            }
          }
        });
  }

  /** Returns a path for a materialized original, without a scoped hold on an embedded preview. */
  public Preview fullPreview(Photo p) throws IOException {
    requireMaterializedOriginal(p);
    if (!p.isJpeg()) return sourcePreview(p);
    return PreviewDecoder.originalJpeg(new File(p.uri.getPath()));
  }

  private static void requireMaterializedOriginal(Photo p) throws IOException {
    if (!"file".equals(p.uri.getScheme())) throw new IOException("オリジナルの取得が必要です");
  }

  @FunctionalInterface
  interface PreviewReader<T> {
    T read(Preview preview) throws IOException;
  }

  /** Reads the materialized original or its embedded RAW preview within the callback. */
  <T> T withFullPreview(Photo p, PreviewReader<T> reader) throws IOException {
    if (p.isJpeg()) return reader.read(fullPreview(p));
    requireMaterializedOriginal(p);
    return withSourcePreview(p, reader);
  }

  <T> T withFullPreviewForViewer(Photo p, BooleanSupplier cancelled, PreviewReader<T> reader)
      throws IOException {
    PreviewGenerationSlots.checkCancellation(cancelled);
    requireMaterializedOriginal(p);
    if (p.isJpeg()) {
      GenerationAdmission.bypass(lane(true), "jpeg_full");
      Preview preview = fullPreview(p);
      PreviewGenerationSlots.checkCancellation(cancelled);
      return reader.read(preview);
    }
    return withSourcePreview(p, cancelled, reader, true);
  }

  /**
   * Protects a repository-owned source until the reader returns or throws. Callers finish all
   * source file I/O inside the callback. The callback holds neither generation nor reader locks.
   */
  <T> T withSourcePreview(Photo p, PreviewReader<T> reader) throws IOException {
    return withSourcePreview(p, () -> false, reader, false);
  }

  private <T> T withSourcePreview(
      Photo p, BooleanSupplier cancelled, PreviewReader<T> reader, boolean viewer)
      throws IOException {
    Preview preview = sourcePreview(p, readProof(p), cancelled, SourceUse.BORROW, viewer);
    try {
      if (viewer) PreviewGenerationSlots.checkCancellation(cancelled);
      return reader.read(preview);
    } finally {
      if (ownsSource(preview)) {
        synchronized (SOURCE_READS) {
          SOURCE_READS.computeIfPresent(
              preview.file, (file, count) -> count == 1 ? null : count - 1);
        }
      }
    }
  }

  private boolean ownsSource(Preview preview) {
    return previews.equals(preview.file.getParentFile()) && preview.file.getName().endsWith(".jpg");
  }

  /** Returns preview metadata and path. Use withSourcePreview when opening the source file. */
  public Preview sourcePreview(Photo p) throws IOException {
    return sourcePreview(p, readProof(p), () -> false, SourceUse.METADATA, false);
  }

  private Preview sourcePreview(
      Photo p,
      PhotoMove.StagedRead staged,
      BooleanSupplier cancelled,
      SourceUse use,
      boolean viewer)
      throws IOException {
    try (DiagnosticLog.Scope span = DiagnosticLog.span("repository.sourcePreview")) {
      try {
        if (p.isVideo() || p.isArchived()) return externalPreview(p);
        return generate(p, previewKey(p), staged, cancelled, viewer, use, span.id);
      } catch (IOException | RuntimeException e) {
        DiagnosticLog.event("repository.fail", span.id, "error", e.getClass().getSimpleName());
        throw e;
      }
    }
  }

  private Preview generateSource(
      Photo p, PhotoMove.StagedRead staged, BooleanSupplier cancelled, File jpg, File meta)
      throws IOException {
    DiagnosticLog.event(
        "cache.source", DiagnosticLog.parent(), "hit", jpg.isFile() && meta.isFile());
    if (jpg.isFile() && meta.isFile()) {
      try {
        JSONObject j = new JSONObject(readText(meta));
        if (!matchesStagedCache(j, staged)) throw new IOException("プレビューの参照が変わりました。");
        jpg.setLastModified(System.currentTimeMillis());
        return new Preview(
            jpg,
            j.getString("model"),
            j.getInt("width"),
            j.getInt("height"),
            j.getInt("orientation"));
      } catch (Exception ignored) {
        // Repair an incomplete or incompatible pair only when no callback still uses it.
      }
    }
    synchronized (SOURCE_READS) {
      if (SOURCE_READS.containsKey(jpg)) throw new IOException("プレビューの参照が変わりました。");
      java.nio.file.Files.deleteIfExists(meta.toPath());
      java.nio.file.Files.deleteIfExists(jpg.toPath());
    }
    if (staged != null) {
      var opened = openProof(staged);
      try (var source = new DescriptorSource(opened.descriptor(), staged.bytes())) {
        try (var bytes = source.rewindStream()) {
          PhotoMove.verifyStagedBytes(bytes, staged.bytes(), staged.sha(), cancelled);
        }
        opened.witness().requireSame(opened.descriptor());
        var beforePublish =
            (PreviewVerification)
                () -> {
                  checkPreparation(cancelled);
                  opened.witness().requireSame(opened.descriptor());
                  try (var mover = stagedReader.get()) {
                    mover.requireStagedReadCurrent(staged);
                  }
                  opened.witness().requireSame(opened.descriptor());
                };
        return p.isJpeg()
            ? jpegPreview(source::rewindStream, beforePublish, staged, jpg, meta, cancelled)
            : rawPreview(source, beforePublish, staged, jpg, meta);
      }
    }
    if (p.isJpeg()) {
      try (DiagnosticLog.Scope ignored = DiagnosticLog.span("jpeg.source")) {
        return jpegPreview(() -> openJpegStream(p), () -> {}, null, jpg, meta, cancelled);
      }
    }
    try (DescriptorSource source =
        new DescriptorSource(context.getContentResolver(), p.uri, p.size)) {
      return rawPreview(source, () -> {}, null, jpg, meta);
    }
  }

  private Preview rawPreview(
      DescriptorSource source,
      PreviewVerification beforePublish,
      PhotoMove.StagedRead staged,
      File jpg,
      File meta)
      throws IOException {
    RawPreview.Result r;
    try (DiagnosticLog.Scope ignored = DiagnosticLog.span("raw.inspect")) {
      r = RawPreview.inspect(source);
    }
    File partial = new File(jpg.getPath() + ".part");
    try {
      try (FileOutputStream f = new FileOutputStream(partial)) {
        try (DiagnosticLog.Scope ignored = DiagnosticLog.span("raw.extract")) {
          source.copyPreview(r, f);
        }
      }
      beforePublish.check();
      if (!partial.renameTo(jpg)) throw new IOException("プレビューを保存できません");
      JSONObject j = new JSONObject();
      j.put("model", r.model);
      j.put("width", r.width);
      j.put("height", r.height);
      j.put("orientation", r.orientation);
      markStagedCache(j, staged);
      try (FileOutputStream f = new FileOutputStream(meta)) {
        f.write(j.toString().getBytes(StandardCharsets.UTF_8));
      }
      trim(jpg);
      return new Preview(jpg, r.model, r.width, r.height, r.orientation);
    } catch (JSONException e) {
      throw new IOException(e);
    } finally {
      partial.delete();
    }
  }

  private static boolean matchesStagedCache(JSONObject metadata, PhotoMove.StagedRead proof) {
    return proof == null
        ? !metadata.has("stagedSha") && !metadata.has("stagedVerifiedSha")
        : proof.sha().equals(metadata.optString("stagedVerifiedSha"));
  }

  private static void markStagedCache(JSONObject metadata, PhotoMove.StagedRead proof)
      throws JSONException {
    if (proof != null) metadata.put("stagedVerifiedSha", proof.sha());
  }

  /** Fail closed if Android cannot provide the unredacted original bytes. */
  static InputStream original(Context c, Photo p) throws IOException {
    return original(c, p, stagedRead(c, p));
  }

  static InputStream original(Context c, Photo p, PhotoMove.StagedRead proof) throws IOException {
    requireReadableLibraryUri(p.uri);
    if (proof != null) {
      try (var mover = new PhotoMove(c)) {
        return new ParcelFileDescriptor.AutoCloseInputStream(
            mover.openStagedRead(proof).descriptor());
      }
    }
    Uri original =
        "media".equals(p.uri.getAuthority()) ? MediaStore.setRequireOriginal(p.uri) : p.uri;
    InputStream in = c.getContentResolver().openInputStream(original);
    if (in == null) throw new IOException("オリジナルを開けません");
    return in;
  }

  InputStream original(Photo p, PhotoMove.StagedRead proof) throws IOException {
    if (proof == null) return original(context, p, null);
    requireReadableLibraryUri(p.uri);
    return new ParcelFileDescriptor.AutoCloseInputStream(openProof(proof).descriptor());
  }

  PhotoMove.StagedRead readProof(Photo photo) throws IOException {
    requireReadableLibraryUri(photo.uri);
    if (!mayHaveStagedProof(photo)) return null;
    try (var mover = stagedReader.get()) {
      return mover.stagedRead(photo);
    }
  }

  private static boolean mayHaveStagedProof(Photo photo) {
    return !photo.isArchived()
        && (cameraSyncDocumentPath(photo.uri) != null
            || ("media".equals(photo.uri.getAuthority())
                && photo.folder.startsWith("Pictures/CameraSync/")));
  }

  static PhotoMove.StagedRead stagedRead(Context context, Photo photo) throws IOException {
    requireReadableLibraryUri(photo.uri);
    if (!mayHaveStagedProof(photo)) return null;
    try (PhotoMove mover = new PhotoMove(context)) {
      return mover.stagedRead(photo);
    }
  }

  List<PhotoExif.Field> shootingInfo(Photo photo) throws IOException {
    var proof = readProof(photo);
    if (proof == null) {
      // The viewer needs only ordinary image access, including GPS-redacted MediaStore reads.
      try (var stream = context.getContentResolver().openInputStream(photo.uri)) {
        if (stream == null) throw new IOException("Photo stream unavailable");
        return PhotoExif.read(stream);
      }
    }
    var opened = openProof(proof);
    try (var source = new DescriptorSource(opened.descriptor(), proof.bytes())) {
      try (var bytes = source.rewindStream()) {
        PhotoMove.verifyStagedBytes(
            bytes, proof.bytes(), proof.sha(), Thread.currentThread()::isInterrupted);
      }
      opened.witness().requireSame(opened.descriptor());
      List<PhotoExif.Field> result;
      try (var stream = source.rewindStream()) {
        result = PhotoExif.read(stream);
      }
      opened.witness().requireSame(opened.descriptor());
      try (var mover = stagedReader.get()) {
        mover.requireStagedReadCurrent(proof);
      }
      opened.witness().requireSame(opened.descriptor());
      return result;
    }
  }

  void verifyStagedThumbnailDocument(PhotoMove.StagedRead proof) throws IOException {
    var opened = openProof(proof);
    try (var descriptor = opened.descriptor()) {
      opened.witness().requireSame(descriptor);
    }
  }

  private PhotoMove.OpenedStagedRead openProof(PhotoMove.StagedRead proof) throws IOException {
    try (var mover = stagedReader.get()) {
      return mover.openStagedRead(proof);
    }
  }

  static Uri currentMediaUri(Context context, Photo photo) throws IOException {
    var staged = stagedRead(context, photo);
    return staged == null ? photo.uri : staged.uri();
  }

  private static final int JPEG_HEADER_REWIND_BYTES = 64 * 1024;

  private InputStream openJpegStream(Photo p) throws IOException {
    InputStream in = context.getContentResolver().openInputStream(p.uri);
    if (in == null) throw new IOException("JPEGを開けません");
    return in;
  }

  @FunctionalInterface
  private interface JpegStream {
    InputStream open() throws IOException;
  }

  @FunctionalInterface
  private interface PreviewVerification {
    void check() throws IOException;
  }

  // Keep normal JPEGs on one provider stream. Large APP segments can exceed the mark limit.
  private static BufferedInputStream rewindJpeg(BufferedInputStream in, JpegStream stream)
      throws IOException {
    try {
      in.reset();
      return in;
    } catch (IOException prefixTooLarge) {
      in.close();
      return new BufferedInputStream(stream.open());
    }
  }

  private static BitmapFactory.Options jpegOptions(BufferedInputStream in) throws IOException {
    BitmapFactory.Options options = new BitmapFactory.Options();
    options.inJustDecodeBounds = true;
    in.mark(JPEG_HEADER_REWIND_BYTES);
    BitmapFactory.decodeStream(in, null, options);
    if (options.outWidth <= 0
        || options.outHeight <= 0
        || (long) options.outWidth * options.outHeight > 120_000_000L)
      throw new IOException("JPEGの画素数を読み取れません");
    options.inJustDecodeBounds = false;
    options.inSampleSize = 1;
    while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > 2560)
      options.inSampleSize *= 2;
    return options;
  }

  private static void encodeJpeg(
      BufferedInputStream in, JpegStream stream, BitmapFactory.Options options, File part)
      throws IOException {
    try (InputStream pixels = rewindJpeg(in, stream)) {
      Bitmap bitmap = BitmapFactory.decodeStream(pixels, null, options);
      if (bitmap == null) throw new IOException("JPEGを読み取れません");
      try (FileOutputStream out = new FileOutputStream(part)) {
        options.outWidth = bitmap.getWidth();
        options.outHeight = bitmap.getHeight();
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out))
          throw new IOException("プレビューを作れません");
      } finally {
        bitmap.recycle();
      }
    }
  }

  private Preview jpegPreview(
      JpegStream stream,
      PreviewVerification beforePublish,
      PhotoMove.StagedRead staged,
      File jpg,
      File meta,
      BooleanSupplier cancelled)
      throws IOException {
    String model;
    int orientation;
    File part = new File(jpg.getPath() + ".part");
    int width, height;
    try {
      try (BufferedInputStream header = new BufferedInputStream(stream.open())) {
        header.mark(JPEG_HEADER_REWIND_BYTES);
        // Keep the EXIF parser's own marks separate from the rewind point.
        ExifInterface exif = new ExifInterface(new BufferedInputStream(header));
        model = exif.getAttribute(ExifInterface.TAG_MODEL);
        if (model == null) model = "JPEG";
        orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1);
        if (orientation < 1 || orientation > 8) orientation = 1;
        try (BufferedInputStream in = rewindJpeg(header, stream)) {
          BitmapFactory.Options options = jpegOptions(in);
          long sampledPixels =
              (long) (options.outWidth / options.inSampleSize)
                  * (options.outHeight / options.inSampleSize);
          if (background && sampledPixels > 4_000_000L) {
            synchronized (BACKGROUND_LARGE_JPEG) {
              checkPreparation(cancelled);
              encodeJpeg(in, stream, options, part);
            }
          } else {
            encodeJpeg(in, stream, options, part);
          }
          width = options.outWidth;
          height = options.outHeight;
        }
      }
      beforePublish.check();
      if (!part.renameTo(jpg)) throw new IOException("プレビューを保存できません");
      JSONObject j =
          new JSONObject()
              .put("model", model)
              .put("width", width)
              .put("height", height)
              .put("orientation", orientation);
      markStagedCache(j, staged);
      try (FileOutputStream out = new FileOutputStream(meta)) {
        out.write(j.toString().getBytes(StandardCharsets.UTF_8));
      }
    } catch (JSONException e) {
      throw new IOException(e);
    } finally {
      part.delete();
    }
    trim(jpg);
    return new Preview(jpg, model, width, height, orientation);
  }

  private static String readText(File f) throws IOException {
    try (FileInputStream in = new FileInputStream(f)) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] b = new byte[4096];
      int n;
      while ((n = in.read(b)) != -1) {
        if (out.size() + n > 8192) throw new IOException("不正なキャッシュ");
        out.write(b, 0, n);
      }
      return out.toString("UTF-8");
    }
  }

  private void trim(File keep) {
    try (DiagnosticLog.Scope ignored = DiagnosticLog.span("cache.trim")) {
      trimFiles(keep);
    }
  }

  private void trimFiles(File keep) {
    File[] files = previews.listFiles((dir, name) -> name.endsWith(".jpg"));
    if (files == null) return;
    long total = 0;
    for (File f : files) total += f.length();
    if (total <= 256L * 1024 * 1024) return;
    Arrays.sort(files, Comparator.comparingLong(File::lastModified));
    for (File f : files)
      if (total > 256L * 1024 * 1024 && !f.equals(keep)) {
        long n = f.length();
        if (deleteUnusedSource(f, new File(previews, f.getName().replace(".jpg", ".json"))))
          total -= n;
      }
  }

  private static boolean deleteUnusedSource(File jpg, File meta) {
    synchronized (SOURCE_READS) {
      if (SOURCE_GENERATIONS.contains(jpg) || SOURCE_READS.containsKey(jpg)) return false;
      return deleteSourcePair(jpg, meta);
    }
  }

  private static boolean deleteSourcePair(File jpg, File meta) {
    boolean deleted = jpg.delete();
    if (deleted || !jpg.exists()) meta.delete();
    return deleted;
  }

  public static Bitmap bitmap(Preview p, int maxEdge) throws IOException {
    return PreviewDecoder.bitmap(p, maxEdge);
  }

  static Bitmap bitmapBounded(Preview p, int maxEdge) throws IOException {
    return PreviewDecoder.bitmapBounded(p, maxEdge);
  }

  static Bitmap orientBitmap(Bitmap bitmap, int orientation) {
    return PreviewDecoder.orientBitmap(bitmap, orientation);
  }
}
