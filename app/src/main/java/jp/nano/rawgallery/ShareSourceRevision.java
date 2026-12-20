package jp.nano.rawgallery;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.provider.MediaStore;
import java.io.IOException;

/** The provider's revision of a gallery file, independent of its ranking or archive identity. */
record ShareSourceRevision(String epoch, long added, long modified) {
  private static final String[] PROJECTION = {
    MediaStore.MediaColumns.VOLUME_NAME,
    MediaStore.MediaColumns.GENERATION_ADDED,
    MediaStore.MediaColumns.GENERATION_MODIFIED,
    MediaStore.MediaColumns.SIZE
  };

  static final class Changed extends IOException {
    Changed() {
      super("写真の内容を確認できませんでした。一覧を更新して選び直してください。");
    }
  }

  static void requireCurrent(Context context, PhotoRepository.Photo photo) throws Changed {
    ShareSourceRevision expected = photo.shareSourceRevision;
    if (expected == null) {
      // CameraSync's separately verified sources and non-gallery URI types keep their own rules.
      // A legacy index row cannot be assigned the current revision after the user selected it.
      if (photo.mediaRevision != null
          || photo.isVideo()
          || !ContentResolver.SCHEME_CONTENT.equals(photo.uri.getScheme())
          || !MediaStore.AUTHORITY.equals(photo.uri.getAuthority())) return;
      var path = photo.uri.getPathSegments();
      if (path.size() == 3 && "file".equals(path.get(1))) throw new Changed();
      return;
    }

    try {
      String volume = PhotoStorage.volumeOf(photo.uri);
      if (!expected.epoch.equals(MediaStore.getVersion(context, volume))) throw new Changed();
      try (Cursor row =
          context.getContentResolver().query(photo.uri, PROJECTION, null, null, null)) {
        if (row == null
            || !row.moveToFirst()
            || !volume.equals(row.getString(0))
            || row.isNull(1)
            || expected.added != row.getLong(1)
            || row.isNull(2)
            || expected.modified != row.getLong(2)
            || row.isNull(3)
            || photo.size != row.getLong(3)
            || row.moveToNext()) throw new Changed();
      }
      if (!expected.epoch.equals(MediaStore.getVersion(context, volume))) throw new Changed();
    } catch (RuntimeException unavailable) {
      Changed error = new Changed();
      error.initCause(unavailable);
      throw error;
    }
  }
}
