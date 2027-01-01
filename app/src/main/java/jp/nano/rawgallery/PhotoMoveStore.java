package jp.nano.rawgallery;

import static jp.nano.rawgallery.PhotoMoveState.*;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.net.Uri;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import jp.nano.rawgallery.camera.CameraImportLedger;
import org.json.JSONException;
import org.json.JSONObject;

/** One confirmed batch and stable aliases for photos that have been moved. */
final class PhotoMoveStore extends SQLiteOpenHelper {
  record Item(
      String source,
      String sourceAlias,
      String version,
      String expectedSha,
      String legacyIds,
      long bytes,
      String token,
      String target,
      String sha,
      int stage,
      PhotoIdentity identity,
      ArchiveProof archiveProof,
      CompletedProof sourceProof,
      CompletedProof pendingCompletion,
      TargetPin targetPin,
      DualProof dualProof,
      String sourceEpoch) {
    Item {
      boolean historical = archiveProof != null || sourceProof != null || dualProof != null;
      if (sourceEpoch == null
          ? PhotoMove.legacyFolderVersion(version) && dualProof == null
          : sourceEpoch.isEmpty()
              || sourceProof != null
              || dualProof != null
              || expectedSha != null
              || archiveProof != null && !sourceEpoch.equals(archiveProof.epoch())
              || !PhotoMove.validLegacyFolderSource(source, version, bytes))
        throw new IllegalArgumentException("Invalid legacy move source proof");
      if (archiveProof != null && sourceProof != null
          || pendingCompletion != null && !historical
          || dualProof == null
              && (historical && expectedSha != null
                  || sourceProof != null && sourceProof.contents() != null
                  || pendingCompletion != null && pendingCompletion.contents() != null))
        throw new IllegalArgumentException("Conflicting historical move proof");
      if (dualProof != null) {
        long id = Long.parseLong(legacyIds);
        if (id <= 0
            || !Long.toString(id).equals(legacyIds)
            || !fingerprint(expectedSha)
            || bytes <= 0
            || archiveProof != null
                && (archiveProof.historyId() != id
                    || !expectedSha.equals(archiveProof.sha())
                    || !dualProof.historyFingerprint().equals(archiveProof.historyFingerprint())
                    || !dualProof.epoch().equals(archiveProof.epoch()))
            || sourceProof != null
                && (!source.equals(sourceProof.source())
                    || !version.equals(sourceProof.version())
                    || !dualProof.epoch().equals(sourceProof.epoch())
                    || sourceProof.bytes() != bytes
                    || !dualProof.agreesWith(sourceProof, id, expectedSha))
            || pendingCompletion != null
                && (!pendingCompletion.source().equals(target)
                    || pendingCompletion.bytes() != bytes
                    || !dualProof.agreesWith(pendingCompletion, id, expectedSha)))
          throw new IllegalArgumentException("Conflicting dual history move proof");
      }
    }

    // These records require the complete journal entry to match on every update.
    boolean scopedLegacyMove() {
      return dualProof != null || sourceEpoch != null;
    }

    boolean ordinaryLegacyFolder() {
      return !hasHistoricalProof() && sourceEpoch != null;
    }

    boolean requiresBindingWitness(boolean staged) {
      return hasHistoricalProof() || staged || ordinaryLegacyFolder();
    }

    boolean hasHistoricalProof() {
      return archiveProof != null || sourceProof != null || dualProof != null;
    }

    long historyId() {
      if (dualProof != null) return Long.parseLong(legacyIds);
      return archiveProof != null ? archiveProof.historyId() : sourceProof.historyId();
    }

    String proofSha() {
      if (dualProof != null) return expectedSha;
      return archiveProof != null ? archiveProof.sha() : sourceProof.sha();
    }

    String historyFingerprint() {
      if (dualProof != null) return dualProof.historyFingerprint();
      return archiveProof != null
          ? archiveProof.historyFingerprint()
          : sourceProof.historyFingerprint();
    }

    Item(
        String source,
        String sourceAlias,
        String version,
        String expectedSha,
        String legacyIds,
        long bytes,
        String token,
        String target,
        String sha,
        int stage,
        PhotoIdentity identity,
        ArchiveProof archiveProof,
        CompletedProof sourceProof,
        CompletedProof pendingCompletion,
        TargetPin targetPin,
        DualProof dualProof) {
      this(
          source,
          sourceAlias,
          version,
          expectedSha,
          legacyIds,
          bytes,
          token,
          target,
          sha,
          stage,
          identity,
          archiveProof,
          sourceProof,
          pendingCompletion,
          targetPin,
          dualProof,
          null);
    }

    Item(
        String source,
        String sourceAlias,
        String version,
        String expectedSha,
        String legacyIds,
        long bytes,
        String token,
        String target,
        String sha,
        int stage,
        PhotoIdentity identity,
        ArchiveProof archiveProof,
        CompletedProof sourceProof,
        CompletedProof pendingCompletion,
        TargetPin targetPin) {
      this(
          source,
          sourceAlias,
          version,
          expectedSha,
          legacyIds,
          bytes,
          token,
          target,
          sha,
          stage,
          identity,
          archiveProof,
          sourceProof,
          pendingCompletion,
          targetPin,
          null);
    }

    Item(
        String source,
        String sourceAlias,
        String version,
        String expectedSha,
        String legacyIds,
        long bytes,
        String token,
        String target,
        String sha,
        int stage,
        PhotoIdentity identity,
        ArchiveProof archiveProof,
        CompletedProof sourceProof,
        CompletedProof pendingCompletion) {
      this(
          source,
          sourceAlias,
          version,
          expectedSha,
          legacyIds,
          bytes,
          token,
          target,
          sha,
          stage,
          identity,
          archiveProof,
          sourceProof,
          pendingCompletion,
          null);
    }

    Item(
        String source,
        String sourceAlias,
        String version,
        String expectedSha,
        String legacyIds,
        long bytes,
        String token,
        String target,
        String sha,
        int stage,
        PhotoIdentity identity,
        ArchiveProof archiveProof) {
      this(
          source,
          sourceAlias,
          version,
          expectedSha,
          legacyIds,
          bytes,
          token,
          target,
          sha,
          stage,
          identity,
          archiveProof,
          null,
          null);
    }

    Item(
        String source,
        String sourceAlias,
        String version,
        String expectedSha,
        String legacyIds,
        long bytes,
        String token,
        String target,
        String sha,
        int stage,
        PhotoIdentity identity) {
      this(
          source,
          sourceAlias,
          version,
          expectedSha,
          legacyIds,
          bytes,
          token,
          target,
          sha,
          stage,
          identity,
          null);
    }
  }

  private static boolean fingerprint(String value) {
    return value != null && value.matches("[0-9a-f]{64}");
  }

  record PairedContents(String sourceSha, String fingerprint) {
    PairedContents {
      if (!PhotoMoveStore.fingerprint(sourceSha) || !PhotoMoveStore.fingerprint(fingerprint))
        throw new IllegalArgumentException("Invalid paired contents witness");
    }
  }

  record DualProof(PairedContents contents, String historyFingerprint, String epoch) {
    DualProof {
      if (contents == null || !fingerprint(historyFingerprint) || epoch == null || epoch.isEmpty())
        throw new IllegalArgumentException("Invalid dual history move proof");
    }

    boolean agreesWith(CompletedProof completed, long id, String sha) {
      return completed.historyId() == id
          && sha.equals(completed.sha())
          && contents.equals(completed.contents())
          && historyFingerprint.equals(completed.historyFingerprint());
    }
  }

  record ArchiveProof(
      String key,
      String sha,
      long historicalGeneration,
      long historyId,
      String epoch,
      String historyFingerprint) {
    ArchiveProof {
      if (key == null
          || !key.matches("[0-9a-f]{32}")
          || sha == null
          || !sha.matches("[0-9a-f]{64}")
          || historicalGeneration <= 0
          || historyId <= 0
          || epoch == null
          || epoch.isEmpty()
          || historyFingerprint == null
          || !historyFingerprint.matches("[0-9a-f]{64}"))
        throw new IllegalArgumentException("Invalid archive move proof");
    }
  }

  record CompletedProof(
      long historyId,
      String source,
      String volume,
      String epoch,
      long generationAdded,
      long generationModified,
      String version,
      long bytes,
      String sha,
      String historyFingerprint,
      PairedContents contents) {
    CompletedProof(
        long historyId,
        String source,
        String volume,
        String epoch,
        long generationAdded,
        long generationModified,
        String version,
        long bytes,
        String sha,
        String historyFingerprint) {
      this(
          historyId,
          source,
          volume,
          epoch,
          generationAdded,
          generationModified,
          version,
          bytes,
          sha,
          historyFingerprint,
          null);
    }

    CompletedProof {
      if (historyId <= 0
          || source == null
          || volume == null
          || volume.isEmpty()
          || epoch == null
          || epoch.isEmpty()
          || generationAdded < 0
          || generationModified < generationAdded
          || version == null
          || version.isEmpty()
          || bytes <= 0
          || sha == null
          || !sha.matches("[0-9a-f]{64}")
          || historyFingerprint == null
          || !historyFingerprint.matches("[0-9a-f]{64}"))
        throw new IllegalArgumentException("Invalid completed move proof");
    }
  }

  record BindingWitness(long rowId, String location, String mediaVersion, String moveUri) {
    BindingWitness {
      if (rowId <= 0
          || location == null
          || location.isEmpty()
          || mediaVersion == null
          || mediaVersion.isEmpty()
          || moveUri == null
          || moveUri.isEmpty()) throw new IllegalArgumentException("Invalid move binding witness");
    }
  }

  record TargetPin(
      String volume,
      String epoch,
      Long generationAdded,
      Long generationModified,
      String version,
      BindingWitness binding) {
    TargetPin(
        String volume,
        String epoch,
        Long generationAdded,
        Long generationModified,
        String version) {
      this(volume, epoch, generationAdded, generationModified, version, null);
    }

    TargetPin {
      if (volume == null
          || volume.isEmpty()
          || epoch == null
          || epoch.isEmpty()
          || generationAdded != null && generationAdded < 0
          || (generationModified == null) != (version == null)
          || binding != null && version == null
          || generationModified != null
              && (generationAdded == null
                  || generationModified < generationAdded
                  || version.isEmpty())) throw new IllegalArgumentException("Invalid target pin");
    }

    TargetPin attach(long added) {
      return new TargetPin(volume, epoch, added, null, null);
    }

    TargetPin verified(long modified, String checkedVersion) {
      return new TargetPin(volume, epoch, generationAdded, modified, checkedVersion);
    }

    TargetPin remapped(BindingWitness witness) {
      return new TargetPin(volume, epoch, generationAdded, generationModified, version, witness);
    }
  }

  static final int VERSION = 7;

  private static final String[] ARCHIVE_COLUMNS = {
    "proof_key TEXT",
    "proof_sha TEXT",
    "proof_generation INTEGER",
    "proof_history_id INTEGER",
    "proof_epoch TEXT",
    "proof_history_fingerprint TEXT"
  };
  private static final String ARCHIVE_FIELDS =
      "proof_key,proof_sha,proof_generation,proof_history_id,proof_epoch,proof_history_fingerprint";

  record Batch(String volume, int total, int skipped, int done) {}

  private final String batches;
  private final String items;

  PhotoMoveStore(Context context) {
    this(context, false);
  }

  PhotoMoveStore(Context context, boolean staged) {
    super(context.getApplicationContext(), "photo-moves.db", null, VERSION);
    batches = staged ? "staged_batch" : "batch";
    items = staged ? "staged_items" : "items";
    setWriteAheadLoggingEnabled(true);
  }

  @Override
  public void onCreate(SQLiteDatabase db) {
    // Another helper can commit the schema between SQLiteOpenHelper reading user_version
    // and acquiring the write transaction for this callback.
    if (db.getVersion() == VERSION) return;
    db.execSQL(
        "CREATE TABLE batch (id INTEGER PRIMARY KEY CHECK(id=1), volume TEXT NOT NULL, "
            + "total INTEGER NOT NULL, skipped INTEGER NOT NULL)");
    createItems(db, "items");
    createStagedJournal(db);
    createCompleted(db);
    PhotoIdentityIndex.create(db);
    db.execSQL(
        "CREATE TABLE revision (id INTEGER PRIMARY KEY CHECK(id=1), value INTEGER NOT NULL)");
    db.execSQL("INSERT INTO revision VALUES(1,0)");
  }

  private static void createStagedJournal(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE staged_batch(id INTEGER PRIMARY KEY CHECK(id=1), volume TEXT NOT NULL,"
            + " total INTEGER NOT NULL, skipped INTEGER NOT NULL, intake_id TEXT NOT NULL)");
    createItems(db, "staged_items");
    db.execSQL(
        "CREATE TABLE staged_aliases(source_location TEXT NOT NULL, source_version TEXT NOT NULL,"
            + " source_uri TEXT NOT NULL, source_epoch TEXT NOT NULL, source_added INTEGER NOT NULL,"
            + " source_modified INTEGER NOT NULL, target_uri TEXT NOT NULL, target_pin TEXT NOT NULL,"
            + " bytes INTEGER, sha TEXT, target_path TEXT,"
            + " PRIMARY KEY(source_location,source_version))");
    addStagedReadIndexes(db);
  }

  private static void addStagedReadIndexes(SQLiteDatabase db) {
    db.execSQL("CREATE INDEX staged_alias_target ON staged_aliases(target_uri)");
    db.execSQL("CREATE INDEX staged_alias_target_path ON staged_aliases(target_path)");
  }

  private static void createItems(SQLiteDatabase db, String name) {
    db.execSQL(
        "CREATE TABLE "
            + name
            + " (source TEXT PRIMARY KEY, source_alias TEXT, version TEXT NOT NULL, expected_sha TEXT, legacy_ids TEXT NOT NULL, "
            + "bytes INTEGER NOT NULL, token TEXT, target TEXT, sha TEXT, stage INTEGER NOT NULL DEFAULT 0, "
            + "archive_key TEXT, tag_source TEXT, sort_time INTEGER, "
            + String.join(",", ARCHIVE_COLUMNS)
            + ", proof_previous TEXT, proof_completion TEXT, target_pin TEXT, dual_proof TEXT, source_epoch TEXT)");
    db.execSQL("CREATE INDEX " + name + "_stage ON " + name + "(stage)");
  }

  @Override
  public void onUpgrade(SQLiteDatabase db, int from, int to) {
    if (to == VERSION && db.getVersion() == VERSION) return;
    if (from < 1 || from >= VERSION || to != VERSION)
      throw new IllegalStateException("Unsupported move journal upgrade");
    if (from == 1) upgradeIdentities(db);
    if (from < 3) {
      for (String column : ARCHIVE_COLUMNS) db.execSQL("ALTER TABLE items ADD COLUMN " + column);
      db.execSQL("ALTER TABLE items ADD COLUMN proof_previous TEXT");
      db.execSQL("ALTER TABLE items ADD COLUMN proof_completion TEXT");
      createCompleted(db);
    }
    if (from < 4) db.execSQL("ALTER TABLE items ADD COLUMN target_pin TEXT");
    if (from < 5) createStagedJournal(db);
    else if (from == 5) {
      db.execSQL("ALTER TABLE staged_aliases ADD COLUMN bytes INTEGER");
      db.execSQL("ALTER TABLE staged_aliases ADD COLUMN sha TEXT");
      db.execSQL("ALTER TABLE staged_aliases ADD COLUMN target_path TEXT");
      addStagedReadIndexes(db);
    }
    db.execSQL("ALTER TABLE items ADD COLUMN dual_proof TEXT");
    db.execSQL("ALTER TABLE items ADD COLUMN source_epoch TEXT");
    if (from >= 5) {
      db.execSQL("ALTER TABLE staged_items ADD COLUMN dual_proof TEXT");
      db.execSQL("ALTER TABLE staged_items ADD COLUMN source_epoch TEXT");
    }
  }

  private static void createCompleted(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE completed_legacy_moves (history_id INTEGER PRIMARY KEY, source TEXT NOT NULL UNIQUE,"
            + " payload TEXT NOT NULL)");
  }

  private static void upgradeIdentities(SQLiteDatabase db) {
    Set<String> itemColumns = columns(db, "items");
    if (!itemColumns.containsAll(
        List.of(
            "source",
            "source_alias",
            "version",
            "expected_sha",
            "bytes",
            "token",
            "target",
            "sha",
            "stage"))) throw new IllegalStateException("Unrecognized move journal items");
    if (!itemColumns.contains("legacy_ids")) {
      if (DatabaseUtils.queryNumEntries(db, "items", "stage<>" + DONE, null) != 0)
        throw new IllegalStateException("Move journal items lack their original import evidence");
      db.execSQL("ALTER TABLE items ADD COLUMN legacy_ids TEXT NOT NULL DEFAULT ''");
    }
    if (!itemColumns.contains("archive_key"))
      db.execSQL("ALTER TABLE items ADD COLUMN archive_key TEXT");
    if (!itemColumns.contains("tag_source"))
      db.execSQL("ALTER TABLE items ADD COLUMN tag_source TEXT");
    if (!itemColumns.contains("sort_time"))
      db.execSQL("ALTER TABLE items ADD COLUMN sort_time INTEGER");
    if (DatabaseUtils.queryNumEntries(
            db,
            "items",
            "stage NOT BETWEEN 0 AND 5 OR "
                + "(stage IN (3,4) AND (archive_key IS NULL OR tag_source IS NULL OR sort_time IS NULL))",
            null)
        != 0)
      throw new IllegalStateException(
          "Move journal cannot recover the recorded identity for this stage");

    PhotoIdentityIndex.create(db);
    // Early v1 checkouts recorded moved destinations before sort times and archive claims existed.
    String sortTime = columns(db, "identities").contains("sort_time") ? "sort_time" : "0";
    db.execSQL(
        "INSERT INTO local_photos SELECT location,'',archive_key,tag_source,"
            + sortTime
            + ","
            + "substr(location,1,instr(location,char(10))-1) FROM identities");
    long expected = DatabaseUtils.queryNumEntries(db, "identities");
    boolean hasClaims = !columns(db, "archive_claims").isEmpty();
    if (hasClaims) {
      // At a moved destination its explicit identity already takes precedence over the original
      // claim.
      try (Cursor rows =
          db.rawQuery(
              "SELECT legacy_identity,location FROM archive_claims c WHERE NOT EXISTS "
                  + "(SELECT 1 FROM identities i WHERE i.location=c.location)",
              null)) {
        while (rows.moveToNext()) {
          String source = rows.getString(1);
          db.execSQL(
              "INSERT INTO local_photos VALUES(?,'',?,?,0,NULL)",
              new Object[] {
                source, PhotoKeyDigest.sha256(rows.getString(0)), PhotoTagKey.legacySource(source)
              });
          expected++;
        }
      } catch (IOException unavailable) {
        throw new IllegalStateException("Could not migrate photo identities", unavailable);
      }
    }
    if (DatabaseUtils.queryNumEntries(db, "local_photos") != expected)
      throw new IllegalStateException("Move journal identity migration was incomplete");
    db.execSQL("DROP TABLE identities");
    if (hasClaims) db.execSQL("DROP TABLE archive_claims");
    db.execSQL("UPDATE revision SET value=value+1 WHERE id=1");
  }

  private static Set<String> columns(SQLiteDatabase db, String table) {
    Set<String> names = new HashSet<>();
    try (Cursor rows = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
      int name = rows.getColumnIndexOrThrow("name");
      while (rows.moveToNext()) names.add(rows.getString(name));
    }
    return names;
  }

  Batch batch() {
    try (Cursor row =
        getReadableDatabase()
            .rawQuery(
                "SELECT volume,total,skipped,(SELECT COUNT(*) FROM "
                    + items
                    + " WHERE stage="
                    + DONE
                    + ") FROM "
                    + batches,
                null)) {
      return row.moveToFirst()
          ? new Batch(row.getString(0), row.getInt(1), row.getInt(2), row.getInt(3))
          : null;
    }
  }

  void begin(String volume, List<Item> items, int skipped) {
    begin(volume, items, skipped, null);
  }

  void beginStaged(String id, String volume, Item item) {
    begin(volume, List.of(item), 0, id);
  }

  String stagedId() {
    try (Cursor row = getReadableDatabase().rawQuery("SELECT intake_id FROM staged_batch", null)) {
      return row.moveToFirst() ? row.getString(0) : null;
    }
  }

  boolean stagedProtects(String uri) {
    try (Cursor row =
        getReadableDatabase()
            .rawQuery(
                "SELECT 1 FROM staged_items WHERE source=? OR target=? LIMIT 1",
                new String[] {uri, uri})) {
      return row.moveToFirst();
    }
  }

  private void begin(String volume, List<Item> planned, int skipped, String intakeId) {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      if (batch() != null) throw new IllegalStateException("A move is already waiting");
      if (intakeId == null)
        db.execSQL(
            "INSERT INTO batch VALUES(1,?,?,?)", new Object[] {volume, planned.size(), skipped});
      else
        db.execSQL("INSERT INTO staged_batch VALUES(1,?,1,0,?)", new Object[] {volume, intakeId});
      for (Item item : planned) {
        if (intakeId != null && (item.dualProof() != null || item.sourceEpoch() != null))
          throw new IllegalArgumentException("Staged moves do not use a legacy folder proof");
        ArchiveProof proof = item.archiveProof();
        db.execSQL(
            "INSERT INTO "
                + items
                + "(source,source_alias,version,expected_sha,legacy_ids,bytes,"
                + ARCHIVE_FIELDS
                + ",proof_previous,dual_proof,source_epoch) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            new Object[] {
              item.source(),
              item.sourceAlias(),
              item.version(),
              item.expectedSha(),
              item.legacyIds(),
              item.bytes(),
              proof == null ? null : proof.key(),
              proof == null ? null : proof.sha(),
              proof == null ? null : proof.historicalGeneration(),
              proof == null ? null : proof.historyId(),
              proof == null ? null : proof.epoch(),
              proof == null ? null : proof.historyFingerprint(),
              encode(item.sourceProof()),
              encodeDual(item.dualProof()),
              item.sourceEpoch()
            });
      }
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  Item next() {
    try (Cursor row =
        getReadableDatabase()
            .rawQuery(
                "SELECT source,source_alias,version,expected_sha,legacy_ids,bytes,token,target,sha,stage,archive_key,tag_source,sort_time,"
                    + ARCHIVE_FIELDS
                    + ",proof_previous,proof_completion,target_pin,dual_proof,source_epoch FROM "
                    + items
                    + " "
                    + "WHERE stage<"
                    + DONE
                    + " ORDER BY stage DESC,rowid LIMIT 1",
                null)) {
      if (!row.moveToFirst()) return null;
      DualProof dualProof = decodeDual(row.getString(22));
      String sourceEpoch = row.getString(23);
      if ("staged_items".equals(items) && (dualProof != null || sourceEpoch != null))
        throw new IllegalStateException("Unexpected legacy folder proof in staged move");
      return new Item(
          row.getString(0),
          row.getString(1),
          row.getString(2),
          row.getString(3),
          row.getString(4),
          row.getLong(5),
          row.getString(6),
          row.getString(7),
          row.getString(8),
          row.getInt(9),
          row.isNull(10)
              ? null
              : new PhotoIdentity(row.getString(10), row.getString(11), row.getLong(12)),
          archiveProof(row),
          decode(row.getString(19)),
          decode(row.getString(20)),
          decodeTargetPin(row.getString(21)),
          dualProof,
          sourceEpoch);
    }
  }

  private static ArchiveProof archiveProof(Cursor row) {
    int empty = 0;
    for (int i = 13; i < 19; i++) if (row.isNull(i)) empty++;
    if (empty == 6) return null;
    if (empty != 0) throw new IllegalStateException("Incomplete archive move proof");
    return new ArchiveProof(
        row.getString(13),
        row.getString(14),
        row.getLong(15),
        row.getLong(16),
        row.getString(17),
        row.getString(18));
  }

  List<CompletedProof> completed() {
    List<CompletedProof> result = new ArrayList<>();
    try (Cursor rows =
        getReadableDatabase()
            .rawQuery("SELECT history_id,source,payload FROM completed_legacy_moves", null)) {
      while (rows.moveToNext()) result.add(completedRow(rows));
    }
    return result;
  }

  CompletedProof completed(long historyId) {
    try (Cursor rows =
        getReadableDatabase()
            .rawQuery(
                "SELECT history_id,source,payload FROM completed_legacy_moves WHERE history_id=?",
                new String[] {Long.toString(historyId)})) {
      return rows.moveToFirst() ? completedRow(rows) : null;
    }
  }

  private static CompletedProof completedRow(Cursor row) {
    CompletedProof proof = decode(row.getString(2));
    if (proof == null
        || proof.historyId() != row.getLong(0)
        || !proof.source().equals(row.getString(1)))
      throw new IllegalStateException("Completed move proof identity disagrees with its row");
    return proof;
  }

  /** Keep the previous binding until the source has actually been removed. */
  void prepareCompletion(Item item, CompletedProof next) throws IOException {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      requirePendingCompletion(item, next);
      if (!Objects.equals(completed(item.historyId()), item.sourceProof()))
        throw new IOException("The previous completed move proof changed");
      try (Cursor conflict =
          db.rawQuery(
              "SELECT 1 FROM completed_legacy_moves WHERE source=? AND history_id<>?",
              new String[] {next.source(), Long.toString(next.historyId())})) {
        if (conflict.moveToFirst())
          throw new IOException("The destination has another completed move proof");
      }
      if (item.pendingCompletion() == null) {
        ContentValues values = new ContentValues();
        values.put("proof_completion", encode(next));
        if (db.update(
                "items",
                values,
                "source=? AND stage=? AND proof_completion IS NULL",
                new String[] {item.source(), Integer.toString(REMAPPED)})
            != 1)
          throw new IOException("The move journal changed before preparing the destination");
      } else if (!next.equals(item.pendingCompletion())
          || !journalMatches(db, item.source(), REMAPPED, next)) {
        throw new IOException("The checked move destination changed");
      }
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  /** Promote the verified destination and remove active authority in the same transaction. */
  void completeHistorical(Item item) throws IOException {
    CompletedProof next = item.pendingCompletion();
    requirePendingCompletion(item, next);
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      CompletedProof current = completed(item.historyId());
      if (next.equals(current) && journalMatches(db, item.source(), DONE, null)) {
        db.setTransactionSuccessful();
        return;
      }
      if (!journalMatches(db, item.source(), REMAPPED, next))
        throw new IOException("The move journal changed before promoting the destination");
      if (!next.equals(current)) {
        if (!Objects.equals(current, item.sourceProof()))
          throw new IOException("The previous move proof changed");
        ContentValues proof = new ContentValues();
        proof.put("history_id", next.historyId());
        proof.put("source", next.source());
        proof.put("payload", encode(next));
        if (current == null) {
          db.insertOrThrow("completed_legacy_moves", null, proof);
        } else if (db.update(
                "completed_legacy_moves",
                proof,
                "history_id=?",
                new String[] {Long.toString(next.historyId())})
            != 1) {
          throw new IOException("Cannot promote the move proof");
        }
      }
      markHistoricalDone(db, item, next);
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  /**
   * The source is already gone and the target verified, but the erased history grants no new proof.
   */
  void finishWithoutHistory(Item item) throws IOException {
    CompletedProof next = item.pendingCompletion();
    requirePendingCompletion(item, next);
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      CompletedProof previous = item.sourceProof();
      if (!Objects.equals(previous, completed(item.historyId())))
        throw new IOException("The previous move proof changed");
      if (previous != null
          && db.delete(
                  "completed_legacy_moves",
                  "history_id=? AND source=? AND payload=?",
                  new String[] {
                    Long.toString(previous.historyId()), previous.source(), encode(previous)
                  })
              != 1) throw new IOException("Cannot remove the old move proof");
      markHistoricalDone(db, item, next);
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  private static void markHistoricalDone(SQLiteDatabase db, Item item, CompletedProof next)
      throws IOException {
    ContentValues values = new ContentValues();
    values.put("stage", DONE);
    for (String field : ARCHIVE_FIELDS.split(",")) values.putNull(field);
    values.putNull("proof_previous");
    values.putNull("proof_completion");
    values.putNull("target_pin");
    values.putNull("dual_proof");
    values.putNull("source_epoch");
    if (db.update(
            "items",
            values,
            "source=? AND stage=? AND proof_completion=?",
            new String[] {item.source(), Integer.toString(REMAPPED), encode(next)})
        != 1) throw new IOException("The move journal changed while finalizing the destination");
  }

  private static boolean journalMatches(
      SQLiteDatabase db, String source, int stage, CompletedProof proof) {
    try (Cursor row =
        db.rawQuery(
            "SELECT proof_completion FROM items WHERE source=? AND stage=?",
            new String[] {source, Integer.toString(stage)})) {
      return row.moveToFirst() && Objects.equals(proof, decode(row.getString(0)));
    }
  }

  private static void requirePendingCompletion(Item item, CompletedProof next) throws IOException {
    if (!item.hasHistoricalProof()
        || item.stage() != REMAPPED
        || next == null
        || !next.source().equals(item.target())
        || next.historyId() != item.historyId()
        || next.bytes() != item.bytes()
        || !next.sha().equals(item.proofSha())
        || !next.historyFingerprint().equals(item.historyFingerprint())
        || !Objects.equals(
            next.contents(), item.dualProof() == null ? null : item.dualProof().contents()))
      throw new IOException("The checked move destination cannot be finalized");
  }

  private static String encode(CompletedProof proof) {
    if (proof == null) return null;
    try {
      var encoded =
          new JSONObject()
              .put(
                  "kind",
                  proof.contents() == null ? "completed-legacy-move-v1" : "completed-dual-move-v1")
              .put("id", proof.historyId())
              .put("source", proof.source())
              .put("volume", proof.volume())
              .put("epoch", proof.epoch())
              .put("added", proof.generationAdded())
              .put("modified", proof.generationModified())
              .put("version", proof.version())
              .put("bytes", proof.bytes())
              .put("sha", proof.sha())
              .put("history", proof.historyFingerprint());
      if (proof.contents() != null) putContents(encoded, proof.contents());
      return encoded.toString();
    } catch (JSONException invalid) {
      throw new IllegalArgumentException("Invalid completed move proof", invalid);
    }
  }

  private static CompletedProof decode(String payload) {
    if (payload == null) return null;
    try {
      JSONObject proof = new JSONObject(payload);
      String kind = stringField(proof, "kind");
      if ("completed-legacy-move-v1".equals(kind)
          && !proof.has("sourceSha")
          && !proof.has("contents")) {
        return new CompletedProof(
            proof.getLong("id"),
            proof.getString("source"),
            proof.getString("volume"),
            proof.getString("epoch"),
            proof.getLong("added"),
            proof.getLong("modified"),
            proof.getString("version"),
            proof.getLong("bytes"),
            proof.getString("sha"),
            proof.getString("history"));
      }
      if ("completed-dual-move-v1".equals(kind)) {
        return new CompletedProof(
            numberField(proof, "id"),
            stringField(proof, "source"),
            stringField(proof, "volume"),
            stringField(proof, "epoch"),
            numberField(proof, "added"),
            numberField(proof, "modified"),
            stringField(proof, "version"),
            numberField(proof, "bytes"),
            stringField(proof, "sha"),
            stringField(proof, "history"),
            contents(proof));
      }
      throw new IllegalArgumentException("Unknown completed move proof kind");
    } catch (JSONException invalid) {
      throw new IllegalStateException("Malformed completed move proof", invalid);
    }
  }

  private static String encodeDual(DualProof proof) {
    if (proof == null) return null;
    try {
      return putContents(
              new JSONObject()
                  .put("kind", "dual-history-v1")
                  .put("history", proof.historyFingerprint())
                  .put("epoch", proof.epoch()),
              proof.contents())
          .toString();
    } catch (JSONException invalid) {
      throw new IllegalArgumentException("Invalid dual history move proof", invalid);
    }
  }

  private static DualProof decodeDual(String payload) {
    if (payload == null) return null;
    try {
      var proof = new JSONObject(payload);
      if (!"dual-history-v1".equals(stringField(proof, "kind")))
        throw new IllegalArgumentException("Unknown dual history move proof kind");
      return new DualProof(
          contents(proof), stringField(proof, "history"), stringField(proof, "epoch"));
    } catch (JSONException invalid) {
      throw new IllegalStateException("Malformed dual history move proof", invalid);
    }
  }

  private static JSONObject putContents(JSONObject json, PairedContents contents)
      throws JSONException {
    return json.put("sourceSha", contents.sourceSha()).put("contents", contents.fingerprint());
  }

  private static PairedContents contents(JSONObject proof) throws JSONException {
    return new PairedContents(stringField(proof, "sourceSha"), stringField(proof, "contents"));
  }

  private static String stringField(JSONObject json, String field) throws JSONException {
    if (json.get(field) instanceof String value) return value;
    throw new JSONException("Invalid move proof string");
  }

  private static long numberField(JSONObject json, String field) throws JSONException {
    Object value = json.get(field);
    if (value instanceof Integer || value instanceof Long) return ((Number) value).longValue();
    throw new JSONException("Invalid move proof number");
  }

  boolean historyUpdatePending() {
    Item item = next();
    return item != null
        && (item.stage() == UPDATING_HISTORY
            || item.stage() == REMAPPED && item.dualProof() != null);
  }

  long remainingBytes() {
    try (Cursor row =
        getReadableDatabase()
            .rawQuery("SELECT COALESCE(SUM(bytes),0) FROM " + items + " WHERE stage=0", null)) {
      row.moveToFirst();
      return row.getLong(0);
    }
  }

  void writing(Item item, String token, TargetPin pin) {
    ContentValues values = new ContentValues();
    values.put("token", token);
    values.put("stage", COPYING);
    values.put("target_pin", encodeTargetPin(pin));
    update(item, values);
  }

  void restartStagedCopy(Item item, String intakeId, String token, TargetPin pin) {
    ContentValues values = new ContentValues();
    values.put("token", token);
    values.putNull("target");
    values.putNull("sha");
    values.put("stage", COPYING);
    values.put("target_pin", encodeTargetPin(pin));
    values.putNull("archive_key");
    values.putNull("tag_source");
    values.putNull("sort_time");
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      if (!"staged_items".equals(items)
          || !intakeId.equals(stagedId())
          || !item.equals(next())
          || item.stage() != COPYING && item.stage() != VERIFIED && item.stage() != UPDATING_HISTORY
          || item.target() == null
          || item.targetPin() == null
          || item.targetPin().binding() != null
          || !pin.volume().equals(item.targetPin().volume())
          || !pin.epoch().equals(item.targetPin().epoch())
          || pin.generationAdded() != null)
        throw new IllegalStateException("Staged copy allocation changed");
      update(item, values);
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  void attach(Item item, String target, TargetPin pin) {
    ContentValues values = new ContentValues();
    values.put("target", target);
    values.put("target_pin", encodeTargetPin(pin));
    update(item, values);
  }

  /** Retain the complete copied digest before the next interruptible operation. */
  void checkpointCopy(Item item, String sha) throws PhotoMove.Failure {
    ContentValues values = new ContentValues();
    values.put("sha", sha);
    if (!item.scopedLegacyMove()
        || item.stage() != COPYING
        || item.target() == null
        || item.sha() != null
        || !fingerprint(sha)) throw PhotoMove.bindingChanged();
    update(item, values);
  }

  void verified(Item item, String sha, TargetPin pin) {
    ContentValues values = new ContentValues();
    values.put("sha", sha);
    values.put("stage", VERIFIED);
    values.put("target_pin", encodeTargetPin(pin));
    update(item, values);
  }

  void updatingHistory(Item item, PhotoIdentity identity) {
    updatingHistory(item, identity, null);
  }

  void updatingHistory(Item item, PhotoIdentity identity, TargetPin pin) {
    ContentValues values = new ContentValues();
    values.put("archive_key", identity.archiveKey());
    values.put("tag_source", identity.tagSource());
    values.put("sort_time", identity.sortTime());
    values.put("stage", UPDATING_HISTORY);
    values.put("target_pin", encodeTargetPin(pin));
    update(item, values);
  }

  Item refreshStagedRevision(Item item, TargetPin pin) {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      if (stagedId() == null || item.stage() != UPDATING_HISTORY || !item.equals(next()))
        throw new IllegalStateException("The staged move journal changed");
      updatingHistory(item, item.identity(), pin);
      Item updated = next();
      db.setTransactionSuccessful();
      return updated;
    } finally {
      db.endTransaction();
    }
  }

  private static String encodeTargetPin(TargetPin pin) {
    return encodeTargetPin(pin, 0);
  }

  private static String encodeTargetPin(TargetPin pin, long fileModified) {
    if (pin == null) return null;
    try {
      JSONObject value =
          new JSONObject()
              .put("volume", pin.volume())
              .put("epoch", pin.epoch())
              .put("added", pin.generationAdded())
              .put("modified", pin.generationModified())
              .put("version", pin.version());
      if (fileModified > 0) value.put("fileModified", fileModified);
      var witness = pin.binding();
      if (witness != null) {
        value.put(
            "binding",
            new JSONObject()
                .put("rowId", witness.rowId())
                .put("location", witness.location())
                .put("mediaVersion", witness.mediaVersion())
                .put("moveUri", witness.moveUri()));
      }
      return value.toString();
    } catch (JSONException invalid) {
      throw new IllegalArgumentException("Invalid target pin", invalid);
    }
  }

  private static TargetPin decodeTargetPin(String payload) {
    if (payload == null) return null;
    try {
      return decodeTargetPin(new JSONObject(payload));
    } catch (JSONException invalid) {
      throw new IllegalStateException("Malformed target pin", invalid);
    }
  }

  private static TargetPin decodeTargetPin(JSONObject pin) throws JSONException {
    BindingWitness witness = null;
    if (!pin.isNull("binding")) {
      JSONObject binding = pin.getJSONObject("binding");
      witness =
          new BindingWitness(
              binding.getLong("rowId"),
              binding.getString("location"),
              binding.getString("mediaVersion"),
              binding.getString("moveUri"));
    }
    return new TargetPin(
        pin.getString("volume"),
        pin.getString("epoch"),
        pin.isNull("added") ? null : pin.getLong("added"),
        pin.isNull("modified") ? null : pin.getLong("modified"),
        pin.isNull("version") ? null : pin.getString("version"),
        witness);
  }

  void remapped(Item item, PhotoRepository.Photo target, PhotoIdentity identity)
      throws PhotoMove.Failure {
    remapped(item, target, identity, List.of(), null, 0);
  }

  record StagedAlias(
      String source,
      String sourceEpoch,
      long sourceAdded,
      long sourceModified,
      String target,
      TargetPin pin,
      long bytes,
      String sha,
      long fileModified) {}

  private static final String STAGED_ALIAS_FIELDS =
      "source_uri,source_epoch,source_added,source_modified,target_uri,target_pin,bytes,sha";

  private static StagedAlias stagedAlias(Cursor row) {
    try {
      JSONObject pin = new JSONObject(row.getString(5));
      return new StagedAlias(
          row.getString(0),
          row.getString(1),
          row.getLong(2),
          row.getLong(3),
          row.getString(4),
          decodeTargetPin(pin),
          row.getLong(6),
          row.getString(7),
          pin.optLong("fileModified", 0));
    } catch (JSONException invalid) {
      throw new IllegalStateException("Malformed staged alias pin", invalid);
    }
  }

  // Read the destination pins recorded by the transfer transaction. They identify
  // one MediaStore revision only. A reindexed document still needs a byte check.
  void addPublishedDigests(
      java.util.Map<CameraImportLedger.Published, String> digests,
      java.util.function.BooleanSupplier stopped)
      throws IOException {
    try (var rows =
        getReadableDatabase()
            .rawQuery(
                "SELECT "
                    + STAGED_ALIAS_FIELDS
                    + " FROM staged_aliases WHERE bytes>0 AND length(sha)=64",
                null)) {
      while (rows.moveToNext()) {
        PhotoMove.check(stopped);
        var alias = stagedAlias(rows);
        var pin = alias.pin();
        if (pin == null || pin.generationModified() == null) continue;
        var key =
            new CameraImportLedger.Published(
                alias.target(),
                alias.bytes(),
                pin.epoch(),
                pin.generationAdded(),
                pin.generationModified());
        digests.merge(key, alias.sha(), (a, b) -> a.equals(b) ? a : "");
      }
    }
    digests.values().removeIf(String::isEmpty);
  }

  StagedAlias stagedAlias(PhotoRepository.Photo photo) {
    try (Cursor row =
        getReadableDatabase()
            .rawQuery(
                "SELECT "
                    + STAGED_ALIAS_FIELDS
                    + " FROM staged_aliases "
                    + "WHERE source_location=? AND source_version=?",
                new String[] {PhotoIdentityIndex.location(photo), stagedAliasVersion(photo)})) {
      return row.moveToFirst() ? stagedAlias(row) : null;
    }
  }

  List<StagedAlias> stagedDestinations(String canonicalUri, String managedPath) {
    List<StagedAlias> matches = new ArrayList<>();
    try (Cursor row =
        getReadableDatabase()
            .rawQuery(
                "SELECT DISTINCT "
                    + STAGED_ALIAS_FIELDS
                    + " FROM staged_aliases WHERE "
                    + (canonicalUri == null ? "target_path=?" : "target_uri=?"),
                new String[] {canonicalUri == null ? managedPath : canonicalUri})) {
      while (row.moveToNext()) matches.add(stagedAlias(row));
    }
    return matches;
  }

  // Only old rows without all three v6 columns are eligible. A partial receipt is not proof.
  List<StagedAlias> legacyRecordDestinations(String file, String image) {
    List<StagedAlias> matches = new ArrayList<>();
    try (var rows =
        getReadableDatabase()
            .rawQuery(
                "SELECT DISTINCT "
                    + STAGED_ALIAS_FIELDS
                    + ",target_path FROM staged_aliases WHERE target_uri IN (?,?) LIMIT 2",
                new String[] {file, image})) {
      while (rows.moveToNext()) {
        if (!rows.isNull(6) || !rows.isNull(7) || !rows.isNull(8)) return List.of();
        matches.add(stagedAlias(rows));
      }
    }
    return matches;
  }

  private static String stagedAliasVersion(PhotoRepository.Photo photo) {
    return PhotoRepository.isPrimaryStagedDocument(photo)
        ? photo.uri.toString()
        : PhotoIdentityIndex.mediaVersion(photo);
  }

  void remapped(
      Item item,
      PhotoRepository.Photo target,
      PhotoIdentity identity,
      List<PhotoRepository.Photo> stagedSources,
      jp.nano.rawgallery.camera.CameraImportLedger.StagedTransfer staged,
      long fileModified)
      throws PhotoMove.Failure {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      String moveUri = target.uri.toString();
      String version =
          staged == null
              ? PhotoIdentityIndex.mediaVersion(target)
              : PhotoIdentityIndex.stagedBirth(
                  Uri.parse(item.target()),
                  item.targetPin().epoch(),
                  item.targetPin().generationAdded());
      bindAndMarkRemapped(db, item, target, identity, moveUri, version, staged != null);
      for (PhotoRepository.Photo old : stagedSources)
        db.execSQL(
            "INSERT INTO staged_aliases VALUES(?,?,?,?,?,?,?,?,?,?,?)",
            new Object[] {
              PhotoIdentityIndex.location(old),
              stagedAliasVersion(old),
              item.source(),
              staged.epoch(),
              staged.added(),
              staged.modified(),
              item.target(),
              encodeTargetPin(item.targetPin(), fileModified),
              staged.bytes(),
              staged.storedSha(),
              staged.volume() + ":" + target.folder + target.name
            });
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  // The binding, journal checkpoint and staged aliases share the caller's transaction.
  private void bindAndMarkRemapped(
      SQLiteDatabase db,
      Item item,
      PhotoRepository.Photo target,
      PhotoIdentity identity,
      String moveUri,
      String version,
      boolean staged)
      throws PhotoMove.Failure {
    boolean pinned = item.requiresBindingWitness(staged);
    if (pinned) requireUnusedBinding(db, target, version, item.scopedLegacyMove());
    PhotoIdentityIndex.save(db, target, identity, moveUri, version);
    db.execSQL("UPDATE revision SET value=value+1 WHERE id=1");
    if (pinned) {
      var witness = bindingWitness(db, target, moveUri, version);
      ContentValues values = new ContentValues();
      values.put("stage", REMAPPED);
      values.put("target_pin", encodeTargetPin(item.targetPin().remapped(witness)));
      update(item, values);
    } else {
      setStage(item, REMAPPED);
    }
  }

  boolean stagedBindingCurrent(Item item) {
    BindingWitness witness = item.targetPin() == null ? null : item.targetPin().binding();
    PhotoIdentity identity = item.identity();
    if (witness == null || identity == null) return false;
    try (Cursor row =
        getReadableDatabase()
            .rawQuery(
                "SELECT 1 FROM local_photos WHERE rowid=? AND location=? AND media_version=? "
                    + "AND move_uri=? AND archive_key=? AND tag_source=? AND sort_time=?",
                new String[] {
                  Long.toString(witness.rowId()),
                  witness.location(),
                  witness.mediaVersion(),
                  witness.moveUri(),
                  identity.archiveKey(),
                  identity.tagSource(),
                  Long.toString(identity.sortTime())
                })) {
      return row.moveToFirst();
    }
  }

  boolean hasMoveBinding(Item item, PhotoRepository.Photo target) {
    BindingWitness witness = item.targetPin() == null ? null : item.targetPin().binding();
    return witness != null
        && witness.moveUri().equals(target.uri.toString())
        && witness.location().equals(PhotoIdentityIndex.location(target))
        && witness.mediaVersion().equals(PhotoIdentityIndex.mediaVersion(target))
        && stagedBindingCurrent(item);
  }

  void requireRollbackBinding(Item item) throws PhotoMove.Failure {
    var pin = item.targetPin();
    if (pin == null
        || pin.binding() == null
        || item.target() == null
        || !PhotoMove.galleryUri(Uri.parse(item.target()))
            .toString()
            .equals(pin.binding().moveUri())
        || !stagedBindingCurrent(item)) throw PhotoMove.bindingChanged();
  }

  void requireUnusedMoveBinding(PhotoRepository.Photo target) throws PhotoMove.Failure {
    requireUnusedBinding(
        getReadableDatabase(), target, PhotoIdentityIndex.mediaVersion(target), true);
  }

  private static void requireUnusedBinding(
      SQLiteDatabase db, PhotoRepository.Photo target, String version, boolean scoped)
      throws PhotoMove.Failure {
    try (Cursor row =
        db.rawQuery(
            "SELECT 1 FROM local_photos WHERE location=? AND media_version IN (?,?)",
            new String[] {
              PhotoIdentityIndex.location(target), PhotoIdentityIndex.mediaVersion(target), version
            })) {
      if (row.moveToFirst()) {
        if (scoped) throw PhotoMove.bindingChanged();
        throw new PhotoMove.Failure("移動先に既存の写真の関連付けがあります。元の写真を保持しました。");
      }
    }
  }

  private static BindingWitness bindingWitness(
      SQLiteDatabase db, PhotoRepository.Photo target, String moveUri, String mediaVersion) {
    String location = PhotoIdentityIndex.location(target);
    try (Cursor row =
        db.rawQuery(
            "SELECT rowid FROM local_photos WHERE location=? AND media_version=? AND move_uri=?",
            new String[] {location, mediaVersion, moveUri})) {
      if (!row.moveToFirst()) throw new IllegalStateException("The new move binding is missing");
      return new BindingWitness(row.getLong(0), location, mediaVersion, moveUri);
    }
  }

  void done(Item item) {
    if (item.sourceEpoch() == null) {
      setStage(item, DONE);
    } else {
      ContentValues values = new ContentValues();
      values.put("stage", DONE);
      values.putNull("target_pin");
      values.putNull("source_epoch");
      update(item, values);
    }
  }

  void finish() {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      if (next() != null) throw new IllegalStateException("Move is incomplete");
      clearBatch(db);
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  Batch abandonHistorical(Item rollback) throws IOException {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      Batch batch = batch();
      if (batch == null || rollback != null && !rollback.equals(next()))
        throw new IOException("The move journal changed before ending the move");
      if (rollback != null && rollback.stage() == REMAPPED) {
        boolean strict = rollback.scopedLegacyMove();
        if (strict) requireRollbackBinding(rollback);
        BindingWitness witness =
            rollback.targetPin() == null ? null : rollback.targetPin().binding();
        if (witness != null) {
          PhotoIdentity identity = rollback.identity();
          int removed =
              db.delete(
                  "local_photos",
                  "rowid=? AND location=? AND media_version=? AND move_uri=?"
                      + " AND archive_key=? AND tag_source=? AND sort_time=?",
                  new String[] {
                    Long.toString(witness.rowId()),
                    witness.location(),
                    witness.mediaVersion(),
                    witness.moveUri(),
                    identity.archiveKey(),
                    identity.tagSource(),
                    Long.toString(identity.sortTime())
                  });
          if (strict && removed != 1) throw PhotoMove.bindingChanged();
        }
      }
      clearBatch(db);
      db.execSQL("UPDATE revision SET value=value+1 WHERE id=1");
      db.setTransactionSuccessful();
      return batch;
    } finally {
      db.endTransaction();
    }
  }

  Batch abandonKeepingOrdinaryTarget(Item item, PhotoRepository.Photo source) throws IOException {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      Batch batch = batch();
      if (batch == null || !item.ordinaryLegacyFolder() || !item.equals(next()))
        throw PhotoMove.bindingChanged();
      requireRollbackBinding(item);
      if (source != null) detachOrdinarySource(db, item, source);
      clearBatch(db);
      db.execSQL("UPDATE revision SET value=value+1 WHERE id=1");
      db.setTransactionSuccessful();
      return batch;
    } finally {
      db.endTransaction();
    }
  }

  private static void detachOrdinarySource(
      SQLiteDatabase db, Item item, PhotoRepository.Photo source) throws IOException {
    PhotoIdentity expected = item.identity();
    if (!PhotoMove.galleryUri(Uri.parse(item.source())).equals(source.uri))
      throw PhotoMove.bindingChanged();
    String location = PhotoIdentityIndex.location(source);
    String version = PhotoIdentityIndex.mediaVersion(source);
    String selected = "location=? AND media_version=? AND archive_key=? AND tag_source=?";
    String[] args = {location, version, expected.archiveKey(), expected.tagSource()};
    long rowId;
    long sortTime;
    try (Cursor row =
        db.rawQuery("SELECT rowid,sort_time FROM local_photos WHERE " + selected, args)) {
      if (!row.moveToFirst()) throw PhotoMove.bindingChanged();
      rowId = row.getLong(0);
      sortTime = row.getLong(1);
      if (PhotoIdentity.sortTime(source.taken, sortTime, source.modified) != expected.sortTime())
        throw PhotoMove.bindingChanged();
    }
    if (db.update(
            "local_photos",
            retainedCopyIdentity(),
            selected + " AND rowid=? AND sort_time=?",
            new String[] {
              location,
              version,
              expected.archiveKey(),
              expected.tagSource(),
              Long.toString(rowId),
              Long.toString(sortTime)
            })
        != 1) throw PhotoMove.bindingChanged();
  }

  private static ContentValues retainedCopyIdentity() throws IOException {
    String duplicate = "retained-copy:" + UUID.randomUUID();
    ContentValues replacement = new ContentValues();
    replacement.put("archive_key", PhotoKeyDigest.sha256(duplicate));
    replacement.put("tag_source", duplicate);
    replacement.put("sort_time", 0);
    replacement.putNull("move_uri");
    return replacement;
  }

  void abandon(String rollbackTarget) throws IOException {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      Item item = next();
      if (rollbackTarget != null) {
        db.delete("local_photos", "move_uri=?", new String[] {rollbackTarget});
      } else if (item != null && item.stage() == REMAPPED) {
        // The verified target owns the history even if the original card is detached during
        // abandon.
        String sourceUri = PhotoMove.galleryUri(Uri.parse(item.source())).toString();
        String duplicate = "retained-copy:" + UUID.randomUUID();
        ContentValues replacement = new ContentValues();
        replacement.put("archive_key", PhotoKeyDigest.sha256(duplicate));
        replacement.put("tag_source", duplicate);
        replacement.put("sort_time", 0);
        replacement.putNull("move_uri");
        db.update(
            "local_photos",
            replacement,
            "archive_key=? AND tag_source=? AND "
                + "(substr(media_version,1,instr(media_version,char(10))-1)=? OR "
                + "(media_version='' AND substr(location,1,instr(location,char(10))-1)=?))",
            new String[] {
              item.identity().archiveKey(), item.identity().tagSource(), sourceUri, sourceUri
            });
      }
      clearBatch(db);
      db.execSQL("UPDATE revision SET value=value+1 WHERE id=1");
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  private void clearBatch(SQLiteDatabase db) {
    db.delete(items, null, null);
    db.delete(batches, null, null);
  }

  long revision() {
    try (Cursor row = getReadableDatabase().rawQuery("SELECT value FROM revision", null)) {
      row.moveToFirst();
      return row.getLong(0);
    }
  }

  private void setStage(Item item, int stage) {
    ContentValues values = new ContentValues();
    values.put("stage", stage);
    update(item, values);
  }

  private void update(Item item, ContentValues values) {
    SQLiteDatabase db = getWritableDatabase();
    if (!item.scopedLegacyMove()) {
      if (db.update(items, values, "source=?", new String[] {item.source()}) != 1)
        throw new IllegalStateException("Move journal entry is missing");
      return;
    }
    db.beginTransaction();
    try {
      if (!item.equals(next())
          || db.update(items, values, "source=?", new String[] {item.source()}) != 1)
        throw new IllegalStateException("The checked legacy move journal changed");
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }
}
