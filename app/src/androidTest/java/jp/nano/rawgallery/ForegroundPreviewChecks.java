package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ProviderInfo;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.LruCache;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/** The same synthetic gallery comparison is used by both instrumentation APKs. */
public final class ForegroundPreviewChecks {
  private static final String AUTHORITY = "jp.nano.rawgallery.foreground-fixture";
  private static final int WIDTH = 96, HEIGHT = 64, TIMEOUT_SECONDS = 10;

  /** The runner may only report these fixed fixture assertions to the caller. */
  public static final class Failure extends AssertionError {
    private Failure(String phase) {
      super(phase);
    }
  }

  public static String run(Instrumentation test, boolean expectedSerial) throws Exception {
    require("ranchu".equals(Build.HARDWARE), "synthetic viewer requires a dedicated AVD");
    Context target = test.getTargetContext();
    try (Directories directories =
        new Directories(
            Files.createTempDirectory(target.getCacheDir().toPath(), "foreground-preview-"))) {
      File a = directories.writeRaw("held.tiff");
      File b = directories.writeRaw("selected.tiff");
      File c = directories.writeRaw("normal.tiff");
      Uri root = Uri.parse("content://" + AUTHORITY + "/" + directories.work.getFileName());
      var held = photo(Uri.withAppendedPath(root, "held"), a);
      var selected = photo(Uri.fromFile(b), b);
      var normal = photo(Uri.withAppendedPath(root, "normal"), c);
      File originals = new File(target.getCacheDir(), "originals");
      String originalKey = ArchiveStore.key(selected);
      File original =
          new File(originals, originalKey + "." + RawFormats.originalExtension(selected.name));
      File partial = new File(originals, originalKey + ".part");
      require(!original.exists() && !partial.exists(), "selected original cache miss");
      directories.original = original;
      directories.partial = partial;

      var sources =
          new Sources(
              held.uri,
              normal.uri,
              Map.of(
                  held.uri, a, selected.uri, b, normal.uri, c, Uri.fromFile(original), original));
      ProviderInfo info = new ProviderInfo();
      info.authority = AUTHORITY;
      sources.attachInfo(target, info);
      ContentResolver resolver = ContentResolver.wrap(sources);
      Context fixture =
          new ContextWrapper(target) {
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
              return directories.work.toFile();
            }

            @Override
            public File getCacheDir() {
              return directories.work.toFile();
            }
          };
      var repository = new PhotoRepository(fixture);
      try (Recording recording = new Recording(target, fixture)) {
        recording.start();
        return compare(
            test, repository, sources, recording, held, selected, normal, expectedSerial);
      }
    }
  }

  private static String compare(
      Instrumentation test,
      PhotoRepository repository,
      Sources sources,
      Recording recording,
      PhotoRepository.Photo held,
      PhotoRepository.Photo selected,
      PhotoRepository.Photo normal,
      boolean expectedSerial)
      throws Exception {
    MainActivity activity =
        (MainActivity)
            test.startActivitySync(
                new Intent(test.getTargetContext(), MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    long normalOwner = DiagnosticLog.id();
    FutureTask<PhotoRepository.Preview> normalResult =
        new FutureTask<>(
            () -> {
              long previous = DiagnosticLog.use(normalOwner);
              try {
                return repository.preview(normal);
              } finally {
                DiagnosticLog.use(previous);
              }
            });
    Thread normalWorker = new Thread(normalResult, "foreground-fixture-normal");
    Bitmap tile = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
    tile.eraseColor(Color.GREEN);
    try {
      settleInitialIndex(test, activity);
      recording.requireCold(repository, held);
      recording.requireCold(repository, selected);
      recording.requireCold(repository, normal);
      long startNs = SystemClock.elapsedRealtimeNanos();
      ui(
          test,
          () -> {
            activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            set(activity, "repository", repository);
            set(activity, "photos", List.of(held, selected));
            set(activity, "bundles", List.of(List.of(0), List.of(1)));
            set(activity, "albumFolder", null);
            set(activity, "filter", "すべて");
            set(activity, "rankFilter", 0);
            set(activity, "burstMembers", null);
            set(activity, "selecting", false);
            set(activity, "pendingRestore", null);
            set(
                activity,
                "indexedBurstGapMillis",
                BurstGapSettings.readMillis(SettingsRepository.open(activity)));
            thumbnailCache(activity).put(PreviewPlaceholders.key(selected) + ":400", tile);
            call(activity, "gallery");
          });
      require(
          sources.aEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
          "gallery RAW reached provider");
      await(
          "held provider is inside real gallery generation",
          () -> waitingInRepository(sources.aThread));
      normalWorker.start();
      await(
          "second normal RAW actually waits",
          () -> {
            require(
                sources.normalEntered.getCount() == 1 && !normalResult.isDone(),
                "normal cache miss bypassed the occupied normal generation slot");
            return waitingInRepository(normalWorker)
                && recording.events(startNs).stream()
                    .anyMatch(
                        e ->
                            event(e, "repository.preview.start")
                                && e.optLong("parent") == normalOwner);
          });
      recording.requireCold(repository, selected);
      require(sources.selectedEntered.getCount() == 1, "gallery tile did not open selected RAW");

      AtomicReference<ThumbnailCell> cell = new AtomicReference<>();
      await(
          "the selected normal gallery cell is visible",
          () -> {
            ui(test, () -> cell.set(findCell((View) field(activity, "grid"), selected.name)));
            return cell.get() != null;
          });
      long[] request = {0};
      ui(
          test,
          () -> {
            ThumbnailCell selectedCell = cell.get();
            require(
                selectedCell.isShown()
                    && selectedCell.image.getDrawable() instanceof BitmapDrawable drawable
                    && drawable.getBitmap() == tile,
                "selected gallery cell shows the seeded 400px entry");
            require(
                selectedCell.performClick(), "actual gallery cell listener accepted the selection");
            require(
                Boolean.TRUE.equals(field(activity, "detail"))
                    && ((Integer) field(activity, "index")) == 1,
                "the viewer opened the selected photo");
            Object trace = field(activity, "viewerTrace");
            require(trace != null, "gallery viewer has an active trace");
            request[0] = (Long) field(trace, "request");
          });

      if (expectedSerial) {
        await(
            "serial viewer actually waits in admission",
            () -> {
              ViewerEvents viewer = new ViewerEvents(recording.events(startNs), request[0]);
              require(
                  !viewer.committed() && sources.selectedEntered.getCount() == 1,
                  "serial viewer started source generation while A held admission");
              return viewer.serialWaiting() && sources.aReturned.getCount() == 1;
            });
        sources.releaseA.countDown();
        await(
            "serial viewer commits a real RAW image after release",
            () -> new ViewerEvents(recording.events(startNs), request[0]).committed());
      } else {
        await(
            "reserved viewer commits real RAW image before normal release",
            () -> new ViewerEvents(recording.events(startNs), request[0]).committed());
        require(
            sources.aReturned.getCount() == 1
                && sources.normalEntered.getCount() == 1
                && !normalResult.isDone(),
            "viewer commit occurred while the normal slot remained occupied");
        sources.releaseA.countDown();
      }
      require(sources.selectedEntered.getCount() == 0, "the selected RAW descriptor was opened");
      PhotoRepository.Preview follower = normalResult.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      require(
          sources.normalEntered.getCount() == 0 && follower.file.isFile(),
          "normal follower generated a preview after release");
      require(
          sources.aReturned.getCount() == 0 && !sources.aTimedOut,
          "held RAW released by the fixture, not the provider deadline");
      return "PASS foreground preview: "
          + (expectedSerial ? "serial waited, then committed" : "viewer committed before release")
          + "; normal slot held; grid tile seeded; selected RAW cold; natural hardware frame.\n";
    } finally {
      sources.releaseA.countDown();
      normalWorker.interrupt();
      try {
        ui(test, activity::finish);
        test.waitForIdleSync();
        for (String pool : List.of("images", "scans", "actions")) {
          require(
              ((ExecutorService) field(activity, pool))
                  .awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS),
              "activity workers stopped");
        }
      } finally {
        normalWorker.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        tile.recycle();
        require(!normalWorker.isAlive(), "fixture normal worker stopped");
      }
    }
  }

  private static void settleInitialIndex(Instrumentation test, MainActivity activity)
      throws Exception {
    ui(
        test,
        () -> {
          activity
              .getContentResolver()
              .unregisterContentObserver((ContentObserver) field(activity, "mediaObserver"));
          ((Handler) field(activity, "main"))
              .removeCallbacks((Runnable) field(activity, "mediaChanged"));
        });
    ExecutorService scans = (ExecutorService) field(activity, "scans");
    ThreadPoolExecutor images = (ThreadPoolExecutor) field(activity, "images");
    await(
        "initial index and images settled",
        () -> {
          GalleryIndex.WORKER.submit(() -> {}).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
          scans.submit(() -> {}).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
          test.waitForIdleSync();
          boolean[] idleIndex = {false};
          ui(
              test,
              () ->
                  idleIndex[0] = !((Boolean) field(field(activity, "refreshRequests"), "running")));
          return idleIndex[0] && images.getQueue().isEmpty() && images.getActiveCount() == 0;
        });
  }

  private static boolean waitingInRepository(Thread thread) {
    if (thread == null) return false;
    Thread.State state = thread.getState();
    return (state == Thread.State.BLOCKED
            || state == Thread.State.TIMED_WAITING
            || state == Thread.State.WAITING)
        && java.util.Arrays.stream(thread.getStackTrace())
            .anyMatch(
                x ->
                    PhotoRepository.class.getName().equals(x.getClassName())
                        && "preview".equals(x.getMethodName()));
  }

  private static ThumbnailCell findCell(View view, String name) {
    if (view instanceof ThumbnailCell cell
        && cell.isShown()
        && cell.getContentDescription() != null
        && cell.getContentDescription().toString().startsWith(name + "、")) return cell;
    if (view instanceof ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++) {
        var result = findCell(group.getChildAt(i), name);
        if (result != null) return result;
      }
    }
    return null;
  }

  private record ViewerEvents(List<JSONObject> rows, long request) {
    private JSONObject open() {
      return rows.stream()
          .filter(
              e ->
                  e.optLong("request") == request
                      && event(e, "viewer.open")
                      && "grid".equals(e.optString("origin")))
          .findFirst()
          .orElse(null);
    }

    boolean serialWaiting() {
      JSONObject open = open();
      if (open == null) return false;
      List<JSONObject> session =
          rows.stream()
              .filter(e -> open.optString("session").equals(e.optString("session")))
              .toList();
      JSONObject started =
          session.stream()
              .filter(
                  e ->
                      e.optLong("request") == request
                          && event(e, "viewer.start")
                          && "preview".equals(e.optString("stage")))
              .findFirst()
              .orElse(null);
      if (started == null) return false;
      long owner = started.optLong("parent");
      if (owner <= 0
          || session.stream()
              .noneMatch(
                  e ->
                      e.optLong("request") == owner
                          && event(e, "task.start")
                          && "MainActivity.actions".equals(e.optString("pool")))) return false;
      for (JSONObject span : session) {
        if (!event(span, "repository.preview.start")
            || span.optLong("parent") != owner
            || span.optLong("seq") <= started.optLong("seq")) continue;
        for (JSONObject attempt : session) {
          if (event(attempt, "repository.admission_start")
              && "serial".equals(attempt.optString("lane"))
              && attempt.optLong("parent") == span.optLong("request")
              && session.stream()
                  .noneMatch(
                      e ->
                          event(e, "repository.admission_end")
                              && e.optLong("request") == attempt.optLong("request"))) {
            return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(
                    thread ->
                        thread.getId() == started.optLong("thread")
                            && thread.getState() == Thread.State.BLOCKED
                            && waitingInRepository(thread));
          }
        }
      }
      return false;
    }

    boolean committed() {
      JSONObject open = open();
      if (open == null) return false;
      for (String stage : List.of("preview", "original")) {
        long decoded = 0, bound = 0, drawn = 0;
        for (JSONObject e : rows) {
          long seq = e.optLong("seq");
          if (e.optLong("request") != request
              || seq <= open.optLong("seq")
              || !open.optString("session").equals(e.optString("session"))
              || !stage.equals(e.optString("stage"))) continue;
          if (event(e, "viewer.decoded")
              && e.optInt("width") == WIDTH
              && e.optInt("height") == HEIGHT) decoded = seq;
          if (event(e, "viewer.bind") && decoded > 0 && seq > decoded) bound = seq;
          if (event(e, "viewer.draw") && e.optBoolean("hardware") && bound > 0 && seq > bound)
            drawn = seq;
          if (event(e, "viewer.frame_commit")
              && drawn > 0
              && seq > drawn
              && e.optLong("dropped") == open.optLong("dropped")) return true;
        }
      }
      return false;
    }
  }

  private static final class Recording implements AutoCloseable {
    private final Context target, fixture;
    private final SharedPreferences settings;
    private final boolean hadSetting, previousSetting;
    private DiagnosticLog.Recorder recorder;
    private File folder;
    private boolean attempted;

    Recording(Context target, Context fixture) {
      this.target = target;
      this.fixture = fixture;
      settings = target.getSharedPreferences("diagnostics", Context.MODE_PRIVATE);
      hadSetting = settings.contains("record");
      previousSetting = settings.getBoolean("record", false);
    }

    void start() {
      recorder = DiagnosticLog.currentRecorder();
      folder = new File(target.getFilesDir(), "diagnostics");
      if (recorder == null) {
        attempted = true;
        require(DiagnosticLog.startRecording(fixture), "start isolated diagnostic record");
        recorder = DiagnosticLog.currentRecorder();
        folder = new File(fixture.getFilesDir(), "diagnostics");
      }
      require(recorder != null, "fixture recorder active");
    }

    List<JSONObject> events(long since) throws Exception {
      require(DiagnosticLog.currentRecorder() == recorder, "the same fixture recorder is active");
      List<String> lines = new ArrayList<>();
      synchronized (DiagnosticLog.FILES) {
        for (String name : List.of("previous.jsonl", "events.jsonl")) {
          File log = new File(folder, name);
          if (log.isFile()) lines.addAll(Files.readAllLines(log.toPath()));
        }
      }
      List<JSONObject> result = new ArrayList<>();
      for (String line : lines) {
        if (!line.contains("\"viewer.")
            && !line.contains("\"repository.")
            && !line.contains("\"task.start\"")) continue;
        JSONObject event = new JSONObject(line);
        if (event.optLong("ns") >= since) result.add(event);
      }
      return result;
    }

    void requireCold(PhotoRepository repo, PhotoRepository.Photo photo) throws IOException {
      String key = PhotoRepository.previewKey(photo);
      File cache = new File(fixture.getCacheDir(), "previews");
      require(
          !repo.prepared(photo)
              && !new File(cache, key + ".webp").exists()
              && !new File(cache, key + ".webp.json").exists()
              && !new File(cache, key + ".jpg").exists()
              && !new File(cache, key + ".json").exists(),
          "fixture compact and source are cold");
    }

    @Override
    public void close() {
      if (!attempted) return;
      try {
        if (recorder != null)
          require(DiagnosticLog.stopRecording(fixture, recorder), "stop isolated recorder");
      } finally {
        var restore = settings.edit();
        if (hadSetting) restore.putBoolean("record", previousSetting);
        else restore.remove("record");
        require(restore.commit(), "restore recording preference");
      }
    }
  }

  private static final class Directories implements AutoCloseable {
    final Path work;
    File original, partial;

    Directories(Path work) {
      this.work = work;
    }

    File writeRaw(String name) throws IOException {
      Path output = work.resolve(name);
      Bitmap bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
      try (var jpeg = new ByteArrayOutputStream()) {
        bitmap.eraseColor(Color.MAGENTA);
        require(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, jpeg), "encode synthetic pixels");
        Files.write(output, ExifParityData.embedded(1, jpeg.toByteArray()));
      } finally {
        bitmap.recycle();
      }
      return output.toFile();
    }

    @Override
    public void close() throws IOException {
      try {
        if (original != null) Files.deleteIfExists(original.toPath());
        if (partial != null) Files.deleteIfExists(partial.toPath());
      } finally {
        try (var paths = Files.walk(work)) {
          for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
            Files.deleteIfExists(path);
        }
      }
    }
  }

  private static final class Sources extends ContentProvider {
    private final Map<Uri, File> files;
    private final Uri heldUri, normalUri;
    final CountDownLatch aEntered = new CountDownLatch(1), releaseA = new CountDownLatch(1);
    final CountDownLatch aReturned = new CountDownLatch(1), normalEntered = new CountDownLatch(1);
    final CountDownLatch selectedEntered = new CountDownLatch(1);
    volatile Thread aThread;
    volatile boolean aTimedOut;

    Sources(Uri heldUri, Uri normalUri, Map<Uri, File> files) {
      this.heldUri = heldUri;
      this.normalUri = normalUri;
      this.files = files;
    }

    @Override
    public boolean onCreate() {
      return true;
    }

    @Override
    public String getType(Uri uri) {
      return "application/octet-stream";
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
      File file = files.get(uri);
      require(
          file != null && "r".equals(mode),
          "fixture provider permits only owned, read-only sources");
      if (heldUri.equals(uri)) {
        aThread = Thread.currentThread();
        aEntered.countDown();
        try {
          aTimedOut = !releaseA.await(TIMEOUT_SECONDS * 4L, TimeUnit.SECONDS);
          if (aTimedOut) throw new FileNotFoundException("fixture release deadline");
        } catch (InterruptedException error) {
          Thread.currentThread().interrupt();
          throw new FileNotFoundException("fixture source interrupted");
        } finally {
          aReturned.countDown();
        }
      } else if (normalUri.equals(uri)) normalEntered.countDown();
      else selectedEntered.countDown();
      return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(
        Uri uri, String[] projection, String selection, String[] args, String order) {
      throw new UnsupportedOperationException("fixture provider is file-only");
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
      throw new UnsupportedOperationException();
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
      throw new UnsupportedOperationException();
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
      throw new UnsupportedOperationException();
    }
  }

  private static PhotoRepository.Photo photo(Uri uri, File source) {
    return new PhotoRepository.Photo(
        uri, source.getName(), source.getParentFile().getName() + "/", source.length(), 1, 0);
  }

  private static void ui(Instrumentation test, Runnable operation) {
    AtomicReference<Throwable> failure = new AtomicReference<>();
    test.runOnMainSync(
        () -> {
          try {
            operation.run();
          } catch (RuntimeException | AssertionError error) {
            failure.set(error);
          }
        });
    if (failure.get() instanceof RuntimeException error) throw error;
    if (failure.get() instanceof AssertionError error) throw error;
  }

  private static void await(String phase, Callable<Boolean> ready) throws Exception {
    long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
    do {
      if (ready.call()) return;
      Thread.sleep(25);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new Failure(phase);
  }

  private static boolean event(JSONObject row, String name) {
    return name.equals(row.optString("event"));
  }

  private static void require(boolean ok, String phase) {
    if (!ok) throw new Failure(phase);
  }

  @SuppressWarnings("unchecked")
  private static LruCache<String, Bitmap> thumbnailCache(MainActivity activity) {
    return (LruCache<String, Bitmap>) field(activity, "thumbs");
  }

  private static Object field(Object owner, String name) {
    try {
      var field = owner.getClass().getDeclaredField(name);
      field.setAccessible(true);
      return field.get(owner);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError("missing fixture field", error);
    }
  }

  private static void set(MainActivity activity, String name, Object value) {
    try {
      var field = MainActivity.class.getDeclaredField(name);
      field.setAccessible(true);
      field.set(activity, value);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError("missing gallery fixture field", error);
    }
  }

  private static void call(MainActivity activity, String name) {
    try {
      var method = MainActivity.class.getDeclaredMethod(name);
      method.setAccessible(true);
      method.invoke(activity);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError("missing gallery fixture entry", error);
    }
  }
}
