package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import java.io.File;
import java.io.FileNotFoundException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/** Delays actual Controls worker delivery while using only owned synthetic output targets. */
final class SdLatencyExportFixture {
  private static final String DOCUMENTS = "com.android.externalstorage.documents";
  private static final Uri TREE =
      DocumentsContract.buildTreeDocumentUri(DOCUMENTS, "primary:Download/LoupeFixture");
  private static final Uri FOLDER =
      DocumentsContract.buildDocumentUriUsingTree(TREE, DocumentsContract.getTreeDocumentId(TREE));
  private static final Uri PART =
      DocumentsContract.buildDocumentUriUsingTree(TREE, "primary:Download/LoupeFixture/test.part");
  private static final Uri PUBLISHED =
      DocumentsContract.buildDocumentUriUsingTree(TREE, "primary:Download/LoupeFixture/test.zip");
  private static final Uri DOWNLOADS = MediaStore.Downloads.getContentUri(PhotoStorage.PRIMARY);
  private static final Uri DOWNLOAD = ContentUris.withAppendedId(DOWNLOADS, 19343);

  private enum Change {
    UNCHANGED,
    STOP,
    REENABLE
  }

  static void run(Instrumentation test, Context app, Context logging) throws Exception {
    Field lastDestination = field(DiagnosticControls.class, "lastDestination");
    Field lastFailure = field(DiagnosticControls.class, "lastFailure");
    Object originalDestination = lastDestination.get(null), originalFailure = lastFailure.get(null);
    DashboardActivity activity =
        (DashboardActivity)
            test.startActivitySync(
                new Intent(app, DashboardActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    try {
      for (boolean folder : new boolean[] {true, false}) {
        for (Change change : Change.values()) {
          if (DiagnosticLog.currentRecorder() == null)
            require(DiagnosticLog.startRecording(logging), "start export fixture recorder");
          long capturedMarker = DiagnosticLog.id();
          DiagnosticLog.event("input.back", capturedMarker);
          var attempt =
              SdImportLatency.accept(SdImportLatency.input(), SdImportLatency.Action.SD_BUTTON);
          require(attempt != null, "create prepared export sentinel");
          SdImportLatency.end(attempt, SdImportLatency.End.COMPLETE, 0);
          var prepared = awaitCapture(logging, capturedMarker);
          Map<String, String> expected = zip(prepared.bytesForSave(logging));
          require(
              expected.containsKey(SdImportLatency.FILE),
              "precondition needs an actual captured SD entry");

          // The folder path holds the real ViewModel field while waiting for a chooser result.
          if (folder) setPending(test, activity, prepared);
          if (folder && change == Change.UNCHANGED) {
            DashboardActivity prior = activity;
            var monitor = test.addMonitor(DashboardActivity.class.getName(), null, false);
            try {
              TagDetailChecks.ui(test, prior::recreate);
              var recreated = test.waitForMonitorWithTimeout(monitor, 10000);
              require(
                  recreated instanceof DashboardActivity && recreated != prior,
                  "real Dashboard recreation for pending ZIP");
              activity = (DashboardActivity) recreated;
            } finally {
              test.removeMonitor(monitor);
            }
          }

          if (change != Change.UNCHANGED)
            require(
                DiagnosticLog.stopRecording(logging, DiagnosticLog.currentRecorder()),
                "change recording after preparation");
          if (change == Change.REENABLE) {
            require(DiagnosticLog.startRecording(logging), "re-enable before pending delivery");
            var newer =
                SdImportLatency.accept(
                    SdImportLatency.input(), SdImportLatency.Action.FORMAT_CONFIRMATION);
            require(newer != null, "create new-generation SD sentinel");
            SdImportLatency.end(newer, SdImportLatency.End.REJECTED, 0);
          }
          if (change != Change.STOP) {
            long later = DiagnosticLog.id();
            DiagnosticLog.event("input.back", later);
            var current = awaitCapture(logging, later);
            require(
                !zip(current.bytesForSave(logging)).equals(expected),
                "new recorder events did not change the live capture");
          }

          DiagnosticExport.Prepared held = folder ? takePending(test, activity) : prepared;
          require(held == prepared, "pending snapshot changed before delivery");
          var delivered = deliver(test, activity, logging, folder, held);
          var wanted = new LinkedHashMap<>(expected);
          if (change != Change.UNCHANGED) wanted.remove(SdImportLatency.FILE);
          require(
              delivered.equals(wanted),
              "worker delivery leaked stale SD data or replaced the captured generic entries");
        }
      }
    } finally {
      DashboardActivity closing = activity;
      TagDetailChecks.ui(
          test,
          () -> {
            closing.finish();
            try {
              lastDestination.set(null, originalDestination);
              lastFailure.set(null, originalFailure);
            } catch (IllegalAccessException error) {
              throw new AssertionError("restore diagnostic fixture feedback", error);
            }
          });
      test.waitForIdleSync();
    }
  }

  private static DiagnosticExport.Prepared awaitCapture(Context logging, long marker)
      throws Exception {
    long deadline = SystemClock.uptimeMillis() + 5000;
    do {
      var prepared = DiagnosticExport.prepare(logging);
      for (String file : new String[] {"events.jsonl", "previous.jsonl"}) {
        if (zip(prepared.bytesForSave(logging))
            .getOrDefault(file, "")
            .contains("\"request\":" + marker + ",")) return prepared;
      }
      SystemClock.sleep(20);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("ordinary capture marker did not reach the archive");
  }

  private static void setPending(
      Instrumentation test, DashboardActivity activity, DiagnosticExport.Prepared prepared) {
    TagDetailChecks.ui(test, () -> pending(activity, prepared));
  }

  private static DiagnosticExport.Prepared takePending(
      Instrumentation test, DashboardActivity activity) {
    DiagnosticExport.Prepared[] result = {null};
    TagDetailChecks.ui(test, () -> result[0] = pending(activity, null));
    return result[0];
  }

  private static DiagnosticExport.Prepared pending(
      DashboardActivity activity, DiagnosticExport.Prepared value) {
    try {
      Object controls = field(DashboardActivity.class, "diagnostics").get(activity);
      var state = method(DiagnosticControls.class, "state").invoke(controls);
      Field pending = field(DiagnosticControls.ExportState.class, "pending");
      var old = (DiagnosticExport.Prepared) pending.get(state);
      pending.set(state, value);
      return old;
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError("access real Dashboard export state", failure);
    }
  }

  private static Map<String, String> deliver(
      Instrumentation test,
      DashboardActivity activity,
      Context logging,
      boolean folder,
      DiagnosticExport.Prepared prepared)
      throws Exception {
    File file =
        Files.createTempFile(logging.getFilesDir().toPath(), "diagnostic-export-", ".zip").toFile();
    try {
      var adapter = new OwnedOutput(file, folder);
      var info = new ProviderInfo();
      info.authority = DOCUMENTS + ";media";
      adapter.attachInfo(logging, info);
      var wrapped = ContentResolver.wrap(adapter);
      Context destination =
          new ContextWrapper(logging) {
            @Override
            public ContentResolver getContentResolver() {
              return wrapped;
            }
          };
      var controls = field(DashboardActivity.class, "diagnostics").get(activity);
      var save =
          method(
              DiagnosticControls.class,
              "save",
              DiagnosticControls.ExportState.class,
              Context.class,
              Uri.class,
              DiagnosticExport.Prepared.class);
      Executor worker = (Executor) field(DiagnosticControls.class, "WORKER").get(null);
      var done = new CompletableFuture<Void>();
      worker.execute(
          () -> {
            try {
              save.invoke(
                  controls,
                  new DiagnosticControls.ExportState(),
                  destination,
                  folder ? TREE : null,
                  prepared);
              done.complete(null);
            } catch (ReflectiveOperationException failure) {
              done.completeExceptionally(failure);
            }
          });
      done.get(15, TimeUnit.SECONDS);
      test.waitForIdleSync();
      require(adapter.published, "actual diagnostic destination did not publish");
      return zip(Files.readAllBytes(file.toPath()));
    } finally {
      Files.deleteIfExists(file.toPath());
    }
  }

  private static Map<String, String> zip(byte[] bytes) throws Exception {
    return DiagnosticExportChecks.unzip(bytes);
  }

  private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
    Field field = type.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  private static Method method(Class<?> type, String name, Class<?>... parameterTypes)
      throws ReflectiveOperationException {
    Method method = type.getDeclaredMethod(name, parameterTypes);
    method.setAccessible(true);
    return method;
  }

  private static void require(boolean condition, String description) {
    if (!condition) {
      android.util.Log.e("LoupeSdLatencyFixture", description);
      throw new AssertionError(description);
    }
  }

  /** Isolated backing file. No operation is forwarded to a provider on the emulator. */
  private static final class OwnedOutput extends ContentProvider {
    private final File file;
    private final boolean folder;
    private boolean created, opened, published;

    OwnedOutput(File file, boolean folder) {
      this.file = file;
      this.folder = folder;
    }

    @Override
    public boolean onCreate() {
      return true;
    }

    @Override
    public String getType(Uri uri) {
      return "application/zip";
    }

    @Override
    public Cursor query(Uri uri, String[] columns, String where, String[] args, String order) {
      if (folder
          && DocumentsContract.buildChildDocumentsUriUsingTree(
                  TREE, DocumentsContract.getTreeDocumentId(TREE))
              .equals(uri)) {
        require(
            !created
                && columns.length == 1
                && DocumentsContract.Document.COLUMN_DISPLAY_NAME.equals(columns[0]),
            "list only names in the owned folder before creating the export");
        return new MatrixCursor(columns);
      }
      require(
          folder ? FOLDER.equals(uri) || PUBLISHED.equals(uri) : DOWNLOAD.equals(uri),
          "query own export item");
      var result = new MatrixCursor(columns);
      result.addRow(new Object[] {folder && FOLDER.equals(uri) ? "fixture" : "fixture.zip"});
      return result;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
      require(
          !folder
              && DOWNLOADS.equals(uri)
              && !created
              && values.getAsInteger(MediaStore.MediaColumns.IS_PENDING) == 1,
          "create pending owned download");
      created = true;
      return DOWNLOAD;
    }

    @Override
    public int update(Uri uri, ContentValues values, String where, String[] args) {
      require(
          !folder
              && DOWNLOAD.equals(uri)
              && opened
              && !published
              && values.getAsInteger(MediaStore.MediaColumns.IS_PENDING) == 0,
          "publish only the completed download");
      published = true;
      return 1;
    }

    @Override
    public Bundle call(String operation, String argument, Bundle extras) {
      require(folder, "unexpected provider call for Downloads fixture");
      var result = new Bundle();
      Uri target = extras.getParcelable("uri", Uri.class);
      switch (operation) {
        case "android:createDocument" -> {
          require(!created && FOLDER.equals(target), "create only within the owned fixture tree");
          created = true;
          result.putParcelable("uri", PART);
        }
        case "android:renameDocument" -> {
          require(
              opened && !published && PART.equals(target),
              "rename only the completed fixture file");
          published = true;
          result.putParcelable("uri", PUBLISHED);
        }
        default -> throw new AssertionError("unexpected diagnostic document operation");
      }
      return result;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
      require(
          created && !opened && (folder ? PART : DOWNLOAD).equals(uri) && "w".equals(mode),
          "open only the newly created fixture file");
      opened = true;
      return ParcelFileDescriptor.open(
          file, ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_TRUNCATE);
    }

    @Override
    public int delete(Uri uri, String where, String[] args) {
      require(created && !folder && DOWNLOAD.equals(uri), "remove only the fixture download");
      return 1;
    }
  }
}
