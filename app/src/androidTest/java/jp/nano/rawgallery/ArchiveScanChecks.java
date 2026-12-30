package jp.nano.rawgallery;

import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.File;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.json.JSONObject;

/** Verifies the normal gallery scan with isolated archive ledgers and synthetic MediaStore rows. */
final class ArchiveScanChecks {
  private static final byte[] LOCAL = {1, 3, 5};
  private static final byte[] AMAZON = {2, 4, 6};
  private static final byte[] E2 = {7, 8, 9};

  static String run(Context target) throws Exception {
    // Exercise the v5 migration without touching the installed gallery.
    try (var db = android.database.sqlite.SQLiteDatabase.create(null);
        var helper = new GalleryIndex(target)) {
      db.execSQL("CREATE TABLE photos (uri TEXT)");
      db.execSQL("INSERT INTO photos VALUES ('old')");
      db.execSQL("CREATE TABLE state (signature TEXT)");
      db.execSQL("INSERT INTO state VALUES ('old')");
      helper.onUpgrade(db, 5, 6);
      try (var rows =
          db.rawQuery(
              "SELECT uri,share_epoch,share_birth,share_revision,(SELECT COUNT(*) FROM state) FROM photos",
              null)) {
        if (!rows.moveToFirst()
            || !"old".equals(rows.getString(0))
            || !rows.isNull(1)
            || !rows.isNull(2)
            || !rows.isNull(3)
            || rows.getInt(4) != 0)
          throw new AssertionError(
              "Legacy rows must survive without inheriting a current revision");
      }
    }
    File root = Files.createTempDirectory(target.getCacheDir().toPath(), "scan-").toFile();
    Context context =
        new ContextWrapper(target) {
          @Override
          public Context getApplicationContext() {
            return this;
          }

          @Override
          public File getFilesDir() {
            return root;
          }

          @Override
          public File getCacheDir() {
            return root;
          }

          @Override
          public File getDatabasePath(String name) {
            return new File(root, name);
          }

          @Override
          public SQLiteDatabase openOrCreateDatabase(
              String name,
              int mode,
              SQLiteDatabase.CursorFactory factory,
              DatabaseErrorHandler handler) {
            return SQLiteDatabase.openOrCreateDatabase(
                getDatabasePath(name).getPath(), factory, handler);
          }
        };
    String folder = "Pictures/LoupeScan-" + UUID.randomUUID() + "/";
    Uri local = null;
    try (ArchiveStore amazon = new ArchiveStore(context);
        ArchiveStore e2 = E2Settings.openRecords(context)) {
      var repository = new PhotoRepository(context);
      local = publish(context, folder, "local.jpg");
      Uri localFile =
          ContentUris.withAppendedId(
              MediaStore.Files.getContentUri("external"), ContentUris.parseId(local));
      var original = only(entries(repository.scan("すべて"), folder, "local.jpg"));
      check(localFile.equals(original.uri), "local-only URI");
      checkOriginal(context, original, LOCAL);
      var moveKey = ArchiveStore.key(original);
      try (PhotoMoveStore moves = new PhotoMoveStore(context)) {
        PhotoIdentityIndex.save(
            moves.getWritableDatabase(),
            original,
            new PhotoIdentity(PhotoKeyDigest.sha256("original:" + folder), original.tagSource()),
            localFile.toString());
      }

      var moved = only(entries(repository.scan("すべて"), folder, "local.jpg"));
      String stable = ArchiveStore.key(moved);
      check(!stable.equals(moveKey), "old logical ID bound to the moved row");
      var historicPath =
          receipt(folder, "formerly-local.jpg", "amazon-moved", AMAZON).put("key", stable);
      amazon.put(historicPath, "verified");
      amazon.put(receipt(folder, "local.jpg", "amazon-local", AMAZON), "verified");
      amazon.put(receipt(folder, "amazon.jpg", "amazon-only", AMAZON), "verified");
      e2.put(receipt(folder, "e2.jpg", "e2-only", E2), E2Cleanup.RELEASED);
      amazon.put(receipt(folder, "same.jpg", "amazon-same", E2), "verified");
      e2.put(receipt(folder, "same.jpg", "e2-same", E2), E2Cleanup.RELEASED);
      amazon.put(receipt(folder, "different.jpg", "amazon-different", AMAZON), "verified");
      e2.put(receipt(folder, "different.jpg", "e2-different", E2), E2Cleanup.RELEASED);
      e2.put(receipt(folder, "local.jpg", "releasing-local", E2), E2Cleanup.RELEASING);
      e2.put(receipt(folder, "released.jpg", "verified-excluded", E2), "verified");

      var scanned = repository.scan("すべて");
      check(
          entries(scanned, folder, "formerly-local.jpg").isEmpty(),
          "old path shadowed by logical ID");
      moved = only(entries(scanned, folder, "local.jpg"));
      check(
          localFile.equals(moved.uri) && stable.equals(ArchiveStore.key(moved)),
          "moved local and releasing overlap");
      checkOriginal(context, moved, LOCAL);
      checkArchived(
          repository,
          context,
          only(entries(scanned, folder, "amazon.jpg")),
          "archive",
          "amazon-only",
          AMAZON);
      checkArchived(
          repository,
          context,
          only(entries(scanned, folder, "e2.jpg")),
          "e2archive",
          "e2-only",
          E2);
      checkArchived(
          repository,
          context,
          only(entries(scanned, folder, "same.jpg")),
          "e2archive",
          "e2-same",
          E2);
      var different = entries(scanned, folder, "different.jpg");
      check(
          different.stream()
                  .map(photo -> photo.uri.getScheme())
                  .collect(Collectors.toSet())
                  .equals(Set.of("archive", "e2archive"))
              && different.size() == 2,
          "different SHA preserves both providers");
      for (var photo : different) {
        boolean legacy = photo.uri.getScheme().equals("archive");
        checkArchived(
            repository,
            context,
            photo,
            photo.uri.getScheme(),
            legacy ? "amazon-different" : "e2-different",
            legacy ? AMAZON : E2);
      }
      check(entries(scanned, folder, "released.jpg").isEmpty(), "verified-only E2 excluded");
      checkShareSourceRevision(context, repository);
      return "PASS archive scan, identity, preview and cached originals\n"
          + "PASS share source revision: warm and cold stale rows, changes during copy, fresh bytes";
    } finally {
      if (local != null) context.getContentResolver().delete(local, null, null);
      try (var paths = Files.walk(root.toPath())) {
        for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList())
          Files.delete(path);
      }
    }
  }

  private static void checkShareSourceRevision(Context context, PhotoRepository repository)
      throws Exception {
    String folder = "DCIM/LoupeShare-" + UUID.randomUUID() + "/";
    var resolver = context.getContentResolver();
    Uri warm = null, cold = null, duringCopy = null;
    try {
      warm = publish(context, folder, "warm.jpg");
      cold = publish(context, folder, "cold.jpg");
      duringCopy = publish(context, folder, "during.jpg");
      var scanned = repository.scan("すべて");
      var warmPhoto = only(entries(scanned, folder, "warm.jpg"));
      var coldPhoto = only(entries(scanned, folder, "cold.jpg"));
      var duringPhoto = only(entries(scanned, folder, "during.jpg"));
      check(warmPhoto.shareSourceRevision != null, "ordinary selection captures provider revision");
      SharePreparation preparation = new SharePreparation(context, repository);
      var valid = preparation.prepare(List.of(warmPhoto), true);
      File before = valid.files.get(0);
      check(Arrays.equals(LOCAL, Files.readAllBytes(before.toPath())), "valid warm-up bytes");
      replace(context, warm, E2);
      replace(context, cold, AMAZON);
      expectStale(preparation, warmPhoto);
      expectStale(preparation, coldPhoto);
      File shares = new File(context.getCacheDir(), "shares");
      check(
          Set.of(before.getName()).equals(Set.of(shares.list())),
          "stale attempts retain only valid output");

      var fresh = only(entries(repository.scan("すべて"), folder, "warm.jpg"));
      check(fresh.uri.equals(warmPhoto.uri) && fresh.size == warmPhoto.size, "same row and size");
      var selected =
          GallerySelection.selectionKeys(List.of(warmPhoto.uri.toString()), List.of(warmPhoto));
      var replacement =
          new PhotoRepository.Photo(
              warmPhoto.uri,
              warmPhoto.name,
              warmPhoto.folder,
              warmPhoto.size,
              warmPhoto.modified,
              warmPhoto.taken,
              warmPhoto.added,
              warmPhoto.created,
              null,
              null,
              fresh.shareSourceRevision);
      check(
          warmPhoto.tagSource().equals(replacement.tagSource())
              && GallerySelection.restoreSelection(selected, null, List.of(warmPhoto)).size() == 1
              && GallerySelection.restoreSelection(selected, null, List.of(replacement)).isEmpty()
              && GallerySelection.restoreSelection(
                      null, List.of(warmPhoto.uri.toString()), List.of(replacement))
                  .isEmpty(),
          "restoring an activity must not select a new generation with identical timestamps");
      String cameraFolder = "Pictures/CameraSync/Fixture/";
      var camera =
          new PhotoRepository.Photo(
              warmPhoto.uri,
              warmPhoto.name,
              cameraFolder,
              warmPhoto.size,
              warmPhoto.modified,
              warmPhoto.taken,
              warmPhoto.added,
              warmPhoto.created,
              null,
              null,
              warmPhoto.shareSourceRevision);
      var reused =
          new PhotoRepository.Photo(
              camera.uri,
              camera.name,
              cameraFolder,
              camera.size,
              camera.modified,
              camera.taken,
              camera.added,
              camera.created,
              null,
              null,
              fresh.shareSourceRevision);
      var cameraKeys =
          GallerySelection.selectionKeys(List.of(camera.uri.toString()), List.of(camera));
      check(
          GallerySelection.restoreSelection(cameraKeys, null, List.of(reused)).isEmpty(),
          "ordinary CameraSync replacement must not inherit selection");
      var moved =
          new PhotoRepository.Photo(
                  Uri.parse("content://media/fixture/file/119"),
                  camera.name,
                  cameraFolder,
                  camera.size,
                  camera.modified,
                  camera.taken,
                  0,
                  0,
                  null,
                  new MediaRevision(
                      Uri.parse("content://media/fixture/images/media/119"), "fixture", 1, 1))
              .withIdentity(
                  new PhotoIdentity(camera.archiveKey(), camera.tagSource(), camera.sortTime()));
      check(
          GallerySelection.restoreSelection(cameraKeys, null, List.of(reused, moved))
              .equals(Set.of(moved.uri.toString())),
          "only the relocated identity may inherit selection");
      var pin = camera.shareSourceRevision;
      var early =
          new PhotoRepository.Photo(
              camera.uri,
              camera.name,
              camera.folder,
              camera.size,
              camera.modified,
              camera.taken,
              camera.added,
              camera.created,
              null,
              new MediaRevision(camera.uri, pin.epoch(), pin.added(), pin.modified()));
      var earlyKeys = GallerySelection.selectionKeys(List.of(early.uri.toString()), List.of(early));
      check(
          earlyKeys.equals(cameraKeys)
              && GallerySelection.restoreSelection(earlyKeys, null, List.of(moved))
                  .equals(Set.of(moved.uri.toString())),
          "primary revision pins survive indexing and relocation");
      var sdKeys = GallerySelection.selectionKeys(List.of(moved.uri.toString()), List.of(moved));
      var returned = reused.withIdentity(moved.movedIdentity);
      check(
          GallerySelection.restoreSelection(sdKeys, null, List.of(returned))
                  .equals(Set.of(returned.uri.toString()))
              && GallerySelection.restoreSelection(cameraKeys, null, List.of(returned)).isEmpty(),
          "return from SD retains selection without permitting same-row replacement");
      var pair = List.of(moved, coldPhoto);
      var burstKeys =
          GallerySelection.selectionKeys(
              List.of(moved.uri.toString(), coldPhoto.uri.toString()), pair);
      check(
          List.of(0, 1)
              .equals(
                  GallerySelection.restoreBurstKeys(
                      burstKeys, List.of(returned, coldPhoto), List.of(List.of(0, 1)))),
          "burst survives return from SD");
      var unknown =
          new PhotoRepository.Photo(
              camera.uri,
              camera.name,
              camera.folder,
              camera.size,
              camera.modified,
              camera.taken,
              camera.added,
              camera.created,
              moved.movedIdentity);
      var unknownKeys =
          GallerySelection.selectionKeys(List.of(unknown.uri.toString()), List.of(unknown));
      check(
          GallerySelection.restoreSelection(cameraKeys, null, List.of(unknown)).isEmpty()
              && GallerySelection.restoreSelection(unknownKeys, null, List.of(returned)).isEmpty(),
          "a missing provider epoch must not bridge two revisions on the same volume");
      var after = preparation.prepare(List.of(fresh), true).files.get(0);
      check(
          Arrays.equals(E2, Files.readAllBytes(after.toPath())),
          "fresh share avoids the warm old cache");

      Uri changed = duringCopy;
      File fault = new File(context.getCacheDir(), "share-copy-fault");
      var interrupted =
          new SharePreparation(
              context,
              fault,
              (photo, raw, output) -> {
                Files.write(output.toPath(), LOCAL);
                replace(context, changed, AMAZON);
              });
      expectStale(interrupted, duringPhoto);
      check(Set.of(fault.list()).isEmpty(), "post-copy validation removes the stale output");
    } finally {
      for (Uri row : new Uri[] {warm, cold, duringCopy}) {
        if (row != null) resolver.delete(row, null, null);
      }
    }
  }

  private static void replace(Context context, Uri row, byte[] bytes) throws Exception {
    var resolver = context.getContentResolver();
    var values = new ContentValues();
    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
    check(resolver.update(row, values, null, null) == 1, "begin in-place replacement");
    try (var out = resolver.openOutputStream(row, "wt")) {
      if (out == null) throw new AssertionError("synthetic replacement stream");
      out.write(bytes);
    }
    // Make the revision change observable through the provider even if its file scan is deferred.
    values.put(MediaStore.MediaColumns.IS_PENDING, 0);
    check(resolver.update(row, values, null, null) == 1, "publish the replacement revision");
  }

  private static void expectStale(SharePreparation preparation, PhotoRepository.Photo photo)
      throws Exception {
    try {
      preparation.prepare(List.of(photo), true);
      throw new AssertionError("stale selection was prepared for sharing");
    } catch (ShareSourceRevision.Changed expected) {
      // No handoff result may be produced.
    }
  }

  private static JSONObject receipt(String folder, String name, String caseName, byte[] bytes)
      throws Exception {
    return new JSONObject()
        .put("uri", "content://media/external/file/1")
        .put("folder", folder)
        .put("name", name)
        .put("key", receiptKey(folder, caseName))
        .put(
            "sha",
            java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
        .put("size", bytes.length)
        .put("modified", 2)
        .put("taken", 0)
        .put("model", caseName)
        .put("width", 1)
        .put("height", 1)
        .put("orientation", 1)
        .put("thumbWidth", 1)
        .put("thumbHeight", 1)
        .put("previewFormat", "webp");
  }

  private static String receiptKey(String folder, String caseName) throws Exception {
    String digest = PhotoKeyDigest.sha256(folder + caseName);
    // E2 record keys are 32 hex digits; retained Amazon keys use the full digest.
    return caseName.startsWith("amazon-") ? digest : digest.substring(0, 32);
  }

  private static Uri publish(Context context, String folder, String name) throws Exception {
    var resolver = context.getContentResolver();
    var values = new ContentValues();
    values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
    values.put(MediaStore.MediaColumns.RELATIVE_PATH, folder);
    values.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
    Uri row = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
    if (row == null) throw new AssertionError("synthetic insertion");
    boolean published = false;
    try {
      try (var sink = resolver.openOutputStream(row)) {
        if (sink == null) throw new AssertionError("synthetic original stream");
        sink.write(LOCAL);
      }
      values.clear();
      values.put(MediaStore.MediaColumns.IS_PENDING, 0);
      check(resolver.update(row, values, null, null) == 1, "publish the local original");
      published = true;
      return row;
    } finally {
      if (!published) resolver.delete(row, null, null);
    }
  }

  private static List<PhotoRepository.Photo> entries(
      List<PhotoRepository.Photo> scanned, String folder, String name) {
    return scanned.stream()
        .filter(photo -> folder.equals(photo.folder) && name.equals(photo.name))
        .toList();
  }

  private static PhotoRepository.Photo only(List<PhotoRepository.Photo> entries) {
    check(entries.size() == 1, "expected one visible item, got " + entries.size());
    return entries.get(0);
  }

  private static void checkArchived(
      PhotoRepository repository,
      Context context,
      PhotoRepository.Photo photo,
      String scheme,
      String caseName,
      byte[] bytes)
      throws Exception {
    String key = receiptKey(photo.folder, caseName);
    check(photo.uri.toString().equals(scheme + "://" + key), "archive URI for " + caseName);
    boolean legacy = scheme.equals("archive");
    File previewDir = new File(context.getFilesDir(), legacy ? "archive" : "e2-previews");
    check(previewDir.isDirectory() || previewDir.mkdir(), "create fixture preview directory");
    File preview = new File(previewDir, key + (legacy ? ".webp" : "-thumb.webp"));
    Files.write(preview.toPath(), bytes);
    check(preview.equals(repository.sourcePreview(photo).file), "preview provider for " + caseName);
    File originals = new File(context.getCacheDir(), "originals");
    check(originals.isDirectory() || originals.mkdir(), "create fixture original cache");
    File cached = new File(originals, ArchiveStore.key(photo) + ".jpg");
    Files.write(cached.toPath(), bytes);
    checkOriginal(context, photo, bytes);
    if (legacy) {
      byte[] different = bytes.clone();
      different[0] ^= 1;
      Files.write(cached.toPath(), different);
      checkLegacyUnavailable(context, photo);
      check(
          Arrays.equals(different, Files.readAllBytes(cached.toPath())),
          "cache miss rewrote original");
      Files.delete(cached.toPath());
      checkLegacyUnavailable(context, photo);
      check(!cached.exists(), "cache miss downloaded an original");
      try {
        new SharePreparation(context, repository).prepare(List.of(photo), true);
        throw new AssertionError("uncached legacy original was shared");
      } catch (OriginalCache.LegacyOriginalUnavailable expected) {
        File[] shares = new File(context.getCacheDir(), "shares").listFiles();
        check(shares != null && shares.length == 0, "failed share left a partial copy");
      }

      check(Arrays.equals(bytes, Files.readAllBytes(preview.toPath())), "old preview changed");
    }
  }

  private static void checkLegacyUnavailable(Context context, PhotoRepository.Photo photo)
      throws Exception {
    try {
      OriginalCache.obtain(context, photo);
      throw new AssertionError("uncached legacy original was opened");
    } catch (OriginalCache.LegacyOriginalUnavailable expected) {
      check(expected.getMessage().contains("IDrive e2の復元一覧"), "legacy recovery guidance missing");
    }
  }

  private static void checkOriginal(Context context, PhotoRepository.Photo photo, byte[] bytes)
      throws Exception {
    var recovered = OriginalCache.obtain(context, photo);
    check(
        Arrays.equals(bytes, Files.readAllBytes(new File(recovered.uri.getPath()).toPath())),
        "original data from " + photo.uri.getScheme());
  }

  private static void check(boolean valid, String label) {
    if (!valid) throw new AssertionError(label);
  }
}
