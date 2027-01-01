package jp.nano.rawgallery;

import static jp.nano.rawgallery.E2AutoSync.reportLowSpace;
import static jp.nano.rawgallery.E2AutoSync.requireDestination;
import static jp.nano.rawgallery.E2AutoSync.state;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Log;
import java.util.function.BooleanSupplier;

/** Publishes recovery records around a transfer batch and gates local cleanup on publication. */
final class E2CatalogSync {
  private E2CatalogSync() {}

  static final long PUBLISH_INTERVAL_MS = 15 * 60_000L;

  static boolean due(long last, long now, boolean continuing) {
    return !continuing || last <= 0 || now < last || now - last >= PUBLISH_INTERVAL_MS;
  }

  // A sweep publishes at transfer boundaries after the interval, and once at the end.
  // Only use timings measured for a recent, successful publication at this destination.
  static long estimatedSyncSeconds(
      long transferSeconds,
      long last,
      long duration,
      long now,
      long batchSeconds,
      long nextBoundary,
      boolean allAdmitted) {
    if (transferSeconds <= 0
        || batchSeconds <= 0
        || batchSeconds > PUBLISH_INTERVAL_MS / 1000
        || nextBoundary < 0
        || nextBoundary > batchSeconds
        || last <= 0
        || now < last
        || now - last > 4 * PUBLISH_INTERVAL_MS
        || duration <= 0
        || duration > PUBLISH_INTERVAL_MS) return -1;
    long interval = PUBLISH_INTERVAL_MS / 1000;
    // A publication can start only at the end of a batch. If that is also the
    // end of the sweep we publish once, even when the interval has already expired.
    long dueIn = Math.max(0, interval - (now - last) / 1000);
    long first =
        nextBoundary
            + ((Math.max(0, dueIn - nextBoundary) + batchSeconds - 1) / batchSeconds)
                * batchSeconds;
    long cadence = ((interval + batchSeconds - 1) / batchSeconds) * batchSeconds;
    try {
      long writes =
          allAdmitted || transferSeconds <= first ? 1 : 2 + (transferSeconds - first - 1) / cadence;
      return Math.addExact(transferSeconds, Math.multiplyExact(writes, (duration + 999) / 1000));
    } catch (ArithmeticException tooLong) {
      return -1;
    }
  }

  static void saved(
      SharedPreferences prefs, String bucket, int rows, long elapsed, boolean pending) {
    if (!bucket.equals(prefs.getString("destination", ""))) return;
    prefs
        .edit()
        .putString("catalogDestination", bucket)
        .putLong("catalogAt", System.currentTimeMillis())
        .putInt("catalogRows", rows)
        .putLong("catalogMs", elapsed)
        .remove("catalogError")
        .putBoolean("catalogWaiting", pending)
        .apply();
  }

  static boolean finish(
      Context context,
      E2Photos e2,
      String bucket,
      BooleanSupplier stopped,
      E2Cleanup.Plan cleanup,
      boolean continuing)
      throws Exception {
    requireDestination(context, bucket, stopped);
    SharedPreferences prefs = state(context);
    long last =
        bucket.equals(prefs.getString("catalogDestination", ""))
            ? prefs.getLong("catalogAt", 0)
            : 0;
    // Throttle only intermediate snapshots. Never bypass the last publication or a cleanup guard.
    if (cleanup == null && !due(last, System.currentTimeMillis(), continuing)) return false;
    // After a verified addition we already know we need a new generation. The
    // publisher itself reads and fingerprints all receipts once under its lock.
    if (!prefs.getBoolean("catalogWaiting", false)
        && !needsCatalog(e2, bucket, cleanup != null, null)) {
      prefs.edit().remove("catalogError").remove("catalogWaiting").apply();
      return false;
    }
    requireDestination(context, bucket, stopped);
    long start = SystemClock.elapsedRealtime();
    E2RecoveryCatalog.Snapshot snapshot;
    try {
      prefs
          .edit()
          .putBoolean("publishingCatalog", true)
          .putLong("publicationStarted", start)
          .apply();
      snapshot = e2.publishCatalogIfAny(bucket);
      requireDestination(context, bucket, stopped);
      long elapsed = SystemClock.elapsedRealtime() - start;
      int count = snapshot == null ? 0 : snapshot.records().size();
      if (snapshot == null) prefs.edit().remove("catalogError").remove("catalogWaiting").apply();
      Log.i("LoupeE2Flow", "catalog published rows=" + count + " elapsed_ms=" + elapsed);
    } catch (Exception failure) {
      requireDestination(context, bucket, stopped);
      long elapsed = SystemClock.elapsedRealtime() - start;
      String code = E2SyncDiagnostics.reason(failure);
      Log.w("LoupeE2Flow", "catalog failed reason=" + code + " elapsed_ms=" + elapsed);
      prefs
          .edit()
          .putString("catalogDestination", bucket)
          .putLong("catalogAt", System.currentTimeMillis())
          .putLong("catalogMs", elapsed)
          .putString("catalogError", code)
          .remove("catalogRows")
          .apply();
      if (E2Archive.isLowSpace(failure)) reportLowSpace(prefs);
      return true;
    } finally {
      prefs.edit().remove("publicationStarted").putBoolean("publishingCatalog", false).apply();
    }
    requireDestination(context, bucket, stopped);
    if (cleanup != null && snapshot != null)
      E2Cleanup.sweep(context, e2, cleanup, bucket, stopped, snapshot);
    return false;
  }

  static boolean needsCatalog(
      E2Photos photos, String bucket, boolean hasCleanup, Long snapshotRevision) throws Exception {
    return photos.catalogPending(bucket)
        || (hasCleanup
            && (snapshotRevision == null
                || snapshotRevision != photos.settings.records.indexRevision()));
  }
}
