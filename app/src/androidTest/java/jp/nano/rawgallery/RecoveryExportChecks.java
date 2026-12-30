package jp.nano.rawgallery;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteDatabase;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipInputStream;
import org.json.JSONObject;

/** The fixture never uses the installed app's databases, preferences or originals. */
final class RecoveryExportChecks {
  private static final String URI = "content://media/external_primary/images/media/42";
  private static final String PATH = "storage://external_primary/DCIM/%E6%98%9F.jpg";
  private static final String KEY = "a".repeat(64);

  static void run(Context base) throws Exception {
    File root = Files.createTempDirectory(base.getCacheDir().toPath(), "records-").toFile();
    String prefs = "records-" + UUID.randomUUID();
    Context fixture =
        new ContextWrapper(base) {
          @Override
          public Context getApplicationContext() {
            return this;
          }

          @Override
          public File getDatabasePath(String name) {
            return new File(root, name);
          }

          @Override
          public SharedPreferences getSharedPreferences(String name, int mode) {
            if (!name.equals("rankings")) throw new AssertionError(name);
            return base.getSharedPreferences(prefs, mode);
          }
        };
    try {
      String digest = PhotoKeyDigest.sha256(KEY);
      if (!fixture
          .getSharedPreferences("rankings", 0)
          .edit()
          .putString("select-v1-" + digest, "1")
          .putString("select-v1-" + "b".repeat(64), "0")
          .putString("select-v1-private", "1")
          .commit()) throw new AssertionError();
      var fresh = read(fixture);
      if (root.list().length != 0
          || fresh.size() != 6
          || fresh.get("selections").length() != 1
          || !digest.equals(fresh.get("selections").getString("digest")))
        throw new AssertionError("fresh export");

      try (var db = create(fixture, "share-history.db")) {
        db.execSQL("CREATE TABLE history(photo,package,label)");
        db.execSQL(
            "INSERT INTO history VALUES(?, 'private', 'private'),(?, 'other', 'private')",
            new Object[] {KEY, KEY});
      }
      try (var db = create(fixture, GalleryIndex.FILE_NAME);
          var helper = new GalleryIndex(fixture)) {
        helper.onCreate(db);
        db.execSQL("INSERT INTO state(id,updated) VALUES(1,99)");
        db.execSQL(
            "INSERT INTO photos(ordinal,bundle,uri,name,folder,size,modified,taken,added,created)"
                + " VALUES(0,0,?,'星.jpg','DCIM/',5,7,0,0,0),"
                + "(1,1,?,'clip.mp4','DCIM/',5,7,0,0,0),"
                + "(2,2,'content://private/photo','secret.jpg','DCIM/',5,7,0,0,0)",
            new Object[] {URI, URI});
      }
      String location = PATH + "\n5:7";
      try (var db = create(fixture, "photo-moves.db")) {
        PhotoIdentityIndex.create(db);
        db.execSQL(
            "INSERT INTO local_photos VALUES(?, ?, ?, 'private', 0, NULL)",
            new Object[] {location, "staged-birth\n" + URI + "\n1400:abc\n7", KEY});
        db.execSQL(
            "CREATE TABLE staged_aliases(source_location,target_uri,target_path,bytes,sha,target_pin)");
        db.execSQL(
            "INSERT INTO staged_aliases VALUES(?,?,?,?,?,?)",
            new Object[] {
              location,
              URI,
              "external_primary:DCIM/星.jpg",
              5,
              KEY,
              "{\"volume\":\"external_primary\",\"epoch\":\"1400:abc\",\"added\":7,\"private\":9}"
            });
      }
      try (var db = create(fixture, "camera-content-history.db")) {
        db.execSQL("CREATE TABLE contents(dest_uri,stored_sha,stored_bytes,source_sha)");
        db.execSQL(
            "INSERT INTO contents VALUES(?,?,5,'private'),('https://private',?,5,'private')",
            new Object[] {URI, KEY, KEY});
      }
      var result = read(fixture);
      if (result.size() != 6
          || !result.get("history").getString("archive_key").equals(KEY)
          || !result.get("photos").getString("path").equals(PATH)
          || !result
              .get("photos")
              .getString("archive_key")
              .equals(
                  PhotoKeyDigest.sha256(PhotoIdentity.legacyArchiveInput("DCIM/", "星.jpg", 5, 7)))
          || !result.get("local").getString("location").equals(location)
          || !result.get("local").isNull("move_uri")
          || !result.get("aliases").getString("source_location").equals(location)
          || new JSONObject(result.get("aliases").getString("target_pin")).getLong("added") != 7
          || result.get("contents").getLong("stored_bytes") != 5)
        throw new AssertionError("recovery manifest");
      try (var db = create(fixture, "share-history.db")) {
        db.execSQL("DROP TABLE history");
      }
      try {
        read(fixture);
        throw new AssertionError("unexpected schema exported successfully");
      } catch (android.database.sqlite.SQLiteException expected) {
        // An existing unreadable ledger must stop the export.
      }
    } finally {
      base.deleteSharedPreferences(prefs);
      for (File file : root.listFiles()) Files.deleteIfExists(file.toPath());
      Files.delete(root.toPath());
    }
  }

  private static SQLiteDatabase create(Context context, String name) {
    return SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(name), null);
  }

  private static Map<String, JSONObject> read(Context fixture) throws Exception {
    var bytes = new ByteArrayOutputStream();
    RecoveryExport.write(fixture, bytes);
    var result = new HashMap<String, JSONObject>();
    try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
      for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
        var data = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int n;
        while ((n = zip.read(buffer)) > 0) data.write(buffer, 0, n);
        String line = data.toString("UTF-8");
        if (line.contains("private")
            || (!line.isEmpty() && line.indexOf('\n') != line.length() - 1))
          throw new AssertionError(entry.getName());
        if (!entry.getName().endsWith(".jsonl")) throw new AssertionError(entry.getName());
        String name = entry.getName().substring(0, entry.getName().length() - 6);
        if (result.put(name, line.isEmpty() ? new JSONObject() : new JSONObject(line)) != null)
          throw new AssertionError("duplicate ZIP entry");
      }
    }
    return result;
  }
}
