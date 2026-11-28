package jp.nano.rawgallery;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.widget.TextView;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** The real panel worker with a local, in-process synthetic document resolver. */
final class E2ExportDiagnosticChecks implements AutoCloseable {
  private static final String AUTHORITY = "com.android.externalstorage.documents";
  private static final String TOKEN = "synthetic-e2-document-no-diagnostic";
  private static final String DETAILS = "synthetic-e2-exception-text-no-diagnostic";
  private static final String PHASE = "e2.restore.export";
  private static final String FAILED = "復元先にオリジナルを書き出せませんでした";
  private static final byte[] ORIGINAL = {15, 75, -24, 16, 23, 66, 91};
  private static final byte[] EXISTING = {18, 49, -73};
  private static final Uri DENIED = document("denied"),
      READY = document("ready"),
      OCCUPIED = document("occupied");

  private final Instrumentation test;
  private final Context context;
  private final File root;
  private final File empty;
  private final File occupied;
  private final File events;
  private Context isolated;
  private E2SyncActivity activity;
  private E2Photos fixturePhotos;
  private E2Photos previousPhotos;
  private boolean photosSubstituted;
  private ExecutorService worker;
  private E2Panel panel;
  private E2RestorePicker picker;
  private TextView status;
  private Field busy;
  private DiagnosticLog.Recorder recorder;

  static void run(Instrumentation test) throws Exception {
    try (var fixture = new E2ExportDiagnosticChecks(test)) {
      fixture.verify();
    }
  }

  private E2ExportDiagnosticChecks(Instrumentation test) throws IOException {
    this.test = test;
    context = test.getTargetContext();
    root =
        Files.createTempDirectory(context.getCacheDir().toPath(), "diagnostic-e2-export-").toFile();
    empty = new File(root, "new-document");
    occupied = new File(root, "existing-document");
    events = new File(root, "diagnostics/events.jsonl");
  }

  private static Uri document(String name) {
    return DocumentsContract.buildDocumentUri(AUTHORITY, TOKEN + "-" + name);
  }

  private void verify() throws Exception {
    require(
        !context.getSharedPreferences("e2_connection", Context.MODE_PRIVATE).contains("connection")
            && !E2SyncJob.enabled(context)
            && !E2SyncJob.running(),
        "E2 export fixture requires an unconfigured synthetic app");
    require(DiagnosticLog.currentRecorder() == null, "unexpected recorder");
    Files.write(empty.toPath(), new byte[0]);
    Files.write(occupied.toPath(), EXISTING);
    var provider = new LocalDocuments(Map.of(READY, empty, OCCUPIED, occupied));
    var info = new ProviderInfo();
    info.authority = AUTHORITY;
    provider.attachInfo(context, info);
    var resolver = ContentResolver.wrap(provider);
    isolated =
        new ContextWrapper(context) {
          @Override
          public Context getApplicationContext() {
            return this;
          }

          @Override
          public ContentResolver getContentResolver() {
            return resolver;
          }

          @Override
          public File getFilesDir() {
            return root;
          }

          @Override
          public SharedPreferences getSharedPreferences(String name, int mode) {
            require(
                Set.of("diagnostics", "e2_connection", "e2_restored").contains(name),
                "unexpected synthetic preference store");
            return context.getSharedPreferences(preferences(name), mode);
          }
        };
    for (Uri uri : List.of(DENIED, READY, OCCUPIED)) {
      require(DocumentsContract.isDocumentUri(isolated, uri), "document URI admission");
    }
    fixturePhotos = new E2Photos(isolated);
    activity =
        (E2SyncActivity)
            test.startActivitySync(
                new Intent(context, E2SyncActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    panel = readField(activity, "panel", E2Panel.class);
    picker = readField(panel, "restorePicker", E2RestorePicker.class);
    status = readField(panel, "status", TextView.class);
    worker = readField(panel, "worker", ExecutorService.class);
    busy = field(E2Panel.class, "busy");
    Field photos = field(E2Panel.class, "photos");
    previousPhotos = (E2Photos) photos.get(panel);
    onMain(() -> photos.set(panel, fixturePhotos));
    photosSubstituted = true;
    boolean started;
    try {
      started = DiagnosticLog.startRecording(isolated);
    } finally {
      recorder = DiagnosticLog.currentRecorder();
    }
    require(started && recorder != null, "synthetic export recorder start");

    select("cancel", null, "復元先の選択を中止しました");
    require(provider.accesses().isEmpty(), "picker cancellation never opened a document");
    select("write-denied", DENIED, FAILED);
    require(
        provider.accesses().equals(List.of("denied:rw")) && Files.size(empty.toPath()) == 0,
        "denied export reached the real write open without a publication");

    select("success", READY, "オリジナルを復元しました");
    require(
        provider.accesses().equals(List.of("denied:rw", "ready:rw", "ready:r"))
            && Arrays.equals(ORIGINAL, Files.readAllBytes(empty.toPath())),
        "successful export writes and reopens identical bytes");

    select("nonempty", OCCUPIED, FAILED);
    require(
        provider.accesses().equals(List.of("denied:rw", "ready:rw", "ready:r", "occupied:rw"))
            && Arrays.equals(EXISTING, Files.readAllBytes(occupied.toPath())),
        "existing document is rejected before write or readback");
    stopRecording();
    require(!new File(root, "diagnostics/previous.jsonl").exists(), "unexpected fixture rotation");
    String raw = new String(Files.readAllBytes(events.toPath()), StandardCharsets.UTF_8);
    String safe =
        DiagnosticExportChecks.unzip(DiagnosticExport.capture(isolated)).get("events.jsonl");
    var classes = List.of("java.io.FileNotFoundException", "java.io.IOException");
    require(
        exceptions(raw).equals(classes) && exceptions(safe).equals(classes),
        "exactly one safe event per failed worker, none on cancellation or success");
  }

  private List<String> exceptions(String text) throws Exception {
    require(
        text != null
            && !text.contains(TOKEN)
            && !text.contains(DETAILS)
            && !text.contains(AUTHORITY)
            && !text.contains(root.getPath())
            && !text.contains(E2Archive.sha256(ORIGINAL)),
        "export diagnostics contain no fixture URI, message, path or source identifier");
    var result = new ArrayList<String>();
    for (String line : text.split("\n")) {
      var event = new JSONObject(line);
      if (!PHASE.equals(event.optString("phase"))) continue;
      require(
          "operation.exception".equals(event.getString("event"))
              && "failed".equals(event.getString("outcome"))
              && event.getLong("request") == 0,
          "diagnostic fields match the fixed export failure schema");
      Set<String> allowed =
          Set.of(
              "event",
              "phase",
              "outcome",
              "exception",
              "request",
              "seq",
              "ns",
              "session",
              "parent",
              "dropped",
              "thread");
      for (var keys = event.keys(); keys.hasNext(); ) {
        require(allowed.contains(keys.next()), "unexpected export diagnostic field");
      }
      result.add(event.getString("exception"));
    }
    return result;
  }

  private void select(String caseName, Uri destination, String message) throws Exception {
    File dir = Files.createDirectory(new File(root, caseName).toPath()).toFile();
    File staged = new File(dir, "original");
    Files.write(staged.toPath(), ORIGINAL);
    var file = new E2Photos.PreparedRestore(staged, ORIGINAL.length, E2Archive.sha256(ORIGINAL));
    E2Photos.holdForPicker(staged);
    onMain(
        () -> {
          require(picker.open(file, "image/jpeg", "Synthetic.jpg", intent -> {}), "stage picker");
          if (destination == null) panel.result(702, Activity.RESULT_CANCELED, null);
          else panel.result(702, Activity.RESULT_OK, new Intent().setData(destination));
        });
    long deadline = SystemClock.elapsedRealtime() + 10_000;
    boolean[] completed = {false};
    do {
      onMain(
          () ->
              completed[0] =
                  message.contentEquals(status.getText())
                      && !busy.getBoolean(panel)
                      && panel.retainedState() == null);
      if (completed[0]) break;
      SystemClock.sleep(20);
    } while (SystemClock.elapsedRealtime() < deadline);
    require(
        completed[0] && !dir.exists(),
        "panel result and staging disposal did not settle: " + caseName);
  }

  @FunctionalInterface
  private interface UiStep {
    void run() throws Exception;
  }

  private void onMain(UiStep step) throws Exception {
    Throwable[] failure = {null};
    test.runOnMainSync(
        () -> {
          try {
            step.run();
          } catch (Exception | Error error) {
            failure[0] = error;
          }
        });
    if (failure[0] instanceof Exception error) throw error;
    if (failure[0] instanceof Error error) throw error;
  }

  private void stopRecording() throws IOException {
    if (recorder == null) return;
    if (!DiagnosticLog.stopRecording(isolated, recorder)
        || DiagnosticLog.currentRecorder() != null) {
      throw new IOException("E2 export recorder stop unconfirmed");
    }
    recorder = null;
  }

  private String preferences(String name) {
    return root.getName() + "-" + name;
  }

  @Override
  public void close() throws Exception {
    if (activity != null) {
      onMain(activity::finish);
      test.waitForIdleSync();
      require(
          worker == null || worker.awaitTermination(10, TimeUnit.SECONDS),
          "E2 panel worker did not terminate");
    }
    stopRecording();
    require(DiagnosticLog.currentRecorder() == null, "fixture recorder still running");
    if (photosSubstituted) previousPhotos.close();
    else if (fixturePhotos != null) fixturePhotos.close();
    for (String name : List.of("diagnostics", "e2_connection", "e2_restored")) {
      String owned = preferences(name);
      File prefs = new File(context.getDataDir(), "shared_prefs");
      File xml = new File(prefs, owned + ".xml");
      File backup = new File(prefs, owned + ".xml.bak");
      if (!absent(xml, backup)) {
        require(
            context.deleteSharedPreferences(owned) && absent(xml, backup),
            "could not remove synthetic export preferences");
      }
    }
    for (String name : List.of("cancel", "write-denied", "success", "nonempty")) {
      File dir = new File(root, name);
      if (dir.isDirectory()) E2Photos.discard(new File(dir, "original"));
    }
    for (File path : List.of(empty, occupied, events, new File(root, "diagnostics"), root)) {
      Files.deleteIfExists(path.toPath());
    }
  }

  private static boolean absent(File file, File backup) {
    return Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        && Files.notExists(backup.toPath(), LinkOption.NOFOLLOW_LINKS);
  }

  private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
    Field field = type.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  private static <T> T readField(Object owner, String name, Class<T> type)
      throws ReflectiveOperationException {
    return type.cast(field(owner.getClass(), name).get(owner));
  }

  private static void require(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }

  private static final class LocalDocuments extends ContentProvider {
    private final Map<Uri, File> documents;
    private final List<String> attempts = new ArrayList<>();

    LocalDocuments(Map<Uri, File> documents) {
      this.documents = documents;
    }

    synchronized List<String> accesses() {
      return List.copyOf(attempts);
    }

    @Override
    public synchronized ParcelFileDescriptor openFile(Uri uri, String mode)
        throws FileNotFoundException {
      if (Looper.myLooper() == Looper.getMainLooper() || !("rw".equals(mode) || "r".equals(mode)))
        throw new FileNotFoundException("unexpected export thread or mode");
      if (DENIED.equals(uri)) {
        attempts.add("denied:" + mode);
        throw new FileNotFoundException(DETAILS + " " + uri + " " + documents.get(READY));
      }
      File file = documents.get(uri);
      require(file != null, "unexpected non-fixture document");
      attempts.add((READY.equals(uri) ? "ready:" : "occupied:") + mode);
      return ParcelFileDescriptor.open(
          file,
          "rw".equals(mode)
              ? ParcelFileDescriptor.MODE_READ_WRITE
              : ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public boolean onCreate() {
      return true;
    }

    @Override
    public String getType(Uri uri) {
      return "image/jpeg";
    }

    @Override
    public Cursor query(Uri uri, String[] columns, String selection, String[] args, String sort) {
      throw new AssertionError("unexpected query");
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
      throw new AssertionError("unexpected insert");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
      throw new AssertionError("unexpected update");
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
      throw new AssertionError("unexpected delete");
    }
  }
}
