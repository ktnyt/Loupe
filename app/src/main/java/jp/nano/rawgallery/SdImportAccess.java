package jp.nano.rawgallery;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Build;
import java.util.ArrayList;
import java.util.function.ToIntFunction;

/**
 * SD intake requires all photos and original bytes, including after an Android permission dialog.
 */
enum SdImportAccess {
  NEED_PHOTOS,
  NEED_ORIGINALS,
  GRANTED;

  static Permissions current() {
    return new Permissions(
        Build.VERSION.SDK_INT >= 33
            ? Manifest.permission.READ_MEDIA_IMAGES
            : Manifest.permission.READ_EXTERNAL_STORAGE,
        Build.VERSION.SDK_INT >= 34 ? Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED : null);
  }

  record Permissions(String photos, String partial) {
    SdImportAccess check(ToIntFunction<String> permission) {
      if (permission.applyAsInt(photos) != PackageManager.PERMISSION_GRANTED) return NEED_PHOTOS;
      return permission.applyAsInt(Manifest.permission.ACCESS_MEDIA_LOCATION)
              == PackageManager.PERMISSION_GRANTED
          ? GRANTED
          : NEED_ORIGINALS;
    }

    String[] missing(ToIntFunction<String> permission) {
      var missing = new ArrayList<String>();
      if (permission.applyAsInt(photos) != PackageManager.PERMISSION_GRANTED) {
        missing.add(photos);
        if (partial != null) missing.add(partial);
      }
      if (permission.applyAsInt(Manifest.permission.ACCESS_MEDIA_LOCATION)
          != PackageManager.PERMISSION_GRANTED)
        missing.add(Manifest.permission.ACCESS_MEDIA_LOCATION);
      return missing.toArray(new String[0]);
    }
  }
}
