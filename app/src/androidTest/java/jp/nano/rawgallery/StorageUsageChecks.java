package jp.nano.rawgallery;

import android.content.Context;
import android.content.ContextWrapper;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import java.io.File;
import java.util.Set;

/** Isolated gallery rows, including a document tree and a stale version of an E2 receipt. */
final class StorageUsageChecks {
  static void run(Context base) throws Exception {
    File file = File.createTempFile("storage-check-", ".db", base.getCacheDir());
    Context fixture =
        new ContextWrapper(base) {
          @Override
          public File getDatabasePath(String name) {
            return GalleryIndex.FILE_NAME.equals(name) ? file : super.getDatabasePath(name);
          }

          @Override
          public android.content.SharedPreferences getSharedPreferences(String name, int mode) {
            return super.getSharedPreferences(file.getName(), mode);
          }

          @Override
          public Context getApplicationContext() {
            return this;
          }
        };
    String volume = "abcd-1234";
    try {
      try (var db = SQLiteDatabase.openOrCreateDatabase(file, null);
          var schema = new GalleryIndex(fixture)) {
        schema.onCreate(db);
        db.execSQL("INSERT INTO state (id,updated) VALUES (1,1234)");
        String add =
            "INSERT INTO photos (ordinal,bundle,uri,name,folder,size,modified,taken) VALUES (?,?,?,?,'DCIM/',?,0,0)";
        db.execSQL(add, new Object[] {1, 1, "content://media/abcd-1234/file/24", "a.dng", 50});
        db.execSQL(add, new Object[] {2, 2, "content://media/external/file/25", "b.jpg", 500});
        db.execSQL(add, new Object[] {3, 3, "content://media/abcd-1234/file/26", "c.mp4", 5000});
        db.execSQL(
            add,
            new Object[] {
              4,
              4,
              "content://com.android.externalstorage.documents/tree/ABCD-1234%3ADCIM/document/ABCD-1234%3ADCIM%2Fd.orf",
              "d.orf",
              70
            });
      }
      var photos = StoragePhotos.read(fixture, volume, () -> false);
      if (photos.count() != 2 || photos.bytes() != 120 || photos.backedUpUnselectedBytes() != -1)
        throw new AssertionError(
            "selected volume must include both local still sources only: " + photos);
      var original =
          new PhotoRepository.Photo(
              Uri.parse("content://media/external/file/24"), "a.dng", "DCIM/", 50, 0, 0);
      var candidate = new E2AutoSync.Candidate(original, volume, "epoch", 17);
      var backup =
          new StorageBackup(volume, "test", Set.of(E2AutoSync.key(candidate, "test", "17")));
      var local = Uri.parse("content://media/abcd-1234/file/24");
      for (long version : new long[] {17, 18}) {
        var p =
            new PhotoRepository.Photo(
                local,
                "a.dng",
                "DCIM/",
                50,
                0,
                0,
                0,
                0,
                null,
                new MediaRevision(local, "epoch", 10, version));
        if (backup.matches(p) != (version == 17))
          throw new AssertionError("receipt must match exact indexed revision");
      }
    } finally {
      SQLiteDatabase.deleteDatabase(file);
      base.deleteSharedPreferences(file.getName());
    }
  }
}
