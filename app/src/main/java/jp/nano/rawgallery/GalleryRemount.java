package jp.nano.rawgallery;

import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.os.SystemClock;
import android.os.storage.StorageVolume;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import java.util.HashSet;
import java.util.Set;

/** Process-wide because the reader can remount after the import activity has closed. */
public final class GalleryRemount {
  private GalleryRemount() {}

  static final RemountState state = new RemountState();

  public static void begin(Set<String> volumes) {
    state.begin(volumes, SystemClock.elapsedRealtime());
  }

  static String key(String volume) {
    return VolumeUuid.key(volume);
  }

  static Set<String> keys(Set<String> volumes) {
    Set<String> normalized = new HashSet<>();
    for (String volume : volumes) normalized.add(key(volume));
    return normalized;
  }

  static void volumeChanged(StorageVolume volume) {
    String uuid = volume.getUuid();
    String status = volume.getState();
    state.change(
        uuid == null ? null : key(uuid),
        readable(status)
            ? RemountState.Change.READABLE
            : Environment.MEDIA_EJECTING.equals(status)
                ? RemountState.Change.EJECTING
                : RemountState.Change.UNAVAILABLE,
        SystemClock.elapsedRealtime());
  }

  static void usbDetached(int eventMassStorage, int remaining) {
    state.detached(eventMassStorage, remaining, SystemClock.elapsedRealtime());
  }

  static String volume(Uri uri) {
    if (uri == null) return null;
    if ("media".equals(uri.getAuthority())) return VolumeUuid.normalize(PhotoStorage.volumeOf(uri));
    if ("com.android.externalstorage.documents".equals(uri.getAuthority())
        && DocumentsContract.isTreeUri(uri)) {
      String id = DocumentsContract.getTreeDocumentId(uri);
      int colon = id.indexOf(':');
      if (colon > 0) return VolumeUuid.normalize(id.substring(0, colon));
    }
    return null;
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

  static RemountState.Inventory inventory(Context context) {
    var mounts = StorageInventory.mountInventory(context);
    Set<String> mounted = new HashSet<>();
    for (var volume : mounts.details()) {
      if (volume.lookupKey() != null && readable(volume.state()))
        mounted.add(key(volume.lookupKey()));
    }
    try {
      return new RemountState.Inventory(
          mounted,
          keys(MediaStore.getExternalVolumeNames(context)),
          mounts.outcome() == StorageInventory.Outcome.complete
              && mounts.count() == mounts.details().size());
    } catch (RuntimeException unavailable) {
      return new RemountState.Inventory(mounted, Set.of(), false);
    }
  }

  private static boolean readable(String status) {
    return Environment.MEDIA_MOUNTED.equals(status)
        || Environment.MEDIA_MOUNTED_READ_ONLY.equals(status);
  }
}
