package jp.nano.rawgallery;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.io.IOException;
import java.util.*;

/**
 * Durable SHA-256 identity. Legacy keys are pointers to existing, independently editable data.
 * Neither this catalog nor its file cache grants permission to move or delete a photo.
 */
final class PhotoContents extends SQLiteOpenHelper {
  record Identity(
      String sha,
      long bytes,
      String selection,
      String history,
      String previous,
      Set<String> aliases) {
    Identity(String sha, long bytes, String selection, String history, String previous) {
      this(sha, bytes, selection, history, previous, Set.of());
    }

    Identity resolved(Set<String> keys, RankingStore.Snapshot ranks) throws IOException {
      var all = new HashSet<>(keys);
      all.add(selection);
      all.add(history);
      all.add(previous);
      return new Identity(
          sha, bytes, ranks.preferred(selection, all), history, previous, Set.copyOf(all));
    }
  }

  record FileKey(String sha, String witness) {}

  PhotoContents(Context context) {
    this(context, "photo-contents.db");
  }

  PhotoContents(Context context, String name) {
    super(context, name, null, 2);
    setWriteAheadLoggingEnabled(true);
  }

  @Override
  public void onCreate(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE identities(sha TEXT PRIMARY KEY NOT NULL, bytes INTEGER NOT NULL CHECK(bytes>0), selection TEXT NOT NULL UNIQUE, history TEXT NOT NULL, previous TEXT NOT NULL)");
    db.execSQL(
        "CREATE TABLE files(snapshot TEXT PRIMARY KEY NOT NULL, sha TEXT NOT NULL, witness TEXT NOT NULL)");
    db.execSQL("CREATE INDEX file_content ON files(sha)");
    createAliases(db);
  }

  private static void createAliases(SQLiteDatabase db) {
    db.execSQL("CREATE TABLE verified_aliases(alias TEXT PRIMARY KEY NOT NULL, sha TEXT NOT NULL)");
  }

  Map<String, String> aliases() {
    var result = new HashMap<String, String>();
    try (var rows =
        getReadableDatabase().rawQuery("SELECT alias,sha FROM verified_aliases", null)) {
      while (rows.moveToNext()) result.put(rows.getString(0), rows.getString(1));
    }
    return result;
  }

  void remember(Map<String, String> additions) {
    if (additions.isEmpty()) return;
    var db = getWritableDatabase();
    db.beginTransaction();
    try {
      for (var entry : additions.entrySet()) {
        db.execSQL(
            "INSERT OR IGNORE INTO verified_aliases SELECT ?,sha FROM identities WHERE sha=?",
            new Object[] {entry.getKey(), entry.getValue()});
      }
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  @Override
  public void onUpgrade(SQLiteDatabase db, int before, int after) {
    if (before == 1 && after == 2) createAliases(db);
    else throw new IllegalStateException("Unknown content catalog version");
  }

  static String token(StagedFileWitness w) {
    return w.device()
        + ":"
        + w.inode()
        + ":"
        + w.size()
        + ":"
        + w.changed().tv_sec
        + ":"
        + w.changed().tv_nsec
        + ":"
        + w.modified().tv_sec
        + ":"
        + w.modified().tv_nsec;
  }

  Map<String, Identity> records() {
    var result = new HashMap<String, Identity>();
    try (var rows =
        getReadableDatabase()
            .rawQuery("SELECT sha,bytes,selection,history,previous FROM identities", null)) {
      while (rows.moveToNext())
        result.put(
            rows.getString(0),
            new Identity(
                rows.getString(0),
                rows.getLong(1),
                rows.getString(2),
                rows.getString(3),
                rows.getString(4)));
    }
    return result;
  }

  Map<String, FileKey> files() {
    var result = new HashMap<String, FileKey>();
    try (var rows =
        getReadableDatabase().rawQuery("SELECT snapshot,sha,witness FROM files", null)) {
      while (rows.moveToNext())
        result.put(rows.getString(0), new FileKey(rows.getString(1), rows.getString(2)));
    }
    return result;
  }

  void save(Collection<Identity> added, Map<String, FileKey> cache) throws IOException {
    var db = getWritableDatabase();
    db.beginTransaction();
    try {
      var blocked = new HashSet<String>();
      var existing = records();
      for (var id : added) {
        if (existing.containsKey(id.sha) && !existing.get(id.sha).equals(id)) {
          blocked.add(id.sha);
          continue;
        }
        if (id.bytes <= 0
            || !id.sha.matches("[0-9a-f]{64}")
            || !id.selection.matches("[0-9a-f]{64}")
            || !id.history.matches("[0-9a-f]{64}")
            || !id.previous.matches("[0-9a-f]{64}"))
          throw new IOException("Invalid photo identity");
        db.execSQL(
            "INSERT OR IGNORE INTO identities VALUES(?,?,?,?,?)",
            new Object[] {id.sha, id.bytes, id.selection, id.history, id.previous});
      }
      for (var entry : cache.entrySet()) {
        var file = entry.getValue();
        if (blocked.contains(file.sha)) continue;
        db.execSQL(
            "INSERT OR REPLACE INTO files SELECT ?,sha,? FROM identities WHERE sha=?",
            new Object[] {entry.getKey(), file.witness, file.sha});
      }
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }
}
