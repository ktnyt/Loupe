package jp.nano.rawgallery;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import android.os.SystemClock;
import android.os.storage.StorageManager;
import android.provider.MediaStore;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Tracks removable sources separately from cloud destinations and transfer receipts. */
final class E2SourceVolumes {
  static final String BATCH = "batchSources";
  static final String DEFERRED = "deferredSources";
  static final String SINCE = "sourceWaitStarted";
  static final long GRACE_MS = 45_000;

  interface Sleep {
    void waitMillis(long ms) throws InterruptedException;
  }

  private final Supplier<Set<String>> readable;
  private final LongSupplier elapsed;
  private final Sleep delay;
  private final Predicate<String> indexed;

  E2SourceVolumes(Context context) {
    this(
        () -> mounted(context),
        SystemClock::elapsedRealtime,
        Thread::sleep,
        volume -> E2AutoSync.hasIndexedSource(context, volume));
  }

  E2SourceVolumes(
      Supplier<Set<String>> readable,
      LongSupplier elapsed,
      Sleep delay,
      Predicate<String> indexed) {
    this.indexed = indexed;
    this.readable = readable;
    this.elapsed = elapsed;
    this.delay = delay;
  }

  private static Set<String> mounted(Context context) {
    try {
      var listed = MediaStore.getExternalVolumeNames(context);
      Set<String> result = new HashSet<>();
      for (var disk : context.getSystemService(StorageManager.class).getStorageVolumes()) {
        String name = disk.getMediaStoreVolumeName();
        if (name != null
            && listed.contains(name)
            && (Environment.MEDIA_MOUNTED.equals(disk.getState())
                || Environment.MEDIA_MOUNTED_READ_ONLY.equals(disk.getState()))) result.add(name);
      }
      return result;
    } catch (RuntimeException inaccessible) {
      return Set.of();
    }
  }

  static boolean waiting(SharedPreferences prefs) {
    String step = prefs.getString("syncStep", "");
    return E2AutoSync.SyncStep.SOURCE_WAIT.name().equals(step)
        || E2AutoSync.SyncStep.SOURCE_DEFERRED.name().equals(step);
  }

  record Inventory(Set<String> active, Set<String> missing, Set<String> newlyMissing) {}

  Inventory inventory(SharedPreferences prefs, List<E2AutoSync.Candidate> photos) {
    Set<String> prior = prefs.getStringSet(DEFERRED, Set.of());
    Set<String> missing = new HashSet<>(prior);
    missing.addAll(prefs.getStringSet(BATCH, Set.of()));
    Set<String> present = new HashSet<>();
    for (var candidate : photos)
      if (!PhotoStorage.PRIMARY.equals(candidate.volume())) present.add(candidate.volume());
    missing.addAll(present);
    if (!missing.isEmpty()) present.retainAll(readable.get());
    missing.removeAll(present);
    Set<String> fresh = new HashSet<>(missing);
    fresh.removeAll(prior);
    return new Inventory(present, missing, fresh);
  }

  boolean disconnected(E2AutoSync.Candidate candidate, BooleanSupplier stopped)
      throws InterruptedException {
    if (PhotoStorage.PRIMARY.equals(candidate.volume()) || stopped.getAsBoolean()) return false;
    if (!readable.get().contains(candidate.volume())) return true;
    if (candidate.photo().size <= 0 || candidate.photo().size > E2Archive.ORIGINAL_LIMIT)
      return false;
    // A failed read can precede Android's unmount event. Each unexpected failure must
    // bound new admissions, even if an earlier item also failed on this volume.
    for (int i = 0; i < 12 && !stopped.getAsBoolean(); i++) {
      delay.waitMillis(250);
      if (!readable.get().contains(candidate.volume())) return true;
    }
    return false;
  }

  boolean await(Set<String> required, BooleanSupplier stopped) throws InterruptedException {
    long deadline = elapsed.getAsLong() + GRACE_MS;
    boolean seen = false;
    while (!stopped.getAsBoolean()) {
      long left = deadline - elapsed.getAsLong();
      if (left <= 0) return false;
      boolean available = readable.get().containsAll(required);
      if (available && seen && required.stream().allMatch(indexed))
        return elapsed.getAsLong() < deadline && !stopped.getAsBoolean();
      seen = available;
      delay.waitMillis(Math.min(1000, left));
    }
    return false;
  }
}
