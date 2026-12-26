package jp.nano.rawgallery;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Exercises the published summary table without relying on device mount timing. */
final class RemovableAlbumPersistenceChecks {
  private static final String CARD = "1234-abcd";
  private static final String OTHER_CARD = "5678-efab";
  private static final String ALBUM = "DCIM/SD/", OTHER_ALBUM = "Pictures/Other/";
  private static final long NOW = 1_000_000;

  static String run(Context context) {
    Context granted =
        new ContextWrapper(context) {
          @Override
          public Context getApplicationContext() {
            return this;
          }

          @Override
          public int checkSelfPermission(String permission) {
            return PackageManager.PERMISSION_GRANTED;
          }
        };
    try (GalleryIndex index = new GalleryIndex(granted);
        SQLiteDatabase db = SQLiteDatabase.create(null)) {
      index.onCreate(db);
      var card = photo("content://media/" + CARD + "/file/1", ALBUM);
      var second = photo("content://media/" + CARD + "/file/2", ALBUM);
      var otherCard = photo("content://media/" + OTHER_CARD + "/file/1", OTHER_ALBUM);
      var primary = photo("content://media/external/file/1", "DCIM/Internal/");
      var document =
          photo(
              "content://com.android.externalstorage.documents/tree/1234-ABCD%3ATest/document/1234-ABCD%3ATest%2Ftest.jpg",
              "Test/");
      var archive = photo("archive://item", "Pictures/Archived/");
      checkSharedFolder(db);
      deletionDuringGenerationChange(db, card);
      publish(db, NOW, Set.of(CARD), true, card, second, primary, document, archive);
      check(placeholders(db, NOW).isEmpty(), "successful SD scan has no unavailable album");

      // An independent complete scan of another card cannot retire or claim this card.
      long unavailable = NOW + 10;
      publish(db, unavailable, Set.of(OTHER_CARD), true, otherCard, primary, document);
      check(
          placeholders(db, unavailable).equals(List.of(ALBUM + "2")), "only exact prior SD group");
      try (Cursor rows = db.rawQuery("SELECT COUNT(*) FROM photos", null)) {
        check(rows.moveToFirst() && rows.getInt(0) == 0, "no stored photo IDs in summaries");
      }

      // A stable-looking but incomplete remount may precede Android's media scan.
      publish(db, unavailable + 1, Set.of(CARD, OTHER_CARD), true, otherCard);
      check(
          placeholders(db, unavailable + 1).equals(List.of(ALBUM + "2")), "remount grace retained");
      long expires = unavailable + RemovableGalleryAlbums.GRACE_MILLIS;
      publish(db, expires - 1, Set.of(OTHER_CARD), true, otherCard);
      check(placeholders(db, expires - 1).equals(List.of(ALBUM + "2")), "retry cannot renew grace");
      check(placeholders(db, expires).isEmpty(), "placeholder expired even without a rebuild");
      check(
          RemovableGalleryAlbums.retryDelay(context, db, expires) == -1,
          "no scheduled retries after expiry");
      var absent = new RemountState.Inventory(Set.of(OTHER_CARD), Set.of(OTHER_CARD), true);
      check(
          !RemovableGalleryAlbums.needsReconciliation(db, absent, expires - 1),
          "do not rescan an absent card during grace");
      check(
          RemovableGalleryAlbums.needsReconciliation(
              db, new RemountState.Inventory(Set.of(CARD), Set.of(), true), expires - 1),
          "retry after mount");
      check(
          RemovableGalleryAlbums.needsReconciliation(
              db, new RemountState.Inventory(Set.of(), Set.of(CARD), true), expires - 1),
          "retry when listed");
      check(
          RemovableGalleryAlbums.needsReconciliation(
              db, new RemountState.Inventory(Set.of(), Set.of(), false), expires - 1),
          "retry if inventory incomplete");
      check(
          RemovableGalleryAlbums.needsReconciliation(db, absent, expires),
          "expiry wake-up can reconcile");
      publish(db, expires, Set.of(OTHER_CARD), true, otherCard);
      check(
          !RemovableGalleryAlbums.needsReconciliation(db, absent, expires),
          "expired history was pruned");

      // Matching rows reactivate the group immediately and a later healthy scan honors edits.
      publish(db, expires, Set.of(CARD, OTHER_CARD), true, card, otherCard);
      check(placeholders(db, expires).isEmpty(), "same-volume recovery clears unavailable state");
      long mountedMiss = expires + 1;
      publish(db, mountedMiss, Set.of(CARD, OTHER_CARD), true, otherCard);
      check(
          placeholders(db, mountedMiss).equals(List.of(ALBUM + "1")),
          "a complete-looking partial cursor keeps the missing SD group for one retry");
      publish(db, mountedMiss + 1, Set.of(CARD, OTHER_CARD), true, card, otherCard);
      check(
          placeholders(db, mountedMiss + 1).isEmpty(),
          "partial cursor recovery restores live album");

      long deletion = mountedMiss + 2;
      publish(db, deletion, Set.of(CARD, OTHER_CARD), true, otherCard);
      long confirmed = deletion + RemovableGalleryAlbums.MOUNTED_RETRY_MILLIS;
      publish(db, confirmed, Set.of(CARD, OTHER_CARD), true, otherCard);
      publish(db, confirmed + 1, Set.of(OTHER_CARD), true, otherCard);
      check(placeholders(db, confirmed + 1).isEmpty(), "stable deletion is authoritative");

      publish(db, confirmed + 2, Set.of(CARD), true, card);
      publish(db, confirmed + 3, Set.of(), false);
      publish(db, confirmed + 4, Set.of(), true);
      check(
          placeholders(db, confirmed + 4).isEmpty(),
          "revoked or partial media access clears history");

      // Version 4 was published by v151. Derive summaries from its cached photo paths.
      db.execSQL("DROP TABLE removable_albums");
      for (var photo : List.of(card, second, document, archive, primary))
        db.execSQL(
            "INSERT INTO photos(uri,album_folder) VALUES(?,?)",
            new Object[] {photo.uri.toString(), photo.albumFolder()});
      index.onUpgrade(db, 4, 5);
      db.delete("photos", null, null);
      publish(db, confirmed + 5, Set.of(), true);
      check(
          placeholders(db, confirmed + 5).equals(List.of(ALBUM + "2")),
          "v4 index seeds only SD media");
      var sameFolder = photo("content://media/" + OTHER_CARD + "/file/2", ALBUM);
      publish(db, confirmed + 6, Set.of(OTHER_CARD), true, sameFolder);
      publish(db, confirmed + 7, Set.of(), true);
      check(
          placeholders(db, confirmed + 7).equals(List.of(ALBUM + "2")),
          "same-path absent cards contribute one exact summary rather than a combined count");
      String sharedFolder = "Pictures/CameraSync/Shared/";
      String tree = "content://com.android.externalstorage.documents/tree/1234-ABCD%3APictures";
      var originalMedia = photo("content://media/" + CARD + "/file/3", sharedFolder);
      var replacementDocument =
          photo(
              tree + "/document/1234-ABCD%3APictures%2FCameraSync%2FShared%2Ftest.jpg",
              "1234-ABCD:" + sharedFolder);
      var anotherMedia =
          new PhotoRepository.Photo(
              Uri.parse("content://media/" + CARD + "/file/4"),
              "another.jpg",
              sharedFolder,
              32,
              60,
              0);
      check(
          PhotoIdentityIndex.path(originalMedia)
              .equals(PhotoIdentityIndex.path(replacementDocument)),
          "SAF and MediaStore fixture share the physical photo");
      long treeSeen = confirmed + 8;
      publish(db, treeSeen, Set.of(CARD), true, originalMedia, anotherMedia);
      // The latest visible snapshot now uses SAF for one of the same physical files.
      publish(
          db, treeSeen + 1, Set.of(CARD), true, Set.of(tree), replacementDocument, anotherMedia);
      publish(db, treeSeen + 2, Set.of(), true, Set.of(tree));
      check(
          placeholders(db, treeSeen + 2, Set.of(tree)).contains(sharedFolder + "2"),
          "same photo counted once after MediaStore to SAF override");
      check(
          placeholders(db, treeSeen + 2).contains(sharedFolder + "1"),
          "without the exact read grant the SAF count is hidden immediately");
      check(
          placeholders(db, treeSeen + 2, Set.of(tree), false).equals(List.of(sharedFolder + "1")),
          "SAF-only user retains the exact permitted tree without MediaStore metadata");
      publish(db, treeSeen + 3, Set.of(), true);
      check(
          placeholders(db, treeSeen + 3, Set.of(tree)).contains(sharedFolder + "1"),
          "revocation removes old SAF summaries even if an exact tree is authorized again");

      // A good MediaStore cursor cannot confirm a missing tree, even on the same card.
      long sourceCheck = treeSeen + 4;
      publish(db, sourceCheck, Set.of(CARD), true, Set.of(tree), replacementDocument, anotherMedia);
      publish(db, sourceCheck + 1, Set.of(CARD), true, Set.of(tree));
      long afterShortGrace = sourceCheck + 1 + RemovableGalleryAlbums.MOUNTED_RETRY_MILLIS;
      check(
          placeholders(db, afterShortGrace, Set.of(tree)).contains(sharedFolder + "1"),
          "only the failed SAF source outlasts the complete MediaStore scan");
      publish(db, afterShortGrace + 1, Set.of(), false, Set.of(tree), replacementDocument);
      long treeRemoval = afterShortGrace + 2;
      RemovableGalleryAlbums.reconcile(
          db,
          new PhotoRepository.Scan(List.of(), Set.of(), Set.of(tree)),
          false,
          Set.of(tree),
          treeRemoval);
      check(
          placeholders(db, treeRemoval, Set.of(tree), false).equals(List.of(sharedFolder + "1")),
          "complete SAF scan keeps one short confirmation window");
      check(
          placeholders(
                  db,
                  treeRemoval + RemovableGalleryAlbums.MOUNTED_RETRY_MILLIS,
                  Set.of(tree),
                  false)
              .isEmpty(),
          "complete SAF scan expires missing album");

      // The temporary tile sorts against fresh live covers using its last observed sort time.
      long orderCheck = treeRemoval + RemovableGalleryAlbums.GRACE_MILLIS;
      publish(db, orderCheck, Set.of(CARD), true, card);
      publish(db, orderCheck + 1, Set.of(), true);
      try (Cursor rows =
          db.rawQuery(
              RemovableGalleryAlbums.UNAVAILABLE_QUERY_PREFIX
                  + "SELECT folder,position FROM unavailable WHERE folder=?4",
              new String[] {Long.toString(orderCheck + 1), "\n\n", "1", ALBUM})) {
        check(
            rows.moveToFirst() && rows.getLong(1) == card.sortTime(),
            "saved album position is based on the original cover time");
      }
    }
    return "v151 migration, exact SD volume, remount and expiry, deletion during generation change, permissions";
  }

  private static void checkSharedFolder(SQLiteDatabase db) {
    for (var order : List.of(List.of(CARD, OTHER_CARD), List.of(OTHER_CARD, CARD))) {
      db.delete("photos", null, null);
      for (String volume : order)
        db.execSQL(
            "INSERT INTO photos(album_folder,uri) VALUES(?,?)",
            new Object[] {ALBUM, "content://media/" + volume + "/file/1"});
      check(GalleryIndex.containsAlbumOn(db, ALBUM, CARD), "tap survives either cover order");
      check(
          !GalleryIndex.containsAlbumOn(db, OTHER_ALBUM, CARD),
          "another folder cannot release tap");
      db.delete("photos", "uri=?", new String[] {"content://media/" + CARD + "/file/1"});
      check(!GalleryIndex.containsAlbumOn(db, ALBUM, CARD), "replacement card cannot release tap");
    }
    db.delete("photos", null, null);
  }

  private static void deletionDuringGenerationChange(
      SQLiteDatabase db, PhotoRepository.Photo card) {
    publish(db, NOW, Set.of(CARD), true, card);
    long miss = NOW + 1;
    long confirmed = miss + RemovableGalleryAlbums.MOUNTED_RETRY_MILLIS;
    publish(db, miss, Set.of(), true);
    publish(db, confirmed, Set.of(CARD), true);
    check(
        placeholders(db, confirmed).equals(List.of(ALBUM + "1")),
        "publishing a generation-changing deletion as incomplete leaves the long grace in place");

    publish(db, confirmed + 1, Set.of(CARD), true, card);
    var generations =
        List.of(
                new PhotoRepository.MediaState("epoch", 30),
                new PhotoRepository.MediaState("epoch", 31),
                new PhotoRepository.MediaState("epoch", 31))
            .iterator();
    var deletion =
        PhotoRepository.readRemovableMedia(generations::next, unused -> Map.of(), () -> null);
    check(deletion != null && deletion.photos().isEmpty(), "deleted rows stay absent");
    long reread = confirmed + 2;
    publish(db, reread, deletion.complete() ? Set.of(CARD) : Set.of(), true);
    check(placeholders(db, reread).equals(List.of(ALBUM + "1")), "retain the short mounted grace");
    long expiry = reread + RemovableGalleryAlbums.MOUNTED_RETRY_MILLIS;
    publish(db, expiry, Set.of(CARD), true);
    check(placeholders(db, expiry).isEmpty(), "stable reread confirms the deletion on time");

    var changedEpoch =
        List.of(
                new PhotoRepository.MediaState("old", 30),
                new PhotoRepository.MediaState("old", 31),
                new PhotoRepository.MediaState("new", 0))
            .iterator();
    check(
        PhotoRepository.readRemovableMedia(
                changedEpoch::next, unused -> Map.of("stale", card), () -> null)
            == null,
        "a changed epoch during the reread discards both snapshots");

    var churn =
        List.of(
                new PhotoRepository.MediaState("epoch", 30),
                new PhotoRepository.MediaState("epoch", 31),
                new PhotoRepository.MediaState("epoch", 32))
            .iterator();
    var snapshots =
        List.of(Map.of("stale", card), Map.<String, PhotoRepository.Photo>of()).iterator();
    var incomplete =
        PhotoRepository.readRemovableMedia(churn::next, unused -> snapshots.next(), () -> null);
    check(
        incomplete != null && !incomplete.complete() && incomplete.photos().isEmpty(),
        "continuous churn uses only the second snapshot and remains incomplete");

    var stableEpoch =
        List.of(
                new PhotoRepository.MediaState("epoch", 30),
                new PhotoRepository.MediaState("epoch", 31),
                new PhotoRepository.MediaState("epoch", 31))
            .iterator();
    var failed = Arrays.asList(Map.of("stale", card), null).iterator();
    check(
        PhotoRepository.readRemovableMedia(stableEpoch::next, unused -> failed.next(), () -> null)
            == null,
        "a null cursor during the reread discards the first snapshot");
  }

  private static PhotoRepository.Photo photo(String uri, String folder) {
    return new PhotoRepository.Photo(Uri.parse(uri), "test.jpg", folder, 32, 60, 0);
  }

  private static void publish(
      SQLiteDatabase db,
      long now,
      Set<String> volumes,
      boolean retain,
      PhotoRepository.Photo... photos) {
    publish(db, now, volumes, retain, Set.of(), photos);
  }

  private static void publish(
      SQLiteDatabase db,
      long now,
      Set<String> volumes,
      boolean retain,
      Set<String> grants,
      PhotoRepository.Photo... photos) {
    RemovableGalleryAlbums.reconcile(
        db, new PhotoRepository.Scan(List.of(photos), volumes, Set.of()), retain, grants, now);
  }

  private static List<String> placeholders(SQLiteDatabase db, long now) {
    return placeholders(db, now, Set.of());
  }

  private static List<String> placeholders(SQLiteDatabase db, long now, Set<String> grants) {
    return placeholders(db, now, grants, true);
  }

  private static List<String> placeholders(
      SQLiteDatabase db, long now, Set<String> grants, boolean retainMedia) {
    List<String> albums = new ArrayList<>();
    try (Cursor rows =
        db.rawQuery(
            RemovableGalleryAlbums.UNAVAILABLE_QUERY_PREFIX
                + GalleryIndex.LIVE_ALBUMS
                + " WHERE 0"
                + RemovableGalleryAlbums.UNAVAILABLE_ALBUMS,
            RemovableGalleryAlbums.graceArgs(now, grants, retainMedia))) {
      while (rows.moveToNext()) {
        check(rows.isNull(2), "placeholder lacks source URI");
        albums.add(rows.getString(0) + rows.getInt(1));
      }
    }
    return albums;
  }

  private static void check(boolean condition, String contract) {
    if (!condition) throw new AssertionError(contract);
  }
}
