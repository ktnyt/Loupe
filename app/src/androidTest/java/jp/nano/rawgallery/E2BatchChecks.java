package jp.nano.rawgallery;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * Exercises the bounded transfer loop and durable cursor without accessing media or the network.
 */
final class E2BatchChecks {
  private static final LongSupplier ENOUGH_SPACE = () -> Long.MAX_VALUE;

  static String run(Context context) throws Exception {
    String name = "e2-batch-check-" + UUID.randomUUID();
    SharedPreferences preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE);
    try {
      E2SourceVolumeChecks.run(preferences);
      check(preferences.edit().clear().commit(), "Clear volume test fixtures");
      E2AutoSync.Candidate first = candidate(1, 11);
      E2AutoSync.Candidate second = candidate(2, 12);
      E2AutoSync.Candidate third = candidate(3, 13);
      List<E2AutoSync.Candidate> candidates = List.of(first, second, third);
      int total = candidates.size();
      String identity = E2AutoSync.batchIdentity("fixture", candidates);
      E2AutoSync.Batch batch = new E2AutoSync.Batch(preferences, identity, total);
      CountDownLatch expired = new CountDownLatch(1);
      List<E2AutoSync.Candidate> attempted = Collections.synchronizedList(new ArrayList<>());
      E2AutoSync.transferBatch(
          preferences,
          candidates,
          batch,
          () -> false,
          () -> {
            // Wait for the running transfer to exhaust the admission budget.
            await(expired);
            return false;
          },
          ENOUGH_SPACE,
          candidate -> {
            attempted.add(candidate);
            expired.countDown();
            return new E2AutoSync.Transfer(true, null);
          });
      check(
          attempted.equals(List.of(first)) && batch.ready == 1 && batch.failed == 0,
          "The first batch must finish its admitted transfer and leave the tail");
      check(batch.shouldContinue(total, 0), "Progress should request a continuation");
      SharedPreferences.Editor saved = preferences.edit();
      batch.save(saved);
      check(saved.commit(), "Could not persist the verified prefix");

      String drift = E2AutoSync.batchIdentity("fixture", List.of(candidate(1, 21), second, third));
      check(
          new E2AutoSync.Batch(preferences, drift, total).processed() == 0,
          "A changed MediaStore generation must invalidate the cursor");
      String otherDestination = E2AutoSync.batchIdentity("other", candidates);
      check(
          new E2AutoSync.Batch(preferences, otherDestination, total).processed() == 0,
          "Another destination must start from the beginning");

      E2AutoSync.Batch resumed = new E2AutoSync.Batch(preferences, identity, total);
      E2AutoSync.transferBatch(
          preferences,
          candidates,
          resumed,
          () -> false,
          () -> true,
          ENOUGH_SPACE,
          candidate -> {
            attempted.add(candidate);
            return new E2AutoSync.Transfer(true, null);
          });
      check(
          attempted.size() == total
              && attempted.containsAll(candidates)
              && resumed.ready == total
              && resumed.failed == 0,
          "The second batch must continue from the durable prefix");
      check(!resumed.shouldContinue(total, 1), "A complete sweep needs no continuation");

      E2AutoSync.Batch failed = new E2AutoSync.Batch(preferences, identity, total);
      E2AutoSync.transferBatch(
          preferences,
          candidates,
          failed,
          () -> false,
          () -> false,
          ENOUGH_SPACE,
          candidate -> new E2AutoSync.Transfer(false, null));
      check(
          failed.ready == 1 && failed.failed == 1 && !failed.shouldContinue(total, 1),
          "Failure alone must not trigger a rapid retry");
      transferEstimates();
      verifyDelayedRetry();
      chargingBackup(preferences);
      E2AutoSync.Batch warmedUp = new E2AutoSync.Batch(preferences, identity, total);
      AtomicInteger admittedAfterDeadline = new AtomicInteger();
      E2AutoSync.transferBatch(
          preferences,
          candidates,
          warmedUp,
          () -> false,
          () -> false,
          ENOUGH_SPACE,
          candidate -> {
            check(
                candidate.equals(second),
                "The expired batch must still resume at the next candidate");
            admittedAfterDeadline.incrementAndGet();
            return new E2AutoSync.Transfer(true, null);
          });
      check(
          admittedAfterDeadline.get() == 1
              && warmedUp.ready == 2
              && warmedUp.shouldContinue(total, 1),
          "An expired startup budget must still admit one candidate");
      E2AutoSync.transferBatch(
          preferences,
          candidates,
          warmedUp,
          () -> true,
          () -> false,
          ENOUGH_SPACE,
          candidate -> {
            throw new AssertionError("Cancellation must prevent the first admission");
          });
      check(!warmedUp.shouldContinue(total, 2), "No progress must not trigger a retry");

      SharedPreferences.Editor cleared = preferences.edit();
      E2AutoSync.clearBatch(cleared);
      check(
          cleared.commit()
              && !preferences.contains("batchTotal")
              && new E2AutoSync.Batch(preferences, identity, total).processed() == 0,
          "Reset must discard the old cursor");
      appendedPhotos(preferences);
      emptyOriginals(preferences);
      fallback(preferences);
      outOfOrder(preferences);
      lowSpace(preferences);
      oversizedStagingDoesNotBlockLaterOriginals(preferences);
      return "PASS e2-batches: drain, resume, metadata/content drift, provider failure, warm-up, "
          + "zero progress, reset, slot refill, parallel ordering and interruption, low-space resume";
    } finally {
      context.deleteSharedPreferences(name);
    }
  }

  private static E2AutoSync.Batch restore(
      SharedPreferences preferences, String bucket, List<E2AutoSync.Candidate> photos)
      throws Exception {
    return E2AutoSync.Batch.restore(
        preferences, bucket, photos, E2AutoSync.batchIdentity(bucket, photos));
  }

  private static void appendedPhotos(SharedPreferences preferences) throws Exception {
    var first = candidate(1, 11);
    var second = candidate(2, 12);
    var third = candidate(3, 13);
    var fourth = candidate(4, 14);
    var fifth = candidate(5, 15);
    var photos = List.of(first, second, third, fourth);
    var extended = List.of(first, second, third, fourth, fifth);
    var initial = restore(preferences, "fixture", photos);
    check(initial.processed() == 0, "A new inventory must start at the first original");
    initial.ready = 1;
    initial.failed = 1;
    var saved = preferences.edit();
    initial.save(saved);
    check(saved.commit(), "Save the incomplete inventory");
    check(
        restore(preferences, "fixture", photos).processed() == 2, "Resume an unchanged inventory");

    for (var changed :
        List.of(
            List.of(candidate(1, 21), second, third, fourth, fifth),
            List.of(first, second, third, candidate(4, 24), fifth),
            List.of(first, second, fifth, third, fourth),
            List.of(first, second, third))) {
      check(
          restore(preferences, "fixture", changed).processed() == 0,
          "Changes anywhere in the old inventory must reset the cursor: " + changed);
    }
    check(
        restore(preferences, "other", extended).processed() == 0,
        "An append must not carry progress to another bucket");

    var resumed = restore(preferences, "fixture", extended);
    check(
        resumed.ready == 1 && resumed.failed == 1 && resumed.reportedFailed == 1,
        "Appending must preserve both successes and failures");
    var previous = new E2AutoSync.RecentTransfers("fixture", Set.of(), 500, 0, 0);
    previous.verified(250, 300, 1000);
    previous.verified(250, 400, 2000);
    previous.remember(initial.identity, 0);
    var current = new E2AutoSync.RecentTransfers("fixture", Set.of(), 750, 0, 2000);
    current.resume(resumed.resumeIdentity, resumed.processed());
    check(
        current.estimate(2000).remainingSeconds() == 3,
        "An append must reuse the old rate with the new remaining bytes");

    E2AutoSync.transferBatch(
        preferences,
        extended,
        resumed,
        () -> false,
        () -> false,
        ENOUGH_SPACE,
        photo -> {
          check(photo.equals(third), "Resume at the first unchecked original");
          return new E2AutoSync.Transfer(true, null);
        });
    var updated = preferences.edit();
    resumed.save(updated);
    check(updated.commit(), "Save progress against the extended inventory");
    var more = List.of(first, second, third, fourth, fifth, candidate(6, 16));
    var next = restore(preferences, "fixture", more);
    check(
        next.ready == 2 && next.failed == 1 && next.resumeIdentity.equals(resumed.identity),
        "The next batch must use the extended inventory and its new cursor");

    for (int invalid : new int[] {-1, 3, 4, 7}) {
      check(preferences.edit().putInt("batchTotal", invalid).commit(), "Set invalid total");
      check(
          restore(preferences, "fixture", more).processed() == 0,
          "An invalid saved total must prevent append resume: " + invalid);
    }
    check(preferences.edit().remove("batchTotal").commit(), "Simulate a legacy checkpoint");
    check(
        restore(preferences, "fixture", more).processed() == 0,
        "A legacy checkpoint cannot prove the previous inventory size after an append");
    check(
        restore(preferences, "fixture", extended).processed() == 3,
        "An exact inventory match must still accept a legacy checkpoint");
  }

  private static void longUploads() {
    long now = android.os.SystemClock.elapsedRealtime();
    var first = candidate(7, 17, 534_000_000);
    var second = candidate(8, 18, 895_000_000);
    var active =
        new E2AutoSync.RecentTransfers(
            "fixture",
            new java.util.HashSet<>(List.of(first, second)),
            1_429_000_000,
            0,
            now - 80000);
    active.verified(300_000_000, 3200, now - 50000);
    active.verified(300_000_000, 3200, now - 20000);
    var a = active.observe(first, now - 6_000);
    var b = active.observe(second, now);
    a.bytesRead(100_000_000);
    var reading = active.estimate(now);
    check(
        reading.uploads().size() == 1
            && reading.uploads().get(0).stage() == E2UploadProgress.Stage.READING
            && reading.remainingSeconds() < 0,
        "Hide fast items and stale rates before network progress");
    a.bytesRead(first.photo().size);
    check(
        a.timing(android.os.SystemClock.elapsedRealtime()).isEmpty(),
        "A partial trace must not invent timing data");
    a.startBytes(first.photo().size);
    a.bytesRead(120_000_000);
    var sending = active.estimate(now);
    check(
        sending.previous()
            && sending.remainingSeconds() == 143
            && sending.uploads().get(0).stage() == E2UploadProgress.Stage.SENDING,
        "Keep last verified estimate only during moving bytes");
    var idle = active.estimate(now + 12000);
    check(
        idle.remainingSeconds() < 0
            && idle.uploads().size() == 2
            && idle.uploads().get(0).idleSeconds() >= 10,
        "Idle upload must show age instead of stale speed");
    a.bytesRead(first.photo().size);
    check(
        active.estimate(now).uploads().get(0).stage() == E2UploadProgress.Stage.WAITING
            && active.jobBytes() == 1_429_000_000L,
        "Sending all the bytes must not confirm an original");
    var version = a.verifying();
    check(
        active.estimate(now).uploads().get(0).stage() == E2UploadProgress.Stage.VERIFYING,
        "Check the uploaded version");
    version.startBytes(first.photo().size);
    version.bytesRead(50_000_000);
    check(
        active.estimate(now).uploads().get(0).stage() == E2UploadProgress.Stage.CHECKING_BYTES,
        "Read-back progress must not appear to be another upload");
    version.bytesRead(first.photo().size);
    long completedAt = android.os.SystemClock.elapsedRealtime();
    String timing = a.timing(completedAt);
    check(
        timing.matches(
            " stage_ms=[0-9]+ prepare_ms=[0-9]+ write_ms=[0-9]+ response_ms=[0-9]+ verify_ms=[0-9]+"),
        "An upload must retain start and end markers across verification");
    check(a.timing(completedAt - 100_000).isEmpty(), "Invalid time order must not be reported");
    active.finished(first);
    check(
        active.jobBytes() == 895_000_000
            && active.estimate(now + 6000).uploads().get(0).total() == 895_000_000,
        "Do not carry byte counts across concurrent originals");
    active.finished(second);
    check(active.estimate(now + 6000).uploads().isEmpty(), "No stale progress on exit");

    var fallback = candidate(9, 0, 86_000_000);
    var checking = active.observe(fallback, now - 4000);
    checking.fingerprint();
    checking.bytesRead(fallback.photo().size);
    var staged = active.observe(fallback, now);
    var duringStaging = active.estimate(now + 1200).uploads();
    check(
        staged == checking
            && duringStaging.size() == 1
            && duringStaging.get(0).stage() == E2UploadProgress.Stage.READING
            && duringStaging.get(0).bytes() == 0
            && duringStaging.get(0).idleSeconds() == 1,
        "Content check and staging share one visibility timer but not stage progress");
    active.finished(fallback);

    // With 80s of transfers and a 90s catalog save, time alone must not add a second save.
    var boundary =
        new E2AutoSync.RecentTransfers(
            "fixture", new java.util.HashSet<>(), 800_000_000, 0, now - 55_000);
    boundary.startBatch(now - 55_000, 2);
    boundary.verified(175_000_000, 3000, now - 30_000);
    boundary.verified(175_000_000, 3000, now - 20_000);
    var original = boundary.estimate(now - 20_000);
    long last = original.measuredAt() - 905_000;
    var moving = boundary.observe(first, now - 19_000);
    moving.startBytes(first.photo().size);
    moving.bytesRead(1);
    var previous = boundary.estimate(now);
    check(
        previous.previous()
            && original.remainingSeconds() == 80
            && original.syncSeconds(last, 90_000, original.measuredAt()) == 170
            && previous.syncSeconds(last, 90_000, original.measuredAt() + 20_000) == 170,
        "Reusing a verified sample must not move the admission boundary");
    check(
        previous.syncSeconds(last, 90_000, last + 3_600_001) == -1,
        "Expired catalog measurements must not contribute to remaining time");
  }

  private static void transferEstimates() throws Exception {
    longUploads();
    var first = candidate(1, 11);
    var second = candidate(2, 12);
    var unknown = candidate(3, 13, 0);
    var fallback = candidate(4, 0);
    var failed = candidate(5, 15);
    var receipt = candidate(6, 16);
    var verified = java.util.Set.of(E2AutoSync.key(receipt, "fixture", "16"));
    var items = List.of(first, unknown, second, fallback, failed, receipt);
    var recent = E2AutoSync.remainingTransfers(verified, items, 0, "fixture", () -> false);
    long start = recent.started;
    check(recent.jobBytes() < 0, "Android must never receive partial upload bytes");
    check(recent.estimate(start + 2000).remainingSeconds() < 0, "No samples cannot yield an ETA");
    recent.finished(unknown);
    recent.finished(receipt);
    recent.verified(250, 300, start + 1000);
    recent.finished(first);
    check(recent.estimate(start + 2000).remainingSeconds() < 0, "Wait for two verified uploads");
    recent.verified(250, 400, start + 2000);
    var rate = recent.estimate(start + 2000);
    check(
        rate.partial() && rate.bytesPerSecond() == 250 && rate.remainingSeconds() == 2,
        "An unknown size or fallback must not suppress the ETA or consume another file's bytes");
    recent.finished(fallback);
    var afterUnknown = recent.estimate(start + 2000);
    check(
        !afterUnknown.partial() && afterUnknown.remainingSeconds() == 2,
        "Do not exclude completed unknown originals from the remaining estimate");
    recent.finished(failed);
    check(recent.estimate(start + 2000).remainingSeconds() == 1, "Exclude failed transfers");
    check(recent.estimate(start + 17001).remainingSeconds() < 0, "Stale samples must expire");
    recent.finished(second);
    check(recent.estimate(start + 17002).remainingSeconds() < 0, "Never show a final time");

    var longRun =
        new E2AutoSync.RecentTransfers("fixture", new java.util.HashSet<>(), 360000000000L, 0, 0);
    longRun.verified(20_000_000, 3000, 4000);
    longRun.verified(20_000_000, 2800, 6000);
    check(longRun.estimate(6000).remainingSeconds() < 0, "Do not extrapolate hours from startup");
    longRun.verified(260_000_000, 22000, 30000);
    check(
        longRun.estimate(30000).remainingSeconds() == 36000
            && longRun.estimate(38000).remainingSeconds() == 36000,
        "An idle UI tick must not change throughput");
    longRun.remember("same", 90_000);
    var resumed =
        new E2AutoSync.RecentTransfers(
            "fixture", new java.util.HashSet<>(), 90000000000L, 0, 122_000);
    resumed.resume("same", 1);
    check(
        resumed.estimate(122_000).remainingSeconds() == 9000,
        "Reuse throughput across catalog work but not the old remaining bytes");
    resumed.verified(700_000_000, 40000, 190000);
    check(
        resumed.estimate(190000).remainingSeconds() == 9000,
        "Use the longer history, not just the last minute");
    resumed.remember("same", 0);
    var changed =
        new E2AutoSync.RecentTransfers(
            "fixture", new java.util.HashSet<>(), 90000000000L, 0, 191000);
    changed.resume("changed", 100);
    check(changed.estimate(191000).remainingSeconds() < 0, "Never mix different inventories");
    long at = 4_000_000;
    check(
        E2CatalogSync.estimatedSyncSeconds(900, at, 90_000, at, 120, 120, false) == 990
            && E2CatalogSync.estimatedSyncSeconds(1800, at, 90_000, at, 120, 120, false) == 1980
            && E2CatalogSync.estimatedSyncSeconds(900, at, 90_000, at + 70_000, 120, 120, false)
                == 1080
            && E2CatalogSync.estimatedSyncSeconds(10, at, 90_000, at + 200_000, 120, 120, false)
                == 100
            && E2CatalogSync.estimatedSyncSeconds(10, at, 90_000, at + 900_000, 120, 40, false)
                == 100
            && E2CatalogSync.estimatedSyncSeconds(40, at, 90_000, at + 900_000, 120, 40, false)
                == 130
            && E2CatalogSync.estimatedSyncSeconds(41, at, 90_000, at + 900_000, 120, 40, false)
                == 221
            && E2CatalogSync.estimatedSyncSeconds(2070, at, 90_000, at + 901_000, 240, 150, false)
                == 2340
            && E2CatalogSync.estimatedSyncSeconds(10, at, 90_000, at + 900_000, 120, 0, true) == 100
            && E2CatalogSync.estimatedSyncSeconds(10, at, 90_000, at + 900_000, 120, 0, false)
                == 190
            && E2CatalogSync.estimatedSyncSeconds(10, at, 90_000, at + 3600_001, 120, 120, false)
                < 0
            && E2CatalogSync.estimatedSyncSeconds(120, at, 90_000, at - 1, 120, 120, false) < 0
            && E2CatalogSync.estimatedSyncSeconds(120, at, 0, at, 120, 120, false) < 0,
        "Budget intermediate and final publications only with usable measurements");
    var known =
        E2AutoSync.remainingTransfers(
            verified, List.of(first, second, receipt), 1, "fixture", () -> false);
    check(known.jobBytes() == 250, "Count only unverified originals after the cursor");
    known.verified(250, 200, known.started + 1000);
    known.verified(250, 300, known.started + 2000);
    known.finished(second);
    check(
        known.estimate(known.started + 2000).remainingSeconds() < 0, "A drained sweep has no ETA");
  }

  private static void chargingBackup(SharedPreferences prefs) throws Exception {
    var items = List.of(candidate(1, 1), candidate(2, 2), candidate(3, 3), candidate(4, 4));
    var batch = new E2AutoSync.Batch(prefs, "four", items.size());
    var recent =
        new E2AutoSync.RecentTransfers("fixture", new java.util.HashSet<>(), 1_000_000, 0, 0);
    var started = new CountDownLatch(4);
    E2AutoSync.transferBatch(
        prefs,
        items,
        batch,
        () -> false,
        () -> true,
        ENOUGH_SPACE,
        photo -> {
          started.countDown();
          await(started);
          return new E2AutoSync.Transfer(true, null);
        },
        4,
        null,
        null,
        recent);
    check(
        recent.estimate(250_000).allAdmitted(),
        "The last in-flight group needs just one publication");
    check(
        batch.ready == 4 && batch.processed() == 4, "Expected four concurrent verified transfers");
    boolean resume = batch.shouldContinue(5, 0);
    check(
        E2AutoSync.resultKind(batch, resume, true, true) == JobState.Kind.WAITING
            && E2AutoSync.resultKind(batch, false, true, false) == JobState.Kind.PARTIAL
            && E2AutoSync.resultKind(batch, false, false, false) == JobState.Kind.COMPLETE,
        "Catalog failures must preserve a continuation and must prevent final success");
    long now = E2CatalogSync.PUBLISH_INTERVAL_MS + 100;
    check(
        !E2CatalogSync.due(now - 1, now, true)
            && E2CatalogSync.due(now - 1, now, false)
            && E2CatalogSync.due(100, now, true)
            && E2CatalogSync.due(now + 1, now, true)
            && E2CatalogSync.due(0, now, true),
        "Limit intermediate attempts only");
  }

  private static void verifyDelayedRetry() {
    long continuation = E2SyncJob.nextDelayMillis(JobState.Kind.WAITING, "fixture");
    long retry = E2SyncJob.nextDelayMillis(JobState.Kind.PARTIAL, null);
    check(
        continuation > 0
            && retry > continuation
            && E2SyncJob.nextDelayMillis(JobState.Kind.PARTIAL, "fixture") == retry
            && E2SyncJob.nextDelayMillis(JobState.Kind.COMPLETE, null) < 0,
        "Partial backup must use a delayed retry, and completion must stop retries");
  }

  private static void emptyOriginals(SharedPreferences preferences) throws Exception {
    var first = candidate(10, 1, 0);
    var second = candidate(11, 2, 0);
    var saved = candidate(12, 3);
    var photos = List.of(first, second, saved);
    String identity = E2AutoSync.batchIdentity("fixture", photos);
    // Simulate the old app's checkpoint with no per-item failure information.
    check(
        preferences
            .edit()
            .putString("batchIdentity", identity)
            .putInt("batchReady", 0)
            .putInt("batchFailed", 2)
            .commit(),
        "Could not save legacy failures");
    var batch = new E2AutoSync.Batch(preferences, identity, photos.size());
    E2AutoSync.transferBatch(
        preferences,
        photos,
        batch,
        () -> false,
        () -> true,
        ENOUGH_SPACE,
        photo -> {
          check(photo == saved, "A legacy checkpoint must resume at the tail");
          return new E2AutoSync.Transfer(true, null);
        });
    String savedKey = E2AutoSync.key(saved, "fixture", "3");
    String firstKey = E2AutoSync.key(first, "fixture", "1");
    Set<String> verified = Set.of(savedKey);
    var checked = new ArrayList<E2AutoSync.Candidate>();
    E2AutoSync.OriginalSource empty = photo -> new ByteArrayInputStream(new byte[0]);
    check(
        E2AutoSync.onlyEmptyFailures(
                batch, photos, "fixture", () -> verified, empty, checked::add, () -> false)
            && checked.equals(List.of(first, first, second, second))
            && E2AutoSync.resultKind(batch, false, false, false) == JobState.Kind.PARTIAL,
        "Check both revisions of each missing original and keep the failure count");
    check(
        !E2AutoSync.onlyEmptyFailures(
            batch,
            photos,
            "fixture",
            () -> verified,
            photo -> new ByteArrayInputStream(new byte[] {1}),
            checked::add,
            () -> false),
        "Zero size in MediaStore must not hide nonempty bytes");
    check(
        !E2AutoSync.onlyEmptyFailures(
            batch,
            photos,
            "fixture",
            () -> verified,
            photo -> {
              throw new IOException();
            },
            checked::add,
            () -> false),
        "An inaccessible original must still be retried");
    AtomicInteger revisions = new AtomicInteger();
    check(
        !E2AutoSync.onlyEmptyFailures(
            batch,
            photos,
            "fixture",
            () -> verified,
            empty,
            photo -> {
              if (revisions.incrementAndGet() == 2) throw new IOException();
            },
            () -> false),
        "Replaced originals must invalidate the EOF observation");
    check(
        !E2AutoSync.onlyEmptyFailures(
            batch, photos, "fixture", () -> Set.of(), empty, checked::add, () -> false),
        "A missing nonempty receipt must preserve retries");
    check(
        !E2AutoSync.onlyEmptyFailures(
            batch,
            photos,
            "fixture",
            () -> Set.of(firstKey, savedKey),
            empty,
            checked::add,
            () -> false),
        "The number of missing receipts must match the failure count");
    check(
        !E2AutoSync.onlyEmptyFailures(
            batch,
            List.of(candidate(10, 0, 0), second, saved),
            "fixture",
            () -> verified,
            empty,
            checked::add,
            () -> false),
        "A missing generation must preserve retries");
    check(
        !E2AutoSync.onlyEmptyFailures(
            batch, photos, "fixture", () -> verified, empty, checked::add, () -> true),
        "An interrupted scan must preserve retries");
    var allFailed = new E2AutoSync.Batch(preferences, "empty", 2);
    allFailed.failed = allFailed.reportedFailed = 2;
    check(
        E2AutoSync.onlyEmptyFailures(
                allFailed,
                List.of(first, second),
                "fixture",
                () -> Set.of(),
                empty,
                checked::add,
                () -> false)
            && E2AutoSync.resultKind(allFailed, false, false, false) == JobState.Kind.FAILED,
        "A sweep with only empty originals must stay failed");
    check(
        !E2AutoSync.onlyEmptyFailures(
            allFailed, photos, "fixture", () -> verified, empty, checked::add, () -> false),
        "An incomplete sweep must keep its continuation");
    batch.lowSpace = true;
    check(
        !E2AutoSync.onlyEmptyFailures(
            batch, photos, "fixture", () -> verified, empty, checked::add, () -> false),
        "Low space must preserve retries");
    for (JobState.Kind kind : List.of(JobState.Kind.PARTIAL, JobState.Kind.FAILED)) {
      var clear = E2AutoSync.FollowUp.CLEAR_RETRY;
      check(
          E2SyncJob.mayClearRetry(kind, clear, true, true)
              && !E2SyncJob.mayClearRetry(kind, clear, false, true)
              && !E2SyncJob.mayClearRetry(kind, clear, true, false)
              && !E2SyncJob.mayClearRetry(kind, E2AutoSync.FollowUp.NONE, true, true),
          "Only confirmed empty failures with observation and recovery can skip the retry");
    }
    var reset = preferences.edit();
    E2AutoSync.clearBatch(reset);
    check(reset.commit(), "Could not reset empty original fixture");
  }

  private static void fallback(SharedPreferences preferences) throws Exception {
    E2AutoSync.Candidate fallback = candidate(1, 0);
    List<E2AutoSync.Candidate> photos = List.of(fallback, candidate(2, 11), candidate(3, 0));
    String identity = E2AutoSync.batchIdentity("fixture", photos);
    byte[] original = new byte[250];
    byte[] changed = original.clone();
    changed[0] = 7;
    String originalHash =
        E2Archive.readHash(new ByteArrayInputStream(original), null, original.length);
    E2AutoSync.Batch prior = new E2AutoSync.Batch(preferences, identity, photos.size());
    E2AutoSync.transferBatch(
        preferences,
        photos,
        prior,
        () -> false,
        () -> false,
        ENOUGH_SPACE,
        candidate -> new E2AutoSync.Transfer(true, originalHash));
    SharedPreferences.Editor editor = preferences.edit();
    prior.save(editor);
    check(editor.commit(), "Could not persist the fallback content identity");

    E2AutoSync.Batch same = new E2AutoSync.Batch(preferences, identity, photos.size());
    var observing =
        new E2AutoSync.RecentTransfers(
            "fixture", new java.util.HashSet<>(), 0, -1, android.os.SystemClock.elapsedRealtime());
    same.validateFallback(
        preferences,
        photos,
        candidate -> {
          check(
              candidate.equals(fallback),
              "Only the processed fallback prefix should open originals");
          return new ByteArrayInputStream(original) {
            @Override
            public synchronized int read(byte[] data, int offset, int length) {
              var observed = observing.estimate(android.os.SystemClock.elapsedRealtime() + 6000);
              check(
                  observed.uploads().size() == 1 && observed.remainingSeconds() < 0,
                  "Show only the active fallback check");
              var item = observed.uploads().get(0);
              check(
                  item.bytes() == pos
                      && item.stage()
                          == (pos == original.length
                              ? E2UploadProgress.Stage.LOOKUP
                              : E2UploadProgress.Stage.FINGERPRINT),
                  "Fallback content checks report bytes separately from upload and verification");
              return super.read(data, offset, Math.min(50, length));
            }
          };
        },
        () -> false,
        observing);
    check(
        observing.estimate(android.os.SystemClock.elapsedRealtime() + 6000).uploads().isEmpty(),
        "Remove progress after validating the prefix");
    check(same.ready == 1, "Identical fallback bytes should keep the cursor");
    var extended = new ArrayList<>(photos);
    extended.add(candidate(4, 14));
    var drift = restore(preferences, "fixture", extended);
    check(drift.processed() == 1, "An append must still validate the saved fallback bytes");
    drift.validateFallback(
        preferences, extended, candidate -> new ByteArrayInputStream(changed), () -> false);
    check(
        drift.processed() == 0, "Changed bytes with identical metadata must invalidate the prefix");
    E2AutoSync.Batch unavailable = new E2AutoSync.Batch(preferences, identity, photos.size());
    unavailable.validateFallback(
        preferences,
        photos,
        candidate -> {
          throw new IOException("Synthetic unavailable original");
        },
        () -> false);
    check(unavailable.processed() == 0, "Unreadable bytes cannot match an acknowledged fallback");
    E2AutoSync.Batch denied = new E2AutoSync.Batch(preferences, identity, photos.size());
    denied.validateFallback(
        preferences,
        photos,
        candidate -> {
          throw new SecurityException("Synthetic denied original");
        },
        () -> false);
    check(
        denied.processed() == 0,
        "A provider access error must invalidate an acknowledged fallback");

    AtomicBoolean stopped = new AtomicBoolean();
    try {
      new E2AutoSync.Batch(preferences, identity, photos.size())
          .validateFallback(
              preferences,
              photos,
              candidate -> {
                stopped.set(true);
                throw new SecurityException("Synthetic stop while opening original");
              },
              stopped::get);
      throw new AssertionError("A stop during provider failure must halt resume validation");
    } catch (IOException expected) {
      check(stopped.get(), "Resume validation should stop when requested");
    }

    E2AutoSync.transferBatch(
        preferences,
        photos,
        unavailable,
        () -> false,
        () -> false,
        ENOUGH_SPACE,
        candidate -> new E2AutoSync.Transfer(true, null));
    check(
        unavailable.ready == 0 && unavailable.failed == 1,
        "Missing fallback hash cannot produce a ready result");
    SharedPreferences.Editor failed = preferences.edit();
    unavailable.save(failed);
    check(failed.commit(), "Could not persist the unavailable-original marker");
    E2AutoSync.Batch resumed = new E2AutoSync.Batch(preferences, identity, photos.size());
    resumed.validateFallback(
        preferences,
        photos,
        candidate -> {
          throw new UnsupportedOperationException("Synthetic provider cannot open original");
        },
        () -> false);
    E2AutoSync.transferBatch(
        preferences,
        photos,
        resumed,
        () -> false,
        () -> false,
        ENOUGH_SPACE,
        candidate -> {
          check(
              candidate.equals(photos.get(1)),
              "The transfer should continue beyond the known failure");
          return new E2AutoSync.Transfer(true, null);
        });
    check(
        resumed.ready == 1 && resumed.failed == 1,
        "Keep the failed result while later rows progress");
  }

  private static void outOfOrder(SharedPreferences preferences) throws Exception {
    E2AutoSync.Candidate first = candidate(1, 0);
    E2AutoSync.Candidate second = candidate(2, 0);
    E2AutoSync.Candidate third = candidate(3, 0);
    List<E2AutoSync.Candidate> photos = List.of(first, second, third, candidate(4, 11));
    String identity = E2AutoSync.batchIdentity("parallel", photos);
    byte[] firstBytes = new byte[(int) first.photo().size];
    byte[] secondBytes = new byte[(int) second.photo().size];
    byte[] thirdBytes = new byte[(int) third.photo().size];
    firstBytes[0] = 1;
    secondBytes[0] = 2;
    thirdBytes[0] = 3;
    String firstHash =
        E2Archive.readHash(new ByteArrayInputStream(firstBytes), null, firstBytes.length);
    String secondHash =
        E2Archive.readHash(new ByteArrayInputStream(secondBytes), null, secondBytes.length);
    String thirdHash =
        E2Archive.readHash(new ByteArrayInputStream(thirdBytes), null, thirdBytes.length);
    CountDownLatch thirdStartedBeforeStop = new CountDownLatch(1);
    E2AutoSync.Batch interrupted = new E2AutoSync.Batch(preferences, identity, photos.size());
    AtomicBoolean stopped = new AtomicBoolean();
    AtomicInteger permits = new AtomicInteger(2);
    E2AutoSync.transferBatch(
        preferences,
        photos,
        interrupted,
        stopped::get,
        () -> permits.getAndDecrement() > 0,
        ENOUGH_SPACE,
        candidate -> {
          if (candidate.equals(first)) {
            await(thirdStartedBeforeStop);
            return new E2AutoSync.Transfer(true, firstHash);
          }
          if (candidate.equals(second)) return new E2AutoSync.Transfer(true, secondHash);
          check(
              candidate.equals(third),
              "The deadline must leave the fourth candidate for another batch");
          stopped.set(true);
          thirdStartedBeforeStop.countDown();
          return new E2AutoSync.Transfer(true, thirdHash);
        });
    check(
        stopped.get() && interrupted.processed() == 0,
        "Interrupting after a refill must not checkpoint past the pending first candidate");
    check(
        interrupted.reportedReady == 1 && interrupted.reportedFailed == 0,
        "The completed second transfer must still be reportable at interruption");
    SharedPreferences.Editor interruptedCheckpoint = preferences.edit();
    interrupted.save(interruptedCheckpoint);
    check(interruptedCheckpoint.commit(), "Could not persist the interrupted checkpoint");

    E2AutoSync.Batch resumed = new E2AutoSync.Batch(preferences, identity, photos.size());
    check(resumed.processed() == 0, "Resuming must retry the entire interrupted prefix");
    CountDownLatch firstStarted = new CountDownLatch(1);
    CountDownLatch thirdStarted = new CountDownLatch(1);
    AtomicInteger active = new AtomicInteger();
    AtomicInteger peak = new AtomicInteger();
    permits.set(2);
    E2AutoSync.transferBatch(
        preferences,
        photos,
        resumed,
        () -> false,
        () -> permits.getAndDecrement() > 0,
        ENOUGH_SPACE,
        candidate -> {
          peak.accumulateAndGet(active.incrementAndGet(), Math::max);
          try {
            if (candidate.equals(first)) {
              firstStarted.countDown();
              await(thirdStarted);
              return new E2AutoSync.Transfer(false, firstHash);
            }
            if (candidate.equals(second)) {
              await(firstStarted);
              return new E2AutoSync.Transfer(true, secondHash);
            }
            check(
                candidate.equals(third),
                "The deadline must leave the fourth candidate for another batch");
            check(
                preferences.getInt("ready", 0) == 1 && resumed.processed() == 0,
                "Refill must follow reported completion while the checkpoint still waits for the first candidate");
            thirdStarted.countDown();
            return new E2AutoSync.Transfer(true, thirdHash);
          } finally {
            active.decrementAndGet();
          }
        });
    check(
        peak.get() == 2 && active.get() == 0,
        "Transfers must fill at most two slots and drain them");
    check(
        resumed.ready == 2 && resumed.failed == 1,
        "Each of the three outcomes must be counted exactly once");
    SharedPreferences.Editor editor = preferences.edit();
    resumed.save(editor);
    check(editor.commit(), "Parallel checkpoint must persist");
    E2AutoSync.Batch restored = new E2AutoSync.Batch(preferences, identity, photos.size());
    restored.validateFallback(
        preferences,
        photos,
        candidate -> {
          if (candidate.equals(first)) return new ByteArrayInputStream(firstBytes);
          if (candidate.equals(second)) return new ByteArrayInputStream(secondBytes);
          check(candidate.equals(third), "Validate only the saved fallback prefix");
          return new ByteArrayInputStream(thirdBytes);
        },
        () -> false);
    check(
        restored.ready == 2 && restored.failed == 1,
        "Reverse completion must preserve fallback hashes in candidate order");
  }

  private static void lowSpace(SharedPreferences preferences) throws Exception {
    E2AutoSync.Candidate first = candidate(1, 11);
    E2AutoSync.Candidate second = candidate(2, 12);
    List<E2AutoSync.Candidate> photos = List.of(first, second);
    String identity = E2AutoSync.batchIdentity("low-space", photos);
    E2AutoSync.Batch batch = new E2AutoSync.Batch(preferences, identity, photos.size());
    check(preferences.edit().putInt("ready", 0).commit(), "Reset previous test progress");
    E2AutoSync.transferBatch(
        preferences,
        photos,
        batch,
        () -> false,
        () -> true,
        () -> E2Archive.STORAGE_RESERVE + 350,
        candidate -> {
          if (candidate.equals(second))
            check(preferences.getInt("ready", 0) == 1, "Wait until the first stage has been freed");
          return new E2AutoSync.Transfer(true, null);
        });
    check(batch.ready == 2, "Both originals must still fit one at a time");
  }

  private static void oversizedStagingDoesNotBlockLaterOriginals(SharedPreferences preferences)
      throws Exception {
    Uri videoUri = Uri.parse("content://media/external/file/1");
    PhotoRepository.Photo video =
        new PhotoRepository.Photo(videoUri, "older.mp4", "Pictures/Fixture/", 800, 100, 0);
    List<E2AutoSync.Candidate> candidates =
        List.of(
            new E2AutoSync.Candidate(video, "external_primary", "fixture-version", 11),
            candidate(2, 12),
            candidate(3, 13));
    String identity = E2AutoSync.batchIdentity("low-space-resume", candidates);
    LongSupplier usableSpace = () -> E2Archive.STORAGE_RESERVE + 450;
    List<E2AutoSync.Candidate> attempted = new ArrayList<>();
    java.util.function.Function<E2AutoSync.Candidate, E2AutoSync.Transfer> stage =
        candidate -> {
          attempted.add(candidate);
          boolean fits =
              E2Archive.hasTemporarySpace(usableSpace.getAsLong(), candidate.photo().size);
          return new E2AutoSync.Transfer(fits, null, !fits);
        };
    int total = candidates.size();
    E2AutoSync.Batch withinBudget = new E2AutoSync.Batch(preferences, identity, total);
    E2AutoSync.transferBatch(
        preferences, candidates, withinBudget, () -> false, () -> true, usableSpace, stage);
    check(
        attempted.equals(candidates)
            && withinBudget.ready == 2
            && withinBudget.failed == 1
            && withinBudget.lowSpace
            && !withinBudget.shouldContinue(total, 0),
        "A video that cannot be staged must leave time for smaller JPEGs");

    attempted.clear();
    E2AutoSync.Batch expired = new E2AutoSync.Batch(preferences, identity, total);
    E2AutoSync.transferBatch(
        preferences, candidates, expired, () -> false, () -> false, usableSpace, stage);
    check(
        attempted.equals(List.of(candidates.get(0)))
            && expired.lowSpace
            && !expired.shouldContinue(total, 0),
        "An expired budget should leave the JPEGs for the delayed retry");
    SharedPreferences.Editor editor = preferences.edit();
    expired.save(editor);
    check(editor.commit(), "Could not persist the low-space prefix");

    E2AutoSync.Batch retried = new E2AutoSync.Batch(preferences, identity, total);
    E2AutoSync.transferBatch(
        preferences, candidates, retried, () -> false, () -> false, usableSpace, stage);
    check(
        attempted.equals(candidates.subList(0, 2))
            && retried.ready == 1
            && retried.failed == 1
            && retried.lowSpace
            && !retried.shouldContinue(total, 0),
        "The delayed retry must reach the JPEG and retain low-space protections for the sweep");
  }

  private static void await(CountDownLatch latch) {
    try {
      check(latch.await(5, TimeUnit.SECONDS), "Both transfers must be admitted concurrently");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }

  private static E2AutoSync.Candidate candidate(long id, long generation) {
    return candidate(id, generation, 250);
  }

  private static E2AutoSync.Candidate candidate(long id, long generation, long size) {
    Uri uri = Uri.parse("content://media/external/file/" + id);
    PhotoRepository.Photo photo =
        new PhotoRepository.Photo(uri, "fixture-" + id + ".jpg", "Pictures/Fixture/", size, 100, 0);
    return new E2AutoSync.Candidate(photo, "external_primary", "fixture-version", generation);
  }

  private static void check(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }
}
