package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import java.util.List;
import java.util.UUID;

/** Uses a synthetic MediaStore row to exercise overlay reads and retirement. */
final class EarlyGalleryChecks {

  static void run(Instrumentation instrumentation) throws Exception {
    Context context = instrumentation.getTargetContext();
    String volume = PhotoStorage.PRIMARY;
    String folder = "Pictures/CameraSync/OM-1/fixture-" + UUID.randomUUID() + "/";
    var values = new ContentValues();
    values.put(MediaStore.MediaColumns.DISPLAY_NAME, "early-gallery.jpg");
    values.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
    values.put(MediaStore.MediaColumns.RELATIVE_PATH, folder);
    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
    var resolver = context.getContentResolver();
    Uri uri = resolver.insert(MediaStore.Images.Media.getContentUri(volume), values);
    if (uri == null) throw new AssertionError("Cannot insert the synthetic photo");
    PhotoRepository.Photo photo = null;
    try {
      try (var out = resolver.openOutputStream(uri)) {
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        try {
          require(out != null && bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out), "JPEG");
        } finally {
          bitmap.recycle();
        }
      }
      values.clear();
      values.put(MediaStore.MediaColumns.IS_PENDING, 0);
      require(resolver.update(uri, values, null, null) == 1, "commit");
      photo = read(context, uri, folder);
      EarlyGallery.add(photo);

      var albums = EarlyGallery.albums(context, List.of());
      require(albums.size() == 1 && albums.get(0).count == 1, "new album");
      require(albums.get(0).folder.equals(folder) && albums.get(0).cover == photo, "album cover");
      require(load(context, folder, "GR").photos.isEmpty(), "camera filter");
      require(load(context, folder + "other/", "すべて").photos.isEmpty(), "folder filter");
      require(load(context, folder, "OM-1").photos.equals(List.of(photo)), "matching filters");

      var first = sibling(folder, "first.jpg", photo.taken + 1_000);
      var last = sibling(folder, "last.jpg", photo.taken - 1_000);
      var grouped = new GalleryIndex.Snapshot();
      grouped.photos.addAll(List.of(first, last));
      grouped.bundles.add(List.of(0, 1));
      EarlyGallery.merge(context, grouped, folder, "すべて", null);
      require(grouped.photos.equals(List.of(first, photo, last)), "capture order");
      require(grouped.bundles.equals(List.of(List.of(0, 2), List.of(1))), "bundle remap");

      Uri document =
          DocumentsContract.buildDocumentUri(
              "com.android.externalstorage.documents", "primary:" + folder + photo.name);
      var alias =
          new PhotoRepository.Photo(
              document,
              photo.name,
              folder,
              photo.size,
              photo.modified,
              photo.taken,
              0,
              0,
              null,
              photo.mediaRevision);
      var indexed = new GalleryIndex.Snapshot();
      indexed.photos.add(alias);
      indexed.bundles.add(List.of(0));
      EarlyGallery.merge(context, indexed, folder, "すべて", null);
      require(indexed.photos.equals(List.of(alias)), "SAF deduplication");

      require(load(context, folder, "すべて").photos.isEmpty(), "late receipt retired on read");
      EarlyGallery.add(photo);
      EarlyGallery.published(List.of(alias));
      require(load(context, folder, "すべて").photos.isEmpty(), "durable handoff");
      EarlyGallery.add(photo);

      checkReusedPath(context, photo);
      EarlyGallery.add(photo);
      values.clear();
      values.put(MediaStore.MediaColumns.DISPLAY_NAME, "renamed.jpg");
      require(resolver.update(uri, values, null, null) == 1, "rename");
      require(load(context, folder, "すべて").photos.isEmpty(), "obsolete revision hidden");
    } finally {
      if (photo != null) EarlyGallery.published(List.of(photo));
      resolver.delete(uri, null, null);
    }
  }

  private static void checkReusedPath(Context context, PhotoRepository.Photo target)
      throws Exception {
    Uri uri = ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), 88001);
    Uri canonical =
        ContentUris.withAppendedId(
            MediaStore.Images.Media.getContentUri(PhotoStorage.PRIMARY), 88001);
    var oldRevision = new MediaRevision(canonical, "fixture", 1, 2);
    var old =
        new PhotoRepository.Photo(
            uri, "reused.jpg", target.folder, 9, 10, 11, 12, 0, null, oldRevision);
    var fresh =
        new PhotoRepository.Photo(
            uri,
            old.name,
            old.folder,
            9,
            10,
            11,
            12,
            0,
            null,
            new MediaRevision(canonical, "fixture", 3, 4));
    var other =
        new PhotoRepository.Photo(
            ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), 88002),
            old.name,
            old.folder,
            9,
            10,
            11);
    EarlyGallery.add(old);
    EarlyGallery.move(
        uri, oldRevision, new PhotoIdentity(old.archiveKey(), old.tagSource()), target);
    var snapshot = new GalleryIndex.Snapshot();
    snapshot.photos.addAll(List.of(old, fresh, other));
    snapshot.bundles.addAll(List.of(List.of(0), List.of(1), List.of(2)));
    EarlyGallery.merge(context, snapshot, target.folder, "すべて", null);
    require(
        !snapshot.photos.contains(old)
            && snapshot.photos.contains(fresh)
            && snapshot.photos.contains(other)
            && snapshot.photos.contains(target),
        "move hid a new source");
    EarlyGallery.published(List.of(target, fresh));

    Uri document =
        DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents", "primary:" + old.folder + old.name);
    var alias = new PhotoRepository.Photo(document, old.name, old.folder, 9, 10, 11);
    var replacement = new PhotoRepository.Photo(document, old.name, old.folder, 10, 12, 13);
    EarlyGallery.move(
        uri, oldRevision, new PhotoIdentity(alias.archiveKey(), alias.tagSource()), target);
    var documents = new GalleryIndex.Snapshot();
    documents.photos.addAll(List.of(alias, replacement));
    documents.bundles.addAll(List.of(List.of(0), List.of(1)));
    EarlyGallery.merge(context, documents, target.folder, "すべて", null);
    require(
        !documents.photos.contains(alias)
            && documents.photos.contains(replacement)
            && documents.photos.contains(target),
        "moved document and its replacement");
    EarlyGallery.published(List.of(target, replacement));
  }

  private static GalleryIndex.Snapshot load(Context context, String folder, String camera) {
    var snapshot = new GalleryIndex.Snapshot();
    EarlyGallery.merge(context, snapshot, folder, camera, null);
    return snapshot;
  }

  private static PhotoRepository.Photo read(Context context, Uri uri, String folder)
      throws Exception {
    String[] columns = {
      MediaStore.MediaColumns.DISPLAY_NAME,
      MediaStore.MediaColumns.SIZE,
      MediaStore.MediaColumns.DATE_MODIFIED,
      MediaStore.MediaColumns.DATE_ADDED,
      MediaStore.MediaColumns.GENERATION_ADDED,
      MediaStore.MediaColumns.GENERATION_MODIFIED
    };
    try (Cursor row = context.getContentResolver().query(uri, columns, null, null, null)) {
      require(MediaStoreRow.moveToOnlyRow(row), "published row");
      var revision =
          new MediaRevision(
              uri,
              MediaStore.getVersion(context, PhotoStorage.PRIMARY),
              row.getLong(4),
              row.getLong(5));
      Uri gallery =
          ContentUris.withAppendedId(
              MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), ContentUris.parseId(uri));
      return new PhotoRepository.Photo(
          gallery,
          row.getString(0),
          folder,
          row.getLong(1),
          row.getLong(2),
          1_700_000_000_000L,
          SyncPolicy.secondsToMillis(row.getLong(3)),
          0,
          null,
          revision);
    }
  }

  private static PhotoRepository.Photo sibling(String folder, String name, long taken) {
    return new PhotoRepository.Photo(Uri.parse("fixture:/" + name), name, folder, 1, 1, taken);
  }

  private static void require(boolean condition, String detail) {
    if (!condition) throw new AssertionError("Early gallery " + detail);
  }
}
