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
    try (var db = android.database.sqlite.SQLiteDatabase.create(null)) {
      PhotoIdentityIndex.create(db);
      var known =
          new PhotoRepository.Photo(
              Uri.parse("content://media/1111-2222/file/1"), "same.jpg", folder, 100, 25, 0);
      var unknown =
          new PhotoRepository.Photo(
              Uri.parse("content://media/3333-4444/file/1"), "same.jpg", folder, 100, 25, 0);
      var id = new PhotoIdentity("known-key", "known-source");
      PhotoIdentityIndex.save(db, known, id, null);
      var candidates = new java.util.HashMap<String, PhotoRepository.Photo>();
      candidates.put(PhotoIdentityIndex.path(known), known);
      candidates.put(PhotoIdentityIndex.path(unknown), unknown);
      PhotoIdentityIndex.attachKnown(db, candidates);
      require(
          candidates.size() == 1
              && id.equals(candidates.get(PhotoIdentityIndex.path(known)).movedIdentity)
              && android.database.DatabaseUtils.queryNumEntries(db, "local_photos") == 1,
          "another card with identical legacy fields cannot borrow or create an identity");
    }
    checkMovedBursts(context, folder);
    checkJpegPublication();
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

      try (var db = android.database.sqlite.SQLiteDatabase.create(null);
          GalleryIndex index = new GalleryIndex(context)) {
        index.onCreate(db);
        var albums = EarlyGallery.albums(context, db, List.of());
        require(albums.size() == 1 && albums.get(0).count == 1, "new album");
        require(albums.get(0).folder.equals(folder) && albums.get(0).cover == photo, "album cover");
        String insert =
            "INSERT INTO photos (ordinal,album_folder,uri,name,folder,size,modified,taken) ";
        db.execSQL(
            "WITH RECURSIVE ids(n) AS (SELECT 0 UNION ALL SELECT n+1 FROM ids WHERE n<11748) "
                + insert
                + "SELECT n,?, 'file:///test/'||n, 'old'||n||'.jpg', ?,12,10,?-n FROM ids",
            new Object[] {folder, folder, photo.taken - 1000});
        long started = android.os.SystemClock.elapsedRealtimeNanos();
        var updated = EarlyGallery.albums(context, db, List.of()).get(0);
        long elapsed = android.os.SystemClock.elapsedRealtimeNanos() - started;
        require(updated.count == 11750 && updated.cover == photo, "early cover and indexed count");
        var timing = new android.os.Bundle();
        timing.putLong("album_11750_summary_ns", elapsed);
        instrumentation.sendStatus(0, timing);
        db.execSQL(
            insert + "VALUES (?,?,?,?,?,?,?,?)",
            new Object[] {
              11749,
              folder,
              photo.uri.toString(),
              photo.name,
              folder,
              photo.size + 1,
              photo.modified,
              photo.taken - 2000
            });
        var replaced = EarlyGallery.albums(context, db, List.of()).get(0);
        require(
            replaced.count == 11750 && replaced.cover == photo,
            "replace rather than double count an old revision");
      }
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

      checkLiveMerge(context, photo, uri);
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

  private static void checkJpegPublication() {
    for (int number : new int[] {0, 3}) {
      byte[] tiff =
          BurstMakerNoteFixture.tiff(
              BurstMakerNoteFixture.makerNote(true, 3, number == 0 ? 0 : 1, number), false);
      byte[] jpeg =
          BurstMakerNoteFixture.jpeg(
              new byte[] {(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xda}, tiff);
      var header = new EarlyPublication.Header("frame.JPEG", jpeg.length);
      header.append(jpeg, jpeg.length);
      var metadata = header.metadata();
      require(
          metadata != null
              && metadata.model.equals("Loupe Fixture")
              && metadata.taken > 0
              && metadata.burstFrame.number() == number,
          "JPEG EXIF with and without numbering");
      var partial = new EarlyPublication.Header("frame.jpg", jpeg.length);
      partial.append(jpeg, jpeg.length - 3);
      require(partial.metadata() == null, "incomplete JPEG EXIF waits for inspection");
    }
  }

  private static void checkLiveMerge(Context context, PhotoRepository.Photo first, Uri source)
      throws Exception {
    var resolver = context.getContentResolver();
    var values = new ContentValues();
    values.put(MediaStore.MediaColumns.DISPLAY_NAME, "early-next.jpg");
    values.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
    values.put(MediaStore.MediaColumns.RELATIVE_PATH, first.folder);
    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
    Uri row = resolver.insert(MediaStore.Images.Media.getContentUri(PhotoStorage.PRIMARY), values);
    require(row != null, "insert second frame");
    PhotoRepository.Photo second = null;
    try (ArchiveStore store = new ArchiveStore(context)) {
      try (var in = resolver.openInputStream(source);
          var out = resolver.openOutputStream(row)) {
        byte[] buf = new byte[4096];
        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
      }
      values.clear();
      values.put(MediaStore.MediaColumns.IS_PENDING, 0);
      require(resolver.update(row, values, null, null) == 1, "publish second frame");
      second = read(context, row, first.folder);
      checkUnindexedTransfer(context, first, second);
      var metadata = new ArchiveStore.RawMetadata("OM-1", first.taken);
      store.writeIndexMetadata(
          List.of(
              new ArchiveStore.IndexMetadata(
                  first.archiveKey(), metadata, true, new RawPreview.BurstFrame(1, 1)),
              new ArchiveStore.IndexMetadata(
                  second.archiveKey(), metadata, true, new RawPreview.BurstFrame(1, 2))),
          () -> false);
      int[] fresh = {0, 1};
      EarlyGallery.groupPending(
          context, List.of(first, second), List.of(0, 1), 0, 1, fresh, java.util.Map.of());
      require(fresh[0] != fresh[1], "new rows cannot inherit an old burst by name and date");
      first = first.withIdentity(new PhotoIdentity(first.archiveKey(), first.tagSource()));
      second = second.withIdentity(new PhotoIdentity(second.archiveKey(), second.tagSource()));
      EarlyGallery.add(first);
      EarlyGallery.add(second);
      var onlyEarly = load(context, first.folder, "すべて");
      int saved = BurstGapSettings.readMillis(SettingsRepository.open(context));
      require(
          onlyEarly.burstGapMillis == saved && onlyEarly.bundles.size() == (saved == 0 ? 2 : 1),
          "open a burst before first index publication");
      for (int gap : new int[] {1, 0}) {
        var snapshot = new GalleryIndex.Snapshot();
        snapshot.photos.add(sibling(first.folder, "older.jpg", first.taken - 5000));
        snapshot.bundles.add(List.of(0));
        snapshot.burstGapMillis = gap;
        EarlyGallery.merge(context, snapshot, first.folder, "すべて", null);
        require(
            snapshot.photos.size() == 3
                && snapshot.photos.get(0) == first
                && snapshot.photos.get(1) == second,
            "both early frames in gallery order");
        require(
            snapshot.bundles.equals(
                gap == 0
                    ? List.of(List.of(0), List.of(1), List.of(2))
                    : List.of(List.of(0, 1), List.of(2))),
            "only early rows join when grouping is enabled");
      }
    } finally {
      if (second != null) {
        EarlyGallery.published(List.of(second));
        try (ArchiveStore store = new ArchiveStore(context)) {
          store
              .getWritableDatabase()
              .delete(
                  "metadata",
                  "key IN (?,?)",
                  new String[] {first.archiveKey(), second.archiveKey()});
        }
      }
      resolver.delete(row, null, null);
    }
  }

  private static void checkUnindexedTransfer(
      Context context, PhotoRepository.Photo first, PhotoRepository.Photo second) throws Exception {
    List<PhotoRepository.Photo> frames = List.of(first, second);
    for (int i = 0; i < frames.size(); i++) {
      byte[] bytes =
          BurstMakerNoteFixture.tiff(BurstMakerNoteFixture.makerNote(true, 3, 1, i + 1), true);
      var header = new EarlyPublication.Header("frame.ORF", bytes.length);
      header.append(java.util.Arrays.copyOf(bytes, 16), 16);
      header.append(java.util.Arrays.copyOfRange(bytes, 16, bytes.length), bytes.length - 16);
      var frame = frames.get(i);
      EarlyGallery.add(frame, header.metadata());
    }
    require(earlyGroups(context, first.folder) == 1, "fresh verified imports before cache writes");
    var sourceRevision = first.mediaRevision;
    var indexedOrf =
        new PhotoRepository.Photo(
            first.uri,
            "frame.ORF",
            "Pictures/CameraSync/Test/",
            first.size,
            first.modified,
            first.taken,
            first.added,
            0,
            null,
            null,
            new ShareSourceRevision(
                sourceRevision.epoch(), sourceRevision.added(), sourceRevision.modified()));
    require(
        EarlyGallery.captureFor(indexedOrf, EarlyGallery.recentCaptures()) != null,
        "primary MediaStore index retains the source generation");
    EarlyGallery.published(List.of(first));
    var partial = new GalleryIndex.Snapshot();
    partial.photos.add(first);
    partial.bundles.add(List.of(0));
    partial.burstGapMillis = 1;
    EarlyGallery.merge(context, partial, first.folder, "すべて", null);
    require(
        partial.photos.size() == 2 && partial.bundles.size() == 1,
        "pending frame joins its indexed neighbour");
    EarlyGallery.published(frames);
    var destination =
        new MediaRevision(
            ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri("abcd-1234"), 901),
            "card-epoch",
            4,
            7);
    var moved =
        new PhotoRepository.Photo(
            ContentUris.withAppendedId(MediaStore.Files.getContentUri("abcd-1234"), 901),
            second.name,
            second.folder,
            second.size,
            second.modified,
            second.taken,
            second.added,
            0,
            new PhotoIdentity("missing-" + UUID.randomUUID(), second.tagSource()),
            destination);
    EarlyGallery.add(second);
    EarlyGallery.move(second.uri, second.mediaRevision, moved.movedIdentity, moved);
    var secondHeader = new EarlyPublication.Header("frame.ORF", 1024);
    byte[] secondData =
        BurstMakerNoteFixture.tiff(BurstMakerNoteFixture.makerNote(true, 3, 1, 2), true);
    secondHeader.append(secondData, secondData.length);
    require(
        EarlyGallery.captured(second, secondHeader.metadata()),
        "a late capture follows the verified move");
    try {
      int[] groups = {0, 1};
      EarlyGallery.groupPending(
          context,
          List.of(first, moved),
          List.of(0, 1),
          1,
          1,
          groups,
          EarlyGallery.recentCaptures());
      require(groups[0] == groups[1], "cross-volume handoff after index publication");
      var changed =
          new MediaRevision(
              destination.canonical(),
              destination.epoch(),
              destination.added(),
              destination.modified() + 1);
      require(!EarlyGallery.recentCaptures().containsKey(changed), "revision mismatch");
    } finally {
      EarlyGallery.published(List.of(moved));
    }
    require(
        moved.movedIdentity.equals(EarlyGallery.movedSource(second)),
        "source still on screen after destination-only index commit");
    var old = second.mediaRevision;
    var replaced =
        new PhotoRepository.Photo(
            second.uri,
            second.name,
            second.folder,
            second.size,
            second.modified,
            second.taken,
            second.added,
            0,
            null,
            new MediaRevision(old.canonical(), old.epoch(), old.added(), old.modified() + 1));
    require(EarlyGallery.movedSource(replaced) == null, "never hand off a replaced source");
  }

  private static int earlyGroups(Context context, String folder) {
    var snapshot = new GalleryIndex.Snapshot();
    snapshot.photos.add(sibling(folder, "older.jpg", 1));
    snapshot.bundles.add(List.of(0));
    snapshot.burstGapMillis = 1;
    EarlyGallery.merge(context, snapshot, folder, "すべて", null);
    require(snapshot.photos.size() == 3, "two pending rows and an indexed row");
    return snapshot.bundles.size() - 1;
  }

  private static void checkMovedBursts(Context context, String folder) throws Exception {
    long time = 1_700_000_000_000L;
    var photos = new java.util.ArrayList<PhotoRepository.Photo>();
    var batch = new java.util.ArrayList<ArchiveStore.IndexMetadata>();
    for (int i = 0; i < 6; i++) {
      String name = "frame" + i + ".ORF";
      var original = sibling(folder, name, time);
      var target =
          new PhotoRepository.Photo(
                  ContentUris.withAppendedId(MediaStore.Files.getContentUri("abcd-1234"), 5100 + i),
                  name,
                  folder,
                  1,
                  55,
                  time)
              .withIdentity(new PhotoIdentity(original.archiveKey(), original.tagSource()));
      photos.add(target);
      if (i == 5) continue;
      var frame =
          i < 3 ? new RawPreview.BurstFrame(1, i == 2 ? 4 : i + 1) : RawPreview.BurstFrame.NONE;
      batch.add(
          new ArchiveStore.IndexMetadata(
              original.archiveKey(),
              new ArchiveStore.RawMetadata("OM-1", time + (i < 3 ? i * 1000 : 3000)),
              true,
              frame));
    }
    try (ArchiveStore store = new ArchiveStore(context)) {
      store.writeIndexMetadata(batch, () -> false);
      try {
        int[] ids = {0, 1, 2, 3, 4, 5};
        EarlyGallery.groupPending(
            context, photos, List.of(5, 4, 3, 2, 1, 0), 0, 1, ids, java.util.Map.of());
        require(ids[0] == ids[1] && ids[1] != ids[2], "moved frame numbers, gap and missing frame");
        require(
            ids[2] != ids[3] && ids[3] == ids[4] && ids[4] != ids[5], "time fallback and unknown");
        int[] off = {0, 1, 2, 3, 4, 5};
        EarlyGallery.groupPending(
            context, photos, List.of(0, 1, 2, 3, 4, 5), 0, 0, off, java.util.Map.of());
        require(off[0] != off[1] && off[3] != off[4], "grouping disabled");
        int[] interrupted = {0, 1, 2, 3, 4, 5};
        EarlyGallery.groupPending(
            context, photos, List.of(0, 5, 1, 2, 3, 4), 0, 1, interrupted, java.util.Map.of());
        require(interrupted[0] != interrupted[1], "unknown row cannot bridge bursts");
      } finally {
        for (var item : batch)
          store.getWritableDatabase().delete("metadata", "key=?", new String[] {item.key()});
      }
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

  static PhotoRepository.Photo read(Context context, Uri uri, String folder) throws Exception {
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
