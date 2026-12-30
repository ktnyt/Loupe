package jp.nano.rawgallery;

import static jp.nano.rawgallery.camera.StagedLedgerChecks.require;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.IOException;
import java.util.Arrays;
import java.util.function.Predicate;
import jp.nano.rawgallery.camera.CameraImportLedger;
import jp.nano.rawgallery.camera.CameraPhotoPublisher;
import jp.nano.rawgallery.camera.HistoryDb;
import jp.nano.rawgallery.camera.StagedLedgerChecks;

/** Exercises real persisted folder grants on the debug emulator's generated CameraSync folders. */
final class StagedSafChecks {
  private static final String AUTHORITY = "com.android.externalstorage.documents";

  private StagedSafChecks() {}

  static void run(Instrumentation test, String target) throws Exception {
    require(!Environment.isExternalStorageManager(), "SAF checks require ordinary photo access");
    pendingWrapperScope();
    try (var fixture = new PhotoStorageChecks.Fixture(test.getTargetContext(), target);
        var ledger = fixture.ledger();
        var history = fixture.history();
        var journal = new PhotoMoveStore(fixture.isolatedContext(), true)) {
      var context = fixture.isolatedContext();
      byte[] firstJpeg = PhotoStorageChecks.jpeg(0xff1a9977);
      byte[] different = PhotoStorageChecks.jpeg(0xff7612c4);
      byte[] bytes = Arrays.copyOf(firstJpeg, Math.max(firstJpeg.length, different.length) + 1024);
      var source = fixture.source("sd-usb:", "HELD.JPG", bytes);
      Uri incoming = StagedLedgerChecks.stage(context, ledger, target, fixture.path, source, bytes);
      fixture.insert(target, "EXTERNAL.JPG", different);
      String leaf = fixture.path.substring(0, fixture.path.length() - 1);
      Activity activity = launch(test);
      Uri primaryTree = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "primary:" + leaf);
      String storageUuid =
          PhotoStorage.volumes(context).stream()
              .filter(volume -> target.equals(volume.getMediaStoreVolumeName()))
              .findFirst()
              .orElseThrow()
              .getUuid();
      Uri targetTree = DocumentsContract.buildTreeDocumentUri(AUTHORITY, storageUuid + ":" + leaf);
      try {
        grant(test, activity, primaryTree, fixture.id, "HELD.JPG");
        grant(test, activity, targetTree, fixture.id, "EXTERNAL.JPG");
        var repository = new PhotoRepository(context);
        var retained =
            repository.scan("すべて").stream()
                .filter(
                    photo ->
                        photo.name.equals(source.name) && fixture.path.equals(photo.albumFolder()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing exact primary SAF photo"));
        require(AUTHORITY.equals(retained.uri.getAuthority()), "Gallery emits primary SAF URI");
        require(GalleryIndex.rebuild(context, true, () -> false), "Build test gallery index");
        try (var index = new GalleryIndex(context)) {
          var albums =
              index.albums().stream().filter(album -> album.folder.contains(fixture.id)).toList();
          var members = index.load(fixture.path, "すべて").photos;
          require(
              albums.size() == 1
                  && albums.get(0).count == 2
                  && members.size() == 2
                  && index.load(storageUuid + ":" + fixture.path, "すべて").photos.size() == 2
                  && members.stream()
                      .anyMatch(
                          photo ->
                              photo.folder.startsWith(
                                      target.toUpperCase(java.util.Locale.ROOT) + ":")
                                  || photo.folder.startsWith(target + ":")),
              "One logical album and exact filter preserve the SAF physical folder");
        }
        var mediaReference =
            new PhotoRepository.Photo(
                PhotoMove.galleryUri(incoming),
                retained.name,
                fixture.path,
                retained.size,
                retained.modified,
                retained.taken);
        rejectUnprovedDocument(context, mediaReference, uri -> null);
        rejectUnprovedDocument(
            context,
            mediaReference,
            uri -> {
              throw new SecurityException("simulated document-provider refusal");
            });
        require(
            Arrays.equals(bytes, fixture.read(incoming)),
            "Missing provider evidence leaves the original openable");
        var replacement =
            java.io.File.createTempFile("staged-SAF-swap", ".tmp", context.getCacheDir());
        try {
          byte[] changed = bytes.clone();
          changed[changed.length - 1] ^= 1;
          java.nio.file.Files.write(replacement.toPath(), changed);
          try (var reader =
              new PhotoMove(
                  context,
                  ledger,
                  history,
                  new PhotoMoveStore(context),
                  point -> {},
                  fixture.resolver::openInputStream,
                  (uri, mode) -> {
                    require(uri.equals(retained.uri), "Open the exact registered SAF document");
                    return android.os.ParcelFileDescriptor.open(
                        replacement, android.os.ParcelFileDescriptor.MODE_READ_ONLY);
                  })) {
            var proof = reader.stagedRead(retained);
            require(
                proof != null && incoming.equals(proof.canonical()),
                "Primary SAF document is protected before permanent aliases exist");
            try {
              var wrong = reader.openStagedRead(proof);
              wrong.descriptor().close();
              require(
                  false, "Same-size SAF replacement cannot pass the MediaStore descriptor proof");
            } catch (StagedFileWitness.Changed expected) {
              // The provider row remains normal; the actual document descriptor differs.
            }
          }
        } finally {
          java.nio.file.Files.deleteIfExists(replacement.toPath());
        }
        var request = ledger.stagedTransfers().get(0);
        try (var mover =
            new PhotoMove(
                context, ledger, history, new PhotoMoveStore(context, true), point -> {})) {
          mover.prepareStaged(request, () -> true);
          require(
              mover.run(() -> false, batch -> {}).done() == 1,
              "Move while both SAF grants are active");
        }
        Uri relocated = Uri.parse(ledger.known(source).uri);
        require(
            !relocated.equals(incoming)
                && PhotoRepository.currentMediaUri(context, retained).equals(relocated),
            "Retained SAF reference resolves exact moved MediaStore row");
        try (var original = PhotoRepository.original(context, retained)) {
          require(
              Arrays.equals(bytes, original.readAllBytes()),
              "Retained SAF reference opens exact bytes");
        }
        var thumbnail = repository.thumbnail(retained, 64, () -> false);
        require(thumbnail != null, "Retained SAF thumbnail reads the exact moved original");
        thumbnail.recycle();
        fixture.insert(PhotoStorage.PRIMARY, source.name, different);
        try (var unexpected = PhotoRepository.original(context, retained)) {
          throw new AssertionError(
              "Old SAF reference resolved after a different file reused its path");
        } catch (IOException refused) {
          require(
              Arrays.equals(bytes, fixture.read(relocated)),
              "Reused SAF path is refused without changing replacement");
        }
        try {
          repository.thumbnail(retained, 64, () -> false).recycle();
          require(false, "A recycled SAF path cannot supply a stale thumbnail");
        } catch (IOException expected) {
          // The stale bitmap is not returned to the caller's cache.
        }
        ledger.acknowledgeStaged(request);
        journal.finish();
        var previousExternal = findExternalDocument(repository, targetTree, source.name);
        require(
            repository.readProof(previousExternal) != null, "Old external SAF version is staged");
        var retainedDocumentOnly = documentOnlySnapshot(context, previousExternal);
        // Simulate the original MediaStore row disappearing while the directory grant survives.
        var noRow =
            new PhotoRepository(
                context,
                false,
                () ->
                    new PhotoMove(
                        context,
                        ledger,
                        history,
                        new PhotoMoveStore(context),
                        point -> {},
                        fixture.resolver::openInputStream,
                        fixture.resolver::openFileDescriptor,
                        () -> {},
                        (uri, columns, args) -> new android.database.MatrixCursor(columns)));
        var oldKey = previousExternal.archiveKey();
        var flags =
            RankingStore.Snapshot.loaded(
                context, java.util.Map.of("select-v1-" + PhotoKeyDigest.sha256(oldKey), "1"));
        var path = PhotoIdentityIndex.path(retainedDocumentOnly);
        var candidates =
            PhotoRecordRecovery.candidates(
                journal.getReadableDatabase(), flags, java.util.Set.of(oldKey), () -> false);
        var candidate = candidates.get(path);
        require(
            candidate != null && candidate.selected() && candidate.shared(),
            "Find both records by the staged move path");
        var oldRows =
            ReindexedRecords.load(
                    journal.getReadableDatabase(), flags, java.util.Set.of(oldKey), () -> false)
                .get(path);
        require(
            oldRows != null && !oldRows.isEmpty(),
            "Find archived MediaStore identity for reindexing");
        var saved =
            oldRows.stream()
                .filter(row -> row.version().equals(candidate.birth()))
                .findFirst()
                .orElseThrow();
        var singleton = java.util.List.of(saved);
        require(
            ReindexedRecords.choose(singleton, java.util.Set.of(oldKey), retainedDocumentOnly)
                == null,
            "Never borrow a visible identity");
        require(
            ReindexedRecords.choose(
                    java.util.List.of(saved, saved), java.util.Set.of(), retainedDocumentOnly)
                == null,
            "Do not choose a duplicate");
        var exact =
            new ReindexedRecords.Source(
                oldKey,
                PhotoIdentityIndex.location(retainedDocumentOnly),
                saved.version(),
                saved.move(),
                saved.uri());
        require(
            ReindexedRecords.choose(
                    java.util.List.of(exact), java.util.Set.of(), retainedDocumentOnly)
                == exact,
            "Require exact location and timestamps");
        require(
            ReindexedRecords.digest(
                    exact, retainedDocumentOnly, journal, ledger, new RecordEvidence.Trace())
                .equals(ledger.known(source).storedSha),
            "Match the old pin and committed digest independently of the current media ID");
        var committed =
            ledger.moveContents(null, new String[] {relocated.toString(), "", "", ""}).get(0);
        require(
            ledger.uniqueRecordReceipt(committed, source.name)
                && !ledger.uniqueRecordReceipt(committed, "other-" + source.name),
            "A reused destination must not authorize a different camera filename");
        try (var isolated = android.database.sqlite.SQLiteDatabase.create(null)) {
          PhotoIdentityIndex.create(isolated);
          String sql = "INSERT INTO local_photos VALUES(?,?,?,'',0,NULL)";
          isolated.execSQL(
              sql,
              new Object[] {
                saved.location(), PhotoMove.galleryUri(relocated) + "\n1:2:3:4", oldKey
              });
          require(
              ReindexedRecords.load(isolated, flags, java.util.Set.of(), () -> false)
                      .get(path)
                      .size()
                  == 1,
              "Find legacy Files binding");
          isolated.execSQL(sql, new Object[] {saved.location(), saved.version(), "b".repeat(64)});
          require(
              ReindexedRecords.load(isolated, flags, java.util.Set.of(), () -> false)
                  .get(path)
                  .isEmpty(),
              "Reject conflicting unselected Images birth at the same ID");
        }
        var withoutRow = new java.util.HashMap<String, PhotoRepository.Photo>();
        withoutRow.put(path, retainedDocumentOnly);
        PhotoIdentityIndex.resolve(context, journal, withoutRow, java.util.Map.of());
        var detached = withoutRow.get(path);
        var first =
            RankingStore.Snapshot.loaded(
                context,
                java.util.Map.of("select-v1-" + PhotoKeyDigest.sha256(detached.archiveKey()), "1"));
        require(
            PhotoRecordRecovery.candidates(
                    journal.getReadableDatabase(), first, java.util.Set.of(), () -> false)
                .containsKey(path),
            "First star on a document-only photo must trigger proof");
        require(
            PhotoRecordRecovery.candidates(
                    journal.getReadableDatabase(),
                    RankingStore.Snapshot.loaded(context, java.util.Map.of()),
                    java.util.Set.of(detached.archiveKey()),
                    () -> false)
                .containsKey(path),
            "First handoff on a document-only photo must trigger proof");
        require(
            !oldKey.equals(detached.archiveKey()),
            "Document-only snapshot uses an independent identity");
        try (var reader =
            new PhotoMove(
                context,
                ledger,
                history,
                new PhotoMoveStore(context),
                point -> {},
                fixture.resolver::openInputStream,
                fixture.resolver::openFileDescriptor,
                () -> {},
                (uri, columns, args) -> new android.database.MatrixCursor(columns))) {
          var verified =
              PhotoRecordRecovery.verifyCandidate(
                  context, journal, reader, candidate, detached, flags, null, () -> false);
          require(
              verified.link().oldKey().equals(oldKey) && verified.link().useSelection(),
              "Recover original selection and history from exact bytes");
          require(
              PhotoMove.reindexedUri(target, 17, "capture.ORI")
                  .equals(android.provider.MediaStore.Files.getContentUri(target, 17)),
              "Reindexed ORI uses Files");
          var liveKey = detached.archiveKey();
          var refreshed =
              PhotoRecordRecovery.refreshSelections(java.util.Map.of(liveKey, verified), first);
          require(
              refreshed.get(liveKey).link().selection(liveKey).equals(liveKey)
                  && refreshed.get(liveKey).link().oldKey().equals(oldKey),
              "A current selection committed after verification wins without dropping history");
          var indexed =
              new PhotoRepository.Photo(
                  PhotoMove.galleryUri(relocated),
                  retained.name,
                  fixture.path,
                  retained.size,
                  retained.modified,
                  retained.taken);
          var missingRow = new RecordEvidence.Trace();
          try {
            PhotoRecordRecovery.verifyCandidate(
                context, journal, reader, candidate, indexed, flags, null, () -> false, missingRow);
            throw new AssertionError("MediaStore identity accepted without its row");
          } catch (IOException expected) {
            missingRow.failed(expected);
            require(
                missingRow.counts[RecordEvidence.Stage.MEDIA_CONFLICT.ordinal()] == 1
                    && missingRow.details[RecordEvidence.Detail.MEDIA_MISSING.ordinal()] == 1,
                "Distinguish a missing MediaStore row from a document-only proof");
          }
          var db = journal.getWritableDatabase();
          var alias = journal.stagedDestinations(relocated.toString(), null).get(0);
          var revision = PhotoMoveRevision.decodePublished(alias.pin().version());
          String version =
              PhotoIdentity.tagLocationVersion(
                  candidate.target(),
                  revision.bytes(),
                  revision.modified(),
                  SyncPolicy.secondsToMillis(revision.added()),
                  0);
          db.beginTransaction();
          try {
            db.execSQL(
                "UPDATE staged_aliases SET sha=? WHERE target_uri=?",
                new Object[] {"0".repeat(64), relocated.toString()});
            var trace = new RecordEvidence.Trace();
            try {
              PhotoRecordRecovery.verifyCandidate(
                  context, journal, reader, candidate, detached, flags, null, () -> false, trace);
              throw new AssertionError("Mismatched digest accepted");
            } catch (java.io.IOException error) {
              trace.failed(error);
              require(
                  trace.counts[RecordEvidence.Stage.DIGEST.ordinal()] == 1,
                  "Report digest rejection");
            }
            db.execSQL(
                "UPDATE local_photos SET media_version=? WHERE archive_key=? AND media_version=?",
                new Object[] {version, oldKey, candidate.birth()});
            db.execSQL(
                "UPDATE staged_aliases SET bytes=NULL,sha=NULL,target_path=NULL WHERE target_uri=?",
                new Object[] {relocated.toString()});
            var modernMissing = new RecordEvidence.Trace();
            try {
              PhotoRecordRecovery.verifyCandidate(
                  context,
                  journal,
                  reader,
                  candidate,
                  detached,
                  flags,
                  null,
                  () -> false,
                  modernMissing);
              throw new AssertionError("Modern identity accepted without a path receipt");
            } catch (IOException expected) {
              modernMissing.failed(expected);
              require(
                  modernMissing.counts[RecordEvidence.Stage.MOVE_MISSING.ordinal()] == 1
                      && modernMissing.details[RecordEvidence.Detail.MOVE_MISSING_MODERN.ordinal()]
                          == 1,
                  "Distinguish a missing modern path receipt");
            }
            var legacy =
                PhotoRecordRecovery.candidates(db, flags, java.util.Set.of(oldKey), () -> false)
                    .get(path);
            require(legacy != null && legacy.legacy(), "Find legacy identity");
            try {
              PhotoRecordRecovery.verifyCandidate(
                  context, journal, reader, legacy, detached, flags, null, () -> false);
              throw new AssertionError("Ledger alone cannot bind a reused URI");
            } catch (java.io.IOException expected) {
              // A ledger entry without a live pinned row cannot identify the original.
            }
            try (var live =
                new PhotoMove(context, ledger, history, new PhotoMoveStore(context), point -> {})) {
              var recovered =
                  PhotoRecordRecovery.verifyCandidate(
                      context, journal, live, legacy, detached, flags, null, () -> false);
              require(
                  recovered.link().oldKey().equals(oldKey) && recovered.link().useSelection(),
                  "Verify legacy receipt against imported bytes");
              db.execSQL(
                  "UPDATE staged_aliases SET bytes=1 WHERE target_uri=?",
                  new Object[] {relocated.toString()});
              var legacyMissing = new RecordEvidence.Trace();
              try {
                PhotoRecordRecovery.verifyCandidate(
                    context,
                    journal,
                    live,
                    legacy,
                    detached,
                    flags,
                    recovered,
                    () -> false,
                    legacyMissing);
                throw new AssertionError("Partial receipt accepted");
              } catch (java.io.IOException expected) {
                legacyMissing.failed(expected);
                require(
                    legacyMissing.counts[RecordEvidence.Stage.MOVE_MISSING.ordinal()] == 1
                        && legacyMissing
                                .details[RecordEvidence.Detail.MOVE_MISSING_LEGACY.ordinal()]
                            == 1,
                    "Incomplete receipts cannot prove a legacy identity");
              }
            }
          } finally {
            db.endTransaction();
          }
          var cleared =
              flags.changed(
                  java.util.Map.of(
                      "select-v1-" + PhotoKeyDigest.sha256(detached.archiveKey()), "0"));
          var checked =
              PhotoRecordRecovery.verifyCandidate(
                  context, journal, reader, candidate, detached, cleared, verified, () -> false);
          require(!checked.link().useSelection(), "A later explicit deselection must survive");
          try {
            PhotoRecordRecovery.verifyCandidate(
                context, journal, reader, candidate, detached, flags, null, () -> true);
            throw new AssertionError("Accepted a cancelled proof");
          } catch (java.io.InterruptedIOException expected) {
          }
        }
        var restoredTile = noRow.gridImage(retainedDocumentOnly, 400, () -> false, null);
        require(
            restoredTile.proof() == null && restoredTile.bitmap().getWidth() > 0,
            "An exact SAF original can recover pixels after loss of its MediaStore row");
        restoredTile.bitmap().recycle();
        require(
            fixture.resolver.delete(relocated, null, null) == 1,
            "Replace the external staged test file at its original path");
        SystemClock.sleep(2200); // Advance even a removable filesystem with two-second times.
        byte[] sameSize = Arrays.copyOf(different, bytes.length);
        Uri sameSizeRow = fixture.insert(target, source.name, sameSize);
        var freshDocumentOnly =
            documentOnlySnapshot(
                context, findExternalDocument(repository, targetTree, source.name));
        require(
            freshDocumentOnly.uri.equals(retainedDocumentOnly.uri)
                && freshDocumentOnly.size == retainedDocumentOnly.size
                && freshDocumentOnly.modified != retainedDocumentOnly.modified
                && freshDocumentOnly.mediaRevision == null,
            "SAF-only selection sees equal length and a distinguishable modified time");
        try (var reader =
            new PhotoMove(
                context,
                ledger,
                history,
                new PhotoMoveStore(context),
                point -> {},
                fixture.resolver::openInputStream,
                fixture.resolver::openFileDescriptor,
                () -> {},
                (uri, columns, args) -> new android.database.MatrixCursor(columns))) {
          try {
            PhotoRecordRecovery.verifyCandidate(
                context, journal, reader, candidate, freshDocumentOnly, flags, null, () -> false);
            throw new AssertionError(
                "An equal-length replacement inherited another photo's records");
          } catch (IOException expected) {
          }
        }
        require(
            repository.readProof(freshDocumentOnly) == null,
            "Refreshed SAF-only metadata can distinguish an equal-length replacement");
        try (var unexpected = PhotoRepository.original(context, retainedDocumentOnly)) {
          require(false, "Retained SAF-only selection cannot follow the equal-length replacement");
        } catch (IOException expected) {
          // There is no retained MediaStore row or new MediaStore revision in this selection.
        }
        try {
          noRow.gridImage(retainedDocumentOnly, 400, () -> false, null);
          require(false, "A replacement must not recover the retained tile");
        } catch (IOException expected) {
          // A fresh directory lookup is required for the replacement.
        }
        StagedReadSafetyChecks.assertFreshBytesAndShare(context, freshDocumentOnly, sameSize);
        require(
            fixture.resolver.delete(sameSizeRow, null, null) == 1, "Clear exact same-size fixture");
        byte[] replacementBytes =
            Arrays.copyOf(different, Math.max(different.length, bytes.length) + 1024);
        fixture.insert(target, source.name, replacementBytes);
        var freshExternal = findExternalDocument(repository, targetTree, source.name);
        require(
            freshExternal.uri.equals(previousExternal.uri)
                && freshExternal.size == replacementBytes.length
                && freshExternal.size != previousExternal.size,
            "Freshly selected SAF file reused the exact tree path with different indexed size");
        try (var unexpected = PhotoRepository.original(context, previousExternal)) {
          require(false, "Retained external SAF photo cannot follow a reused path");
        } catch (IOException expected) {
          // An independently selected current document can still be opened below.
        }
        require(
            repository.readProof(freshExternal) == null,
            "Fresh external SAF bypasses obsolete alias");
        StagedReadSafetyChecks.assertFreshBytesAndShare(context, freshExternal, replacementBytes);
        verifiesCollidedPublication(
            fixture, ledger, history, primaryTree, CameraPhotoPublisher.Boundary.FILE_VERIFIED);
        verifiesCollidedPublication(
            fixture, ledger, history, primaryTree, CameraPhotoPublisher.Boundary.PUBLISHED);
        damagedReadyDoesNotBlockSibling(fixture, ledger, history, primaryTree);
        differentSafDocumentCannotBorrowOriCapture(
            test, activity, fixture, ledger, primaryTree, targetTree);
      } finally {
        release(context.getContentResolver(), targetTree);
        release(context.getContentResolver(), primaryTree);
        test.runOnMainSync(
            () -> {
              activity.finishActivity(2);
              activity.finish();
            });
      }
    }
  }

  private static void differentSafDocumentCannotBorrowOriCapture(
      Instrumentation test,
      Activity activity,
      PhotoStorageChecks.Fixture fixture,
      CameraImportLedger ledger,
      Uri primaryTree,
      Uri targetTree)
      throws Exception {
    var context = fixture.isolatedContext();
    byte[] original = OriGalleryCaptureChecks.withoutCapture();
    byte[] replacement = original.clone();
    replacement[replacement.length - 8] ^= 1;
    String name = "SAME-DOCUMENT.ORI";
    var first = fixture.source("synthetic:primary:", name, original);
    var second = fixture.source("synthetic:secondary:", name, replacement);
    String folder = fixture.path;
    Uri[] held = new Uri[1];
    Uri canonical =
        StagedLedgerChecks.publishOriFixture(
            context,
            ledger,
            PhotoStorage.PRIMARY,
            folder,
            first,
            original,
            (uri, pendingName) -> {
              held[0] = uri;
              excludesHeldPendingDocument(
                  test,
                  activity,
                  context,
                  ledger,
                  primaryTree,
                  targetTree,
                  folder,
                  uri,
                  pendingName);
            });
    var receipt = ledger.known(first);
    String originalSha = StagedLedgerChecks.hash(original);
    require(
        canonical.equals(held[0])
            && receipt != null
            && canonical.toString().equals(receipt.uri)
            && receipt.sourceBytes == original.length
            && receipt.storedBytes == original.length
            && originalSha.equals(receipt.sourceSha)
            && originalSha.equals(receipt.storedSha),
        "The same held MediaStore row publishes and binds the exact source receipt");
    CameraImportLedgerChecks.assertOriPublication(
        context, canonical, original, first.captureSeconds);
    StagedLedgerChecks.publishOriFixture(
        context, ledger, fixture.secondary, folder, second, replacement);
    var repository = new PhotoRepository(context);
    var primary = findExternalDocument(repository, primaryTree, name);
    var other = findExternalDocument(repository, targetTree, name);
    require(
        primary.mediaRevision != null
            && primary.mediaRevision.canonical().equals(canonical)
            && primary.size == other.size
            && primary.albumFolder().equals(other.albumFolder()),
        "Two real SAF documents have matching visible name, album and size");
    var staleBinding =
        new PhotoRepository.Photo(
            other.uri,
            other.name,
            other.folder,
            other.size,
            other.modified,
            0,
            other.added,
            other.created,
            null,
            primary.mediaRevision);
    var candidates = ledger.oriCaptures(java.util.List.of(canonical.toString()));
    require(candidates.size() == 1, "Primary exact ORI has a capture candidate");
    verifyDeferredSafCapture(context, primary, candidates);
    var selection = new java.util.ArrayList<>(java.util.List.of(staleBinding));
    OriGalleryCapture.apply(
        context,
        selection,
        java.util.Map.of(ArchiveStore.key(staleBinding), new ArchiveStore.RawMetadata("ORI", 0)),
        java.util.Set.of(),
        candidates,
        java.util.Map.of(),
        OriGalleryCapture.Previous.parse(null),
        () -> false,
        () -> {
          throw new AssertionError("Unlinked SAF document must fail before hashing");
        });
    require(
        selection.get(0).taken == 0 && selection.get(0).sortTime() == other.modified * 1000,
        "A same-name and same-size SAF document cannot borrow another file's receipt capture");
  }

  private static void pendingWrapperScope() {
    String folder = "primary:Pictures/CameraSync/Test/";
    String pending = ".pending-1796542375-__loupe_test.RW2";
    require(
        PhotoRepository.pendingCameraSyncDocument(AUTHORITY, folder + pending)
            && PhotoRepository.pendingCameraSyncDocument(
                AUTHORITY, "E777-1D15:Pictures/CameraSync/Test/.pending-1-EXAMPLE.ORI"),
        "Pending CameraSync wrappers include older RAW formats and secondary storage");
    for (String name :
        java.util.List.of(
            ".hidden.ori",
            "__loupe_test.orf",
            ".pending-EXAMPLE.ORI",
            ".pending-1x-EXAMPLE.ORI",
            ".Pending-1-EXAMPLE.ORI",
            ".pending-1-",
            ".trashed-1-EXAMPLE.ORI")) {
      require(
          !PhotoRepository.pendingCameraSyncDocument(AUTHORITY, folder + name),
          "Ordinary hidden, unwrapped, trashed and near-miss names are outside the pending rule");
    }
    require(
        !PhotoRepository.pendingCameraSyncDocument("synthetic.provider", folder + pending)
            && !PhotoRepository.pendingCameraSyncDocument(
                AUTHORITY, "primary:Pictures/Other/" + pending),
        "The pending rule is limited to the local CameraSync folder");
  }

  private static void excludesHeldPendingDocument(
      Instrumentation test,
      Activity activity,
      android.content.Context context,
      CameraImportLedger ledger,
      Uri primaryTree,
      Uri targetTree,
      String folder,
      Uri canonical,
      String pendingName)
      throws Exception {
    var active = new java.util.concurrent.atomic.AtomicBoolean();
    test.runOnMainSync(() -> active.set(activity.hasWindowFocus()));
    var resolver = context.getContentResolver();
    require(
        active.get() && granted(resolver, primaryTree) && granted(resolver, targetTree),
        "MainActivity keeps both real SAF grants active during publication");

    Bundle pending = new Bundle();
    pending.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
    var columns =
        new String[] {
          MediaStore.MediaColumns.DATA,
          MediaStore.MediaColumns.IS_PENDING,
          MediaStore.MediaColumns.SIZE,
          MediaStore.MediaColumns.DATE_MODIFIED
        };
    String physical;
    long size;
    long modified;
    try (var row = resolver.query(canonical, columns, pending, null)) {
      require(row != null && row.moveToFirst() && row.getInt(1) == 1, "Inspect exact pending row");
      physical = new java.io.File(row.getString(0)).getName();
      size = row.getLong(2);
      modified = row.getLong(3);
    }
    require(
        physical.matches("\\.pending-[0-9]+-" + java.util.regex.Pattern.quote(pendingName)),
        "MediaStore emitted the exact physical pending document wrapper");

    String parent = DocumentsContract.getTreeDocumentId(primaryTree);
    String child = parent + "/" + physical;
    Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(primaryTree, parent);
    int matchingChildren = 0;
    try (var rows =
        resolver.query(
            children,
            new String[] {
              DocumentsContract.Document.COLUMN_DOCUMENT_ID,
              DocumentsContract.Document.COLUMN_DISPLAY_NAME
            },
            null,
            null,
            null)) {
      require(rows != null, "Read raw SAF children without opening any file");
      while (rows.moveToNext()) {
        if (!child.equals(rows.getString(0))) continue;
        require(RawFormats.accepts(rows.getString(1)), "Pending SAF display name has a RAW suffix");
        matchingChildren++;
      }
    }
    require(
        matchingChildren == 1,
        "Raw SAF children expose one exact pending file; matches=" + matchingChildren);

    Uri pendingDocument = DocumentsContract.buildDocumentUriUsingTree(primaryTree, child);
    require(
        new PhotoRepository(context)
            .scan("すべて").stream().noneMatch(photo -> pendingDocument.equals(photo.uri)),
        "Normal gallery scan excludes the exact pending SAF file");
    require(
        GalleryIndex.rebuild(context, true, () -> false, ledger, () -> {}),
        "Normal gallery index builds while the publication is held");
    try (var index = new GalleryIndex(context)) {
      require(
          index.load(folder, "すべて").photos.stream()
              .noneMatch(photo -> pendingDocument.equals(photo.uri)),
          "Gallery metadata indexing excludes the pending document");

      // Simulate upgrading while the old index is still fresh and has cached this real document.
      var db = index.getWritableDatabase();
      db.execSQL(
          "INSERT INTO photos(bundle,camera,uri,name,folder,size,modified,taken,added,created,album_folder) "
              + "VALUES(0,'',?,?,?,?,?,0,0,0,?)",
          new Object[] {pendingDocument.toString(), physical, folder, size, modified, folder});
      try (var oldSignature =
          db.compileStatement(
              "UPDATE state SET signature=replace(signature,'saf-pending-v1:','') "
                  + "WHERE id=1 AND signature LIKE '%:saf-pending-v1:%'")) {
        require(oldSignature.executeUpdateDelete() == 1, "Seed the previous gallery source rule");
      }
      var cached =
          index.load(folder, "すべて").photos.stream()
              .filter(photo -> pendingDocument.equals(photo.uri))
              .findFirst()
              .orElseThrow(
                  () -> new AssertionError("Fresh old index contains the real pending URI"));
      assertCachedPendingUnreadable(context, cached, canonical, pending);
    }
    require(
        GalleryIndex.rebuild(context, false, () -> false, ledger, () -> {}),
        "The first ordinary refresh rebuilds the previous source rule");
    try (var index = new GalleryIndex(context)) {
      require(
          index.load(folder, "すべて").photos.stream()
              .noneMatch(photo -> pendingDocument.equals(photo.uri)),
          "Ordinary refresh removes the cached pending document while the row is still held");
    }
  }

  @FunctionalInterface
  private interface CachedRead {
    void run() throws Exception;
  }

  private static void requireBlockedPendingRead(String kind, CachedRead read) throws Exception {
    try {
      read.run();
      throw new AssertionError("Cached pending " + kind + " was readable");
    } catch (PhotoRepository.PendingSafDocument expected) {
      // The library's refusal occurs before the resolver can open the SAF document.
    }
  }

  private static void assertCachedPendingUnreadable(
      android.content.Context context,
      PhotoRepository.Photo cached,
      Uri canonical,
      Bundle visibility)
      throws Exception {
    var before = heldRowRevision(context, canonical, visibility);
    String shaBefore = heldRowSha(context, canonical);
    try (var archive = new ArchiveStore(context)) {
      requireBlockedPendingRead("metadata", () -> archive.inspectMetadata(cached));
      requireBlockedPendingRead("burst", () -> archive.inspectBurstFrame(cached));
    }
    var repository = new PhotoRepository(context);
    requireBlockedPendingRead("thumbnail", () -> repository.thumbnail(cached, 400, () -> false));
    requireBlockedPendingRead(
        "original",
        () -> {
          try (var input = PhotoRepository.original(context, cached)) {
            throw new AssertionError("Unexpected input stream for the held pending document");
          }
        });
    require(
        before.equals(heldRowRevision(context, canonical, visibility))
            && shaBefore.equals(heldRowSha(context, canonical)),
        "Rejecting cached SAF reads preserves pending generation, capture and exact bytes");
  }

  private static java.util.List<String> heldRowRevision(
      android.content.Context context, Uri canonical, Bundle visibility) {
    String[] fields = {
      MediaStore.MediaColumns.IS_PENDING,
      MediaStore.MediaColumns.GENERATION_ADDED,
      MediaStore.MediaColumns.GENERATION_MODIFIED,
      MediaStore.MediaColumns.DATE_TAKEN
    };
    try (var row = context.getContentResolver().query(canonical, fields, visibility, null)) {
      require(
          row != null && row.moveToFirst() && row.getInt(0) == 1,
          "Canonical row remains pending while observing cached read rejection");
      return Arrays.asList(row.getString(1), row.getString(2), row.getString(3));
    }
  }

  private static String heldRowSha(android.content.Context context, Uri canonical)
      throws Exception {
    try (var input =
        context.getContentResolver().openInputStream(MediaStore.setRequireOriginal(canonical))) {
      require(input != null, "Owned pending MediaStore original remains readable to publisher");
      return StagedLedgerChecks.hash(input.readAllBytes());
    }
  }

  private static void verifyDeferredSafCapture(
      android.content.Context context,
      PhotoRepository.Photo primary,
      java.util.Map<String, CameraImportLedger.OriCapture> candidates)
      throws Exception {
    var metadata =
        java.util.Map.of(ArchiveStore.key(primary), new ArchiveStore.RawMetadata("ORI", 0));
    var initial = new java.util.ArrayList<>(java.util.List.of(primary));
    var fullReads = new java.util.concurrent.atomic.AtomicInteger();
    var first =
        OriGalleryCapture.Previous.parse(
            OriGalleryCapture.apply(
                context,
                initial,
                metadata,
                java.util.Set.of(),
                candidates,
                java.util.Map.of(),
                OriGalleryCapture.Previous.parse(null),
                () -> false,
                fullReads::incrementAndGet));
    long date = initial.get(0).taken;
    require(
        date > 0 && fullReads.get() == 1 && first.proofs().size() == 1,
        "A linked SAF document initially proves its receipt date and bytes");
    var busySelection = new java.util.ArrayList<>(java.util.List.of(primary));
    OriGalleryCapture.Previous deferred;
    try (var busy = jp.nano.rawgallery.camera.CameraImportGate.tryAdmit()) {
      require(busy != null, "Foreground operation accepted before SAF proof revalidation");
      deferred =
          OriGalleryCapture.Previous.parse(
              OriGalleryCapture.apply(
                  context,
                  busySelection,
                  metadata,
                  java.util.Set.of(),
                  candidates,
                  java.util.Map.of(primary.uri.toString(), initial.get(0)),
                  first,
                  () -> false,
                  fullReads::incrementAndGet));
    }
    require(
        deferred.deferred()
            && deferred.deferredDocuments().equals(first.proofs())
            && busySelection.get(0).taken == 0
            && fullReads.get() == 1,
        "Busy SAF refresh withholds display date but keeps the exact deferred body witness");
    var restored = new java.util.ArrayList<>(java.util.List.of(primary));
    var verified =
        OriGalleryCapture.Previous.parse(
            OriGalleryCapture.apply(
                context,
                restored,
                metadata,
                java.util.Set.of(),
                candidates,
                java.util.Map.of(primary.uri.toString(), busySelection.get(0)),
                deferred,
                () -> false,
                fullReads::incrementAndGet));
    require(
        !verified.deferred() && restored.get(0).taken == date && fullReads.get() == 1,
        "After the gate clears, an exact SAF descriptor restores the date without another hash");
  }

  private static void verifiesCollidedPublication(
      PhotoStorageChecks.Fixture fixture,
      CameraImportLedger ledger,
      HistoryDb history,
      Uri tree,
      CameraPhotoPublisher.Boundary interruptedAt)
      throws Exception {
    var context = fixture.isolatedContext();
    boolean visibleBeforeCommit = interruptedAt == CameraPhotoPublisher.Boundary.PUBLISHED;
    String requestedName = visibleBeforeCommit ? "COLLISION-PUBLISHED.JPG" : "COLLISION-READY.JPG";
    byte[] existing = PhotoStorageChecks.jpeg(visibleBeforeCommit ? 0xff122458 : 0xffdd773c);
    byte[] incoming = PhotoStorageChecks.jpeg(visibleBeforeCommit ? 0xff76339c : 0xff22aa55);
    Uri unrelated = fixture.insert(PhotoStorage.PRIMARY, requestedName, existing);
    var repository =
        new PhotoRepository(
            context,
            false,
            () -> new PhotoMove(context, ledger, history, new PhotoMoveStore(context), b -> {}));
    var requestedDocument = findExternalDocument(repository, tree, requestedName);
    var source = fixture.source("sd-usb:", requestedName, incoming);
    StagedLedgerChecks.publishInterrupted(
        context, ledger, fixture.secondary, fixture.path, source, incoming, interruptedAt);
    Uri stagedUri = Uri.parse(ledger.pending().get(0).uri);
    if (visibleBeforeCommit) {
      assertUnrelatedDocument(repository, requestedDocument, existing);
    } else {
      assertUnrelatedDuringReadyScan(
          fixture, stagedUri, repository, requestedDocument, existing, incoming);
    }
    if (visibleBeforeCommit) {
      String observed = observedName(fixture, stagedUri);
      require(!requestedName.equals(observed), "MediaStore disambiguates the colliding final name");
      var allocatedDocument = findExternalDocument(repository, tree, observed);
      try {
        repository.readProof(allocatedDocument);
        require(false, "Actual published SAF pathname cannot bypass precommit staging proof");
      } catch (PhotoMove.Failure expected) {
        require(
            PhotoMoveState.FailureReason.SOURCE_IDENTITY.code().equals(expected.reason),
            "Refuse only the uncommitted actual staged row");
      }
    }
    CameraPhotoPublisher.recoverStaged(context, ledger, () -> false);
    String publishedName = observedName(fixture, stagedUri);
    require(
        !publishedName.equals(requestedName) && Arrays.equals(existing, fixture.read(unrelated)),
        "Provider keeps both distinct files after recovery");
    assertUnrelatedDocument(repository, requestedDocument, existing);
    var published = findExternalDocument(repository, tree, publishedName);
    var proof = repository.readProof(published);
    require(
        proof != null
            && proof.canonical().equals(stagedUri)
            && proof.sha().equals(StagedLedgerChecks.hash(incoming)),
        "Committed outbox joins exact observed SAF path to intake proof");
    try (var stream = repository.original(published, proof)) {
      require(
          Arrays.equals(incoming, stream.readAllBytes()), "Open the exact collision-renamed bytes");
    }
  }

  private static void damagedReadyDoesNotBlockSibling(
      PhotoStorageChecks.Fixture fixture, CameraImportLedger ledger, HistoryDb history, Uri tree)
      throws Exception {
    var context = fixture.isolatedContext();
    byte[] intact = PhotoStorageChecks.jpeg(0xff62399c);
    byte[] incoming = PhotoStorageChecks.jpeg(0xff315405);
    String name = "INTACT-SIBLING.JPG";
    fixture.insert(PhotoStorage.PRIMARY, name, intact);
    var repository =
        new PhotoRepository(
            context,
            false,
            () -> new PhotoMove(context, ledger, history, new PhotoMoveStore(context), b -> {}));
    var sibling = findExternalDocument(repository, tree, name);
    var source = fixture.source("sd-usb:", "DAMAGED-READY.JPG", incoming);
    StagedLedgerChecks.publishInterrupted(
        context,
        ledger,
        fixture.secondary,
        fixture.path,
        source,
        incoming,
        CameraPhotoPublisher.Boundary.FILE_VERIFIED);
    var pending = ledger.pending().get(0);
    Uri damaged = Uri.parse(pending.uri);
    try (var writer =
        fixture.resolver.openFileDescriptor(
            android.provider.MediaStore.setRequireOriginal(damaged), "rw")) {
      require(writer != null, "Open only the synthetic READY row for truncation");
      android.system.Os.ftruncate(writer.getFileDescriptor(), incoming.length / 2);
      android.system.Os.fsync(writer.getFileDescriptor());
    }
    assertUnrelatedDocument(repository, sibling, intact);
    try {
      CameraPhotoPublisher.recoverStaged(context, ledger, () -> false);
      require(false, "Recovery must not publish a shortened READY file");
    } catch (IOException expected) {
      var retained = ledger.pending(pending.token);
      require(
          retained != null
              && retained.ready
              && damaged.toString().equals(retained.uri)
              && ledger.known(source) == null
              && fixture.row(damaged).pending()
              && fixture.read(damaged).length == incoming.length / 2,
          "Damaged original remains unpublished and without a receipt");
    }
    assertUnrelatedDocument(repository, sibling, intact);
  }

  private static String observedName(PhotoStorageChecks.Fixture fixture, Uri row) {
    try (var cursor =
        fixture.resolver.query(
            row,
            new String[] {android.provider.MediaStore.MediaColumns.DISPLAY_NAME},
            null,
            null,
            null)) {
      require(
          cursor != null && cursor.moveToFirst() && cursor.getCount() == 1,
          "Read actual MediaStore published basename");
      return cursor.getString(0);
    }
  }

  private record ReadyRevision(String epoch, long birth, long modified, boolean pending) {}

  private static ReadyRevision readyRevision(PhotoStorageChecks.Fixture fixture, Uri staged)
      throws IOException {
    var args = new android.os.Bundle();
    args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
    String[] fields = {
      MediaStore.MediaColumns.GENERATION_ADDED,
      MediaStore.MediaColumns.GENERATION_MODIFIED,
      MediaStore.MediaColumns.IS_PENDING
    };
    try (var row = fixture.resolver.query(staged, fields, args, null)) {
      require(MediaStoreRow.moveToOnlyRow(row), "Synthetic READY row is present");
      return new ReadyRevision(
          MediaStore.getVersion(fixture.context, PhotoStorage.PRIMARY),
          row.getLong(0),
          row.getLong(1),
          row.getInt(2) != 0);
    }
  }

  private static void assertUnrelatedDuringReadyScan(
      PhotoStorageChecks.Fixture fixture,
      Uri staged,
      PhotoRepository repository,
      PhotoRepository.Photo unrelated,
      byte[] bytes,
      byte[] stagedBytes)
      throws IOException {
    var before = readyRevision(fixture, staged);
    try {
      assertUnrelatedDocument(repository, unrelated, bytes);
    } catch (PhotoMove.Failure refused) {
      var after = readyRevision(fixture, staged);
      boolean advanced = before.modified() != after.modified();
      boolean sameReady =
          before.pending()
              && after.pending()
              && before.birth() == after.birth()
              && before.epoch().equals(after.epoch());
      boolean sameBytes = sameReady && advanced && Arrays.equals(stagedBytes, fixture.read(staged));
      if (!PhotoMoveState.FailureReason.SOURCE_IDENTITY.code().equals(refused.reason)
          || !sameBytes) {
        refused.addSuppressed(
            new PhotoStorageChecks.CheckFailure(
                "Synthetic READY recheck: samePendingBirth="
                    + sameReady
                    + " modifiedChanged="
                    + advanced
                    + " sameBytes="
                    + sameBytes));
        throw refused;
      }
      // The production read correctly failed closed across a real provider revision.
      android.util.Log.i("LoupeStagedSafChecks", "syntheticReadyRevisionRetry=true");
      assertUnrelatedDocument(repository, unrelated, bytes);
    }
  }

  private static void assertUnrelatedDocument(
      PhotoRepository repository, PhotoRepository.Photo photo, byte[] expected) throws IOException {
    require(
        repository.readProof(photo) == null,
        "The selected SAF file is unrelated to the pending or staged publication");
    try (var stream = repository.original(photo, null)) {
      require(
          Arrays.equals(expected, stream.readAllBytes()),
          "Unrelated original remains selectable and opens its own bytes");
    }
  }

  private static PhotoRepository.Photo documentOnlySnapshot(
      android.content.Context context, PhotoRepository.Photo selected) throws IOException {
    String[] columns = {
      DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED
    };
    try (var row = context.getContentResolver().query(selected.uri, columns, null, null, null)) {
      require(
          row != null && row.moveToFirst() && row.getCount() == 1,
          "Read selected snapshot from the real SAF provider without MediaStore metadata");
      return new PhotoRepository.Photo(
          selected.uri,
          selected.name,
          selected.folder,
          row.getLong(0),
          row.getLong(1) / 1000,
          selected.taken);
    }
  }

  private static PhotoRepository.Photo findExternalDocument(
      PhotoRepository repository, Uri tree, String name) throws IOException {
    return repository.scan("すべて").stream()
        .filter(
            photo ->
                AUTHORITY.equals(photo.uri.getAuthority())
                    && photo.name.equals(name)
                    && DocumentsContract.getTreeDocumentId(tree)
                        .equals(DocumentsContract.getTreeDocumentId(photo.uri)))
        .findFirst()
        .orElseThrow(() -> new AssertionError("Missing exact external SAF fixture"));
  }

  private static void rejectUnprovedDocument(
      android.content.Context context,
      PhotoRepository.Photo photo,
      PhotoRepository.DocumentRow query) {
    try {
      PhotoRepository.stagedSourceReferences(context, photo, query);
      require(false, "An applicable but unreadable SAF grant cannot authorize source removal");
    } catch (IOException expected) {
      // The relocation's strict proof path propagates this failure before committing remap.
    }
  }

  private static Activity launch(Instrumentation test) {
    var monitor = test.addMonitor(MainActivity.class.getName(), null, false);
    android.util.Log.i("LoupeStagedSafFixture", "Launching the gallery for fixture folder grants");
    try {
      var context = test.getTargetContext();
      context.startActivity(
          new Intent(context, MainActivity.class)
              .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
      Activity activity = test.waitForMonitorWithTimeout(monitor, 10_000);
      require(activity != null, "Gallery launch was not delivered for the SAF fixture");
      android.util.Log.i("LoupeStagedSafFixture", "Gallery launched");
      return activity;
    } finally {
      test.removeMonitor(monitor);
    }
  }

  private static void grant(
      Instrumentation test, Activity activity, Uri tree, String folder, String child)
      throws Exception {
    String doc = DocumentsContract.getTreeDocumentId(tree);
    Uri initial = DocumentsContract.buildDocumentUri(AUTHORITY, doc);
    Instrumentation.ActivityMonitor monitor =
        new Instrumentation.ActivityMonitor() {
          @Override
          public Instrumentation.ActivityResult onStartActivity(Intent request) {
            if (Intent.ACTION_OPEN_DOCUMENT_TREE.equals(request.getAction()))
              request.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial);
            return null;
          }
        };
    var choose = MainActivity.class.getDeclaredMethod("chooseFolder");
    choose.setAccessible(true);
    var resolver = activity.getContentResolver();
    var before =
        resolver.getPersistedUriPermissions().stream()
            .map(android.content.UriPermission::getUri)
            .collect(java.util.stream.Collectors.toSet());
    test.addMonitor(monitor);
    try {
      test.runOnMainSync(
          () -> {
            try {
              choose.invoke(activity);
            } catch (ReflectiveOperationException failure) {
              throw new AssertionError("Cannot launch the folder picker", failure);
            }
          });
      click(
          test,
          "folder",
          node -> String.valueOf(node.getText()).contains(child),
          node -> {
            String id = node.getViewIdResourceName();
            return id != null && (id.endsWith(":id/pick_button") || id.equals("android:id/button1"))
                || "Use this folder".equalsIgnoreCase(String.valueOf(node.getText()));
          });
      click(
          test,
          "permission dialog",
          node -> {
            String id = node.getViewIdResourceName();
            return id != null
                && id.endsWith(":id/alertTitle")
                && String.valueOf(node.getText()).contains(folder);
          },
          node -> "android:id/button1".equals(node.getViewIdResourceName()));
      long until = SystemClock.elapsedRealtime() + 10_000;
      while (SystemClock.elapsedRealtime() < until && !granted(resolver, tree))
        SystemClock.sleep(50);
      if (!granted(resolver, tree)) {
        var created =
            resolver.getPersistedUriPermissions().stream()
                .filter(permission -> !before.contains(permission.getUri()))
                .toList();
        android.util.Log.e(
            "LoupeStagedSafFixture",
            "Missing expected grant: "
                + tree
                + " new grants="
                + created
                + " activityFinishing="
                + activity.isFinishing());
        require(false, "Persisted grant for exact generated folder");
      }
    } finally {
      test.removeMonitor(monitor);
    }
  }

  private static void click(
      Instrumentation test,
      String phase,
      Predicate<AccessibilityNodeInfo> marker,
      Predicate<AccessibilityNodeInfo> matches) {
    long until = SystemClock.elapsedRealtime() + 10_000;
    while (SystemClock.elapsedRealtime() < until) {
      var screen = test.getUiAutomation().getRootInActiveWindow();
      if (screen != null
          && String.valueOf(screen.getPackageName()).contains("documentsui")
          && find(screen, marker) != null) {
        var button =
            find(screen, node -> node.isClickable() && node.isEnabled() && matches.test(node));
        if (button != null && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
          android.util.Log.i(
              "LoupeStagedSafFixture",
              "Clicked "
                  + phase
                  + " id="
                  + button.getViewIdResourceName()
                  + " label="
                  + button.getText());
          return;
        }
      }
      SystemClock.sleep(50);
    }
    var screen = test.getUiAutomation().getRootInActiveWindow();
    android.util.Log.e(
        "LoupeStagedSafFixture",
        "No button for " + phase + " package=" + (screen == null ? null : screen.getPackageName()));
    require(false, "DocumentsUI did not show the expected generated-folder confirmation");
  }

  private static AccessibilityNodeInfo find(
      AccessibilityNodeInfo root, Predicate<AccessibilityNodeInfo> matches) {
    if (matches.test(root)) return root;
    for (int child = 0; child < root.getChildCount(); child++) {
      var node = root.getChild(child);
      if (node != null) {
        var found = find(node, matches);
        if (found != null) return found;
      }
    }
    return null;
  }

  private static boolean granted(android.content.ContentResolver resolver, Uri tree) {
    return resolver.getPersistedUriPermissions().stream()
        .anyMatch(grant -> grant.isReadPermission() && grant.getUri().equals(tree));
  }

  private static void release(android.content.ContentResolver resolver, Uri tree) {
    if (granted(resolver, tree))
      resolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
  }
}
