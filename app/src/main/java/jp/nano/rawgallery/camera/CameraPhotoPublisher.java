package jp.nano.rawgallery.camera;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.EarlyPublication;
import jp.nano.rawgallery.MediaStoreRow;
import jp.nano.rawgallery.PhotoStorage;
import jp.nano.rawgallery.SdImportLatency;

/** MediaStore + SQLite publication saga; owned pending rows are recoverable at every boundary. */
public final class CameraPhotoPublisher {
  public enum Boundary {
    ALLOCATED,
    URI_INSERTED,
    URI_RECORDED,
    FILE_VERIFIED,
    PUBLISHED,
    RECEIPT_SAVED
  }

  public interface Faults {
    void after(Boundary boundary);
  }

  private final Context context;
  private final ContentResolver resolver;
  private final CameraImportLedger ledger;
  private final Faults faults;

  @FunctionalInterface
  interface MetadataQuery {
    Cursor query(Uri uri, String[] columns, Bundle args);
  }

  private final MetadataQuery metadataQuery;
  private final String volume;
  private final CameraImportLedger.StagingTarget stagingTarget;
  private java.util.function.LongConsumer readCounter = n -> {};

  public void setReadCounter(java.util.function.LongConsumer counter) {
    this.readCounter = counter;
  }

  public CameraPhotoPublisher(Context context, CameraImportLedger ledger) {
    this(context, ledger, b -> {});
  }

  public CameraPhotoPublisher(Context context, CameraImportLedger ledger, Faults faults) {
    this(context, ledger, PhotoStorage.selected(context), faults);
  }

  CameraPhotoPublisher(Context context, CameraImportLedger ledger, String volume, Faults faults) {
    this(
        context,
        ledger,
        volume,
        faults,
        metadata(context.getApplicationContext().getContentResolver()));
  }

  private static MetadataQuery metadata(ContentResolver resolver) {
    return (uri, columns, args) -> resolver.query(uri, columns, args, null);
  }

  CameraPhotoPublisher(
      Context context,
      CameraImportLedger ledger,
      String volume,
      Faults faults,
      MetadataQuery metadataQuery) {
    this(context, ledger, volume, faults, metadataQuery, null);
  }

  CameraPhotoPublisher(
      Context context,
      CameraImportLedger ledger,
      CameraImportLedger.StagingTarget staged,
      Faults faults) {
    this(
        context,
        ledger,
        PhotoStorage.PRIMARY,
        faults,
        metadata(context.getApplicationContext().getContentResolver()),
        staged);
  }

  private CameraPhotoPublisher(
      Context context,
      CameraImportLedger ledger,
      String volume,
      Faults faults,
      MetadataQuery metadataQuery,
      CameraImportLedger.StagingTarget stagingTarget) {
    this.context = context.getApplicationContext();
    this.resolver = this.context.getContentResolver();
    this.ledger = ledger;
    this.volume = volume;
    this.faults = faults;
    this.metadataQuery = metadataQuery;
    this.stagingTarget = stagingTarget;
  }

  public static String folder(String value, boolean raw) {
    String clean = value == null ? "Camera" : value.trim().replaceAll("[/\\\\\\p{Cntrl}]", "_");
    if (clean.isEmpty() || clean.equals(".") || clean.equals("..")) clean = "Camera";
    if (clean.length() > 80) clean = clean.substring(0, 80);
    return "Pictures/CameraSync/" + clean + (raw ? "-RAW" : "") + "/";
  }

  private SdImportLatency.Attempt latency;

  void setLatency(SdImportLatency.Attempt latency) {
    this.latency = latency;
  }

  public Uri publish(
      CameraImportFile source,
      File staged,
      String originalSha,
      String kind,
      String folder,
      String group,
      BooleanSupplier cancelled)
      throws IOException {
    return publish(
        source, staged, originalSha, kind, folder, group, cancelled, CameraCommitCheck.NONE);
  }

  Uri publish(
      CameraImportFile source,
      File staged,
      String originalSha,
      String kind,
      String folder,
      String group,
      BooleanSupplier cancelled,
      CameraCommitCheck beforeCommit)
      throws IOException {
    return publish(source, staged, originalSha, kind, folder, group, cancelled, beforeCommit, null);
  }

  Uri publish(
      CameraImportFile source,
      File staged,
      String originalSha,
      String kind,
      String folder,
      String group,
      BooleanSupplier cancelled,
      CameraCommitCheck beforeCommit,
      CameraImportLedger.Content replacement)
      throws IOException {
    return publish(
        source,
        staged,
        originalSha,
        kind,
        folder,
        group,
        cancelled,
        beforeCommit,
        replacement,
        false,
        false);
  }

  record PublishedPhoto(Uri uri, long bytes, String sha, String epoch, long added, long modified) {}

  Uri publishWithPreview(
      CameraImportFile source,
      CameraImportCopy.Prepared prepared,
      boolean unchanged,
      String kind,
      String folder,
      String group,
      BooleanSupplier cancelled,
      CameraCommitCheck beforeCommit,
      CameraImportLedger.Content replacement)
      throws IOException {
    return publish(
        source,
        prepared.file,
        prepared.sourceSha256,
        kind,
        folder,
        group,
        cancelled,
        beforeCommit,
        replacement,
        true,
        unchanged);
  }

  private Uri publish(
      CameraImportFile source,
      File staged,
      String originalSha,
      String kind,
      String folder,
      String group,
      BooleanSupplier cancelled,
      CameraCommitCheck beforeCommit,
      CameraImportLedger.Content replacement,
      boolean prepareEarlyPreview,
      boolean unchanged)
      throws IOException {
    CameraImportStorage.checkCancellation(cancelled);
    PhotoStorage.requireSpace(context, volume, staged.length());
    // prepare() has already verified the staged bytes against the full incoming stream.
    // The pending row must still match this digest before READY, and again after publication.
    String savedSha = unchanged ? originalSha : CameraImportCopy.sha256(staged, cancelled);
    long stagedBytes = staged.length();
    if (MediaTypes.INSTANCE.isOri(source.name)
        && !CameraImportStorage.sameContent(stagedBytes, savedSha, source.bytes, originalSha))
      throw new IOException("Staged ORI differs from the camera original");
    CameraImportLedger.Pending p =
        ledger.allocate(
            source,
            originalSha,
            savedSha,
            stagedBytes,
            source.name,
            folder,
            kind,
            group,
            volume,
            replacement,
            stagingTarget);
    faults.after(Boundary.ALLOCATED);
    CompletableFuture<PublishedPhoto> previewReceipt =
        prepareEarlyPreview ? preparePreview(staged, source.name, stagedBytes, savedSha) : null;
    try {
      ContentValues values = new ContentValues();
      values.put(MediaStore.MediaColumns.DISPLAY_NAME, p.pendingName);
      values.put(MediaStore.MediaColumns.MIME_TYPE, MediaTypes.INSTANCE.mimeOf(source.name));
      values.put(MediaStore.MediaColumns.RELATIVE_PATH, p.relativeFolder);
      if (source.captureSeconds > 0)
        values.put(MediaStore.MediaColumns.DATE_TAKEN, source.captureSeconds * 1000);
      values.put(MediaStore.MediaColumns.IS_PENDING, 1);
      Uri target = resolver.insert(MediaStore.Images.Media.getContentUri(p.volume), values);
      if (target == null) throw new IOException("Photo insert failed");
      if (ori(p)) target = OriMediaStore.uri(target);
      faults.after(Boundary.URI_INSERTED);
      ledger.attach(p.token, target.toString());
      p = ledger.pending(p.token);
      Revision allocated = new Revision(requirePublicationRow(p, target, true), epoch(p.volume));
      faults.after(Boundary.URI_RECORDED);
      var header =
          prepareEarlyPreview ? new EarlyPublication.Header(source.name, stagedBytes) : null;
      ParcelFileDescriptor fd = openPendingForWrite(p, target, allocated, cancelled);
      try (InputStream input = new FileInputStream(staged);
          ParcelFileDescriptor.AutoCloseOutputStream out =
              new ParcelFileDescriptor.AutoCloseOutputStream(fd)) {

        byte[] buf = new byte[65536];
        int n;
        long total = 0;
        while ((n = input.read(buf)) != -1) {
          CameraImportStorage.checkCancellation(cancelled);
          total += n;
          if (total > p.storedBytes) throw new IOException("Staged photo changed");
          out.write(buf, 0, n);
          if (header != null) header.append(buf, n);
        }
        if (total != p.storedBytes) throw new IOException("Staged photo is incomplete");
        out.getFD().sync();
      }
      CameraImportStorage.checkCancellation(cancelled);
      boolean jpeg = MediaTypes.INSTANCE.kindOf(p.source.name) == MediaTypes.Kind.JPEG;
      Revision verified =
          jpeg
              ? verifyWrittenJpeg(p, target, allocated, cancelled)
              : verify(p, target, true, cancelled);
      requirePublicationContent(p);
      // READY is the durable admission to publication. A refused source check must leave
      // the row unready so recovery can only discard it, never publish it later.
      beforeCommit.check();
      if (jpeg) CameraImportStorage.checkCancellation(cancelled);
      ledger.ready(p.token, stagingTarget != null || ori(p) ? verified.publication() : null);
      p = ledger.pending(p.token);
      faults.after(Boundary.FILE_VERIFIED);
      // An admitted publication must finish or recover with its receipt, even after a stop.
      Revision published = completePublication(p, target, () -> false, latency);
      completePreview(previewReceipt, target, p, published);
      if (header != null)
        EarlyPublication.imported(
            context,
            target,
            published.row().name(),
            published.row().folder(),
            p.storedBytes,
            published.epoch(),
            published.row().generationAdded(),
            published.row().generationModified(),
            p.source.captureSeconds,
            header);
      return target;
    } catch (IOException | RuntimeException failure) {
      CameraImportLedger.Pending current = ledger.pending(p.token);
      if (current != null && !current.ready) {
        try {
          discardUnpublished(current);
        } catch (SavedPhotoConflict conflict) {
          conflict.addSuppressed(failure);
          throw conflict;
        } catch (Exception cleanup) {
          failure.addSuppressed(cleanup);
        }
      }
      throw failure;
    } finally {
      if (previewReceipt != null) previewReceipt.complete(null);
    }
  }

  private CompletableFuture<PublishedPhoto> preparePreview(
      File staged, String name, long bytes, String sha) {
    try {
      return CameraImportPreviewQueue.SHARED.prepareEarly(
          context, staged, name, bytes, sha, stagingTarget != null);
    } catch (RuntimeException | OutOfMemoryError unavailable) {
      return null;
    }
  }

  private static void completePreview(
      CompletableFuture<PublishedPhoto> receipt,
      Uri target,
      CameraImportLedger.Pending pending,
      Revision published) {
    if (receipt == null) return;
    try {
      receipt.complete(
          new PublishedPhoto(
              target,
              pending.storedBytes,
              pending.storedSha,
              published.epoch(),
              published.row().generationAdded(),
              published.row().generationModified()));
    } catch (RuntimeException | OutOfMemoryError unavailable) {
      // An optional cache must not fail a committed original.
    }
  }

  private record State(
      boolean pending,
      boolean trashed,
      String owner,
      String name,
      String folder,
      long generationAdded,
      long generationModified,
      String mime,
      Long taken) {
    boolean onlyModificationAdvanced(State after) {
      return generationModified < after.generationModified
          && generationAdded == after.generationAdded
          && pending == after.pending
          && trashed == after.trashed
          && Objects.equals(owner, after.owner)
          && Objects.equals(name, after.name)
          && Objects.equals(folder, after.folder)
          && Objects.equals(mime, after.mime)
          && Objects.equals(taken, after.taken);
    }
  }

  /** Only field names and direction, never provider values or photo identifiers. */
  public static final class VerificationChanged extends IOException {
    public final String fields;

    private VerificationChanged(State before, State after, boolean sameEpoch) {
      super("Publication target changed during verification");
      List<String> changes = new ArrayList<>();
      if (!sameEpoch) changes.add("epoch");
      if (before.generationAdded != after.generationAdded) changes.add("generation_added");
      if (before.generationModified != after.generationModified)
        changes.add(
            before.generationModified < after.generationModified
                ? "generation_modified_advanced"
                : "generation_modified_regressed");
      if (!Objects.equals(before.taken, after.taken)) changes.add("date_taken");
      if (!Objects.equals(before.mime, after.mime)) changes.add("mime_type");
      if (!Objects.equals(before.name, after.name)) changes.add("display_name");
      fields = String.join(",", changes);
    }
  }

  private static final class OriPendingRevisionAdvanced extends IOException {
    OriPendingRevisionAdvanced() {
      super("Pending ORI modification changed during verification");
    }
  }

  private record Revision(State row, String epoch) {
    CameraImportLedger.PublicationRevision publication() {
      return new CameraImportLedger.PublicationRevision(
          epoch, row.generationAdded(), row.generationModified());
    }
  }

  private static void requireColumns(Cursor cursor, String[] columns) throws IOException {
    MediaStoreRow.requireComplete(cursor);
    for (String column : columns)
      if (cursor.getColumnIndex(column) < 0)
        throw new IOException("Photo status lacks required metadata");
  }

  private static long id(Cursor row) throws IOException {
    return nonnegative(row, MediaStore.MediaColumns._ID);
  }

  private static long nonnegative(Cursor row, String field) throws IOException {
    int column = row.getColumnIndexOrThrow(field);
    if (row.getType(column) != Cursor.FIELD_TYPE_INTEGER || row.getLong(column) < 0)
      throw new IOException("Unexpected photo identity");
    return row.getLong(column);
  }

  private static boolean flag(Cursor row, String name) throws IOException {
    int column = row.getColumnIndexOrThrow(name);
    if (row.getType(column) != Cursor.FIELD_TYPE_INTEGER)
      throw new IOException("Photo status flag is invalid");
    int value = row.getInt(column);
    if (value != 0 && value != 1) throw new IOException("Photo status flag is invalid");
    return value != 0;
  }

  static boolean savedPhotoExists(Context context, Uri uri) throws IOException {
    return savedPhotoExists(context, uri, metadata(context.getContentResolver()));
  }

  static boolean savedPhotoExists(Context context, Uri uri, MetadataQuery query)
      throws IOException {
    if (!"content".equals(uri.getScheme()) || !"media".equals(uri.getAuthority()))
      throw new IOException("Unexpected saved photo URI");
    PhotoStorage.requireMounted(context, uri);
    long expectedId = ContentUris.parseId(uri);
    String[] fields = {
      MediaStore.MediaColumns._ID,
      MediaStore.MediaColumns.IS_PENDING,
      MediaStore.MediaColumns.IS_TRASHED
    };
    boolean ori = OriMediaStore.filesUri(uri.toString());
    if (ori) fields = withOriMetadata(fields);
    try (Cursor row = query.query(uri, fields, includeAllPhotos())) {
      requireColumns(row, fields);
      if (!MediaStoreRow.moveToOnlyRow(row)) {
        PhotoStorage.requireMounted(context, uri);
        if (MediaStore.VOLUME_EXTERNAL.equals(MediaStore.getVolumeName(uri))
            && !MediaStore.getExternalVolumeNames(context)
                .containsAll(MediaStore.getRecentExternalVolumeNames(context)))
          throw new IOException("Saved photo volume unavailable");
        MediaStoreRow.requireComplete(row);
        return false;
      }
      if (id(row) != expectedId
          || flag(row, MediaStore.MediaColumns.IS_PENDING)
          || flag(row, MediaStore.MediaColumns.IS_TRASHED)
          || ori && !publishedOri(context, row))
        throw new IOException("Saved photo identity or status changed");
      MediaStoreRow.requireComplete(row);
      return true;
    }
  }

  record SavedRevision(
      String volume,
      String epoch,
      String owner,
      String name,
      String folder,
      long size,
      long generationAdded,
      long generationModified) {
    SdSavedPhotoRevision sdProof(CameraImportLedger.Content content, String expectedOwner) {
      Uri uri = Uri.parse(content.uri);
      if (!volume.equals(MediaStore.getVolumeName(uri))
          || !expectedOwner.equals(owner)
          || size != content.storedBytes
          || !CameraImportHistoryPlan.validUri(content.uri) && !OriMediaStore.filesUri(content.uri))
        return null;
      return new SdSavedPhotoRevision(
          content.uri, content.storedSha, size, epoch, generationAdded, generationModified);
    }
  }

  static SavedRevision savedRevision(Context context, Uri uri, BooleanSupplier cancelled)
      throws IOException {
    requireSavedMediaUri(uri);
    return CameraDocumentSource.boundedMetadata(
        cancelled, signal -> readSavedRevision(context, uri, signal));
  }

  /** Read an exact row for a published URI on the caller's worker. */
  static SavedRevision readSavedRevision(Context context, Uri uri, CancellationSignal signal)
      throws IOException {
    requireSavedMediaUri(uri);
    signal.throwIfCanceled();
    PhotoStorage.requireMounted(context, uri);
    String collection = MediaStore.getVolumeName(uri);
    String[] fields = {
      MediaStore.MediaColumns._ID,
      MediaStore.MediaColumns.IS_PENDING,
      MediaStore.MediaColumns.IS_TRASHED,
      MediaStore.MediaColumns.VOLUME_NAME,
      MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
      MediaStore.MediaColumns.DISPLAY_NAME,
      MediaStore.MediaColumns.RELATIVE_PATH,
      MediaStore.MediaColumns.SIZE,
      MediaStore.MediaColumns.GENERATION_ADDED,
      MediaStore.MediaColumns.GENERATION_MODIFIED
    };
    boolean ori = OriMediaStore.filesUri(uri.toString());
    if (ori) fields = withOriMetadata(fields);
    try (Cursor row = context.getContentResolver().query(uri, fields, includeAllPhotos(), signal)) {
      requireColumns(row, fields);
      if (!MediaStoreRow.moveToOnlyRow(row)) {
        PhotoStorage.requireMounted(context, uri);
        if (MediaStore.VOLUME_EXTERNAL.equals(collection)
            && !MediaStore.getExternalVolumeNames(context)
                .containsAll(MediaStore.getRecentExternalVolumeNames(context)))
          throw new IOException("Saved photo volume unavailable");
        MediaStoreRow.requireComplete(row);
        return null;
      }
      String volume = row.getString(3);
      if (id(row) != ContentUris.parseId(uri)
          || flag(row, fields[1])
          || flag(row, fields[2])
          || volume == null
          || !MediaStore.getExternalVolumeNames(context).contains(volume)
          || !MediaStore.VOLUME_EXTERNAL.equals(collection) && !collection.equals(volume)
          || ori && !publishedOri(context, row)) {
        if (ori) throw new OriSavedRowChanged();
        throw new IOException("Saved photo identity or status changed");
      }
      String epoch = MediaStore.getVersion(context, volume);
      long added = nonnegative(row, fields[8]);
      long modified = nonnegative(row, fields[9]);
      if (epoch == null || epoch.isEmpty() || modified < added)
        throw new IOException("Saved photo revision is unavailable");
      SavedRevision revision =
          new SavedRevision(
              volume,
              epoch,
              row.getString(4),
              row.getString(5),
              row.getString(6),
              nonnegative(row, fields[7]),
              added,
              modified);
      MediaStoreRow.requireComplete(row);
      return revision;
    }
  }

  private static void requireSavedMediaUri(Uri uri) throws IOException {
    if (!"content".equals(uri.getScheme()) || !"media".equals(uri.getAuthority()))
      throw new IOException("Unexpected saved photo URI");
  }

  private static final class OriSavedRowChanged extends IOException {
    OriSavedRowChanged() {
      super("Saved photo identity or status changed");
    }
  }

  public static boolean matchesOriRevision(
      Context context,
      Uri uri,
      String name,
      String folder,
      long size,
      String epoch,
      long added,
      long modified,
      BooleanSupplier stopped)
      throws IOException {
    if (!OriMediaStore.filesUri(uri.toString())) return false;
    SavedRevision row;
    try {
      row = savedRevision(context, uri, stopped);
    } catch (OriSavedRowChanged mismatch) {
      return false;
    }
    return row != null
        && context.getPackageName().equals(row.owner())
        && name.equals(row.name())
        && folder.equals(row.folder())
        && size == row.size()
        && epoch.equals(row.epoch())
        && added == row.generationAdded()
        && modified == row.generationModified();
  }

  private static Bundle includeAllPhotos() {
    Bundle args = new Bundle();
    args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
    args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
    return args;
  }

  private static String[] withOriMetadata(String[] fields) {
    return java.util.stream.Stream.concat(
            java.util.Arrays.stream(fields),
            java.util.stream.Stream.of(
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.MIME_TYPE))
        .distinct()
        .toArray(String[]::new);
  }

  private static boolean publishedOri(Context context, Cursor row) {
    return context
            .getPackageName()
            .equals(
                row.getString(
                    row.getColumnIndexOrThrow(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)))
        && OriMediaStore.published(
            row.getString(row.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)),
            row.getString(row.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)),
            row.getString(row.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)));
  }

  private static boolean ori(CameraImportLedger.Pending p) {
    return MediaTypes.INSTANCE.isOri(p.source.name);
  }

  private State state(Uri uri) throws IOException {
    boolean ori = OriMediaStore.filesUri(uri.toString());
    if (!CameraImportHistoryPlan.validUri(uri.toString()) && !ori)
      throw new IOException("Unexpected photo URI");
    PhotoStorage.requireMounted(context, uri);
    String[] fields = {
      MediaStore.MediaColumns._ID,
      MediaStore.MediaColumns.IS_PENDING,
      MediaStore.MediaColumns.IS_TRASHED,
      MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
      MediaStore.MediaColumns.DISPLAY_NAME,
      MediaStore.MediaColumns.RELATIVE_PATH,
      MediaStore.MediaColumns.GENERATION_ADDED,
      MediaStore.MediaColumns.GENERATION_MODIFIED
    };
    if (ori) {
      fields =
          java.util.stream.Stream.concat(
                  java.util.Arrays.stream(fields),
                  java.util.stream.Stream.of(
                      MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.DATE_TAKEN))
              .toArray(String[]::new);
    }
    try (Cursor row = metadataQuery.query(uri, fields, includeAllPhotos())) {
      requireColumns(row, fields);
      if (!MediaStoreRow.moveToOnlyRow(row)) {
        PhotoStorage.requireMounted(context, uri);
        MediaStoreRow.requireComplete(row);
        return null;
      }
      if (id(row) != ContentUris.parseId(uri)) throw new IOException("Unexpected photo identity");
      State result =
          new State(
              flag(row, MediaStore.MediaColumns.IS_PENDING),
              flag(row, MediaStore.MediaColumns.IS_TRASHED),
              row.getString(row.getColumnIndexOrThrow(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)),
              row.getString(row.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)),
              row.getString(row.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)),
              nonnegative(row, MediaStore.MediaColumns.GENERATION_ADDED),
              nonnegative(row, MediaStore.MediaColumns.GENERATION_MODIFIED),
              ori
                  ? row.getString(row.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE))
                  : null,
              ori ? nullableCaptureTime(row) : null);
      if (ori
          && !(result.pending()
              ? OriMediaStore.pending(result.name(), result.folder(), result.mime())
              : OriMediaStore.published(result.name(), result.folder(), result.mime())))
        throw new IOException("Unexpected ORI row");
      MediaStoreRow.requireComplete(row);
      return result;
    }
  }

  private static Long nullableCaptureTime(Cursor row) throws IOException {
    int date = row.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_TAKEN);
    if (row.isNull(date)) return null;
    if (row.getType(date) != Cursor.FIELD_TYPE_INTEGER)
      throw new IOException("Unexpected ORI capture metadata");
    return row.getLong(date);
  }

  private void owned(State state) throws IOException {
    if (state == null || state.trashed() || !context.getPackageName().equals(state.owner()))
      throw new IOException("Publication ownership or status could not be verified");
  }

  private Uri locate(CameraImportLedger.Pending p) throws IOException {
    Uri collection = MediaStore.Images.Media.getContentUri(p.volume);
    PhotoStorage.requireMounted(context, collection);
    if (p.uri != null) {
      Uri attached = Uri.parse(p.uri);
      if (!(ori(p) ? OriMediaStore.filesUri(p.uri) : CameraImportHistoryPlan.validUri(p.uri))
          || !p.volume.equals(PhotoStorage.volumeOf(attached)))
        throw new IOException("Pending photo volume changed");
      return attached;
    }
    Bundle args = includeAllPhotos();
    args.putString(
        ContentResolver.QUERY_ARG_SQL_SELECTION,
        MediaStore.MediaColumns.DISPLAY_NAME
            + "=? AND "
            + MediaStore.MediaColumns.RELATIVE_PATH
            + "=? AND "
            + MediaStore.MediaColumns.OWNER_PACKAGE_NAME
            + "=?");
    args.putStringArray(
        ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
        new String[] {p.pendingName, p.relativeFolder, context.getPackageName()});
    String[] fields = {
      MediaStore.MediaColumns._ID,
      MediaStore.MediaColumns.DISPLAY_NAME,
      MediaStore.MediaColumns.RELATIVE_PATH,
      MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
      MediaStore.MediaColumns.IS_PENDING,
      MediaStore.MediaColumns.IS_TRASHED
    };
    try (Cursor row = metadataQuery.query(collection, fields, args)) {
      requireColumns(row, fields);
      if (!MediaStoreRow.moveToOnlyRow(row)) {
        PhotoStorage.requireMounted(context, collection);
        MediaStoreRow.requireComplete(row);
        return null;
      }
      if (!p.pendingName.equals(
              row.getString(row.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)))
          || !p.relativeFolder.equals(
              row.getString(row.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)))
          || !context
              .getPackageName()
              .equals(
                  row.getString(
                      row.getColumnIndexOrThrow(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)))
          || !flag(row, MediaStore.MediaColumns.IS_PENDING)
          || flag(row, MediaStore.MediaColumns.IS_TRASHED))
        throw new IOException("Pending photo identity or status changed");
      long id = id(row);
      Uri uri =
          ori(p) ? OriMediaStore.uri(p.volume, id) : ContentUris.withAppendedId(collection, id);
      MediaStoreRow.requireComplete(row);
      ledger.attach(p.token, uri.toString());
      return uri;
    }
  }

  private String epoch(String volume) throws IOException {
    String version = MediaStore.getVersion(context, volume);
    if (version == null || version.isEmpty())
      throw new IOException("Photo volume revision is unavailable");
    return version;
  }

  private State requirePublicationRow(CameraImportLedger.Pending p, Uri uri, boolean pending)
      throws IOException {
    State row = state(uri);
    owned(row);
    if (row.pending() != pending
        || !p.relativeFolder.equals(row.folder())
        || row.generationModified() < row.generationAdded()
        || pending && !p.pendingName.equals(row.name())
        || ori(p)
            && !pending
            && (!OriMediaStore.publishedNameMatches(p.finalName, row.name())
                || row.taken() != null && p.source.captureSeconds * 1000 != row.taken()))
      throw new IOException("Publication target identity or status changed");
    return row;
  }

  private ParcelFileDescriptor openPendingForWrite(
      CameraImportLedger.Pending p, Uri target, Revision expected, BooleanSupplier cancelled)
      throws IOException {
    requirePendingRevision(p, target, expected);
    // Open without truncation. Match the write descriptor to the current readable inode before
    // mutating it, since a replacement or external publication can race the URI open.
    ParcelFileDescriptor writable = resolver.openFileDescriptor(target, "rw");
    if (writable == null) throw new IOException("Photo output could not be opened");
    boolean accepted = false;
    try {
      try (ParcelFileDescriptor readable = resolver.openFileDescriptor(target, "r")) {
        if (readable == null) throw new IOException("Pending photo could not be checked");
        var opened = Os.fstat(writable.getFileDescriptor());
        var current = Os.fstat(readable.getFileDescriptor());
        if (!OsConstants.S_ISREG(opened.st_mode)
            || !OsConstants.S_ISREG(current.st_mode)
            || opened.st_dev != current.st_dev
            || opened.st_ino != current.st_ino) throw new IOException("Pending photo file changed");
        requirePendingRevision(p, target, expected);
        CameraImportStorage.checkCancellation(cancelled);
        Os.ftruncate(writable.getFileDescriptor(), 0);
      }
      accepted = true;
      return writable;
    } catch (ErrnoException invalid) {
      throw new IOException("Pending photo output could not be checked", invalid);
    } finally {
      if (!accepted) writable.close();
    }
  }

  private void requirePendingRevision(CameraImportLedger.Pending p, Uri uri, Revision expected)
      throws IOException {
    if (!expected.row().equals(requirePublicationRow(p, uri, true))
        || !expected.epoch().equals(epoch(p.volume)))
      throw new IOException("Pending photo changed before writing");
  }

  // A pending JPEG may receive a late metadata update after the writer closes.
  // Never use bytes from a changing snapshot to authorize READY.
  private Revision verifyWrittenJpeg(
      CameraImportLedger.Pending p, Uri uri, Revision allocated, BooleanSupplier cancelled)
      throws IOException {
    if (p.ready || !uri.toString().equals(p.uri)) throw new IOException("Unexpected JPEG target");
    Revision expected = allocated;
    for (int pass = 0; ; pass++) {
      CameraImportStorage.checkCancellation(cancelled);
      String version = epoch(p.volume);
      State before = requirePublicationRow(p, uri, true);
      boolean sameEpoch = expected.epoch().equals(version);
      // The initial write itself can advance the modification generation. A second
      // read must start at exactly the revision observed at the end of the first.
      if (!sameEpoch
          || (!expected.row().equals(before)
              && !(pass == 0 && expected.row().onlyModificationAdvanced(before))))
        throw new VerificationChanged(expected.row(), before, sameEpoch);
      verifyBytes(p, uri, cancelled);
      State after = requirePublicationRow(p, uri, true);
      CameraImportStorage.checkCancellation(cancelled);
      sameEpoch = version.equals(epoch(p.volume));
      if (sameEpoch && before.equals(after)) return new Revision(after, version);
      if (pass != 0 || !sameEpoch || !before.onlyModificationAdvanced(after))
        throw new VerificationChanged(before, after, sameEpoch);
      expected = new Revision(after, version);
    }
  }

  private void verifyBytes(CameraImportLedger.Pending p, Uri uri, BooleanSupplier cancelled)
      throws IOException {
    try (InputStream in =
        resolver.openInputStream(ori(p) ? MediaStore.setRequireOriginal(uri) : uri)) {
      if (in == null) throw new IOException("Saved photo could not be read");
      MessageDigest sha = MessageDigest.getInstance("SHA-256");
      byte[] buf = new byte[65536];
      int n;
      long count = 0;
      while ((n = in.read(buf)) != -1) {
        CameraImportStorage.checkCancellation(cancelled);
        count += n;
        readCounter.accept(n);
        if (count > p.storedBytes) throw new IOException("Saved photo length mismatch");
        sha.update(buf, 0, n);
      }
      if (!CameraImportStorage.sameContent(p.storedBytes, p.storedSha, count, hex(sha.digest())))
        throw new IOException("Saved photo fingerprint mismatch");
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  private Revision verify(
      CameraImportLedger.Pending p, Uri uri, boolean pending, BooleanSupplier cancelled)
      throws IOException {
    String version = epoch(p.volume);
    State before = requirePublicationRow(p, uri, pending);
    boolean readyOri = p.ready && pending && ori(p);
    if (readyOri) requireReadyOriWitness(p, uri, new Revision(before, version));
    verifyBytes(p, uri, cancelled);
    State after = requirePublicationRow(p, uri, pending);
    if (readyOri) CameraImportStorage.checkCancellation(cancelled);
    boolean sameEpoch = version.equals(epoch(p.volume));
    if (!before.equals(after) || !sameEpoch) {
      if (readyOri && sameEpoch && before.onlyModificationAdvanced(after))
        throw new OriPendingRevisionAdvanced();
      throw new VerificationChanged(before, after, sameEpoch);
    }
    return new Revision(after, version);
  }

  private static void requireReadyOriWitness(CameraImportLedger.Pending p, Uri uri, Revision seen)
      throws IOException {
    if (!OriMediaStore.filesUri(p.uri)
        || !p.uri.equals(uri.toString())
        || p.stagingRevision == null
        || !p.stagingRevision.sameBirth(seen.publication())
        || seen.row().generationModified() < p.stagingRevision.modified()
        || !CameraImportStorage.sameContent(p.source.bytes, p.sourceSha, p.storedBytes, p.storedSha)
        || seen.row().taken() != null && seen.row().taken() != p.source.captureSeconds * 1000)
      throw new IOException("Pending ORI does not match its authorized original");
  }

  private Revision verifyReady(CameraImportLedger.Pending p, Uri uri, BooleanSupplier cancelled)
      throws IOException {
    try {
      return verify(p, uri, true, cancelled);
    } catch (OriPendingRevisionAdvanced advanced) {
      CameraImportStorage.checkCancellation(cancelled);
      return verify(p, uri, true, cancelled);
    }
  }

  private Bundle exactPending(State row) {
    Bundle exact = includeAllPhotos();
    exact.putString(
        ContentResolver.QUERY_ARG_SQL_SELECTION,
        MediaStore.MediaColumns.OWNER_PACKAGE_NAME
            + "=? AND "
            + MediaStore.MediaColumns.IS_PENDING
            + "=1 AND "
            + MediaStore.MediaColumns.IS_TRASHED
            + "=0 AND "
            + MediaStore.MediaColumns.DISPLAY_NAME
            + "=? AND "
            + MediaStore.MediaColumns.RELATIVE_PATH
            + "=? AND "
            + MediaStore.MediaColumns.GENERATION_ADDED
            + "=? AND "
            + MediaStore.MediaColumns.GENERATION_MODIFIED
            + "=?");
    exact.putStringArray(
        ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
        new String[] {
          row.owner(),
          row.name(),
          row.folder(),
          Long.toString(row.generationAdded()),
          Long.toString(row.generationModified())
        });
    return exact;
  }

  private Revision completePublication(
      CameraImportLedger.Pending p,
      Uri uri,
      BooleanSupplier cancelled,
      SdImportLatency.Attempt trace)
      throws IOException {
    State current = state(uri);
    owned(current);
    Revision verifiedPending = null;
    SdImportLatency.Publication observation = null;
    if (current.pending()) {
      requirePublicationContent(p);
      verifiedPending = verifyReady(p, uri, cancelled);
      if ((p.stagingTarget != null || ori(p))
          && !verifiedPending.publication().equals(p.stagingRevision)) {
        if (!ori(p) || !ledger.refreshReadyOri(p, verifiedPending.publication()))
          throw new IOException("Staged publication revision changed");
        requirePublicationContent(p);
        requirePendingRevision(p, uri, verifiedPending);
      }
      if (!verifiedPending.epoch().equals(epoch(p.volume)))
        throw new IOException("Publication target volume changed");
      ContentValues values = new ContentValues();
      values.put(MediaStore.MediaColumns.DISPLAY_NAME, p.finalName);
      values.put(MediaStore.MediaColumns.IS_PENDING, 0);
      if (ori(p)) {
        values.put(MediaStore.MediaColumns.MIME_TYPE, OriMediaStore.PUBLISHED_MIME);
        if (p.source.captureSeconds > 0)
          values.put(MediaStore.MediaColumns.DATE_TAKEN, p.source.captureSeconds * 1000);
      }
      int updated;
      var expected = exactPending(verifiedPending.row());
      observation =
          SdImportLatency.intake(
              trace,
              uri,
              p.token,
              p.stagingTarget == null ? null : p.stagingTarget.volume(),
              verifiedPending.epoch(),
              verifiedPending.row().generationAdded());
      try {
        updated = resolver.update(uri, values, expected);
      } catch (SecurityException refused) {
        throw new IOException("Photo publish failed", refused);
      }
      if (updated != 1) throw new IOException("Photo publish failed");
      SdImportLatency.published(observation);
      faults.after(Boundary.PUBLISHED);
    }
    requirePublicationContent(p);
    Revision published = verify(p, uri, false, cancelled);
    if (ori(p)
        && (p.stagingRevision == null || !p.stagingRevision.sameBirth(published.publication())))
      throw new IOException("Published ORI identity changed");
    if (verifiedPending != null
        && (!published.epoch().equals(verifiedPending.epoch())
            || published.row().generationAdded() != verifiedPending.row().generationAdded()))
      throw new IOException("Published photo identity changed");
    requirePublicationContent(p);
    if (!published.row().equals(requirePublicationRow(p, uri, false))
        || !published.epoch().equals(epoch(p.volume)))
      throw new IOException("Published photo changed before receipt");
    ledger.commit(
        p.token,
        p.stagingTarget == null ? null : published.publication(),
        p.stagingTarget == null ? null : published.row().folder() + published.row().name());
    SdImportLatency.verified(observation);
    faults.after(Boundary.RECEIPT_SAVED);
    return published;
  }

  private void discardUnpublished(CameraImportLedger.Pending p) throws IOException {
    Uri uri = locate(p);
    State state = uri == null ? null : state(uri);
    // Keep the journal as the original comparison witness if the saved row changes.
    // Discarding it would let a later attempt select a different missing destination.
    requirePublicationContent(p, uri == null ? p.uri : uri.toString());
    if (state != null) {
      owned(state);
      if (!state.pending()) throw new IOException("Published photo needs receipt recovery");
      if (!p.pendingName.equals(state.name()) || !p.relativeFolder.equals(state.folder()))
        throw new IOException("Pending photo identity changed before cleanup");
      int deleted;
      try {
        deleted = resolver.delete(uri, exactPending(state));
      } catch (SecurityException refused) {
        throw new IOException("Incomplete photo cleanup failed", refused);
      }
      if (deleted != 1 || state(uri) != null)
        throw new IOException("Incomplete photo cleanup failed");
    }
    PhotoStorage.requireMounted(context, MediaStore.Images.Media.getContentUri(p.volume));
    ledger.discard(p.token);
  }

  private void requirePublicationContent(CameraImportLedger.Pending p) throws IOException {
    requirePublicationContent(p, p.uri);
  }

  private void requirePublicationContent(CameraImportLedger.Pending p, String targetUri)
      throws IOException {
    if (p.replacement != null) {
      requireReplacementWitness(p);
      return;
    }
    // A migrated journal without a witness can finish a new or idempotent publication.
    // It cannot authorize replacing a different destination selected after allocation.
    CameraImportLedger.Content current = ledger.find(p.sourceSha, p.source.bytes);
    if (current != null
        && (!current.uri.equals(targetUri)
            || !CameraImportStorage.sameContent(
                p.storedBytes, p.storedSha, current.storedBytes, current.storedSha)))
      throw SavedPhotoConflict.destinationChanged();
  }

  private void requireReplacementWitness(CameraImportLedger.Pending p) throws IOException {
    if (p.replacement == null) return;
    ledger.requireNoStagedTransfer(p.sourceSha);
    CameraImportLedger.Content current = ledger.find(p.sourceSha, p.source.bytes);
    if (!p.replacement.sameRow(current)) throw SavedPhotoConflict.destinationChanged();
    if (savedPhotoExists(context, Uri.parse(p.replacement.uri), metadataQuery))
      throw SavedPhotoConflict.destinationExists();
  }

  /** Run under CameraImportGate before accepting another file. Never deletes a published photo. */
  public void recover(BooleanSupplier cancelled) throws IOException {
    recover(cancelled, false);
  }

  public static void recoverStaged(
      Context context, CameraImportLedger ledger, BooleanSupplier cancelled) throws IOException {
    new CameraPhotoPublisher(context, ledger, PhotoStorage.PRIMARY, boundary -> {})
        .recover(cancelled, true);
  }

  private void recover(BooleanSupplier cancelled, boolean stagedOnly) throws IOException {
    for (CameraImportLedger.Pending initial : ledger.pending()) {
      if (stagedOnly && initial.stagingTarget == null) continue;
      CameraImportStorage.checkCancellation(cancelled);
      // A detached card is not missing media. Leave its journal for the same card.
      if (!MediaStore.getExternalVolumeNames(context).contains(initial.volume)) continue;
      Uri uri = locate(initial);
      State state = uri == null ? null : state(uri);
      if (state == null) {
        PhotoStorage.requireMounted(context, MediaStore.Images.Media.getContentUri(initial.volume));
        requirePublicationContent(initial);
        ledger.discard(initial.token);
        continue;
      }
      CameraImportLedger.Pending p = ledger.pending(initial.token);
      owned(state);
      if (!p.ready) {
        if (!state.pending()) throw new IOException("Visible photo has no READY authorization");
        discardUnpublished(p);
        continue;
      }
      completePublication(p, uri, cancelled, null);
    }
  }

  private static String hex(byte[] bytes) {
    StringBuilder out = new StringBuilder();
    for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b & 255));
    return out.toString();
  }
}
