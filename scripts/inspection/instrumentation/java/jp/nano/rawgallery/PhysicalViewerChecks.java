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
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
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
    int failurePhase = 1;
    Context target = test.getTargetContext();
    Activity activity = null;
    PhysicalSources sources = null;
    ForegroundPreviewChecks.Recording recording = null;
    File trialDirectory = null;
    Set<File> ownedCacheFiles = new LinkedHashSet<>();
    boolean activityQuiescent = true;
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
      for (String name : List.of("preflight-a.rw2", "preflight-b.rw2", "trial-a.rw2", "trial-b.rw2",
          "diagnostics/events.jsonl", "diagnostics/previous.jsonl"))
        ownedCacheFiles.add(new File(trialDirectory, name));
      writePendingCleanupReceipt(trialDirectory, ownedCacheFiles);
      activityQuiescent = false;
      activity = startSecureActivity(test, target);
      Activity secureActivityReady = activity;
      await("secure synthetic activity ready", () -> protectedScreen(test, secureActivityReady));

      ProviderInfo providerInfo = new ProviderInfo();
      providerInfo.authority = AUTHORITY;
      sources = new PhysicalSources();
      sources.attachInfo(target, providerInfo);
      ContentResolver resolver = ContentResolver.wrap(sources);
      Context fixture = fixtureContext(target, resolver, trialDirectory);
      PhotoRepository repository = new PhotoRepository(fixture);
      recording = new ForegroundPreviewChecks.Recording(target, fixture);
      recording.start();
      String trialNonce = UUID.randomUUID().toString().replace("-", "");

      File preflightAFile = new File(trialDirectory, "preflight-a.rw2");
      File preflightBFile = new File(trialDirectory, "preflight-b.rw2");
      writeSyntheticRaw(preflightAFile);
      Files.copy(preflightAFile.toPath(), preflightBFile.toPath());
      Uri preflightAUri = Uri.parse("content://" + AUTHORITY + "/" + trialNonce + "/preflight/a");
      Uri preflightBUri = Uri.parse("content://" + AUTHORITY + "/" + trialNonce + "/preflight/b");
      sources.put(preflightAUri, preflightAFile, false);
      sources.put(preflightBUri, preflightBFile, false);
      PhotoRepository.Photo preflightA = photo(preflightAUri, trialNonce + "-preflight-a.rw2", preflightAFile, 2, trialNonce);
      PhotoRepository.Photo preflightB = photo(preflightBUri, trialNonce + "-preflight-b.rw2", preflightBFile, 1, trialNonce);
      registerOwnedCacheFiles(target, fixture, preflightA, sources, ownedCacheFiles);
      registerOwnedCacheFiles(target, fixture, preflightB, sources, ownedCacheFiles);
      requireOriginalTrimSafe(target, ownedCacheFiles);
      writePendingCleanupReceipt(trialDirectory, ownedCacheFiles);
      recording.requireCold(repository, preflightA);
      recording.requireCold(repository, preflightB);
      Bitmap tile = tile();
      runProtectedPreflight(test, activity, repository, recording, preflightA, preflightB, tile, sources);
      finishActivity(test, activity);
      activity = null;
      activityQuiescent = true;

      failurePhase = 2;
      activityQuiescent = false;
      activity = startSecureActivity(test, target);
      Activity trialActivity = activity;
      await("secure trial activity ready", () -> protectedScreen(test, trialActivity));
      ForegroundPreviewChecks.settleInitialIndex(test, (MainActivity) activity);
      require(protectedScreen(test, trialActivity), failurePhase);
      input = PhysicalRawInputChecks.load(target, session);
      require(input.file().isFile() && input.bytes() > 0, failurePhase);
      require(OriginalCache.supportsSize(input.bytes()), failurePhase);
      File heldFile = new File(trialDirectory, "trial-a.rw2");
      File selectedFile = new File(trialDirectory, "trial-b.rw2");
      Files.copy(input.file().toPath(), heldFile.toPath());
      Files.copy(input.file().toPath(), selectedFile.toPath());
      require(heldFile.length() == input.bytes() && selectedFile.length() == input.bytes(), failurePhase);

      Uri heldUri = Uri.parse("content://" + AUTHORITY + "/" + trialNonce + "/trial/a");
      Uri selectedUri = Uri.parse("content://" + AUTHORITY + "/" + trialNonce + "/trial/b");
      sources.clear();
      sources.put(heldUri, heldFile, true);
      sources.put(selectedUri, selectedFile, false);
      PhotoRepository.Photo held = photo(heldUri, trialNonce + "-trial-a.rw2", heldFile, 2, trialNonce);
      PhotoRepository.Photo selected = photo(selectedUri, trialNonce + "-trial-b.rw2", selectedFile, 1, trialNonce);
      registerOwnedCacheFiles(target, fixture, held, sources, ownedCacheFiles);
      registerOwnedCacheFiles(target, fixture, selected, sources, ownedCacheFiles);
      requireOriginalTrimSafe(target, ownedCacheFiles);
      writePendingCleanupReceipt(trialDirectory, ownedCacheFiles);
      require(!PhotoRepository.previewKey(held).equals(PhotoRepository.previewKey(selected)), failurePhase);
      require(!ArchiveStore.key(held).equals(ArchiveStore.key(selected)), failurePhase);
      recording.requireCold(repository, held);
      recording.requireCold(repository, selected);
      require(protectedScreen(test, trialActivity), failurePhase);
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
      require(seedEpoch >= 0 && protectedScreen(test, trialActivity), failurePhase);
      recording.requireCold(repository, selected);
      long heldPhotoToken = DiagnosticLog.photo(held);
      ForegroundPreviewChecks.Recording activeRecording = recording;
      PhysicalSources activeSources = sources;
      await(
          "held A provider entered under normal admission",
          () -> {
            require(protectedScreen(test, trialActivity), 2);
            List<JSONObject> events = activeRecording.events(observationStartNs);
            requireNoDroppedRows(events, observationStartNs);
            return activeSources.heldSuccessfully()
                && aReadChain(events, heldPhotoToken, activeSources.heldSpan, activeSources.heldThread,
                    activeSources.enteredNs, expectedSerial) != null;
          });
      require(sources.heldSuccessfully(), failurePhase);
      aProviderEnteredNs = sources.enteredNs;
      require(protectedScreen(test, trialActivity), failurePhase);
      aReadChain = aReadChain(recording.events(observationStartNs), heldPhotoToken, sources.heldSpan,
          sources.heldThread, sources.enteredNs, expectedSerial);
      require(aReadChain != null, failurePhase);
      aRequestNs = aReadChain.imageNs();
      aAdmissionAcquiredNs = aReadChain.acquiredNs();
      memory.aHeldObserved = true;

      failurePhase = 3;
      try (memory) {
        memory.start();
        require(memory.samples.get() > 0, 3);
        require(protectedScreen(test, trialActivity), 3);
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
                () -> protectedScreen(test, trialActivity) && activeSources.heldSuccessfully()
                    && activeSources.unopened(selectedUri));
        require(viewerRequest > 0, 3);
        final long requestId = viewerRequest;
        await("exact grid viewer open recorded", () -> {
          require(protectedScreen(test, trialActivity), 3);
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

        failurePhase = 4;
        if (expectedSerial) {
          await(
              "serial B waits while A holds normal admission",
              () -> {
                require(protectedScreen(test, trialActivity) && heldSources.heldSuccessfully(), 4);
                return serialWaiting(viewerRecording.events(tapStartNs), requestId);
              });
          require(!hasFrame(viewerRecording.events(tapStartNs), requestId), 4);
        } else {
          await(
              "candidate B submits a natural frame before A release",
              () -> {
                List<JSONObject> events = viewerRecording.events(tapStartNs);
                Stage first = stage(events, requestId, "preview");
                Stage second = stage(events, requestId, "original");
                require(protectedScreen(test, trialActivity) && heldSources.heldSuccessfully(), 4);
                return (first.committed || second.committed) && viewerAdmissionAcquired(events, requestId, "viewer");
              });
          List<JSONObject> heldRows = viewerRecording.events(tapStartNs);
          bFirstFrameNs = minPositive(stage(heldRows, requestId, "preview").frameNs, stage(heldRows, requestId, "original").frameNs);
          require(bFirstFrameNs > 0 && hasFrame(heldRows, requestId)
              && viewerAdmissionAcquired(heldRows, requestId, "viewer") && heldSources.heldSuccessfully(), 4);
        }
        require(sources.heldSuccessfully(), 4);
        require(protectedScreen(test, trialActivity), 4);
        sources.releaseA();
        aProviderReleaseNs = sources.releaseNs;
        require(aProviderReleaseNs > 0, 4);
        if (!expectedSerial) {
          firstFrameBeforeRelease = bFirstFrameNs >= aProviderEnteredNs && bFirstFrameNs < aProviderReleaseNs;
          require(firstFrameBeforeRelease, 4);
        }

        await(
            "both viewer stages and A gallery task terminate",
            () -> {
              List<JSONObject> events = viewerRecording.events(tapStartNs);
              require(protectedScreen(test, trialActivity), 4);
              return stage(events, requestId, "preview").terminal
                  && stage(events, requestId, "original").terminal
                  && taskEndNs(events, aTaskRequestId) > 0
                  && heldSources.returnedSuccessfully();
            });
        finalEvents = viewerRecording.events(observationStartNs);
        requireNoDroppedRows(finalEvents, observationStartNs);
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
      require(validDimensions(preview, input, PREVIEW_EDGE), failurePhase);
      require(validDimensions(original, input, ORIGINAL_EDGE), failurePhase);
      require(preview.committed ? original.frameNs >= preview.frameNs : preview.endNs <= original.frameNs, failurePhase);
      long firstFrameNs = minPositive(preview.frameNs, original.frameNs);
      require(expectedSerial ? firstFrameNs > aProviderReleaseNs
          : firstFrameNs >= aProviderEnteredNs && firstFrameNs < aProviderReleaseNs, failurePhase);
      require(sourceExtraction(finalEvents, aReadChain.source(), sources.returnedNs).found(), failurePhase);
      extraction = rawExtraction(finalEvents, viewerRequest);
      require(extraction.found(), failurePhase);
      require(sources.returnedSuccessfully(), failurePhase);
      require(memory.covered(tapNs, Math.max(aTaskEndNs, Math.max(terminalNs(preview), terminalNs(original)))), failurePhase);
      passed = true;
      failurePhase = 0;
    } catch (Exception | AssertionError ignored) {
      passed = false;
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
      boolean recorderQuiescent = true;
      if (recording != null) {
        try {
          recording.close();
        } catch (RuntimeException | AssertionError ignored) {
          passed = false;
          recorderQuiescent = false;
          failurePhase = 8;
        }
      }
      boolean sourceQuiescent = sources == null || waitForSourceQuiescence(sources);
      boolean cleanupSafe = activityQuiescent && sourceQuiescent && recorderQuiescent && memory.quiescent();
      if (!cleanupSafe) {
        passed = false;
        failurePhase = 8;
      }
      if (cleanupSafe) {
        try {
          deleteOwnedFiles(ownedCacheFiles);
        } catch (IOException | AssertionError ignored) {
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
      Bitmap tile,
      PhysicalSources sources)
      throws Exception {
    require(protectedScreen(test, activity), 1);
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
            () -> protectedScreen(test, activity) && sources.unopened(b.uri));
    await(
        "secure synthetic viewer preflight frames",
        () -> {
          require(protectedScreen(test, activity), 1);
          List<JSONObject> rows = recording.events(0);
          Stage preview = stage(rows, request, "preview");
          Stage original = stage(rows, request, "original");
          return (preview.committed || preview.superseded)
              && preview.width == 96 && preview.height == 64
              && original.width == 96 && original.height == 64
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

  private static boolean protectedScreen(Instrumentation test, Activity activity) {
    if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
      boolean[] ready = {false};
      test.runOnMainSync(() -> ready[0] = protectedScreen(test, activity));
      return ready[0];
    }
    if (activity.isFinishing() || activity.isDestroyed() || !activity.hasWindowFocus()
        || !screenReady(activity) || !noMediaPermission(activity)) return false;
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

  private static Context fixtureContext(Context target, ContentResolver resolver, File trial) {
    return new ContextWrapper(target) {
      @Override
      public Context getApplicationContext() {
        return this;
      }

      @Override
      public File getFilesDir() {
        return trial;
      }

      @Override
      public File getCacheDir() {
        return trial;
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

  private static void registerOwnedCacheFiles(Context target, Context fixture, PhotoRepository.Photo photo,
      PhysicalSources sources, Set<File> owned) throws IOException {
    // ViewerPhotoLoad passes the Activity to OriginalCache and the wrapped context to the repository.
    File originals = new File(target.getCacheDir(), "originals");
    String originalKey = ArchiveStore.key(photo);
    File original = new File(originals, originalKey + "." + RawFormats.originalExtension(photo.name));
    Uri localUri = Uri.fromFile(original);
    var local = new PhotoRepository.Photo(localUri, photo.name, photo.folder, photo.size, photo.modified,
        photo.taken, photo.added, photo.created);
    Set<File> expected = new LinkedHashSet<>();
    expected.add(original);
    expected.add(new File(originals, originalKey + ".part"));
    for (PhotoRepository.Photo identity : List.of(photo, local)) {
      String key = PhotoRepository.previewKey(identity);
      File previews = new File(fixture.getCacheDir(), "previews");
      for (String suffix : List.of(".jpg", ".jpg.part", ".json", ".webp", ".webp.json"))
        expected.add(new File(previews, key + suffix));
      File prepared = new File(fixture.getFilesDir(), "prepared-previews");
      expected.add(new File(prepared, key + ".webp"));
      expected.add(new File(prepared, key + ".webp.json"));
    }
    for (File file : expected)
      require(Files.notExists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
          && !owned.contains(file), 2);
    owned.addAll(expected);
    sources.put(localUri, original, false);
  }

  private static void requireOriginalTrimSafe(Context context, Set<File> owned) throws IOException {
    File directory = new File(context.getCacheDir(), "originals");
    if (Files.notExists(directory.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
    require(Files.isDirectory(directory.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS), 2);
    // OriginalCache.trim can evict any entry here. Only this trial's originals may be present.
    try (var entries = Files.list(directory.toPath())) {
      require(entries.allMatch(path -> owned.contains(path.toFile())), 2);
    }
  }

  private static void deleteOwnedFiles(Set<File> owned) throws IOException {
    for (File file : owned) {
      Files.deleteIfExists(file.toPath());
      require(Files.notExists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS), 8);
    }
  }

  private static void writePendingCleanupReceipt(File directory, Set<File> owned) throws IOException {
    File receipt = new File(directory, "pending-owned-cleanup.txt");
    Path pending = directory.toPath().resolve("pending-owned-cleanup.tmp");
    try (var writer = Files.newBufferedWriter(pending, java.nio.file.StandardOpenOption.CREATE_NEW)) {
      for (File file : owned) writer.write(file.getAbsolutePath() + "\n");
    }
    Files.move(pending, receipt.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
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
    for (String name : List.of("previews", "prepared-previews", "diagnostics"))
      Files.deleteIfExists(directory.resolve(name)); // Nonempty directories stay for inspection.
    Files.deleteIfExists(directory.resolve("pending-owned-cleanup.txt"));
    Files.delete(directory);
  }

  private static JSONObject eventFor(List<JSONObject> rows, String name, long request) {
    if (request <= 0) return null;
    return rows.stream().filter(e -> event(e, name) && e.optLong("request") == request)
        .findFirst().orElse(null);
  }

  private static boolean follows(JSONObject later, JSONObject earlier) {
    return later != null && earlier != null && earlier.optLong("seq") > 0
        && earlier.optLong("ns") > 0 && later.optLong("seq") > earlier.optLong("seq")
        && later.optLong("ns") >= earlier.optLong("ns")
        && earlier.optString("session").equals(later.optString("session"));
  }

  private static JSONObject childOnWorker(List<JSONObject> rows, String name, JSONObject parent) {
    if (parent == null) return null;
    return rows.stream().filter(e -> event(e, name)
        && e.optLong("parent") == parent.optLong("request")
        && e.optLong("thread") == parent.optLong("thread") && follows(e, parent))
        .findFirst().orElse(null);
  }

  private static AReadChain aReadChain(List<JSONObject> rows, long photoToken, long heldSpan,
      long heldThread, long enteredNs, boolean serial) {
    // The in-process provider runs on the images worker, with the sourcePreview span still active.
    JSONObject source = eventFor(rows, "repository.sourcePreview.start", heldSpan);
    if (source == null || source.optLong("thread") != heldThread
        || source.optLong("ns") > enteredNs) return null;
    long previewId = source.optLong("parent");
    JSONObject preview = eventFor(rows, "repository.preview.start", previewId);
    JSONObject acquired = eventFor(rows, "repository.lock_acquired", previewId);
    if (!follows(acquired, preview) || !follows(source, acquired)
        || preview.optLong("thread") != heldThread
        || acquired.optLong("thread") != heldThread) return null;
    if (!serial && !admissionAcquired(rows, preview, "normal", source.optLong("ns"))) return null;
    long taskId = preview.optLong("parent");
    JSONObject task = eventFor(rows, "task.start", taskId);
    if (!follows(preview, task) || !"MainActivity.images".equals(task.optString("pool"))
        || task.optLong("thread") != heldThread) return null;
    long imageId = task.optLong("parent");
    JSONObject image = eventFor(rows, "image.request", imageId);
    if (!follows(task, image) || image.optLong("photo") != photoToken
        || image.optInt("size") != 400 || !"RAW".equals(image.optString("format"))) return null;
    return new AReadChain(image.optLong("ns"), taskId, source, acquired.optLong("ns"));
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
    return rows.stream().anyMatch(e -> event(e, "viewer.frame_commit") && e.optLong("request") == request);
  }

  private static JSONObject viewerPreviewSpan(List<JSONObject> rows, long request) {
    JSONObject open = viewerOpen(rows, request);
    JSONObject started = rows.stream().filter(e -> event(e, "viewer.start") && e.optLong("request") == request
        && "preview".equals(e.optString("stage")) && follows(e, open)).findFirst().orElse(null);
    if (started == null) return null;
    JSONObject task = eventFor(rows, "task.start", started.optLong("parent"));
    if (!follows(task, open) || !follows(started, task) || task.optLong("thread") != started.optLong("thread")
        || !"MainActivity.actions".equals(task.optString("pool"))) return null;
    JSONObject preview = childOnWorker(rows, "repository.preview.start", task);
    return follows(preview, started) ? preview : null;
  }

  private static RawExtraction rawExtraction(List<JSONObject> rows, long viewerRequest) {
    JSONObject preview = viewerPreviewSpan(rows, viewerRequest);
    return sourceExtraction(rows, childOnWorker(rows, "repository.sourcePreview.start", preview), 0);
  }

  private static RawExtraction sourceExtraction(List<JSONObject> rows, JSONObject source, long earliestNs) {
    JSONObject inspect = childOnWorker(rows, "raw.inspect.start", source);
    if (inspect == null || inspect.optLong("ns") < earliestNs) return RawExtraction.MISSING;
    JSONObject inspected = eventFor(rows, "raw.inspect.end", inspect.optLong("request"));
    JSONObject extract = childOnWorker(rows, "raw.extract.start", source);
    if (!follows(inspected, inspect) || !follows(extract, inspected)) return RawExtraction.MISSING;
    JSONObject end = eventFor(rows, "raw.extract.end", extract.optLong("request"));
    JSONObject sourceEnd = eventFor(rows, "repository.sourcePreview.end", source.optLong("request"));
    if (!follows(end, extract) || !follows(sourceEnd, end)
        || eventFor(rows, "repository.fail", source.optLong("request")) != null) return RawExtraction.MISSING;
    return new RawExtraction(extract.optLong("ns"), end.optLong("ns"));
  }

  private static void requireNoDroppedRows(List<JSONObject> rows, long sinceNs) {
    require(rows.stream().filter(e -> e.optLong("ns") >= sinceNs).allMatch(e -> e.optInt("dropped") == 0), 3);
  }

  private static boolean viewerAdmissionAcquired(List<JSONObject> rows, long viewerRequest, String lane) {
    return admissionAcquired(rows, viewerPreviewSpan(rows, viewerRequest), lane, Long.MAX_VALUE);
  }

  private static boolean admissionAcquired(List<JSONObject> rows, JSONObject preview, String lane, long latestNs) {
    JSONObject start = childOnWorker(rows, "repository.admission_start", preview);
    if (start == null || !lane.equals(start.optString("lane"))) return false;
    JSONObject end = eventFor(rows, "repository.admission_end", start.optLong("request"));
    return follows(end, start) && end.optLong("parent") == preview.optLong("request")
        && lane.equals(end.optString("lane")) && "acquired".equals(end.optString("outcome"))
        && end.optLong("ns") <= latestNs;
  }

  private static Stage stage(List<JSONObject> rows, long request, String name) {
    Stage result = new Stage();
    JSONObject open = viewerOpen(rows, request);
    if (open == null) return result;
    JSONObject started = null, decoded = null, bound = null, drawn = null;
    for (JSONObject row : rows) {
      if (row.optLong("request") != request || !name.equals(row.optString("stage")) || !follows(row, open)) continue;
      if (event(row, "viewer.start")) {
        JSONObject task = eventFor(rows, "task.start", row.optLong("parent"));
        if (follows(task, open) && follows(row, task) && "MainActivity.actions".equals(task.optString("pool"))
            && row.optLong("thread") == task.optLong("thread")) started = row;
      } else if (event(row, "viewer.decoded") && follows(row, started)
          && row.optLong("parent") == started.optLong("parent") && row.optLong("thread") == started.optLong("thread")) {
        result.width = row.optInt("width", -1);
        result.height = row.optInt("height", -1);
        decoded = row;
      } else if (event(row, "viewer.bind") && follows(row, decoded)) {
        bound = row;
      } else if (event(row, "viewer.draw") && follows(row, bound) && row.optBoolean("hardware")) {
        drawn = row;
        result.hardware = true;
      } else if (event(row, "viewer.frame_commit") && follows(row, drawn)) {
        result.committed = result.terminal = true;
        result.frameNs = row.optLong("ns");
        break;
      } else if (event(row, "viewer.end") && follows(row, started)) {
        result.terminal = true;
        result.superseded = "superseded".equals(row.optString("reason")) && follows(row, bound);
        result.endNs = row.optLong("ns");
        break;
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
    if (edge <= 0) return false;
    if (edge <= limit) return stage.width == width && stage.height == height;
    if (limit == PREVIEW_EDGE) {
      // CompactPreview scales its oriented JPEG decode to the exact long edge. JPEG sampling
      // may round the other dimension by a pixel before that final scale.
      float ratio = Math.min(1f, (float) limit / edge);
      return Math.max(stage.width, stage.height) == Math.min(edge, limit)
          && Math.abs(stage.width - Math.max(1, Math.round(width * ratio))) <= 1
          && Math.abs(stage.height - Math.max(1, Math.round(height * ratio))) <= 1;
    }
    int sample = 1;
    while (((long) edge + sample - 1) / sample > limit) sample *= 2;
    // The JPEG decoder can round a sampled axis down or up at the last pixel.
    return stage.width >= Math.max(1, width / sample) && stage.width <= (width + sample - 1L) / sample
        && stage.height >= Math.max(1, height / sample) && stage.height <= (height + sample - 1L) / sample;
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
          && validDimensions(preview, input, PREVIEW_EDGE)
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
      json.put("memory_interval_ms", PSS_SAMPLE_MS);
      json.put("memory_samples", memory.samples.get());
      json.put("memory_sample_failures", memory.failures.get());
      json.put("memory_first_sample_ns", memory.firstNs);
      json.put("memory_last_sample_ns", memory.lastNs);
      json.put("memory_coverage_complete", memory.coverageComplete ? 1 : 0);
      json.put("memory_sampler_terminated", memory.terminated ? 1 : 0);
      json.put("pss_max_kb", memory.pssMax.get());
      json.put("native_pss_max_kb", memory.nativeMax.get());
      json.put("dalvik_pss_max_kb", memory.dalvikMax.get());
      json.put("summary_graphics_max_kb", memory.graphicsMax.get());
      json.put("native_metric_available", memory.nativeMax.get() >= 0 ? 1 : 0);
      json.put("dalvik_metric_available", memory.dalvikMax.get() >= 0 ? 1 : 0);
      json.put("graphics_metric_available", memory.graphicsAvailable.get() == 1 ? 1 : 0);
      long highWater = readVmHwmKb();
      json.put("vm_hwm_kb", highWater);
      json.put("vm_hwm_available", highWater >= 0 ? 1 : 0);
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
    for (String pool : List.of("images", "scans", "actions", "historyReads")) {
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
    static final RawExtraction MISSING = new RawExtraction(0, 0);

    boolean found() {
      return startNs > 0 && endNs >= startNs;
    }
  }

  private record AReadChain(long imageNs, long taskRequest, JSONObject source, long acquiredNs) {}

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
      executor.scheduleAtFixedRate(this::sample, PSS_SAMPLE_MS, PSS_SAMPLE_MS, TimeUnit.MILLISECONDS);
    }

    private synchronized void sample() {
      try {
        long sampledNs = SystemClock.elapsedRealtimeNanos();
        Debug.MemoryInfo info = new Debug.MemoryInfo();
        Debug.getMemoryInfo(info);
        if (info.getTotalPss() <= 0) throw new IllegalStateException("missing total PSS");
        max(pssMax, info.getTotalPss());
        max(nativeMax, info.nativePss);
        max(dalvikMax, info.dalvikPss);
        Map<String, String> stats = info.getMemoryStats();
        String graphics = stats == null ? null : stats.get("summary.graphics");
        if (graphics != null) {
          try {
            long value = Long.parseLong(graphics);
            if (value >= 0) {
              max(graphicsMax, value);
              graphicsAvailable.set(1);
            }
          } catch (NumberFormatException ignored) {
            // No numeric graphics summary for this sample.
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
      started = false;
    }

    boolean quiescent() {
      return executor == null || terminated;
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
        String number = line.substring("VmHWM:".length()).trim().split("\\s+")[0];
        return Long.parseLong(number);
      }
    } catch (IOException | RuntimeException ignored) {
      return -1;
    }
    return -1;
  }

  private static final class PhysicalSources extends ContentProvider {
    private final Map<Uri, File> files = new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<Uri> opened = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile Uri heldUri;
    volatile long heldThread, heldSpan;
    volatile CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    volatile CountDownLatch finished = new CountDownLatch(1);
    private volatile String outcome = "not_entered";
    private final AtomicInteger heldOpens = new AtomicInteger();
    volatile long enteredNs, releaseNs, returnedNs;

    void put(Uri uri, File file, boolean hold) {
      files.put(uri, file);
      if (hold) heldUri = uri;
    }

    boolean unopened(Uri uri) {
      return !opened.contains(uri);
    }

    void clear() {
      files.clear();
      opened.clear();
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
      opened.add(uri);
      if (uri.equals(heldUri)) {
        if (heldOpens.getAndIncrement() > 0)
          return android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY);
        heldThread = Thread.currentThread().getId();
        heldSpan = DiagnosticLog.parent();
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
