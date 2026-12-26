package jp.nano.rawgallery;

import android.Manifest;
import android.content.pm.PackageManager;
import java.util.ArrayList;
import java.util.function.ToIntFunction;

/**
 * SD intake requires all photos and original bytes, including after an Android permission dialog.
 */
enum SdImportAccess {
  NEED_PHOTOS,
  NEED_ORIGINALS,
  GRANTED;

  private static String photos(int sdk) {
    return sdk >= 33
        ? Manifest.permission.READ_MEDIA_IMAGES
        : Manifest.permission.READ_EXTERNAL_STORAGE;
  }

  static SdImportAccess check(int sdk, ToIntFunction<String> permission) {
    if (permission.applyAsInt(photos(sdk)) != PackageManager.PERMISSION_GRANTED) return NEED_PHOTOS;
    return permission.applyAsInt(Manifest.permission.ACCESS_MEDIA_LOCATION)
            == PackageManager.PERMISSION_GRANTED
        ? GRANTED
        : NEED_ORIGINALS;
  }

  static String[] missing(int sdk, ToIntFunction<String> permission) {
    var missing = new ArrayList<String>();
    if (permission.applyAsInt(photos(sdk)) != PackageManager.PERMISSION_GRANTED) {
      missing.add(photos(sdk));
      if (sdk >= 34) missing.add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
    }
    if (permission.applyAsInt(Manifest.permission.ACCESS_MEDIA_LOCATION)
        != PackageManager.PERMISSION_GRANTED)
      missing.add(Manifest.permission.ACCESS_MEDIA_LOCATION);
    return missing.toArray(new String[0]);
  }
}
