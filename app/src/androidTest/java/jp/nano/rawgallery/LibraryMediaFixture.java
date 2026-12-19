package jp.nano.rawgallery;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/** Small owned MediaStore inputs for the real library paths on an empty CI AVD. */
final class LibraryMediaFixture implements AutoCloseable {
  private static final int ALBUMS = 24;
  private static final int PHOTOS_PER_ALBUM = 3;
  private static final String LIBRARY_ROOT = "DCIM/GR World/Loupe-CI-";
  private final Context context;
  private final List<Uri> inserted = new ArrayList<>();

  LibraryMediaFixture(Context context) throws Exception {
    boolean ranchu = "ranchu".equals(Build.HARDWARE);
    boolean mediaImagesGranted =
        context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES)
            == PackageManager.PERMISSION_GRANTED;
    if (!ranchu || !mediaImagesGranted) {
      throw new GuardFailure(ranchu, mediaImagesGranted, null);
    }
    List<PhotoRepository.Photo> existing = new PhotoRepository(context).scan("すべて");
    if (!existing.isEmpty()) throw new GuardFailure(ranchu, mediaImagesGranted, existing);
    this.context = context;
  }

  static final class GuardFailure extends AssertionError {
    // Both fixtures generate these folder components with UUID.randomUUID().
    private static final String UUID_V4 =
        "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
    private static final Pattern STAGED_BACKGROUND_FOLDER =
        Pattern.compile("Pictures/CameraSync/LoupeStagedBackground/" + UUID_V4 + "/");
    private static final Pattern CAMERA_UUID_FOLDER =
        Pattern.compile("Pictures/CameraSync/" + UUID_V4 + "/");
    private static final Pattern CAMERA_UUID_RAW_FOLDER =
        Pattern.compile("Pictures/CameraSync/" + UUID_V4 + "-RAW/");
    final String detail;

    GuardFailure(boolean ranchu, boolean mediaImagesGranted, List<PhotoRepository.Photo> rows) {
      super("Rich library fixtures require an empty Android emulator");
      detail = "ranchu=" + ranchu + " mediaImagesGranted=" + mediaImagesGranted + scanSummary(rows);
    }

    private static String scanSummary(List<PhotoRepository.Photo> rows) {
      if (rows == null) return " scan=skipped";
      int mediaPrimary = 0, mediaSecondary = 0, documents = 0, archived = 0, other = 0;
      int cameraSyncMedia = 0, libraryFixtureMedia = 0;
      int stagedBackgroundFolder = 0, cameraUuidFolder = 0, cameraUuidRawFolder = 0;
      for (PhotoRepository.Photo row : rows) {
        if (row.isArchived()) {
          archived++;
        } else if (MediaStore.AUTHORITY.equals(row.uri.getAuthority())) {
          if (PhotoStorage.PRIMARY.equals(PhotoStorage.volumeOf(row.uri))) mediaPrimary++;
          else mediaSecondary++;
          if (row.folder.startsWith("Pictures/CameraSync/")
              || row.folder.startsWith("Movies/CameraSync/")) cameraSyncMedia++;
          if (STAGED_BACKGROUND_FOLDER.matcher(row.folder).matches()) stagedBackgroundFolder++;
          if (CAMERA_UUID_FOLDER.matcher(row.folder).matches()) cameraUuidFolder++;
          if (CAMERA_UUID_RAW_FOLDER.matcher(row.folder).matches()) cameraUuidRawFolder++;
          if (row.folder.startsWith(LIBRARY_ROOT)) libraryFixtureMedia++;
        } else if (DocumentsContract.isTreeUri(row.uri)) {
          documents++;
        } else {
          other++;
        }
      }
      return " scanRows="
          + rows.size()
          + " mediaPrimary="
          + mediaPrimary
          + " mediaSecondary="
          + mediaSecondary
          + " documents="
          + documents
          + " archived="
          + archived
          + " other="
          + other
          + " cameraSyncMedia="
          + cameraSyncMedia
          + " libraryFixtureMedia="
          + libraryFixtureMedia
          + " stagedBackgroundFolder="
          + stagedBackgroundFolder
          + " cameraUuidFolder="
          + cameraUuidFolder
          + " cameraUuidRawFolder="
          + cameraUuidRawFolder;
    }
  }

  void seed() throws Exception {
    byte[] jpeg = jpeg();
    ContentResolver resolver = context.getContentResolver();
    Uri collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    String root = LIBRARY_ROOT + UUID.randomUUID() + "/";
    for (int album = 0; album < ALBUMS; album++) {
      for (int photo = 0; photo < PHOTOS_PER_ALBUM; photo++) {
        ContentValues row = new ContentValues();
        row.put(MediaStore.Images.Media.DISPLAY_NAME, "Fixture-" + photo + ".jpg");
        row.put(MediaStore.Images.Media.RELATIVE_PATH, root + "Album-" + album + "/");
        row.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        row.put(
            MediaStore.Images.Media.DATE_TAKEN,
            1700000000000L + (album * PHOTOS_PER_ALBUM + photo) * 30000L);
        row.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri uri = resolver.insert(collection, row);
        if (uri == null) throw new IOException("Synthetic library photo could not be created");
        inserted.add(uri);
        try (OutputStream output = resolver.openOutputStream(uri)) {
          if (output == null) throw new IOException("Synthetic library photo could not be written");
          output.write(jpeg);
        }
        ContentValues published = new ContentValues();
        published.put(MediaStore.Images.Media.IS_PENDING, 0);
        if (resolver.update(uri, published, null, null) != 1) {
          throw new IOException("Synthetic library photo could not be published");
        }
      }
    }
    rebuild();
    assertReady();
  }

  private void assertReady() throws Exception {
    try (GalleryIndex index = new GalleryIndex(context)) {
      if (index.albums().size() != ALBUMS
          || index.load(null, "GR").bundles.size() != inserted.size()) {
        throw new AssertionError(
            "Synthetic library did not produce the expected albums and groups");
      }
    }
  }

  String checkNavigation(android.app.Instrumentation test) throws Exception {
    StringBuilder completed = new StringBuilder("PASS");
    for (String mode : List.of("library-tabs", "gallery-position")) {
      android.os.Bundle progress = new android.os.Bundle();
      progress.putString("library_check", mode);
      test.sendStatus(0, progress);
      String result =
          switch (mode) {
            case "library-tabs" -> LibraryTabsChecks.run(test);
            case "gallery-position" -> GalleryPositionChecks.run(test);
            default -> throw new AssertionError(mode);
          };
      boolean complete =
          mode.equals("library-tabs")
              ? result.startsWith("PASS rich-data navigation ")
                  && result.contains("PASS 8 size/font/selected-state combinations")
              : result.startsWith("PASS real index reload ");
      if (!complete || result.contains("SKIP ") || result.contains("UNVERIFIED ")) {
        throw new AssertionError("Incomplete navigation check: " + mode);
      }
      assertReady();
      progress.putString("stream", result);
      test.sendStatus(0, progress);
      completed.append(' ').append(mode);
    }
    return completed.toString();
  }

  private void rebuild() throws Exception {
    if (!GalleryIndex.rebuild(context, true, () -> false)) {
      throw new AssertionError("Synthetic library index rebuild did not publish");
    }
  }

  private static byte[] jpeg() throws IOException {
    Bitmap bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888);
    try {
      bitmap.eraseColor(0xff817485);
      ByteArrayOutputStream output = new ByteArrayOutputStream();
      if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)) {
        throw new IOException("Synthetic library JPEG could not be encoded");
      }
      return output.toByteArray();
    } finally {
      bitmap.recycle();
    }
  }

  @Override
  public void close() throws Exception {
    if (inserted.isEmpty()) return;
    Exception cleanup = new IOException("Synthetic library fixture cleanup failed");
    for (Uri uri : inserted) {
      try {
        if (context.getContentResolver().delete(uri, null, null) != 1) {
          cleanup.addSuppressed(new IOException("Synthetic library photo was not removed"));
        }
      } catch (RuntimeException failure) {
        cleanup.addSuppressed(failure);
      }
    }
    try {
      rebuild();
      if (!new PhotoRepository(context).scan("すべて").isEmpty()) {
        throw new IOException("Synthetic library was not empty after cleanup");
      }
    } catch (Exception failure) {
      cleanup.addSuppressed(failure);
    }
    if (cleanup.getSuppressed().length > 0) throw cleanup;
  }
}
