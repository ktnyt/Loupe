package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.database.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import java.util.*;
import jp.nano.rawgallery.camera.*;

/** Generated metadata and an isolated in-memory provider; never seeds user history or media. */
final class CameraImportHistoryChecks {
  static void require(boolean value, String message) {
    if (!value) throw new AssertionError(message);
  }

  static String run(Instrumentation test) throws Exception {
    snapshot(test.getTargetContext());
    folder(test.getTargetContext());
    retryPaths(test.getTargetContext());
    return "PASS camera-import-history: Images/ORI Files snapshot, published destination classification, null/denied, folder and retry paths";
  }

  private static void retryPaths(Context target) {
    require(!ImportProgress.INSTANCE.getActive(), "retry checks require no live import");
    ProgressSnapshot original = new ProgressSnapshot();
    require(
        "cancelled".equals(CameraImportOutcome.resolve(true, true, true, 1)),
        "stop wins over transport failure");
    require(
        "failed".equals(CameraImportOutcome.resolve(false, true, true, 1)),
        "fatal error is not user cancellation");
    require(
        "cancelled".equals(CameraImportOutcome.resolve(false, true, false, 0)),
        "cancelled result stays cancelled");
    String prefs = "camera-import-retry-check-" + UUID.randomUUID();
    Context context =
        new ContextWrapper(target) {
          @Override
          public Context getApplicationContext() {
            return this;
          }

          @Override
          public android.content.SharedPreferences getSharedPreferences(String name, int mode) {
            return target.getSharedPreferences(prefs, mode);
          }
        };
    try {
      withInactiveProgress(
          () -> {
            ImportProgress.INSTANCE.begin("retry fixture");
            CameraImportMetrics metrics = new CameraImportMetrics(context, "fixture");
            metrics.beginAttempt();
            metrics.saved = 2;
            metrics.sourceBytes = 512;
            metrics.destinationBytes = 256;
            metrics.legacyBytes = 128;
            metrics.processed = 3;
            metrics.candidates = 5;
            metrics.content();
            metrics.recordAttempt("failed");
            require(
                ImportProgress.INSTANCE.getActive(),
                "attempt completion must not deactivate operation");
            require(
                ImportProgress.INSTANCE.getPhoto().getStage() == ImportProgress.PhotoStage.CONTENT,
                "attempt failure does not publish terminal UI");
            ImportProgress.INSTANCE.waiting("retrying");
            metrics.beginAttempt();
            require(
                metrics.saved == 2
                    && metrics.sourceBytes == 512
                    && metrics.destinationBytes == 256
                    && metrics.legacyBytes == 128,
                "committed work survives retries");
            require(
                metrics.processed == 0 && metrics.candidates == -1 && metrics.listed == -1,
                "classification is explicitly per attempt");
            ImportProgress.INSTANCE.begin("retry fixture");
            metrics.content();
            require(
                ImportProgress.INSTANCE.getPhoto().getSaved() == 2
                    && ImportProgress.INSTANCE.getPhoto().getSourceBytes() == 512,
                "republished cumulative totals survive begin");
            metrics.terminal(CameraImportOutcome.resolve(true, true, true, 1));
            require(
                !ImportProgress.INSTANCE.getActive()
                    && ImportProgress.INSTANCE.getPhoto().getStage()
                        == ImportProgress.PhotoStage.CANCELLED,
                "overall cancellation is terminal");
            String persisted =
                context.getSharedPreferences("camera_import_metrics", 0).getString("last", "");
            require(
                persisted.contains("outcome=cancelled")
                    && persisted.contains("scope=operation")
                    && persisted.contains("saved=2")
                    && persisted.contains("sourceBytes=512"),
                "overall metrics preserve work and cancellation");
          });
      original.requireUnchanged("successful retry fixture restores all progress fields");
      ImportProgress.INSTANCE.begin("active guard fixture");
      ProgressSnapshot active = new ProgressSnapshot();
      boolean[] entered = {false};
      boolean rejected = false;
      try {
        withInactiveProgress(() -> entered[0] = true);
      } catch (AssertionError expected) {
        rejected = true;
      }
      require(rejected && !entered[0], "active operation rejected before mutation");
      active.requireUnchanged("active guard preserves the live snapshot");
      original.restore();
      boolean injected = false;
      try {
        withInactiveProgress(
            () -> {
              ImportProgress.INSTANCE.begin("injected fixture");
              ImportProgress.INSTANCE.photoContent(1, 2, 1, 0, 42, 43);
              throw new InjectedFailure();
            });
      } catch (InjectedFailure expected) {
        injected = true;
      }
      require(injected, "failure-path assertion was injected");
      original.requireUnchanged("assertion failure restores all progress fields");
    } finally {
      original.restore();
      target.deleteSharedPreferences(prefs);
    }
  }

  private static final class InjectedFailure extends AssertionError {}

  private static void withInactiveProgress(Runnable test) {
    require(!ImportProgress.INSTANCE.getActive(), "progress fixture requires no live import");
    ProgressSnapshot before = new ProgressSnapshot();
    try {
      test.run();
    } finally {
      before.restore();
    }
  }

  private static final class ProgressSnapshot {
    final Map<java.lang.reflect.Field, Object> fields = new LinkedHashMap<>();

    ProgressSnapshot() {
      try {
        for (String name :
            new String[] {
              "photo",
              "active",
              "model",
              "done",
              "total",
              "lastMessage",
              "waiting",
              "status",
              "stopRequested",
              "completion"
            }) {
          java.lang.reflect.Field field = ImportProgress.class.getDeclaredField(name);
          field.setAccessible(true);
          fields.put(field, field.get(null));
        }
      } catch (ReflectiveOperationException e) {
        throw new AssertionError(e);
      }
    }

    void restore() {
      try {
        for (Map.Entry<java.lang.reflect.Field, Object> field : fields.entrySet())
          field.getKey().set(null, field.getValue());
      } catch (ReflectiveOperationException e) {
        throw new AssertionError(e);
      }
    }

    void requireUnchanged(String message) {
      try {
        for (Map.Entry<java.lang.reflect.Field, Object> field : fields.entrySet())
          require(
              Objects.equals(field.getValue(), field.getKey().get(null)),
              message + ": " + field.getKey().getName());
      } catch (ReflectiveOperationException e) {
        throw new AssertionError(e);
      }
    }
  }

  private static void folder(Context context) {
    String name = "camera-history-folder-test-" + UUID.randomUUID() + ".db";
    HistoryDb db = new HistoryDb(context, name);
    try {
      android.database.sqlite.SQLiteDatabase sql = db.getWritableDatabase();
      sql.execSQL(
          "INSERT INTO camera(model,serial,folder,mass_storage) VALUES('fixture','1','USB Storage',0)");
      sql.execSQL(
          "INSERT INTO imported(camera_model,camera_serial,file_name,file_size,shot_at,imported_at,dest_uri) VALUES('fixture','1','fixture.JPG',100,1,1,'existing')");
      require("USB Storage".equals(db.defaultPhotoFolder()), "folder survives last transport flag");
      sql.execSQL(
          "INSERT INTO camera(model,serial,folder,mass_storage) VALUES('unused','2','Unused',1)");
      require(
          "USB Storage".equals(db.defaultPhotoFolder()), "unused camera does not create ambiguity");
      sql.execSQL(
          "INSERT INTO imported(camera_model,camera_serial,file_name,file_size,shot_at,imported_at,dest_uri) VALUES('unused','2','fixture.JPG',100,1,1,'existing')");
      require(db.defaultPhotoFolder() == null, "conflicting used folders require fallback");
    } finally {
      db.close();
      context.deleteDatabase(name);
    }
  }

  private static final Uri IMAGES = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
  private static final Uri FILES = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL);

  private static final class Provider extends ContentProvider {
    final List<Uri> queries = new ArrayList<>();
    int bodies;
    Uri unavailable;
    boolean denied;

    @Override
    public boolean onCreate() {
      return true;
    }

    @Override
    public Cursor query(Uri u, String[] projection, String selection, String[] args, String sort) {
      throw new AssertionError("Expected bulk metadata query with explicit visibility");
    }

    @Override
    public Cursor query(Uri uri, String[] columns, Bundle args, CancellationSignal signal) {
      queries.add(uri);
      require(
          Arrays.equals(
                  columns, new String[] {"_id", "_size", "is_pending", "is_trashed", "volume_name"})
              && args.getInt(MediaStore.QUERY_ARG_MATCH_PENDING) == MediaStore.MATCH_INCLUDE
              && args.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED) == MediaStore.MATCH_INCLUDE,
          "Bulk metadata projection includes pending and trashed status");
      String selection = args.getString(ContentResolver.QUERY_ARG_SQL_SELECTION);
      String[] values = args.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS);
      if (IMAGES.equals(uri)) {
        require(selection == null && values == null, "Images query retains legacy coverage");
      } else {
        require(
            FILES.equals(uri)
                && "relative_path LIKE ? AND _display_name LIKE ? AND mime_type=? AND owner_package_name=?"
                    .equals(selection)
                && Arrays.equals(
                    values,
                    new String[] {
                      "Pictures/CameraSync/%",
                      "%.ori",
                      "application/octet-stream",
                      getContext().getPackageName()
                    }),
            "Files query is scoped to owned, managed ORI rows");
      }
      if (uri.equals(unavailable)) {
        if (denied) throw new SecurityException("denied");
        return null;
      }
      MatrixCursor c = new MatrixCursor(columns);
      if (IMAGES.equals(uri)) {
        c.addRow(new Object[] {11, 100, 0, 0, "external_primary"});
        c.addRow(new Object[] {12, 100, 1, 0, "external_primary"});
        c.addRow(new Object[] {13, 100, 0, 1, "external_primary"});
      } else {
        c.addRow(new Object[] {21, 120, 0, 0, "external_primary"});
        c.addRow(new Object[] {22, 121, 0, 0, "e777-1d15"});
        c.addRow(new Object[] {23, 120, 1, 0, "external_primary"});
        c.addRow(new Object[] {24, 120, 0, 1, "e777-1d15"});
        c.addRow(new Object[] {25, null, 0, 0, "external_primary"});
        c.addRow(new Object[] {26, 120, 0, 0, "external"});
      }
      return c;
    }

    @Override
    public String getType(Uri u) {
      return "image/jpeg";
    }

    @Override
    public Uri insert(Uri u, ContentValues v) {
      throw new AssertionError("unexpected insert");
    }

    @Override
    public int update(Uri u, ContentValues v, String s, String[] a) {
      throw new AssertionError("unexpected update");
    }

    @Override
    public int delete(Uri u, String s, String[] a) {
      throw new AssertionError("unexpected delete");
    }

    @Override
    public ParcelFileDescriptor openFile(Uri u, String m) {
      bodies++;
      throw new AssertionError("unexpected body read");
    }
  }

  private static void snapshot(Context target) {
    Provider provider = new Provider();
    ProviderInfo info = new ProviderInfo();
    info.authority = "media";
    provider.attachInfo(target, info);
    ContentResolver resolver = ContentResolver.wrap(provider);
    Context context =
        new ContextWrapper(target) {
          @Override
          public ContentResolver getContentResolver() {
            return resolver;
          }

          @Override
          public int checkSelfPermission(String permission) {
            return PackageManager.PERMISSION_GRANTED;
          }
        };
    Map<String, CameraImportHistoryPlan.Destination> snapshot =
        MediaSaver.INSTANCE.photoDestinationSnapshot(context);
    require(
        provider.queries.equals(List.of(IMAGES, FILES)) && provider.bodies == 0,
        "Exactly one metadata query per collection with zero body reads");
    require(
        snapshot != null && snapshot.get("content://media/external/images/media/11").published,
        "published URI");
    require(
        snapshot.get("content://media/external_primary/images/media/11").published,
        "volume URI alias");
    require(
        !snapshot.get("content://media/external/images/media/12").published, "pending excluded");
    require(
        !snapshot.get("content://media/external/images/media/13").published, "trashed excluded");
    require(
        !snapshot.containsKey("content://media/external/images/media/99"),
        "wrong URI not substituted");
    require(
        snapshot.get("content://media/external_primary/file/21").published
            && snapshot.get("content://media/e777-1d15/file/22").published
            && snapshot.get("content://media/e777-1d15/file/22").bytes == 121
            && !snapshot.get("content://media/external_primary/file/23").published
            && !snapshot.get("content://media/e777-1d15/file/24").published
            && !snapshot.containsKey("content://media/external_primary/file/25")
            && !snapshot.containsKey("content://media/external/file/21")
            && !snapshot.containsKey("content://media/external/file/26")
            && !snapshot.containsKey("content://media/external_primary/images/media/21"),
        "ORI rows retain their concrete volume, pending/trash status and Files namespace");
    // Feed the provider result into the same decision used during an SD scan.
    for (int id : List.of(11, 12, 13, 99)) {
      String uri = "content://media/external/images/media/" + id;
      var entry = new CameraImportHistoryPlan.Entry("photo.JPG", 100, 20, uri, false);
      var plan = new CameraImportHistoryPlan(List.of(entry), snapshot);
      require(
          plan.known("photo.JPG", 100, 20, false, null, -1) == (id == 11),
          "Only the exact published row can skip a content read: " + id);
    }
    for (Uri unavailable : List.of(IMAGES, FILES)) {
      provider.unavailable = unavailable;
      for (boolean denied : new boolean[] {false, true}) {
        provider.denied = denied;
        provider.queries.clear();
        require(
            MediaSaver.INSTANCE.photoDestinationSnapshot(context) == null
                && provider.queries.equals(
                    unavailable.equals(IMAGES) ? List.of(IMAGES) : List.of(IMAGES, FILES)),
            "Null or denial of either collection makes the complete snapshot unknown");
      }
    }
    provider.queries.clear();
    Context denied =
        new ContextWrapper(context) {
          @Override
          public int checkSelfPermission(String permission) {
            return PackageManager.PERMISSION_DENIED;
          }
        };
    require(
        MediaSaver.INSTANCE.photoDestinationSnapshot(denied) == null,
        "missing full permission is unknown");
    require(
        provider.queries.isEmpty() && provider.bodies == 0, "Missing permission prevents all I/O");
  }
}
