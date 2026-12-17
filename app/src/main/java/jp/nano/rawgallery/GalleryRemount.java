package jp.nano.rawgallery;

import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import jp.nano.rawgallery.camera.SdSourceRegistrations;

/** Process-wide because the reader can remount after the import activity has closed. */
public final class GalleryRemount {
  private GalleryRemount() {}

  static final State state = new State();

  public static void begin(Set<String> volumes) {
    state.begin(volumes, SystemClock.elapsedRealtime());
  }

  static String key(String volume) {
    String normalized = SdSourceRegistrations.normalizeVolumeUuid(volume);
    return normalized == null ? volume.toLowerCase(Locale.ROOT) : normalized;
  }

  static Set<String> keys(Set<String> volumes) {
    Set<String> normalized = new HashSet<>();
    for (String volume : volumes) normalized.add(key(volume));
    return normalized;
  }

  static void changed(String uuid, String status) {
    state.change(uuid == null ? null : key(uuid), status, SystemClock.elapsedRealtime());
  }

  static boolean recovered(
      Set<String> expected,
      Map<String, Integer> previous,
      Map<String, Integer> found,
      Map<String, String> readableTrees,
      Set<String> completeTrees) {
    for (var tree : readableTrees.entrySet())
      if (expected.contains(tree.getValue()) && !completeTrees.contains(tree.getKey()))
        return false;
    for (String volume : expected)
      if (found.getOrDefault(volume, 0) < previous.getOrDefault(volume, 0)) return false;
    return true;
  }

  static boolean pending(Uri uri) {
    if (uri == null || !state.pending()) return false;
    if ("media".equals(uri.getAuthority()))
      return !PhotoStorage.PRIMARY.equals(PhotoStorage.volumeOf(uri));
    return "com.android.externalstorage.documents".equals(uri.getAuthority())
        && DocumentsContract.isTreeUri(uri)
        && !DocumentsContract.getTreeDocumentId(uri).startsWith("primary:");
  }

  record Access(
      boolean images, boolean videos, boolean selected, boolean retain, Set<String> trees) {
    static Access read(Context context) {
      return new Access(
          android.os.Build.VERSION.SDK_INT >= 33
              && granted(context, android.Manifest.permission.READ_MEDIA_IMAGES),
          android.os.Build.VERSION.SDK_INT >= 33
              && granted(context, android.Manifest.permission.READ_MEDIA_VIDEO),
          android.os.Build.VERSION.SDK_INT >= 34
              && granted(context, android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED),
          RemovableGalleryAlbums.canRetainMedia(context),
          RemovableGalleryAlbums.readableTrees(context));
    }

    private static boolean granted(Context context, String permission) {
      return context.checkSelfPermission(permission)
          == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }
  }

  record Inventory(Set<String> mounted, Set<String> listed, boolean known) {
    static Inventory read(Context context) {
      var mounts = StorageDiagnostics.mountInventory(context);
      Set<String> mounted = new HashSet<>();
      for (var volume : mounts.details()) {
        if (volume.lookupKey() != null && readable(volume.state()))
          mounted.add(key(volume.lookupKey()));
      }
      try {
        return new Inventory(
            mounted,
            keys(MediaStore.getExternalVolumeNames(context)),
            mounts.outcome() == StorageDiagnostics.Outcome.complete
                && mounts.count() == mounts.details().size());
      } catch (RuntimeException unavailable) {
        return new Inventory(mounted, Set.of(), false);
      }
    }
  }

  private static boolean readable(String status) {
    return Environment.MEDIA_MOUNTED.equals(status)
        || Environment.MEDIA_MOUNTED_READ_ONLY.equals(status);
  }

  /** Only the serialized index worker waits. A repeated callback cannot extend the deadline. */
  static final class State {
    static final long LIMIT_MS = 12_000;
    private long generation;
    private long deadline;
    private boolean sawLoss;
    private final Set<String> expected = new HashSet<>();
    private boolean dirty;

    synchronized void begin(Set<String> volumes, long now) {
      expected.clear();
      expected.addAll(volumes);
      deadline = now + LIMIT_MS;
      sawLoss = false;
      dirty = true;
      generation++;
    }

    synchronized void change(String volume, String status, long now) {
      generation++;
      dirty = true;
      if (!readable(status)) {
        if (deadline == 0 && Environment.MEDIA_EJECTING.equals(status)) deadline = now + LIMIT_MS;
        if (deadline != 0) {
          sawLoss = true;
          if (volume != null) expected.add(volume);
        }
      }
    }

    synchronized void detached() {
      generation++;
      dirty = true;
      deadline = 0;
      expected.clear();
    }

    synchronized long generation() {
      return generation;
    }

    synchronized boolean pending() {
      return dirty;
    }

    synchronized boolean waiting(Inventory current, long now) {
      if (deadline == 0 || now >= deadline) return false;
      if (current.known && !current.mounted.containsAll(expected)) sawLoss = true;
      return !sawLoss
          || expected.isEmpty()
          || !current.known
          || !current.mounted.containsAll(expected)
          || !current.listed.containsAll(expected);
    }

    synchronized Set<String> recovering(long started) {
      return started < deadline ? Set.copyOf(expected) : Set.of();
    }

    synchronized boolean withinDeadline(long now) {
      return now < deadline;
    }

    synchronized boolean valid(
        long start, Inventory before, Inventory after, Set<String> completed, long now) {
      if (generation != start || !before.equals(after) || waiting(after, now)) return false;
      return now >= deadline || completed.containsAll(expected);
    }

    synchronized void published(long start) {
      if (start != generation) return;
      dirty = false;
      expected.clear();
      deadline = 0;
    }
  }
}
