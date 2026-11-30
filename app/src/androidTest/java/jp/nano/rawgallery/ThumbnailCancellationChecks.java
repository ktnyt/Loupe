package jp.nano.rawgallery;

import static jp.nano.rawgallery.RankingResultChecks.call;
import static jp.nano.rawgallery.RankingResultChecks.get;
import static jp.nano.rawgallery.RankingResultChecks.set;
import static jp.nano.rawgallery.TagDetailChecks.require;
import static jp.nano.rawgallery.TagDetailChecks.ui;

import android.app.Instrumentation;
import android.content.ContentResolver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import android.os.SystemClock;
import android.util.LruCache;
import android.util.Size;
import android.view.View;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.json.JSONException;
import org.json.JSONObject;

final class ThumbnailCancellationChecks {
  private static final int WAIT_SECONDS = 10;
  private static final int PICTURE = Color.MAGENTA;

  private static final class Read {
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch cancelled = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final boolean blocked, ignoresCancellation;
    volatile CancellationSignal signal;
    volatile Bitmap result;
    volatile Size size;
    IOException failure;
    boolean providerCancels;

    Read(boolean blocked, boolean ignoresCancellation) {
      this.blocked = blocked;
      this.ignoresCancellation = ignoresCancellation;
    }

    Bitmap load(CancellationSignal signal) throws IOException {
      this.signal = signal;
      if (signal != null)
        signal.setOnCancelListener(
            () -> {
              cancelled.countDown();
              if (!ignoresCancellation) release.countDown();
            });
      try {
        entered.countDown();
        if (blocked) {
          try {
            if (!release.await(WAIT_SECONDS * 3L, TimeUnit.SECONDS))
              throw new IOException("Synthetic provider was not released");
          } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Synthetic provider interrupted");
          }
        }
        if (providerCancels) throw new OperationCanceledException();
        if (!ignoresCancellation && signal != null) signal.throwIfCanceled();
        if (failure != null) throw failure;
        result = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888);
        result.eraseColor(PICTURE);
        return result;
      } finally {
        if (signal != null) signal.setOnCancelListener(null);
      }
    }
  }

  private static final class Resolver extends ContentResolver {
    final Map<Uri, Read> reads = new LinkedHashMap<>();
    final List<Uri> started = new CopyOnWriteArrayList<>();

    Resolver(Context context) {
      super(context);
    }

    @Override
    public Bitmap loadThumbnail(Uri uri, Size size, CancellationSignal signal) throws IOException {
      Read read = reads.get(uri);
      if (read == null) throw new IOException("Unexpected synthetic thumbnail");
      read.size = size;
      started.add(uri);
      return read.load(signal);
    }
  }

  private static final class FixtureRecording implements AutoCloseable {
    private final Context context;
    private final File work;
    private final SharedPreferences settings;
    private final boolean hadRecordSetting, previousRecordSetting;
    private boolean startAttempted;
    private DiagnosticLog.Recorder ownedRecorder;

    FixtureRecording(Context context, File work) {
      this.context = context;
      this.work = work;
      settings = context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE);
      hadRecordSetting = settings.contains("record");
      previousRecordSetting = settings.getBoolean("record", false);
    }

    boolean start() {
      startAttempted = true;
      if (!DiagnosticLog.startRecording(context)) return false;
      ownedRecorder = DiagnosticLog.currentRecorder();
      return ownedRecorder != null;
    }

    @Override
    public void close() throws IOException {
      try {
        if (startAttempted) {
          try {
            if (ownedRecorder != null)
              require(
                  DiagnosticLog.stopRecording(context, ownedRecorder),
                  "stop isolated thumbnail diagnostics");
          } finally {
            SharedPreferences.Editor restore = settings.edit();
            if (hadRecordSetting) restore.putBoolean("record", previousRecordSetting);
            else restore.remove("record");
            require(restore.commit(), "restore thumbnail diagnostic setting");
          }
        }
      } finally {
        try (var files = Files.walk(work.toPath())) {
          for (var path : files.sorted(java.util.Comparator.reverseOrder()).toList())
            Files.deleteIfExists(path);
        }
      }
    }
  }

  private static void checkFailedDiagnosticStart(Context context) throws IOException {
    File work =
        Files.createTempDirectory(context.getCacheDir().toPath(), "thumbnail-writer-failure-")
            .toFile();
    String prefName = work.getName();
    SharedPreferences settings = context.getSharedPreferences(prefName, Context.MODE_PRIVATE);
    Context isolated =
        new ContextWrapper(context) {
          @Override
          public File getFilesDir() {
            return work;
          }

          @Override
          public SharedPreferences getSharedPreferences(String name, int mode) {
            return settings;
          }
        };
    try {
      require(
          settings.edit().putBoolean("record", true).commit(), "seed isolated recording setting");
      try (FixtureRecording diagnostic = new FixtureRecording(isolated, work)) {
        require(new File(work, "diagnostics").createNewFile(), "block diagnostic writer directory");
        require(!diagnostic.start(), "blocked diagnostic writer did not start");
        require(!settings.getBoolean("record", true), "failed start changed isolated setting");
      }
      require(settings.getBoolean("record", false), "failed start restored isolated setting");
      require(!work.exists(), "failed start removed its scratch directory");
      require(DiagnosticLog.currentRecorder() == null, "failed start did not change the recorder");
    } finally {
      try {
        context.deleteSharedPreferences(prefName);
      } finally {
        Files.deleteIfExists(work.toPath());
      }
    }
  }

  static String run(Instrumentation test) throws Exception {
    Context context = test.getTargetContext();
    MainActivity activity =
        (MainActivity)
            test.startActivitySync(
                new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    File work =
        Files.createTempDirectory(activity.getCacheDir().toPath(), "thumbnail-cancel-").toFile();
    Resolver resolver = new Resolver(context);
    Context isolated =
        new ContextWrapper(context.getApplicationContext()) {
          @Override
          public Context getApplicationContext() {
            return this;
          }

          @Override
          public ContentResolver getContentResolver() {
            return resolver;
          }

          @Override
          public File getCacheDir() {
            return work;
          }

          @Override
          public File getDatabasePath(String name) {
            return new File(work, name);
          }

          @Override
          public SQLiteDatabase openOrCreateDatabase(
              String name, int mode, SQLiteDatabase.CursorFactory factory) {
            return SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory);
          }

          @Override
          public SQLiteDatabase openOrCreateDatabase(
              String name,
              int mode,
              SQLiteDatabase.CursorFactory factory,
              DatabaseErrorHandler errors) {
            return SQLiteDatabase.openOrCreateDatabase(
                getDatabasePath(name).getPath(), factory, errors);
          }

          @Override
          public File getFilesDir() {
            return work;
          }
        };
    List<PhotoRepository.Photo> photos = new ArrayList<>();
    for (int index = 0; index < 10; index++) {
      Uri uri =
          Uri.parse(
              "content://media/external/images/media/"
                  + (SystemClock.elapsedRealtime() * 10 + index));
      PhotoRepository.Photo photo =
          new PhotoRepository.Photo(
              uri, work.getName() + "-" + index + ".jpg", "Pictures/Synthetic/", 100, index, 0);
      photos.add(photo);
      resolver.reads.put(
          uri, new Read(index == 0 || index == 1 || index >= 7, index == 0 || index >= 7));
    }
    List<PhotoRepository.Photo> covers = new ArrayList<>();
    for (int index = 0; index < 5; index++) {
      PhotoRepository.Photo cover =
          new PhotoRepository.Photo(
              Uri.parse(photos.get(index).uri.toString() + "0"),
              work.getName() + "-cover-" + index + ".jpg",
              "Pictures/Synthetic/Album-" + index + "/",
              100,
              index,
              0);
      covers.add(cover);
      resolver.reads.put(cover.uri, new Read(index < 2, index == 0));
    }
    Read first = resolver.reads.get(photos.get(0).uri),
        second = resolver.reads.get(photos.get(1).uri);
    Read visible = resolver.reads.get(photos.get(3).uri);
    Read ordinaryFailure = resolver.reads.get(photos.get(5).uri);
    Read providerCancellation = resolver.reads.get(photos.get(6).uri);
    Read trimming = resolver.reads.get(photos.get(7).uri);
    Read destroying = resolver.reads.get(photos.get(8).uri);
    Read pendingUi = resolver.reads.get(photos.get(9).uri);
    ordinaryFailure.failure = new IOException("Synthetic ordinary provider failure");
    providerCancellation.providerCancels = true;
    var ctor =
        Class.forName(MainActivity.class.getName() + "$GalleryAdapter")
            .getDeclaredConstructor(MainActivity.class);
    ctor.setAccessible(true);
    BaseAdapter adapter = (BaseAdapter) ctor.newInstance(activity);
    ThreadPoolExecutor images = (ThreadPoolExecutor) get(activity, "images");
    FrameLayout[] host = {null};
    View[] cells = new View[10];
    FixtureRecording diagnostic = new FixtureRecording(isolated, work);
    try {
      GalleryScreenChecks.finishInitialIndex(test, activity);
      until(
          "image workers idle before fixture",
          () -> images.getActiveCount() == 0 && images.getQueue().isEmpty());
      File diagnosticsRoot = context.getFilesDir();
      boolean checkedStartFailure = DiagnosticLog.currentRecorder() == null;
      if (checkedStartFailure) {
        checkFailedDiagnosticStart(context);
        require(diagnostic.start(), "start isolated thumbnail diagnostics");
        diagnosticsRoot = work;
      }
      PhotoRepository repository = new PhotoRepository(isolated);
      prepared(work, photos.get(5));
      prepared(work, photos.get(6));
      ui(
          test,
          () -> {
            activity
                .getWindow()
                .addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            set(activity, "repository", repository);
            host[0] = new FrameLayout(activity);
            activity.setContentView(host[0]);
            setPhotos(activity, photos);
            cells[0] = adapter.getView(0, null, host[0]);
            cells[1] = adapter.getView(1, null, host[0]);
          });
      await(first.entered, "first provider started");
      await(second.entered, "second provider started");
      int[] queued = new int[2];
      ui(
          test,
          () -> {
            cells[2] = adapter.getView(2, null, host[0]);
            queued[0] = images.getQueue().size();
            cells[3] = adapter.getView(3, cells[2], host[0]);
            queued[1] = images.getQueue().size();
            cells[4] = adapter.getView(4, null, host[0]);
            cells[0] = adapter.getView(4, cells[0], host[0]);
            host[0].addView(cells[3], new FrameLayout.LayoutParams(240, 240));
          });
      require(queued[0] == 1, "old cell occupies one queue slot");
      require(queued[1] == 1, "rebinding a queued cell removes its old task");
      await(first.cancelled, "rebinding forwards cancellation to the running provider");
      require(
          first.signal != null && second.signal != null && first.signal != second.signal,
          "concurrent requests use distinct provider signals");
      require(!second.signal.isCanceled(), "rebind does not cancel another active request");
      first.release.countDown();
      matchingFrame(test, diagnosticsRoot, cellImage(cells[3]), photos.get(3), visible, 400);
      until(
          "ignored cancellation discards returned bitmap",
          () -> first.result != null && first.result.isRecycled());
      until("valid queued followers start", () -> resolver.started.size() == 5);
      require(
          !resolver.started.contains(photos.get(2).uri),
          "cancelled queued task never reaches provider");
      require(
          resolver.started.get(2).equals(photos.get(3).uri)
              && resolver.started.get(3).equals(photos.get(4).uri),
          "waiting current requests retain FIFO");
      require(
          !cached(activity, photos.get(0)) && !cached(activity, photos.get(2)),
          "cancelled images did not enter the memory cache");
      until("second provider is the only active worker", () -> images.getActiveCount() == 1);
      ui(
          test,
          () -> {
            setPhotos(activity, List.of());
            call(activity, "gallery");
          });
      await(second.cancelled, "generation change cancels an unrelated old cell of that generation");
      until("old generation is idle", () -> images.getActiveCount() == 0);
      test.waitForIdleSync();
      ui(
          test,
          () -> {
            activity.setContentView(host[0]);
            setPhotos(activity, photos);
            cells[5] = adapter.getView(5, null, host[0]);
            cells[6] = adapter.getView(6, null, host[0]);
          });
      await(ordinaryFailure.entered, "ordinary provider failure reached");
      await(providerCancellation.entered, "provider cancellation exception reached");
      until(
          "ordinary and cancelled provider requests completed", () -> images.getActiveCount() == 0);
      test.waitForIdleSync();
      ui(
          test,
          () -> {
            require(
                cellImage(cells[5]).getDrawable() instanceof BitmapDrawable,
                "ordinary failure uses its prepared preview");
            require(
                cellImage(cells[6]).getDrawable() == null && !cached(activity, photos.get(6)),
                "provider cancellation exception did not load a prepared preview");
            cells[7] = adapter.getView(7, null, host[0]);
            host[0].removeAllViews();
            host[0].addView(cells[7], new FrameLayout.LayoutParams(240, 240));
          });
      await(trimming.entered, "thumbnail paused before memory trim");
      ui(
          test,
          () -> activity.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN));
      trimming.release.countDown();
      matchingFrame(test, diagnosticsRoot, cellImage(cells[7]), photos.get(7), trimming, 400);
      require(!cached(activity, photos.get(7)), "prior cache epoch does not repopulate thumbs");
      ui(test, () -> cells[9] = adapter.getView(9, null, host[0]));
      await(pendingUi.entered, "thumbnail paused before UI delivery");
      ui(
          test,
          () -> {
            pendingUi.release.countDown();
            long deadline = SystemClock.uptimeMillis() + 3000;
            while ((pendingUi.result == null || images.getActiveCount() != 0)
                && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(5);
            require(
                pendingUi.result != null && images.getActiveCount() == 0,
                "worker posted the result while the Activity held UI delivery");
            setPhotos(activity, List.of());
            call(activity, "gallery");
          });
      test.waitForIdleSync();
      require(
          pendingUi.result.isRecycled() && !cached(activity, photos.get(9)),
          "a result invalidated before UI delivery is recycled without cache admission");
      albumCancellation(
          test, activity, isolated, resolver, host[0], covers, images, diagnosticsRoot);
      ui(
          test,
          () -> {
            activity.setContentView(host[0]);
            setPhotos(activity, photos);
            cells[8] = adapter.getView(8, null, host[0]);
          });
      await(destroying.entered, "thumbnail paused before Activity destruction");
      ui(test, activity::finish);
      await(destroying.cancelled, "Activity destruction forwards cancellation");
      require(
          !cached(activity, photos.get(8)), "destroyed Activity did not cache the pending bitmap");
      PreviewPlaceholders placeholders = drainPlaceholderWrites(context);
      for (int index : new int[] {0, 2, 6, 8, 9})
        require(!placeholders.has(photos.get(index)), "cancelled result did not save a ThumbHash");
      return "PASS gallery and album thumbnail cancellation: pending queue removal, FIFO, distinct active signals, "
          + "discard, failure fallback, actual image draw and frame commit, cache epoch, generation and destruction; "
          + "isolated synthetic provider.\n"
          + (checkedStartFailure
              ? "PASS failed diagnostic start restored its setting and removed scratch.\n"
              : "");
    } finally {
      try {
        for (Read read : resolver.reads.values()) read.release.countDown();
        ui(test, activity::finish);
        require(
            images.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS),
            "fixture image workers stopped");
        test.waitForIdleSync();
        PreviewPlaceholders placeholders = drainPlaceholderWrites(context);
        List<PhotoRepository.Photo> fixturePhotos = new ArrayList<>(photos);
        fixturePhotos.addAll(covers);
        for (PhotoRepository.Photo photo : fixturePhotos)
          placeholders
              .getWritableDatabase()
              .delete("hashes", "photo=?", new String[] {PreviewPlaceholders.key(photo)});
      } finally {
        diagnostic.close();
      }
    }
  }

  private static PreviewPlaceholders drainPlaceholderWrites(Context context) throws Exception {
    PreviewPlaceholders placeholders = PreviewPlaceholders.get(context);
    var writes = PreviewPlaceholders.class.getDeclaredField("writes");
    writes.setAccessible(true);
    ((ExecutorService) writes.get(placeholders))
        .submit(() -> {})
        .get(WAIT_SECONDS, TimeUnit.SECONDS);
    return placeholders;
  }

  private static void prepared(File work, PhotoRepository.Photo photo) throws Exception {
    File prepared = new File(work, "prepared-previews");
    require(prepared.isDirectory(), "fixture preview directory exists");
    String key = PhotoRepository.previewKey(photo);
    Bitmap image = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888);
    try (FileOutputStream out = new FileOutputStream(new File(prepared, key + ".webp"))) {
      image.eraseColor(PICTURE);
      require(image.compress(Bitmap.CompressFormat.PNG, 100, out), "prepared preview created");
    } finally {
      image.recycle();
    }
    Files.write(
        new File(prepared, key + ".webp.json").toPath(),
        "{\"model\":\"Synthetic\",\"width\":24,\"height\":24}".getBytes(StandardCharsets.UTF_8));
  }

  private static void setPhotos(MainActivity activity, List<PhotoRepository.Photo> photos) {
    set(activity, "photos", photos);
    List<List<Integer>> displayed = new ArrayList<>();
    for (int i = 0; i < photos.size(); i++) displayed.add(List.of(i));
    set(activity, "displayed", displayed);
    set(activity, "bundles", displayed);
  }

  private static DiagnosticImageView cellImage(View cell) {
    return (DiagnosticImageView) ((ThumbnailCell) cell).image;
  }

  private static boolean cached(MainActivity activity, PhotoRepository.Photo photo) {
    return ((LruCache<?, ?>) get(activity, "thumbs"))
        .snapshot()
        .containsKey(PreviewPlaceholders.key(photo) + ":400");
  }

  private static void albumCancellation(
      Instrumentation test,
      MainActivity activity,
      Context isolated,
      Resolver resolver,
      FrameLayout host,
      List<PhotoRepository.Photo> covers,
      ThreadPoolExecutor images,
      File diagnosticsRoot)
      throws Exception {
    List<GalleryIndex.Album> albums;
    try (GalleryIndex catalog = new GalleryIndex(isolated)) {
      SQLiteDatabase db = catalog.getWritableDatabase();
      for (int i = 0; i < covers.size(); i++) {
        PhotoRepository.Photo cover = covers.get(i);
        db.execSQL(
            "INSERT INTO photos(ordinal,uri,name,folder,size,modified,album_folder) VALUES (?,?,?,?,?,?,?)",
            new Object[] {
              i,
              cover.uri.toString(),
              cover.name,
              cover.folder,
              cover.size,
              cover.modified,
              cover.folder
            });
        db.execSQL(
            "INSERT INTO albums(folder,count,cover) VALUES (?,1,?)",
            new Object[] {cover.folder, i});
      }
      albums = catalog.albums();
    }

    // Obtain the real adapter from the album loader, keeping its grid detached so the device's
    // indexed photos never bind. Instantiate that same adapter with the isolated catalog rows.
    ui(
        test,
        () -> {
          set(activity, "albumGridView", null);
          call(activity, "albumHome");
          activity.setContentView(host);
          host.removeAllViews();
        });
    ((ExecutorService) get(activity, "scans")).submit(() -> {}).get(WAIT_SECONDS, TimeUnit.SECONDS);
    test.waitForIdleSync();
    Class<?>[] adapterClass = {null};
    ui(
        test,
        () -> {
          ScrollingGrid grid = (ScrollingGrid) get(activity, "albumGridView");
          require(
              grid != null && !grid.isAttachedToWindow(), "album loader installed a detached grid");
          try {
            var cells = ScrollingGrid.class.getDeclaredField("cells");
            cells.setAccessible(true);
            adapterClass[0] = cells.get(grid).getClass();
          } catch (ReflectiveOperationException error) {
            throw new AssertionError("album grid has no cover adapter", error);
          }
        });
    var constructor = adapterClass[0].getDeclaredConstructor(MainActivity.class, List.class);
    constructor.setAccessible(true);
    BaseAdapter adapter = (BaseAdapter) constructor.newInstance(activity, albums);
    require(adapter.getCount() == covers.size(), "isolated album rows reached the real adapter");
    Read first = resolver.reads.get(covers.get(0).uri);
    Read second = resolver.reads.get(covers.get(1).uri);
    Read replacement = resolver.reads.get(covers.get(3).uri);
    View[] cells = new View[4];
    int[] queued = new int[2];
    ui(
        test,
        () -> {
          cells[0] = adapter.getView(0, null, host);
          cells[1] = adapter.getView(1, null, host);
        });
    await(first.entered, "first album cover provider started");
    await(second.entered, "second album cover provider started");
    require(
        first.signal != null && second.signal != null && first.signal != second.signal,
        "album adapter opts in to distinct provider cancellation signals");
    require(first.size.equals(new Size(600, 600)), "album adapter requests 600px thumbnails");
    ui(
        test,
        () -> {
          cells[2] = adapter.getView(2, null, host);
          queued[0] = images.getQueue().size();
          cells[3] = adapter.getView(3, cells[2], host);
          queued[1] = images.getQueue().size();
          adapter.getView(4, cells[0], host);
          host.addView(cells[3], new FrameLayout.LayoutParams(320, 400));
        });
    require(queued[0] == 1 && queued[1] == 1, "rebound album cover leaves no obsolete queued task");
    await(first.cancelled, "rebinding an active album cover cancels its provider");
    require(!second.signal.isCanceled(), "rebind keeps another album cover active");
    first.release.countDown();
    DiagnosticImageView cover = (DiagnosticImageView) ((LinearLayout) cells[3]).getChildAt(0);
    matchingFrame(test, diagnosticsRoot, cover, covers.get(3), replacement, 600);
    require(!resolver.started.contains(covers.get(2).uri), "obsolete album cover never started");
    ui(
        test,
        () -> {
          setPhotos(activity, List.of());
          call(activity, "gallery");
        });
    await(second.cancelled, "leaving albums cancels a running cover");
    until("album workers idle", () -> images.getActiveCount() == 0 && images.getQueue().isEmpty());
    test.waitForIdleSync();
  }

  private static void matchingFrame(
      Instrumentation test,
      File diagnosticsRoot,
      DiagnosticImageView image,
      PhotoRepository.Photo photo,
      Read read,
      int size)
      throws Exception {
    long photoKey = DiagnosticLog.photo(photo);
    File folder = new File(diagnosticsRoot, "diagnostics");
    long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(WAIT_SECONDS);
    do {
      // The writer flushes each event. Include the previous file in case the log rotated.
      long request = 0;
      boolean drawn = false;
      boolean committed = false;
      synchronized (DiagnosticLog.FILES) {
        for (String name : List.of("previous.jsonl", "events.jsonl")) {
          File log = new File(folder, name);
          if (!log.isFile()) continue;
          try (var lines = Files.newBufferedReader(log.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = lines.readLine()) != null) {
              if (!line.contains("image.")) continue;
              JSONObject event;
              try {
                event = new JSONObject(line);
              } catch (JSONException partial) {
                continue;
              }
              String kind = event.optString("event");
              long id = event.optLong("request");
              if (kind.equals("image.request")
                  && event.optLong("photo") == photoKey
                  && event.optInt("size") == size) {
                request = id;
                drawn = false;
                committed = false;
              } else if (request != 0 && id == request) {
                if (kind.equals("image.draw") && event.optBoolean("hardware")) drawn = true;
                if (kind.equals("image.frame_commit") && drawn) committed = true;
              }
            }
          }
        }
      }
      if (committed) {
        ui(
            test,
            () ->
                require(
                    image.isAttachedToWindow()
                        && image.isShown()
                        && image.getDrawable() instanceof BitmapDrawable drawable
                        && drawable.getBitmap() == read.result,
                    "committed image is the requested provider bitmap"));
        return;
      }
      Thread.sleep(10);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("requested " + size + "px bitmap never drew and committed its frame");
  }

  private static void await(CountDownLatch latch, String message) throws InterruptedException {
    require(latch.await(WAIT_SECONDS, TimeUnit.SECONDS), message);
  }

  private static void until(String message, BooleanSupplier ready) throws InterruptedException {
    long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(WAIT_SECONDS);
    while (!ready.getAsBoolean() && SystemClock.uptimeMillis() < deadline) Thread.sleep(10);
    require(ready.getAsBoolean(), message);
  }
}
