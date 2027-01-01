package jp.nano.rawgallery;

import android.content.Context;
import android.net.Uri;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import org.json.JSONObject;

/** Local gallery facts captured while both the microSD row and its verified copy exist. */
final class E2GalleryMetadata {
  private E2GalleryMetadata() {}

  static void capture(
      Context context, PhotoRepository.Photo photo, JSONObject record, File verified)
      throws Exception {
    PhotoIdentity identity = photo.movedIdentity;
    if (identity == null) {
      try (PhotoMoveStore moves = new PhotoMoveStore(context)) {
        identity = PhotoRepository.moveIdentity(context, moves, photo);
      }
    }
    Uri location = Uri.parse(PhotoIdentityIndex.path(photo));
    if (!"storage".equals(location.getScheme()) || location.getAuthority() == null)
      throw new IOException("写真の保存先を確認できません");
    // Keep the physical stream and local identity independent of the remote object ID.
    JSONObject gallery =
        new JSONObject()
            .put("archive", identity.archiveKey())
            .put("tag", identity.tagSource())
            .put("sort", identity.sortTime())
            .put("volume", location.getAuthority())
            .put("selection", GallerySelection.selectionKey(photo.withIdentity(identity)))
            .put("taken", photo.taken)
            .put("added", photo.added)
            .put("created", photo.created);
    ArchiveStore.RawMetadata metadata;
    try (ArchiveStore store = new ArchiveStore(context)) {
      metadata = store.readMetadata(identity.archiveKey());
    }
    if (metadata == null || metadata.burstFrame == null) {
      try {
        RawPreview.BurstMetadata capture;
        if (photo.isJpeg()) {
          try (var input = new FileInputStream(verified)) {
            capture = ArchiveStore.readJpegCapture(input);
          }
        } else {
          try (var source = new RawPreview.FileSource(verified)) {
            capture = RawPreview.readBurstMetadata(source);
          }
        }
        if (capture != null)
          metadata =
              new ArchiveStore.RawMetadata(capture.model(), capture.taken(), capture.frame());
      } catch (IOException unsupported) {
        // A valid embedded preview need not contain a readable Olympus frame number.
        if (Thread.currentThread().isInterrupted()) throw unsupported;
      }
    }
    if (metadata != null) {
      gallery.put("model", metadata.model).put("capture", metadata.taken);
      if (metadata.burstFrame != null)
        gallery.put("mode", metadata.burstFrame.mode()).put("frame", metadata.burstFrame.number());
    }
    record.put("gallery", gallery);
  }

  static PhotoRepository.Photo photo(JSONObject record) throws Exception {
    var gallery = record.getJSONObject("gallery");
    Uri archived =
        new Uri.Builder()
            .scheme(E2Cleanup.SCHEME)
            .authority(record.getString("key"))
            .appendQueryParameter("volume", gallery.getString("volume"))
            .appendQueryParameter("sha", record.getString("sha"))
            .appendQueryParameter("selection", gallery.getString("selection"))
            .build();
    return new PhotoRepository.Photo(
        archived,
        record.getString("name"),
        record.getString("folder"),
        record.getLong("size"),
        record.getLong("modified"),
        gallery.getLong("taken"),
        gallery.getLong("added"),
        gallery.getLong("created"),
        new PhotoIdentity(
            gallery.getString("archive"), gallery.getString("tag"), gallery.getLong("sort")));
  }

  static String digest(PhotoRepository.Photo photo) {
    return E2Cleanup.archived(photo.uri) && photo.uri.isHierarchical()
        ? photo.uri.getQueryParameter("sha")
        : null;
  }

  static Uri source(PhotoRepository.Photo photo) {
    String volume = photo.uri.getQueryParameter("volume");
    return android.provider.MediaStore.Files.getContentUri(volume);
  }
}
