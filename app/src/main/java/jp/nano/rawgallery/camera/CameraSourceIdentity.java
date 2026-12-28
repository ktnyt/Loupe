package jp.nano.rawgallery.camera;

import android.content.Context;
import android.net.Uri;
import android.os.*;
import android.os.storage.*;
import android.provider.DocumentsContract;
import java.io.File;

/** Read source identifiers only when they can be bound to the actual selected connection. */
public final class CameraSourceIdentity {
  private CameraSourceIdentity() {}

  public static String sd(Context context, Uri tree) {
    // A third-party provider's document IDs cannot prove membership in a physical volume.
    if (tree == null
        || !"com.android.externalstorage.documents".equals(tree.getAuthority())
        || !DocumentsContract.isTreeUri(tree)) return null;
    try {
      String uuid = DocumentsContract.getTreeDocumentId(tree).split(":", 2)[0];
      if (CameraSourceKey.sd(uuid, 1) == null) return null;
      StorageVolume found = null;
      for (StorageVolume volume :
          context.getSystemService(StorageManager.class).getStorageVolumes()) {
        if (volume.getUuid() != null
            && volume.getUuid().equalsIgnoreCase(uuid)
            && volume.isRemovable()
            && !volume.isEmulated()) {
          if (found != null) return null;
          found = volume;
        }
      }
      if (found == null
          || !(Environment.MEDIA_MOUNTED.equals(found.getState())
              || Environment.MEDIA_MOUNTED_READ_ONLY.equals(found.getState()))) return null;
      File directory = found.getDirectory();
      if (directory == null) return null;
      long bytes = new StatFs(directory.getAbsolutePath()).getTotalBytes();
      return CameraSourceKey.sd(uuid, bytes);
    } catch (RuntimeException unavailable) {
      return null;
    }
  }
}
