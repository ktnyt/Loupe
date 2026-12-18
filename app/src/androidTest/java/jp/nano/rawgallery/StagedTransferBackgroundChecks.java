package jp.nano.rawgallery;

import static android.provider.MediaStore.MediaColumns.*;
import static jp.nano.rawgallery.camera.StagedLedgerChecks.require;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.hardware.usb.UsbManager;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.MediaStore;
import android.util.Log;
import android.view.View;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import jp.nano.rawgallery.camera.CameraImportFile;
import jp.nano.rawgallery.camera.CameraImportGate;
import jp.nano.rawgallery.camera.CameraImportLedger;
import jp.nano.rawgallery.camera.SdSourceRegistrations;
import jp.nano.rawgallery.camera.StagedLedgerChecks;

/** Actual activity-to-service and persisted-job handoffs on a debug emulator's virtual disk. */
final class StagedTransferBackgroundChecks {
  static final String MODE = "camera-pilot-staged-background";
  private static final String SOURCE_VOLUME = "feed-face";
  private static final long CAPTURE_SECONDS = 1_700_000_000L;
  private static final String[] MEDIA_FIELDS = {
    _ID,
    OWNER_PACKAGE_NAME,
    RELATIVE_PATH,
    DISPLAY_NAME,
    MIME_TYPE,
    SIZE,
    DATE_TAKEN,
    DATE_MODIFIED,
    DATE_ADDED,
    IS_PENDING,
    IS_TRASHED
  };

  private StagedTransferBackgroundChecks() {}

  static String run(Instrumentation test) throws Exception {
    // Let the natural Job run before the presentation fixtures start or cancel any work.
    String background = run(test, false);
    return background + "; " + run(test, true);
  }

  private static String run(Instrumentation test, boolean presentation) throws Exception {
    Context app = test.getTargetContext().getApplicationContext();
    String destination = guardedVirtualVolume(test, app);
    String absent = absentVolume(app);
    var ledger = CameraImportLedger.get(app);
    var baseline = ledger.stagedCounts();
    require(
        baseline.pending() == 0 && !ledger.hasStagedPublication(), "Requires an idle staged queue");
    require(
        !StagedPhotoTransferService.isForeground() && jobs(app).isEmpty(),
        "Requires no active staged service or job");
    try (var journal = new PhotoMoveStore(app, true)) {
      require(journal.stagedId() == null, "Requires no existing staged journal");
    }

    var preferences = app.getSharedPreferences("staged_sd_transfer", Context.MODE_PRIVATE);
    boolean hadPause = preferences.contains("paused");
    boolean wasPaused = StagedPhotoTransfer.paused(app);
    Activity activity = null;
    List<Fixture> fixtures = List.of();
    Throwable primaryFailure = null;
    try {
      StagedPhotoTransfer.pause(app);
      require(StagedPhotoTransfer.paused(app), "Pause staged transfer while installing fixture");
      if (presentation) {
        Fixture thumbnail = new Fixture(app, ledger, destination, destination, 0xff8a3f28);
        Fixture first = new Fixture(app, ledger, destination, destination, 0xff1e798a);
        Fixture second = new Fixture(app, ledger, destination, destination, 0xff946714);
        fixtures = List.of(second, first, thumbnail);
        verifyThumbnailContinuity(test, thumbnail);
        verifyBatchProgress(first, second);
        return "visible thumbnail retained across the real transfer, stable batch progress across"
            + " files";
      }

      Fixture moved = new Fixture(app, ledger, destination, destination, 0xff3b79af);
      Fixture handoff = new Fixture(app, ledger, destination, destination, 0xff496736);
      Fixture waiting = new Fixture(app, ledger, destination, absent, 0xffb13c50);
      fixtures = List.of(waiting, handoff, moved);
      activity = launchStorage(test, app);
      Activity visible = activity;
      try (var capture = reserveWithStorageVisible(test, visible)) {
        moved.stage();
        require(persistedJob(app), "Durable recovery was scheduled before publication");
        require(StagedPhotoTransfer.paused(app), "Publishing does not resume paused work");
        beginForegroundRetry(test, visible, moved);
      }

      awaitForegroundMove(test, visible, moved);
      activity = launchStorage(test, app);
      Activity handoffActivity = activity;
      verifyExecutionHandoff(test, handoffActivity, handoff);

      long offlineStarted = SystemClock.elapsedRealtime();
      long fixtureReadyMs;
      long handoffRequestedMs;
      try (var capture = CameraImportGate.tryReservePreparation()) {
        require(capture != null, "Admit isolated offline fixture publication");
        waiting.stage();
        fixtureReadyMs = SystemClock.elapsedRealtime() - offlineStarted;
        var recovery = jobs(app);
        require(
            recovery.size() == 1 && recovery.get(0).isPersisted(),
            "Offline fixture has a persisted recovery Job");
        var noDeadline =
            new JobInfo.Builder(recovery.get(0).getId(), recovery.get(0).getService())
                .setMinimumLatency(3_000)
                .build();
        require(
            recovery.get(0).getMaxExecutionDelayMillis() == noDeadline.getMaxExecutionDelayMillis(),
            "Publication recovery has no override deadline");
        StagedPhotoTransfer.intakeFinished(app);
        handoffRequestedMs = SystemClock.elapsedRealtime() - offlineStarted;
      }
      long reservationReleasedMs = SystemClock.elapsedRealtime() - offlineStarted;
      awaitStatusRefresh();
      var initial = jobs(app);
      require(
          initial.size() == 1
              && initial.get(0).isPersisted()
              && initial.get(0).getMinLatencyMillis() == 3_000
              && initial.get(0).getMaxExecutionDelayMillis() == 10_000
              && initial.get(0).getInitialBackoffMillis() == 30_000
              && initial.get(0).getBackoffPolicy() == JobInfo.BACKOFF_POLICY_EXPONENTIAL,
          "Completed intake requests a prompt first wake and preserves retry backoff");
      awaitOfflineJob(
          app,
          ledger,
          fixtureReadyMs,
          handoffRequestedMs,
          reservationReleasedMs,
          offlineStarted + reservationReleasedMs);
      require(
          !focused(test, handoffActivity) && !StagedPhotoTransferService.isForeground(),
          "Offline wait came from the real background Job without an active service");
      long trace = initial.get(0).getExtras().getLong(OperationTimeline.EXTRA, 0);
      require(trace != 0, "Trace assigned at intake");
      String timeline =
          DiagnosticExportChecks.unzip(DiagnosticExport.capture(app)).get(OperationTimeline.FILE);
      require(timeline != null, "Transfer history exported");
      var observed = new java.util.ArrayList<String>();
      for (String line : timeline.split("\n")) {
        var row = new org.json.JSONObject(line);
        if (row.getLong("request") == trace) {
          observed.add(row.getString("point"));
          if ("PROBE_END".equals(row.getString("point")))
            require(row.getLong("elapsed_ms") >= 0, "Probe duration");
        }
      }
      require(
          observed.containsAll(
              List.of(
                  "INTAKE_END",
                  "SCHEDULE",
                  "ACCEPTED",
                  "JOB_START",
                  "PROBE_START",
                  "PROBE_END",
                  "STATE")),
          "One trace from intake to the offline destination state: " + observed);
      waiting.requireInternal();
      require(
          waiting.rows(destination).isEmpty(),
          "Absent pin never falls back to the available different disk");
      require(persistedJob(app), "Waiting Job retains retry admission");

      return "PASS staged background: foreground retry, activity left before I/O, actual service"
          + " relocation and exact receipt/album/identity/readback, synthetic execution handoff"
          + " held beyond 10s, natural background Job absent-pin retention";
    } catch (Exception | Error failed) {
      primaryFailure = failed;
      throw failed;
    } finally {
      try {
        Activity visible = activity;
        try {
          if (visible != null) test.runOnMainSync(visible::finish);
          StagedPhotoTransfer.pause(app);
          cancelJobs(app);
          try (var cleanup = CameraImportGate.tryReservePreparation()) {
            require(cleanup != null, "Cleanup requires exclusive staged fixture admission");
            long deadline = SystemClock.elapsedRealtime() + 8000;
            require(
                CameraImportGate.tryLockAfterBackground(
                    () -> SystemClock.elapsedRealtime() >= deadline),
                "Fixture workers must close their I/O before cleanup");
            try {
              cleanFixtures(fixtures);
              require(
                  ledger.stagedTransfers().isEmpty() && !ledger.hasStagedPublication(),
                  "No fixture work remains");
              ContentValues count = new ContentValues();
              count.put("moved", baseline.moved());
              require(
                  ledger.getWritableDatabase().update("staged_transfer_summary", count, null, null)
                      == 1,
                  "Restore previous transfer summary");
              StagedTransferNotification.clearWaiting(app);
            } finally {
              CameraImportGate.lock.unlock();
            }
          }
          // Let refreshes using the old fixture counts finish while still paused.
          awaitStatusRefresh();
          cancelJobs(app);
        } finally {
          var restore = preferences.edit();
          if (hadPause) restore.putBoolean("paused", wasPaused);
          else restore.remove("paused");
          require(restore.commit(), "Restore exact paused preference");
          StagedPhotoTransfer.kick(app);
        }
      } catch (Exception | Error cleanupFailed) {
        if (primaryFailure == null) throw cleanupFailed;
        primaryFailure.addSuppressed(cleanupFailed);
      }
    }
  }

  private static void awaitStatusRefresh() throws Exception {
    var field = StagedPhotoTransfer.class.getDeclaredField("STATUS");
    field.setAccessible(true);
    var status = (ExecutorService) field.get(null);
    status.submit(() -> {}).get(8, TimeUnit.SECONDS);
  }

  private static void cleanFixtures(List<Fixture> fixtures) throws Exception {
    Throwable failure = null;
    for (Fixture fixture : fixtures) {
      try {
        fixture.clean();
      } catch (Exception | Error failed) {
        if (failure == null) failure = failed;
        else failure.addSuppressed(failed);
      }
    }
    if (failure instanceof Exception failed) throw failed;
    if (failure instanceof Error failed) throw failed;
  }

  private static void verifyThumbnailContinuity(Instrumentation test, Fixture fixture)
      throws Exception {
    Context app = fixture.app;
    try (var capture = CameraImportGate.tryReservePreparation()) {
      require(capture != null, "Admit isolated thumbnail fixture publication");
      fixture.stage();
      prepareImportedPreview(fixture);
      cancelJobs(app);
    }
    MainActivity activity =
        (MainActivity)
            test.startActivitySync(
                new Intent(app, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
    var releaseDecoders = new CountDownLatch(1);
    try {
      await("fixture album visible", 15_000, () -> openFixtureAlbum(test, activity, fixture));
      var previous = new AtomicReference<Bitmap>();
      await(
          "source thumbnail decoded in fixture album",
          15_000,
          () ->
              onMain(
                  test,
                  () -> {
                    var cell = GalleryScreenChecks.firstPhoto(activity.getWindow().getDecorView());
                    if (cell == null
                        || !isInternalFixture(boundIndexedPhoto(activity, cell), fixture)
                        || !cell.image.getLocalVisibleRect(new Rect())
                        || !"表示済み".contentEquals(String.valueOf(cell.image.getStateDescription()))
                        || !(cell.image.getDrawable() instanceof BitmapDrawable decoded))
                      return false;
                    previous.set(decoded.getBitmap());
                    return true;
                  }));

      var decodersBlocked = new CountDownLatch(3);
      Runnable blocker =
          () -> {
            decodersBlocked.countDown();
            try {
              releaseDecoders.await();
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
            }
          };
      var images = (DiagnosticExecutor) RankingResultChecks.get(activity, "images");
      images.execute(blocker);
      images.execute(blocker);
      ((DiagnosticExecutor) RankingResultChecks.get(activity, "importedTiles")).execute(blocker);
      require(decodersBlocked.await(5, TimeUnit.SECONDS), "Block fresh destination decoding");

      try (var capture = CameraImportGate.tryReservePreparation()) {
        require(capture != null, "Hold the fixture until the foreground service starts");
        test.runOnMainSync(() -> StagedPhotoTransfer.retry(activity));
        await("fixture service started", 8_000, StagedPhotoTransferService::isForeground);
        cancelJobs(app);
      }
      await("fixture transferred", 25_000, () -> fixture.ledger.stagedCounts().pending() == 0);
      var rows = fixture.rows(fixture.mounted);
      require(rows.size() == 1, "Exactly one destination row for the thumbnail fixture");
      Uri destination = rows.get(0).uri();
      var destinationPhoto = new AtomicReference<PhotoRepository.Photo>();
      var recaptured = new AtomicReference<Map<?, ?>>();
      var observation = new AtomicReference<ThumbnailObservation>();
      var visibleThumbnails =
          MainActivity.class.getDeclaredMethod("visibleThumbnails", ScrollingGrid.class);
      visibleThumbnails.setAccessible(true);
      await(
          "destination draws the same visible bitmap before decoding",
          20_000,
          () ->
              onMain(
                  test,
                  () -> {
                    var relocated =
                        (Map<?, ?>) RankingResultChecks.get(activity, "relocatedThumbnails");
                    var cell = GalleryScreenChecks.firstPhoto(activity.getWindow().getDecorView());
                    var photo = cell == null ? null : boundIndexedPhoto(activity, cell);
                    var photos = (List<?>) RankingResultChecks.get(activity, "photos");
                    var proofs = (Map<?, ?>) RankingResultChecks.get(activity, "thumbnailProofs");
                    boolean exactDestination =
                        photo != null
                            && photo.mediaRevision != null
                            && destination.equals(photo.mediaRevision.canonical());
                    boolean visible = cell != null && cell.image.getLocalVisibleRect(new Rect());
                    boolean sameBitmap =
                        cell != null
                            && cell.image.getDrawable() instanceof BitmapDrawable shown
                            && shown.getBitmap() == previous.get();
                    boolean inRelocations = relocated.containsValue(previous.get());
                    observation.set(
                        new ThumbnailObservation(
                            photos.size(),
                            cell != null,
                            photo != null,
                            exactDestination,
                            visible,
                            sameBitmap,
                            inRelocations,
                            proofs.containsKey(previous.get())));
                    if (!(exactDestination && visible && sameBitmap && inRelocations)) return false;
                    destinationPhoto.set(photo);
                    try {
                      recaptured.set(
                          (Map<?, ?>)
                              visibleThumbnails.invoke(
                                  activity, RankingResultChecks.get(activity, "grid")));
                    } catch (ReflectiveOperationException failed) {
                      throw new AssertionError(
                          "Capture the provisional destination thumbnail", failed);
                    }
                    return true;
                  }),
          () -> String.valueOf(observation.get()));
      var photo = destinationPhoto.get();
      var verifyRelocations =
          MainActivity.class.getDeclaredMethod(
              "verifiedRelocatedThumbnails", Map.class, Iterable.class, int.class);
      verifyRelocations.setAccessible(true);
      var verified =
          (Map<?, ?>) verifyRelocations.invoke(activity, recaptured.get(), List.of(photo), 400);
      require(
          verified.size() == 1 && verified.containsValue(previous.get()),
          "A further refresh re-verifies the same visible bitmap at the unchanged destination");
      var revision = photo.mediaRevision;
      var edited =
          new PhotoRepository.Photo(
              photo.uri,
              photo.name,
              photo.folder,
              photo.size,
              photo.modified,
              photo.taken,
              photo.added,
              photo.created,
              photo.movedIdentity,
              new MediaRevision(
                  revision.canonical(),
                  revision.epoch(),
                  revision.added(),
                  revision.modified() + 1));
      var rejected =
          (Map<?, ?>) verifyRelocations.invoke(activity, recaptured.get(), List.of(edited), 400);
      require(rejected.isEmpty(), "A changed destination revision cannot retain the older bitmap");
      var repository = new PhotoRepository(app);
      var tile = repository.importedThumbnailForDisplay(photo, 400, () -> false, null);
      require(tile != null && tile.proof() != null, "Reuse the prepared tile after relocation");
      tile.bitmap().recycle();
      await("fixture service stopped", 8_000, () -> !StagedPhotoTransferService.isForeground());
      fixture.requireMoved();
    } finally {
      releaseDecoders.countDown();
      test.runOnMainSync(activity::finish);
      StagedPhotoTransfer.pause(app);
      cancelJobs(app);
    }
  }

  private record ThumbnailObservation(
      int indexedPhotos,
      boolean cellPresent,
      boolean currentPhotoBound,
      boolean exactDestination,
      boolean visible,
      boolean sameBitmap,
      boolean inRelocations,
      boolean sourceProofPresent) {}

  private static void prepareImportedPreview(Fixture fixture) throws Exception {
    var resolver = fixture.app.getContentResolver();
    try (var file = resolver.openFileDescriptor(fixture.original, "r");
        var cursor =
            resolver.query(
                fixture.original,
                new String[] {GENERATION_ADDED, GENERATION_MODIFIED},
                null,
                null,
                null)) {
      require(
          file != null && cursor != null && cursor.moveToFirst(),
          "Open the exact published fixture for preparation");
      ImportedPhotoPreviews.prepare(
          fixture.app,
          file,
          fixture.original,
          fixture.initial.name(),
          fixture.bytes.length,
          fixture.hash,
          MediaStore.getVersion(fixture.app, PhotoStorage.PRIMARY),
          cursor.getLong(0),
          cursor.getLong(1),
          true,
          () -> false);
    }
  }

  private static boolean openFixtureAlbum(
      Instrumentation test, MainActivity activity, Fixture fixture) {
    return onMain(
        test,
        () -> {
          var albumGrid = (ScrollingGrid) RankingResultChecks.get(activity, "albumGridView");
          if (albumGrid == null) return false;
          var cell = ExpressiveUiChecks.description(albumGrid, "アルバム、" + fixture.folder + "、1枚");
          if (cell != null && cell.getLocalVisibleRect(new Rect())) return cell.performClick();
          var albums = (List<?>) RankingResultChecks.get(activity, "shownAlbums");
          for (int position = 0; position < albums.size(); position++) {
            if (fixture.folder.equals(((GalleryIndex.Album) albums.get(position)).folder)) {
              albumGrid.selectCell(position);
              break;
            }
          }
          return false;
        });
  }

  private static PhotoRepository.Photo boundIndexedPhoto(
      MainActivity activity, ThumbnailCell cell) {
    var photos = (List<?>) RankingResultChecks.get(activity, "photos");
    if (photos.size() != 1) return null;
    var photo = (PhotoRepository.Photo) photos.get(0);
    var load = cell.image.getTag();
    if (load == null) return null;
    try {
      var boundPhoto = load.getClass().getDeclaredField("photo");
      boundPhoto.setAccessible(true);
      return boundPhoto.get(load) == photo ? photo : null;
    } catch (ReflectiveOperationException failed) {
      throw new AssertionError("Read the actual photo bound to the thumbnail", failed);
    }
  }

  private static boolean isInternalFixture(PhotoRepository.Photo photo, Fixture fixture) {
    if (photo == null
        || !"media".equals(photo.uri.getAuthority())
        || !fixture.folder.equals(photo.folder)
        || !fixture.initial.name().equals(photo.name)) return false;
    String volume = MediaStore.getVolumeName(photo.uri);
    return (MediaStore.VOLUME_EXTERNAL.equals(volume) || PhotoStorage.PRIMARY.equals(volume))
        && ContentUris.parseId(photo.uri) == ContentUris.parseId(fixture.original);
  }

  private static boolean onMain(Instrumentation test, BooleanSupplier condition) {
    var result = new AtomicBoolean();
    test.runOnMainSync(() -> result.set(condition.getAsBoolean()));
    return result.get();
  }

  private static void verifyBatchProgress(Fixture first, Fixture second) throws Exception {
    Context app = first.app;
    try (var capture = CameraImportGate.tryReservePreparation()) {
      require(capture != null, "Admit isolated multi-file fixture publication");
      first.stage();
      second.stage();
      cancelJobs(app);
    }
    var attempt = new StagedPhotoTransfer.Attempt();
    var nextAttempt = new StagedPhotoTransfer.Attempt();
    try {
      require(
          app.getSharedPreferences("staged_sd_transfer", Context.MODE_PRIVATE)
              .edit()
              .putBoolean("paused", false)
              .commit(),
          "Run this batch directly without starting an Android service");
      require(
          attempt.step(app, () -> false, () -> {}) == StagedTransferState.Step.CONTINUE,
          "The first file finishes with more work ready");
      var betweenFiles = StagedPhotoTransfer.state(app);
      require(
          betweenFiles.pending() == 1
              && betweenFiles.moved() == 1
              && betweenFiles.phase() == StagedTransferState.Phase.TRANSFERRING,
          "Keep the active phase while publishing the committed count between files");
      nextAttempt.finish(app);
      require(
          StagedPhotoTransfer.state(app).equals(betweenFiles),
          "A different attempt stopping does not clear the active phase");
      attempt.finish(app);
      var stopped = StagedPhotoTransfer.state(app);
      require(
          stopped.pending() == 1
              && stopped.moved() == 1
              && stopped.phase() == StagedTransferState.Phase.QUEUED,
          "The owning attempt stopping returns pending work to the queued phase");
      require(
          nextAttempt.step(app, () -> false, () -> {}) == StagedTransferState.Step.CONTINUE,
          "The next attempt finishes the second file");
      var complete = StagedPhotoTransfer.state(app);
      require(
          complete.pending() == 0
              && complete.moved() == 2
              && complete.phase() == StagedTransferState.Phase.COMPLETE,
          "The final acknowledgement publishes completion");
      first.requireMoved();
      second.requireMoved();
    } finally {
      attempt.finish(app);
      nextAttempt.finish(app);
      StagedPhotoTransfer.pause(app);
    }
  }

  // onResume starts an inventory read that can still own admission after the window gains focus.
  private static CameraImportGate.Reservation reserveWithStorageVisible(
      Instrumentation test, Activity activity) {
    long deadline = SystemClock.elapsedRealtime() + 5000;
    while (true) {
      boolean visible = focused(test, activity);
      if (visible) {
        var reservation = CameraImportGate.tryReservePreparation();
        if (reservation != null) return reservation;
      }
      require(
          SystemClock.elapsedRealtime() < deadline,
          visible ? "Storage inventory did not release admission" : "Storage activity not focused");
      SystemClock.sleep(50);
    }
  }

  private static Activity launchStorage(Instrumentation test, Context app) {
    var monitor = test.addMonitor(PhotoStorageActivity.class.getName(), null, false);
    try {
      app.startActivity(
          new Intent(app, PhotoStorageActivity.class)
              .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
      Activity activity = test.waitForMonitorWithTimeout(monitor, 10_000);
      require(
          activity instanceof PhotoStorageActivity, "Storage activity launch was not delivered");
      return activity;
    } finally {
      test.removeMonitor(monitor);
    }
  }

  /** The lock owner is synthetic. Android still starts and runs the real foreground service. */
  private static void verifyExecutionHandoff(
      Instrumentation test, Activity activity, Fixture fixture) throws Exception {
    Context app = fixture.app;
    StagedPhotoTransfer.pause(app);
    require(
        StagedPhotoTransfer.paused(app), "Pause while installing the synthetic handoff fixture");
    var field = StagedPhotoTransfer.class.getDeclaredField("EXECUTION");
    field.setAccessible(true);
    var execution = (ReentrantLock) field.get(null);
    boolean held = false;
    try {
      try (var capture = reserveWithStorageVisible(test, activity)) {
        held = execution.tryLock();
        require(held, "Synthetic handoff needs exclusive ownership of the execution lock");
        fixture.stage();
        beginForegroundRetry(test, activity, fixture);
      }
      // Let camera admission go. Only the simulated previous worker can hold up this service.
      long start = SystemClock.elapsedRealtime();
      do {
        require(
            !CameraImportGate.hasAcceptedTransfer(),
            "Synthetic execution wait cannot be masked by accepted camera work");
        require(
            StagedPhotoTransferService.isForeground(),
            "Foreground retry must not leave during the synthetic execution handoff");
        SystemClock.sleep(100);
      } while (SystemClock.elapsedRealtime() - start < 12_000);
      fixture.requireInternal();
      require(
          fixture.rows(fixture.mounted).isEmpty(),
          "No external allocation or internal retirement before execution handoff releases");
      require(
          StagedPhotoTransferService.isForeground(),
          "Service must still be active when its synthetic predecessor releases");
    } finally {
      if (held) execution.unlock();
    }
    awaitForegroundMove(test, activity, fixture);
  }

  private static void beginForegroundRetry(Instrumentation test, Activity activity, Fixture fixture)
      throws Exception {
    StagedPhotoTransfer.kick(fixture.app);
    await("paused retry control is visible", 5000, () -> retryVisible(test, activity));
    test.runOnMainSync(
        () -> {
          View retry = activity.getWindow().getDecorView().findViewWithTag("staged-transfer-retry");
          require(
              retry != null && retry.isShown() && retry.isEnabled(),
              "Visible foreground retry control");
          require(retry.performClick(), "Explicit foreground retry was delivered");
        });
    await("actual service in foreground", 8000, StagedPhotoTransferService::isForeground);
    test.runOnMainSync(() -> require(activity.moveTaskToBack(true), "Leave the app task"));
    await("activity went behind launcher", 8000, () -> !focused(test, activity));
    require(
        StagedPhotoTransferService.isForeground(),
        "Service remains foreground while the task is background");
    cancelJobs(fixture.app);
    require(jobs(fixture.app).isEmpty(), "Recovery Job cannot take over the held fixture");
    fixture.requireInternal();
  }

  private static void awaitForegroundMove(Instrumentation test, Activity activity, Fixture fixture)
      throws Exception {
    await(
        "foreground-service transfer and receipt acknowledgement",
        25_000,
        () ->
            fixture.ledger.stagedCounts().pending() == 0
                && fixture.ledger.stagedCounts().moved() == 1);
    require(!focused(test, activity), "Relocation finished with the app task backgrounded");
    fixture.requireMoved();
    await("foreground service stopped", 8000, () -> !StagedPhotoTransferService.isForeground());
    require(jobs(fixture.app).isEmpty(), "Completed service left no retry job");
  }

  private static String guardedVirtualVolume(Instrumentation test, Context app) throws Exception {
    require(
        BuildConfig.DEBUG
            && (app.getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)
                != 0,
        "Background test requires a debuggable app");
    require(
        "ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE),
        "Emulator hardware only");
    UsbManager usb = app.getSystemService(UsbManager.class);
    require(usb != null && usb.getDeviceList().isEmpty(), "No USB devices are allowed");
    String inventory;
    try (var input =
        new ParcelFileDescriptor.AutoCloseInputStream(
            test.getUiAutomation().executeShellCommand("sm list-volumes public"))) {
      inventory = new String(input.readAllBytes(), StandardCharsets.UTF_8);
    }
    var mounted = inventory.lines().filter(line -> line.contains(" mounted ")).toList();
    require(
        mounted.size() == 1
            && mounted.get(0).matches("public:7,[0-9]+ mounted [0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}"),
        "Exactly one mounted vold loop-backed public volume is required");
    String uuid = mounted.get(0).split(" ")[2].toLowerCase(Locale.ROOT);
    StorageManager manager = app.getSystemService(StorageManager.class);
    var matches =
        manager.getStorageVolumes().stream()
            .filter(
                volume ->
                    !volume.isPrimary()
                        && !volume.isEmulated()
                        && volume.isRemovable()
                        && Environment.MEDIA_MOUNTED.equals(volume.getState())
                        && uuid.equals(SdSourceRegistrations.normalizeVolumeUuid(volume.getUuid()))
                        && uuid.equals(volume.getMediaStoreVolumeName()))
            .toList();
    require(matches.size() == 1, "Exact loop UUID must be an Android writable removable volume");
    File root = PhotoStorage.requireWritable(app, uuid);
    require(
        root.equals(matches.get(0).getDirectory())
            && root.getParentFile() != null
            && "/storage".equals(root.getParentFile().getAbsolutePath()),
        "MediaStore points to the guarded virtual mount");
    require(
        !SOURCE_VOLUME.equals(uuid)
            && manager.getStorageVolumes().stream()
                .noneMatch(
                    volume ->
                        SOURCE_VOLUME.equals(
                            SdSourceRegistrations.normalizeVolumeUuid(volume.getUuid()))),
        "Synthetic camera SD volume is absent");
    return uuid;
  }

  private static String absentVolume(Context app) {
    var media = MediaStore.getExternalVolumeNames(app);
    var visible =
        app.getSystemService(StorageManager.class).getStorageVolumes().stream()
            .map(StorageVolume::getUuid)
            .map(SdSourceRegistrations::normalizeVolumeUuid)
            .toList();
    String value;
    do {
      value = UUID.randomUUID().toString().substring(0, 9);
    } while (value.equals(SOURCE_VOLUME) || media.contains(value) || visible.contains(value));
    return value;
  }

  private static List<JobInfo> jobs(Context context) {
    return context.getSystemService(JobScheduler.class).getAllPendingJobs().stream()
        .filter(
            info ->
                info.getService().getPackageName().equals(context.getPackageName())
                    && info.getService()
                        .getClassName()
                        .equals(StagedPhotoTransferJob.class.getName()))
        .toList();
  }

  private static void awaitOfflineJob(
      Context app,
      CameraImportLedger ledger,
      long fixtureReadyMs,
      long handoffRequestedMs,
      long reservationReleasedMs,
      long start) {
    long firstExecutingMs = -1;
    String last = null;
    while (true) {
      var state = StagedPhotoTransfer.state(app);
      if (state.phase() == StagedTransferState.Phase.WAITING_DESTINATION) return;
      var scheduled = jobs(app);
      String reason = "none";
      long minLatencyMs = -1;
      long initialBackoffMs = -1;
      if (!scheduled.isEmpty()) {
        JobInfo job = scheduled.get(0);
        minLatencyMs = job.getMinLatencyMillis();
        initialBackoffMs = job.getInitialBackoffMillis();
        reason = "unreported";
        if (Build.VERSION.SDK_INT >= 35) {
          try {
            var scheduler = app.getSystemService(JobScheduler.class);
            int pendingReason = scheduler.getPendingJobReason(job.getId());
            reason = String.valueOf(pendingReason);
            if (pendingReason == JobScheduler.PENDING_JOB_REASON_EXECUTING
                && firstExecutingMs < 0) {
              firstExecutingMs = SystemClock.elapsedRealtime() - start;
            }
          } catch (RuntimeException unavailable) {
            reason = "unavailable";
          }
        }
      }
      var counts = ledger.stagedCounts();
      String current =
          "phase="
              + state.phase().name()
              + " pending="
              + counts.pending()
              + " moved="
              + counts.moved()
              + " jobs="
              + scheduled.size()
              + " schedulerReason="
              + reason
              + " cameraAdmission="
              + CameraImportGate.hasAcceptedTransfer()
              + " ioLocked="
              + CameraImportGate.lock.isLocked()
              + " paused="
              + StagedPhotoTransfer.paused(app)
              + " foregroundService="
              + StagedPhotoTransferService.isForeground();
      long elapsed = SystemClock.elapsedRealtime() - start;
      if (!current.equals(last)) {
        Log.i("LoupeStagedBgCheck", "Offline Job " + elapsed + "ms " + current);
        last = current;
      }
      if (elapsed >= 50_000) {
        String detail =
            current
                + " fixtureReadyMs="
                + fixtureReadyMs
                + " handoffRequestedMs="
                + handoffRequestedMs
                + " reservationReleasedMs="
                + reservationReleasedMs
                + " jobFirstObservedExecutingAfterWaitMs="
                + firstExecutingMs
                + " jobConfiguredMinLatencyMs="
                + minLatencyMs
                + " jobConfiguredInitialBackoffMs="
                + initialBackoffMs;
        var timeout = new OfflineJobTimeout(elapsed, detail);
        Log.e("LoupeStagedBgCheck", "Offline Job timeout " + timeout.detail);
        throw timeout;
      }
      SystemClock.sleep(100);
    }
  }

  static final class OfflineJobTimeout extends AssertionError {
    final String detail;

    private OfflineJobTimeout(long elapsed, String state) {
      super("Timed out waiting for OS Job to report absent destination");
      detail = "elapsedMs=" + elapsed + " " + state;
    }
  }

  private static boolean persistedJob(Context context) {
    var scheduled = jobs(context);
    return scheduled.size() == 1 && scheduled.get(0).isPersisted();
  }

  private static void cancelJobs(Context context) {
    var scheduler = context.getSystemService(JobScheduler.class);
    // The preflight refused existing jobs for this component. This run can cancel only its own.
    for (JobInfo job : jobs(context)) scheduler.cancel(job.getId());
  }

  private static boolean retryVisible(Instrumentation test, Activity activity) {
    var visible = new AtomicBoolean();
    test.runOnMainSync(
        () -> {
          View retry = activity.getWindow().getDecorView().findViewWithTag("staged-transfer-retry");
          visible.set(retry != null && retry.isShown() && retry.isEnabled());
        });
    return visible.get();
  }

  private static boolean focused(Instrumentation test, Activity activity) {
    var focused = new AtomicBoolean();
    test.runOnMainSync(() -> focused.set(activity.hasWindowFocus()));
    return focused.get();
  }

  private static void await(String label, long timeout, BooleanSupplier condition) {
    await(label, timeout, condition, () -> "");
  }

  private static void await(
      String label, long timeout, BooleanSupplier condition, Supplier<String> diagnostics) {
    long deadline = SystemClock.elapsedRealtime() + timeout;
    while (!condition.getAsBoolean()) {
      if (SystemClock.elapsedRealtime() >= deadline) {
        String details = diagnostics.get();
        require(false, "Timed out: " + label + (details.isEmpty() ? "" : ". " + details));
      }
      SystemClock.sleep(50);
    }
  }

  private record Media(
      Uri uri,
      String owner,
      String folder,
      String name,
      String mime,
      long size,
      long taken,
      long modified,
      long added,
      boolean pending,
      boolean trashed) {
    PhotoRepository.Photo photo() {
      String volume = PhotoStorage.volumeOf(uri);
      Uri files =
          MediaStore.Files.getContentUri(PhotoStorage.PRIMARY.equals(volume) ? "external" : volume);
      return new PhotoRepository.Photo(
          ContentUris.withAppendedId(files, ContentUris.parseId(uri)),
          name,
          folder,
          size,
          modified,
          taken,
          SyncPolicy.secondsToMillis(added),
          0);
    }
  }

  private static final class Fixture {
    final Context app;
    final CameraImportLedger ledger;
    final String mounted, pinned, folder, hash;
    final byte[] bytes;
    final CameraImportFile source;
    Uri original;
    CameraImportLedger.StagedTransfer item;
    Media initial;
    PhotoIdentity identity;

    Fixture(Context app, CameraImportLedger ledger, String mounted, String pinned, int color)
        throws Exception {
      this.app = app;
      this.ledger = ledger;
      this.mounted = mounted;
      this.pinned = pinned;
      String id = UUID.randomUUID().toString();
      folder = "Pictures/CameraSync/LoupeStagedBackground/" + id + "/";
      File image = File.createTempFile("loupe-staged-" + id, ".jpg", app.getCacheDir());
      try {
        Files.write(image.toPath(), PhotoStorageChecks.jpeg(color));
        var exif = new ExifInterface(image.getPath());
        exif.setAttribute(ExifInterface.TAG_USER_COMMENT, id);
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2023:11:14 22:13:20");
        exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+00:00");
        exif.saveAttributes();
        bytes = Files.readAllBytes(image.toPath());
      } finally {
        Files.deleteIfExists(image.toPath());
      }
      hash = StagedLedgerChecks.hash(bytes);
      source =
          new CameraImportFile(
              "sd-usb:loupe-staged-background/" + id,
              "DCIM/100CAM/" + id + ".jpg",
              bytes.length,
              id,
              CAPTURE_SECONDS);
    }

    void stage() throws Exception {
      require(
          rows(PhotoStorage.PRIMARY).isEmpty() && rows(mounted).isEmpty(),
          "Generated album is unused");
      StagedPhotoTransfer.prepareIntake(app);
      require(persistedJob(app), "Persisted recovery Job is present before fixture publication");
      CameraImportGate.lock.lock();
      try {
        int pendingBefore = ledger.stagedCounts().pending();
        original = StagedLedgerChecks.stage(app, ledger, pinned, folder, source, bytes);
        item =
            ledger.stagedTransfers().stream()
                .filter(candidate -> source.sourceKey().equals(candidate.sourceKey()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing fixture outbox"));
        require(
            item.sourceUri().equals(original.toString())
                && item.volume().equals(pinned)
                && SOURCE_VOLUME.equals(item.sourceVolume())
                && item.bytes() == bytes.length
                && item.sourceSha().equals(hash)
                && item.storedSha().equals(hash),
            "Exact pinned outbox receipt");
        var counts = ledger.stagedCounts();
        require(
            counts.pending() == pendingBefore + 1 && counts.moved() == 0,
            "Fixture adds one pending transfer to the current batch");
        initial = requireInternal();
        try (var journal = new PhotoMoveStore(app)) {
          identity = PhotoRepository.moveIdentity(app, journal, initial.photo());
        }
      } finally {
        CameraImportGate.lock.unlock();
      }
    }

    Media requireInternal() throws Exception {
      var primary = rows(PhotoStorage.PRIMARY);
      require(
          item != null
              && ledger.stagedTransfers().stream().anyMatch(value -> value.equals(item))
              && ledger.stagedReceiptAt(item, original.toString()),
          "Durable queued internal receipt");
      require(
          primary.size() == 1 && primary.get(0).uri().equals(original),
          "One exact internal original");
      Media entry = primary.get(0);
      metadata(entry);
      require(Arrays.equals(bytes, read(entry.uri())), "Internal original bytes and hash");
      return entry;
    }

    void requireMoved() throws Exception {
      var external = rows(mounted);
      require(
          rows(PhotoStorage.PRIMARY).isEmpty() && external.size() == 1,
          "Exactly one photo in the same relative folder across internal and external storage");
      Media replacement = external.get(0);
      metadata(replacement);
      require(
          replacement.name().equals(initial.name()) && replacement.taken() == initial.taken(),
          "Published destination preserves display name and capture time");
      require(
          ledger.stagedTransfers().stream().noneMatch(value -> value.id().equals(item.id()))
              && ledger.stagedReceiptAt(item, replacement.uri().toString()),
          "Receipt remapped to exact external row");
      byte[] actual = read(replacement.uri());
      require(
          Arrays.equals(bytes, actual) && hash.equals(StagedLedgerChecks.hash(actual)),
          "External original matches bytes and SHA-256");
      try (var input = PhotoRepository.original(app, initial.photo())) {
        require(
            Arrays.equals(bytes, input.readAllBytes()),
            "Retained app reference follows exact remap");
      }
      String replacementPath = PhotoIdentityIndex.path(replacement.photo());
      var fresh =
          new PhotoRepository(app)
              .scan("すべて").stream()
                  .filter(photo -> replacementPath.equals(PhotoIdentityIndex.path(photo)))
                  .findFirst()
                  .orElseThrow(
                      () -> new AssertionError("Moved photo missing from fresh gallery scan"));
      require(
          fresh.mediaRevision != null && replacement.uri().equals(fresh.mediaRevision.canonical()),
          "Fresh gallery resolves the exact immutable destination birth");
      require(
          fresh.movedIdentity != null
              && identity.equals(
                  new PhotoIdentity(
                      ArchiveStore.key(fresh), TagStore.source(fresh), fresh.sortTime())),
          "Archive, tag and sorting identity are unchanged");
    }

    private byte[] read(Uri uri) throws IOException {
      try (var input =
          app.getContentResolver().openInputStream(MediaStore.setRequireOriginal(uri))) {
        if (input == null) throw new IOException("Cannot read synthetic photo");
        return input.readAllBytes();
      }
    }

    private void metadata(Media media) {
      require(
          app.getPackageName().equals(media.owner())
              && folder.equals(media.folder())
              && "image/jpeg".equals(media.mime())
              && !media.pending()
              && !media.trashed()
              && media.size() == bytes.length
              && media.taken() == CAPTURE_SECONDS * 1000,
          "Owned published photo preserves exact folder, MIME, size and capture timestamp");
    }

    List<Media> rows(String volume) throws IOException {
      Uri root = MediaStore.Images.Media.getContentUri(volume);
      Bundle args = includedRows();
      args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, RELATIVE_PATH + "=?");
      args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[] {folder});
      List<Media> result = new ArrayList<>();
      try (var cursor = app.getContentResolver().query(root, MEDIA_FIELDS, args, null)) {
        if (cursor == null) throw new IOException("Cannot query exact generated album");
        while (cursor.moveToNext())
          result.add(
              new Media(
                  ContentUris.withAppendedId(root, cursor.getLong(0)),
                  cursor.getString(1),
                  cursor.getString(2),
                  cursor.getString(3),
                  cursor.getString(4),
                  cursor.getLong(5),
                  cursor.getLong(6),
                  cursor.getLong(7),
                  cursor.getLong(8),
                  cursor.getInt(9) != 0,
                  cursor.getInt(10) != 0));
      }
      return result;
    }

    void clean() throws Exception {
      var ownedRows = new ArrayList<Media>();
      ownedRows.addAll(rows(PhotoStorage.PRIMARY));
      ownedRows.addAll(rows(mounted));
      try (var journal = new PhotoMoveStore(app, true)) {
        String active = journal.stagedId();
        String intake = item == null ? null : item.id();
        if (active != null && active.equals(intake)) {
          var entry = journal.next();
          require(
              entry == null || original != null && original.toString().equals(entry.source()),
              "Cleanup of an active move must match our original URI");
          journal.finish();
        }
        var db = journal.getWritableDatabase();
        if (original != null)
          db.delete("staged_aliases", "source_uri=?", new String[] {original.toString()});
        if (initial != null) removeIdentity(journal, initial);
        for (Media row : ownedRows) {
          require(
              app.getPackageName().equals(row.owner()) && folder.equals(row.folder()),
              "Cleanup may touch only exact owned synthetic album rows");
          removeIdentity(journal, row);
          require(
              app.getContentResolver().delete(row.uri(), includedRows()) == 1,
              "Remove exact synthetic media row");
        }
      }
      var db = ledger.getWritableDatabase();
      db.beginTransaction();
      try {
        db.delete(
            "staged_transfers",
            "source_key=? AND source_sha=?",
            new String[] {source.sourceKey(), hash});
        db.delete(
            "pending",
            "source_id=? AND source_sha=? AND relative_folder=?",
            new String[] {source.sourceId, hash, folder});
        db.delete(
            "receipts", "source_key=? AND source_sha=?", new String[] {source.sourceKey(), hash});
        db.delete(
            "contents",
            "source_sha=? AND NOT EXISTS(SELECT 1 FROM receipts WHERE source_sha=?)",
            new String[] {hash, hash});
        db.setTransactionSuccessful();
      } finally {
        db.endTransaction();
      }
      require(
          rows(PhotoStorage.PRIMARY).isEmpty() && rows(mounted).isEmpty(),
          "Synthetic media rows were cleaned up");
    }

    private void removeIdentity(PhotoMoveStore journal, Media row) {
      var photo = row.photo();
      journal
          .getWritableDatabase()
          .delete(
              "local_photos",
              "location=? AND (media_version=? OR move_uri=?)",
              new String[] {
                PhotoIdentityIndex.location(photo),
                PhotoIdentityIndex.mediaVersion(photo),
                photo.uri.toString()
              });
    }

    private static Bundle includedRows() {
      var args = new Bundle();
      args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
      args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
      return args;
    }
  }
}
