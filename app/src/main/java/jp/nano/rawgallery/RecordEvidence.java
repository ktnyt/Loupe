package jp.nano.rawgallery;

import android.content.ContentUris;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.IOException;
import java.util.*;
import jp.nano.rawgallery.camera.CameraImportLedger;

/** Evidence for reading UI records only. Never changes a move pin, receipt, or original. */
final class RecordEvidence {
  private RecordEvidence() {}

  enum Stage {
    SCOPE,
    MOVE_MISSING,
    MOVE_MULTIPLE,
    BINDING,
    PIN,
    LEDGER_MISSING,
    LEDGER_MULTIPLE,
    LEDGER_CONFLICT,
    RECEIPT,
    BUSY,
    DOCUMENT,
    MEDIA_QUERY,
    MEDIA_CONFLICT,
    OPEN,
    WITNESS,
    READ,
    DIGEST,
    RECHECK,
    ACCESS,
    OTHER;

    String field() {
      return "reject_" + name().toLowerCase(Locale.ROOT);
    }
  }

  // Optional breakdown of the first failed check. Keep the v370 stage totals intact.
  enum Detail {
    MOVE_MISSING_LEGACY,
    MOVE_MISSING_MODERN,
    MEDIA_ID,
    MEDIA_MISSING,
    MEDIA_OWNER_UNKNOWN,
    MEDIA_OTHER_OWNER,
    MEDIA_PENDING,
    MEDIA_TRASHED,
    MEDIA_SIZE_UNKNOWN,
    MEDIA_FOLDER,
    MEDIA_FORMAT,
    MEDIA_VOLUME,
    MEDIA_PATH,
    MEDIA_SIZE;

    String field() {
      return "detail_" + name().toLowerCase(Locale.ROOT);
    }
  }

  static final class Trace {
    final int[] details = new int[Detail.values().length];

    void detail(Detail reason) {
      details[reason.ordinal()]++;
    }

    Stage stage = Stage.OTHER;
    Map<String, List<LegacyArchiveMoveProof.IndexedReceipt>> archive = Map.of();
    int legacy, persisted, different, conflicting;
    final int[] counts = new int[Stage.values().length];

    void require(boolean ok, Stage at) throws IOException {
      if (!ok) {
        stage = at;
        throw new IOException("Photo record proof incomplete");
      }
    }

    void failed(Exception error) {
      if (error instanceof SecurityException) stage = Stage.ACCESS;
      if (error instanceof PhotoMove.Failure failure
          && PhotoMoveState.FailureReason.SHA_MISMATCH.code().equals(failure.reason))
        stage = Stage.DIGEST;
      counts[stage.ordinal()]++;
    }

    void log(int candidates, int verified, int selected, int shared, int rejected) {
      var fields =
          new ArrayList<Object>(
              List.of(
                  "candidates",
                  candidates,
                  "verified",
                  verified,
                  "selected",
                  selected,
                  "shared",
                  shared,
                  "rejected",
                  rejected,
                  "persisted",
                  persisted,
                  "different_references",
                  different,
                  "conflicting_references",
                  conflicting,
                  "legacy_verified",
                  legacy));
      for (var s : Stage.values()) {
        fields.add(s.field());
        fields.add(counts[s.ordinal()]);
      }
      for (var detail : Detail.values()) {
        fields.add(detail.field());
        fields.add(details[detail.ordinal()]);
      }
      DiagnosticLog.event("records.recovered", DiagnosticLog.parent(), fields.toArray());
    }
  }

  record Proof(PhotoMoveStore.StagedAlias receipt, long bytes, String sha) {}

  static Proof resolve(
      PhotoMoveStore store,
      CameraImportLedger ledger,
      PhotoRecordRecovery.Candidate old,
      PhotoRepository.Photo photo,
      Trace trace)
      throws IOException {
    trace.stage = Stage.SCOPE;
    String path = PhotoRepository.cameraSyncDocumentPath(photo.uri);
    String volume = GalleryRemount.volume(photo.uri);
    if (path == null) path = photo.folder + photo.name;
    trace.require(
        volume != null
            && path.startsWith("Pictures/CameraSync/")
            && path.endsWith("/" + photo.name)
            && PhotoIdentityIndex.path(photo).equals(old.path()),
        Stage.SCOPE);
    trace.stage = Stage.RECEIPT;
    var aliases = store.stagedDestinations(null, volume + ":" + path);
    boolean missing = aliases.isEmpty();
    if (missing && old.legacy()) {
      Uri file = Uri.parse(old.target());
      trace.require(
          "media".equals(file.getAuthority()) && volume.equals(PhotoStorage.volumeOf(file)),
          Stage.BINDING);
      Uri image =
          ContentUris.withAppendedId(
              MediaStore.Images.Media.getContentUri(volume), ContentUris.parseId(file));
      aliases = store.legacyRecordDestinations(file.toString(), image.toString());
    }
    if (aliases.isEmpty())
      trace.detail(old.legacy() ? Detail.MOVE_MISSING_LEGACY : Detail.MOVE_MISSING_MODERN);
    trace.require(!aliases.isEmpty(), Stage.MOVE_MISSING);
    trace.require(aliases.size() == 1, Stage.MOVE_MULTIPLE);
    var receipt = aliases.get(0);
    var pin = receipt.pin();
    Uri target = Uri.parse(receipt.target());
    trace.stage = Stage.BINDING;
    trace.require(
        old.target().equals(PhotoMove.galleryUri(target).toString())
            && volume.equals(pin.volume())
            && volume.equals(PhotoStorage.volumeOf(target)),
        Stage.BINDING);
    long added = 0;
    if (old.legacy()) {
      var row = PhotoMoveRevision.decodePublished(pin.version());
      trace.require(
          row != null
              && pin.generationAdded() != null
              && pin.generationModified() != null
              && pin.generationAdded() == row.generationAdded()
              && pin.generationModified() == row.generationModified()
              && (row.path() + row.name()).equals(path)
              && row.bytes() == photo.size
              && row.bytes() > 0
              && old.birth()
                  .equals(
                      PhotoIdentity.tagLocationVersion(
                          old.target(),
                          row.bytes(),
                          row.modified(),
                          SyncPolicy.secondsToMillis(row.added()),
                          0)),
          Stage.PIN);
      added = row.added();
    } else trace.require(PhotoRecordRecovery.matches(old, receipt), Stage.PIN);
    if (!missing) {
      trace.require(
          receipt.bytes() == photo.size
              && receipt.bytes() > 0
              && receipt.sha() != null
              && receipt.sha().matches("[0-9a-f]{64}"),
          Stage.RECEIPT);
      return new Proof(receipt, receipt.bytes(), receipt.sha());
    }
    // Version 5 stored the exact destination and pinned revision but no digest or path.
    // Recover the digest only from the single matching, already committed import.
    trace.stage = Stage.LEDGER_MISSING;
    String[] refs = {
      receipt.target(),
      old.target(),
      PhotoMove.aggregate(target),
      ContentUris.withAppendedId(
              MediaStore.Files.getContentUri("external"), ContentUris.parseId(target))
          .toString()
    };
    var entries = ledger.moveContents(null, refs);
    trace.require(!entries.isEmpty(), Stage.LEDGER_MISSING);
    trace.require(entries.size() == 1, Stage.LEDGER_MULTIPLE);
    var content = entries.get(0);
    trace.require(
        receipt.target().equals(content.uri())
            && content.createdAt() > 0
            && content.createdAt() / 1000 <= added
            && content.storedBytes() == photo.size
            && content.storedSha().matches("[0-9a-f]{64}")
            && content.sourceSha().matches("[0-9a-f]{64}")
            && ledger.hasReceipt(content),
        Stage.LEDGER_CONFLICT);
    return new Proof(receipt, content.storedBytes(), content.storedSha());
  }
}
