package jp.nano.rawgallery;

import android.content.Context;
import android.database.MatrixCursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import java.util.Set;

/** Synthetic MediaStore and document rows. No user photos or account required. */
final class StorageBackupChecks {
  private static final String VOLUME = "abcd-1234";
  private static final String FOLDER = "DCIM/Camera/";
  private static final String NAME = "capture.orf";

  static void run(Context context) throws Exception {
    var source =
        new PhotoRepository.Photo(
            Uri.parse("content://media/external/file/22"), NAME, FOLDER, 800, 130, 0);
    var candidate = new E2AutoSync.Candidate(source, VOLUME, "epoch", 51);
    var keys = Set.of(E2AutoSync.key(candidate, "test", "51"));
    var documents = new StorageBackup.Documents(context, VOLUME, () -> false);
    var backup = new StorageBackup(VOLUME, "test", keys, documents);
    var local = Uri.parse("content://media/abcd-1234/file/22");
    var indexed =
        new PhotoRepository.Photo(
            local,
            NAME,
            FOLDER,
            800,
            130,
            0,
            0,
            0,
            null,
            null,
            new ShareSourceRevision("epoch", 19, 51));
    expect(StorageBackup.Result.MATCH, backup.classify(indexed));
    expect(
        StorageBackup.Result.NO_MATCH, new StorageBackup(VOLUME, "other", keys).classify(indexed));
    expect(StorageBackup.Result.UNKNOWN, backup.classify(source));

    var document = photo("ABCD-1234", 800, 130);
    try (var rows =
        new MatrixCursor(
            new String[] {
              "_id",
              "relative_path",
              "_display_name",
              "_size",
              "date_modified",
              "generation_modified",
              "volume_name"
            })) {
      rows.addRow(new Object[] {22, FOLDER, NAME, 800, 130, 51, VOLUME});
      documents.read(rows, "epoch");
      expect(StorageBackup.Result.MATCH, backup.classify(document));
      expect(StorageBackup.Result.UNKNOWN, backup.classify(photo("FFFF-1234", 800, 130)));
      expect(StorageBackup.Result.UNKNOWN, backup.classify(photo("ABCD-1234", 801, 130)));
      expect(StorageBackup.Result.UNKNOWN, backup.classify(photo("ABCD-1234", 800, 131)));
      rows.moveToPosition(-1);
      documents.read(rows, "new-epoch");
      expect(StorageBackup.Result.NO_MATCH, backup.classify(document));
      rows.addRow(new Object[] {23, FOLDER, NAME, 800, 130, 51, VOLUME});
      rows.moveToPosition(-1);
      documents.read(rows, "epoch");
      expect(StorageBackup.Result.UNKNOWN, backup.classify(document));
    }
  }

  private static PhotoRepository.Photo photo(String volume, long size, long modified) {
    var uri =
        DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents", volume + ":" + FOLDER + NAME);
    return new PhotoRepository.Photo(uri, NAME, volume + ":" + FOLDER, size, modified, 0);
  }

  private static void expect(StorageBackup.Result expected, StorageBackup.Result actual) {
    if (expected != actual) throw new AssertionError("expected " + expected + ", got " + actual);
  }
}
