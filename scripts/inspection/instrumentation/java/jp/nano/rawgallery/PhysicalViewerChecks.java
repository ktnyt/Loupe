package jp.nano.rawgallery;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Debug;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.WindowManager;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONException;
import org.json.JSONObject;
import jp.nano.rawgallery.inspection.PhysicalRawInputChecks;

/** Isolated real-input viewer timing for the dedicated inspection clone. */
public final class PhysicalViewerChecks {
  private static final String AUTHORITY = "jp.nano.rawgallery.healthcheck.physical-viewer";
  private static final int TIMEOUT_SECONDS = 40;
  private static final long PSS_SAMPLE_MS = 200;
  private static final int PREVIEW_EDGE = CompactPreview.EDGE;
  private static final int ORIGINAL_EDGE = 4000;
  private static final int NO_GRAPHICS_METRIC = -1;

  private PhysicalViewerChecks() {}

  public record Result(boolean pass, String report) {}

  public static Result run(Instrumentation test, String session, boolean expectedSerial) {
    int failurePhase = 0;
    Context target = test.getTargetContext();
    Activity activity = null;
    PhysicalSources sources = null;
    ForegroundPreviewChecks.Recording recording = null;
    File trialDirectory = null;
    PhotoRepository.Photo held = null, selected = null, preflightA = null, preflightB = null;
    File preflightAFile = null, preflightBFile = null, heldFile = null, selectedFile = null;
    Bitmap tile = null;
    long viewerRequest = 0;
    long openNs = 0;
    long tapNs = 0;
    boolean firstFrameBeforeRelease = false;
    boolean releasedA = false;
    boolean passed = false;
    Stage preview = new Stage(), original = new Stage();
    long aBindNs = 0;
    long aRequest = 0;
    PhysicalRawInputChecks.Input input = null;
    SampledMemory memory = new SampledMemory();

    try {
      require(session != null && session.matches("[0-9a-f]{16}"), 1);
      require(screenReady(target), 1);
      require(noMediaPermission(target), 1);
      require(target.getContentResolver().getPersistedUriPermissions().isEmpty(), 1);

      trialDirectory = Files.createTempDirectory(target.getCacheDir().toPath(), "physical-viewer-").toFile();
      activity = startSecureActivity(test, target);
      require(secureActivity(activity), 1);

      ProviderInfo providerInfo = new ProviderInfo();
      providerInfo.authority = AUTHORITY;
      sources = new PhysicalSources();
      sources.attachInfo(target, providerInfo);
      ContentResolver resolver = ContentResolver.wrap(sources);
      Context fixture = fixtureContext(target, resolver);
      PhotoRepository repository = new PhotoRepository(fixture);
      recording = new ForegroundPreviewChecks.Recording(target, fixture);
      recording.start();

      preflightAFile = new File(trialDirectory, "preflight-a.rw2");
      preflightBFile = new File(trialDirectory, "preflight-b.rw2");
      writeSyntheticRaw(preflightAFile);
      Files.copy(preflightAFile.toPath(), preflightBFile.toPath());
      Uri preflightAUri = Uri.parse("content://" + AUTHORITY + "/preflight/a");
      Uri preflightBUri = Uri.parse("content://" + AUTHORITY + "/preflight/b");
      sources.put(preflightAUri, preflightAFile, false);
      sources.put(preflightBUri, preflightBFile, false);
      preflightA = photo(preflightAUri, "preflight-a.rw2", preflightAFile, 2);
      preflightB = photo(preflightBUri, "preflight-b.rw2", preflightBFile, 1);
      tile = tile();
      runProtectedPreflight(test, activity, repository, recording, preflightA, preflightB, tile);
      finishActivity(test, activity);
      activity = null;

      failurePhase = 2;
      input = PhysicalRawInputChecks.load(target, session);
      require(input.file().isFile() && input.bytes() > 0, failurePhase);
      require(OriginalCache.supportsSize(input.bytes()), failurePhase);
      heldFile = new File(trialDirectory, "trial-a.rw2");
      selectedFile = new File(trialDirectory, "trial-b.rw2");
      Files.copy(input.file().toPath(), heldFile.toPath());
      Files.copy(input.file().toPath(), selectedFile.toPath());
      require(heldFile.length() == input.bytes() && selectedFile.length() == input.bytes(), failurePhase);

      Uri heldUri = Uri.parse("content://" + AUTHORITY + "/trial/a");
      Uri selectedUri = Uri.fromFile(selectedFile);
      sources.clear();
      sources.put(heldUri, heldFile, true);
      held = photo(heldUri, "trial-a.rw2", heldFile, 2);
      selected = photo(selectedUri, "trial-b.rw2", selectedFile, 1);
      require(!PhotoRepository.previewKey(held).equals(PhotoRepository.previewKey(selected)), failurePhase);
      require(!ArchiveStore.key(held).equals(ArchiveStore.key(selected)), failurePhase);
      recording.requireCold(repository, held);
      recording.requireCold(repository, selected);
      requireOriginalCold(target, held);
      requireOriginalCold(target, selected);

      activity = startSecureActivity(test, target);
      require(secureActivity(activity), failurePhase);
      ForegroundPreviewChecks.settleInitialIndex(test, (MainActivity) activity);
      long seedEpoch =
          ForegroundPreviewChecks.seedPhysicalGallery(
              test,
              (MainActivity) activity,
              repository,
              List.of(held, selected),
              List.of(List.of(0), List.of(1)),
              1,
              tile);
      require(seedEpoch >= 0, failurePhase);
      recording.requireCold(repository, selected);
      long photoToken = DiagnosticLog.photo(held);
      long beforeTapNs = SystemClock.elapsedRealtimeNanos();
      ForegroundPreviewChecks.Recording activeRecording = recording;
      PhysicalSources activeSources = sources;
      await(
          "held A provider entered under normal admission",
          () -> {
            List<JSONObject> events = activeRecording.events(beforeTapNs);
            if (activeSources.entered.getCount() != 0) return false;
            return normalAdmissionForPhoto(events, photoToken);
          });
      require(sources.entered.getCount() == 0 && sources.release.getCount() == 1, failurePhase);
      require(noMediaPermission(target) && secureActivity(activity), failurePhase);
        recording.requireCold(repository, selected);
      aRequest = imageRequestForPhoto(recording.events(beforeTapNs), photoToken);
      require(aRequest > 0, failurePhase);
      memory.aHeldObserved = true;

      try (memory) {
        memory.start();
        tapNs = SystemClock.elapsedRealtimeNanos();
        viewerRequest =
            ForegroundPreviewChecks.tapSeededCell(
                test,
                (MainActivity) activity,
                selected,
                tile,
                imageKey((MainActivity) activity, selected),
                seedEpoch,
                () -> true);
        require(viewerRequest > 0, 3);
        List<JSONObject> initial = recording.events(tapNs);
        JSONObject open = viewerOpen(initial, viewerRequest);
        require(open != null, 3);
        openNs = open.optLong("ns");
        require(openNs > 0, 3);
        final long requestId = viewerRequest;
        final long viewerOpenNs = openNs;
        final long heldImageRequest = aRequest;
        ForegroundPreviewChecks.Recording viewerRecording = recording;
        PhysicalSources heldSources = sources;

        if (expectedSerial) {
          await(
              "serial B waits while A holds normal admission",
              () -> serialWaiting(viewerRecording.events(viewerOpenNs), requestId)
                  && heldSources.release.getCount() == 1);
        } else {
          await(
              "candidate B submits a natural frame before A release",
              () -> {
                List<JSONObject> events = viewerRecording.events(viewerOpenNs);
                Stage first = stage(events, requestId, "preview");
                Stage second = stage(events, requestId, "original");
                return (first.committed || second.committed)
                    && heldSources.release.getCount() == 1;
              });
          firstFrameBeforeRelease = true;
        }
        require(sources.release.getCount() == 1, 4);
        sources.releaseA();
        releasedA = true;

        await(
            "both viewer stages and A gallery image terminate",
            () -> {
              List<JSONObject> events = viewerRecording.events(viewerOpenNs);
              return stage(events, requestId, "preview").terminal
                  && stage(events, requestId, "original").terminal
                  && imageBindNs(events, heldImageRequest) > 0;
            });
        List<JSONObject> finalEvents = viewerRecording.events(viewerOpenNs);
        preview = stage(finalEvents, requestId, "preview");
        original = stage(finalEvents, requestId, "original");
        aBindNs = imageBindNs(finalEvents, heldImageRequest);
      }

      failurePhase = 5;
      require(aBindNs > openNs && preview.terminal && original.terminal, failurePhase);
      require(preview.committed && original.committed, failurePhase);
      require(preview.hardware && original.hardware, failurePhase);
      require(validDimensions(preview, input, PREVIEW_EDGE), failurePhase);
      require(validDimensions(original, input, ORIGINAL_EDGE), failurePhase);
      require(original.frameNs >= preview.frameNs, failurePhase);
      require(sources.finished.getCount() == 0, failurePhase);
      passed = true;
    } catch (Exception | AssertionError ignored) {
      passed = false;
      if (failurePhase == 0) failurePhase = 9;
    } finally {
      if (sources != null) sources.releaseA();
      if (memory.started) memory.stop();
      if (activity != null) {
        try {
          finishActivity(test, activity);
        } catch (Exception | AssertionError ignored) {
          passed = false;
          failurePhase = 8;
        }
      }
      if (recording != null) {
        try {
          recording.close();
        } catch (RuntimeException | AssertionError ignored) {
          passed = false;
          failurePhase = 8;
        }
      }
      if (target != null && (held != null || selected != null || preflightA != null || preflightB != null)) {
        try {
          deleteOwnedCaches(target, held, selected, preflightA, preflightB);
        } catch (IOException ignored) {
          passed = false;
          failurePhase = 8;
        }
      }
      if (trialDirectory != null) {
        try {
          deleteTrialDirectory(trialDirectory.toPath());
        } catch (IOException ignored) {
          passed = false;
          failurePhase = 8;
        }
      }
      if (!releasedA && sources != null) sources.releaseA();
    }

    return new Result(
        passed,
        report(
            passed,
            failurePhase,
            expectedSerial,
            firstFrameBeforeRelease,
            preview,
            original,
            openNs,
            aBindNs,
            input,
            memory));
  }

  private static void runProtectedPreflight(
      Instrumentation test,
      Activity activity,
      PhotoRepository repository,
      ForegroundPreviewChecks.Recording recording,
      PhotoRepository.Photo a,
      PhotoRepository.Photo b,
      Bitmap tile)
      throws Exception {
    require(secureActivity(activity), 1);
    MainActivity main = (MainActivity) activity;
    ForegroundPreviewChecks.settleInitialIndex(test, main);
    long seedEpoch =
        ForegroundPreviewChecks.seedPhysicalGallery(
            test,
            main,
            repository,
            List.of(a, b),
            List.of(List.of(0), List.of(1)),
            1,
            tile);
    long request =
        ForegroundPreviewChecks.tapSeededCell(
            test,
            main,
            b,
            tile,
            imageKey(main, b),
            seedEpoch,
            () -> true);
    await(
        "secure synthetic viewer preflight frames",
        () -> {
          List<JSONObject> rows = recording.events(0);
          Stage preview = stage(rows, request, "preview");
          Stage original = stage(rows, request, "original");
          return preview.committed && original.committed && preview.hardware && original.hardware;
        });
  }

  private static Activity startSecureActivity(Instrumentation test, Context target) {
    Intent intent =
        new Intent(target, MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
    Activity activity = test.startActivitySync(intent);
    if (Build.VERSION.SDK_INT >= 33) activity.setRecentsScreenshotEnabled(false);
    activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    return activity;
  }

  private static boolean secureActivity(Activity activity) {
    if (activity == null || !activity.hasWindowFocus()) return false;
    int flags = activity.getWindow().getAttributes().flags;
    return (flags & WindowManager.LayoutParams.FLAG_SECURE) != 0
        && (flags & WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) == 0
        && (activity.getIntent().getFlags() & Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS) != 0;
  }

  private static boolean screenReady(Context context) {
    PowerManager power = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
    KeyguardManager keyguard = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
    return power != null && power.isInteractive() && keyguard != null && !keyguard.isKeyguardLocked();
  }

  private static boolean noMediaPermission(Context context) {
    for (String name :
        List.of(
            "READ_MEDIA_IMAGES",
            "READ_MEDIA_VIDEO",
            "READ_MEDIA_VISUAL_USER_SELECTED",
            "READ_EXTERNAL_STORAGE",
            "WRITE_EXTERNAL_STORAGE",
            "ACCESS_MEDIA_LOCATION")) {
      if (context.checkSelfPermission("android.permission." + name)
          != android.content.pm.PackageManager.PERMISSION_DENIED) return false;
    }
    return true;
  }

  private static Context fixtureContext(Context target, ContentResolver resolver) {
    return new ContextWrapper(target) {
      @Override
      public Context getApplicationContext() {
        return this;
      }

      @Override
      public ContentResolver getContentResolver() {
        return resolver;
      }
    };
  }

  private static PhotoRepository.Photo photo(Uri uri, String name, File source, long taken) {
    return new PhotoRepository.Photo(
        uri, name, "physical-trial/", source.length(), 1, taken);
  }

  private static Bitmap tile() {
    Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
    bitmap.eraseColor(Color.MAGENTA);
    return bitmap;
  }

  private static void writeSyntheticRaw(File file) throws IOException {
    Bitmap bitmap = Bitmap.createBitmap(96, 64, Bitmap.Config.ARGB_8888);
    try (ByteArrayOutputStream jpeg = new ByteArrayOutputStream()) {
      bitmap.eraseColor(Color.CYAN);
      require(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, jpeg), 1);
      Files.write(file.toPath(), ExifParityData.embedded(1, jpeg.toByteArray()));
    } finally {
      bitmap.recycle();
    }
  }

  private static void requireOriginalCold(Context context, PhotoRepository.Photo photo)
      throws IOException {
    File dir = new File(context.getCacheDir(), "originals");
    String key = ArchiveStore.key(photo);
    File image = new File(dir, key + "." + RawFormats.originalExtension(photo.name));
    File partial = new File(dir, key + ".part");
    require(!image.exists() && !partial.exists(), 2);
  }

  private static void deleteOwnedCaches(
      Context context,
      PhotoRepository.Photo held,
      PhotoRepository.Photo selected,
      PhotoRepository.Photo preflightA,
      PhotoRepository.Photo preflightB)
      throws IOException {
    for (PhotoRepository.Photo photo : new PhotoRepository.Photo[] {held, selected, preflightA, preflightB}) {
      if (photo == null) continue;
      String key = PhotoRepository.previewKey(photo);
      File previews = new File(context.getCacheDir(), "previews");
      File prepared = new File(context.getFilesDir(), "prepared-previews");
      for (File dir :
          List.of(previews, prepared)) {
        for (String suffix :
            List.of(".jpg", ".json", ".jpg.part", ".webp", ".webp.json", ".webp.part")) {
          Files.deleteIfExists(new File(dir, key + suffix).toPath());
        }
      }
      String originalKey = ArchiveStore.key(photo);
      File originals = new File(context.getCacheDir(), "originals");
      Files.deleteIfExists(
          new File(originals, originalKey + "." + RawFormats.originalExtension(photo.name)).toPath());
      Files.deleteIfExists(new File(originals, originalKey + ".part").toPath());
    }
  }

  private static void deleteTrialDirectory(Path directory) throws IOException {
    if (!Files.exists(directory)) return;
    try (var paths = Files.walk(directory)) {
      for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
    }
  }

  private static boolean normalAdmissionForPhoto(List<JSONObject> rows, long photoToken) {
    for (JSONObject request : rows) {
      if (!event(request, "image.request") || request.optLong("photo") != photoToken) continue;
      long imageRequest = request.optLong("request");
      for (JSONObject task : rows) {
        if (!event(task, "task.start") || task.optLong("parent") != imageRequest) continue;
        long taskRequest = task.optLong("request");
        for (JSONObject preview : rows) {
          if (!event(preview, "repository.preview.start") || preview.optLong("parent") != taskRequest) continue;
          long previewRequest = preview.optLong("request");
          if (rows.stream()
              .anyMatch(
                  e ->
                      event(e, "repository.admission_end")
                          && e.optLong("parent") == previewRequest
                          && "normal".equals(e.optString("lane"))
                          && "acquired".equals(e.optString("outcome")))) return true;
        }
      }
    }
    return false;
  }

  private static long imageRequestForPhoto(List<JSONObject> rows, long photoToken) {
    return rows.stream()
        .filter(e -> event(e, "image.request") && e.optLong("photo") == photoToken)
        .mapToLong(e -> e.optLong("request"))
        .findFirst()
        .orElse(0);
  }

  private static long imageBindNs(List<JSONObject> rows, long request) {
    return rows.stream()
        .filter(e -> event(e, "image.bind") && e.optLong("request") == request)
        .mapToLong(e -> e.optLong("ns"))
        .findFirst()
        .orElse(0);
  }

  private static JSONObject viewerOpen(List<JSONObject> rows, long request) {
    return rows.stream()
        .filter(e -> event(e, "viewer.open") && e.optLong("request") == request)
        .findFirst()
        .orElse(null);
  }

  private static boolean serialWaiting(List<JSONObject> rows, long request) {
    return ForegroundPreviewChecks.viewerSerialWaiting(rows, request);
  }

  private static Stage stage(List<JSONObject> rows, long request, String name) {
    Stage result = new Stage();
    JSONObject open = viewerOpen(rows, request);
    if (open == null) return result;
    String session = open.optString("session");
    long decoded = 0, bound = 0, drawn = 0;
    for (JSONObject event : rows) {
      long seq = event.optLong("seq");
      if (event.optLong("request") != request
          || !session.equals(event.optString("session"))
          || !name.equals(event.optString("stage"))) continue;
      if (PhysicalViewerChecks.event(event, "viewer.decoded")) {
        result.width = event.optInt("width", -1);
        result.height = event.optInt("height", -1);
        decoded = seq;
      } else if (PhysicalViewerChecks.event(event, "viewer.bind") && decoded > 0 && seq > decoded) {
        bound = seq;
      } else if (PhysicalViewerChecks.event(event, "viewer.draw")
          && bound > 0
          && seq > bound
          && event.optBoolean("hardware")) {
        drawn = seq;
        result.hardware = true;
      } else if (PhysicalViewerChecks.event(event, "viewer.frame_commit")
          && drawn > 0
          && seq > drawn) {
        result.committed = true;
        result.terminal = true;
        result.frameNs = event.optLong("ns");
      } else if (PhysicalViewerChecks.event(event, "viewer.end")) {
        result.terminal = true;
        if (result.endNs == 0) result.endNs = event.optLong("ns");
      }
    }
    return result;
  }

  private static boolean validDimensions(Stage stage, PhysicalRawInputChecks.Input input, int limit) {
    if (stage.width <= 0 || stage.height <= 0 || input == null) return false;
    int width = input.jpegWidth(), height = input.jpegHeight();
    int orientation = input.orientation();
    if (orientation >= 5 && orientation <= 8) {
      int swap = width;
      width = height;
      height = swap;
    }
    int edge = Math.max(width, height);
    if (limit == PREVIEW_EDGE) {
      int actualEdge = Math.max(stage.width, stage.height);
      if (edge > PREVIEW_EDGE && Math.abs(actualEdge - PREVIEW_EDGE) > 1) return false;
      if (edge <= PREVIEW_EDGE && Math.abs(actualEdge - edge) > 2) return false;
      int expectedMinor = Math.round((float) Math.min(width, height) * Math.min(PREVIEW_EDGE, edge) / edge);
      return Math.abs(Math.min(stage.width, stage.height) - expectedMinor) <= 3;
    }
    int sample = 1;
    while (((long) edge + sample - 1) / sample > limit) sample *= 2;
    int expectedMajor = (edge + sample - 1) / sample;
    int expectedMinor = (Math.min(width, height) + sample - 1) / sample;
    return Math.max(stage.width, stage.height) <= limit
        && Math.abs(Math.max(stage.width, stage.height) - expectedMajor) <= 3
        && Math.abs(Math.min(stage.width, stage.height) - expectedMinor) <= 3;
  }

  private static String report(
      boolean passed,
      int failurePhase,
      boolean serial,
      boolean firstFrameBeforeRelease,
      Stage preview,
      Stage original,
      long openNs,
      long aBindNs,
      PhysicalRawInputChecks.Input input,
      SampledMemory memory) {
    long previewMs = elapsedMs(openNs, preview.frameNs);
    long originalMs = elapsedMs(openNs, original.frameNs);
    long aMs = elapsedMs(openNs, aBindNs);
    JSONObject json = new JSONObject();
    try {
      json.put("pass", passed ? 1 : 0);
      json.put("failure_phase", failurePhase);
      json.put("serial_control", serial ? 1 : 0);
      json.put("first_frame_before_a_release", firstFrameBeforeRelease ? 1 : 0);
      json.put("a_provider_held", memory.aHeldObserved ? 1 : 0);
      json.put("preview_commit", preview.committed ? 1 : 0);
      json.put("original_commit", original.committed ? 1 : 0);
      json.put("preview_terminal", preview.terminal ? 1 : 0);
      json.put("original_terminal", original.terminal ? 1 : 0);
      json.put("preview_width_px", preview.width);
      json.put("preview_height_px", preview.height);
      json.put("original_width_px", original.width);
      json.put("original_height_px", original.height);
      json.put("source_jpeg_width_px", input == null ? -1 : input.jpegWidth());
      json.put("source_jpeg_height_px", input == null ? -1 : input.jpegHeight());
      json.put("orientation_dimensions_match", input != null && validDimensions(preview, input, PREVIEW_EDGE) && validDimensions(original, input, ORIGINAL_EDGE) ? 1 : 0);
      json.put("viewer_open_to_preview_frame_ms", previewMs);
      json.put("viewer_open_to_original_frame_ms", originalMs);
      json.put("viewer_open_to_a_bind_ms", aMs);
      json.put("memory_samples", memory.samples.get());
      json.put("pss_max_kb", memory.pssMax.get());
      json.put("native_pss_max_kb", memory.nativeMax.get());
      json.put("dalvik_pss_max_kb", memory.dalvikMax.get());
      json.put("graphics_pss_max_kb", memory.graphicsMax.get());
      json.put("graphics_metric_available", memory.graphicsAvailable.get() == 1 ? 1 : 0);
      json.put("vm_hwm_kb", readVmHwmKb());
      return json.toString();
    } catch (JSONException ignored) {
      return "{}";
    }
  }

  private static long elapsedMs(long startNs, long endNs) {
    return startNs > 0 && endNs >= startNs ? TimeUnit.NANOSECONDS.toMillis(endNs - startNs) : -1;
  }

  private static boolean event(JSONObject row, String name) {
    return name.equals(row.optString("event"));
  }

  private static void await(String fixedReason, Check condition) throws Exception {
    long deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
    do {
      if (condition.ready()) return;
      Thread.sleep(50);
    } while (SystemClock.elapsedRealtime() < deadline);
    throw new IOException("physical viewer check timed out");
  }

  private static void require(boolean condition, int phase) {
    if (!condition) throw new AssertionError("physical viewer phase " + phase);
  }

  private static void finishActivity(Instrumentation test, Activity activity) throws Exception {
    test.runOnMainSync(activity::finish);
    test.waitForIdleSync();
    MainActivity main = (MainActivity) activity;
    for (String pool : List.of("images", "scans", "actions")) {
      Object executor = field(main, pool);
      if (executor instanceof java.util.concurrent.ExecutorService service)
        require(service.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS), 8);
    }
  }

  private static Object field(Object instance, String name) {
    return ForegroundPreviewChecks.field(instance, name);
  }

  private static String imageKey(MainActivity activity, PhotoRepository.Photo photo) {
    return ForegroundPreviewChecks.imageKey(activity, photo);
  }

  @FunctionalInterface
  private interface Check {
    boolean ready() throws Exception;
  }

  private static final class Stage {
    int width = -1, height = -1;
    boolean committed, terminal, hardware;
    long frameNs, endNs;
  }

  private static final class SampledMemory implements AutoCloseable {
    final AtomicInteger samples = new AtomicInteger();
    final AtomicInteger graphicsAvailable = new AtomicInteger();
    final AtomicLong pssMax = new AtomicLong(-1), nativeMax = new AtomicLong(-1);
    final AtomicLong dalvikMax = new AtomicLong(-1), graphicsMax = new AtomicLong(NO_GRAPHICS_METRIC);
    volatile boolean started, aHeldObserved;
    private ScheduledExecutorService executor;

    void start() {
      executor = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "physical-viewer-memory"));
      started = true;
      executor.scheduleAtFixedRate(this::sample, 0, PSS_SAMPLE_MS, TimeUnit.MILLISECONDS);
    }

    private void sample() {
      try {
        Debug.MemoryInfo info = new Debug.MemoryInfo();
        Debug.getMemoryInfo(info);
        max(pssMax, info.getTotalPss());
        max(nativeMax, info.nativePss);
        max(dalvikMax, info.dalvikPss);
        Map<String, String> stats = info.getMemoryStats();
        String graphics = stats == null ? null : stats.get("summary.graphics");
        if (graphics != null) {
          try {
            max(graphicsMax, Long.parseLong(graphics));
            graphicsAvailable.set(1);
          } catch (NumberFormatException ignored) {
            graphicsAvailable.set(0);
          }
        }
        samples.incrementAndGet();
      } catch (RuntimeException ignored) {
        // Missing memory samples are counted by the fixed numeric report only.
      }
    }

    private static void max(AtomicLong max, long value) {
      max.accumulateAndGet(value, Math::max);
    }

    void stop() {
      if (executor == null) return;
      executor.shutdownNow();
      try {
        executor.awaitTermination(2, TimeUnit.SECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
      executor = null;
      started = false;
    }

    @Override
    public void close() {
      stop();
    }
  }

  private static long readVmHwmKb() {
    try (BufferedReader reader = new BufferedReader(new InputStreamReader(Files.newInputStream(Path.of("/proc/self/status"))))) {
      String line;
      while ((line = reader.readLine()) != null) {
        if (!line.startsWith("VmHWM:")) continue;
        String number = line.substring(6).trim().split("\\s+")[0];
        return Long.parseLong(number);
      }
    } catch (IOException | RuntimeException ignored) {
      return -1;
    }
    return -1;
  }

  private static final class PhysicalSources extends ContentProvider {
    private final Map<Uri, File> files = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile Uri heldUri;
    volatile CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    volatile CountDownLatch finished = new CountDownLatch(1);
    private volatile boolean releasedByTest;

    void put(Uri uri, File file, boolean hold) {
      files.put(uri, file);
      if (hold) heldUri = uri;
    }

    void clear() {
      files.clear();
      heldUri = null;
      entered = new CountDownLatch(1);
      release = new CountDownLatch(1);
      finished = new CountDownLatch(1);
    }

    void releaseA() {
      releasedByTest = true;
      release.countDown();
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
    public android.os.ParcelFileDescriptor openFile(Uri uri, String mode)
        throws FileNotFoundException {
      File file = files.get(uri);
      require(file != null && "r".equals(mode), 2);
      if (uri.equals(heldUri)) {
        entered.countDown();
        try {
          if (!release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            throw new FileNotFoundException("source gate timeout");
          return android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new FileNotFoundException("source gate interrupted");
        } finally {
          finished.countDown();
        }
      }
      return android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
      throw new UnsupportedOperationException();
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
}
