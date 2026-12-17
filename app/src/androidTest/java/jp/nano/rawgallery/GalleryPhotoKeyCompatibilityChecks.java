package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Security;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/** Checks existing key compatibility with generated metadata and disposable Android state. */
final class GalleryPhotoKeyCompatibilityChecks {
  // Independent SHA-256 vectors over the exact historical UTF-8 inputs.
  private static final String LEGACY =
      "dcda72ef6729f1a66133af4f1834edb8affb0c9629bac9b837de7cb4fc2ddaa6";
  private static final String NAME = "É.JPG";
  private static final String FOLDER = "Pictures/OM-1/";
  private static final long MODIFIED = 1_700_000_000L;
  private static final Uri URI = Uri.parse("file:///gallery-key-compatibility/fixture.jpg");

  static String run(Instrumentation test, Bundle results) throws Throwable {
    GalleryPhotoKeyChecks.requireEmulator();
    PhotoRepository.Photo ordinary =
        new PhotoRepository.Photo(URI, NAME, FOLDER, 2048, MODIFIED, 0);
    require(LEGACY.equals(ArchiveStore.key(ordinary)), "legacy UTF-8 key");
    require(LEGACY.equals(ArchiveStore.key(ordinary)), "same Photo retains the legacy key");
    require(
        LEGACY.equals(
            ArchiveStore.key(
                new PhotoRepository.Photo(null, NAME, FOLDER, 2048, MODIFIED, 1, 2, 3))),
        "URI and other dates do not enter the legacy key");
    require(
        "a59ce90090e57360e56d59642bd61c3940bae600d095fcd4ba2ae70a00f45d09"
            .equals(
                ArchiveStore.key(new PhotoRepository.Photo(URI, NAME, FOLDER, 2049, MODIFIED, 0))),
        "size change uses the new snapshot");
    require(
        "b9216dcf48038f984bf2f4f39d8546dcfccf0ac9cda14abc8cb9bfaea02e0c42"
            .equals(
                ArchiveStore.key(
                    new PhotoRepository.Photo(URI, NAME, FOLDER, 2048, MODIFIED + 1, 0))),
        "modified change uses the new snapshot");
    require(
        "1d65d9f607ab8cb3f26c3b2d1cb3e9bb0bb42932160b782a71d56f61f4f20b88"
            .equals(
                ArchiveStore.key(
                    new PhotoRepository.Photo(URI, NAME, "BEEF/OM-1/", 2048, MODIFIED, 0))),
        "secondary-volume prefix is verbatim");
    require(
        "a0dd6a8e3714d50e5088fc49c4e87f8725821daf24aa40f9a14bb9feb6d6f050"
            .equals(ArchiveStore.key(new PhotoRepository.Photo(null, null, null, 0, 0, 0))),
        "null metadata keeps historical string concatenation");

    PhotoMoveStore.Identity persisted = new PhotoMoveStore.Identity("stored-key", "fixture-tag");
    PhotoRepository.Photo rebound = ordinary.withIdentity(persisted);
    require(
        "stored-key".equals(ArchiveStore.key(rebound)), "stored identity overrides a warmed key");
    require(
        "stored-key"
            .equals(
                ArchiveStore.key(
                    new PhotoRepository.Photo(
                        Uri.parse("file:///gallery-key-compatibility/moved.jpg"),
                        "moved.jpg",
                        "Other/",
                        5,
                        6,
                        7,
                        8,
                        9,
                        persisted))),
        "moved metadata cannot overwrite the stored key");
    require(
        ArchiveStore.key(ordinary.withIdentity(new PhotoMoveStore.Identity(null, "fixture-tag")))
            == null,
        "null stored key has no legacy fallback");
    require(
        ""
            .equals(
                ArchiveStore.key(
                    ordinary.withIdentity(new PhotoMoveStore.Identity("", "fixture-tag")))),
        "empty stored key has no legacy fallback");
    require(
        LEGACY.equals(ArchiveStore.key(rebound.withIdentity(null))),
        "removing the attached identity makes a fresh ordinary snapshot");
    require(LEGACY.equals(ArchiveStore.key(ordinary)), "rebinding preserves the original snapshot");
    try {
      ArchiveStore.key(null);
      throw new AssertionError("null Photo must fail");
    } catch (NullPointerException expected) {
      // Keep the existing failure for a null Photo, distinct from null metadata or a stored key.
    }
    checkConcurrentReads(ordinary.withIdentity(null));
    checkRecordingCorrelation(test.getTargetContext(), ordinary, rebound, results);

    checkMeasurementIsolation(test, ordinary);
    return "PASS gallery-photo-key-compat historical keys, concurrent reads, stored identity,"
        + " recording ON preparation correlation and zero diagnostic hashes in recording OFF"
        + " gallery binds, recorder and preference restoration, old-session rejection and"
        + " between-batch count isolation\n";
  }

  enum ColdControl {
    CONTROL_REPRODUCED(0),
    CONTROL_NOT_REPRODUCED(-1),
    CONTROL_INCONCLUSIVE(0);

    final int resultCode;

    ColdControl(int resultCode) {
      this.resultCode = resultCode;
    }
  }

  static ColdControl runColdControl(Context target, Bundle results, boolean stopControls)
      throws Throwable {
    results.putString("gallery_key_stop_controls", stopControls ? "failed" : "not_requested");
    results.putString("gallery_key_cold_recorder_changed", "not_checked");
    results.putString("gallery_key_cold_stop_a", "not_attempted");
    results.putString("gallery_key_cold_cleanup_b", "not_attempted");
    results.putString("gallery_key_cold_gate", "failed");
    if (!"jp.nano.rawgallery.keycompat338".equals(target.getPackageName()))
      return coldGateRejected(results, "wrong_clone");
    if ((target.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0)
      return coldGateRejected(results, "not_debuggable");
    if (!("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE)))
      return coldGateRejected(results, "not_emulator");
    RecorderFields fields = new RecorderFields();
    synchronized (fields.lock) {
      if (fields.initialized.getBoolean(null))
        return coldGateRejected(results, "already_initialized");
      if (DiagnosticLog.currentRecorder() != null)
        return coldGateRejected(results, "active_recorder");
      results.putString("gallery_key_cold_gate", "accepted");
      Context isolated = privateRecordingContext(target, "gallery-key-cold-");
      if (!DiagnosticLog.startRecording(isolated)) return ColdControl.CONTROL_INCONCLUSIVE;
      DiagnosticLog.Recorder first = DiagnosticLog.currentRecorder();
      if (first == null) return ColdControl.CONTROL_INCONCLUSIVE;

      Throwable failure = null;
      try {
        DiagnosticLog.init(isolated);
      } catch (Throwable error) {
        failure = error;
      }
      // Holding CONFIG across start and init attributes any replacement to this control.
      DiagnosticLog.Recorder afterInit = DiagnosticLog.currentRecorder();
      boolean replaced = afterInit != null && first != afterInit;
      if (afterInit != null) {
        results.putString("gallery_key_cold_recorder_changed", Boolean.toString(replaced));
      }
      boolean stopped = false;
      try {
        results.putString("gallery_key_cold_stop_a", "threw");
        stopped = DiagnosticLog.stopRecording(isolated, first);
        results.putString("gallery_key_cold_stop_a", Boolean.toString(stopped));
      } catch (Throwable error) {
        failure = preserveFirst(failure, error);
      }
      ColdControl outcome = ColdControl.CONTROL_INCONCLUSIVE;
      if (failure == null) {
        if (replaced && !stopped) outcome = ColdControl.CONTROL_REPRODUCED;
        else if (first == afterInit && stopped) outcome = ColdControl.CONTROL_NOT_REPRODUCED;
      }
      results.putString("gallery_key_cold_control", outcome.name());
      if (replaced) {
        try {
          if (DiagnosticLog.currentRecorder() == afterInit) {
            results.putString("gallery_key_cold_cleanup_b", "threw");
            results.putString(
                "gallery_key_cold_cleanup_b",
                Boolean.toString(DiagnosticLog.stopRecording(isolated, afterInit)));
          } else {
            results.putString("gallery_key_cold_cleanup_b", "not_current");
          }
        } catch (Throwable error) {
          failure = preserveFirst(failure, error);
        }
      }
      // A superseded writer can still be alive. The host must stop this disposable process.
      if (failure != null) throw failure;
      if (stopControls
          && outcome == ColdControl.CONTROL_NOT_REPRODUCED
          && DiagnosticLog.currentRecorder() == null) {
        DiagnosticExportChecks.checkFailedRecording(isolated);
        results.putString("gallery_key_stop_controls", "passed");
      }
      return outcome;
    }
  }

  private static ColdControl coldGateRejected(Bundle results, String reason) {
    results.putString("gallery_key_cold_gate", reason);
    return ColdControl.CONTROL_INCONCLUSIVE;
  }

  private static Context privateRecordingContext(Context context, String prefix) throws Exception {
    File directory = Files.createTempDirectory(context.getFilesDir().toPath(), prefix).toFile();
    return new ContextWrapper(context) {
      @Override
      public Context getApplicationContext() {
        return this;
      }

      @Override
      public File getFilesDir() {
        return directory;
      }

      @Override
      public File getCacheDir() {
        return directory;
      }

      @Override
      public SharedPreferences getSharedPreferences(String name, int mode) {
        return super.getSharedPreferences(directory.getName() + "-" + name, MODE_PRIVATE);
      }
    };
  }

  private static void checkMeasurementIsolation(Instrumentation test, PhotoRepository.Photo noise)
      throws Exception {
    Context context = test.getTargetContext();
    SharedPreferences settings = context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE);
    try (var saved = new GalleryPhotoKeyChecks.RecordingState(context)) {
      GalleryPhotoKeyChecks.setRecording(context, true);
      require(settings.edit().remove("record").commit(), "use implicit diagnostic preference");
      Bundle off = new Bundle();
      off.putString("record", "false");
      String measured = GalleryPhotoKeyChecks.run(test, off, () -> DiagnosticLog.photo(noise.uri));
      require(
          measured.contains("\nfirst archive=1024 diagnostic=0 ranking=1024 ")
              && measured.contains("\nrepeat archive=0 diagnostic=0 ranking=1024 "),
          "recording OFF gallery digest counts exclude a deliberate outside-batch hash");
      checkRestored(settings, true, false, false);

      require(settings.edit().putBoolean("record", true).commit(), "use explicit ON preference");
      expectMeasurementFailure(test, off);
      checkRestored(settings, true, true, true);

      GalleryPhotoKeyChecks.setRecording(context, false);
      Bundle on = new Bundle();
      on.putString("record", "true");
      GalleryPhotoKeyChecks.run(test, on);
      checkRestored(settings, false, true, false);
      expectMeasurementFailure(test, on);
      checkRestored(settings, false, true, false);
    }
  }

  private static void expectMeasurementFailure(Instrumentation test, Bundle arguments)
      throws Exception {
    AssertionError injected = new AssertionError("controlled failure before counted batch");
    try {
      GalleryPhotoKeyChecks.run(
          test,
          arguments,
          () -> {
            throw injected;
          });
      throw new AssertionError("expected the controlled fixture failure");
    } catch (AssertionError failure) {
      require(failure.getCause() == injected, "the controlled failure reached the caller");
      require(failure.getSuppressed().length == 0, "fixture cleanup did not fail");
    }
    require(
        Security.getProvider("LoupeGalleryPhotoKeyCounter") == null,
        "the digest counter was removed after failure");
  }

  private static void checkRestored(
      SharedPreferences settings, boolean active, boolean hasSetting, boolean value) {
    require((DiagnosticLog.currentRecorder() != null) == active, "restored actual recorder state");
    require(settings.contains("record") == hasSetting, "restored preference presence");
    if (hasSetting)
      require(settings.getBoolean("record", !value) == value, "restored preference value");
  }

  private static void checkConcurrentReads(PhotoRepository.Photo photo) throws Exception {
    ExecutorService executor = Executors.newFixedThreadPool(2);
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch read = new CountDownLatch(1);
    Callable<String> key =
        () -> {
          ready.countDown();
          require(read.await(5, TimeUnit.SECONDS), "concurrent archive key release");
          return ArchiveStore.key(photo);
        };
    try {
      var first = executor.submit(key);
      var second = executor.submit(key);
      require(ready.await(5, TimeUnit.SECONDS), "concurrent archive key readers");
      read.countDown();
      require(
          LEGACY.equals(first.get(5, TimeUnit.SECONDS))
              && LEGACY.equals(second.get(5, TimeUnit.SECONDS)),
          "concurrent cold and cached reads return the legacy key");
    } finally {
      read.countDown();
      executor.shutdownNow();
    }
  }

  private static void checkRecordingCorrelation(
      Context context,
      PhotoRepository.Photo ordinary,
      PhotoRepository.Photo rebound,
      Bundle results)
      throws Throwable {
    results.putBoolean("gallery_key_body_completed", false);
    results.putBoolean("gallery_key_caller_preserved", false);
    results.putString("gallery_key_stop_result", "not_attempted");
    results.putString("gallery_key_prefs_restore_result", "not_attempted");
    RecorderFields fields = new RecorderFields();
    Context recordingContext = context;
    SharedPreferences settings = null;
    boolean hadSetting = false;
    boolean previousSetting = false;
    DiagnosticLog.Recorder originalCaller = null;
    DiagnosticLog.Recorder observedRecorder = null;
    DiagnosticLog.Recorder ownedRecorder = null;
    long parent = DiagnosticLog.id();
    long previousParent = DiagnosticLog.use(parent);
    Throwable failure = null;
    try {
      synchronized (fields.lock) {
        originalCaller = DiagnosticLog.currentRecorder();
        observedRecorder = originalCaller;
        if (originalCaller == null) {
          recordingContext = privateRecordingContext(context, "gallery-key-correlation-");
          SharedPreferences prefs =
              recordingContext.getSharedPreferences("diagnostics", Context.MODE_PRIVATE);
          hadSetting = prefs.contains("record");
          previousSetting = prefs.getBoolean("record", false);
          settings = prefs;
          require(
              DiagnosticLog.startRecording(recordingContext), "start diagnostic fixture recorder");
          ownedRecorder = DiagnosticLog.currentRecorder();
          observedRecorder = ownedRecorder;
          require(ownedRecorder != null, "diagnostic fixture recorder is active");
        }
        fields.record(results, "acquired", observedRecorder);
      }
      long photoId = DiagnosticLog.photo(ordinary.uri);
      Field sessionField = DiagnosticLog.class.getDeclaredField("SESSION");
      sessionField.setAccessible(true);
      String session = (String) sessionField.get(null);
      require(
          !matchesRun(
              new JSONObject()
                  .put("session", "00000000-0000-0000-0000-000000000000")
                  .put("parent", parent)
                  .put("event", "preparation.item_start")
                  .put("photo", photoId ^ 1),
              session,
              parent),
          "retained older-session event with a colliding parent is excluded");
      require(
          photoId == DiagnosticLog.photo(rebound.uri), "same URI in the same diagnostic session");
      PhotoRepository repository = new PhotoRepository(context);
      fields.record(results, "after_repository", observedRecorder);
      for (PhotoRepository.Photo photo : List.of(ordinary, rebound)) {
        AtomicBoolean entered = new AtomicBoolean();
        require(
            !repository.prepare(photo, () -> entered.getAndSet(true)), "prepared photo canceled");
      }
      awaitPreparationEvents(recordingContext, session, parent, photoId);
      results.putBoolean("gallery_key_body_completed", true);
    } catch (Throwable error) {
      failure = error;
    }

    try {
      DiagnosticLog.use(previousParent);
      fields.record(results, "before_stop", observedRecorder);
    } catch (Throwable error) {
      failure = preserveFirst(failure, error);
    }
    if (ownedRecorder != null) {
      try {
        results.putString("gallery_key_stop_result", "threw");
        boolean stopped = DiagnosticLog.stopRecording(recordingContext, ownedRecorder);
        results.putString("gallery_key_stop_result", Boolean.toString(stopped));
        require(stopped, "stop diagnostic fixture recorder");
      } catch (Throwable error) {
        failure = preserveFirst(failure, error);
      }
    }
    try {
      fields.record(results, "after_stop", observedRecorder);
    } catch (Throwable error) {
      failure = preserveFirst(failure, error);
    }
    if (settings != null) {
      try {
        results.putString("gallery_key_prefs_restore_result", "threw");
        SharedPreferences.Editor restore = settings.edit();
        if (hadSetting) restore.putBoolean("record", previousSetting);
        else restore.remove("record");
        boolean restored = restore.commit();
        results.putString("gallery_key_prefs_restore_result", Boolean.toString(restored));
        require(restored, "restore recording preference");
      } catch (Throwable error) {
        failure = preserveFirst(failure, error);
      }
    }
    try {
      synchronized (fields.lock) {
        require(
            DiagnosticLog.currentRecorder() == originalCaller,
            "preserve correlation caller recorder state");
        results.putBoolean("gallery_key_caller_preserved", true);
      }
    } catch (Throwable error) {
      failure = preserveFirst(failure, error);
    }
    if (failure != null) throw failure;
  }

  private static Throwable preserveFirst(Throwable first, Throwable subsequent) {
    if (first == null) return subsequent;
    if (first != subsequent) first.addSuppressed(subsequent);
    return first;
  }

  private static final class RecorderFields {
    final Object lock;
    final Field initialized;
    private final Field latestToken;
    private final Field recorderToken;

    RecorderFields() throws ReflectiveOperationException {
      lock = accessibleField(DiagnosticLog.class, "CONFIG").get(null);
      initialized = accessibleField(DiagnosticLog.class, "initialized");
      latestToken = accessibleField(DiagnosticLog.class, "latestRecorderToken");
      recorderToken = accessibleField(DiagnosticLog.Recorder.class, "token");
    }

    void record(Bundle results, String phase, DiagnosticLog.Recorder observed)
        throws IllegalAccessException {
      boolean wasInitialized;
      DiagnosticLog.Recorder current;
      boolean tokenMatches;
      synchronized (lock) {
        wasInitialized = initialized.getBoolean(null);
        current = DiagnosticLog.currentRecorder();
        tokenMatches = observed != null && latestToken.get(null) == recorderToken.get(observed);
      }
      String identity = current == null ? "none" : (current == observed ? "same" : "other");
      results.putString(
          "gallery_key_recorder_" + phase,
          "initialized="
              + wasInitialized
              + " recorder="
              + identity
              + " token_match="
              + tokenMatches);
    }

    private static Field accessibleField(Class<?> declaringClass, String name)
        throws NoSuchFieldException {
      Field field = declaringClass.getDeclaredField(name);
      field.setAccessible(true);
      return field;
    }
  }

  private static boolean matchesRun(JSONObject event, String session, long parent) {
    return session.equals(event.optString("session")) && event.optLong("parent", -1) == parent;
  }

  private static void awaitPreparationEvents(
      Context context, String session, long parent, long photoId) throws Exception {
    Path directory = context.getFilesDir().toPath().resolve("diagnostics");
    long deadline = SystemClock.uptimeMillis() + 3000;
    do {
      int started = 0;
      int canceled = 0;
      synchronized (DiagnosticLog.FILES) {
        for (String name : List.of("previous.jsonl", "events.jsonl")) {
          Path file = directory.resolve(name);
          if (!Files.isRegularFile(file)) continue;
          try (BufferedReader reader = Files.newBufferedReader(file)) {
            String line;
            while ((line = reader.readLine()) != null) {
              if (!line.contains("\"parent\":" + parent + ",")) continue;
              JSONObject event = new JSONObject(line);
              if (!matchesRun(event, session, parent)) continue;
              boolean start = "preparation.item_start".equals(event.optString("event"));
              boolean cancel = "preparation.item_cancel".equals(event.optString("event"));
              if (!start && !cancel) continue;
              require(event.optLong("photo", -1) == photoId, "preparation event pseudonym");
              if (start) started++;
              else canceled++;
            }
          }
        }
      }
      if (started == 2 && canceled == 2) return;
      SystemClock.sleep(25);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("diagnostic preparation events not recorded");
  }

  private static void require(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }
}
