package jp.nano.rawgallery;

import android.content.ContentUris;
import android.net.Uri;
import android.provider.MediaStore;

final class PhotoTagKey {
  private PhotoTagKey() {}

  static String legacySource(String versionedSource) {
    int end = versionedSource.indexOf('\n');
    Uri uri = Uri.parse(versionedSource.substring(0, end));
    if (!"media".equals(uri.getAuthority())) return versionedSource;
    // Older gallery versions used the aggregate files collection for every MediaStore volume.
    Uri aggregate =
        ContentUris.withAppendedId(
            MediaStore.Files.getContentUri("external"), ContentUris.parseId(uri));
    return aggregate + versionedSource.substring(end);
  }
}
