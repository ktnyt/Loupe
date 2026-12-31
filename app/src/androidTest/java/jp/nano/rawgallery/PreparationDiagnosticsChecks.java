package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.graphics.Bitmap;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.json.JSONObject;

/** Runs the actual job on a dedicated emulator, using a synthetic indexed preview. */
final class PreparationDiagnosticsChecks {
  /** Opt in only on the CI runner's fresh, non-secure AVD, before the gallery tests. */
  static String checkScreenOff(Instrumentation test, boolean disposable) throws Exception {
    Context context = test.getTargetContext();
    require(
        disposable
            && "ranchu".equals(Build.HARDWARE)
            && Build.VERSION.SDK_INT >= 31
            && (context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0,
        "requires a disposable debug emulator");
    test.waitForIdleSync();
    var power = context.getSystemService(PowerManager.class);
    var keyguard = context.getSystemService(KeyguardManager.class);
    var battery = context.getSystemService(BatteryManager.class);
    var scheduler = context.getSystemService(JobScheduler.class);
    var progress = context.getSharedPreferences("preview-preparation", 0);
    require(
        power.isInteractive() && !keyguard.isKeyguardLocked() && !keyguard.isDeviceSecure(),
        "requires an awake, unlocked AVD with no credential");
    require(battery.isCharging(), "requires a charging AVD");
    require(
        scheduler.getPendingJob(7013) == null && progress.getAll().isEmpty(), "fresh job state");
    var photos = new ArrayList<PhotoRepository.Photo>();
    var repository = new PhotoRepository(context, true);
    try (var model = ReviewModelFixture.install(test);
        var index = new GalleryIndex(context);
        var review = new ReviewPreparation(context)) {
      require(index.load(null, "すべて").photos.isEmpty(), "requires an empty CI index");
      // The disposable emulator may omit a non-secure swipe screen entirely.
      // Create a credential only for this fixture; never print shell output containing it.
      String fixturePin =
          Integer.toString(new java.security.SecureRandom().nextInt(90000000) + 10000000);
      try {
        for (int i = 0; i < 2; i++) {
          File source = File.createTempFile("screen-off-", ".jpg", context.getCacheDir());
          var photo =
              new PhotoRepository.Photo(
                  android.net.Uri.fromFile(source), source.getName(), "", 0, 0, 0);
          photos.add(photo);
          Bitmap image = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888);
          try (var out = new FileOutputStream(source)) {
            image.eraseColor(i == 0 ? android.graphics.Color.BLUE : android.graphics.Color.RED);
            require(image.compress(Bitmap.CompressFormat.JPEG, 90, out), "synthetic JPEG");
          } finally {
            image.recycle();
          }
          ContentValues values = new ContentValues();
          values.put("uri", photo.uri.toString());
          values.put("name", photo.name);
          values.put("folder", photo.folder);
          values.put("bundle", 1);
          index.getWritableDatabase().insertOrThrow("photos", null, values);
        }
        // The CI harness normally keeps the display awake on AC. Let launcher settle
        // before sleeping and tolerate a delayed wake only during fixture setup.
        shell(test, "locksettings set-pin " + fixturePin);
        waitFor("AVD test PIN", keyguard::isDeviceSecure);
        shell(test, "svc power stayon false");
        shell(test, "am start -W -a android.intent.action.MAIN -c android.intent.category.HOME");
        long deadline = SystemClock.elapsedRealtime() + 30_000;
        long nextPress = 0;
        while (power.isInteractive()
            || !keyguard.isKeyguardLocked()
            || !keyguard.isDeviceLocked()) {
          long now = SystemClock.elapsedRealtime();
          if (now >= deadline) {
            if (power.isInteractive()) throw new AssertionError("AVD remained awake");
            throw new AssertionError("AVD remained unlocked");
          }
          if (now >= nextPress) {
            require(
                test.getUiAutomation()
                    .performGlobalAction(
                        android.accessibilityservice.AccessibilityService
                            .GLOBAL_ACTION_LOCK_SCREEN),
                "AVD lock request rejected");
            nextPress = now + 2000;
          }
          SystemClock.sleep(150);
        }
        require(!PreviewPreparationJob.browsing(), "foreground viewer active");
        PreviewPreparationJob.schedule(context);
        var pending = scheduler.getPendingJob(7013);
        require(
            pending != null && pending.isPersisted() && pending.isRequireCharging(), "job 7013");
        // Respect real constraints. The scheduler may already have run the job after minimum
        // latency.
        SystemClock.sleep(pending.getMinLatencyMillis() + 100);
        if (scheduler.getPendingJob(7013) != null)
          shell(test, "cmd jobscheduler run -s -u current " + context.getPackageName() + " 7013");
        waitFor(
            "charging preparation 7013",
            () ->
                scheduler.getPendingJob(7013) == null
                    || power.isInteractive()
                    || !keyguard.isKeyguardLocked()
                    || !keyguard.isDeviceLocked());
        require(!power.isInteractive() && battery.isCharging(), "screen or charging changed");
        boolean locked = keyguard.isKeyguardLocked() && keyguard.isDeviceLocked();
        require(locked, "keyguard no longer locked");
        var state = PreviewPreparationJob.snapshot(context);
        require(
            state.kind == JobState.Kind.COMPLETE
                && state.countsKnown
                && state.ready == 2
                && state.total == 2
                && progress.getInt("placeholderReady", -1) == 2
                && progress.getInt("analysisReady", -1) == 2
                && progress.getInt("analysisTotal", -1) == 2,
            "incomplete screen-off preparation: " + progress.getAll());
        for (var photo : photos) {
          require(repository.reviewPreview(photo) != null, "missing prepared preview");
          require(PreviewPlaceholders.get(context).has(photo), "missing placeholder");
          require(review.ready(photo, true), "missing burst analysis");
          require(review.prepare(photo, true) && review.decoded() == 0, "cache miss on reuse");
        }
        // A fresh pass must count the same revisions without opening the originals again.
        long measured = state.updatedAt;
        PreviewPreparationJob.schedule(context);
        SystemClock.sleep(pending.getMinLatencyMillis() + 100);
        if (scheduler.getPendingJob(7013) != null)
          shell(test, "cmd jobscheduler run -s -u current " + context.getPackageName() + " 7013");
        waitFor(
            "recheck both indexed photos",
            () ->
                scheduler.getPendingJob(7013) == null
                    && PreviewPreparationJob.snapshot(context).updatedAt > measured);
        require(
            PreviewPreparationJob.snapshot(context).kind == JobState.Kind.COMPLETE
                && progress.getInt("previousReadyReused", -1) == 2
                && progress.getInt("added", -1) == 0
                && progress.getInt("analysisAdded", -1) == 0
                && progress.getInt("placeholderAdded", -1) == 0
                && progress.getInt("previousReadyMissing", -1) == 0
                && progress.getInt("previousReadyOutsideIndex", -1) == 0
                && keyguard.isDeviceLocked()
                && !power.isInteractive(),
            "recheck regression " + progress.getAll());
        var lookup = new PreparationInventory(context, 2);
        lookup.observe(0, PhotoRepository.previewKey(photos.get(0)), true, true);
        require(
            lookup.reused == 1 && lookup.unreadable == 0,
            "analysis error must not hide a reusable preview");
        var delta = new PreparationInventory(context, 2);
        delta.observe(0, PhotoRepository.previewKey(photos.get(0)), false, false);
        delta.observe(1, "replacement", true, false);
        require(
            delta.missing == 1 && delta.left() == 1 && delta.added == 1,
            "distinguish missing preview from replacement");
        try (var cache = new ReviewCache(context)) {
          String first = repository.reviewRevision(photos.get(0));
          String second = repository.reviewRevision(photos.get(1));
          require(cache.put("expired", new ReviewCache.Result(null, null)), "test cache");
          cache.trim(java.util.Set.of(first, second), () -> false);
          require(
              cache.get("expired") == null && cache.get(first) != null && cache.get(second) != null,
              "trim must keep both active measurements");
        }
        for (int i = 0; i <= 12; i++) {
          File missing =
              new File(context.getCacheDir(), "absent-" + java.util.UUID.randomUUID() + ".jpg");
          if (i == 12) Files.copy(new File(photos.get(0).uri.getPath()).toPath(), missing.toPath());
          var photo =
              new PhotoRepository.Photo(
                  android.net.Uri.fromFile(missing), missing.getName(), "", 0, 0, 0);
          photos.add(photo);
          ContentValues values = new ContentValues();
          values.put("uri", photo.uri.toString());
          values.put("name", photo.name);
          values.put("folder", photo.folder);
          values.put("bundle", 1);
          index.getWritableDatabase().insertOrThrow("photos", null, values);
        }
        PreviewPreparationJob.schedule(context);
        SystemClock.sleep(pending.getMinLatencyMillis() + 100);
        if (scheduler.getPendingJob(7013) != null
            && !progress.getBoolean("sourceUnavailable", false))
          shell(test, "cmd jobscheduler run -s -u current " + context.getPackageName() + " 7013");
        waitFor(
            "pause on missing originals", () -> progress.getBoolean("sourceUnavailable", false));
        require(
            progress.getInt("failed", -1) >= 8
                && progress.getInt("sourceDeferred", 0) > 0
                && progress.getInt("failed", 0) + progress.getInt("sourceDeferred", 0) == 12
                && progress.getInt("ready", 0) == 3
                && progress.getInt("analysisReady", 0) == 3
                && progress.getInt("placeholderReady", 0) == 3
                && repository.reviewPreview(photos.get(14)) != null
                && PreviewPreparationJob.job(context).getMinLatencyMillis() > 1_700_000L,
            "missing source regression " + progress.getAll());
        return "PASS screen-off charging JobScheduler 7013 previews=2 placeholders=2 analysis=2 deviceLocked=true keyguardLocked="
            + locked;
      } finally {
        scheduler.cancel(7013);
        try {
          if (keyguard.isDeviceSecure()) {
            shell(test, "locksettings clear --old " + fixturePin);
            waitFor("test PIN removed", () -> !keyguard.isDeviceSecure());
          }
          shell(test, "svc power stayon true");
          shell(test, "input keyevent KEYCODE_WAKEUP");
          waitFor("AVD interactive", power::isInteractive);
          shell(test, "wm dismiss-keyguard");
        } finally {
          for (var photo : photos) {
            index
                .getWritableDatabase()
                .delete("photos", "uri=?", new String[] {photo.uri.toString()});
            review.forget(photo);
            repository.removePreparedPreview(photo);
            PreviewPlaceholders.get(context)
                .getWritableDatabase()
                .delete("hashes", "photo=?", new String[] {PreviewPlaceholders.key(photo)});
            Files.deleteIfExists(new File(photo.uri.getPath()).toPath());
          }
          progress.edit().clear().apply();
        }
        waitFor("AVD wake", () -> power.isInteractive() && !keyguard.isKeyguardLocked());
      }
    }
  }

  private static void waitFor(String label, java.util.function.BooleanSupplier condition) {
    long deadline = SystemClock.elapsedRealtime() + 30_000;
    do {
      if (condition.getAsBoolean()) return;
      SystemClock.sleep(100);
    } while (SystemClock.elapsedRealtime() < deadline);
    throw new AssertionError("timeout waiting for " + label);
  }

  static String run(Instrumentation test, String expectedRecorder) throws Exception {
    require("ranchu".equals(Build.HARDWARE) && Build.VERSION.SDK_INT >= 31, "API 31+ emulator");
    DiagnosticExportChecks.checkPreparationTelemetry();
    Context context = test.getTargetContext();
    checkSavedState(context);
    // The instrumentation thread can reach this check before Application.onCreate finishes.
    test.waitForIdleSync();
    try (var recording = new FixtureRecording(test, context)) {
      recording.start(expectedRecorder);
      runJob(test, context, recording.exportContext);
      recording.newPrep = "updated";
      require(
          DiagnosticLog.currentRecorder() == recording.recorder(),
          "preparation recorder detached during the job");
    }
    return "PASS preparation diagnostics: exported phases, OS timeout during inventory, retained worker exit and recorder state";
  }

  private static void runJob(Instrumentation test, Context context, Context logging)
      throws Exception {
    JobScheduler scheduler = context.getSystemService(JobScheduler.class);
    String target = " -u current " + context.getPackageName() + " 7013";
    var field = PhotoRepository.class.getDeclaredField("PUBLISH_LOCK");
    field.setAccessible(true);
    File cache = new File(context.getFilesDir(), "prepared-previews");
    require(cache.isDirectory() || cache.mkdir(), "derived cache directory");
    // The preparation worker checks an indexed, cached preview under the publication lock.
    // Keep this fixture independent of whether the index is complete enough to prune orphans.
    File source = File.createTempFile("preparation-", ".jpg", context.getCacheDir());
    var photo =
        new PhotoRepository.Photo(android.net.Uri.fromFile(source), source.getName(), "", 0, 0, 0);
    File laterSource = File.createTempFile("preparation-later-", ".jpg", context.getCacheDir());
    var later =
        new PhotoRepository.Photo(
            android.net.Uri.fromFile(laterSource), laterSource.getName(), "", 0, 0, 0);
    var repository = new PhotoRepository(context, true);
    String key = PhotoRepository.previewKey(photo);
    File image = new File(cache, key + ".webp");
    File metadata = new File(cache, key + ".webp.json");
    scheduler.cancel(7013);
    try (GalleryIndex index = new GalleryIndex(context)) {
      var bitmap =
          android.graphics.Bitmap.createBitmap(640, 480, android.graphics.Bitmap.Config.ARGB_8888);
      try (var out = new FileOutputStream(source)) {
        bitmap.eraseColor(android.graphics.Color.BLUE);
        require(
            bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out), "JPEG fixture");
      } finally {
        bitmap.recycle();
      }

      require(
          repository.prepare(photo, () -> false) && image.isFile() && metadata.isFile(),
          "fresh derived fixture");
      Files.copy(
          source.toPath(), laterSource.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      ContentValues values = new ContentValues();
      values.put("uri", photo.uri.toString());
      values.put("name", photo.name);
      values.put("folder", photo.folder);
      index.getWritableDatabase().insertOrThrow("photos", null, values);
      long marker = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
      DiagnosticLog.event("input.back", marker);
      JSONObject boundary = await(logging, null, "input.back", marker, null);
      Window current = new Window(marker, boundary.getLong("seq"), boundary.getLong("ns"));
      long request;
      JSONObject stop;
      synchronized (field.get(null)) {
        require(
            context.getSystemService(android.os.BatteryManager.class).isCharging(),
            "preparation diagnostics needs a charging emulator");
        PreviewPreparationJob.schedule(context);
        require(
            scheduler.getPendingJob(7013).isRequireCharging(), "scheduled job requires charging");
        String start = shell(test, "cmd jobscheduler run -f" + target);
        require(start.contains("Running job"), "start 7013: " + start);
        JSONObject inventory = await(logging, current, "preparation.phase", 0, "INVENTORY");
        request = inventory.getLong("request");
        long deadline = SystemClock.elapsedRealtime() + 5_000;
        while (!inventoryWaiting() && SystemClock.elapsedRealtime() < deadline)
          SystemClock.sleep(20);
        require(inventoryWaiting(), "worker is waiting at the prepared preview lock");
        String timeout = shell(test, "cmd jobscheduler timeout" + target);
        require(!timeout.contains("Error") && !timeout.contains("Exception"), timeout);
        stop = await(logging, current, "preparation.stop", request, "INVENTORY");
        require(stop.getInt("stop_reason") == JobParameters.STOP_REASON_TIMEOUT, "OS timeout");
        require(
            find(logging, current, row("preparation.exit", request, null)) == null,
            "stop arrives while worker is still blocked");
      }
      JSONObject exit = await(logging, current, "preparation.exit", request, null);
      require(exit.getLong("ns") >= stop.getLong("ns"), "worker exits after OS timeout");
      require(image.isFile() && metadata.isFile(), "cancellation preserves the derived fixture");
      JSONObject enqueued =
          find(
              logging,
              current,
              candidate ->
                  row("task.enqueue", 0, null).test(candidate)
                      && candidate.optLong("parent") == request
                      && "PreviewPreparation.worker".equals(candidate.optString("pool")));
      require(enqueued != null, "export contains correlated queue boundary");
      long task = enqueued.getLong("request");
      JSONObject started = await(logging, current, "task.start", task, null);
      JSONObject ended = await(logging, current, "task.end", task, null);
      require(
          enqueued.getLong("dropped") == stop.getLong("dropped")
              && stop.getLong("dropped") == exit.getLong("dropped"),
          "no diagnostics dropped while the job ran");
      require(
          enqueued.getLong("ns") <= started.getLong("ns")
              && started.getLong("ns") <= stop.getLong("ns")
              && exit.getLong("ns") <= ended.getLong("ns"),
          "actual worker boundaries");
      awaitRetainedExit(logging, request, stop, exit);
      // The timed-out reservation is now in backoff. Resume it before forcing the OS job.
      var prior = GalleryProgress.preview;
      var workerField = PreviewPreparationJob.class.getDeclaredField("WORKER");
      workerField.setAccessible(true);
      var worker = (DiagnosticExecutor) workerField.get(null);
      var scheduledField = PreviewPreparationJob.class.getDeclaredField("scheduled");
      scheduledField.setAccessible(true);
      var scheduled = (java.util.concurrent.atomic.AtomicInteger) scheduledField.get(null);
      // Simulate the automatic job owning its slot without a network connection or account.
      var syncField = E2SyncJob.class.getDeclaredField("RUNNING");
      syncField.setAccessible(true);
      var sync = (java.util.concurrent.atomic.AtomicBoolean) syncField.get(null);
      require(sync.compareAndSet(false, true), "unexpected active cloud job");
      try {
        GalleryProgress.Run resumed;
        synchronized (field.get(null)) {
          var session = new PreviewPreparationJob.Foreground();
          try {
            session.check(context);
            waitFor("foreground inventory", PreparationDiagnosticsChecks::inventoryWaiting);
            resumed = GalleryProgress.preview;
            require(resumed != prior && resumed.snapshot().active(), "foreground did not resume");
          } finally {
            session.close();
          }
          long submitted = worker.getTaskCount();
          var reopened = new PreviewPreparationJob.Foreground();
          try {
            reopened.check(context);
          } finally {
            reopened.close();
          }
          require(worker.getTaskCount() == submitted, "reopening queued another preparation");
          require(scheduler.getPendingJob(7013) != null, "background reservation lost");
          values.put("uri", later.uri.toString());
          values.put("name", later.name);
          index.getWritableDatabase().insertOrThrow("photos", null, values);
          PreviewPreparationJob.schedule(context);
          String start = shell(test, "cmd jobscheduler run -f" + target);
          require(start.contains("Running job"), "adopt 7013: " + start);
          waitFor("JobScheduler adoption", () -> scheduled.get() > 0);
          require(
              GalleryProgress.preview == resumed
                  && resumed.snapshot().active()
                  && inventoryWaiting(),
              "inventory changed during handoff");
          // onStartJob queues only a completion callback behind the blocked inventory.
          test.waitForIdleSync();
          require(worker.getTaskCount() == submitted + 1, "unexpected work queued on adoption");
        }
        waitFor("adopted worker exit", () -> scheduled.get() == 0 && !resumed.snapshot().active());
        require(
            GalleryProgress.preview == resumed
                && resumed.snapshot().state() == GalleryProgress.State.COMPLETE,
            "adopted inventory did not finish in the original run");
        require(
            !PreviewPreparationJob.transferring(context), "automatic backup blocked preparation");
        E2TransferStatus.beginLocalRestore();
        try {
          require(PreviewPreparationJob.transferring(context), "restore must pause preparation");
        } finally {
          E2TransferStatus.endLocalRestore();
        }
        // A reservation made after the snapshot must survive the handoff.
        require(!repository.prepared(later), "late photo unexpectedly in first snapshot");
        test.waitForIdleSync();
        require(scheduler.getPendingJob(7013) != null, "lost later reservation");
        String rerun = shell(test, "cmd jobscheduler run -f" + target);
        require(rerun.contains("Running job"), "retry 7013: " + rerun);
        waitFor(
            "later inventory", () -> GalleryProgress.preview != resumed && scheduled.get() == 0);
        require(repository.prepared(later), "late photo not prepared by retry");
        Files.delete(image.toPath());
        Files.delete(metadata.toPath());
        require(
            repository.prepare(photo, () -> PreviewPreparationJob.transferring(context))
                && repository.reviewPreview(photo) != null,
            "missing preview during automatic backup");
      } finally {
        sync.set(false);
      }
    } finally {
      scheduler.cancel(7013);
      try (GalleryIndex cleanup = new GalleryIndex(context)) {
        cleanup
            .getWritableDatabase()
            .delete("photos", "uri=?", new String[] {photo.uri.toString()});
      }
      repository.removePreparedPreview(later);
      try (GalleryIndex cleanup = new GalleryIndex(context)) {
        cleanup
            .getWritableDatabase()
            .delete("photos", "uri=?", new String[] {later.uri.toString()});
      }
      for (var item : java.util.List.of(photo, later))
        PreviewPlaceholders.get(context)
            .getWritableDatabase()
            .delete("hashes", "photo=?", new String[] {PreviewPlaceholders.key(item)});
      Files.deleteIfExists(laterSource.toPath());
      Files.deleteIfExists(metadata.toPath());
      Files.deleteIfExists(image.toPath());
      Files.deleteIfExists(source.toPath());
    }
  }

  private static final class FixtureRecording implements AutoCloseable {
    final Instrumentation test;
    final Context caller;
    final Object config;
    final SharedPreferences settings;
    final boolean debug;
    DiagnosticLog.Recorder original;
    Map<String, ?> initialSettings;
    String preferenceState = "not_checked";
    Context exportContext;
    Path root;
    DiagnosticLog.Recorder owned;
    String fixtureStart = "not_attempted";
    String priorPrep = "not_checked";
    String newPrep = "not_observed";
    String sdPreserved = "not_checked";
    String callerPrepPreserved = "not_checked";
    SavedState callerSd;
    SavedState callerPrep;
    Path priorBackup;
    byte[] backupBytes;

    FixtureRecording(Instrumentation test, Context caller) throws ReflectiveOperationException {
      this.test = test;
      this.caller = caller;
      var field = DiagnosticLog.class.getDeclaredField("CONFIG");
      field.setAccessible(true);
      config = field.get(null);
      settings = caller.getSharedPreferences("diagnostics", Context.MODE_PRIVATE);
      debug = (caller.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    void start(String expected) throws Exception {
      try {
        // startRecording also returns true for an existing recorder. Take the baseline and bind
        // ownership while holding the same lock as the production start/stop operations.
        synchronized (config) {
          original = DiagnosticLog.currentRecorder();
          initialSettings = Map.copyOf(settings.getAll());
          Boolean record = (Boolean) initialSettings.get("record");
          preferenceState = record == null ? "unset" : record ? "on" : "off";
          if (expected != null) {
            require(
                debug
                    && !caller.getPackageName().equals("jp.nano.rawgallery")
                    && (expected.equals("caller")
                        || expected.equals("fixture")
                        || expected.equals("caller_with_prior")),
                "recorder calibration requires a dedicated clone and a valid source");
            String expectedSource = expected.equals("caller_with_prior") ? "caller" : expected;
            require(expectedSource.equals(source()), "unexpected calibration recorder source");
          }
          if (original == null) startOwned();
          else {
            exportContext = caller;
            fixtureStart = "not_needed";
          }
        }
        snapshotCaller();
        if (original != null) backupPrior();
        else priorPrep = "left_in_place";
        if ("caller_with_prior".equals(expected))
          require("backed_up".equals(priorPrep), "calibration requires prior preparation evidence");
      } finally {
        status("start", "not_checked");
      }
    }

    private void startOwned() throws Exception {
      fixtureStart = "failed";
      root = Files.createTempDirectory(caller.getCacheDir().toPath(), "preparation-job");
      String preferences = root.getFileName().toString();
      exportContext =
          new ContextWrapper(caller) {
            @Override
            public File getFilesDir() {
              return root.toFile();
            }

            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
              return "diagnostics".equals(name)
                  ? caller.getSharedPreferences(preferences, mode)
                  : super.getSharedPreferences(name, mode);
            }
          };
      boolean started;
      try {
        started = DiagnosticLog.startRecording(exportContext);
      } finally {
        owned = DiagnosticLog.currentRecorder();
      }
      require(started && owned != null, "preparation fixture writer did not stay active");
      fixtureStart = "started";
    }

    private void snapshotCaller() throws Exception {
      Path files = caller.getFilesDir().toPath();
      synchronized (DiagnosticLog.FILES) {
        callerSd = SavedState.read(files, SdImportLatency.FILE, SdImportLatency.LIMIT);
        callerPrep = SavedState.read(files, PreparationRetention.FILE, PreparationRetention.LIMIT);
      }
    }

    private void backupPrior() throws Exception {
      priorPrep = "backup_failed";
      JSONObject prior = DiagnosticExport.retainedPreparation(callerPrep.bytes(), new HashMap<>());
      if (prior.length() == 0) {
        priorPrep = "absent";
        return;
      }
      // Keep the sanitized prior snapshot in a separate durable, app-private test directory.
      // Do not restore it into the caller's live slot or remove it during fixture teardown.
      backupBytes = prior.toString().getBytes(StandardCharsets.UTF_8);
      priorBackup =
          Files.createTempDirectory(caller.getFilesDir().toPath(), "preparation-prior-")
              .resolve(PreparationRetention.FILE);
      try (var out = new FileOutputStream(priorBackup.toFile())) {
        out.write(backupBytes);
        out.getFD().sync();
      }
      require(
          Arrays.equals(backupBytes, Files.readAllBytes(priorBackup)),
          "prior snapshot backup did not verify");
      priorPrep = "backed_up";
    }

    DiagnosticLog.Recorder recorder() {
      return original == null ? owned : original;
    }

    private String source() {
      return original == null ? "fixture" : "caller";
    }

    private void status(String phase, String preserved) {
      var values = new Bundle();
      values.putString(
          "loupePreparationRecorder",
          "phase="
              + phase
              + " initialActive="
              + (original != null)
              + " prefState="
              + preferenceState
              + " debug="
              + debug
              + " recorderSource="
              + source()
              + " fixtureStart="
              + fixtureStart
              + " callerIdentityPrefsPreserved="
              + preserved
              + " sdRetainedPreserved="
              + sdPreserved
              + " callerPrepPreserved="
              + callerPrepPreserved
              + " priorPrep="
              + priorPrep
              + " newPrep="
              + newPrep);
      test.sendStatus(0, values);
    }

    @Override
    public void close() throws Exception {
      boolean preserved;
      try {
        if (owned != null)
          require(
              DiagnosticLog.stopRecording(exportContext, owned),
              "preparation fixture writer did not stop cleanly");
        if (root != null) {
          require(
              caller.deleteSharedPreferences(root.getFileName().toString()),
              "could not remove the preparation fixture preferences");
          deleteOwnedTree(root);
        }
        verifyRetainedState();
      } finally {
        synchronized (config) {
          preserved =
              initialSettings != null
                  && DiagnosticLog.currentRecorder() == original
                  && initialSettings.equals(settings.getAll());
        }
        status("finish", initialSettings == null ? "not_checked" : Boolean.toString(preserved));
      }
      if (initialSettings != null)
        require(preserved, "preparation fixture changed the caller recorder or preferences");
    }

    private void verifyRetainedState() throws Exception {
      Path files = caller.getFilesDir().toPath();
      synchronized (DiagnosticLog.FILES) {
        if (callerSd != null) {
          boolean same =
              callerSd.sameAs(SavedState.read(files, SdImportLatency.FILE, SdImportLatency.LIMIT));
          sdPreserved = Boolean.toString(same);
          require(same, "preparation fixture changed the caller's retained SD record");
        }
        if (callerPrep != null && original == null) {
          boolean same =
              callerPrep.sameAs(
                  SavedState.read(files, PreparationRetention.FILE, PreparationRetention.LIMIT));
          callerPrepPreserved = Boolean.toString(same);
          require(same, "owned preparation fixture changed caller preparation evidence");
        }
      }
      if ("backed_up".equals(priorPrep)) {
        priorPrep = "backup_failed";
        require(
            Arrays.equals(backupBytes, Files.readAllBytes(priorBackup)),
            "previous preparation backup did not survive the fixture");
        priorPrep = "backed_up";
      }
    }
  }

  private record SavedState(boolean present, byte[] bytes) {
    private static final SavedState ABSENT = new SavedState(false, new byte[0]);

    boolean sameAs(SavedState other) {
      return present == other.present && Arrays.equals(bytes, other.bytes);
    }

    static SavedState read(Path files, String name, int limit) throws IOException {
      requireDirectory(files);
      Path directory = files.resolve("diagnostics");
      try {
        requireDirectory(directory);
      } catch (NoSuchFileException absent) {
        requireDirectory(files);
        return ABSENT;
      }
      Path file = directory.resolve(name);
      BasicFileAttributes attrs;
      try {
        attrs = attributes(file);
      } catch (NoSuchFileException absent) {
        requireDirectory(directory);
        return ABSENT;
      }
      if (!attrs.isRegularFile() || attrs.size() > limit)
        throw new IOException("retained diagnostics file is invalid or exceeds its size limit");
      var bytes = new ByteArrayOutputStream((int) attrs.size());
      byte[] buffer = new byte[4096];
      try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
        int count;
        while ((count = input.read(buffer, 0, Math.min(buffer.length, limit + 1 - bytes.size())))
            != -1) {
          if (count > limit - bytes.size())
            throw new IOException("retained diagnostics file exceeded its size limit during read");
          bytes.write(buffer, 0, count);
        }
      }
      if (bytes.size() != attrs.size())
        throw new IOException("retained diagnostics file changed during snapshot");
      return new SavedState(true, bytes.toByteArray());
    }

    private static BasicFileAttributes attributes(Path path) throws IOException {
      return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private static void requireDirectory(Path directory) throws IOException {
      if (!attributes(directory).isDirectory())
        throw new IOException("retained diagnostics parent is not a directory");
    }
  }

  private static void checkSavedState(Context context) throws Exception {
    Path root = Files.createTempDirectory(context.getCacheDir().toPath(), "preparation-snapshot");
    try {
      String name = "fixture.json";
      Path directory = root.resolve("diagnostics");
      Path file = directory.resolve(name);
      var missingDirectory = SavedState.read(root, name, 4);
      Files.createDirectory(directory);
      var missingFile = SavedState.read(root, name, 4);
      Files.createFile(file);
      var empty = SavedState.read(root, name, 4);
      require(
          !missingFile.present()
              && missingDirectory.sameAs(missingFile)
              && empty.present()
              && !empty.sameAs(missingFile),
          "missing retained output and an empty file must be distinguishable");
      Files.write(file, new byte[] {1});
      var populated = SavedState.read(root, name, 4);
      Files.write(file, new byte[0]);
      require(!populated.sameAs(SavedState.read(root, name, 4)), "truncation was missed");

      Files.write(file, new byte[5]);
      rejectSavedState(root, name);
      Files.delete(file);
      Files.createDirectory(file);
      rejectSavedState(root, name);
      Files.delete(file);
      Files.createSymbolicLink(file, directory.resolve("missing"));
      rejectSavedState(root, name);
      Files.delete(file);
      Files.delete(directory);
      Files.createSymbolicLink(directory, root.resolve("missing"));
      rejectSavedState(root, name);
      Files.delete(directory);
      Files.createFile(directory);
      rejectSavedState(root, name);
    } finally {
      deleteOwnedTree(root);
    }
  }

  private static void rejectSavedState(Path root, String name) throws Exception {
    try {
      SavedState.read(root, name, 4);
    } catch (IOException rejected) {
      return;
    }
    throw new AssertionError("invalid snapshot path or size was treated as a valid file state");
  }

  private static void deleteOwnedTree(Path root) throws IOException {
    try (var paths = Files.walk(root)) {
      for (Path path : paths.sorted(Comparator.reverseOrder()).collect(Collectors.toList()))
        Files.delete(path);
    }
  }

  private static void awaitRetainedExit(
      Context logging, long request, JSONObject stop, JSONObject exit) throws Exception {
    long deadline = SystemClock.elapsedRealtime() + 5_000;
    do {
      String retained =
          DiagnosticExportChecks.unzip(DiagnosticExport.capture(logging))
              .get(PreparationRetention.FILE);
      if (retained != null) {
        var stopped = new JSONObject(retained).optJSONObject("stopped");
        if (stopped != null
            && stopped.getJSONObject("accepted").getLong("request") == request
            && "observed".equals(stopped.getString("exit_state"))) {
          require(
              stopped.getJSONObject("stop").getLong("ns") == stop.getLong("ns")
                  && stopped.getJSONObject("exit").getLong("ns") == exit.getLong("ns"),
              "retained preparation boundaries differ from the exported job events");
          return;
        }
      }
      SystemClock.sleep(40);
    } while (SystemClock.elapsedRealtime() < deadline);
    throw new AssertionError("missing durable preparation stop and worker exit");
  }

  private static boolean inventoryWaiting() {
    return Thread.getAllStackTraces().entrySet().stream()
        .anyMatch(
            thread ->
                thread.getKey().getState() == Thread.State.BLOCKED
                    && java.util.Arrays.stream(thread.getValue())
                        .anyMatch(
                            frame ->
                                PhotoRepository.class.getName().equals(frame.getClassName())
                                    && "prepared".equals(frame.getMethodName())));
  }

  private static String shell(Instrumentation test, String command) throws Exception {
    try (var out =
        new ParcelFileDescriptor.AutoCloseInputStream(
            test.getUiAutomation().executeShellCommand(command))) {
      return new String(out.readAllBytes(), StandardCharsets.UTF_8).trim();
    }
  }

  private static Predicate<JSONObject> row(String event, long request, String stage) {
    return candidate ->
        event.equals(candidate.optString("event"))
            && (request == 0 || request == candidate.optLong("request"))
            && (stage == null || stage.equals(candidate.optString("stage")));
  }

  private static JSONObject await(
      Context context, Window current, String event, long request, String stage) throws Exception {
    long deadline = SystemClock.elapsedRealtime() + 5_000;
    do {
      var found = find(context, current, row(event, request, stage));
      if (found != null) return found;
      SystemClock.sleep(40);
    } while (SystemClock.elapsedRealtime() < deadline);
    throw new AssertionError("missing exported " + event + " " + stage);
  }

  private static JSONObject find(Context context, Window current, Predicate<JSONObject> accept)
      throws Exception {
    var files = DiagnosticExportChecks.unzip(DiagnosticExport.capture(context));
    int session = 0;
    for (String file : new String[] {"previous.jsonl", "events.jsonl"}) {
      for (String line : files.getOrDefault(file, "").split("\n")) {
        if (line.isEmpty()) continue;
        JSONObject row = new JSONObject(line);
        if (current != null) {
          // The ZIP renumbers sessions when an older recording rotates out.
          if (current.matchesMarker(row)) session = row.getInt("session");
          if (session == 0
              || row.getInt("session") != session
              || row.getLong("seq") <= current.seq()) continue;
        }
        if (accept.test(row)) return row;
      }
    }
    return null;
  }

  private record Window(long request, long seq, long ns) {
    boolean matchesMarker(JSONObject row) throws Exception {
      return "input.back".equals(row.getString("event"))
          && row.getLong("request") == request
          && row.getLong("seq") == seq
          && row.getLong("ns") == ns;
    }
  }

  private static void require(boolean pass, String message) {
    if (!pass) throw new AssertionError(message);
  }
}
