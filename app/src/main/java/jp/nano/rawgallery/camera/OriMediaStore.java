package jp.nano.rawgallery.camera;

import android.content.ContentUris;
import android.net.Uri;
import android.provider.MediaStore;
import java.util.regex.Pattern;

/** MediaStore uses a generic Files row for an ORI whose extension has no platform MIME mapping. */
public final class OriMediaStore {
  public static final String PENDING_MIME = "image/x-olympus-orf";
  public static final String PUBLISHED_MIME = "application/octet-stream";

  private static final Pattern FILES_URI =
      Pattern.compile("content://media/(external_primary|[0-9a-f]+(?:-[0-9a-f]+)*)/file/[0-9]+");
  private static final Pattern PENDING_NAME =
      Pattern.compile("__loupe_(move_)?[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.orf");

  private OriMediaStore() {}

  /** A structural check. A caller must still establish that the row is a managed ORI. */
  public static boolean filesUri(String uri) {
    return uri != null && FILES_URI.matcher(uri).matches();
  }

  public static Uri uri(String volume, long id) {
    return MediaStore.Files.getContentUri(volume, id);
  }

  public static Uri uri(Uri allocated) {
    return uri(MediaStore.getVolumeName(allocated), ContentUris.parseId(allocated));
  }

  public static boolean managedFolder(String folder) {
    return folder != null && folder.startsWith("Pictures/CameraSync/") && !folder.contains("..");
  }

  public static boolean published(String name, String folder, String mime) {
    return name != null
        && MediaTypes.INSTANCE.isOri(name)
        && managedFolder(folder)
        && PUBLISHED_MIME.equals(mime);
  }

  public static boolean pending(String name, String folder, String mime) {
    return name != null
        && PENDING_NAME.matcher(name).matches()
        && managedFolder(folder)
        && PENDING_MIME.equals(mime);
  }

  public static boolean publishedNameMatches(String source, String target) {
    if (source.equals(target)) return true;
    if (target == null) return false;
    int dot = source.lastIndexOf('.');
    return dot > 0
        && Pattern.compile(
                Pattern.quote(source.substring(0, dot))
                    + " \\([1-9][0-9]*\\)"
                    + Pattern.quote(source.substring(dot)))
            .matcher(target)
            .matches();
  }
}
