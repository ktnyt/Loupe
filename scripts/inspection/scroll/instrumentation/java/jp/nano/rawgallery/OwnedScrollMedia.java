package jp.nano.rawgallery;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.AtomicFile;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** Creates and removes only the exact rows recorded by this isolated test. */
final class OwnedScrollMedia {
  private static final int COUNT = 4;
  private static final int MAX_JPEG_BYTES = 1_048_576;
  private static final int MAX_LEDGER_BYTES = 8192;
  private static final Pattern SESSION = Pattern.compile("[a-f0-9]{16}");
  private static final Pattern SHA256 = Pattern.compile("[a-f0-9]{64}");
  private static final String[] COLUMNS = {
    MediaStore.MediaColumns._ID,
    MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
    MediaStore.MediaColumns.RELATIVE_PATH,
    MediaStore.MediaColumns.DISPLAY_NAME,
    MediaStore.MediaColumns.SIZE,
    MediaStore.MediaColumns.VOLUME_NAME,
    MediaStore.MediaColumns.IS_PENDING
  };
  private static final Uri IMAGES = MediaStore.Images.Media.getContentUri(PhotoStorage.PRIMARY);
  private final String owner;
  private final String session;
  private final ContentResolver resolver;
  private final AtomicFile ledger;
  private final List<Entry> entries = new ArrayList<>();

  private enum State {
    PLANNED,
    INSERTED,
    DELETING,
    REMOVED
  }

  private static final class Entry {
    final int slot;
    final int size;
    final String sha;
    long id;
    State state = State.PLANNED;

    Entry(int slot, int size, String sha) {
      this.slot = slot;
      this.size = size;
      this.sha = sha;
    }

    Uri uri() {
      return ContentUris.withAppendedId(IMAGES, id);
    }
  }

  OwnedScrollMedia(Context context, String session) {
    check(session != null && SESSION.matcher(session).matches(), "invalid-session");
    this.session = session;
    owner = context.getPackageName();
    resolver = context.getContentResolver();
    ledger = new AtomicFile(new File(context.getFilesDir(), "owned-scroll-media.json"));
  }

  void seed() throws Exception {
    File base = ledger.getBaseFile();
    check(
        !base.exists() && !new File(base + ".new").exists() && !new File(base + ".bak").exists(),
        "ledger-already-exists");
    files(false, false);
    for (int slot = 0; slot < COUNT; slot++) {
      byte[] jpeg = jpeg(slot);
      var entry = new Entry(slot, jpeg.length, hash(jpeg));
      entries.add(entry);
      save();
      ContentValues row = new ContentValues();
      row.put(MediaStore.MediaColumns.DISPLAY_NAME, name(slot));
      row.put(MediaStore.MediaColumns.RELATIVE_PATH, path(slot));
      row.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
      row.put(MediaStore.MediaColumns.DATE_TAKEN, 1_700_000_000_000L + slot * 30_000L);
      row.put(MediaStore.MediaColumns.IS_PENDING, 1);
      Uri inserted = resolver.insert(IMAGES, row);
      check(inserted != null, "insert-failed");
      entry.id = ContentUris.parseId(inserted);
      check(entry.id > 0 && inserted.equals(entry.uri()), "unexpected-insert-uri");
      entry.state = State.INSERTED;
      save();
      check(verify(entry, false) == 1, "missing-pending-row");
      try (var out = resolver.openOutputStream(inserted, "w")) {
        check(out != null, "open-synthetic-output-failed");
        out.write(jpeg);
      }
      check(verify(entry, true) == 1, "synthetic-write-not-confirmed");
      ContentValues publish = new ContentValues();
      publish.put(MediaStore.MediaColumns.IS_PENDING, 0);
      check(resolver.update(inserted, publish, null, null) == 1, "publish-failed");
    }
    files(true, true);
  }

  void load() throws Exception {
    File file = ledger.getBaseFile();
    check(
        file.isFile() && file.length() > 0 && file.length() <= MAX_LEDGER_BYTES,
        "ledger-unavailable");
    var document = new JSONObject(new String(ledger.readFully(), StandardCharsets.UTF_8));
    check(
        document.getInt("version") == 1
            && owner.equals(document.getString("owner"))
            && session.equals(document.getString("session")),
        "ledger-identity-mismatch");
    JSONArray rows = document.getJSONArray("rows");
    check(rows.length() > 0 && rows.length() <= COUNT, "ledger-row-count");
    var ids = new HashSet<Long>();
    for (int i = 0; i < rows.length(); i++) {
      JSONObject row = rows.getJSONObject(i);
      int slot = row.getInt("slot");
      int size = row.getInt("size");
      String sha = row.getString("sha256");
      check(
          slot == i
              && size > 0
              && size <= MAX_JPEG_BYTES
              && SHA256.matcher(sha).matches()
              && path(slot).equals(row.getString("path"))
              && name(slot).equals(row.getString("name")),
          "invalid-ledger-row");
      byte[] expected = jpeg(slot);
      check(size == expected.length && sha.equals(hash(expected)), "unexpected-ledger-content");
      var entry = new Entry(slot, size, sha);
      entry.id = row.getLong("id");
      entry.state = State.valueOf(row.getString("state"));
      if (entry.state == State.PLANNED) {
        check(entry.id == 0 && !row.has("uri"), "invalid-planned-row");
      } else {
        check(
            entry.id > 0
                && ids.add(entry.id)
                && entry.uri().toString().equals(row.getString("uri")),
            "invalid-recorded-uri");
      }
      entries.add(entry);
    }
  }

  private void save() throws Exception {
    var rows = new JSONArray();
    for (Entry item : entries) {
      var row =
          new JSONObject()
              .put("slot", item.slot)
              .put("size", item.size)
              .put("sha256", item.sha)
              .put("path", path(item.slot))
              .put("name", name(item.slot))
              .put("id", item.id)
              .put("state", item.state.name());
      if (item.id != 0) row.put("uri", item.uri().toString());
      rows.put(row);
    }
    byte[] bytes =
        new JSONObject()
            .put("version", 1)
            .put("owner", owner)
            .put("session", session)
            .put("rows", rows)
            .toString()
            .getBytes(StandardCharsets.UTF_8);
    check(bytes.length <= MAX_LEDGER_BYTES, "ledger-size");
    FileOutputStream out = ledger.startWrite();
    try {
      out.write(bytes);
      out.getFD().sync();
      ledger.finishWrite(out);
    } catch (IOException | RuntimeException failed) {
      ledger.failWrite(out);
      throw failed;
    }
    check(Arrays.equals(bytes, ledger.readFully()), "ledger-write-unverified");
  }

  /** Mirror the production Files query while rejecting any returned row outside this fixture. */
  void files(boolean complete, boolean hashRows) throws Exception {
    var expected = new HashSet<Long>();
    for (Entry item : entries) {
      if (complete) check(item.state == State.INSERTED, "fixture-incomplete");
      if (item.state == State.INSERTED || item.state == State.DELETING) expected.add(item.id);
    }
    var patterns = new ArrayList<>(Arrays.asList(RawFormats.patterns()));
    patterns.addAll(Arrays.asList(VideoFormats.patterns()));
    String condition =
        "("
            + String.join(
                " OR ",
                Collections.nCopies(
                    patterns.size(), MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?"))
            + ")";
    var seen = new HashSet<Long>();
    try (Cursor rows =
        resolver.query(
            MediaStore.Files.getContentUri("external"),
            COLUMNS,
            condition,
            patterns.toArray(String[]::new),
            MediaStore.MediaColumns.DATE_MODIFIED + " DESC")) {
      check(rows != null, "files-query-unavailable");
      while (rows.moveToNext()) {
        check(owner.equals(rows.getString(1)), "foreign-or-unknown-files-owner");
        long id = rows.getLong(0);
        check(expected.contains(id) && seen.add(id), "unexpected-files-row");
        Entry item = entries.stream().filter(entry -> entry.id == id).findFirst().orElseThrow();
        metadata(rows, item, true);
        check(rows.getInt(6) == 0, "pending-files-row");
      }
    }
    if (complete) {
      check(entries.size() == COUNT && seen.equals(expected), "files-row-set-mismatch");
    }
    if (hashRows) {
      for (Entry item : entries) check(verify(item, true) == 2, "owned-image-not-published");
    }
  }

  int thumbnails() throws Exception {
    int successful = 0;
    for (Entry item : entries) {
      check(verify(item, true) == 2, "owned-image-not-published");
      // Use the same primary-volume URI form that PhotoRepository uses in its Files scan.
      Uri galleryUri =
          ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), item.id);
      Bitmap thumbnail = resolver.loadThumbnail(galleryUri, new android.util.Size(400, 400), null);
      check(thumbnail != null, "provider-thumbnail-unavailable");
      try {
        check(thumbnail.getWidth() > 0 && thumbnail.getHeight() > 0, "invalid-thumbnail");
        successful++;
      } finally {
        thumbnail.recycle();
      }
    }
    return successful;
  }

  boolean exactlyIndexed(List<PhotoRepository.Photo> photos) {
    var expected = new HashSet<Uri>();
    for (Entry item : entries)
      expected.add(ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), item.id));
    return photos.size() == expected.size()
        && photos.stream().allMatch(photo -> expected.remove(photo.uri));
  }

  void cleanup() throws Exception {
    files(false, false);
    for (Entry item : entries) {
      check(item.state != State.PLANNED, "insert-outcome-unverified");
      if (item.state == State.REMOVED) {
        check(verify(item, false) == 0, "removed-row-reappeared");
        requireFilesAbsent(item.id);
      } else {
        int state = verify(item, true);
        check(state != 0 || item.state == State.DELETING, "recorded-row-missing");
        if (state == 0) requireFilesAbsent(item.id);
      }
    }
    for (Entry item : entries) {
      if (item.state == State.REMOVED) continue;
      int state = verify(item, true);
      check(state != 0 || item.state == State.DELETING, "recorded-row-missing");
      if (state != 0) {
        item.state = State.DELETING;
        save();
        check(verify(item, true) != 0, "owned-row-disappeared-before-delete");
        check(resolver.delete(item.uri(), null, null) == 1, "owned-delete-failed");
      }
      check(verify(item, false) == 0, "owned-row-still-visible");
      requireFilesAbsent(item.id);
      item.state = State.REMOVED;
      save();
    }
    files(false, false);
  }

  @FunctionalInterface
  private interface ItemQuery {
    Cursor query(Uri uri, String[] projection, Bundle arguments);
  }

  private void requireFilesAbsent(long id) {
    requireFilesAbsent(
        id, (uri, projection, arguments) -> resolver.query(uri, projection, arguments, null));
  }

  private static void requireFilesAbsent(long id, ItemQuery query) {
    // An image can survive deletion or interruption under a different name or media type.
    Uri item = ContentUris.withAppendedId(MediaStore.Files.getContentUri(PhotoStorage.PRIMARY), id);
    var arguments = new Bundle();
    arguments.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
    arguments.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
    try (Cursor row = query.query(item, new String[] {MediaStore.MediaColumns._ID}, arguments)) {
      check(row != null, "files-item-query-unavailable");
      check(!row.moveToFirst(), "files-item-survives");
    }
  }

  /** Calibration of the direct check for a survivor omitted by a filename/media-type filter. */
  static void checkCleanupAbsence() {
    long id = 731;
    for (boolean survives : new boolean[] {false, true}) {
      try {
        requireFilesAbsent(
            id,
            (uri, projection, arguments) -> {
              check(
                  uri.equals(Uri.parse("content://media/external_primary/file/731")),
                  "wrong-files-item");
              check(
                  arguments.size() == 2
                      && arguments.getInt(MediaStore.QUERY_ARG_MATCH_PENDING)
                          == MediaStore.MATCH_INCLUDE
                      && arguments.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED)
                          == MediaStore.MATCH_INCLUDE,
                  "filtered-files-item");
              check(
                  Arrays.equals(projection, new String[] {MediaStore.MediaColumns._ID}),
                  "wrong-item-projection");
              var result = new MatrixCursor(projection);
              if (survives) result.addRow(new Object[] {id});
              return result;
            });
        check(!survives, "files-survivor-accepted");
      } catch (Failure refusal) {
        if (!survives || !"files-item-survives".equals(refusal.getMessage())) throw refusal;
      }
    }
  }

  /** 0 absent, 1 pending or 2 published. No content is opened until the exact row is proved. */
  private int verify(Entry item, boolean checkBytes) throws Exception {
    Bundle arguments = new Bundle();
    arguments.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
    int result;
    try (Cursor row = resolver.query(item.uri(), COLUMNS, arguments, null)) {
      check(row != null, "owned-row-query-unavailable");
      if (!row.moveToFirst()) return 0;
      int pending = row.getInt(6);
      metadata(row, item, checkBytes && pending == 0);
      check((pending == 0 || pending == 1) && !row.moveToNext(), "invalid-owned-row");
      result = pending == 1 ? 1 : 2;
    }
    if (checkBytes) {
      try (var input = resolver.openInputStream(item.uri())) {
        check(input != null, "owned-content-unavailable");
        byte[] bytes = input.readNBytes(item.size + 1);
        check(bytes.length == item.size && item.sha.equals(hash(bytes)), "owned-content-mismatch");
      }
    }
    return result;
  }

  private void metadata(Cursor row, Entry item, boolean size) {
    check(
        !row.isNull(0)
            && row.getLong(0) == item.id
            && owner.equals(row.getString(1))
            && path(item.slot).equals(row.getString(2))
            && name(item.slot).equals(row.getString(3))
            && PhotoStorage.PRIMARY.equals(row.getString(5))
            && !row.isNull(6)
            && (!size || (!row.isNull(4) && row.getLong(4) == item.size)),
        "owned-row-metadata-mismatch");
  }

  private String path(int slot) {
    return "Pictures/Loupe319-" + session + "/Set-" + slot + "/";
  }

  private static String name(int slot) {
    return "Synthetic-" + slot + ".jpg";
  }

  private static byte[] jpeg(int slot) {
    Bitmap bitmap = Bitmap.createBitmap(480, 360, Bitmap.Config.ARGB_8888);
    try {
      bitmap.eraseColor(0xff345678 + slot * 0x090705);
      var out = new ByteArrayOutputStream();
      check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out), "jpeg-encoding-failed");
      byte[] bytes = out.toByteArray();
      check(bytes.length > 0 && bytes.length <= MAX_JPEG_BYTES, "jpeg-size");
      return bytes;
    } finally {
      bitmap.recycle();
    }
  }

  private static String hash(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  static void check(boolean ok, String stage) {
    if (!ok) throw new Failure(stage);
  }

  static final class Failure extends RuntimeException {
    Failure(String stage) {
      super(stage);
    }
  }
}
