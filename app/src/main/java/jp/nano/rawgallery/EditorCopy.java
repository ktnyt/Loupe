package jp.nano.rawgallery;

import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import java.io.File;
import java.util.List;

/** Provider URIs and read-only grants for editor copies prepared by SharePreparation. */
final class EditorCopy {
  private static final String COPY_URI_PREFIX = "content://jp.nano.rawgallery.share/";

  private EditorCopy() {}

  static Uri probe(String name) {
    // Same provider and original extension as the copy, with no original URI or filename.
    return Uri.parse(
        COPY_URI_PREFIX + "00000000-0000-0000-0000-000000000000." + RawFormats.extension(name));
  }

  static Uri uri(File copy) {
    return Uri.parse(COPY_URI_PREFIX + copy.getName());
  }

  static Intent intent(String action, Uri copy, String mime) {
    Intent intent =
        new Intent(action)
            .setDataAndType(copy, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    intent.setClipData(ClipData.newRawUri("写真", copy));
    return intent;
  }

  static void discard(List<File> files) {
    if (files != null) for (File file : files) file.delete();
  }
}
