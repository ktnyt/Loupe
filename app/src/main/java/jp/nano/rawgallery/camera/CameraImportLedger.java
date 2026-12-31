package jp.nano.rawgallery.camera;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.io.IOException;
import java.util.*;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Verified original contents, per-source receipts, and the recoverable MediaStore publication
 * journal. Legacy camera-import-history.db is intentionally preserved as unverified historical
 * evidence.
 */
public final class CameraImportLedger extends SQLiteOpenHelper {
  private static volatile CameraImportLedger instance;

  public static CameraImportLedger get(Context context) {
    if (instance == null)
      synchronized (CameraImportLedger.class) {
        if (instance == null)
          instance =
              new CameraImportLedger(context.getApplicationContext(), "camera-content-history.db");
      }
    return instance;
  }

  public CameraImportLedger(Context context, String name) {
    super(context, name, null, 7);
    setWriteAheadLoggingEnabled(true);
  }

  @Override
  public void onConfigure(SQLiteDatabase db) {
    db.setForeignKeyConstraintsEnabled(true);
  }

  @Override
  public void onCreate(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE contents (source_sha TEXT PRIMARY KEY,source_bytes INTEGER NOT NULL,stored_sha TEXT NOT NULL,stored_bytes INTEGER NOT NULL,dest_uri TEXT NOT NULL,kind TEXT NOT NULL,capture_group TEXT NOT NULL,created_at INTEGER NOT NULL)");
    db.execSQL(
        "CREATE TABLE receipts (source_key TEXT PRIMARY KEY,source_id TEXT NOT NULL,relative_path TEXT NOT NULL,source_bytes INTEGER NOT NULL,source_stamp TEXT NOT NULL,capture_seconds INTEGER NOT NULL,source_sha TEXT NOT NULL REFERENCES contents(source_sha),created_at INTEGER NOT NULL)");
    db.execSQL("CREATE INDEX receipts_source ON receipts(source_id)");
    db.execSQL("CREATE INDEX contents_capture ON contents(capture_group)");
    db.execSQL(
        "CREATE TABLE pending (token TEXT PRIMARY KEY,source_id TEXT NOT NULL,relative_path TEXT NOT NULL,source_bytes INTEGER NOT NULL,source_stamp TEXT NOT NULL,capture_seconds INTEGER NOT NULL,source_sha TEXT NOT NULL UNIQUE,stored_sha TEXT NOT NULL,stored_bytes INTEGER NOT NULL,kind TEXT NOT NULL,capture_group TEXT NOT NULL,pending_name TEXT NOT NULL,final_name TEXT NOT NULL,relative_folder TEXT NOT NULL,target_uri TEXT,ready INTEGER NOT NULL DEFAULT 0,created_at INTEGER NOT NULL,volume TEXT NOT NULL,replacement_witness TEXT)");
    indexContent(db);
    createSdRevisions(db);
    createStagedTransfers(db);
  }

  @Override
  public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    if (oldVersion < 7) indexContent(db);
    if (oldVersion < 2) {
      // Version 1 always inserted via the primary external collection.
      db.execSQL("ALTER TABLE pending ADD COLUMN volume TEXT NOT NULL DEFAULT 'external_primary'");
    }
    if (oldVersion < 3) db.execSQL("ALTER TABLE pending ADD COLUMN replacement_witness TEXT");
    if (oldVersion < 4) createSdRevisions(db);
    if (oldVersion < 5) createStagedTransfers(db);
    else if (oldVersion < 6) {
      db.execSQL("ALTER TABLE staged_transfers ADD COLUMN source_path TEXT");
      db.execSQL("CREATE INDEX staged_source_path ON staged_transfers(source_path)");
    }
  }

  private static void indexContent(SQLiteDatabase db) {
    db.execSQL("CREATE INDEX IF NOT EXISTS contents_destination ON contents(dest_uri)");
    db.execSQL("CREATE INDEX IF NOT EXISTS contents_bytes ON contents(stored_bytes)");
    db.execSQL("CREATE INDEX IF NOT EXISTS receipts_digest ON receipts(source_sha,source_bytes)");
  }

  private static void createStagedTransfers(SQLiteDatabase db) {
    db.execSQL("ALTER TABLE pending ADD COLUMN staged_volume TEXT");
    db.execSQL("ALTER TABLE pending ADD COLUMN staged_source_volume TEXT");
    db.execSQL("ALTER TABLE pending ADD COLUMN staged_revision TEXT");
    db.execSQL(
        "CREATE TABLE staged_transfers (id TEXT PRIMARY KEY,source_key TEXT NOT NULL,"
            + "source_sha TEXT NOT NULL,source_uri TEXT NOT NULL UNIQUE,stored_sha TEXT NOT NULL,"
            + "bytes INTEGER NOT NULL,volume TEXT NOT NULL,sd_volume TEXT,"
            + "epoch TEXT NOT NULL,generation_added INTEGER NOT NULL,"
            + "generation_modified INTEGER NOT NULL,source_path TEXT)");
    db.execSQL("CREATE INDEX staged_source_path ON staged_transfers(source_path)");
    db.execSQL("CREATE TABLE staged_transfer_summary (moved INTEGER NOT NULL)");
    db.execSQL("INSERT INTO staged_transfer_summary VALUES(0)");
  }

  record StagingTarget(String volume, String sourceVolume) {
    StagingTarget {
      if (volume == null
          || !volume.matches("[a-z0-9][a-z0-9-]{0,63}")
          || volume.equals("external")
          || volume.equals("internal")
          || volume.equals(sourceVolume))
        throw new IllegalArgumentException("Invalid staged destination");
    }
  }

  record PublicationRevision(String epoch, long added, long modified) {
    PublicationRevision {
      if (epoch == null || epoch.isEmpty() || added < 0 || modified < added)
        throw new IllegalArgumentException("Invalid publication revision");
    }

    String encode() {
      return added + "\n" + modified + "\n" + epoch;
    }

    static PublicationRevision decode(String encoded) {
      if (encoded == null) return null;
      String[] parts = encoded.split("\n", 3);
      return new PublicationRevision(parts[2], Long.parseLong(parts[0]), Long.parseLong(parts[1]));
    }

    boolean sameBirth(PublicationRevision current) {
      return current != null && added == current.added && epoch.equals(current.epoch);
    }
  }

  public record StagedTransfer(
      String id,
      String sourceKey,
      String sourceSha,
      String sourceUri,
      String storedSha,
      long bytes,
      String volume,
      String sourceVolume,
      String epoch,
      long added,
      long modified)
      implements StagedTransferBinding {}

  public record StagedCounts(int pending, int moved) {}

  private static void createSdRevisions(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE sd_saved_revisions (source_sha TEXT PRIMARY KEY NOT NULL REFERENCES contents(source_sha)"
            + " ON DELETE CASCADE, dest_uri TEXT NOT NULL, stored_sha TEXT NOT NULL, stored_bytes INTEGER NOT NULL,"
            + " epoch TEXT NOT NULL, generation_added INTEGER NOT NULL, generation_modified INTEGER NOT NULL)");
    db.execSQL(
        "CREATE TRIGGER invalidate_sd_saved_revision AFTER UPDATE OF dest_uri,stored_sha,stored_bytes ON contents"
            + " WHEN OLD.dest_uri<>NEW.dest_uri OR OLD.stored_sha<>NEW.stored_sha OR OLD.stored_bytes<>NEW.stored_bytes"
            + " BEGIN DELETE FROM sd_saved_revisions WHERE source_sha=OLD.source_sha; END");
  }

  public record Published(String uri, long bytes, String epoch, long added, long modified) {}

  /** Only byte-verified published revisions, never a match by destination or size alone. */
  public synchronized Map<Published, String> publishedDigests() {
    var digests = new HashMap<Published, String>();
    try (var rows =
        getReadableDatabase()
            .rawQuery(
                "SELECT dest_uri,stored_bytes,epoch,generation_added,generation_modified,stored_sha FROM sd_saved_revisions"
                    + " UNION ALL SELECT source_uri,bytes,epoch,generation_added,generation_modified,stored_sha FROM staged_transfers",
                null)) {
      while (rows.moveToNext()) {
        var rev =
            new Published(
                rows.getString(0),
                rows.getLong(1),
                rows.getString(2),
                rows.getLong(3),
                rows.getLong(4));
        digests.merge(rev, rows.getString(5), (a, b) -> a.equals(b) ? a : "");
      }
    }
    return digests;
  }

  synchronized SdSavedPhotoRevision sdRevision(String sourceSha) {
    try (Cursor row =
        getReadableDatabase()
            .rawQuery(
                "SELECT dest_uri,stored_sha,stored_bytes,epoch,"
                    + "generation_added,generation_modified FROM sd_saved_revisions WHERE source_sha=?",
                new String[] {sourceSha})) {
      return row.moveToFirst()
          ? new SdSavedPhotoRevision(
              row.getString(0),
              row.getString(1),
              row.getLong(2),
              row.getString(3),
              row.getLong(4),
              row.getLong(5))
          : null;
    }
  }

  /** The caller has just hashed this exact published revision with the SD grant still active. */
  synchronized void rememberSdRevision(Content expected, SdSavedPhotoRevision proof) {
    if (!proof.matchesContent(expected))
      throw new IllegalArgumentException("Saved revision differs from content");
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      if (expected.sameRow(find(expected.sourceSha, expected.sourceBytes))) {
        ContentValues values = new ContentValues();
        values.put("source_sha", expected.sourceSha);
        values.put("dest_uri", proof.uri());
        values.put("stored_sha", proof.storedSha());
        values.put("stored_bytes", proof.storedBytes());
        values.put("epoch", proof.epoch());
        values.put("generation_added", proof.generationAdded());
        values.put("generation_modified", proof.generationModified());
        if (db.insertWithOnConflict(
                "sd_saved_revisions", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            < 0) throw new IllegalStateException("Saved revision could not be recorded");
      }
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  synchronized void forgetSdRevision(Content content) {
    getWritableDatabase()
        .delete(
            "sd_saved_revisions",
            "source_sha=? AND dest_uri=? AND stored_sha=? AND stored_bytes=?",
            new String[] {
              content.sourceSha, content.uri, content.storedSha, Long.toString(content.storedBytes)
            });
  }

  public static final class Content {
    public final String sourceSha, storedSha, uri, kind, captureGroup;
    public final long sourceBytes, storedBytes;
    final long createdAt;

    boolean preservesOriginalBytes() {
      return CameraImportStorage.sameContent(sourceBytes, sourceSha, storedBytes, storedSha);
    }

    boolean preservesRequiredOriginal(CameraImportFile source) {
      return !MediaTypes.INSTANCE.isOri(source.name) || preservesOriginalBytes();
    }

    Content(Cursor c) {
      sourceSha = c.getString(0);
      sourceBytes = c.getLong(1);
      storedSha = c.getString(2);
      storedBytes = c.getLong(3);
      uri = c.getString(4);
      kind = c.getString(5);
      captureGroup = c.getString(6);
      createdAt = c.getLong(7);
    }

    Content(String witness) {
      try {
        JSONObject value = new JSONObject(witness);
        sourceSha = value.getString("source_sha");
        sourceBytes = value.getLong("source_bytes");
        storedSha = value.getString("stored_sha");
        storedBytes = value.getLong("stored_bytes");
        uri = value.getString("dest_uri");
        kind = value.getString("kind");
        captureGroup = value.getString("capture_group");
        createdAt = value.getLong("created_at");
      } catch (JSONException failure) {
        throw new IllegalStateException("Invalid replacement witness");
      }
    }

    String encodeWitness() {
      try {
        return new JSONObject()
            .put("source_sha", sourceSha)
            .put("source_bytes", sourceBytes)
            .put("stored_sha", storedSha)
            .put("stored_bytes", storedBytes)
            .put("dest_uri", uri)
            .put("kind", kind)
            .put("capture_group", captureGroup)
            .put("created_at", createdAt)
            .toString();
      } catch (JSONException failure) {
        throw new IllegalStateException("Could not record replacement witness");
      }
    }

    boolean sameRow(Content other) {
      return other != null
          && sourceSha.equals(other.sourceSha)
          && sourceBytes == other.sourceBytes
          && storedSha.equals(other.storedSha)
          && storedBytes == other.storedBytes
          && uri.equals(other.uri)
          && kind.equals(other.kind)
          && captureGroup.equals(other.captureGroup)
          && createdAt == other.createdAt;
    }
  }

  public static final class Pending {
    public final String token,
        sourceSha,
        storedSha,
        kind,
        captureGroup,
        pendingName,
        finalName,
        relativeFolder,
        uri,
        volume;
    public final CameraImportFile source;
    public final long storedBytes;
    public final boolean ready;
    final Content replacement;
    final StagingTarget stagingTarget;
    final PublicationRevision stagingRevision;

    Pending(Cursor c) {
      token = c.getString(0);
      source =
          new CameraImportFile(
              c.getString(1), c.getString(2), c.getLong(3), c.getString(4), c.getLong(5));
      sourceSha = c.getString(6);
      storedSha = c.getString(7);
      storedBytes = c.getLong(8);
      kind = c.getString(9);
      captureGroup = c.getString(10);
      pendingName = c.getString(11);
      finalName = c.getString(12);
      relativeFolder = c.getString(13);
      uri = c.isNull(14) ? null : c.getString(14);
      ready = c.getInt(15) != 0;
      volume = c.getString(16);
      replacement = c.isNull(17) ? null : new Content(c.getString(17));
      stagingTarget = c.isNull(18) ? null : new StagingTarget(c.getString(18), c.getString(19));
      stagingRevision = PublicationRevision.decode(c.getString(20));
    }
  }

  private static final String CONTENT_FIELDS =
      "source_sha,source_bytes,stored_sha,stored_bytes,dest_uri,kind,capture_group,created_at";
  private static final String PENDING_FIELDS =
      "token,source_id,relative_path,source_bytes,source_stamp,capture_seconds,source_sha,stored_sha,stored_bytes,kind,capture_group,pending_name,final_name,relative_folder,target_uri,ready,volume,replacement_witness,staged_volume,staged_source_volume,staged_revision";

  private static void hash(String value) {
    if (value == null || !value.matches("[0-9a-f]{64}"))
      throw new IllegalArgumentException("Invalid content fingerprint");
  }

  public synchronized Content known(CameraImportFile source) {
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                "SELECT "
                    + CONTENT_FIELDS
                    + " FROM contents WHERE source_sha=(SELECT source_sha FROM receipts WHERE source_key=?)",
                new String[] {source.sourceKey()})) {
      if (!c.moveToFirst()) return null;
      Content out = new Content(c);
      if (out.sourceBytes != source.bytes) throw new IllegalStateException("Receipt size mismatch");
      return out;
    }
  }

  /** One read-only snapshot for an SD run; no legacy evidence is adopted here. */
  public synchronized Map<String, Content> sourceSnapshot(String sourceId) {
    Map<String, Content> out = new HashMap<>();
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                "SELECT c.source_sha,c.source_bytes,c.stored_sha,c.stored_bytes,c.dest_uri,c.kind,c.capture_group,c.created_at,r.source_key FROM receipts r JOIN contents c ON r.source_sha=c.source_sha WHERE r.source_id=?",
                new String[] {sourceId})) {
      while (c.moveToNext()) out.put(c.getString(8), new Content(c));
    }
    return out;
  }

  synchronized boolean hasVideoOfSize(long bytes) {
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                "SELECT 1 FROM contents WHERE kind='VIDEO' AND source_bytes=? LIMIT 1",
                new String[] {Long.toString(bytes)})) {
      return c.moveToFirst();
    }
  }

  public synchronized Content find(String sourceSha, long sourceBytes) {
    hash(sourceSha);
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                "SELECT " + CONTENT_FIELDS + " FROM contents WHERE source_sha=?",
                new String[] {sourceSha})) {
      if (!c.moveToFirst()) return null;
      Content out = new Content(c);
      if (out.sourceBytes != sourceBytes)
        throw new IllegalStateException("Original fingerprint size mismatch");
      return out;
    }
  }

  private void receipt(SQLiteDatabase db, CameraImportFile source, String sourceSha) {
    ContentValues v = new ContentValues();
    v.put("source_key", source.sourceKey());
    v.put("source_id", source.sourceId);
    v.put("relative_path", source.relativePath);
    v.put("source_bytes", source.bytes);
    v.put("source_stamp", source.sourceStamp);
    v.put("capture_seconds", source.captureSeconds);
    v.put("source_sha", sourceSha);
    v.put("created_at", System.currentTimeMillis());
    if (db.insertWithOnConflict("receipts", null, v, SQLiteDatabase.CONFLICT_REPLACE) < 0)
      throw new IllegalStateException("Receipt could not be saved");
  }

  /** Bind an additional transport only after its complete original was hashed. */
  public synchronized void bind(CameraImportFile source, Content content) {
    if (source.bytes != content.sourceBytes)
      throw new IllegalArgumentException("Original size mismatch");
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      receipt(db, source, content.sourceSha);
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  private void content(
      SQLiteDatabase db,
      CameraImportFile source,
      String raw,
      String stored,
      long storedBytes,
      String uri,
      String kind,
      String group) {
    hash(raw);
    hash(stored);
    if (storedBytes <= 0 || uri == null || !uri.startsWith("content://media/"))
      throw new IllegalArgumentException("Invalid saved content");
    ContentValues v = new ContentValues();
    v.put("source_sha", raw);
    v.put("source_bytes", source.bytes);
    v.put("stored_sha", stored);
    v.put("stored_bytes", storedBytes);
    v.put("dest_uri", uri);
    v.put("kind", kind);
    v.put("capture_group", group);
    v.put("created_at", System.currentTimeMillis());
    db.insertWithOnConflict("contents", null, v, SQLiteDatabase.CONFLICT_IGNORE);
    try (Cursor c =
        db.rawQuery("SELECT source_bytes FROM contents WHERE source_sha=?", new String[] {raw})) {
      if (!c.moveToFirst() || c.getLong(0) != source.bytes)
        throw new IllegalStateException("Original record collision");
    }
    receipt(db, source, raw);
  }

  private void saveVerified(
      SQLiteDatabase db,
      CameraImportFile source,
      String raw,
      String stored,
      long storedBytes,
      String uri,
      String kind,
      String group,
      Content missing) {
    if (missing == null) {
      Content current = find(raw, source.bytes);
      if (current != null
          && (!current.uri.equals(uri)
              || !current.storedSha.equals(stored)
              || current.storedBytes != storedBytes))
        throw new IllegalStateException("Saved photo changed before commit");
      if (current == null) {
        content(db, source, raw, stored, storedBytes, uri, kind, group);
        return;
      }
    } else {
      if (hasStagedContent(db, raw))
        throw new IllegalStateException("A staged transfer already owns the saved content");
      hash(raw);
      hash(stored);
      if (!raw.equals(missing.sourceSha)
          || source.bytes != missing.sourceBytes
          || storedBytes <= 0
          || uri == null
          || !uri.startsWith("content://media/"))
        throw new IllegalArgumentException("Invalid verified replacement");
      // Update only the saved location/bytes. The original row, capture group, timestamps,
      // and all transport receipts keep their identities and foreign key.
      ContentValues values = new ContentValues();
      values.put("dest_uri", uri);
      values.put("stored_sha", stored);
      values.put("stored_bytes", storedBytes);
      if (db.update(
              "contents",
              values,
              "source_sha=? AND source_bytes=? AND dest_uri=? AND stored_sha=?"
                  + " AND stored_bytes=? AND kind=? AND capture_group=? AND created_at=?",
              new String[] {
                missing.sourceSha,
                Long.toString(missing.sourceBytes),
                missing.uri,
                missing.storedSha,
                Long.toString(missing.storedBytes),
                missing.kind,
                missing.captureGroup,
                Long.toString(missing.createdAt)
              })
          != 1) throw new IllegalStateException("Saved photo changed before replacement");
    }
    try (Cursor row =
        db.rawQuery(
            "SELECT source_sha FROM receipts WHERE source_key=?",
            new String[] {source.sourceKey()})) {
      if (row.moveToFirst() && raw.equals(row.getString(0))) return;
    }
    receipt(db, source, raw);
  }

  /**
   * Import legacy MediaStore evidence only after full-byte (or narrowly normalized EXIF)
   * verification.
   */
  public synchronized Content adopt(
      CameraImportFile source,
      String raw,
      String stored,
      long storedBytes,
      String uri,
      String kind,
      String group) {
    return adopt(source, raw, stored, storedBytes, uri, kind, group, null);
  }

  synchronized Content adopt(
      CameraImportFile source,
      String raw,
      String stored,
      long storedBytes,
      String uri,
      String kind,
      String group,
      Content missing) {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      saveVerified(db, source, raw, stored, storedBytes, uri, kind, group, missing);
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
    return find(raw, source.bytes);
  }

  public synchronized Pending allocate(
      CameraImportFile source,
      String raw,
      String stored,
      long storedBytes,
      String finalName,
      String folder,
      String kind,
      String group,
      String volume) {
    return allocate(source, raw, stored, storedBytes, finalName, folder, kind, group, volume, null);
  }

  synchronized Pending allocate(
      CameraImportFile source,
      String raw,
      String stored,
      long storedBytes,
      String finalName,
      String folder,
      String kind,
      String group,
      String volume,
      Content replacement) {
    return allocate(
        source,
        raw,
        stored,
        storedBytes,
        finalName,
        folder,
        kind,
        group,
        volume,
        replacement,
        null);
  }

  synchronized Pending allocate(
      CameraImportFile source,
      String raw,
      String stored,
      long storedBytes,
      String finalName,
      String folder,
      String kind,
      String group,
      String volume,
      Content replacement,
      StagingTarget stagingTarget) {
    hash(raw);
    hash(stored);
    if (storedBytes <= 0
        || !folder.startsWith("Pictures/CameraSync/")
        || folder.contains("..")
        || finalName.contains("/")
        || finalName.contains("\\"))
      throw new IllegalArgumentException("Invalid publication target");
    if (replacement != null
        && (!raw.equals(replacement.sourceSha) || source.bytes != replacement.sourceBytes))
      throw new IllegalArgumentException("Invalid replacement witness");
    String token = UUID.randomUUID().toString();
    String ext =
        MediaTypes.INSTANCE.isOri(source.name)
            ? ".orf"
            : source.name.substring(source.name.lastIndexOf('.'));
    ContentValues v = new ContentValues();
    v.put("token", token);
    v.put("source_id", source.sourceId);
    v.put("relative_path", source.relativePath);
    v.put("source_bytes", source.bytes);
    v.put("source_stamp", source.sourceStamp);
    v.put("capture_seconds", source.captureSeconds);
    v.put("source_sha", raw);
    v.put("stored_sha", stored);
    v.put("stored_bytes", storedBytes);
    v.put("kind", kind);
    v.put("capture_group", group);
    v.put("volume", volume);
    v.put("pending_name", "__loupe_" + token + ext);
    v.put("final_name", finalName);
    v.put("relative_folder", folder);
    v.put("created_at", System.currentTimeMillis());
    if (replacement != null) v.put("replacement_witness", replacement.encodeWitness());
    if (stagingTarget != null) {
      if (!"external_primary".equals(volume))
        throw new IllegalArgumentException("Staged publication must be internal");
      v.put("staged_volume", stagingTarget.volume());
      v.put("staged_source_volume", stagingTarget.sourceVolume());
    }
    getWritableDatabase().insertOrThrow("pending", null, v);
    return pending(token);
  }

  public synchronized void attach(String token, String uri) {
    if (uri == null || !uri.startsWith("content://media/"))
      throw new IllegalArgumentException("Invalid pending URI");
    ContentValues v = new ContentValues();
    v.put("target_uri", uri);
    if (getWritableDatabase().update("pending", v, "token=? AND ready=0", new String[] {token})
        != 1) throw new IllegalStateException("Missing publication journal");
  }

  public synchronized void ready(String token) {
    ready(token, null);
  }

  synchronized void ready(String token, PublicationRevision revision) {
    ContentValues v = new ContentValues();
    v.put("ready", 1);
    if (revision != null) v.put("staged_revision", revision.encode());
    if (getWritableDatabase()
            .update("pending", v, "token=? AND target_uri IS NOT NULL", new String[] {token})
        != 1) throw new IllegalStateException("Missing verified publication");
  }

  /** Re-pin only the already authorized ORI original, and only against its old durable pin. */
  synchronized boolean refreshReadyOri(Pending expected, PublicationRevision observed) {
    if (!expected.ready
        || !MediaTypes.INSTANCE.isOri(expected.source.name)
        || !OriMediaStore.filesUri(expected.uri)
        || expected.stagingRevision == null
        || !expected.stagingRevision.sameBirth(observed)
        || expected.stagingRevision.modified() >= observed.modified()
        || !expected.sourceSha.equals(expected.storedSha)
        || expected.source.bytes != expected.storedBytes) return false;
    ContentValues values = new ContentValues();
    values.put("staged_revision", observed.encode());
    return getWritableDatabase()
            .update(
                "pending",
                values,
                "ready=1 AND token=? AND target_uri=? AND staged_revision=?"
                    + " AND source_sha=? AND source_bytes=? AND stored_sha=? AND stored_bytes=?"
                    + " AND pending_name=? AND final_name=? AND relative_folder=? AND capture_seconds=? AND volume=?",
                new String[] {
                  expected.token,
                  expected.uri,
                  expected.stagingRevision.encode(),
                  expected.sourceSha,
                  Long.toString(expected.source.bytes),
                  expected.storedSha,
                  Long.toString(expected.storedBytes),
                  expected.pendingName,
                  expected.finalName,
                  expected.relativeFolder,
                  Long.toString(expected.source.captureSeconds),
                  expected.volume
                })
        == 1;
  }

  public synchronized Pending pending(String token) {
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                "SELECT " + PENDING_FIELDS + " FROM pending WHERE token=?", new String[] {token})) {
      if (!c.moveToFirst()) return null;
      return new Pending(c);
    }
  }

  public synchronized List<Pending> pending() {
    List<Pending> out = new ArrayList<>();
    try (Cursor c =
        getReadableDatabase()
            .rawQuery("SELECT " + PENDING_FIELDS + " FROM pending ORDER BY created_at", null)) {
      if (c.getCount() > 1024)
        throw new IllegalStateException("Excessive publication recovery records");
      while (c.moveToNext()) out.add(new Pending(c));
    }
    return out;
  }

  /**
   * The caller first verifies that this owned URI is published with exactly the journaled bytes.
   */
  public synchronized void commit(String token) {
    commit(token, null, null);
  }

  synchronized void commit(String token, PublicationRevision published, String publishedPath) {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      Pending p = pending(token);
      if (p == null || !p.ready || p.uri == null)
        throw new IllegalStateException("Publication is not verified");
      saveVerified(
          db,
          p.source,
          p.sourceSha,
          p.storedSha,
          p.storedBytes,
          p.uri,
          p.kind,
          p.captureGroup,
          p.replacement);
      if (p.stagingTarget != null) enqueueStaged(db, p, published, publishedPath);
      db.delete("pending", "token=?", new String[] {token});
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  private static void enqueueStaged(
      SQLiteDatabase db, Pending p, PublicationRevision published, String publishedPath) {
    if (p.stagingRevision == null
        || !p.stagingRevision.sameBirth(published)
        || publishedPath == null
        || publishedPath.lastIndexOf('/') != p.relativeFolder.length() - 1
        || !publishedPath.startsWith(p.relativeFolder)
        || publishedPath.length() <= p.relativeFolder.length())
      throw new IllegalStateException("Staged publication revision changed");
    if (DatabaseUtils.queryNumEntries(db, "staged_transfers") == 0)
      db.execSQL("UPDATE staged_transfer_summary SET moved=0");
    ContentValues values = new ContentValues();
    values.put("id", p.token);
    values.put("source_key", p.source.sourceKey());
    values.put("source_sha", p.sourceSha);
    values.put("source_uri", p.uri);
    values.put("source_path", publishedPath);
    values.put("stored_sha", p.storedSha);
    values.put("bytes", p.storedBytes);
    values.put("volume", p.stagingTarget.volume());
    values.put("sd_volume", p.stagingTarget.sourceVolume());
    values.put("epoch", published.epoch());
    values.put("generation_added", published.added());
    values.put("generation_modified", published.modified());
    db.insertOrThrow("staged_transfers", null, values);
  }

  public synchronized StagedCounts stagedCounts() {
    try (Cursor row =
        getReadableDatabase()
            .rawQuery(
                "SELECT (SELECT COUNT(*) FROM staged_transfers), moved FROM staged_transfer_summary",
                null)) {
      if (!row.moveToFirst()) throw new IllegalStateException("Missing staged transfer summary");
      return new StagedCounts(row.getInt(0), row.getInt(1));
    }
  }

  private static final String STAGED_FIELDS =
      "id,source_key,source_sha,source_uri,stored_sha,bytes,volume,sd_volume,epoch,"
          + "generation_added,generation_modified";

  private static StagedTransfer stagedTransfer(Cursor row) {
    return new StagedTransfer(
        row.getString(0),
        row.getString(1),
        row.getString(2),
        row.getString(3),
        row.getString(4),
        row.getLong(5),
        row.getString(6),
        row.getString(7),
        row.getString(8),
        row.getLong(9),
        row.getLong(10));
  }

  public synchronized List<StagedTransfer> stagedTransfers() {
    List<StagedTransfer> transfers = new ArrayList<>();
    try (Cursor row =
        getReadableDatabase()
            .rawQuery("SELECT " + STAGED_FIELDS + " FROM staged_transfers ORDER BY rowid", null)) {
      while (row.moveToNext()) transfers.add(stagedTransfer(row));
    }
    return transfers;
  }

  public record StagedPublication(String uri, String epoch, long added, long bytes) {}

  /** Includes the publication interval in which the row can be visible before enqueue commits. */
  public record StagedReadSource(StagedTransfer committed, List<StagedPublication> publishing) {}

  public synchronized StagedReadSource stagedReadSource(String canonicalUri, String managedPath)
      throws IOException {
    boolean byPath = canonicalUri == null;
    String folder = byPath ? managedPath.substring(0, managedPath.lastIndexOf('/') + 1) : null;
    try (Cursor row =
        getReadableDatabase()
            .rawQuery(
                "SELECT "
                    + STAGED_FIELDS
                    + ", 1,NULL,NULL,NULL FROM staged_transfers WHERE "
                    + (byPath ? "source_path=?" : "source_uri=?")
                    + " UNION ALL SELECT NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,0,"
                    + "target_uri,staged_revision,stored_bytes FROM pending WHERE staged_volume IS NOT NULL AND "
                    + (byPath
                        ? "relative_folder=? AND ready=1 AND target_uri IS NOT NULL"
                        : "target_uri=?"),
                new String[] {
                  byPath ? managedPath : canonicalUri, byPath ? folder : canonicalUri
                })) {
      StagedTransfer committed = null;
      List<StagedPublication> publishing = new ArrayList<>();
      while (row.moveToNext()) {
        if (row.getInt(11) == 1) {
          if (committed != null) throw new IOException("取り込み元の保存記録を一意に確認できません。");
          committed = stagedTransfer(row);
        } else {
          if (!byPath) return new StagedReadSource(null, List.of());
          var birth = PublicationRevision.decode(row.getString(13));
          if (birth == null) return new StagedReadSource(null, List.of());
          publishing.add(
              new StagedPublication(
                  row.getString(12), birth.epoch(), birth.added(), row.getLong(14)));
        }
      }
      if (committed == null && publishing.isEmpty()) {
        // Older pre-release entries had no durable SAF pathname.
        if (byPath
            && DatabaseUtils.queryNumEntries(
                    getReadableDatabase(), "staged_transfers", "source_path IS NULL")
                != 0) return new StagedReadSource(null, List.of());
        return null;
      }
      return new StagedReadSource(committed, List.copyOf(publishing));
    }
  }

  void requireNoStagedTransfer(String sourceSha) throws SavedPhotoConflict {
    if (hasStagedContent(sourceSha)) throw SavedPhotoConflict.transferExists();
  }

  synchronized boolean hasStagedContent(String raw) {
    return hasStagedContent(getReadableDatabase(), raw);
  }

  private static boolean hasStagedContent(SQLiteDatabase db, String raw) {
    return DatabaseUtils.queryNumEntries(db, "staged_transfers", "source_sha=?", new String[] {raw})
        != 0;
  }

  public synchronized boolean hasStagedPublication() {
    return DatabaseUtils.queryNumEntries(
            getReadableDatabase(), "pending", "staged_volume IS NOT NULL")
        != 0;
  }

  /** Read both gallery representations of queued files without one query per photo. */
  public synchronized Set<String> stagedPhotoLocations() {
    var locations = new HashSet<String>();
    try (var rows =
        getReadableDatabase()
            .rawQuery(
                "SELECT source_uri,source_path FROM staged_transfers "
                    + "UNION ALL SELECT dest_uri,NULL FROM contents JOIN staged_transfers USING(source_sha) "
                    + "UNION ALL SELECT target_uri,NULL FROM pending WHERE staged_volume IS NOT NULL",
                null)) {
      while (rows.moveToNext()) {
        if (!rows.isNull(0)) locations.add(rows.getString(0));
        if (!rows.isNull(1)) locations.add(rows.getString(1));
      }
    }
    return Set.copyOf(locations);
  }

  public synchronized boolean protectsStagedPhoto(String uri) {
    String[] arguments = {uri, uri, uri};
    try (Cursor row =
        getReadableDatabase()
            .rawQuery(
                "SELECT 1 FROM staged_transfers t JOIN contents c ON t.source_sha=c.source_sha "
                    + "WHERE t.source_uri=? OR c.dest_uri=? "
                    + "UNION ALL SELECT 1 FROM pending WHERE staged_volume IS NOT NULL AND target_uri=? LIMIT 1",
                arguments)) {
      return row.moveToFirst();
    }
  }

  private static String stagedReceiptMatch() {
    return "source_sha=? AND stored_sha=? AND stored_bytes=? "
        + "AND EXISTS(SELECT 1 FROM receipts WHERE source_key=? AND source_sha=contents.source_sha)";
  }

  private static String[] stagedReceiptArgs(StagedTransfer transfer, String uri) {
    return new String[] {
      transfer.sourceSha(),
      transfer.storedSha(),
      Long.toString(transfer.bytes()),
      transfer.sourceKey(),
      uri
    };
  }

  public synchronized boolean stagedReceiptAt(StagedTransfer transfer, String uri) {
    return stagedReceiptAt(getReadableDatabase(), transfer, uri);
  }

  private static boolean stagedReceiptAt(SQLiteDatabase db, StagedTransfer transfer, String uri) {
    return DatabaseUtils.queryNumEntries(
            db,
            "contents",
            stagedReceiptMatch() + " AND dest_uri=?",
            stagedReceiptArgs(transfer, uri))
        == 1;
  }

  /** Idempotent only for this receipt and the same destination already proven by PhotoMove. */
  public synchronized boolean relocateStaged(StagedTransfer transfer, String destination) {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      ContentValues values = new ContentValues();
      values.put("dest_uri", destination);
      boolean moved =
          db.update(
                      "contents",
                      values,
                      stagedReceiptMatch() + " AND dest_uri=?",
                      stagedReceiptArgs(transfer, transfer.sourceUri()))
                  == 1
              || stagedReceiptAt(db, transfer, destination);
      db.setTransactionSuccessful();
      return moved;
    } finally {
      db.endTransaction();
    }
  }

  public synchronized void acknowledgeStaged(StagedTransfer transfer) {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      if (db.delete("staged_transfers", "id=?", new String[] {transfer.id()}) == 1)
        db.execSQL("UPDATE staged_transfer_summary SET moved=moved+1");
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  /** Only after the caller has removed an owned, unpublished pending MediaStore row. */
  public synchronized void discard(String token) {
    getWritableDatabase().delete("pending", "token=?", new String[] {token});
  }

  /**
   * Associate JPEG/RAW only through a matching source event or an already verified cross-route
   * receipt.
   */
  public synchronized String captureGroup(CameraImportFile source, String raw, String kind) {
    String path = source.relativePath;
    int dot = path.lastIndexOf('.');
    String stem =
        (dot > path.lastIndexOf('/') ? path.substring(0, dot) : path).toUpperCase(Locale.ROOT);
    if (source.captureSeconds <= 0) return "content:" + raw;
    Set<String> groups = new HashSet<>();
    boolean conflictingKind = false;
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                "SELECT r.relative_path,c.capture_group,c.kind,c.source_sha FROM receipts r JOIN contents c ON r.source_sha=c.source_sha WHERE r.source_id=? AND r.capture_seconds=? AND c.kind<>'VIDEO'",
                new String[] {source.sourceId, Long.toString(source.captureSeconds)})) {
      while (c.moveToNext()) {
        String other = c.getString(0);
        int d = other.lastIndexOf('.');
        String otherStem =
            (d > other.lastIndexOf('/') ? other.substring(0, d) : other).toUpperCase(Locale.ROOT);
        if (!stem.equals(otherStem)) continue;
        groups.add(c.getString(1));
        if (kind.equals(c.getString(2)) && !raw.equals(c.getString(3))) conflictingKind = true;
      }
    }
    if (conflictingKind || groups.size() > 1) return "content:" + raw;
    if (groups.size() == 1) return groups.iterator().next();
    try {
      byte[] bytes =
          java.security.MessageDigest.getInstance("SHA-256")
              .digest(
                  (source.sourceId + "\n" + stem + "\n" + source.captureSeconds)
                      .getBytes(java.nio.charset.StandardCharsets.UTF_8));
      StringBuilder out = new StringBuilder("capture:");
      for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b & 255));
      return out.toString();
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  /** Explicit fixture cleanup. Import replacement must retain the old content and its receipts. */
  public synchronized void forgetMissing(String raw) {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      db.delete("receipts", "source_sha=?", new String[] {raw});
      db.delete("contents", "source_sha=?", new String[] {raw});
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  public synchronized Map<String, String> importDestinations() {
    Map<String, String> out = new LinkedHashMap<>();
    try (Cursor c =
        getReadableDatabase().rawQuery("SELECT dest_uri,stored_sha FROM contents", null)) {
      while (c.moveToNext()) {
        String previous = out.putIfAbsent(c.getString(0), c.getString(1));
        if (previous != null && !previous.equals(c.getString(1))) out.put(c.getString(0), "");
      }
    }
    return out;
  }

  /** Stored file size by destination. A negative value marks conflicting sizes for the same URI. */
  public synchronized Map<String, Long> importStoredSizes() {
    Map<String, Long> sizes = new HashMap<>();
    try (Cursor rows =
        getReadableDatabase()
            .rawQuery(
                "SELECT dest_uri, MIN(stored_bytes), MAX(stored_bytes) FROM contents GROUP BY dest_uri",
                null)) {
      while (rows.moveToNext()) {
        long smallest = rows.getLong(1);
        sizes.put(rows.getString(0), smallest == rows.getLong(2) ? smallest : -1L);
      }
    }
    return sizes;
  }

  /** A unique original fingerprint and capture shared by every receipt for this exact location. */
  public record OriCapture(String sha256, long bytes, long seconds) {}

  public synchronized Map<String, OriCapture> oriCaptures(Collection<String> uris) {
    List<String> exact =
        uris.stream()
            .filter(OriMediaStore::filesUri)
            .distinct()
            .collect(java.util.stream.Collectors.toList());
    Map<String, OriCapture> captures = new HashMap<>();
    SQLiteDatabase db = getReadableDatabase();
    for (int offset = 0; offset < exact.size(); offset += 400) {
      List<String> batch = exact.subList(offset, Math.min(offset + 400, exact.size()));
      String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
      try (Cursor rows =
          db.rawQuery(
              "SELECT c.dest_uri,MIN(c.stored_sha),MIN(c.stored_bytes),MIN(r.capture_seconds)"
                  + " FROM contents c LEFT JOIN receipts r ON c.source_sha=r.source_sha"
                  + " WHERE c.dest_uri IN ("
                  + placeholders
                  + ") GROUP BY c.dest_uri"
                  + " HAVING COUNT(DISTINCT c.source_sha)=1 AND MIN(c.kind)='RAW'"
                  + " AND MIN(c.source_sha)=MIN(c.stored_sha) AND MIN(c.source_bytes)=MIN(c.stored_bytes)"
                  + " AND MIN(r.source_bytes)=MIN(c.stored_bytes) AND MAX(r.source_bytes)=MIN(c.stored_bytes)"
                  + " AND MIN(r.capture_seconds)>0 AND MIN(r.capture_seconds)=MAX(r.capture_seconds)",
              batch.toArray(new String[0]))) {
        while (rows.moveToNext()) {
          String hash = rows.getString(1);
          long bytes = rows.getLong(2);
          long seconds = rows.getLong(3);
          if (hash != null
              && hash.matches("[0-9a-f]{64}")
              && bytes > 0
              && bytes <= CameraImportFile.MAX_BYTES
              && seconds <= Long.MAX_VALUE / 1000)
            captures.put(rows.getString(0), new OriCapture(hash, bytes, seconds));
        }
      }
    }
    return captures;
  }

  /** Move only the locations; the contents and per-transport receipts keep their keys. */
  public record MoveReceipt(String name, long bytes, long capture, long sourceModified) {}

  /** Link legacy import records to their original camera metadata, even after EXIF correction. */
  public synchronized Map<String, List<MoveReceipt>> moveReceipts() {
    Map<String, List<MoveReceipt>> out = new HashMap<>();
    try (Cursor rows =
        getReadableDatabase()
            .rawQuery(
                "SELECT c.dest_uri,r.relative_path,r.source_bytes,r.capture_seconds,r.source_id,r.source_stamp "
                    + "FROM contents c JOIN receipts r ON c.source_sha=r.source_sha",
                null)) {
      while (rows.moveToNext()) {
        String relative = rows.getString(1);
        long sourceModified = 0;
        if (rows.getString(4).startsWith("sd-usb:")) {
          try {
            sourceModified = Long.parseLong(rows.getString(5)) / 1000;
          } catch (NumberFormatException ignored) {
            /* Historic or non-numeric source stamp. */
          }
        }
        out.computeIfAbsent(rows.getString(0), ignored -> new ArrayList<>())
            .add(
                new MoveReceipt(
                    relative.substring(relative.lastIndexOf('/') + 1),
                    rows.getLong(2),
                    rows.getLong(3),
                    sourceModified));
      }
    }
    return out;
  }

  /** All immutable columns of a selected content row and its current destination. */
  public record MoveContent(
      String sourceSha,
      long sourceBytes,
      String storedSha,
      long storedBytes,
      String uri,
      String kind,
      String captureGroup,
      long createdAt) {
    MoveContent at(String destination) {
      return new MoveContent(
          sourceSha,
          sourceBytes,
          storedSha,
          storedBytes,
          destination,
          kind,
          captureGroup,
          createdAt);
    }

    public String fingerprint() throws java.io.IOException {
      return jp.nano.rawgallery.PhotoKeyDigest.sha256(
          field(sourceSha)
              + field(storedSha)
              + field(kind)
              + field(captureGroup)
              + sourceBytes
              + "\n"
              + storedBytes
              + "\n"
              + createdAt);
    }

    private static String field(String value) {
      return value.length() + ":" + value;
    }
  }

  public synchronized List<MoveContent> moveContents(String selectedSha, String[] references) {
    return moveContents(getReadableDatabase(), selectedSha, references);
  }

  private static List<MoveContent> moveContents(
      SQLiteDatabase db, String selectedSha, String[] references) {
    List<MoveContent> matches = new ArrayList<>();
    String where =
        selectedSha == null ? "dest_uri IN (?,?,?,?)" : "source_sha=? OR dest_uri IN (?,?,?,?)";
    String[] args =
        selectedSha == null
            ? references
            : new String[] {
              selectedSha, references[0], references[1], references[2], references[3]
            };
    try (Cursor rows =
        db.rawQuery(
            "SELECT " + CONTENT_FIELDS + " FROM contents WHERE " + where + " LIMIT 2", args)) {
      while (rows.moveToNext())
        matches.add(
            new MoveContent(
                rows.getString(0),
                rows.getLong(1),
                rows.getString(2),
                rows.getLong(3),
                rows.getString(4),
                rows.getString(5),
                rows.getString(6),
                rows.getLong(7)));
    }
    return matches;
  }

  public synchronized boolean relocateSelected(
      MoveContent expected, String destination, String[] references) {
    if (references.length != 4
        || !List.of(references).contains(expected.uri())
        || !List.of(references).contains(destination))
      throw new IllegalArgumentException("Move destination must be one of the checked references");
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      if (!moveContents(db, expected.sourceSha(), references).equals(List.of(expected)))
        return false;
      var values = new ContentValues();
      values.put("dest_uri", destination);
      if (db.update(
                  "contents",
                  values,
                  "source_sha=? AND dest_uri=?",
                  new String[] {expected.sourceSha(), expected.uri()})
              != 1
          || !moveContents(db, expected.sourceSha(), references)
              .equals(List.of(expected.at(destination)))) return false;
      db.setTransactionSuccessful();
      return true;
    } finally {
      db.endTransaction();
    }
  }

  public synchronized boolean hasMoveEvidence(String source, String oldAlias, String sha) {
    if (sha == null) return false;
    try (Cursor rows =
        getReadableDatabase()
            .rawQuery(
                "SELECT 1 FROM contents WHERE stored_sha=? AND (dest_uri=? OR dest_uri=?) LIMIT 1",
                new String[] {sha, source, oldAlias == null ? source : oldAlias})) {
      return rows.moveToFirst();
    }
  }

  public synchronized boolean relocate(
      String source, String oldAlias, String destination, String sha) {
    if (sha == null) return false;
    ContentValues values = new ContentValues();
    values.put("dest_uri", destination);
    SQLiteDatabase db = getWritableDatabase();
    db.update(
        "contents",
        values,
        "stored_sha=? AND (dest_uri=? OR dest_uri=?)",
        new String[] {sha, source, oldAlias == null ? source : oldAlias});
    try (Cursor rows =
        db.rawQuery(
            "SELECT 1 FROM contents WHERE stored_sha=? AND dest_uri=? LIMIT 1",
            new String[] {sha, destination})) {
      return rows.moveToFirst();
    }
  }

  public synchronized long contentCount() {
    try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM contents", null)) {
      c.moveToFirst();
      return c.getLong(0);
    }
  }

  public synchronized long receiptCount() {
    try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM receipts", null)) {
      c.moveToFirst();
      return c.getLong(0);
    }
  }
}
