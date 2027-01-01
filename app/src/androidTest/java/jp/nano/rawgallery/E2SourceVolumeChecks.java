package jp.nano.rawgallery;

import android.content.SharedPreferences;
import android.net.Uri;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongFunction;

/** Simulates a removable source disappearing during a parallel upload. */
final class E2SourceVolumeChecks {
  private static final String CARD = "1234-5678";
  private static final String PRIMARY = "external_primary";

  static void run(SharedPreferences preferences) throws Exception {
    interruptedBatch(preferences);
    delayedUnmount(preferences);
    recoveryDeadline();
    ordinaryFailures(preferences);
    inventory(preferences);
    missingVersions(preferences);
  }

  private static void missingVersions(SharedPreferences prefs) throws Exception {
    var clock = new Clock();
    var volumes =
        clock.volumes(ms -> ms < 500 || ms >= 1000 ? Set.of(PRIMARY, CARD) : Set.of(PRIMARY));
    prefs.edit().remove(E2SourceVolumes.BATCH).remove(E2SourceVolumes.DEFERRED).commit();
    check(
        volumes.indexedVersion(
                CARD,
                () -> {
                  throw new IllegalArgumentException();
                },
                () -> false)
            == null,
        "Check for removal while reading a stale cursor");
    clock.ms = 2000;
    check(
        volumes.indexedVersion(CARD, () -> "new", () -> false) == null
            && volumes.incompleteIndex()
            && volumes
                .inventory(prefs, List.of(candidate(1, PRIMARY)))
                .newlyMissing()
                .equals(Set.of(CARD)),
        "A returned card must be read again with a fresh cursor");
    var connected = clock.volumes(ms -> Set.of(PRIMARY, CARD));
    try {
      connected.indexedVersion(CARD, () -> "", () -> false);
      throw new AssertionError("Never accept an empty version on a readable card");
    } catch (java.io.IOException expected) {
      check(
          !connected.incompleteIndex(),
          "Unknown revision on a connected card must not report removal");
    }
    var removed = clock.volumes(ms -> Set.of(PRIMARY));
    check(
        removed.indexedVersion(CARD, () -> null, () -> false) == null && removed.incompleteIndex(),
        "Missing revision on detached card must hold the source");
  }

  private static void inventory(SharedPreferences preferences) {
    var clock = new Clock();
    var other = "9876-5432";
    var available = clock.volumes(ms -> Set.of(PRIMARY, other));
    var photos = List.of(candidate(1, PRIMARY), candidate(2, other));
    preferences.edit().putStringSet(E2SourceVolumes.BATCH, Set.of(CARD)).commit();
    var before = available.inventory(preferences, photos);
    check(
        before.newlyMissing().equals(Set.of(CARD)) && before.active().equals(Set.of(other)),
        "Catch removal between batches");
    preferences.edit().putStringSet(E2SourceVolumes.DEFERRED, before.missing()).commit();
    var later = available.inventory(preferences, photos);
    check(
        later.newlyMissing().isEmpty() && later.missing().contains(CARD),
        "Keep the prior source pending while accessible media progress");
    check(
        available.inventory(preferences, List.of(candidate(1, CARD))).missing().contains(CARD),
        "A stale MediaStore row alone cannot release the hold");
    var back = clock.volumes(ms -> Set.of(PRIMARY, CARD, other));
    check(
        back.inventory(preferences, photos).missing().contains(CARD),
        "Do not resume before indexing");
    check(
        back.inventory(preferences, List.of(candidate(1, CARD))).missing().isEmpty(),
        "A returned indexed source resumes the sweep");
  }

  private static void interruptedBatch(SharedPreferences preferences) throws Exception {
    List<E2AutoSync.Candidate> photos = new ArrayList<>();
    for (int i = 1; i <= 3000; i++) photos.add(candidate(i, CARD));
    String identity = E2AutoSync.batchIdentity("card", photos);
    var batch = new E2AutoSync.Batch(preferences, identity, photos.size());
    batch.ready = batch.reportedReady = 1;
    // MediaStore can still list the card just after the first failed read.
    var clock = new Clock();
    var volumes =
        clock.volumes(ms -> ms < 500 || ms >= 12_000 ? Set.of(PRIMARY, CARD) : Set.of(PRIMARY));
    AtomicInteger attempts = new AtomicInteger();
    CountDownLatch refilled = new CountDownLatch(1);
    E2AutoSync.transferBatch(
        preferences,
        photos,
        batch,
        () -> false,
        () -> true,
        () -> Long.MAX_VALUE,
        candidate -> {
          check(attempts.incrementAndGet() <= 3, "A disconnected batch must stop admitting work");
          // Let the third row finish before the second so its success sits beyond the gap.
          if (candidate.equals(photos.get(2))) return new E2AutoSync.Transfer(true, null);
          if (candidate.equals(photos.get(1))) {
            try {
              check(refilled.await(5, TimeUnit.SECONDS), "The other slot must refill");
            } catch (InterruptedException interrupted) {
              throw new AssertionError(interrupted);
            }
          } else refilled.countDown();
          return new E2AutoSync.Transfer(false, null);
        },
        2,
        null,
        null,
        null,
        volumes);
    check(
        CARD.equals(batch.interruptedVolume) && attempts.get() == 3,
        "A missing card must stop refills on the first observed failure");
    check(
        batch.ready == 1 && batch.failed == 0 && batch.reportedFailed == 0,
        "Neither the gap nor a later success may advance the saved prefix");
    var editor = preferences.edit();
    batch.save(editor);
    check(editor.commit(), "Could not save the interrupted prefix");

    check(
        volumes.await(Set.of(batch.interruptedVolume), () -> false) && clock.ms >= 12_000,
        "Wait for the original card to return after twelve seconds");
    var resumed = new E2AutoSync.Batch(preferences, identity, photos.size());
    E2AutoSync.transferBatch(
        preferences,
        photos,
        resumed,
        () -> false,
        () -> false,
        () -> Long.MAX_VALUE,
        candidate -> {
          check(candidate.equals(photos.get(1)), "Resume at the first missing original");
          return new E2AutoSync.Transfer(true, null);
        },
        2,
        null,
        null,
        null,
        volumes);
    check(resumed.ready == 2 && resumed.failed == 0, "Retain the prefix on recovery");
  }

  private static void delayedUnmount(SharedPreferences prefs) throws Exception {
    var clock = new Clock();
    var card = clock.volumes(ms -> ms < 5000 ? Set.of(PRIMARY, CARD) : Set.of(PRIMARY));
    check(
        !card.disconnected(candidate(1, CARD), () -> false),
        "A single broken original must be counted");
    var photos = new ArrayList<E2AutoSync.Candidate>();
    for (int i = 0; i < 3000; i++) photos.add(candidate(i + 2, CARD));
    var batch = new E2AutoSync.Batch(prefs, "slow-unmount", photos.size());
    var attempts = new AtomicInteger();
    E2AutoSync.transferBatch(
        prefs,
        photos,
        batch,
        () -> false,
        () -> true,
        () -> Long.MAX_VALUE,
        photo -> {
          check(
              attempts.incrementAndGet() <= 2, "Do not refill on a second failure during unmount");
          return new E2AutoSync.Transfer(false, null);
        },
        2,
        null,
        null,
        null,
        card);
    check(
        CARD.equals(batch.interruptedVolume) && batch.processed() == 0 && batch.reportedFailed == 0,
        "Late unmount notification must protect the first missing row, even after an independent error");
    check(
        card.disconnected(candidate(1, CARD, 0), () -> false),
        "Do not count stale zero sizes on an absent volume");
  }

  private static void recoveryDeadline() throws Exception {
    var clock = new Clock();
    var missing = clock.volumes(ms -> Set.of(PRIMARY));
    check(
        !missing.disconnected(candidate(1, PRIMARY), () -> false) && clock.ms == 0,
        "An internal read error must not wait for a card");
    check(
        !missing.await(Set.of(CARD), () -> false) && clock.ms == 45_000,
        "A permanently missing card must time out");

    clock.ms = 0;
    var unindexed =
        new E2SourceVolumes(
            () -> Set.of(PRIMARY, CARD), () -> clock.ms, ms -> clock.ms += ms, volume -> false);
    check(
        !unindexed.await(Set.of(CARD), () -> false) && clock.ms == 45_000,
        "Do not finish waiting when the card is still absent from the combined media index");
    clock.ms = 0;
    var swapped = clock.volumes(ms -> ms < 12_000 ? Set.of(PRIMARY) : Set.of(PRIMARY, "9876-5432"));
    check(!swapped.await(Set.of(CARD), () -> false), "A different card cannot resume this sweep");
    clock.ms = 0;
    check(
        !missing.await(Set.of(CARD), () -> clock.ms >= 1_000)
            && clock.ms >= 1_000
            && clock.ms < 5_000,
        "Stop must interrupt the wait promptly");
  }

  private static void ordinaryFailures(SharedPreferences preferences) throws Exception {
    var broken = candidate(1, CARD);
    var tooLarge = candidate(2, "9876-5432");
    var photos = List.of(broken, tooLarge, candidate(3, CARD));
    var batch = new E2AutoSync.Batch(preferences, "ordinary", photos.size());
    var clock = new Clock();
    E2AutoSync.transferBatch(
        preferences,
        photos,
        batch,
        () -> false,
        () -> true,
        () -> Long.MAX_VALUE,
        candidate ->
            new E2AutoSync.Transfer(
                candidate.equals(photos.get(2)), null, candidate.equals(tooLarge)),
        2,
        null,
        null,
        null,
        clock.volumes(ms -> Set.of(PRIMARY, CARD)));
    check(
        batch.interruptedVolume == null && batch.failed == 2 && batch.lowSpace && batch.ready == 1,
        "Count a mounted broken file and a staging failure, then continue to the next original");
  }

  private static final class Clock {
    long ms;

    E2SourceVolumes volumes(LongFunction<Set<String>> readable) {
      return new E2SourceVolumes(
          () -> readable.apply(ms),
          () -> ms,
          delay -> {
            check(delay > 0 && ms < 60_000, "Volume polling must be bounded");
            ms += delay;
          },
          volume -> true);
    }
  }

  private static E2AutoSync.Candidate candidate(int id, String volume) {
    return candidate(id, volume, 250);
  }

  private static E2AutoSync.Candidate candidate(int id, String volume, long size) {
    var uri = Uri.parse("content://media/" + volume + "/file/" + id);
    var photo = new PhotoRepository.Photo(uri, id + ".jpg", "Pictures/Fixture/", size, 100, 0);
    return new E2AutoSync.Candidate(photo, volume, "fixture-version", id);
  }

  private static void check(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }
}
