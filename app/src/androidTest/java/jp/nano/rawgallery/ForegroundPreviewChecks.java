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
import android.graphics.Rect;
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
    return run(test, expectedSerial, false);
  }

  public static String run(Instrumentation test, boolean expectedSerial, boolean failHeldOpen)
      throws Exception {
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
              failHeldOpen,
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
    String seedKey = PreviewPlaceholders.key(selected) + ":400";
    long[] seedEpoch = {-1};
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
            require(
                seedKey.equals(imageKey(activity, selected)),
                "fixture tile uses the real 400px key");
            seedEpoch[0] = (Long) field(activity, "thumbCacheEpoch");
            thumbnailCache(activity).put(seedKey, tile);
            call(activity, "gallery");
          });
      require(
          sources.aEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
          "gallery RAW reached provider");
      await(
          "held provider is inside real gallery generation",
          () -> waitingInRepository(sources.aThread.get()));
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

      long request = tapSeededCell(test, activity, selected, tile, seedKey, seedEpoch[0], sources);

      if (expectedSerial) {
        await(
            "serial viewer actually waits in admission",
            () -> {
              ViewerEvents viewer = new ViewerEvents(recording.events(startNs), request);
              require(
                  !viewer.committed() && sources.selectedEntered.getCount() == 1,
                  "serial viewer started source generation while A held admission");
              return viewer.serialWaiting() && sources.aFinished.getCount() == 1;
            });
        sources.releaseHeld();
        await(
            "serial viewer commits a real RAW image after release",
            () -> new ViewerEvents(recording.events(startNs), request).committed());
      } else {
        await(
            "reserved viewer commits real RAW image before normal release",
            () -> new ViewerEvents(recording.events(startNs), request).committed());
        require(
            sources.aFinished.getCount() == 1
                && sources.normalEntered.getCount() == 1
                && !normalResult.isDone(),
            "viewer commit occurred while the normal slot remained occupied");
        sources.releaseHeld();
      }
      require(sources.selectedEntered.getCount() == 0, "the selected RAW descriptor was opened");
      PhotoRepository.Preview follower = normalResult.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      require(
          sources.normalEntered.getCount() == 0 && follower.file.isFile(),
          "normal follower generated a preview after release");
      require(
          sources.aFinished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "held RAW provider returned");
      require(
          sources.releasedByTest && sources.heldOutcome == HeldOutcome.DESCRIPTOR_RETURNED,
          "held RAW descriptor did not return after deliberate release; viewer and follower succeeded"
              + " released="
              + sources.releasedByTest
              + " outcome="
              + sources.heldOutcome);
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

  static void settleInitialIndex(Instrumentation test, MainActivity activity) throws Exception {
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

  static long seedPhysicalGallery(
      Instrumentation test,
      MainActivity activity,
      PhotoRepository repository,
      List<PhotoRepository.Photo> photos,
      List<List<Integer>> bundles,
      int selectedIndex,
      Bitmap tile) {
    if (selectedIndex < 0 || selectedIndex >= photos.size())
      throw new IllegalArgumentException("selected fixture index");
    PhotoRepository.Photo selected = photos.get(selectedIndex);
    long[] epoch = {-1};
    ui(
        test,
        () -> {
          set(activity, "repository", repository);
          set(activity, "photos", new ArrayList<>(photos));
          set(activity, "bundles", new ArrayList<>(bundles));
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
          epoch[0] = (Long) field(activity, "thumbCacheEpoch");
          thumbnailCache(activity).put(imageKey(activity, selected), tile);
          call(activity, "gallery");
        });
    return epoch[0];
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

  private static long tapSeededCell(
      Instrumentation test,
      MainActivity activity,
      PhotoRepository.Photo selected,
      Bitmap tile,
      String seedKey,
      long seedEpoch,
      Sources sources)
      throws InterruptedException {
    return tapSeededCell(
        test,
        activity,
        selected,
        tile,
        seedKey,
        seedEpoch,
        () -> sources.selectedEntered.getCount() == 1);
  }

  static long tapSeededCell(
      Instrumentation test,
      MainActivity activity,
      PhotoRepository.Photo selected,
      Bitmap tile,
      String seedKey,
      long seedEpoch,
      java.util.function.BooleanSupplier selectedUnopened)
      throws InterruptedException {
    long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
    long[] request = {0};
    String[] observation = {""};
    do {
      ui(
          test,
          () -> {
            View grid = (View) field(activity, "grid");
            ThumbnailCell cell = findCell(grid, selected.name);
            boolean visible =
                cell != null
                    && cell.isAttachedToWindow()
                    && cell.isShown()
                    && cell.getGlobalVisibleRect(new Rect());
            boolean bitmapDrawable =
                cell != null && cell.image.getDrawable() instanceof BitmapDrawable;
            boolean sameBitmap =
                bitmapDrawable && ((BitmapDrawable) cell.image.getDrawable()).getBitmap() == tile;
            boolean sameKey = seedKey.equals(imageKey(activity, selected));
            boolean inCache = thumbnailCache(activity).get(seedKey) == tile;
            boolean sameEpoch = (Long) field(activity, "thumbCacheEpoch") == seedEpoch;
            boolean unopened = selectedUnopened.getAsBoolean();
            observation[0] =
                "found="
                    + (cell != null)
                    + " visible="
                    + visible
                    + " bitmapDrawable="
                    + bitmapDrawable
                    + " sameBitmap="
                    + sameBitmap
                    + " key="
                    + sameKey
                    + " cache="
                    + inCache
                    + " epoch="
                    + sameEpoch
                    + " unopened="
                    + unopened;
            require(unopened, "selected RAW opened before gallery tap; " + observation[0]);
            if (!visible || !sameBitmap || !sameKey || !inCache || !sameEpoch) return;
            require(cell.performClick(), "actual gallery cell listener accepted the selection");
            require(
                Boolean.TRUE.equals(field(activity, "detail"))
                    && ((Integer) field(activity, "index")) == 1,
                "the viewer opened the selected photo");
            Object trace = field(activity, "viewerTrace");
            require(trace != null, "gallery viewer has an active trace");
            request[0] = (Long) field(trace, "request");
          });
      if (request[0] != 0) return request[0];
      Thread.sleep(25);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new Failure("selected gallery tile was not ready; " + observation[0]);
  }

  static String imageKey(MainActivity activity, PhotoRepository.Photo photo) {
    try {
      var method =
          MainActivity.class.getDeclaredMethod("imageKey", PhotoRepository.Photo.class, int.class);
      method.setAccessible(true);
      return (String) method.invoke(activity, photo, 400);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError("missing image key fixture entry", error);
    }
  }

  private static ThumbnailCell findCell(View view, String name) {
    if (view instanceof ThumbnailCell cell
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

  static boolean viewerSerialWaiting(List<JSONObject> rows, long request) {
    return new ViewerEvents(rows, request).serialWaiting();
  }

  static final class Recording implements AutoCloseable {
    private final Context target, fixture;
    private final SharedPreferences settings;
    private final boolean hadSetting, previousSetting;
    private DiagnosticLog.Recorder recorder;
    private String session;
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
      try {
        var sessionField = DiagnosticLog.class.getDeclaredField("SESSION");
        sessionField.setAccessible(true);
        session = (String) sessionField.get(null);
      } catch (ReflectiveOperationException error) {
        throw new AssertionError("missing process diagnostic session", error);
      }
      require(session != null && !session.isEmpty(), "fixture diagnostic session available");
      checkRetainedRows(session);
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
      require(
          DiagnosticLog.currentRecorder() == recorder,
          "fixture recorder stayed active after reading");
      return eventsFromSession(lines, session, since);
    }

    private static List<JSONObject> eventsFromSession(
        List<String> lines, String session, long since) throws Exception {
      List<JSONObject> result = new ArrayList<>();
      for (String line : lines) {
        if (!line.contains("\"viewer.")
            && !line.contains("\"repository.")
            && !line.contains("\"image.request\"")
            && !line.contains("\"image.bind\"")
            && !line.contains("\"raw.inspect.")
            && !line.contains("\"raw.extract.")
            && !line.contains("\"task.start\"")
            && !line.contains("\"task.end\"")) continue;
        JSONObject event = new JSONObject(line);
        if (session.equals(event.optString("session")) && event.optLong("ns") >= since)
          result.add(event);
      }
      return result;
    }

    private static void checkRetainedRows(String session) {
      try {
        List<String> lines = new ArrayList<>();
        for (String event : List.of("viewer.open", "repository.preview.start")) {
          JSONObject row =
              new JSONObject()
                  .put("event", event)
                  .put("request", 25)
                  .put("parent", 41)
                  .put("session", "retained-other-process")
                  .put("ns", 990000);
          lines.add(row.toString());
          lines.add(row.put("session", session).put("ns", 51).toString());
        }
        List<JSONObject> current = eventsFromSession(lines, session, 50);
        require(
            current.size() == 2 && current.stream().allMatch(row -> row.optLong("ns") == 51),
            "discard newer retained rows with colliding IDs from another process");
      } catch (Exception error) {
        throw new AssertionError("fixture retained-row check failed", error);
      }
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

  private enum HeldOutcome {
    WAITING,
    DESCRIPTOR_RETURNED,
    INTERRUPTED,
    DEADLINE,
    OPEN_FAILED
  }

  private static final class Sources extends ContentProvider {
    private final Map<Uri, File> files;
    private final Uri heldUri, normalUri;
    private final boolean failHeldOpen;
    final CountDownLatch aEntered = new CountDownLatch(1), releaseA = new CountDownLatch(1);
    final CountDownLatch aFinished = new CountDownLatch(1), normalEntered = new CountDownLatch(1);
    final CountDownLatch selectedEntered = new CountDownLatch(1);
    final AtomicReference<Thread> aThread = new AtomicReference<>();
    volatile HeldOutcome heldOutcome = HeldOutcome.WAITING;
    volatile boolean releasedByTest;

    Sources(Uri heldUri, Uri normalUri, boolean failHeldOpen, Map<Uri, File> files) {
      this.heldUri = heldUri;
      this.normalUri = normalUri;
      this.failHeldOpen = failHeldOpen;
      this.files = files;
    }

    void releaseHeld() {
      releasedByTest = true;
      releaseA.countDown();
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
        if (aThread.compareAndSet(null, Thread.currentThread())) return openHeld(file);
      } else if (normalUri.equals(uri)) normalEntered.countDown();
      else selectedEntered.countDown();
      return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private ParcelFileDescriptor openHeld(File file) throws FileNotFoundException {
      aEntered.countDown();
      try {
        if (!releaseA.await(TIMEOUT_SECONDS * 4L, TimeUnit.SECONDS)) {
          heldOutcome = HeldOutcome.DEADLINE;
          throw new FileNotFoundException("fixture release deadline");
        }
        try {
          if (failHeldOpen) throw new FileNotFoundException("injected held source open failure");
          ParcelFileDescriptor result =
              ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
          heldOutcome = HeldOutcome.DESCRIPTOR_RETURNED;
          return result;
        } catch (FileNotFoundException | RuntimeException failure) {
          heldOutcome = HeldOutcome.OPEN_FAILED;
          throw failure;
        }
      } catch (InterruptedException error) {
        heldOutcome = HeldOutcome.INTERRUPTED;
        Thread.currentThread().interrupt();
        throw new FileNotFoundException("fixture source interrupted");
      } finally {
        aFinished.countDown();
      }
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

  static Object field(Object owner, String name) {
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
