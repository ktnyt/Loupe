package jp.nano.rawgallery.camera;

import static android.provider.MediaStore.MediaColumns.*;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.MediaStoreRow;
import jp.nano.rawgallery.PhotoStorage;

/** Copies SD originals without staging them in app storage. */
final class SdVideoImporter {
  static final String FOLDER = "Movies/" + MediaSaver.ROOT + "/SD/";
  private static final String[] ROW_FIELDS = {_ID, SIZE, GENERATION_ADDED, GENERATION_MODIFIED};
  private static final String PUBLISHED =
      OWNER_PACKAGE_NAME
          + "=? AND "
          + RELATIVE_PATH
          + "=? AND "
          + IS_PENDING
          + "=0 AND "
          + IS_TRASHED
          + "=0";
  private static final String PENDING =
      OWNER_PACKAGE_NAME
          + "=? AND "
          + RELATIVE_PATH
          + "=? AND "
          + IS_PENDING
          + "=1 AND "
          + IS_TRASHED
          + "=0 AND "
          + DISPLAY_NAME
          + "=?";

  private final Context context;
  private final ContentResolver resolver;
  private final String volume;
  private final String folder;
  private final Uri collection;
  private final String version;
  private final BooleanSupplier stopped;

  private final CameraImportLedger ledger;
  private final CameraImportMetrics metrics;
  private final android.content.SharedPreferences journal;
  private final String journalKey;

  static CameraPhotoImporter.Result importVideo(
      Context context,
      CameraDocumentSource.Entry entry,
      String target,
      BooleanSupplier stopped,
      CameraCommitCheck check,
      String folder,
      CameraImportMetrics metrics,
      CameraImportLedger ledger)
      throws IOException {
    if (!MediaTypes.INSTANCE.isVideo(entry.file.name))
      throw new IOException("Expected an SD video");
    try {
      CameraImportStorage.checkCancellation(stopped);
      check.check();
      return new SdVideoImporter(context, target, folder, stopped, metrics, ledger)
          .save(entry, check);
    } catch (RuntimeException failure) {
      throw new IOException("SD video storage unavailable", failure);
    }
  }

  private SdVideoImporter(
      Context context,
      String volume,
      String folder,
      BooleanSupplier stopped,
      CameraImportMetrics metrics,
      CameraImportLedger ledger)
      throws IOException {
    this.context = context;
    this.ledger = ledger;
    this.resolver = context.getContentResolver();
    this.volume = volume;
    this.folder = folder;
    this.collection = MediaStore.Video.Media.getContentUri(volume);
    this.version = mountedVersion();
    this.stopped = stopped;
    this.metrics = metrics;
    this.journal = context.getSharedPreferences("sd-video-pending", Context.MODE_PRIVATE);
    this.journalKey = volume + "/" + version + "/" + folder;
  }

  private CameraPhotoImporter.Result save(CameraDocumentSource.Entry entry, CameraCommitCheck check)
      throws IOException {
    metrics.itemPhase = SdItemFailure.Phase.RECOVER;
    recoverPending();
    metrics.itemPhase = SdItemFailure.Phase.SAVED_CHECK;
    CameraImportFile file = entry.file;
    List<Row> candidates = publishedRows(file.bytes);
    CameraImportLedger.Content previous = null;
    byte[] original = null;
    if (!candidates.isEmpty() || ledger.hasVideoOfSize(file.bytes)) {
      original = fingerprint(entry.uri, file.bytes, null, true, SdFileProgress.Phase.ORIGINAL);
      previous = ledger.find(CameraImportCopy.hex(original), file.bytes);
      if (previous != null) {
        if (!"VIDEO".equals(previous.kind) || !previous.preservesOriginalBytes())
          throw new IOException("Conflicting saved content");
        Uri saved = Uri.parse(previous.uri);
        try {
          PhotoStorage.requireMounted(context, saved);
        } catch (PhotoStorage.Unavailable unavailable) {
          if (volume.equals(PhotoStorage.volumeOf(saved))) throw unavailable;
          check.check();
          requireSameTarget();
          CameraImportStorage.checkCancellation(stopped);
          return new CameraPhotoImporter.Result(saved, false, false, file.bytes, true);
        }
        Row known = ownedVideo(saved);
        if (known != null) {
          if (known.bytes() != file.bytes
              || !Arrays.equals(
                  original,
                  fingerprint(
                      MediaStore.setRequireOriginal(saved),
                      file.bytes,
                      null,
                      false,
                      SdFileProgress.Phase.EXISTING))) throw new IOException("Saved video changed");
          check.check();
          requireSameTarget();
          CameraImportStorage.checkCancellation(stopped);
          if (!known.equals(ownedVideo(saved)))
            throw new IOException("Saved video changed during verification");
          ledger.bind(file, previous);
          return new CameraPhotoImporter.Result(saved, false, true, file.bytes);
        }
      }
      for (Row candidate : candidates) {
        Uri uri = ContentUris.withAppendedId(collection, candidate.id());
        if (candidate.equals(publishedRow(uri))
            && Arrays.equals(
                original,
                fingerprint(
                    MediaStore.setRequireOriginal(uri),
                    file.bytes,
                    null,
                    false,
                    SdFileProgress.Phase.EXISTING))) {
          check.check();
          requireSameTarget();
          CameraImportStorage.checkCancellation(stopped);
          if (!candidate.equals(publishedRow(uri)))
            throw new IOException("Stored video changed during verification");
          remember(file, original, uri, previous);
          return new CameraPhotoImporter.Result(uri, false, true, file.bytes);
        }
      }
    }

    check.check();
    requireSameTarget();
    metrics.itemPhase = SdItemFailure.Phase.PREPARE;
    PhotoStorage.requireSpace(context, volume, file.bytes);
    CameraImportStorage.checkCancellation(stopped);
    // The random name scopes cleanup and publication to this exact allocation, even if a row ID
    // has been reused. MediaStore resolves any collision when assigning the final display name.
    String pendingName =
        "Loupe-sd-video-" + UUID.randomUUID() + file.name.substring(file.name.lastIndexOf('.'));
    ContentValues values = new ContentValues();
    values.put(DISPLAY_NAME, pendingName);
    values.put(RELATIVE_PATH, folder);
    values.put(MIME_TYPE, MediaTypes.INSTANCE.mimeOf(file.name));
    if (file.captureSeconds > 0) values.put(DATE_TAKEN, file.captureSeconds * 1000);
    values.put(IS_PENDING, 1);
    // SD imports are serialized. Persist the allocation token before MediaStore can create a row.
    if (!journal.edit().putString(journalKey, pendingName).commit())
      throw new IOException("Cannot record pending video");
    Uri pending = resolver.insert(collection, values);
    if (pending == null) throw new IOException("SD video could not be allocated");
    String[] pendingArgs = {context.getPackageName(), folder, pendingName};
    try {
      requireSameTarget();
      if (pendingRow(pending, pendingArgs) == null)
        throw new IOException("Pending SD video changed before writing");
      byte[] copied;
      ParcelFileDescriptor fd = resolver.openFileDescriptor(pending, "w");
      if (fd == null) throw new IOException("Pending SD video cannot be written");
      try (var output = new ParcelFileDescriptor.AutoCloseOutputStream(fd)) {
        copied = fingerprint(entry.uri, file.bytes, output, true, SdFileProgress.Phase.VIDEO);
        if (original != null && !Arrays.equals(original, copied))
          throw new IOException("SD video changed during copy");
        metrics.itemPhase = SdItemFailure.Phase.PREPARE;
        try (var sync =
            new SdFileProgress(SdFileProgress.Phase.SYNC, file.bytes, metrics.currentOrdinal)) {
          sync.advance(file.bytes);
          output.getFD().sync();
        }
      }
      metrics.itemPhase = SdItemFailure.Phase.VIDEO_VERIFY;
      Row verified = pendingRow(pending, pendingArgs);
      if (verified == null
          || !Arrays.equals(
              copied,
              fingerprint(
                  MediaStore.setRequireOriginal(pending),
                  file.bytes,
                  null,
                  false,
                  SdFileProgress.Phase.VERIFY)))
        throw new IOException("Saved SD video does not match the original");

      check.check();
      requireSameTarget();
      CameraImportStorage.checkCancellation(stopped);
      metrics.itemPhase = SdItemFailure.Phase.PUBLISH;
      ContentValues ready = new ContentValues();
      ready.put(DISPLAY_NAME, file.name);
      ready.put(IS_PENDING, 0);
      Bundle exact =
          pendingQuery(
              PENDING + " AND " + GENERATION_ADDED + "=? AND " + GENERATION_MODIFIED + "=?",
              pendingArgs[0],
              pendingArgs[1],
              pendingArgs[2],
              Long.toString(verified.added()),
              Long.toString(verified.modified()));
      if (resolver.update(pending, ready, exact) != 1)
        throw new IOException("SD video could not be published");
      requireSameTarget();
      Row published = publishedRow(pending);
      if (published == null
          || published.added() != verified.added()
          || published.bytes() != file.bytes)
        throw new IOException("Published SD video could not be confirmed");
      remember(file, copied, pending, previous);
      journal.edit().remove(journalKey).apply();
      return new CameraPhotoImporter.Result(pending, true, true, file.bytes);
    } catch (IOException | RuntimeException failure) {
      try {
        requireSameTarget();
        if (resolver.delete(pending, pendingQuery(PENDING, pendingArgs)) == 1)
          journal.edit().remove(journalKey).apply();
        else failure.addSuppressed(new IOException("Could not confirm pending video removal"));
      } catch (IOException | RuntimeException cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  private void remember(
      CameraImportFile file, byte[] digest, Uri uri, CameraImportLedger.Content previous) {
    String hash = CameraImportCopy.hex(digest);
    ledger.adopt(file, hash, hash, file.bytes, uri.toString(), "VIDEO", "video:" + hash, previous);
  }

  // The ledger may point to a previous destination or a video moved to another folder.
  private Row ownedVideo(Uri uri) throws IOException {
    if (!"media".equals(uri.getAuthority())
        || !"content".equals(uri.getScheme())
        || !ContentUris.withAppendedId(
                MediaStore.Video.Media.getContentUri(PhotoStorage.volumeOf(uri)),
                ContentUris.parseId(uri))
            .equals(uri)) throw new IOException("Invalid saved video location");
    try (Cursor rows =
        resolver.query(
            uri,
            ROW_FIELDS,
            OWNER_PACKAGE_NAME + "=? AND " + IS_PENDING + "=0 AND " + IS_TRASHED + "=0",
            new String[] {context.getPackageName()},
            null)) {
      return MediaStoreRow.moveToOnlyRow(rows) ? Row.from(rows) : null;
    }
  }

  private void recoverPending() throws IOException {
    String name = journal.getString(journalKey, null);
    if (name == null) return;
    String[] args = {context.getPackageName(), folder, name};
    Row stale = pendingRow(collection, args);
    requireSameTarget();
    if (stale != null) {
      Uri uri = ContentUris.withAppendedId(collection, stale.id());
      if (resolver.delete(uri, pendingQuery(PENDING, args)) != 1)
        throw new IOException("Cannot clear unfinished SD video");
    }
    journal.edit().remove(journalKey).apply();
  }

  private String mountedVersion() throws IOException {
    PhotoStorage.requireWritable(context, volume);
    String current = MediaStore.getVersion(context, volume);
    if (current == null || current.isEmpty())
      throw new IOException("SD video target is unavailable");
    return current;
  }

  private void requireSameTarget() throws IOException {
    if (!version.equals(mountedVersion())) throw new IOException("SD video target volume changed");
  }

  private List<Row> publishedRows(long expectedBytes) throws IOException {
    List<Row> candidates = new ArrayList<>();
    try (Cursor rows =
        resolver.query(
            collection,
            ROW_FIELDS,
            PUBLISHED + " AND " + SIZE + "=?",
            new String[] {context.getPackageName(), folder, Long.toString(expectedBytes)},
            null)) {
      MediaStoreRow.requireComplete(rows);
      while (rows.moveToNext()) {
        CameraImportStorage.checkCancellation(stopped);
        candidates.add(Row.from(rows));
      }
      MediaStoreRow.requireComplete(rows);
    }
    return candidates;
  }

  private Row publishedRow(Uri uri) throws IOException {
    try (Cursor cursor =
        resolver.query(
            uri, ROW_FIELDS, PUBLISHED, new String[] {context.getPackageName(), folder}, null)) {
      return MediaStoreRow.moveToOnlyRow(cursor) ? Row.from(cursor) : null;
    }
  }

  private Row pendingRow(Uri uri, String[] args) throws IOException {
    try (Cursor cursor = resolver.query(uri, ROW_FIELDS, pendingQuery(PENDING, args), null)) {
      return MediaStoreRow.moveToOnlyRow(cursor) ? Row.from(cursor) : null;
    }
  }

  private static Bundle pendingQuery(String selection, String... args) {
    Bundle query = new Bundle();
    query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection);
    query.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args);
    query.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY);
    return query;
  }

  private byte[] fingerprint(
      Uri uri, long expected, OutputStream output, boolean source, SdFileProgress.Phase phase)
      throws IOException {
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError("SHA-256 is required by the Java runtime", impossible);
    }
    CameraImportStorage.checkCancellation(stopped);
    metrics.itemPhase = source ? SdItemFailure.Phase.VIDEO_COPY : SdItemFailure.Phase.VIDEO_VERIFY;
    try (var progress = new SdFileProgress(phase, expected, metrics.currentOrdinal)) {
      InputStream input;
      try {
        input = openOriginal(uri);
        if (input == null) throw new IOException("SD video stream unavailable");
      } catch (IOException failure) {
        throw source ? CameraDocumentSource.originalReadFailure(failure) : failure;
      }
      try (InputStream original = input) {
        byte[] buffer = new byte[64 * 1024];
        long bytes = 0;
        while (true) {
          CameraImportStorage.checkCancellation(stopped);
          int count;
          try {
            count = original.read(buffer);
          } catch (IOException failure) {
            throw source ? CameraDocumentSource.originalReadFailure(failure) : failure;
          }
          CameraImportStorage.checkCancellation(stopped);
          if (count < 0) break;
          if (count == 0 || count > expected - bytes) throw sizeMismatch(source);
          if (source) metrics.sourceBytes += count;
          else metrics.destinationBytes += count;
          if (output != null) {
            metrics.itemPhase = SdItemFailure.Phase.PREPARE;
            output.write(buffer, 0, count);
            metrics.itemPhase = SdItemFailure.Phase.VIDEO_COPY;
          }
          digest.update(buffer, 0, count);
          bytes += count;
          progress.advance(count);
          metrics.advanced();
        }
        if (bytes != expected) throw sizeMismatch(source);
        return digest.digest();
      }
    }
  }

  private static IOException sizeMismatch(boolean source) {
    if (source)
      return new CameraDocumentSource.OriginalAccessException(
          CameraDocumentSource.OriginalAccessException.Reason.LENGTH);
    return new IOException("Saved SD video size changed");
  }

  private InputStream openOriginal(Uri uri) throws IOException {
    if (Build.VERSION.SDK_INT < 31 || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()))
      return resolver.openInputStream(uri);
    Bundle options = new Bundle();
    options.putBoolean(MediaStore.EXTRA_ACCEPT_ORIGINAL_MEDIA_FORMAT, true);
    AssetFileDescriptor asset = resolver.openTypedAssetFileDescriptor(uri, "*/*", options);
    if (asset == null) throw new IOException("SD video stream unavailable");
    try {
      return asset.createInputStream();
    } catch (IOException | RuntimeException failure) {
      try {
        asset.close();
      } catch (IOException cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  private record Row(long id, long bytes, long added, long modified) {
    static Row from(Cursor cursor) throws IOException {
      if (cursor.isNull(0) || cursor.isNull(2) || cursor.isNull(3))
        throw new IOException("SD video row identity is unavailable");
      return new Row(cursor.getLong(0), cursor.getLong(1), cursor.getLong(2), cursor.getLong(3));
    }
  }
}
