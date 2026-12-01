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
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.UUID;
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
    Set<File> ownedCacheFiles = new LinkedHashSet<>();
    boolean activityQuiescent = false;
    PhotoRepository.Photo held = null, selected = null, preflightA = null, preflightB = null;
    File preflightAFile = null, preflightBFile = null, heldFile = null, selectedFile = null;
    Bitmap tile = null;
    long viewerRequest = 0;
    long openNs = 0;
    long tapNs = 0;
    long bFirstFrameNs = 0;
    boolean firstFrameBeforeRelease = false;
    boolean passed = false;
    Stage preview = new Stage(), original = new Stage();
    List<JSONObject> finalEvents = List.of();
    long aTaskEndNs = 0;
    long aRequestNs = 0;
    long aProviderReleaseNs = 0;
    long aProviderEnteredNs = 0;
    long aAdmissionAcquiredNs = 0;
    long aRequest = 0;
    AReadChain aReadChain = null;
    RawExtraction extraction = new RawExtraction(0, 0);
    PhysicalRawInputChecks.Input input = null;
    SampledMemory memory = new SampledMemory();

    try {
      require(session != null && session.matches("[0-9a-f]{16}"), 1);
      require(screenReady(target), 1);
      require(noMediaPermission(target), 1);
      require(target.getContentResolver().getPersistedUriPermissions().isEmpty(), 1);

      trialDirectory = Files.createTempDirectory(target.getCacheDir().toPath(), "physical-viewer-").toFile();
      activity = startSecureActivity(test, target);
      Activity secureActivityReady = activity;
      await("secure synthetic activity ready", () -> secureActivity(secureActivityReady) && screenReady(target));

      ProviderInfo providerInfo = new ProviderInfo();
      providerInfo.authority = AUTHORITY;
      sources = new PhysicalSources();
      sources.attachInfo(target, providerInfo);
      ContentResolver resolver = ContentResolver.wrap(sources);
      Context fixture = fixtureContext(target, resolver);
      PhotoRepository repository = new PhotoRepository(fixture);
      recording = new ForegroundPreviewChecks.Recording(target, fixture);
      recording.start();
      String trialNonce = UUID.randomUUID().toString().replace("-", "");

      preflightAFile = new File(trialDirectory, "preflight-a.rw2");
      preflightBFile = new File(trialDirectory, "preflight-b.rw2");
      writeSyntheticRaw(preflightAFile);
      Files.copy(preflightAFile.toPath(), preflightBFile.toPath());
      Uri preflightAUri = Uri.parse("content://" + AUTHORITY + "/" + trialNonce + "/preflight/a");
      Uri preflightBUri = Uri.parse("content://" + AUTHORITY + "/" + trialNonce + "/preflight/b");
      sources.put(preflightAUri, preflightAFile, false);
      sources.put(preflightBUri, preflightBFile, false);
      preflightA = photo(preflightAUri, trialNonce + "-preflight-a.rw2", preflightAFile, 2, trialNonce);
      preflightB = photo(preflightBUri, trialNonce + "-preflight-b.rw2", preflightBFile, 1, trialNonce);
      registerOwnedCacheFiles(target, preflightA, ownedCacheFiles);
      registerOwnedCacheFiles(target, preflightB, ownedCacheFiles);
      recording.requireCold(repository, preflightA);
      recording.requireCold(repository, preflightB);
      requireOriginalCold(target, preflightA);
      requireOriginalCold(target, preflightB);
      tile = tile();
      runProtectedPreflight(test, activity, repository, recording, preflightA, preflightB, tile);
      finishActivity(test, activity);
      activity = null;
      activityQuiescent = true;

      failurePhase = 2;
      require(screenReady(target), failurePhase);
      input = PhysicalRawInputChecks.load(target, session);
      require(input.file().isFile() && input.bytes() > 0, failurePhase);
      require(OriginalCache.supportsSize(input.bytes()), failurePhase);
      heldFile = new File(trialDirectory, "trial-a.rw2");
      selectedFile = new File(trialDirectory, "trial-b.rw2");
      Files.copy(input.file().toPath(), heldFile.toPath());
      Files.copy(input.file().toPath(), selectedFile.toPath());
      require(heldFile.length() == input.bytes() && selectedFile.length() == input.bytes(), failurePhase);

      Uri heldUri = Uri.parse("content://" + AUTHORITY + "/" + trialNonce + "/trial/a");
      Uri selectedUri = Uri.parse("content://" + AUTHORITY + "/" + trialNonce + "/trial/b");
      sources.clear();
      sources.put(heldUri, heldFile, true);
      sources.put(selectedUri, selectedFile, false);
      held = photo(heldUri, trialNonce + "-trial-a.rw2", heldFile, 2, trialNonce);
      selected = photo(selectedUri, trialNonce + "-trial-b.rw2", selectedFile, 1, trialNonce);
      registerOwnedCacheFiles(target, held, ownedCacheFiles);
      registerOwnedCacheFiles(target, selected, ownedCacheFiles);
      require(!PhotoRepository.previewKey(held).equals(PhotoRepository.previewKey(selected)), failurePhase);
      require(!ArchiveStore.key(held).equals(ArchiveStore.key(selected)), failurePhase);
      recording.requireCold(repository, held);
      recording.requireCold(repository, selected);
      requireOriginalCold(target, held);
      requireOriginalCold(target, selected);

      activityQuiescent = false;
      activity = startSecureActivity(test, target);
      Activity trialActivity = activity;
      await("secure trial activity ready", () -> secureActivity(trialActivity) && screenReady(target));
      AtomicInteger preTapSecurityLost = new AtomicInteger();
      ForegroundPreviewChecks.settleInitialIndex(test, (MainActivity) activity);
      long observationStartNs = SystemClock.elapsedRealtimeNanos();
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
      final long heldPhotoToken = photoToken;
      ForegroundPreviewChecks.Recording activeRecording = recording;
      PhysicalSources activeSources = sources;
      await(
          "held A provider entered under normal admission",
          () -> {
            boolean secure = noMediaPermission(target) && secureActivity(trialActivity) && screenReady(target);
            if (!secure) preTapSecurityLost.set(1);
            if (!secure) return false;
            List<JSONObject> events = activeRecording.events(observationStartNs);
            requireNoDroppedRows(events, observationStartNs);
            return activeSources.heldSuccessfully()
                && aReadChain(events, heldPhotoToken, activeSources.enteredNs) != null;
          });
      require(sources.heldSuccessfully(), failurePhase);
      require(preTapSecurityLost.get() == 0, failurePhase);
      aProviderEnteredNs = sources.enteredNs;
      require(noMediaPermission(target) && secureActivity(trialActivity) && screenReady(target), failurePhase);
      aReadChain = aReadChain(recording.events(observationStartNs), photoToken, aProviderEnteredNs);
      require(aReadChain != null, failurePhase);
      aRequest = aReadChain.imageRequest();
      require(aRequest > 0, failurePhase);
      aRequestNs = requestNs(recording.events(observationStartNs), aRequest);
      aAdmissionAcquiredNs = aReadChain.acquiredNs();
      aTaskEndNs = taskEndNs(recording.events(observationStartNs), aReadChain.taskRequest());
      memory.aHeldObserved = true;

      try (memory) {
        memory.start();
        require(memory.samples.get() > 0, 3);
        require(noMediaPermission(target) && secureActivity(trialActivity) && screenReady(target), 3);
        ForegroundPreviewChecks.Recording traceRecording = recording;
        tapNs = SystemClock.elapsedRealtimeNanos();
        final long tapStartNs = tapNs;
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
        final long requestId = viewerRequest;
        java.util.function.BooleanSupplier secureNow = () -> {
          boolean ready = noMediaPermission(target) && secureActivity(trialActivity) && screenReady(target);
          if (!ready) preTapSecurityLost.set(1);
          return ready;
        };
        await("exact grid viewer open recorded", () -> {
          if (!secureNow.getAsBoolean()) return false;
          List<JSONObject> rows = traceRecording.events(tapStartNs);
          requireNoDroppedRows(rows, tapStartNs);
          return viewerOpen(rows, requestId) != null;
        });
        List<JSONObject> initial = traceRecording.events(tapStartNs);
        requireNoDroppedRows(initial, tapStartNs);
        JSONObject open = viewerOpen(initial, requestId);
        require(open != null && "grid".equals(open.optString("origin")), 3);
        openNs = open.optLong("ns");
        require(openNs > 0, 3);
        final long aTaskRequestId = aReadChain.taskRequest();
        ForegroundPreviewChecks.Recording viewerRecording = recording;
        PhysicalSources heldSources = sources;

        if (expectedSerial) {
          await(
              "serial B waits while A holds normal admission",
              () -> secureNow.getAsBoolean() && serialWaiting(viewerRecording.events(tapStartNs), requestId)
                  && heldSources.heldSuccessfully());
          require(preTapSecurityLost.get() == 0, 4);
          require(!hasFrame(viewerRecording.events(tapStartNs), requestId), 4);
        } else {
          await(
              "candidate B submits a natural frame before A release",
              () -> {
                List<JSONObject> events = viewerRecording.events(tapStartNs);
                Stage first = stage(events, requestId, "preview");
                Stage second = stage(events, requestId, "original");
                return secureNow.getAsBoolean()
                    && (first.committed || second.committed)
                    && viewerAdmissionAcquired(events, requestId, "normal")
                    && heldSources.heldSuccessfully();
              });
          require(preTapSecurityLost.get() == 0, 4);
          List<JSONObject> heldRows = viewerRecording.events(tapStartNs);
          bFirstFrameNs = minPositive(stage(heldRows, requestId, "preview").frameNs, stage(heldRows, requestId, "original").frameNs);
          require(bFirstFrameNs > 0 && hasFrame(heldRows, requestId)
              && viewerAdmissionAcquired(heldRows, requestId, "normal") && heldSources.heldSuccessfully(), 4);
        }
        require(sources.heldSuccessfully(), 4);
        require(noMediaPermission(target) && secureActivity(trialActivity) && screenReady(target), 4);
        sources.releaseA();
        aProviderReleaseNs = sources.releaseNs;
        require(aProviderReleaseNs > 0, 4);
        if (!expectedSerial) {
          firstFrameBeforeRelease = bFirstFrameNs <= aProviderReleaseNs;
          require(firstFrameBeforeRelease, 4);
        }

        await(
            "both viewer stages and A gallery task terminate",
            () -> {
              List<JSONObject> events = viewerRecording.events(tapStartNs);
              return secureNow.getAsBoolean()
                  && stage(events, requestId, "preview").terminal
                  && stage(events, requestId, "original").terminal
                  && taskEndNs(events, aTaskRequestId) > 0
                  && heldSources.returnedSuccessfully();
            });
        finalEvents = viewerRecording.events(tapStartNs);
        requireNoDroppedRows(finalEvents, tapStartNs);
        preview = stage(finalEvents, requestId, "preview");
        original = stage(finalEvents, requestId, "original");
        aTaskEndNs = taskEndNs(finalEvents, aTaskRequestId);
        memory.finishAfter(Math.max(aTaskEndNs, Math.max(terminalNs(preview), terminalNs(original))));
      }

      failurePhase = 5;
      require(aTaskEndNs > aRequestNs && preview.terminal && original.committed, failurePhase);
      require(sources.returnedNs > aProviderReleaseNs && aTaskEndNs > sources.returnedNs, failurePhase);
      require(preview.committed || preview.superseded, failurePhase);
      require(original.hardware && (!preview.committed || preview.hardware), failurePhase);
      require((preview.width <= 0 && preview.superseded) || validDimensions(preview, input, PREVIEW_EDGE), failurePhase);
      require(validDimensions(original, input, ORIGINAL_EDGE), failurePhase);
      require(preview.committed ? original.frameNs >= preview.frameNs : preview.endNs <= original.frameNs, failurePhase);
      require(!expectedSerial || original.frameNs > aProviderReleaseNs, failurePhase);
      extraction = rawExtraction(finalEvents, viewerRequest);
      require(extraction.found(), failurePhase);
      require(sources.returnedSuccessfully(), failurePhase);
      require(memory.covered(tapNs, Math.max(aTaskEndNs, Math.max(terminalNs(preview), terminalNs(original)))), failurePhase);
      passed = true;
    } catch (Exception | AssertionError ignored) {
      passed = false;
      if (failurePhase == 0) failurePhase = 9;
    } finally {
      if (sources != null) {
        sources.releaseA();
        if (aProviderEnteredNs == 0) aProviderEnteredNs = sources.enteredNs;
        if (aProviderReleaseNs == 0) aProviderReleaseNs = sources.releaseNs;
      }
      if (memory.started) memory.stop();
      if (activity != null) {
        try {
          finishActivity(test, activity);
          activityQuiescent = true;
        } catch (Exception | AssertionError ignored) {
          passed = false;
          activityQuiescent = false;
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
      boolean sourceQuiescent = sources == null || waitForSourceQuiescence(sources);
      boolean cleanupSafe = activityQuiescent && sourceQuiescent;
      if (target != null && activityQuiescent && sourceQuiescent) {
        try {
          deleteOwnedFiles(ownedCacheFiles);
        } catch (IOException ignored) {
          passed = false;
          cleanupSafe = false;
          failurePhase = 8;
        }
      }
      if (trialDirectory != null && cleanupSafe) {
        try {
          deleteTrialDirectory(trialDirectory.toPath());
        } catch (IOException ignored) {
          passed = false;
          failurePhase = 8;
          try {
            writePendingCleanupReceipt(trialDirectory, ownedCacheFiles);
          } catch (IOException receiptFailure) {
            passed = false;
          }
        }
      } else if (trialDirectory != null) {
        try {
          writePendingCleanupReceipt(trialDirectory, ownedCacheFiles);
        } catch (IOException ignored) {
          passed = false;
          failurePhase = 8;
        }
      }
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
            aTaskEndNs,
            aProviderEnteredNs,
            aProviderReleaseNs,
            aAdmissionAcquiredNs,
            extraction,
            sources != null && sources.returnedSuccessfully(),
            sources != null && sources.timedOut(),
            sources != null && sources.interrupted(),
            sources == null ? 0 : sources.returnedNs,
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
          return (preview.committed || preview.superseded)
              && original.committed
              && (!preview.committed || preview.hardware)
              && original.hardware;
        });
  }

  private static Activity startSecureActivity(Instrumentation test, Context target) {
    Intent intent =
        new Intent(target, MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
    Activity activity = test.startActivitySync(intent);
    test.runOnMainSync(
        () -> {
          if (Build.VERSION.SDK_INT >= 33) activity.setRecentsScreenshotEnabled(false);
          activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        });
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

  private static PhotoRepository.Photo photo(Uri uri, String name, File source, long taken, String folder) {
    return new PhotoRepository.Photo(
        uri, name, "physical-trial-" + folder + "/", source.length(), 1, taken);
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

  private static void registerOwnedCacheFiles(Context context, PhotoRepository.Photo photo, Set<File> owned)
      throws IOException {
    String previewKey = PhotoRepository.previewKey(photo);
    for (File dir : List.of(new File(context.getCacheDir(), "previews"), new File(context.getFilesDir(), "prepared-previews"))) {
      for (String suffix : List.of(".jpg", ".json", ".jpg.part", ".webp", ".webp.json", ".webp.part")) {
        File file = new File(dir, previewKey + suffix);
        require(!file.exists(), 2);
        owned.add(file);
      }
    }
    String originalKey = ArchiveStore.key(photo);
    File originals = new File(context.getCacheDir(), "originals");
    for (String suffix : List.of("." + RawFormats.originalExtension(photo.name), ".part")) {
      File file = new File(originals, originalKey + suffix);
      require(!file.exists(), 2);
      owned.add(file);
    }
  }

  private static void deleteOwnedFiles(Set<File> owned) throws IOException {
    for (File file : owned) Files.deleteIfExists(file.toPath());
  }

  private static void writePendingCleanupReceipt(File directory, Set<File> owned) throws IOException {
    File receipt = new File(directory, "pending-owned-cleanup.txt");
    try (var writer = Files.newBufferedWriter(receipt.toPath())) {
      for (File file : owned) writer.write(file.getAbsolutePath() + "\n");
      for (String name : List.of("preflight-a.rw2", "preflight-b.rw2", "trial-a.rw2", "trial-b.rw2")) {
        File file = new File(directory, name);
        if (file.exists()) writer.write(file.getAbsolutePath() + "\n");
      }
    }
  }

  private static boolean waitForSourceQuiescence(PhysicalSources sources) {
    long deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
    while (SystemClock.elapsedRealtime() < deadline) {
      if (sources.quiescent()) return true;
      try {
        Thread.sleep(25);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return sources.quiescent();
  }

  private static void deleteTrialDirectory(Path directory) throws IOException {
    if (!Files.exists(directory)) return;
    try (var paths = Files.walk(directory)) {
      for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
    }
  }

  private static long requestNs(List<JSONObject> rows, long request) {
    return rows.stream().filter(e -> event(e, "image.request") && e.optLong("request") == request)
        .mapToLong(e -> e.optLong("ns")).findFirst().orElse(0);
  }

  private static AReadChain aReadChain(List<JSONObject> rows, long photoToken, long providerEnteredNs) {
    for (JSONObject image : rows) {
      if (!event(image, "image.request") || image.optLong("photo") != photoToken) continue;
      long imageId = image.optLong("request");
      for (JSONObject task : rows) {
        if (!event(task, "task.start") || task.optLong("parent") != imageId
            || !"MainActivity.images".equals(task.optString("pool"))) continue;
        long taskId = task.optLong("request");
        for (JSONObject preview : rows) {
          if (!event(preview, "repository.preview.start") || preview.optLong("parent") != taskId) continue;
          long previewId = preview.optLong("request");
          JSONObject acquired = rows.stream().filter(e -> event(e, "repository.lock_acquired")
              && e.optLong("request") == previewId).findFirst().orElse(null);
          if (acquired == null || acquired.optLong("ns") < image.optLong("ns")
              || acquired.optLong("ns") > providerEnteredNs || acquired.optLong("seq") <= preview.optLong("seq")) continue;
          for (JSONObject source : rows) {
            if (!event(source, "repository.sourcePreview.start") || source.optLong("parent") != previewId
                || source.optLong("seq") <= acquired.optLong("seq")) continue;
            JSONObject inspect = rows.stream().filter(e -> event(e, "raw.inspect.start")
                && e.optLong("parent") == source.optLong("request")
                && e.optLong("seq") > source.optLong("seq")).findFirst().orElse(null);
            if (inspect != null && inspect.optLong("ns") <= providerEnteredNs
                && image.optLong("seq") < task.optLong("seq")) {
              return new AReadChain(imageId, taskId, previewId, acquired.optLong("ns"));
            }
          }
        }
      }
    }
    return null;
  }

  private static long taskEndNs(List<JSONObject> rows, long taskId) {
    return rows.stream().filter(e -> event(e, "task.end") && e.optLong("request") == taskId)
        .mapToLong(e -> e.optLong("ns")).findFirst().orElse(0);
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

  private static boolean hasFrame(List<JSONObject> rows, long request) {
    return hasFrameAtOrBefore(rows, request, Long.MAX_VALUE);
  }

  private static RawExtraction rawExtraction(List<JSONObject> rows, long viewerRequest) {
    JSONObject started = rows.stream().filter(e -> event(e, "viewer.start")
        && e.optLong("request") == viewerRequest && "preview".equals(e.optString("stage"))).findFirst().orElse(null);
    if (started == null) return new RawExtraction(0, 0);
    long taskId = started.optLong("parent");
    if (rows.stream().noneMatch(e -> event(e, "task.start") && e.optLong("request") == taskId
        && "MainActivity.actions".equals(e.optString("pool")))) return new RawExtraction(0, 0);
    for (JSONObject preview : rows) {
      if (!event(preview, "repository.preview.start") || preview.optLong("parent") != taskId) continue;
      long spanId = preview.optLong("request");
      for (JSONObject source : rows) {
        if (!event(source, "repository.sourcePreview.start") || source.optLong("parent") != spanId) continue;
        JSONObject rawStart = rows.stream().filter(e -> event(e, "raw.extract.start")
            && e.optLong("parent") == source.optLong("request")).findFirst().orElse(null);
        if (rawStart == null) continue;
        long rawId = rawStart.optLong("request");
        JSONObject rawEnd = rows.stream().filter(e -> event(e, "raw.extract.end") && e.optLong("request") == rawId
            && e.optLong("ns") >= rawStart.optLong("ns")).findFirst().orElse(null);
        if (rawEnd != null) return new RawExtraction(rawStart.optLong("ns"), rawEnd.optLong("ns"));
      }
    }
    return new RawExtraction(0, 0);
  }

  private static void requireNoDroppedRows(List<JSONObject> rows, long sinceNs) {
    require(rows.stream().filter(e -> e.optLong("ns") >= sinceNs).allMatch(e -> e.optInt("dropped") == 0), 3);
  }

  private static boolean viewerAdmissionAcquired(List<JSONObject> rows, long viewerRequest, String lane) {
    JSONObject started = rows.stream().filter(e -> event(e, "viewer.start")
        && e.optLong("request") == viewerRequest && "preview".equals(e.optString("stage"))).findFirst().orElse(null);
    if (started == null) return false;
    long taskId = started.optLong("parent");
    if (rows.stream().noneMatch(e -> event(e, "task.start") && e.optLong("request") == taskId
        && "MainActivity.actions".equals(e.optString("pool")))) return false;
    for (JSONObject span : rows) {
      if (!event(span, "repository.preview.start") || span.optLong("parent") != taskId) continue;
      long spanId = span.optLong("request");
      for (JSONObject admission : rows) {
        if (!event(admission, "repository.admission_start") || admission.optLong("parent") != spanId
            || !lane.equals(admission.optString("lane"))) continue;
        long admissionId = admission.optLong("request");
        return rows.stream().anyMatch(e -> event(e, "repository.admission_end")
            && e.optLong("request") == admissionId && "acquired".equals(e.optString("outcome")));
      }
    }
    return false;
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
        result.superseded = "superseded".equals(event.optString("reason"));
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
    int sample = 1;
    while (((long) edge + sample - 1) / sample > limit) sample *= 2;
    int expectedWidth = (width + sample - 1) / sample;
    int expectedHeight = (height + sample - 1) / sample;
    if (limit == PREVIEW_EDGE) {
      return Math.abs(stage.width - expectedWidth) <= 3 && Math.abs(stage.height - expectedHeight) <= 3;
    }
    return stage.width <= limit && stage.height <= limit
        && Math.abs(stage.width - expectedWidth) <= 3 && Math.abs(stage.height - expectedHeight) <= 3;
  }

  private static long terminalNs(Stage stage) {
    return Math.max(stage.frameNs, stage.endNs);
  }

  private static String report(
      boolean passed,
      int failurePhase,
      boolean serial,
      boolean firstFrameBeforeRelease,
      Stage preview,
      Stage original,
      long openNs,
      long aTaskEndNs,
      long aProviderEnteredNs,
      long aProviderReleaseNs,
      long aAdmissionAcquiredNs,
      RawExtraction extraction,
      boolean providerReturned,
      boolean providerTimedOut,
      boolean providerInterrupted,
      long providerReturnedNs,
      PhysicalRawInputChecks.Input input,
      SampledMemory memory) {
    long previewMs = elapsedMs(openNs, preview.frameNs);
    long originalMs = elapsedMs(openNs, original.frameNs);
    long aMs = elapsedMs(openNs, aTaskEndNs);
    long firstFrameNs = minPositive(preview.frameNs, original.frameNs);
    JSONObject json = new JSONObject();
    try {
      json.put("pass", passed ? 1 : 0);
      json.put("failure_phase", failurePhase);
      json.put("serial_control", serial ? 1 : 0);
      json.put("first_frame_before_a_release", firstFrameBeforeRelease ? 1 : 0);
      json.put("a_provider_held", memory.aHeldObserved ? 1 : 0);
      json.put("a_provider_entered", aProviderEnteredNs > 0 ? 1 : 0);
      json.put("a_provider_entered_ns", aProviderEnteredNs);
      json.put("a_provider_release_ns", aProviderReleaseNs);
      json.put("a_repository_acquired_ns", aAdmissionAcquiredNs);
      json.put("a_task_end_ns", aTaskEndNs);
      json.put("a_provider_returned", providerReturned ? 1 : 0);
      json.put("a_provider_timed_out", providerTimedOut ? 1 : 0);
      json.put("a_provider_interrupted", providerInterrupted ? 1 : 0);
      json.put("a_provider_returned_ns", providerReturnedNs);
      json.put("preview_commit", preview.committed ? 1 : 0);
      json.put("preview_superseded", preview.superseded ? 1 : 0);
      json.put("original_commit", original.committed ? 1 : 0);
      json.put("preview_terminal", preview.terminal ? 1 : 0);
      json.put("original_terminal", original.terminal ? 1 : 0);
      json.put("preview_terminal_ns", terminalNs(preview));
      json.put("original_terminal_ns", terminalNs(original));
      json.put("preview_dimensions_available", preview.width > 0 && preview.height > 0 ? 1 : 0);
      json.put("preview_width_px", preview.width);
      json.put("preview_height_px", preview.height);
      json.put("original_width_px", original.width);
      json.put("original_height_px", original.height);
      json.put("source_jpeg_width_px", input == null ? -1 : input.jpegWidth());
      json.put("source_jpeg_height_px", input == null ? -1 : input.jpegHeight());
      json.put("source_bytes", input == null ? -1 : input.bytes());
      json.put("orientation_dimensions_match", input != null
          && ((preview.superseded && preview.width <= 0) || validDimensions(preview, input, PREVIEW_EDGE))
          && validDimensions(original, input, ORIGINAL_EDGE) ? 1 : 0);
      json.put("viewer_open_to_preview_frame_ms", previewMs);
      json.put("viewer_open_to_original_frame_ms", originalMs);
      json.put("viewer_open_to_a_task_end_ms", aMs);
      json.put("viewer_open_ns", openNs);
      json.put("first_frame_ns", firstFrameNs);
      json.put("first_frame_to_a_release_ms", elapsedMs(firstFrameNs, aProviderReleaseNs));
      json.put("cold_raw_extract", extraction.found() ? 1 : 0);
      json.put("raw_extract_start_ns", extraction.startNs());
      json.put("raw_extract_end_ns", extraction.endNs());
      json.put("cold_raw_extract_duration_ms", elapsedMs(extraction.startNs(), extraction.endNs()));
      json.put("memory_samples", memory.samples.get());
      json.put("memory_sample_failures", memory.failures.get());
      json.put("memory_first_sample_ns", memory.firstNs);
      json.put("memory_last_sample_ns", memory.lastNs);
      json.put("memory_coverage_complete", memory.coverageComplete ? 1 : 0);
      json.put("memory_sampler_terminated", memory.terminated ? 1 : 0);
      json.put("pss_max_kb", memory.pssMax.get());
      json.put("native_pss_max_kb", memory.nativeMax.get());
      json.put("dalvik_pss_max_kb", memory.dalvikMax.get());
      json.put("graphics_pss_max_kb", memory.graphicsMax.get());
      json.put("graphics_metric_available", memory.graphicsAvailable.get() == 1 ? 1 : 0);
      json.put("vm_hwm_kb", readVmHwmKb());
      json.put("vm_hwm_process_lifetime", 1);
      return json.toString();
    } catch (JSONException ignored) {
      return "{}";
    }
  }

  private static long elapsedMs(long startNs, long endNs) {
    return startNs > 0 && endNs >= startNs ? TimeUnit.NANOSECONDS.toMillis(endNs - startNs) : -1;
  }

  private static long minPositive(long first, long second) {
    if (first <= 0) return second;
    if (second <= 0) return first;
    return Math.min(first, second);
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
    boolean committed, terminal, hardware, superseded;
    long frameNs, endNs;
  }

  private record RawExtraction(long startNs, long endNs) {
    boolean found() {
      return startNs > 0 && endNs >= startNs;
    }
  }

  private record AReadChain(long imageRequest, long taskRequest, long previewSpan, long acquiredNs) {}

  private static final class SampledMemory implements AutoCloseable {
    final AtomicInteger samples = new AtomicInteger();
    final AtomicInteger failures = new AtomicInteger();
    final AtomicInteger graphicsAvailable = new AtomicInteger();
    final AtomicLong pssMax = new AtomicLong(-1), nativeMax = new AtomicLong(-1);
    final AtomicLong dalvikMax = new AtomicLong(-1), graphicsMax = new AtomicLong(NO_GRAPHICS_METRIC);
    volatile boolean started, aHeldObserved, coverageComplete, terminated;
    volatile long firstNs, lastNs, requiredEndNs;
    private ScheduledExecutorService executor;

    void start() {
      executor = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "physical-viewer-memory"));
      started = true;
      sample();
      executor.scheduleAtFixedRate(this::sample, 0, PSS_SAMPLE_MS, TimeUnit.MILLISECONDS);
    }

    private void sample() {
      try {
        long sampledNs = SystemClock.elapsedRealtimeNanos();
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
        if (firstNs == 0) firstNs = sampledNs;
        lastNs = sampledNs;
        samples.incrementAndGet();
      } catch (RuntimeException ignored) {
        failures.incrementAndGet();
      }
    }

    private static void max(AtomicLong max, long value) {
      max.accumulateAndGet(value, Math::max);
    }

    void stop() {
      if (executor == null) return;
      executor.shutdownNow();
      try {
        terminated = executor.awaitTermination(2, TimeUnit.SECONDS);
      } catch (InterruptedException interrupted) {
        failures.incrementAndGet();
        Thread.currentThread().interrupt();
        terminated = false;
      }
      executor = null;
      started = false;
    }

    void finishAfter(long completionNs) {
      requiredEndNs = completionNs;
      sample();
    }

    boolean covered(long startNs, long completionNs) {
      coverageComplete = samples.get() > 0 && failures.get() == 0 && firstNs > 0 && firstNs <= startNs
          && lastNs >= completionNs && completionNs >= requiredEndNs && terminated;
      return coverageComplete;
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
    private volatile String outcome = "not_entered";
    private final AtomicInteger heldOpens = new AtomicInteger();
    volatile long enteredNs, releaseNs, returnedNs;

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
      outcome = "not_entered";
      heldOpens.set(0);
      enteredNs = releaseNs = returnedNs = 0;
    }

    void releaseA() {
      synchronized (this) {
        if (releaseNs == 0) {
          releaseNs = SystemClock.elapsedRealtimeNanos();
          if (entered.getCount() == 1) outcome = "released_without_provider";
          else if ("waiting".equals(outcome)) outcome = "released_by_test";
        }
      }
      release.countDown();
    }

    synchronized boolean heldSuccessfully() {
      return entered.getCount() == 0 && release.getCount() == 1 && "waiting".equals(outcome) && enteredNs > 0;
    }

    synchronized boolean returnedSuccessfully() {
      return "returned".equals(outcome) && returnedNs > releaseNs && finished.getCount() == 0;
    }

    synchronized boolean timedOut() {
      return "timed_out".equals(outcome);
    }

    synchronized boolean interrupted() {
      return "interrupted".equals(outcome);
    }

    synchronized boolean quiescent() {
      return entered.getCount() == 1 && ("not_entered".equals(outcome) || "released_without_provider".equals(outcome))
          || finished.getCount() == 0 && List.of("returned", "timed_out", "interrupted").contains(outcome);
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
        if (heldOpens.getAndIncrement() > 0)
          return android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY);
        outcome = "waiting";
        enteredNs = SystemClock.elapsedRealtimeNanos();
        entered.countDown();
        try {
          if (!release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            outcome = "timed_out";
            throw new FileNotFoundException("source gate timeout");
          }
          if (!"released_by_test".equals(outcome)) throw new FileNotFoundException("source gate invalid release");
          android.os.ParcelFileDescriptor descriptor = android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY);
          synchronized (this) {
            outcome = "returned";
            returnedNs = SystemClock.elapsedRealtimeNanos();
          }
          return descriptor;
        } catch (InterruptedException interrupted) {
          outcome = "interrupted";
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
