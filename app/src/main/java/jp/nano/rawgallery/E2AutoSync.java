package jp.nano.rawgallery;

import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Network;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;
import jp.nano.rawgallery.OperationBreadcrumbs.Phase;
import jp.nano.rawgallery.OperationBreadcrumbs.Result;
import org.json.JSONObject;

/** Persists observations of each automatic backup sweep. */
final class E2AutoSync {
  private static final int TRANSFERS = 2;
  private static final long ADMISSION_MS = 120_000;
  private static final int CHARGING_TRANSFERS = 4;

  private static int parallelism(Context context) {
    android.os.BatteryManager battery = context.getSystemService(android.os.BatteryManager.class);
    android.os.PowerManager power = context.getSystemService(android.os.PowerManager.class);
    if (battery == null || power == null) return TRANSFERS;
    boolean charging = battery.isCharging();
    boolean saving = power.isPowerSaveMode();
    int thermal = power.getCurrentThermalStatus();
    Log.i(
        "LoupeE2Flow",
        "parallelism charging=" + charging + " saving=" + saving + " thermal=" + thermal);
    return charging && !saving && thermal < android.os.PowerManager.THERMAL_STATUS_MODERATE
        ? CHARGING_TRANSFERS
        : TRANSFERS;
  }

  private static volatile RecentTransfers currentRate;
  private static volatile RateHistory continuation;
  private static final String STATE = "e2_auto_sync";
  private static final String SETTLED_MEDIA = "settledMedia";
  private static final String SETTLED_INVENTORY = "settledInventory";
  private static final String BATCH_LOW_SPACE = "batchLowSpace";

  record Candidate(PhotoRepository.Photo photo, String volume, String version, long generation) {}

  record Transfer(boolean ready, String fallbackHash, boolean lowSpace) {
    Transfer(boolean ready, String fallbackHash) {
      this(ready, fallbackHash, false);
    }
  }

  interface OriginalSource {
    InputStream open(Candidate candidate) throws IOException;
  }

  interface RevisionCheck {
    void check(Candidate candidate) throws IOException;
  }

  static final class Batch {
    final String identity;
    final String resumeIdentity;
    private final int total;
    int ready, failed;
    int reportedReady, reportedFailed;
    String fallbackIdentity = "";
    boolean lowSpace;
    String interruptedVolume;

    Batch(SharedPreferences preferences, String identity, int total) {
      this(preferences, identity, total, identity, total);
    }

    static Batch restore(
        SharedPreferences preferences, String bucket, List<Candidate> photos, String identity)
        throws Exception {
      int total = photos.size();
      int previousTotal = preferences.getInt("batchTotal", 0);
      String previous = preferences.getString("batchIdentity", "");
      // Only an exact match of the entire old ordered inventory permits an append.
      // Older checkpoints have no length and can still resume an unchanged inventory.
      if (previousTotal > 0
          && previousTotal < total
          && !previous.isEmpty()
          && previous.equals(batchIdentity(bucket, photos.subList(0, previousTotal))))
        return new Batch(preferences, identity, total, previous, previousTotal);
      return new Batch(preferences, identity, total);
    }

    private Batch(
        SharedPreferences preferences,
        String identity,
        int total,
        String resumeIdentity,
        int previousTotal) {
      this.identity = identity;
      this.total = total;
      this.resumeIdentity = resumeIdentity;
      if (!resumeIdentity.equals(preferences.getString("batchIdentity", ""))) return;
      int savedReady = preferences.getInt("batchReady", 0);
      int savedFailed = preferences.getInt("batchFailed", 0);
      if (savedReady < 0 || savedFailed < 0 || (long) savedReady + savedFailed >= previousTotal)
        return;
      ready = reportedReady = savedReady;
      failed = reportedFailed = savedFailed;
      lowSpace = preferences.getBoolean(BATCH_LOW_SPACE, false);
    }

    int processed() {
      return ready + failed;
    }

    // A candidate without a MediaStore generation can only be skipped after checking its bytes.
    void validateFallback(
        SharedPreferences preferences,
        List<Candidate> photos,
        OriginalSource originals,
        BooleanSupplier stopped)
        throws Exception {
      validateFallback(preferences, photos, originals, stopped, null);
    }

    void validateFallback(
        SharedPreferences preferences,
        List<Candidate> photos,
        OriginalSource originals,
        BooleanSupplier stopped,
        RecentTransfers recent)
        throws Exception {
      int prefix = processed();
      for (int i = 0; i < prefix; i++) {
        Candidate photo = photos.get(i);
        if (photo.generation() > 0) continue;
        String hash = null;
        try {
          hash = readFallback(photo, originals, stopped, recent);
        } catch (InterruptedIOException interrupted) {
          throw interrupted;
        } catch (IOException | RuntimeException unavailable) {
          requireRunning(stopped);
        } finally {
          if (recent != null) recent.finished(photo);
        }
        extendFallback(hash);
      }
      if (!fallbackIdentity.equals(preferences.getString("batchFallbackIdentity", ""))) {
        ready = reportedReady = 0;
        failed = reportedFailed = 0;
        fallbackIdentity = "";
        lowSpace = false;
      }
    }

    void extendFallback(String hash) throws IOException {
      fallbackIdentity =
          PhotoKeyDigest.sha256(fallbackIdentity + ":" + (hash == null ? "-" : hash));
    }

    boolean shouldContinue(int total, int readyBefore) {
      return !lowSpace && processed() < total && ready > readyBefore;
    }

    void save(SharedPreferences.Editor editor) {
      editor
          .putString("batchIdentity", identity)
          .putInt("batchTotal", total)
          .putInt("batchReady", ready)
          .putInt("batchFailed", failed)
          .putString("batchFallbackIdentity", fallbackIdentity)
          .putBoolean(BATCH_LOW_SPACE, lowSpace);
    }
  }

  static void clearBatch(SharedPreferences.Editor editor) {
    editor
        .remove(E2SourceVolumes.BATCH)
        .remove("batchIdentity")
        .remove("batchTotal")
        .remove("batchReviewing")
        .remove("batchReady")
        .remove("batchFailed")
        .remove("batchFallbackIdentity")
        .remove(BATCH_LOW_SPACE)
        .remove("batchMissingPreviews");
  }

  static void clearSettled(SharedPreferences.Editor editor) {
    editor.remove(SETTLED_MEDIA).remove(SETTLED_INVENTORY);
  }

  enum SyncStep {
    START,
    CONNECTION,
    INVENTORY,
    VALIDATE,
    SOURCE_WAIT,
    SOURCE_DEFERRED,
    CATALOG_BEFORE,
    TRANSFER,
    CATALOG_AFTER,
    SAVE,
    LOW_SPACE,
    CATALOG_FAILED,
    INCOMPLETE,
    ITEM_FAILED,
    EMPTY_SOURCE,
    DONE,
    UNKNOWN
  }

  static SharedPreferences state(Context context) {
    return context.getSharedPreferences(STATE, Context.MODE_PRIVATE);
  }

  static JobState snapshot(Context context, boolean running) {
    return JobState.read(state(context), "", running, true);
  }

  record Rate(
      double bytesPerSecond,
      long remainingSeconds,
      boolean partial,
      boolean hasKnownBytes,
      long batchSeconds,
      long nextBoundarySeconds,
      boolean allAdmitted,
      boolean previous,
      long measuredAt,
      List<E2UploadProgress.Snapshot> uploads) {
    long syncSeconds(long last, long duration, long now) {
      // Age out old measurements, but price catalog work at the same instant as the byte balance.
      if (now < last
          || now - last > 4 * E2CatalogSync.PUBLISH_INTERVAL_MS
          || measuredAt <= 0
          || now < measuredAt) return -1;
      return E2CatalogSync.estimatedSyncSeconds(
          remainingSeconds,
          last,
          duration,
          Math.max(last, measuredAt),
          batchSeconds,
          nextBoundarySeconds,
          allAdmitted);
    }
  }

  private record Sample(long time, long bytes) {}

  // A short continuation can reuse verified throughput, never the previous byte balance.
  private record RateHistory(String inventory, long started, List<Sample> samples) {}

  record PreviousCounts(int ready, int total, int failed) {}

  private static PreviousCounts previousCounts(SharedPreferences preferences, String bucket) {
    if (bucket.isEmpty() || !bucket.equals(preferences.getString("lastCountBucket", "")))
      return null;
    int ready = preferences.getInt("lastReady", 0);
    int total = preferences.getInt("lastTotal", 0);
    int failed = preferences.getInt("lastFailed", 0);
    return ready > 0 && failed >= 0 && (long) ready + failed <= total
        ? new PreviousCounts(ready, total, failed)
        : null;
  }

  static PreviousCounts rechecking(SharedPreferences preferences, String bucket) {
    RecentTransfers current = currentRate;
    if (current != null) return current.bucket.equals(bucket) ? current.reviewing : null;
    return preferences.getBoolean("batchReviewing", false)
        ? previousCounts(preferences, bucket)
        : null;
  }

  static final class RecentTransfers {
    private static final long WINDOW_MS = 10 * 60_000L;
    private static final long WARM_UP_MS = 30_000;
    private static final long FRESH_MS = 15_000;

    final String bucket;
    long started;
    private long batchMs = ADMISSION_MS;
    private long batchDeadline;
    private long measuredAt;
    private volatile PreviousCounts reviewing;
    private boolean transferStarted;
    private volatile boolean allAdmitted;
    private final ArrayDeque<Sample> samples = new ArrayDeque<>();
    private final Set<Candidate> pending;
    private final Map<Candidate, E2UploadProgress> uploads = new java.util.LinkedHashMap<>();
    // Negative when the receipt lookup itself failed; never present that inventory as complete.
    private int unknownCount;
    private long remainingBytes;

    RecentTransfers(String bucket, Set<Candidate> pending, long bytes, int unknownCount, long now) {
      this.bucket = bucket;
      this.pending = pending;
      this.remainingBytes = bytes;
      this.unknownCount = unknownCount;
      started = now;
      batchDeadline = now + batchMs;
    }

    long startBatch(long now, int slots) {
      batchMs = slots > TRANSFERS ? ADMISSION_MS * 2 : ADMISSION_MS;
      batchDeadline = now + batchMs;
      return batchDeadline;
    }

    void resume(String inventory, int processed) {
      RateHistory history = continuation;
      continuation = null;
      if (processed <= 0 || history == null || !inventory.equals(history.inventory())) return;
      List<Sample> previous = history.samples();
      if (started - previous.get(previous.size() - 1).time() > FRESH_MS) return;
      started = history.started();
      samples.addAll(previous);
      measuredAt = System.currentTimeMillis();
    }

    void checkPrevious(SharedPreferences preferences, int processed) {
      if (processed == 0 || preferences.getBoolean("batchReviewing", false))
        reviewing = previousCounts(preferences, bucket);
    }

    synchronized void beginUpload(long now) {
      if (transferStarted) return;
      transferStarted = true;
      // Receipt validation can take minutes. Measure from staging the first new original.
      if (samples.isEmpty()) started = now;
      reviewing = null;
    }

    synchronized void remember(String inventory, long catalogMs) {
      // The catalog is budgeted separately. Preserve transfer speed across this known pause only.
      if (samples.isEmpty() || catalogMs < 0 || catalogMs > WINDOW_MS) return;
      List<Sample> previous = new ArrayList<>(samples.size());
      for (Sample sample : samples)
        previous.add(new Sample(sample.time() + catalogMs, sample.bytes()));
      continuation = new RateHistory(inventory, started + catalogMs, previous);
    }

    long jobBytes() {
      return unknownCount != 0 ? -1 : remainingBytes;
    }

    synchronized E2UploadProgress observe(Candidate candidate, long now) {
      var existing = uploads.get(candidate);
      if (existing != null) {
        // The preliminary content check belongs to this same original.
        existing.reading(now);
        return existing;
      }
      var task = new E2UploadProgress(candidate.photo().size, now);
      uploads.put(candidate, task);
      return task;
    }

    synchronized void finished(Candidate candidate) {
      uploads.remove(candidate);
      // Failed originals leave this sweep too. A fallback upload or a pre-existing receipt
      // must never consume bytes assigned to another original.
      if (pending.remove(candidate)) remainingBytes -= candidate.photo().size;
      else if (unknownCount > 0 && unknownTransfer(candidate)) unknownCount--;
    }

    void verified(long bytes, long putMs, long now) {
      verified(bytes, putMs, now, null);
    }

    synchronized void verified(long bytes, long putMs, long now, E2UploadProgress progress) {
      if (putMs <= 0 || bytes <= 0) return;
      trim(now - WINDOW_MS);
      samples.addLast(new Sample(now, bytes));
      measuredAt = System.currentTimeMillis();
      Log.i(
          "LoupeE2Rate",
          "verified bytes="
              + bytes
              + " put_ms="
              + putMs
              + " elapsed_ms="
              + now
              + (progress == null ? "" : progress.timing(now)));
    }

    synchronized Rate estimate(long now) {
      List<E2UploadProgress.Snapshot> visible = new ArrayList<>(uploads.size());
      boolean moving = false;
      for (E2UploadProgress upload : uploads.values()) {
        var item = upload.snapshot(now);
        if (item != null) {
          visible.add(item);
          if (item.idleSeconds() < 5
              && item.bytes() > 0
              && (item.stage() == E2UploadProgress.Stage.SENDING
                  || item.stage() == E2UploadProgress.Stage.CHECKING_BYTES)) moving = true;
        }
      }
      boolean partial = unknownCount != 0;
      long sampleTime = samples.isEmpty() ? now : samples.getLast().time();
      long nextBoundary =
          Math.min(batchMs / 1000, (Math.max(0, batchDeadline - sampleTime) + 999) / 1000);
      Rate measuring =
          new Rate(
              0,
              -1,
              partial,
              remainingBytes > 0,
              batchMs / 1000,
              nextBoundary,
              allAdmitted,
              false,
              0,
              visible);
      if (samples.size() < 2) return measuring;
      // Measure between completions so the estimate does not sawtooth on each UI refresh.
      long end = samples.getLast().time();
      boolean previous = now - end > FRESH_MS;
      // A long upload can have no recent receipts. Only retain an explicitly historical
      // estimate while its byte count is moving. Never infer a receipt from a network write.
      if (now < end || (previous && (!moving || now - end > 180_000))) return measuring;
      long from = Math.max(started, end - WINDOW_MS);
      trim(from);
      long elapsed = end - from;
      if (samples.size() < 2 || elapsed < 2000) return measuring;
      long bytes = 0;
      for (Sample sample : samples) bytes += sample.bytes();
      double speed = bytes * 1000.0 / elapsed;
      long seconds = remainingBytes > 0 ? (long) Math.ceil(remainingBytes / speed) : -1;
      if (seconds >= 900 && elapsed < WARM_UP_MS) return measuring;
      return new Rate(
          speed,
          seconds,
          partial,
          remainingBytes > 0,
          batchMs / 1000,
          nextBoundary,
          allAdmitted,
          previous,
          measuredAt,
          visible);
    }

    private void trim(long from) {
      while (!samples.isEmpty() && samples.getFirst().time() <= from) samples.removeFirst();
    }
  }

  static Rate rate(String bucket) {
    RecentTransfers current = currentRate;
    return current != null && current.bucket.equals(bucket)
        ? current.estimate(SystemClock.elapsedRealtime())
        : null;
  }

  private static RecentTransfers remainingTransfers(
      ArchiveStore store,
      List<Candidate> candidates,
      int processed,
      String bucket,
      BooleanSupplier stopped) {
    try {
      return remainingTransfers(store.verifiedKeys(), candidates, processed, bucket, stopped);
    } catch (Exception unavailable) {
      return new RecentTransfers(bucket, new HashSet<>(), 0, -1, SystemClock.elapsedRealtime());
    }
  }

  private static boolean unknownTransfer(Candidate candidate) {
    // Without a generation, only the transfer worker can hash the original to find its key.
    long size = candidate.photo().size;
    return candidate.generation() <= 0 || size <= 0 || size > E2Archive.ORIGINAL_LIMIT;
  }

  static RecentTransfers remainingTransfers(
      Set<String> verified,
      List<Candidate> candidates,
      int processed,
      String bucket,
      BooleanSupplier stopped)
      throws IOException {
    Set<Candidate> pending = new HashSet<>();
    long bytes = 0;
    int unknownCount = 0;
    for (int i = processed; i < candidates.size(); i++) {
      if ((i - processed) % 64 == 0) requireRunning(stopped);
      Candidate candidate = candidates.get(i);
      if (unknownTransfer(candidate)) {
        unknownCount++;
        continue;
      }
      if (!verified.contains(key(candidate, bucket, Long.toString(candidate.generation())))
          && pending.add(candidate)) bytes = Math.addExact(bytes, candidate.photo().size);
    }
    return new RecentTransfers(bucket, pending, bytes, unknownCount, SystemClock.elapsedRealtime());
  }

  record FollowUp(String destination, boolean retryUnnecessary) {
    static final FollowUp NONE = new FollowUp(null, false);
    static final FollowUp CLEAR_RETRY = new FollowUp(null, true);
  }

  static FollowUp run(
      Context context,
      Network network,
      BooleanSupplier stopped,
      java.util.function.LongConsumer estimate) {
    OperationBreadcrumbs.record(Phase.CLOUD_SYNC, Result.STARTED);
    long started = SystemClock.elapsedRealtime();
    SharedPreferences preferences = state(context);
    if (preferences.contains("failureReason") || preferences.getBoolean("publishingCatalog", false))
      preferences
          .edit()
          .remove("failureReason")
          .remove("publicationStarted")
          .putBoolean("publishingCatalog", false)
          .apply();
    SyncStep step = SyncStep.START;
    preferences.edit().remove("syncStep").remove(E2SourceVolumes.SINCE).apply();
    Batch batch = null;
    int total = 0;
    try (E2Photos e2 = new E2Photos(context, network)) {
      if (stopped.getAsBoolean()) {
        publish(preferences, JobState.Kind.PAUSED, 0, 0, 0, false);
        return FollowUp.NONE;
      }
      if (!e2.settings.configured() || !E2Settings.hasMediaAccess(context)) {
        publish(preferences, JobState.Kind.AUTH_REQUIRED, 0, 0, 0, false);
        return FollowUp.NONE;
      }
      if (!E2SyncJob.fullMediaConsent(context)) {
        preferences
            .edit()
            .putString("failureReason", "写真・動画のバックアップ範囲の確認が必要です。一時停止してから再開してください")
            .apply();
        publish(preferences, JobState.Kind.AUTH_REQUIRED, 0, 0, 0, false);
        return FollowUp.NONE;
      }
      String bucket = preferences.getString("destination", "");
      if (bucket.isEmpty() || !bucket.equals(E2Settings.configuredBucket(context))) {
        publish(preferences, JobState.Kind.AUTH_REQUIRED, 0, 0, 0, false);
        return FollowUp.NONE;
      }
      // A sweep can settle only the media state observed before opening the cursor.
      E2SourceVolumes volumes = new E2SourceVolumes(context);
      String media = mediaStamp(context, bucket);
      String settledMedia = preferences.getString(SETTLED_MEDIA, "");
      String settledInventory = preferences.getString(SETTLED_INVENTORY, "");
      List<Candidate> photos = null;
      String inventory = null;
      boolean reconciled = false;
      if (media != null
          && preferences.getStringSet(E2SourceVolumes.DEFERRED, Set.of()).isEmpty()
          && !settledMedia.isEmpty()
          && !settledInventory.isEmpty()
          && snapshot(context, false).kind == JobState.Kind.COMPLETE
          && !E2Cleanup.enabled(context, bucket)) {
        E2Cleanup.reconcile(context, e2.settings.records, bucket, stopped);
        reconciled = true;
        boolean sameMedia = media.equals(settledMedia);
        boolean sameInventory = false;
        if (!sameMedia) {
          // A volume generation also changes for rows outside the backup's file formats.
          photos = candidates(context, volumes, stopped);
          requireRunning(stopped);
          inventory = batchIdentity(bucket, photos);
          sameInventory =
              !volumes.incompleteIndex()
                  && settledInventory.equals(inventory)
                  && media.equals(mediaStamp(context, bucket));
        }
        if ((sameMedia || sameInventory) && !e2.catalogPending(bucket)) {
          synchronized (E2Settings.DESTINATION_LOCK) {
            requireDestination(context, bucket, stopped);
            if (!E2Cleanup.enabled(context, bucket)) {
              if (!sameMedia && !preferences.edit().putString(SETTLED_MEDIA, media).commit())
                throw new IOException("同期の進捗を保存できません");
              return FollowUp.CLEAR_RETRY;
            }
          }
        }
      }

      if (!bucket.equals(e2.settings.configuration().getString("bucket"))) {
        publish(preferences, JobState.Kind.AUTH_REQUIRED, 0, 0, 0, false);
        return FollowUp.NONE;
      }
      SharedPreferences.Editor start = preferences.edit();
      clearSettled(start);
      start.apply();
      publish(preferences, JobState.Kind.RUNNING, 0, 0, 0, false);
      step = SyncStep.CONNECTION;
      e2.settings.archive(bucket).checkConnection();
      step = SyncStep.INVENTORY;
      if (!reconciled) E2Cleanup.reconcile(context, e2.settings.records, bucket, stopped);
      if (photos == null) {
        photos = candidates(context, volumes, stopped);
        requireRunning(stopped);
        inventory = batchIdentity(bucket, photos);
      }
      var sources = volumes.inventory(preferences, photos);
      // An interrupted sweep must also commit its verified receipts. No cleanup is
      // allowed with a missing source, even when the publication succeeds.
      SourcePublication publishReceipts =
          continuing -> E2CatalogSync.finish(context, e2, bucket, stopped, null, continuing);
      if (!sources.newlyMissing().isEmpty()) {
        step = SyncStep.SOURCE_WAIT;
        return waitForSource(
            context,
            preferences,
            bucket,
            stopped,
            volumes,
            sources.missing(),
            sources.newlyMissing(),
            null,
            0,
            publishReceipts);
      }
      boolean deferred = !sources.missing().isEmpty();
      if (deferred && photos.removeIf(photo -> sources.missing().contains(photo.volume())))
        inventory = batchIdentity(bucket, photos);
      synchronized (E2Settings.DESTINATION_LOCK) {
        requireDestination(context, bucket, stopped);
        if (!preferences
            .edit()
            .putStringSet(E2SourceVolumes.BATCH, sources.active())
            .putStringSet(E2SourceVolumes.DEFERRED, sources.missing())
            .commit()) throw new IOException("原本の接続状態を記録できません");
      }
      total = photos.size();
      batch = Batch.restore(preferences, bucket, photos, inventory);
      OriginalSource originals = photo -> PhotoRepository.original(context, photo.photo());
      step = SyncStep.VALIDATE;
      var checking =
          new RecentTransfers(bucket, new HashSet<>(), 0, -1, SystemClock.elapsedRealtime());
      currentRate = checking;
      batch.validateFallback(preferences, photos, originals, stopped, checking);
      currentRate = null;
      int readyBefore = batch.ready;
      int slots = parallelism(context);
      RecentTransfers recent =
          remainingTransfers(e2.settings.records, photos, batch.processed(), bucket, stopped);
      if (estimate != null && recent.jobBytes() > 0) estimate.accept(recent.jobBytes());
      recent.resume(batch.resumeIdentity, batch.processed());
      recent.checkPrevious(preferences, batch.processed());
      step = SyncStep.TRANSFER;
      long transferStarted = SystemClock.elapsedRealtime();
      long admissionDeadline = recent.startBatch(transferStarted, slots);
      Log.i(
          "LoupeE2Flow",
          "transfer start="
              + batch.processed()
              + " total="
              + total
              + " slots="
              + slots
              + " prep_ms="
              + (transferStarted - started));
      currentRate = recent;
      publish(preferences, JobState.Kind.RUNNING, batch.ready, total, batch.failed, true);
      transferBatch(
          preferences,
          photos,
          batch,
          stopped,
          () -> SystemClock.elapsedRealtime() < admissionDeadline,
          context.getCacheDir()::getUsableSpace,
          photo -> transfer(context, e2, photo, bucket, originals, stopped, recent),
          slots,
          context,
          bucket,
          recent,
          volumes);
      currentRate = null;

      requireDestination(context, bucket, stopped);
      if (batch.interruptedVolume != null) {
        step = SyncStep.SOURCE_WAIT;
        Set<String> missing = new HashSet<>(sources.missing());
        missing.add(batch.interruptedVolume);
        return waitForSource(
            context,
            preferences,
            bucket,
            stopped,
            volumes,
            missing,
            Set.of(batch.interruptedVolume),
            batch,
            total,
            publishReceipts);
      }
      boolean unfinished = batch.processed() < total;
      boolean resume = batch.shouldContinue(total, readyBefore);
      Log.i(
          "LoupeE2Flow",
          "transfer ready="
              + batch.ready
              + " total="
              + total
              + " failed="
              + batch.failed
              + " new="
              + (batch.ready - readyBefore)
              + " elapsed_ms="
              + (SystemClock.elapsedRealtime() - transferStarted));
      step = SyncStep.SAVE;
      // A slow or interrupted catalog must not lose the verified transfer prefix.
      if (unfinished) checkpoint(context, preferences, batch, bucket, stopped);
      step = SyncStep.CATALOG_AFTER;
      E2Cleanup.Plan cleanup =
          unfinished || batch.lowSpace || deferred
              ? null
              : E2Cleanup.plan(context, e2, photos, bucket, stopped);
      long catalogStart = SystemClock.elapsedRealtime();
      boolean catalogFailed = E2CatalogSync.finish(context, e2, bucket, stopped, cleanup, resume);
      long catalogElapsed = SystemClock.elapsedRealtime() - catalogStart;
      step = SyncStep.SAVE;
      boolean emptyOnly =
          !deferred
              && !catalogFailed
              && !preferences.getBoolean("catalogWaiting", false)
              && media != null
              && onlyEmptyFailures(
                  batch,
                  photos,
                  bucket,
                  e2.settings.records::verifiedKeys,
                  originals,
                  photo -> requireCurrentRevision(context, photo),
                  stopped)
              && media.equals(mediaStamp(context, bucket));
      // Missing row generations still require the fallback byte check on future sweeps.
      boolean settle =
          !deferred
              && !catalogFailed
              && !unfinished
              && batch.failed == 0
              && cleanup == null
              && media != null
              && photos.stream().allMatch(photo -> photo.generation() > 0)
              && media.equals(mediaStamp(context, bucket));
      synchronized (E2Settings.DESTINATION_LOCK) {
        requireDestination(context, bucket, stopped);
        SharedPreferences.Editor editor = preferences.edit();
        // Resume the remaining candidates before retrying originals that could not be staged.
        // After reaching the end, verified receipts let the next sweep skip completed uploads.
        if (!unfinished) clearBatch(editor);
        if (settle && !E2Cleanup.enabled(context, bucket))
          editor.putString(SETTLED_MEDIA, media).putString(SETTLED_INVENTORY, inventory);
        if (batch.lowSpace) editor.putString("failureReason", E2Archive.LOW_SPACE_MESSAGE);
        if (!editor.commit()) throw new IOException("同期の進捗を保存できません");
      }
      if (catalogFailed
          && E2Archive.LOW_SPACE_MESSAGE.equals(preferences.getString("failureReason", "")))
        resume = false;
      JobState.Kind kind = resultKind(batch, resume, catalogFailed, unfinished);
      if (batch.lowSpace) step = SyncStep.LOW_SPACE;
      else if (catalogFailed) step = SyncStep.CATALOG_FAILED;
      else if (unfinished) step = SyncStep.INCOMPLETE;
      else if (emptyOnly) step = SyncStep.EMPTY_SOURCE;
      else if (batch.failed != 0) step = SyncStep.ITEM_FAILED;
      else if (deferred) {
        kind = JobState.Kind.PAUSED;
        step = SyncStep.SOURCE_DEFERRED;
      } else step = SyncStep.DONE;
      preferences.edit().putString("syncStep", step.name()).apply();
      publish(preferences, kind, batch.reportedReady, total, batch.reportedFailed, true);
      Log.i(
          "LoupeE2Flow",
          "batch state="
              + kind.name()
              + " step="
              + step.name()
              + " ready="
              + batch.ready
              + " failed="
              + batch.failed
              + " total="
              + total
              + " elapsed_ms="
              + (SystemClock.elapsedRealtime() - started));
      if (resume) {
        recent.remember(inventory, catalogElapsed);
        return new FollowUp(bucket, false);
      }
      return emptyOnly || (kind == JobState.Kind.COMPLETE && !E2Cleanup.enabled(context, bucket))
          ? FollowUp.CLEAR_RETRY
          : FollowUp.NONE;
    } catch (Exception e) {
      Log.w(
          "LoupeE2Flow",
          "batch stopped phase=" + step.name() + " reason=" + E2SyncDiagnostics.reason(e));
      preferences.edit().putString("syncStep", step.name()).apply();
      if (!stopped.getAsBoolean()
          && !Thread.currentThread().isInterrupted()
          && ((batch != null && batch.lowSpace) || E2Archive.isLowSpace(e)))
        reportLowSpace(preferences);
      publishInterruption(
          preferences,
          step,
          batch,
          total,
          stopped.getAsBoolean() || Thread.currentThread().isInterrupted());
      return FollowUp.NONE;
    } finally {
      currentRate = null;
    }
  }

  static void publishInterruption(
      SharedPreferences preferences, SyncStep step, Batch batch, int total, boolean stopped) {
    // Until validation succeeds the restored cursor is historical, even for a normal upload.
    boolean known = batch != null && step != SyncStep.VALIDATE;
    publish(
        preferences,
        stopped ? JobState.Kind.PAUSED : failureKind(known ? batch : null),
        known ? batch.reportedReady : 0,
        known ? total : 0,
        known ? batch.reportedFailed : 0,
        known);
  }

  interface SourcePublication {
    void finish(boolean continuing) throws Exception;
  }

  static FollowUp waitForSource(
      Context context,
      SharedPreferences prefs,
      String bucket,
      BooleanSupplier stopped,
      E2SourceVolumes volumes,
      Set<String> missing,
      Set<String> newlyMissing,
      Batch batch,
      int total,
      SourcePublication publication)
      throws Exception {
    long started = SystemClock.elapsedRealtime();
    // A source may disappear between two sweeps, before this one's cursor exists.
    boolean known = batch != null || bucket.equals(prefs.getString("lastCountBucket", ""));
    int ready = batch != null ? batch.ready : prefs.getInt("lastReady", 0);
    int failed = batch != null ? batch.failed : prefs.getInt("lastFailed", 0);
    if (batch == null) total = prefs.getInt("lastTotal", 0);
    synchronized (E2Settings.DESTINATION_LOCK) {
      requireDestination(context, bucket, stopped);
      var edit =
          prefs
              .edit()
              .putStringSet(E2SourceVolumes.DEFERRED, missing)
              .putString("syncStep", SyncStep.SOURCE_WAIT.name())
              .putLong(E2SourceVolumes.SINCE, started);
      E2SourceVolumes.rememberDisconnect(prefs, edit, known, ready, total, failed);
      if (batch != null) batch.save(edit);
      if (!edit.commit()) throw new IOException("同期の進捗を保存できません");
      publish(prefs, JobState.Kind.RUNNING, ready, total, failed, known);
    }
    Log.i(
        "LoupeE2Flow",
        "transfer source_wait ready=" + ready + " total=" + total + " failed=" + failed);
    boolean back = volumes.await(newlyMissing, stopped);
    requireDestination(context, bucket, stopped);
    publication.finish(back);
    synchronized (E2Settings.DESTINATION_LOCK) {
      requireDestination(context, bucket, stopped);
      var edit =
          prefs
              .edit()
              .remove(E2SourceVolumes.SINCE)
              .putString(
                  "syncStep", back ? SyncStep.INCOMPLETE.name() : SyncStep.SOURCE_WAIT.name());
      if (back) {
        var stillMissing = new HashSet<>(missing);
        stillMissing.removeAll(newlyMissing);
        var expected = new HashSet<>(prefs.getStringSet(E2SourceVolumes.BATCH, Set.of()));
        expected.addAll(newlyMissing);
        edit.putStringSet(E2SourceVolumes.DEFERRED, stillMissing)
            .putStringSet(E2SourceVolumes.BATCH, expected);
      }
      if (!edit.commit()) throw new IOException("同期の進捗を保存できません");
      publish(
          prefs, back ? JobState.Kind.WAITING : JobState.Kind.PAUSED, ready, total, failed, known);
    }
    Log.i(
        "LoupeE2Flow",
        "transfer source_returned="
            + back
            + " elapsed_ms="
            + (SystemClock.elapsedRealtime() - started));
    return back ? new FollowUp(bucket, false) : FollowUp.NONE;
  }

  static void reportLowSpace(SharedPreferences preferences) {
    preferences.edit().putString("failureReason", E2Archive.LOW_SPACE_MESSAGE).apply();
  }

  static JobState.Kind resultKind(
      Batch batch, boolean resume, boolean catalogFailed, boolean unfinished) {
    if (resume) return JobState.Kind.WAITING;
    if (catalogFailed || unfinished || batch.failed != 0) return failureKind(batch);
    return JobState.Kind.COMPLETE;
  }

  private static JobState.Kind failureKind(Batch batch) {
    return batch != null && batch.reportedReady > 0 ? JobState.Kind.PARTIAL : JobState.Kind.FAILED;
  }

  // Older checkpoints store only counts. Reconstruct the missing set from current receipts,
  // including the saved prefix, before changing the retry policy for the whole sweep.
  static boolean onlyEmptyFailures(
      Batch batch,
      List<Candidate> photos,
      String bucket,
      Supplier<Set<String>> verifiedKeys,
      OriginalSource originals,
      RevisionCheck revisions,
      BooleanSupplier stopped) {
    if (batch.failed <= 0
        || batch.lowSpace
        || batch.processed() != photos.size()
        || batch.reportedFailed != batch.failed
        || batch.reportedReady != batch.ready) return false;
    try {
      requireRunning(stopped);
      Set<String> verified = verifiedKeys.get();
      int empty = 0;
      for (int i = 0; i < photos.size(); i++) {
        if (i % 64 == 0) requireRunning(stopped);
        Candidate photo = photos.get(i);
        if (photo.generation() <= 0) return false;
        if (verified.contains(key(photo, bucket, Long.toString(photo.generation())))) continue;
        if (photo.photo().size != 0 || ++empty > batch.failed) return false;
        requireRunning(stopped);
        revisions.check(photo);
        try (InputStream in = originals.open(photo)) {
          if (in.read() != -1) return false;
        }
        requireRunning(stopped);
        revisions.check(photo);
      }
      requireRunning(stopped);
      return empty == batch.failed;
    } catch (IOException | RuntimeException unavailable) {
      return false;
    }
  }

  static void transferBatch(
      SharedPreferences preferences,
      List<Candidate> photos,
      Batch batch,
      BooleanSupplier stopped,
      BooleanSupplier mayAdmit,
      LongSupplier usableSpace,
      Function<Candidate, Transfer> transfer)
      throws Exception {
    transferBatch(
        preferences,
        photos,
        batch,
        stopped,
        mayAdmit,
        usableSpace,
        transfer,
        TRANSFERS,
        null,
        null,
        null);
  }

  private static void checkpoint(
      Context context,
      SharedPreferences preferences,
      Batch batch,
      String bucket,
      BooleanSupplier stopped)
      throws IOException {
    synchronized (E2Settings.DESTINATION_LOCK) {
      requireDestination(context, bucket, stopped);
      SharedPreferences.Editor editor = preferences.edit();
      batch.save(editor);
      if (!editor.commit()) throw new IOException("同期の進捗を保存できません");
    }
  }

  static void transferBatch(
      SharedPreferences preferences,
      List<Candidate> photos,
      Batch batch,
      BooleanSupplier stopped,
      BooleanSupplier mayAdmit,
      LongSupplier usableSpace,
      Function<Candidate, Transfer> transfer,
      int slots,
      Context context,
      String bucket,
      RecentTransfers recent)
      throws Exception {
    transferBatch(
        preferences,
        photos,
        batch,
        stopped,
        mayAdmit,
        usableSpace,
        transfer,
        slots,
        context,
        bucket,
        recent,
        null);
  }

  static void transferBatch(
      SharedPreferences preferences,
      List<Candidate> photos,
      Batch batch,
      BooleanSupplier stopped,
      BooleanSupplier mayAdmit,
      LongSupplier usableSpace,
      Function<Candidate, Transfer> transfer,
      int slots,
      Context context,
      String bucket,
      RecentTransfers recent,
      E2SourceVolumes volumes)
      throws Exception {
    if (batch.processed() >= photos.size() || stopped.getAsBoolean()) return;
    long checkpointAt = SystemClock.elapsedRealtime();
    int savedPrefix = batch.processed();
    DiagnosticExecutor transfers = new DiagnosticExecutor("E2AutoSync.transfer", slots);
    ExecutorCompletionService<Transfer> completions = new ExecutorCompletionService<>(transfers);
    Map<Future<Transfer>, Integer> inFlight = new HashMap<>();
    Map<Integer, Transfer> completed = new HashMap<>();
    int start = batch.processed();
    int next = start;
    try {
      while (!stopped.getAsBoolean()) {
        // An expired startup budget still allows the first candidate. When refilling the second
        // and later slots, reserve space for all outstanding staged files.
        while (next < photos.size()
            && inFlight.size() < slots
            && !stopped.getAsBoolean()
            && (next == start || mayAdmit.getAsBoolean())
            && (inFlight.isEmpty()
                || canStageTogether(
                    usableSpace.getAsLong(),
                    photos,
                    inFlight.values(),
                    photos.get(next).photo().size))) {
          Candidate photo = photos.get(next);
          inFlight.put(completions.submit(() -> transfer.apply(photo)), next++);
          if (recent != null && next == photos.size()) recent.allAdmitted = true;
        }
        if (inFlight.isEmpty()) break;
        Future<Transfer> finished = completions.poll(250, TimeUnit.MILLISECONDS);
        if (finished == null) continue;
        if (stopped.getAsBoolean()) break;
        int index = inFlight.remove(finished);
        Transfer outcome = finished.get();
        if (outcome.ready()
            && photos.get(index).generation() <= 0
            && outcome.fallbackHash() == null) outcome = new Transfer(false, null);
        if (!outcome.ready()
            && !outcome.lowSpace()
            && volumes != null
            && volumes.disconnected(photos.get(index), stopped)) {
          // Never advance or count a disconnected row. Receipts beyond this gap are reusable.
          batch.interruptedVolume = photos.get(index).volume();
          break;
        }
        if (stopped.getAsBoolean()) break;
        batch.lowSpace |= outcome.lowSpace();
        if (outcome.ready()) batch.reportedReady++;
        else batch.reportedFailed++;
        completed.put(index, outcome);
        // Actual completions free slots immediately. Only the uninterrupted prefix can advance the
        // durable checkpoint, which also hashes fallback identities in candidate order.
        for (Transfer prefix; (prefix = completed.remove(batch.processed())) != null; ) {
          if (photos.get(batch.processed()).generation() <= 0)
            batch.extendFallback(prefix.fallbackHash());
          if (prefix.ready()) batch.ready++;
          else batch.failed++;
        }
        if (context != null
            && batch.processed() > savedPrefix
            && batch.processed() < photos.size()
            && SystemClock.elapsedRealtime() - checkpointAt >= 30_000
            && !stopped.getAsBoolean()) {
          checkpoint(context, preferences, batch, bucket, stopped);
          savedPrefix = batch.processed();
          checkpointAt = SystemClock.elapsedRealtime();
          Log.i(
              "LoupeE2Flow",
              "checkpoint ready="
                  + batch.ready
                  + " failed="
                  + batch.failed
                  + " total="
                  + photos.size());
        }
        publish(
            preferences,
            JobState.Kind.RUNNING,
            batch.reportedReady,
            photos.size(),
            batch.reportedFailed,
            true);
      }
    } finally {
      stopTransfers(transfers);
    }
  }

  private static boolean canStageTogether(
      long usable, List<Candidate> photos, Iterable<Integer> inFlight, long next) {
    if (next <= 0 || next > E2Archive.ORIGINAL_LIMIT) return false;
    long required = next;
    for (int index : inFlight) {
      long size = photos.get(index).photo().size;
      if (size <= 0 || size > E2Archive.ORIGINAL_LIMIT || size > Long.MAX_VALUE - required)
        return false;
      required += size;
    }
    return E2Archive.hasTemporarySpace(usable, required);
  }

  static String batchIdentity(String bucket, List<Candidate> photos) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    identityField(digest, bucket);
    for (Candidate candidate : photos) {
      PhotoRepository.Photo photo = candidate.photo();
      identityField(digest, photo.uri.toString());
      identityField(digest, candidate.volume());
      identityField(digest, candidate.version());
      identityField(digest, candidate.generation());
      identityField(digest, photo.name);
      identityField(digest, photo.folder);
      identityField(digest, photo.size);
      identityField(digest, photo.modified);
      identityField(digest, photo.taken);
      identityField(digest, photo.added);
    }
    return Base64.getEncoder().encodeToString(digest.digest());
  }

  private static void identityField(MessageDigest digest, String value) {
    byte[] field = value.getBytes(StandardCharsets.UTF_8);
    identityField(digest, field.length);
    digest.update(field);
  }

  private static void identityField(MessageDigest digest, long value) {
    for (int shift = 56; shift >= 0; shift -= 8) digest.update((byte) (value >>> shift));
  }

  static String mediaStamp(Context context, String bucket) {
    try {
      List<String> volumes = new ArrayList<>(MediaStore.getExternalVolumeNames(context));
      if (volumes.isEmpty()) return null;
      Collections.sort(volumes);
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      identityField(digest, bucket);
      identityField(digest, android.os.Environment.isExternalStorageManager() ? 1 : 0);
      String[] patterns = mediaPatterns();
      identityField(digest, patterns.length);
      for (String pattern : patterns) identityField(digest, pattern);
      for (String volume : volumes) {
        String version = MediaStore.getVersion(context, volume);
        long generation = MediaStore.getGeneration(context, volume);
        if (version == null || version.isEmpty() || generation < 0) return null;
        identityField(digest, volume);
        identityField(digest, version);
        identityField(digest, generation);
      }
      return Base64.getEncoder().encodeToString(digest.digest());
    } catch (NoSuchAlgorithmException | RuntimeException unavailable) {
      return null;
    }
  }

  private static String[] mediaPatterns() {
    return Stream.concat(
            Arrays.stream(RawFormats.patterns()), Arrays.stream(VideoFormats.patterns()))
        .toArray(String[]::new);
  }

  private static String matchingNames(String[] patterns) {
    return "("
        + String.join(
            " OR ",
            Collections.nCopies(patterns.length, MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?"))
        + ")";
  }

  // A mounted card may remain absent from the combined media index for several seconds.
  static boolean hasIndexedSource(Context context, String volume) {
    String[] patterns = mediaPatterns();
    var args = new android.os.Bundle();
    args.putString(
        android.content.ContentResolver.QUERY_ARG_SQL_SELECTION,
        MediaStore.MediaColumns.VOLUME_NAME + " = ? AND " + matchingNames(patterns));
    String[] values = new String[patterns.length + 1];
    values[0] = volume;
    System.arraycopy(patterns, 0, values, 1, patterns.length);
    args.putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, values);
    args.putInt(android.content.ContentResolver.QUERY_ARG_LIMIT, 1);
    try (Cursor rows =
        context
            .getContentResolver()
            .query(MediaStore.Files.getContentUri("external"), new String[] {"_id"}, args, null)) {
      return rows != null && rows.moveToFirst();
    } catch (RuntimeException unavailable) {
      return false;
    }
  }

  /** Keeps MediaStore identities separate from unrelated document-tree and Amazon rows. */
  static List<Candidate> candidates(Context context) throws Exception {
    // Standalone counts have no deferred state. A partial view cannot be authoritative.
    return candidates(context, null, () -> false);
  }

  private static List<Candidate> candidates(
      Context context, E2SourceVolumes volumes, BooleanSupplier stopped) throws Exception {
    if (!E2Settings.hasPhotoAccess(context)) throw new SecurityException("オリジナルへのアクセスが必要です");
    Uri files = MediaStore.Files.getContentUri("external");
    String[] columns = {
      "_id",
      "_display_name",
      "relative_path",
      "_size",
      "date_modified",
      "datetaken",
      "date_added",
      MediaStore.MediaColumns.GENERATION_MODIFIED,
      MediaStore.MediaColumns.VOLUME_NAME
    };
    String[] patterns = mediaPatterns();
    String where = matchingNames(patterns);
    List<Candidate> photos = new ArrayList<>();
    java.util.Map<String, String> versions = new java.util.HashMap<>();
    try (Cursor rows =
        context
            .getContentResolver()
            .query(
                files,
                columns,
                where,
                patterns,
                MediaStore.MediaColumns._ID
                    + " ASC, "
                    + MediaStore.MediaColumns.VOLUME_NAME
                    + " ASC")) {
      if (rows == null) throw new IOException("写真を取得できません");
      while (rows.moveToNext() && !Thread.currentThread().isInterrupted()) {
        if (rows.isNull(1) || rows.isNull(2)) throw new IOException("写真の情報を取得できません");
        PhotoRepository.Photo photo =
            new PhotoRepository.Photo(
                ContentUris.withAppendedId(files, rows.getLong(0)),
                rows.getString(1),
                rows.getString(2),
                rows.getLong(3),
                rows.getLong(4),
                rows.getLong(5),
                SyncPolicy.secondsToMillis(rows.getLong(6)),
                0);
        String volume = rows.getString(8);
        if (volume == null || volume.isEmpty()) throw new IOException("写真の保存先を取得できません");
        String version = versions.get(volume);
        if (version == null) {
          if (volumes != null) {
            version =
                volumes.indexedVersion(
                    volume, () -> MediaStore.getVersion(context, volume), stopped);
            if (version == null) continue;
          } else {
            version = MediaStore.getVersion(context, volume);
            if (version == null || version.isEmpty()) throw new IOException("写真の変更履歴を取得できません");
          }
          versions.put(volume, version);
        }
        photos.add(new Candidate(photo, volume, version, rows.getLong(7)));
      }
    }
    return photos;
  }

  private static Transfer transfer(
      Context context,
      E2Photos e2,
      Candidate candidate,
      String bucket,
      OriginalSource originals,
      BooleanSupplier stopped,
      RecentTransfers recent) {
    BooleanSupplier cancelled =
        () -> stopped.getAsBoolean() || Thread.currentThread().isInterrupted();
    String fallbackHash = null;
    try {
      requireRunning(cancelled);
      requireCurrentRevision(context, candidate);
      if (candidate.generation() <= 0)
        fallbackHash = readFallback(candidate, originals, cancelled, recent);
      saveIfNeeded(e2, candidate, bucket, fallbackHash, cancelled, recent);
      return new Transfer(true, fallbackHash);
    } catch (Exception e) {
      if (!cancelled.getAsBoolean()) E2SyncDiagnostics.itemFailure(context, e, candidate.photo());
      return new Transfer(false, fallbackHash, E2Archive.isLowSpace(e));
    } finally {
      recent.finished(candidate);
    }
  }

  private static void requireRunning(BooleanSupplier stopped) throws IOException {
    if (stopped.getAsBoolean() || Thread.currentThread().isInterrupted())
      throw new IOException("同期を中断しました");
  }

  private static String readFallback(
      Candidate candidate,
      OriginalSource originals,
      BooleanSupplier stopped,
      RecentTransfers recent)
      throws Exception {
    requireRunning(stopped);
    long size = candidate.photo().size;
    if (size <= 0 || size > E2Archive.ORIGINAL_LIMIT) throw new IOException("オリジナルのサイズが対応範囲外です");
    E2UploadProgress progress =
        recent == null ? null : recent.observe(candidate, SystemClock.elapsedRealtime());
    if (progress != null) progress.fingerprint();
    try (InputStream input = originals.open(candidate)) {
      String hash = E2Archive.readHash(input, null, size, progress);
      requireRunning(stopped);
      return hash;
    }
  }

  private static void stopTransfers(DiagnosticExecutor transfers) {
    transfers.shutdownNow();
    // Keep the sweep active until workers release the current staged file.
    boolean interrupted = Thread.interrupted();
    try {
      while (!transfers.isTerminated()) {
        try {
          transfers.awaitTermination(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          interrupted = true;
        }
      }
    } finally {
      if (interrupted) Thread.currentThread().interrupt();
    }
  }

  static void saveIfNeeded(
      E2Photos e2,
      Candidate candidate,
      String bucket,
      String fallbackHash,
      BooleanSupplier stopped,
      RecentTransfers recent)
      throws Exception {
    PhotoRepository.Photo photo = candidate.photo();
    if (photo.size > E2Archive.ORIGINAL_LIMIT) throw new IOException("オリジナルのサイズが対応範囲外です");
    String revision = fallbackHash == null ? Long.toString(candidate.generation()) : fallbackHash;
    String key = key(candidate, bucket, revision);
    JSONObject record = e2.settings.records.get(key);
    boolean verified = record != null && "verified".equals(record.optString("state"));
    if (!verified && !stopped.getAsBoolean()) {
      if (recent != null && photo.size > 0) recent.beginUpload(SystemClock.elapsedRealtime());
      E2UploadProgress progress =
          recent == null || photo.size <= 0
              ? null
              : recent.observe(candidate, SystemClock.elapsedRealtime());
      long putMs = e2.saveIndexed(candidate, key, bucket, fallbackHash, progress);
      if (recent != null)
        recent.verified(photo.size, putMs, SystemClock.elapsedRealtime(), progress);
    }
    requireRunning(stopped);
  }

  static void requireDestination(Context context, String bucket, BooleanSupplier stopped)
      throws IOException {
    if (stopped.getAsBoolean()
        || Thread.currentThread().isInterrupted()
        || !E2SyncJob.enabled(context)
        || !E2SyncJob.fullMediaConsent(context)
        || !E2Settings.hasMediaAccess(context)
        || !bucket.equals(state(context).getString("destination", ""))
        || !bucket.equals(E2Settings.configuredBucket(context)))
      throw new IOException("同期を中断したか、保存先が変わりました");
  }

  static String key(Candidate candidate, String bucket, String revision) throws IOException {
    PhotoRepository.Photo photo = candidate.photo();
    return PhotoKeyDigest.sha256(
            "e2-auto\n"
                + bucket
                + "\n"
                + photo.uri
                + "\n"
                + ArchiveStore.key(photo)
                + "\n"
                + candidate.volume()
                + "\n"
                + candidate.version()
                + "\n"
                + revision)
        .substring(0, 32);
  }

  static void requireCurrentRevision(Context context, Candidate candidate) throws IOException {
    PhotoRepository.Photo photo = candidate.photo();
    String[] fields = {
      MediaStore.MediaColumns.DISPLAY_NAME,
      MediaStore.MediaColumns.RELATIVE_PATH,
      MediaStore.MediaColumns.SIZE,
      MediaStore.MediaColumns.DATE_MODIFIED,
      MediaStore.MediaColumns.GENERATION_MODIFIED,
      MediaStore.MediaColumns.VOLUME_NAME
    };
    try (Cursor row = context.getContentResolver().query(photo.uri, fields, null, null, null)) {
      if (row == null
          || !row.moveToFirst()
          || !photo.name.equals(row.getString(0))
          || !photo.folder.equals(row.getString(1))
          || photo.size != row.getLong(2)
          || photo.modified != row.getLong(3)
          || candidate.generation() != row.getLong(4)
          || !candidate.volume().equals(row.getString(5))
          || !candidate.version().equals(MediaStore.getVersion(context, candidate.volume())))
        throw new IOException("オリジナルが変わりました。次回の同期で確認します");
    }
  }

  static void publish(
      SharedPreferences prefs,
      JobState.Kind kind,
      int ready,
      int total,
      int failed,
      boolean known) {
    switch (kind) {
      case COMPLETE -> OperationBreadcrumbs.record(Phase.CLOUD_SYNC, Result.SUCCEEDED);
      case PAUSED -> OperationBreadcrumbs.record(Phase.CLOUD_SYNC, Result.CANCELLED);
      case AUTH_REQUIRED -> OperationBreadcrumbs.record(Phase.CLOUD_SYNC, Result.UNAVAILABLE);
      case FAILED -> OperationBreadcrumbs.failure(Phase.CLOUD_SYNC, Result.FAILED);
      case PARTIAL -> OperationBreadcrumbs.failure(Phase.CLOUD_SYNC, Result.PARTIAL);
      default -> {}
    }
    SharedPreferences.Editor edit =
        JobState.write(prefs.edit(), "", kind, System.currentTimeMillis())
            .putBoolean("CountsKnown", known)
            .putInt("ready", ready)
            .putInt("total", total)
            .putInt("failed", failed);
    String destination = prefs.getString("destination", "");
    if (known && !destination.isEmpty()) {
      // A review may span several jobs. Keep the previous count until new transfers or
      // the final result. This display flag never authorizes skipping an original.
      boolean reviewing =
          (kind == JobState.Kind.RUNNING || (long) ready + failed < total)
              && rechecking(prefs, destination) != null;
      edit.putBoolean("batchReviewing", reviewing);
      if (!reviewing)
        edit.putString("lastCountBucket", destination)
            .putInt("lastReady", ready)
            .putInt("lastTotal", total)
            .putInt("lastFailed", failed);
    }
    edit.apply();
  }
}
