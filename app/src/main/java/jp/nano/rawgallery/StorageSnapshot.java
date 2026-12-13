package jp.nano.rawgallery;

import android.content.Context;
import android.database.Cursor;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import android.provider.MediaStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Current storage state, collected only when the user requests a diagnostic ZIP. */
final class StorageSnapshot {
  static final String FILE = "storage-now.json";
  static final int MAX_ROWS = 50_000;
  private static final int MAX_QUERIES = 8;
  private static final long TIMEOUT_MILLIS = 2_000;
  private static final ThreadPoolExecutor WORKER = executor("loupe-storage-probe");
  private static final ThreadPoolExecutor CANCELLER = executor("loupe-storage-probe-cancel");

  private static ThreadPoolExecutor executor(String name) {
    // Limit concurrent work even if a native provider ignores interruption.
    return new ThreadPoolExecutor(
        0,
        1,
        1,
        TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(1),
        task -> {
          Thread thread = new Thread(task, name);
          thread.setDaemon(true);
          return thread;
        });
  }

  static JSONObject capture(Context context) throws JSONException {
    var probe = new StorageSnapshot();
    try {
      var task = WORKER.submit(() -> probe.read(context));
      try {
        return task.get(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
      } catch (InterruptedException | TimeoutException e) {
        task.cancel(true);
        WORKER.purge();
        try {
          // Cancellation can itself wait on the provider's Binder.
          CANCELLER.execute(probe.cancellation::cancel);
        } catch (RejectedExecutionException ignored) {
          // A previous cancellation is still outstanding.
        }
        if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        return probe.result(e instanceof TimeoutException ? "timed_out" : "interrupted");
      } catch (ExecutionException e) {
        return probe.result("failed");
      }
    } catch (RejectedExecutionException e) {
      return probe.result("busy");
    }
  }

  private final long observedWallMillis = System.currentTimeMillis();
  private final CancellationSignal cancellation = new CancellationSignal();
  private final HashMap<String, Integer> ordinals = new HashMap<>();
  private volatile JSONObject usb;
  private volatile JSONObject removable;
  private volatile JSONObject mediaStore;

  private JSONObject result(String status) throws JSONException {
    return new JSONObject()
        .put("observed_wall_ms", observedWallMillis)
        .put("volume_ordinal_scope", "this_snapshot")
        .put("status", status)
        .put("usb", usb)
        .put("removable_volumes", removable)
        .put("mediastore", mediaStore);
  }

  private JSONObject read(Context context) throws JSONException {
    var usbInventory = StorageDiagnostics.usbInventory(context);
    usb =
        new JSONObject()
            .put("outcome", usbInventory.outcome().name())
            .put("device_count", usbInventory.devices())
            .put("mass_storage_device_count", usbInventory.massStorage());
    if (interrupted()) return result("interrupted");

    var mounts = StorageDiagnostics.mountInventory(context);
    StorageDiagnostics.observedInventory(StorageDiagnostics.Phase.export_now, usbInventory, mounts);
    var details = new JSONArray();
    for (var mount : mounts.details())
      details.put(
          new JSONObject()
              .put("volume", ordinal(mount.lookupKey()))
              .put("state", mount.state())
              .put("media_name_present", mount.mediaNamePresent()));
    removable =
        new JSONObject()
            .put("outcome", mounts.outcome().name())
            .put("count", mounts.count())
            .put("volumes", details);
    if (interrupted()) return result("interrupted");

    Set<String> volumes;
    String outcome;
    try {
      volumes = MediaStore.getExternalVolumeNames(context);
      outcome = "complete";
    } catch (SecurityException denied) {
      volumes = Set.of();
      outcome = "denied";
    } catch (RuntimeException unavailable) {
      volumes = Set.of();
      outcome = "failed";
    }
    var targets = new TreeSet<>(volumes);
    targets.remove(PhotoStorage.PRIMARY);
    var queries = new ArrayList<JSONObject>();
    writeMediaStore(outcome, volumes, queries, targets.size() + 1);
    if (interrupted()) return result("interrupted");
    queries.add(count(context, PhotoStorage.PRIMARY));
    writeMediaStore(outcome, volumes, queries, targets.size() + 1);
    for (String volume : targets) {
      if (queries.size() >= MAX_QUERIES || interrupted()) break;
      queries.add(count(context, volume));
      writeMediaStore(outcome, volumes, queries, targets.size() + 1);
    }
    return result(interrupted() ? "interrupted" : "complete");
  }

  private void writeMediaStore(
      String outcome, Set<String> volumes, ArrayList<JSONObject> queries, int targetCount)
      throws JSONException {
    var listed = new JSONArray();
    for (String volume : new TreeSet<>(volumes)) {
      if (listed.length() >= 32) break;
      listed.put(ordinal(volume));
    }
    mediaStore =
        new JSONObject()
            .put("enumeration_outcome", outcome)
            .put("external_volume_count", volumes.size())
            .put("primary_listed", volumes.contains(PhotoStorage.PRIMARY))
            .put("listed_volume_ordinals", listed)
            .put("unprobed_volume_count", targetCount - queries.size())
            .put("queries", new JSONArray(queries));
  }

  private JSONObject count(Context context, String volume) throws JSONException {
    int matching = 0;
    String outcome = "complete";
    try (Cursor cursor =
        GalleryMediaSelection.count(
            context.getContentResolver(),
            volume,
            new String[] {MediaStore.MediaColumns._ID},
            MAX_ROWS + 1,
            cancellation)) {
      if (cursor == null) outcome = "null_cursor";
      else {
        int count = cursor.getCount();
        if (count < 0) outcome = "failed";
        else {
          matching = Math.min(count, MAX_ROWS);
          if (count > MAX_ROWS) outcome = "limited";
        }
      }
    } catch (OperationCanceledException cancelled) {
      outcome = "interrupted";
    } catch (SecurityException denied) {
      outcome = "denied";
    } catch (RuntimeException unavailable) {
      outcome = "failed";
    }
    if (interrupted()) outcome = "interrupted";
    return new JSONObject()
        .put("volume", ordinal(volume))
        .put("primary", volume.equals(PhotoStorage.PRIMARY))
        .put("outcome", outcome)
        .put("volume_validation", "not_checked")
        .put("matching_rows", matching);
  }

  private boolean interrupted() {
    return Thread.currentThread().isInterrupted() || cancellation.isCanceled();
  }

  private int ordinal(String volume) {
    if (volume == null || volume.isEmpty()) return 0;
    return ordinals.computeIfAbsent(
        volume.toLowerCase(Locale.ROOT), ignored -> ordinals.size() + 1);
  }
}
