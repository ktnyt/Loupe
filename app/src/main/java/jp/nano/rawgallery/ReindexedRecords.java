package jp.nano.rawgallery;

import android.content.ContentUris;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.IOException;
import java.util.*;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.camera.CameraImportLedger;

/** Display-only recovery when MediaStore has registered a new row or only SAF remains. */
final class ReindexedRecords {
  private ReindexedRecords() {}

  record Source(String key, String location, String version, String move, Uri uri) {}

  static Map<String, List<Source>> load(
      SQLiteDatabase db, RankingStore.Snapshot ranks, Set<String> shared, BooleanSupplier stopped)
      throws IOException {
    var result = new HashMap<String, List<Source>>();
    var selected = ranks.selectionDigests();
    if (selected.isEmpty() && shared.isEmpty()) return result;
    try (var rows =
        db.rawQuery(
            "SELECT archive_key,location,media_version,move_uri FROM local_photos WHERE location LIKE 'storage://%/Pictures/CameraSync/%'",
            null)) {
      while (rows.moveToNext()) {
        PhotoMove.check(stopped);
        String key = rows.getString(0);
        if (!shared.contains(key) && !selected.contains(PhotoKeyDigest.sha256(key))) continue;
        String location = rows.getString(1);
        int end = location.indexOf('\n');
        if (end < 1) continue;
        String path = location.substring(0, end);
        String version = rows.getString(2);
        String[] fields = version.split("\n", -1);
        String ref = fields.length == 4 && fields[0].equals("staged-birth") ? fields[1] : fields[0];
        result
            .computeIfAbsent(path, k -> new ArrayList<>())
            .add(new Source(key, location, version, rows.getString(3), Uri.parse(ref)));
      }
    }
    // An ID can be reused by another file after a MediaStore rebuild. Check even
    // unselected rows before trusting a legacy URI that has no generation pin.
    var legacy = new HashMap<String, Source>();
    var conflicts = new HashSet<String>();
    for (var list : result.values())
      for (var source : list) {
        if (source.version().startsWith("content://media/"))
          legacy.put(mediaReference(source.version()), source);
      }
    if (!legacy.isEmpty()) {
      try (var rows =
          db.rawQuery("SELECT archive_key,location,media_version FROM local_photos", null)) {
        while (rows.moveToNext()) {
          PhotoMove.check(stopped);
          String version = rows.getString(2);
          String uri = mediaReference(version);
          var expected = legacy.get(uri);
          if (expected != null
              && (!expected.key().equals(rows.getString(0))
                  || !expected.location().equals(rows.getString(1))
                  || !expected.version().equals(version))) conflicts.add(uri);
        }
      }
      for (var list : result.values())
        list.removeIf(s -> conflicts.contains(mediaReference(s.version())));
    }
    return result;
  }

  private static String mediaReference(String version) {
    int start = version.startsWith("staged-birth\n") ? "staged-birth\n".length() : 0;
    int end = version.indexOf('\n', start);
    if (end < 0) return "";
    return version.substring(start, end).replace("/images/media/", "/file/");
  }

  static Source choose(List<Source> sources, Set<String> visible, PhotoRepository.Photo photo) {
    if (sources == null || photo.size <= 0 || photo.modified <= 0) return null;
    Source only = null;
    for (var source : sources) {
      if (visible.contains(source.key())
          || !source.location().equals(PhotoIdentityIndex.location(photo))) continue;
      if (only != null) return null;
      only = source;
    }
    return only;
  }

  static String digest(
      Source old,
      PhotoRepository.Photo photo,
      PhotoMoveStore store,
      CameraImportLedger ledger,
      RecordEvidence.Trace trace)
      throws IOException {
    var uri = old.uri();
    String volume = Uri.parse(PhotoIdentityIndex.path(photo)).getAuthority();
    trace.require(
        volume != null
            && !PhotoStorage.PRIMARY.equals(volume)
            && VolumeUuid.normalize(volume) != null
            && "media".equals(uri.getAuthority())
            && volume.equals(PhotoStorage.volumeOf(uri))
            && old.location().equals(PhotoIdentityIndex.location(photo)),
        RecordEvidence.Stage.BINDING);
    long id = ContentUris.parseId(uri);
    var image = ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(volume), id);
    var file = PhotoMove.galleryUri(image);
    trace.require(
        (uri.equals(image) || uri.equals(file))
            && (old.move() == null || old.move().equals(file.toString())),
        RecordEvidence.Stage.BINDING);
    String path = Uri.parse(PhotoIdentityIndex.path(photo)).getPath();
    trace.require(
        path != null
            && path.startsWith("/Pictures/CameraSync/")
            && path.endsWith("/" + photo.name)
            && !path.contains("/../")
            && !path.contains("/./"),
        RecordEvidence.Stage.SCOPE);
    String[] refs = {
      image.toString(),
      file.toString(),
      PhotoMove.aggregate(image),
      ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), id).toString()
    };
    var entries = ledger.moveContents(null, refs);
    // A second MediaStore registration can use a collision key, while the import
    // still points at the first registration. Never match by the basename alone.
    if (entries.isEmpty()
        && old.move() == null
        && old.version().startsWith(file + "\n")
        && old.key()
            .equals(PhotoKeyDigest.sha256("location\n" + old.location() + "\n" + old.version()))) {
      String originalKey =
          PhotoKeyDigest.sha256(path.substring(1) + ":" + photo.size + ":" + photo.modified);
      String prefix = "\n" + photo.size + ":" + photo.modified + ":";
      String first;
      try (var rows =
          store
              .getReadableDatabase()
              .rawQuery(
                  "SELECT media_version FROM local_photos WHERE location=? AND archive_key=? AND move_uri IS NULL",
                  new String[] {old.location(), originalKey})) {
        trace.require(rows.moveToFirst(), RecordEvidence.Stage.LEDGER_MISSING);
        first = rows.getString(0);
        trace.require(!rows.moveToNext(), RecordEvidence.Stage.LEDGER_MULTIPLE);
      }
      var primary = Uri.parse(mediaReference(first));
      trace.require(
          first.startsWith(primary + prefix)
              && old.version().startsWith(file + prefix)
              && first.substring(first.indexOf('\n')).matches("\\n\\d+:\\d+:\\d+:-?\\d+")
              && !primary.equals(file)
              && volume.equals(PhotoStorage.volumeOf(primary))
              && Long.parseLong(first.split("\n")[1].split(":")[2])
                  < Long.parseLong(old.version().split("\n")[1].split(":")[2]),
          RecordEvidence.Stage.BINDING);
      var prior = new Source(originalKey, old.location(), first, null, primary);
      return digest(prior, photo, store, ledger, trace);
    }
    trace.require(
        entries.size() == 1,
        entries.isEmpty()
            ? RecordEvidence.Stage.LEDGER_MISSING
            : RecordEvidence.Stage.LEDGER_MULTIPLE);
    var item = entries.get(0);
    trace.require(
        (item.uri().equals(refs[0]) || item.uri().equals(refs[1]))
            && item.storedBytes() == photo.size
            && item.storedSha().matches("[0-9a-f]{64}")
            && ledger.hasReceipt(item)
            && !ledger.protectsStagedPhoto(item.uri()),
        RecordEvidence.Stage.LEDGER_CONFLICT);
    boolean birth = old.version().startsWith("staged-birth\n");
    if (!birth) {
      trace.require(
          old.version().startsWith(file + "\n" + photo.size + ":" + photo.modified + ":")
              && old.version().matches("[^\\n]+\\n\\d+:\\d+:-?\\d+:-?\\d+"),
          RecordEvidence.Stage.PIN);
      if (old.move() == null)
        trace.require(
            old.key()
                .equals(
                    PhotoKeyDigest.sha256(
                        path.substring(1) + ":" + photo.size + ":" + photo.modified)),
            RecordEvidence.Stage.BINDING);
      trace.require(ledger.uniqueRecordReceipt(item, photo.name), RecordEvidence.Stage.RECEIPT);
      // A later import may reuse the numeric ID of the vanished MediaStore row.
      long added = Long.parseLong(old.version().split("\n")[1].split(":")[2]);
      trace.require(
          item.createdAt() > 0
              && added > 0
              && (item.createdAt() / 1000 <= added / 1000
                  || (old.move() == null
                      && item.createdAt() / 1000 == photo.modified
                      && photo.modified == added / 1000 + 1)),
          RecordEvidence.Stage.LEDGER_CONFLICT);
    }
    var aliases = store.stagedDestinations(null, volume + ":" + path.substring(1));
    if (birth)
      trace.require(!aliases.isEmpty() && old.move() != null, RecordEvidence.Stage.MOVE_MISSING);
    for (var alias : aliases) {
      trace.require(
          alias.target().equals(item.uri())
              && alias.bytes() == photo.size
              && item.storedSha().equals(alias.sha())
              && (!birth
                  || PhotoRecordRecovery.matches(
                      new PhotoRecordRecovery.Candidate(
                          old.key(), old.version(), old.move(), false, false, path),
                      alias)),
          RecordEvidence.Stage.PIN);
    }
    return item.storedSha();
  }
}
