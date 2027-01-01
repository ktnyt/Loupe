package jp.nano.rawgallery;

import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.StatFs;
import android.provider.MediaStore;
import androidx.exifinterface.media.ExifInterface;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Disposable images derived from verified import bytes, independently of the original's location.
 */
public final class ImportedPhotoPreviews {
  static final int TILE_EDGE = 512;
  private static final int MAX_CONTENTS = 2048;
  // One on-disk alias per slot. Exact row proof makes slot collisions ordinary cache misses.
  private static final int ALIAS_SLOTS = 8192;
  private static final int MAX_RECENT = MAX_CONTENTS;
  private static final long FREE_SPACE_RESERVE = 1L << 30;
  private static final long MAX_ASSET_BYTES = 128L * 1024 * 1024;
  private static final long MAX_IMAGE_BYTES = 2L * 1024 * 1024;
  private static final int MAX_METADATA_BYTES = 4096;
  private static final Object ALIAS_LOCK = new Object();
  private static final Object ASSET_LOCK = new Object();
  // Recent row aliases and available tiles share a monitor so hints never require disk I/O.
  private static final LinkedHashMap<String, String> RECENT = new LinkedHashMap<>(16, .75f, true);
  private static final Set<File> READY = new LinkedHashSet<>();
  private static AssetBudget budget;
  private static final String[] ROW_FIELDS = {
    MediaStore.MediaColumns._ID,
    MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
    MediaStore.MediaColumns.DISPLAY_NAME,
    MediaStore.MediaColumns.RELATIVE_PATH,
    MediaStore.MediaColumns.SIZE,
    MediaStore.MediaColumns.DATE_MODIFIED,
    MediaStore.MediaColumns.GENERATION_ADDED,
    MediaStore.MediaColumns.GENERATION_MODIFIED,
    MediaStore.MediaColumns.IS_PENDING,
    MediaStore.MediaColumns.IS_TRASHED
  };

  record Alias(
      Uri canonical,
      String epoch,
      long added,
      long modified,
      long bytes,
      String sha,
      boolean staged) {
    Alias {
      if (rowKey(canonical) == null
          || epoch == null
          || epoch.isEmpty()
          || added < 0
          || modified < added
          || ImportedPhotoPreviews.contentKey(bytes, sha) == null)
        throw new IllegalArgumentException("Invalid import proof");
    }

    String contentKey() {
      return ImportedPhotoPreviews.contentKey(bytes, sha);
    }

    boolean matches(MediaRevision revision) {
      return revision == null
          || (canonical.equals(revision.canonical())
              && epoch.equals(revision.epoch())
              && added == revision.added()
              && modified == revision.modified());
    }
  }

  private final Context context;
  private final File root;
  private final File assets;
  private final File aliases;

  ImportedPhotoPreviews(Context context) {
    this.context = context.getApplicationContext();
    root = new File(this.context.getCacheDir(), "imported-previews-v1");
    assets = new File(root, "assets");
    aliases = new File(root, "aliases");
  }

  /** The caller has verified both saved bytes and publication revision and owns the descriptor. */
  public static void prepare(
      Context context,
      ParcelFileDescriptor verifiedCopy,
      Uri published,
      String name,
      long bytes,
      String sha,
      String epoch,
      long added,
      long modified,
      boolean staged,
      BooleanSupplier cancelled)
      throws IOException {
    prepareAssets(
        context,
        verifiedCopy,
        name,
        bytes,
        sha,
        () -> bindPrepared(context, published, bytes, sha, epoch, added, modified, staged),
        cancelled);
    if (!cancelled.getAsBoolean())
      ImportPreparation.enqueue(context, published, bytes, sha, epoch, added, modified, staged);
  }

  /** Build content-keyed assets from the verified local copy, without assigning a row alias. */
  public static void prepareAssets(
      Context context,
      ParcelFileDescriptor verifiedCopy,
      String name,
      long bytes,
      String sha,
      Runnable tileReady,
      BooleanSupplier cancelled)
      throws IOException {
    ImportedPhotoPreviews cache = new ImportedPhotoPreviews(context);
    String key = contentKey(bytes, sha);
    if (key == null) throw new IOException("Invalid import preview source identity");
    try (var span = DiagnosticLog.span("import.preview_prepare");
        var source = new PhotoRepository.DescriptorSource(verifiedCopy.dup(), bytes)) {
      if (source.length() != bytes) throw new IOException("Import preview source length changed");
      PreviewGenerationSlots.checkCancellation(cancelled);
      cache.prepare(source, name, key, tileReady, cancelled);
    }
  }

  /** The transfer has already verified the saved bytes and pinned the replacement revision. */
  static void relocate(
      Context context,
      Uri target,
      long bytes,
      String sha,
      String epoch,
      long added,
      long modified) {
    bindPrepared(context, target, bytes, sha, epoch, added, modified, true);
    ImportPreparation.enqueue(context, target, bytes, sha, epoch, added, modified, true);
  }

  /** Register an alias only after saved bytes and publication revision have been verified. */
  public static void bindPrepared(
      Context context,
      Uri target,
      long bytes,
      String sha,
      String epoch,
      long added,
      long modified,
      boolean staged) {
    try {
      ImportedPhotoPreviews cache = new ImportedPhotoPreviews(context);
      Alias alias = new Alias(target, epoch, added, modified, bytes, sha, staged);
      cache.bind(alias);
    } catch (IOException | RuntimeException unavailable) {
      // An absent cache cannot block publishing or recovering the original.
    }
  }

  private void prepare(
      PhotoRepository.DescriptorSource source,
      String name,
      String key,
      Runnable tileReady,
      BooleanSupplier cancelled)
      throws IOException {
    File content = new File(assets, key);
    File tile = new File(content, "tile.jpg");
    File viewer = new File(content, "viewer.jpg");
    File info = new File(content, "viewer.json");
    File capture = new File(content, "capture.json");
    if (imageExists(tile) && imageExists(viewer) && info.isFile() && capture.isFile()) {
      tileReady.run();
      return;
    }

    // Only the preparation worker creates/encodes assets. Relocation only writes the row alias.
    synchronized (ASSET_LOCK) {
      ensureDirectory(assets);
      PreviewGenerationSlots.checkCancellation(cancelled);
      if (budget == null || !assets.equals(budget.directory)) budget = new AssetBudget(assets);
      if (new StatFs(assets.getPath()).getAvailableBytes() < FREE_SPACE_RESERVE) return;
      boolean needsTile = !imageExists(tile);
      if (!budget.reserve(content, (needsTile ? MAX_IMAGE_BYTES : 0) + MAX_METADATA_BYTES, true))
        return;
      ensureDirectory(content);
      try {
        ImageSource image = loadSource(source, name, cancelled);
        // Keep capture metadata even if the optional viewer is skipped or later evicted.
        try {
          writeMetadata(capture, image.capture(key));
        } catch (IOException unavailable) {
          // An oversized EXIF model or full cache must not block tile preparation.
        }
        if (needsTile) {
          Bitmap bitmap = image.decode(TILE_EDGE);
          try {
            PreviewGenerationSlots.checkCancellation(cancelled);
            writeBitmap(tile, bitmap);
          } finally {
            bitmap.recycle();
          }
        }
        budget.record(content);
        tileReady.run();
        PreviewGenerationSlots.checkCancellation(cancelled);
        if (!budget.reserve(content, MAX_IMAGE_BYTES + MAX_METADATA_BYTES, false)) return;
        Bitmap bitmap = image.decode(CompactPreview.EDGE);
        try {
          PreviewGenerationSlots.checkCancellation(cancelled);
          writeBitmap(viewer, bitmap);
          writeMetadata(
              info,
              object(
                  "model", image.model(),
                  "width", bitmap.getWidth(),
                  "height", bitmap.getHeight()));
          content.setLastModified(System.currentTimeMillis());
        } finally {
          bitmap.recycle();
        }
      } finally {
        // A cancelled or failed viewer may still leave a usable tile or a partial pair.
        try {
          budget.record(content);
        } catch (IOException unavailable) {
          budget = null;
          throw unavailable;
        }
      }
    }
  }

  boolean recent(PhotoRepository.Photo photo) {
    String key = candidateKey(photo);
    if (key == null) return false;
    synchronized (RECENT) {
      String content = RECENT.get(recentKey(key));
      return content != null && READY.contains(asset(content, "tile.jpg"));
    }
  }

  Alias candidate(PhotoRepository.Photo photo) {
    String key = candidateKey(photo);
    if (key == null) return null;
    File file = aliasFile(key);
    try {
      JSONObject value = readMetadata(file);
      Alias alias =
          new Alias(
              Uri.parse(value.getString("canonical")),
              value.getString("epoch"),
              value.getLong("added"),
              value.getLong("modified"),
              value.getLong("bytes"),
              value.getString("sha"),
              value.getBoolean("staged"));
      return key.equals(rowKey(alias.canonical()))
              && photo.size == alias.bytes()
              && alias.matches(photo.mediaRevision)
          ? alias
          : null;
    } catch (IOException | JSONException | RuntimeException unavailable) {
      return null;
    }
  }

  /** Check the live MediaStore revision for a direct hit. No original bytes are read. */
  boolean current(PhotoRepository.Photo photo, Alias alias, android.os.CancellationSignal signal)
      throws IOException {
    String key = candidateKey(photo);
    if (key == null || !key.equals(rowKey(alias.canonical()))) return false;
    String documentPath = PhotoRepository.cameraSyncDocumentPath(photo.uri);
    boolean document = documentPath != null;
    if (document
        && (photo.mediaRevision == null
            || !PhotoRepository.currentDocumentMatches(context, photo)
            || !PhotoRepository.matchesStagedDocument(context, alias.canonical(), photo)))
      return false;
    String volume = PhotoStorage.volumeOf(alias.canonical());
    try (Cursor row =
        context.getContentResolver().query(alias.canonical(), ROW_FIELDS, new Bundle(), signal)) {
      return MediaStoreRow.moveToOnlyRow(row)
          && matchesRow(photo, alias, row, documentPath, volume);
    } catch (android.os.OperationCanceledException cancelled) {
      throw cancelled;
    } catch (IOException | RuntimeException unavailable) {
      return false;
    }
  }

  private boolean matchesRow(
      PhotoRepository.Photo photo, Alias alias, Cursor row, String documentPath, String volume)
      throws IOException {
    boolean document = documentPath != null;
    if (row.isNull(6) || row.isNull(7) || row.isNull(8) || row.isNull(9)) return false;
    return row.getLong(0) == ContentUris.parseId(alias.canonical())
        && context.getPackageName().equals(row.getString(1))
        && photo.name.equals(row.getString(2))
        && (document
            ? documentPath.equals(row.getString(3) + row.getString(2))
            : photo.folder.equals(row.getString(3)) && photo.modified == row.getLong(5))
        && alias.bytes() == row.getLong(4)
        && alias.added() == row.getLong(6)
        && alias.modified() == row.getLong(7)
        && row.getInt(8) == 0
        && row.getInt(9) == 0
        && alias.epoch().equals(MediaStore.getVersion(context, volume));
  }

  String verifiedContentKey(PhotoRepository.Photo photo) {
    Alias alias = candidate(photo);
    if (alias == null) return null;
    try {
      var revision = photo.shareSourceRevision;
      if (revision != null
          && (!alias.epoch().equals(revision.epoch())
              || alias.added() != revision.added()
              || alias.modified() != revision.modified())) return null;
      PhotoRepository.requireReadableLibraryUri(photo.uri);
      if (!current(photo, alias, null)) return null;
      if (alias.staged()) {
        var proof = PhotoRepository.stagedRead(context, photo);
        // A fresh destination has no retained read proof. Its current row was checked above.
        if (proof != null && !alias.contentKey().equals(contentKey(proof.bytes(), proof.sha())))
          return null;
      }
      return alias.contentKey();
    } catch (IOException | RuntimeException unavailable) {
      return null;
    }
  }

  ArchiveStore.RawMetadata captureMetadata(PhotoRepository.Photo photo) {
    String key = verifiedContentKey(photo);
    if (key == null) return null;
    try {
      JSONObject value = readMetadata(asset(key, "capture.json"));
      if (!key.equals(value.get("key"))
          || !Boolean.valueOf(photo.isJpeg()).equals(value.get("jpeg"))
          || !(value.get("model") instanceof String model)
          || !(value.get("taken") instanceof Number taken)) return null;
      RawPreview.BurstFrame frame =
          value.has("mode") && value.has("number")
              ? new RawPreview.BurstFrame(value.getInt("mode"), value.getInt("number"))
              : null;
      return new ArchiveStore.RawMetadata(model, taken.longValue(), frame);
    } catch (IOException | JSONException | RuntimeException unavailable) {
      return null;
    }
  }

  PhotoRepository.Photo snapshot(Alias alias) throws IOException {
    Uri uri = alias.canonical();
    try (Cursor row = context.getContentResolver().query(uri, ROW_FIELDS, new Bundle(), null)) {
      if (!MediaStoreRow.moveToOnlyRow(row) || row.isNull(5)) return null;
      String name = row.getString(2), folder = row.getString(3);
      if (!RawFormats.accepts(name) || folder == null || !folder.startsWith("Pictures/CameraSync/"))
        return null;
      boolean shared =
          PhotoStorage.PRIMARY.equals(PhotoStorage.volumeOf(uri))
              && !jp.nano.rawgallery.camera.MediaTypes.INSTANCE.isOri(name);
      var photo =
          new PhotoRepository.Photo(
              EarlyPublication.galleryUri(uri),
              name,
              folder,
              alias.bytes(),
              row.getLong(5),
              0,
              0,
              0,
              null,
              shared
                  ? null
                  : new MediaRevision(uri, alias.epoch(), alias.added(), alias.modified()),
              shared
                  ? new ShareSourceRevision(alias.epoch(), alias.added(), alias.modified())
                  : null);
      return matchesRow(photo, alias, row, null, PhotoStorage.volumeOf(uri)) ? photo : null;
    }
  }

  boolean hasAssets(String key) {
    return imageExists(asset(key, "tile.jpg"));
  }

  Bitmap tile(String key, int edge) throws IOException {
    File image = asset(key, "tile.jpg");
    if (!imageExists(image)) return null;
    Bitmap bitmap =
        PhotoRepository.bitmapBounded(
            new PhotoRepository.Preview(image, "", 0, 0, 1, () -> discardTile(image)), TILE_EDGE);
    return scaled(bitmap, edge);
  }

  PhotoRepository.Preview viewer(String key) {
    File image = asset(key, "viewer.jpg");
    File info = asset(key, "viewer.json");
    if (!imageExists(image)) return null;
    try {
      JSONObject value = readMetadata(info);
      int width = value.getInt("width");
      int height = value.getInt("height");
      if (width <= 0 || height <= 0 || Math.max(width, height) > CompactPreview.EDGE) return null;
      return new PhotoRepository.Preview(
          image, value.getString("model"), width, height, 1, image::delete);
    } catch (IOException | JSONException | RuntimeException unavailable) {
      return null;
    }
  }

  static String contentKey(long bytes, String sha) {
    return bytes > 0 && sha != null && sha.matches("[0-9a-f]{64}") ? bytes + "-" + sha : null;
  }

  private static String candidateKey(PhotoRepository.Photo photo) {
    if (photo.isVideo()
        || (!photo.folder.startsWith("Pictures/CameraSync/")
            && PhotoRepository.cameraSyncDocumentPath(photo.uri) == null)) return null;
    Uri uri = photo.mediaRevision == null ? photo.uri : photo.mediaRevision.canonical();
    return rowKey(uri);
  }

  private static String rowKey(Uri uri) {
    if (uri == null || !"media".equals(uri.getAuthority())) return null;
    try {
      String volume = PhotoStorage.volumeOf(uri);
      long id = ContentUris.parseId(uri);
      return id >= 0 && volume.matches("[a-z0-9_-]+") ? volume + "-" + id : null;
    } catch (RuntimeException invalidUri) {
      return null;
    }
  }

  private String recentKey(String key) {
    return root.getPath() + "/" + key;
  }

  private File asset(String key, String name) {
    return new File(new File(assets, key), name);
  }

  private void bind(Alias alias) throws IOException {
    String key = rowKey(alias.canonical());
    synchronized (ALIAS_LOCK) {
      ensureDirectory(aliases);
      File file = aliasFile(key);
      // Preparation can finish after relocation. A late producer cannot overwrite a newer
      // revision of the same row in the same epoch.
      JSONObject existing = null;
      try {
        existing = readMetadata(file);
      } catch (IOException | JSONException unavailable) {
        // A missing/corrupt alias is disposable.
      }
      if (existing != null
          && key.equals(rowKey(Uri.parse(existing.optString("canonical"))))
          && alias.epoch().equals(existing.optString("epoch"))
          && (existing.optLong("added") > alias.added()
              || existing.optLong("modified") > alias.modified())) return;
      writeMetadata(
          file,
          object(
              "canonical", alias.canonical().toString(),
              "epoch", alias.epoch(),
              "added", alias.added(),
              "modified", alias.modified(),
              "bytes", alias.bytes(),
              "sha", alias.sha(),
              "staged", alias.staged()));
      File tile = asset(alias.contentKey(), "tile.jpg");
      boolean ready = imageExists(tile);
      synchronized (RECENT) {
        RECENT.put(recentKey(key), alias.contentKey());
        while (RECENT.size() > MAX_RECENT) RECENT.remove(RECENT.keySet().iterator().next());
        if (ready) READY.add(tile);
        while (READY.size() > MAX_CONTENTS) READY.remove(READY.iterator().next());
      }
    }
  }

  private static void discardTile(File tile) {
    tile.delete();
    synchronized (RECENT) {
      READY.remove(tile);
    }
  }

  private File aliasFile(String key) {
    int hash = key.hashCode();
    return new File(aliases, Integer.toString((hash ^ (hash >>> 16)) & (ALIAS_SLOTS - 1)));
  }

  private static void ensureDirectory(File directory) throws IOException {
    if (!directory.isDirectory() && !directory.mkdirs())
      throw new IOException("Cannot create imported preview cache directory");
  }

  /** The single asset writer holds ASSET_LOCK. External cache deletions only overstate usage. */
  static final class AssetBudget {
    private final File directory;
    private final LinkedHashMap<File, Long> sizes = new LinkedHashMap<>();
    private final Set<File> viewers = new LinkedHashSet<>();
    private long bytes;

    AssetBudget(File directory) throws IOException {
      this.directory = directory;
      File[] contents = directory.listFiles();
      if (contents == null) throw new IOException("Cannot inspect imported preview cache");
      // Read each timestamp once, even if the directory contains a large unordered burst.
      record Entry(File file, long modified) {}
      var ordered =
          Arrays.stream(contents)
              .map(file -> new Entry(file, file.lastModified()))
              .sorted(Comparator.comparingLong(Entry::modified))
              .toArray(Entry[]::new);
      for (Entry entry : ordered) record(entry.file());
    }

    void record(File content) throws IOException {
      long size = 0;
      boolean hasViewer = false;
      File[] files = content.listFiles();
      if (files == null && content.exists())
        throw new IOException("Cannot inspect imported preview");
      if (files != null) {
        for (File file : files) {
          if (file.getName().endsWith(".part") && file.delete()) continue;
          size += file.length();
          if (file.getName().equals("viewer.jpg") || file.getName().equals("viewer.json"))
            hasViewer = true;
        }
      }
      Long previous = sizes.remove(content);
      if (previous != null) bytes -= previous;
      viewers.remove(content);
      if (content.exists()) {
        sizes.put(content, size);
        bytes += size;
        if (hasViewer) viewers.add(content);
      }
    }

    boolean reserve(File keep, long upcoming, boolean allowTileEviction) throws IOException {
      int limit = MAX_CONTENTS - (sizes.containsKey(keep) ? 0 : 1);
      while (sizes.size() > limit) {
        if (!allowTileEviction || !removeOldest(keep)) return false;
      }
      long available = MAX_ASSET_BYTES - upcoming;
      var candidates = viewers.iterator();
      while (bytes > available && candidates.hasNext()) {
        File content = candidates.next();
        if (keep.equals(content)) continue;
        candidates.remove();
        long removed = 0;
        for (String name : new String[] {"viewer.jpg", "viewer.json"}) {
          File file = new File(content, name);
          long length = file.length();
          if (file.delete()) removed += length;
        }
        bytes -= removed;
        sizes.put(content, sizes.get(content) - removed);
      }
      while (bytes > available) {
        if (!allowTileEviction || !removeOldest(keep)) return false;
      }
      return true;
    }

    private boolean removeOldest(File keep) throws IOException {
      for (File content : sizes.keySet()) {
        if (keep.equals(content)) continue;
        for (File file : entries(content)) file.delete();
        if (!content.delete() && content.exists()) throw new IOException("Cannot evict preview");
        bytes -= sizes.remove(content);
        viewers.remove(content);
        synchronized (RECENT) {
          READY.remove(new File(content, "tile.jpg"));
        }
        return true;
      }
      return false;
    }
  }

  private static File[] entries(File directory) {
    File[] files = directory.listFiles();
    return files == null ? new File[0] : files;
  }

  private static boolean imageExists(File image) {
    long length = image.length();
    return length > 0 && length <= MAX_IMAGE_BYTES;
  }

  private static JSONObject readMetadata(File file) throws IOException, JSONException {
    long length = file.length();
    if (length <= 0 || length > MAX_METADATA_BYTES)
      throw new IOException("Missing import preview metadata");
    return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
  }

  private static JSONObject object(Object... pairs) throws IOException {
    JSONObject value = new JSONObject();
    try {
      for (int i = 0; i < pairs.length; i += 2) value.put((String) pairs[i], pairs[i + 1]);
      return value;
    } catch (JSONException failure) {
      throw new IOException(failure);
    }
  }

  private static void writeMetadata(File destination, JSONObject info) throws IOException {
    File part = new File(destination.getParentFile(), destination.getName() + ".part");
    try {
      Files.write(part.toPath(), info.toString().getBytes(StandardCharsets.UTF_8));
      if (part.length() > MAX_METADATA_BYTES)
        throw new IOException("Import preview metadata too large");
      publish(part, destination);
    } finally {
      part.delete();
    }
  }

  private static void writeBitmap(File destination, Bitmap bitmap) throws IOException {
    File part = File.createTempFile("import-", ".part", destination.getParentFile());
    try {
      try (FileOutputStream out = new FileOutputStream(part)) {
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out))
          throw new IOException("Cannot encode imported preview");
      }
      if (!imageExists(part)) throw new IOException("Import preview image too large");
      publish(part, destination);
    } finally {
      part.delete();
    }
  }

  private static void publish(File part, File destination) throws IOException {
    Files.move(
        part.toPath(),
        destination.toPath(),
        StandardCopyOption.REPLACE_EXISTING,
        StandardCopyOption.ATOMIC_MOVE);
  }

  @FunctionalInterface
  private interface Decoder {
    Bitmap decode(BitmapFactory.Options options) throws IOException;
  }

  private record ImageSource(
      String model,
      long taken,
      boolean jpeg,
      RawPreview.BurstFrame frame,
      int orientation,
      Decoder decoder) {
    JSONObject capture(String key) throws IOException {
      return object(
          "key", key,
          "jpeg", jpeg,
          "model", model,
          "taken", taken,
          "mode", frame == null ? null : frame.mode(),
          "number", frame == null ? null : frame.number());
    }

    Bitmap decode(int edge) throws IOException {
      BitmapFactory.Options options = new BitmapFactory.Options();
      options.inJustDecodeBounds = true;
      decoder.decode(options);
      if (options.outWidth <= 0
          || options.outHeight <= 0
          || (long) options.outWidth * options.outHeight > 120_000_000L)
        throw new IOException("Invalid import preview dimensions");
      int longest = Math.max(options.outWidth, options.outHeight);
      options.inSampleSize = 1;
      while (longest / options.inSampleSize > edge * 2) options.inSampleSize *= 2;
      options.inJustDecodeBounds = false;
      Bitmap bitmap = decoder.decode(options);
      if (bitmap == null) throw new IOException("Cannot decode imported preview");
      return scaled(PhotoRepository.orientBitmap(bitmap, orientation), edge);
    }
  }

  private static RawPreview.BurstFrame localFrame(
      PhotoRepository.DescriptorSource source, boolean jpeg) {
    try {
      if (!jpeg) return RawPreview.readBurstFrame(source);
      try (InputStream input = source.rewindStream()) {
        return ArchiveStore.readJpegBurstFrame(input);
      }
    } catch (IOException | RuntimeException unavailable) {
      // Leave failed probes retryable in the index.
      return null;
    }
  }

  private static ImageSource loadSource(
      PhotoRepository.DescriptorSource source, String name, BooleanSupplier cancelled)
      throws IOException {
    String lower = name.toLowerCase(Locale.ROOT);
    if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
      ExifInterface exif;
      try (InputStream input = source.rewindStream()) {
        exif = new ExifInterface(input);
      }
      return new ImageSource(
          Objects.requireNonNullElse(exif.getAttribute(ExifInterface.TAG_MODEL), "JPEG"),
          RawPreview.captureTime(
              exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
              exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)),
          true,
          localFrame(source, true),
          exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1),
          options -> {
            try (InputStream input = source.rewindStream()) {
              return BitmapFactory.decodeStream(input, null, options);
            }
          });
    }
    RawPreview.Source cancellable =
        new RawPreview.Source() {
          @Override
          public long length() {
            return source.length();
          }

          @Override
          public void read(long offset, byte[] buffer) throws IOException {
            PreviewGenerationSlots.checkCancellation(cancelled);
            source.read(offset, buffer);
          }
        };
    RawPreview.Result result = RawPreview.inspect(cancellable);
    byte[] jpeg = result.jpeg(cancellable);
    return new ImageSource(
        result.model,
        result.taken,
        false,
        lower.endsWith(".orf") ? localFrame(source, false) : null,
        result.orientation,
        options -> BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options));
  }

  /** Transfers ownership of the input even when a second bitmap is needed. */
  private static Bitmap scaled(Bitmap bitmap, int edge) {
    int longest = Math.max(bitmap.getWidth(), bitmap.getHeight());
    if (longest <= edge) return bitmap;
    try {
      double ratio = (double) edge / longest;
      Bitmap scaled =
          Bitmap.createScaledBitmap(
              bitmap,
              Math.max(1, (int) Math.round(bitmap.getWidth() * ratio)),
              Math.max(1, (int) Math.round(bitmap.getHeight() * ratio)),
              true);
      if (scaled != bitmap) bitmap.recycle();
      return scaled;
    } catch (RuntimeException failure) {
      bitmap.recycle();
      throw failure;
    }
  }
}
