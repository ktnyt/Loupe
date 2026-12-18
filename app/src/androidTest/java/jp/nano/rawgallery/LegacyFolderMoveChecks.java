package jp.nano.rawgallery;

import static android.provider.MediaStore.MediaColumns.*;
import static jp.nano.rawgallery.PhotoStorageChecks.*;

import android.app.Instrumentation;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.CursorWrapper;
import android.database.MatrixCursor;
import android.database.MergeCursor;
import android.database.sqlite.SQLiteDatabase;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.system.ErrnoException;
import android.system.Os;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import jp.nano.rawgallery.PhotoStorageChecks.Fixture;
import jp.nano.rawgallery.camera.CameraImportFile;
import jp.nano.rawgallery.camera.CameraImportGate;
import jp.nano.rawgallery.camera.CameraImportLedger;
import jp.nano.rawgallery.camera.HistoryDb;
import jp.nano.rawgallery.camera.ImportedKey;
import org.json.JSONObject;

final class LegacyFolderMoveChecks {
  private static final String PRIMARY = PhotoStorage.PRIMARY;
  private static final String BUCKET = "fixture-legacy-folders";
  private static final String MODEL = "Fixture camera";
  private static final String NAME = "LEGACY-LOWER.JPG";
  private static final String SOURCE_SHA = "a".repeat(64);
  private static final String OTHER_SHA = "b".repeat(64);
  private static final long SHOT = 1784712024L;

  private LegacyFolderMoveChecks() {}

  static String probe(Instrumentation test, String secondaryArg) throws Exception {
    Context context = test.getTargetContext();
    require("jp.nano.rawgallery.sd162".equals(context.getPackageName()), "Use the isolated APK");
    require(
        "ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE),
        "Use the isolated emulator");
    String secondary =
        secondaryArg == null ? secondaryVolume(context) : secondaryArg.toLowerCase(Locale.ROOT);
    require(!PhotoStorage.PRIMARY.equals(secondary), "Use an independently mounted SD volume");
    File primaryDir = PhotoStorage.requireWritable(context, PhotoStorage.PRIMARY);
    File secondaryDir = PhotoStorage.requireWritable(context, secondary);
    String fixture = "LoupeFolderProbe-" + UUID.randomUUID();
    String lower = "pictures/CameraSync/" + fixture + "/Nested/";
    String canonical = "Pictures/CameraSync/" + fixture + "/Nested/";
    var resolver = context.getContentResolver();
    var created = new ArrayList<Uri>();
    byte[] bytes = jpeg(0xff57688b);
    String primary = "rejected";
    String scanned = "not_needed";
    try {
      try {
        Uri source = insert(resolver, PhotoStorage.PRIMARY, lower, "probe.JPG", bytes, created);
        publish(resolver, source);
        primary = classify(path(resolver, source), lower, canonical);
      } catch (IllegalArgumentException unavailable) {
        // Provider rejection is a measured outcome; try the separately indexed legacy path below.
      }
      if (!"lower".equals(primary))
        scanned = scanLegacy(context, primaryDir, lower, bytes, created);

      Uri root =
          insert(resolver, secondary, "Pictures/" + fixture + "/", "root.JPG", bytes, created);
      publish(resolver, root);
      boolean existing = path(resolver, root).equals("Pictures/" + fixture + "/");
      Uri target = insert(resolver, secondary, canonical, "probe.JPG", bytes, created);
      boolean pending = canonical.equals(path(resolver, target));
      publish(resolver, target);
      boolean published = canonical.equals(path(resolver, target));
      boolean actualFile = new File(secondaryDir, canonical + "probe.JPG").isFile();
      return "folder probe: primary_insert="
          + primary
          + " primary_scanner="
          + scanned
          + " sd_existing_canonical="
          + existing
          + " sd_pending_canonical="
          + pending
          + " sd_published_canonical="
          + published
          + " sd_file_visible_at_canonical="
          + actualFile;
    } finally {
      for (Uri uri : created) resolver.delete(uri, null, null);
    }
  }

  static String run(Instrumentation test, String secondaryArg, String section) throws Exception {
    Context context = test.getTargetContext();
    require(
        "jp.nano.rawgallery.sd162".equals(context.getPackageName())
            && ("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE)),
        "Use the isolated emulator APK");
    require(E2Settings.hasPhotoAccess(context), "Grant original-photo access");
    String secondary =
        secondaryArg == null ? secondaryVolume(context) : secondaryArg.toLowerCase(Locale.ROOT);
    require(!PRIMARY.equals(secondary), "Choose the isolated SD volume");
    PhotoStorage.requireWritable(context, secondary);
    require(
        Set.of("all", "success", "journal", "guards").contains(section),
        "Choose a supported case group");
    if ("all".equals(section) || "success".equals(section)) {
      checkFolderStrings();
      for (Kind kind : Kind.values())
        scenario(context, secondary, kind, LegacyFolderMoveChecks::checkSuccess);
    }
    if ("all".equals(section) || "journal".equals(section)) {
      for (int version : List.of(5, 6)) checkStagedJournalUpgrade(context, secondary, version);
      for (var boundary :
          List.of(
              PhotoMove.Boundary.PAIRED_LEDGER_UPDATED,
              PhotoMove.Boundary.HISTORY_UPDATED,
              PhotoMove.Boundary.REMAPPED,
              PhotoMove.Boundary.BEFORE_SOURCE_DELETE,
              PhotoMove.Boundary.DELETED))
        scenario(context, secondary, Kind.PAIRED_ARCHIVE, run -> checkResume(run, boundary));
      scenario(context, secondary, Kind.PAIRED, LegacyFolderMoveChecks::checkRollback);
      for (Kind kind : List.of(Kind.PAIRED, Kind.PAIRED_ARCHIVE))
        scenario(context, secondary, kind, LegacyFolderMoveChecks::checkDeletedPairWithoutPin);
      for (Kind kind : Kind.values()) {
        scenario(context, secondary, kind, LegacyFolderMoveChecks::checkCopiedResume);
        scenario(context, secondary, kind, run -> checkLostBinding(run, false));
        scenario(context, secondary, kind, run -> checkLostBinding(run, true));
      }
    }
    if ("all".equals(section) || "guards".equals(section)) {
      scenario(context, secondary, Kind.LEGACY, LegacyFolderMoveChecks::checkUncheckpointedCopy);
      for (Kind kind : Kind.values())
        scenario(context, secondary, kind, LegacyFolderMoveChecks::checkUncheckpointedPublication);
      for (Kind kind : Kind.values()) {
        scenario(context, secondary, kind, run -> checkSourceBeforeFirstHistory(run, false));
        scenario(context, secondary, kind, run -> checkSourceBeforeFirstHistory(run, true));
      }
      scenario(context, secondary, Kind.LEGACY, LegacyFolderMoveChecks::checkLateMatchingHistory);
      for (var boundary :
          List.of(PhotoMove.Boundary.BEFORE_SOURCE_DELETE, PhotoMove.Boundary.HISTORY_UPDATED))
        scenario(
            context,
            secondary,
            Kind.LEGACY,
            run -> checkLateMatchingHistoryAfterRelocation(run, boundary));
      scenario(context, secondary, Kind.LEGACY, LegacyFolderMoveChecks::checkLateSourceAlias);
      scenario(
          context, secondary, Kind.LEGACY, LegacyFolderMoveChecks::checkEndWithLateSourceAlias);
      scenario(
          context, secondary, Kind.LEGACY, LegacyFolderMoveChecks::checkEndWithUnreadablePending);
      for (var boundary :
          List.of(PhotoMove.Boundary.COPIED_BEFORE_CHECKPOINT, PhotoMove.Boundary.COPIED))
        scenario(
            context, secondary, Kind.LEGACY, run -> checkSourceDuringPendingEnd(run, boundary));
      for (Kind kind : List.of(Kind.LEGACY, Kind.ARCHIVE))
        for (String corruption : List.of("canonical", "malformed", "missing-epoch"))
          scenario(context, secondary, kind, run -> checkCorruptSourceProof(run, corruption));
      for (Change change : Change.values())
        scenario(context, secondary, change.kind, run -> checkChange(run, change));
      for (boolean legacy : List.of(false, true)) {
        scenario(context, secondary, Kind.PAIRED, run -> checkErasure(run, legacy, false));
        scenario(context, secondary, Kind.PAIRED, run -> checkErasure(run, legacy, true));
      }
      scenario(context, secondary, Kind.PAIRED, LegacyFolderMoveChecks::checkReversedHistory);
      scenario(context, secondary, Kind.PAIRED, LegacyFolderMoveChecks::checkTargetHistoryConflict);
      scenario(context, secondary, Kind.PAIRED, LegacyFolderMoveChecks::checkSourceBytesPreflight);
      scenario(context, secondary, Kind.PAIRED, LegacyFolderMoveChecks::checkTargetBytes);
      scenario(context, secondary, Kind.PAIRED, LegacyFolderMoveChecks::checkChangedCompletedProof);
      scenario(
          context,
          secondary,
          Kind.LEGACY,
          LegacyFolderMoveChecks::checkPendingFolderAfterAttachment);
      scenario(context, secondary, Kind.LEGACY, LegacyFolderMoveChecks::checkFolderBeforePublish);
      scenario(context, secondary, Kind.PAIRED, LegacyFolderMoveChecks::checkLostDualWitness);
      scenario(context, secondary, Kind.PAIRED, LegacyFolderMoveChecks::checkUnreadableSourceRow);
      scenario(context, secondary, Kind.LEGACY, run -> checkExistingDestinationBinding(run, false));
      scenario(context, secondary, Kind.LEGACY, run -> checkExistingDestinationBinding(run, true));
      scenario(context, secondary, Kind.LEGACY, run -> checkIncompleteEnd(run, false));
      scenario(context, secondary, Kind.LEGACY, run -> checkIncompleteEnd(run, true));
      scenario(context, secondary, Kind.LEGACY, run -> checkEndWithAbsentTarget(run, false));
      scenario(context, secondary, Kind.LEGACY, run -> checkEndWithAbsentTarget(run, true));
      for (Kind kind : List.of(Kind.PAIRED, Kind.PAIRED_ARCHIVE))
        scenario(context, secondary, kind, run -> checkPairedReplacedBinding(run, false));
      scenario(context, secondary, Kind.PAIRED, run -> checkPairedReplacedBinding(run, true));
      for (OrdinaryHistoryChange change : OrdinaryHistoryChange.values())
        scenario(context, secondary, Kind.LEGACY, run -> checkOrdinaryChangedHistory(run, change));
      scenario(context, secondary, Kind.LEGACY, run -> checkWithoutPublishedPin(run, false));
      scenario(context, secondary, Kind.LEGACY, run -> checkWithoutPublishedPin(run, true));
      scenario(context, secondary, Kind.LEGACY, run -> checkSelectedOriginalSpelling(run, false));
      scenario(context, secondary, Kind.LEGACY, run -> checkSelectedOriginalSpelling(run, true));
      for (Kind kind : Kind.values()) {
        for (var boundary :
            List.of(
                PhotoMove.Boundary.COPIED,
                PhotoMove.Boundary.VERIFIED,
                PhotoMove.Boundary.PUBLISHED,
                PhotoMove.Boundary.BEFORE_HISTORY_VERIFY))
          scenario(
              context,
              secondary,
              kind,
              run -> checkEndWithOnlyPendingOrPublishedCopy(run, boundary));
        scenario(context, secondary, kind, LegacyFolderMoveChecks::checkEndWithOriginal);
        scenario(context, secondary, kind, LegacyFolderMoveChecks::checkChangedOriginalAfterCopy);
      }
      for (var boundary :
          List.of(PhotoMove.Boundary.PUBLISHED, PhotoMove.Boundary.BEFORE_HISTORY_VERIFY))
        scenario(
            context, secondary, Kind.LEGACY, run -> checkOrdinaryPublishedRevision(run, boundary));
      scenario(context, secondary, Kind.LEGACY, run -> checkOrdinaryEndSourceBinding(run, false));
      scenario(context, secondary, Kind.LEGACY, run -> checkOrdinaryEndSourceBinding(run, true));
      for (Kind kind : List.of(Kind.PAIRED, Kind.PAIRED_ARCHIVE)) {
        scenario(context, secondary, kind, LegacyFolderMoveChecks::checkPairedEndSourceLost);
        scenario(context, secondary, kind, LegacyFolderMoveChecks::checkPairedForwardTargetLost);
      }
      for (boolean loading : List.of(false, true)) {
        scenario(
            context, secondary, Kind.PAIRED, run -> checkIncompleteMediaQuery(run, loading, true));
        scenario(
            context, secondary, Kind.PAIRED, run -> checkIncompleteMediaQuery(run, loading, false));
      }
      for (Kind kind : List.of(Kind.PAIRED, Kind.PAIRED_ARCHIVE)) {
        scenario(context, secondary, kind, LegacyFolderMoveChecks::checkTargetFolderDrift);
        scenario(context, secondary, kind, LegacyFolderMoveChecks::checkTargetPinDrift);
      }
    }
    return "PASS legacy-folder "
        + section
        + ": simulated lower-case source metadata; real MediaStore bytes, epoch, "
        + "destination folder, publication and deletion on isolated SD";
  }

  private static void checkStagedJournalUpgrade(Context context, String secondary, int oldVersion)
      throws Exception {
    try (Fixture fixture = new Fixture(context, secondary)) {
      var source = MediaStore.Images.Media.getContentUri(PRIMARY, 17L).toString();
      var target = MediaStore.Images.Media.getContentUri(secondary, 23L).toString();
      var pin = new PhotoMoveStore.TargetPin(secondary, "target-epoch", 3L, 4L, "verified-version");
      PhotoMoveStore.Item stagedItem;
      try (var normal = new PhotoMoveStore(fixture.isolatedContext());
          var staged = new PhotoMoveStore(fixture.isolatedContext(), true)) {
        var item =
            new PhotoMoveStore.Item(
                source,
                null,
                "canonical-version",
                SOURCE_SHA,
                "",
                42L,
                null,
                null,
                null,
                PhotoMoveState.QUEUED,
                null);
        normal.begin(secondary, List.of(item), 0);
        staged.beginStaged("test-transfer", secondary, item);
        staged.writing(staged.next(), "test-token", pin);
        staged.attach(staged.next(), target, pin);
        staged.verified(staged.next(), SOURCE_SHA, pin);
        stagedItem = staged.next();
        var db = normal.getWritableDatabase();
        var json =
            new JSONObject()
                .put("volume", secondary)
                .put("epoch", "target-epoch")
                .put("added", 3L)
                .put("modified", 4L)
                .put("version", "verified-version")
                .put("fileModified", 12345L);
        db.execSQL(
            "INSERT INTO staged_aliases VALUES(?,?,?,?,?,?,?,?,?,?,?)",
            new Object[] {
              "old-location",
              "old-version",
              source,
              "source-epoch",
              1L,
              2L,
              target,
              json.toString(),
              42L,
              SOURCE_SHA,
              secondary + ":Pictures/CameraSync/Test.JPG"
            });
        for (String table : List.of("items", "staged_items")) {
          db.execSQL("ALTER TABLE " + table + " DROP COLUMN dual_proof");
          db.execSQL("ALTER TABLE " + table + " DROP COLUMN source_epoch");
        }
        if (oldVersion == 5) {
          db.execSQL("DROP INDEX staged_alias_target");
          db.execSQL("DROP INDEX staged_alias_target_path");
          db.execSQL("ALTER TABLE staged_aliases DROP COLUMN bytes");
          db.execSQL("ALTER TABLE staged_aliases DROP COLUMN sha");
          db.execSQL("ALTER TABLE staged_aliases DROP COLUMN target_path");
        }
        db.setVersion(oldVersion);
      }
      try (var normal = new PhotoMoveStore(fixture.isolatedContext());
          var staged = new PhotoMoveStore(fixture.isolatedContext(), true)) {
        var candidate = normal.next();
        require(
            normal.getReadableDatabase().getVersion() == PhotoMoveStore.VERSION
                && candidate.stage() == PhotoMoveState.QUEUED
                && candidate.dualProof() == null
                && candidate.sourceEpoch() == null
                && stagedItem.equals(staged.next())
                && "test-transfer".equals(staged.stagedId()),
            "Keep normal rows and the exact staged publication state across upgrade");
        var alias = staged.stagedDestinations(target, null).get(0);
        require(
            alias.pin().equals(pin)
                && alias.fileModified() == 12345L
                && (oldVersion == 6
                    ? alias.bytes() == 42L && SOURCE_SHA.equals(alias.sha())
                    : alias.bytes() == 0L && alias.sha() == null),
            "Preserve available staged alias evidence without inventing missing witnesses");
      }
    }
  }

  private static void checkFolderStrings() {
    require(
        "Pictures/CameraSync/MiXeD/Nested/"
                .equals(PhotoMove.moveFolder("pictures/CameraSync/MiXeD/Nested/"))
            && "Pictures/CameraSync/".equals(PhotoMove.moveFolder("Pictures/CameraSync/")),
        "Canonicalize the root only");
    for (String invalid :
        List.of(
            "/pictures/CameraSync/",
            "PICTURES/CameraSync/",
            "Pictures/camerasync/",
            "pictures/CameraSync2/",
            "pictures/CameraSync//",
            "pictures/CameraSync/./",
            "pictures/CameraSync/../",
            "pictures/CameraSync/Below\\Other/",
            "pictures/CameraSync/Below\nOther/"))
      require(PhotoMove.moveFolder(invalid) == null, "Reject paths outside the two exact roots");
  }

  private enum Kind {
    LEGACY(false, false),
    ARCHIVE(false, true),
    PAIRED(true, false),
    PAIRED_ARCHIVE(true, true);

    final boolean pair;
    final boolean e2;

    Kind(boolean pair, boolean e2) {
      this.pair = pair;
      this.e2 = e2;
    }
  }

  private interface Scenario {
    void run(Run fixture) throws Exception;
  }

  private static void scenario(Context context, String secondary, Kind kind, Scenario test)
      throws Exception {
    try (Fixture fixture = new Fixture(context, secondary);
        CameraImportLedger ledger = fixture.ledger();
        HistoryDb history = fixture.history();
        ArchiveStore archive = E2Settings.openRecords(fixture.isolatedContext());
        PhotoMoveStore journal = new PhotoMoveStore(fixture.isolatedContext())) {
      test.run(new Run(fixture, ledger, history, archive, journal, kind));
    }
  }

  private static final class Run {
    final Fixture f;
    final CameraImportLedger ledger;
    final HistoryDb history;
    final ArchiveStore archive;
    final PhotoMoveStore journal;
    final Kind kind;
    final Uri original, alias;
    final byte[] bytes;
    final String storedSha, lowerFolder, archiveKey, archiveBefore;
    final HistoryDb.MoveEvidence legacy, unrelatedLegacy;
    final CameraImportFile transport;
    final CameraImportLedger.MoveContent contents;
    final long mediaId;
    final PhotoRepository.Photo originalPhoto;
    boolean showLower = true;
    boolean aliasCollision;
    boolean changedOwner;
    Uri incompleteUri;
    boolean incompleteLoading;
    boolean incompleteEmpty;
    boolean unreadableFirst;
    Uri staleEmptyPending;

    Run(
        Fixture f,
        CameraImportLedger ledger,
        HistoryDb history,
        ArchiveStore archive,
        PhotoMoveStore journal,
        Kind kind)
        throws Exception {
      this.f = f;
      this.ledger = ledger;
      this.history = history;
      this.archive = archive;
      this.journal = journal;
      this.kind = kind;
      long taken = SHOT + (kind.e2 ? 1 : 0);
      bytes = jpegWithCaptureTime(f, 0xff57688b, taken, taken + 1);
      storedSha = E2Archive.sha256(bytes);
      require(
          !SOURCE_SHA.equals(storedSha),
          "Model normalized camera bytes with a distinct original key");
      original = f.insert(PRIMARY, NAME, bytes, taken * 1000);
      require(
          f.awaitCaptureTime(original, taken * 1000) == taken * 1000,
          "Actual fixture has the requested date taken");
      mediaId = ContentUris.parseId(original);
      alias = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId);
      lowerFolder = "p" + f.path.substring(1);
      transport =
          new CameraImportFile(
              "fixture:" + f.id, "DCIM/100CAM/" + NAME, bytes.length + 17, f.id, SHOT);
      history.recordImport(
          MODEL, f.id, new ImportedKey(NAME, bytes.length, SHOT), alias.toString());
      var selected = history.moveEvidence().get(0);
      long generation;
      try (Cursor media =
          f.resolver.query(
              original,
              new String[] {
                DISPLAY_NAME,
                SIZE,
                DATE_MODIFIED,
                DATE_TAKEN,
                DATE_ADDED,
                GENERATION_ADDED,
                OWNER_PACKAGE_NAME,
                RELATIVE_PATH
              },
              null,
              null,
              null)) {
        require(
            media != null
                && media.moveToFirst()
                && f.isolatedContext().getPackageName().equals(media.getString(6))
                && f.path.equals(media.getString(7)),
            "Fixture source bytes and ownership come from the real provider");
        originalPhoto =
            new PhotoRepository.Photo(
                PhotoMove.galleryUri(original),
                media.getString(0),
                lowerFolder,
                media.getLong(1),
                media.getLong(2),
                media.getLong(3),
                media.getLong(4) * 1000,
                0);
        generation = media.getLong(5);
      }
      var event = new ContentValues();
      event.put("imported_at", originalPhoto.modified);
      require(
          history
                  .getWritableDatabase()
                  .update("imported", event, "id=?", new String[] {Long.toString(selected.getId())})
              == 1,
          "Make the fixture's historical import time exact");
      legacy = history.moveEvidence().get(0);
      history.recordImport(
          "Other camera", f.id, new ImportedKey("OTHER.JPG", 123, SHOT), unrelatedUri());
      unrelatedLegacy =
          history.moveEvidence().stream()
              .filter(row -> row.getId() != legacy.getId())
              .findFirst()
              .orElseThrow();
      if (kind.e2) {
        String epoch = LegacyArchiveMoveProof.epoch(f.isolatedContext());
        archiveKey =
            E2AutoSync.key(
                new E2AutoSync.Candidate(originalPhoto, PRIMARY, epoch, generation),
                BUCKET,
                Long.toString(generation));
        JSONObject payload =
            ArchiveStore.base(originalPhoto)
                .put("key", archiveKey)
                .put("provider", "idrive-e2")
                .put("bucket", BUCKET)
                .put("sha", storedSha)
                .put("version", "folder-fixture-version")
                .put("verifiedAt", (originalPhoto.modified + 1) * 1000);
        archive.put(payload, "verified");
        archiveBefore = archive.get(archiveKey).toString();
      } else {
        archiveKey = null;
        archiveBefore = null;
      }
      if (kind.pair) {
        ledger.adopt(
            transport,
            SOURCE_SHA,
            storedSha,
            bytes.length,
            alias.toString(),
            "JPEG",
            "folder-fixture");
        contents = selectedContent();
        ledger.adopt(
            new CameraImportFile(
                "other:" + f.id, "DCIM/100CAM/OTHER.JPG", bytes.length + 23, f.id, SHOT),
            OTHER_SHA,
            storedSha,
            bytes.length,
            unrelatedUri(),
            "JPEG",
            "other-fixture");
      } else contents = null;
      require(PhotoStorage.select(f.isolatedContext(), f.secondary), "Choose the isolated SD");
    }

    PhotoMove mover(PhotoMove.Faults faults) {
      return mover(faults, f.resolver::openInputStream);
    }

    PhotoMove mover(PhotoMove.Faults faults, PhotoMove.OriginalOpen open) {
      return mover(faults, open, f.resolver::openFileDescriptor);
    }

    PhotoMove mover(
        PhotoMove.Faults faults, PhotoMove.OriginalOpen open, PhotoMove.TargetOpen write) {
      return new PhotoMove(
          f.isolatedContext(),
          ledger,
          history,
          new PhotoMoveStore(f.isolatedContext()),
          faults,
          open,
          write,
          () -> {},
          this::query);
    }

    private Cursor query(Uri uri, String[] columns, Bundle args) {
      Cursor actual = f.resolver.query(uri, columns, args, null);
      if (actual == null) return null;
      if (aliasCollision && alias.equals(uri)) {
        MatrixCursor other = new MatrixCursor(columns, 1);
        other.newRow().add(_ID, mediaId).add(VOLUME_NAME, f.secondary);
        return new MergeCursor(new Cursor[] {actual, other});
      }
      if (uri.equals(incompleteUri) && incompleteEmpty) {
        actual.close();
        actual = new MatrixCursor(columns, 0);
      }
      return new CursorWrapper(actual) {
        @Override
        public Bundle getExtras() {
          if (!uri.equals(incompleteUri) || unreadableFirst) return super.getExtras();
          Bundle extras = new Bundle();
          if (incompleteLoading) extras.putBoolean(DocumentsContract.EXTRA_LOADING, true);
          else extras.putString(DocumentsContract.EXTRA_ERROR, "fixture provider error");
          require(
              getCount() == (incompleteEmpty ? 0 : 1),
              "Exercise exactly the expected incomplete row count");
          return extras;
        }

        @Override
        public boolean moveToFirst() {
          return !(unreadableFirst && uri.equals(incompleteUri) && getCount() == 1)
              && super.moveToFirst();
        }

        @Override
        public long getLong(int column) {
          if (uri.equals(staleEmptyPending) && SIZE.equals(getColumnName(column))) return 0;
          return super.getLong(column);
        }

        @Override
        public String getString(int column) {
          String name = getColumnName(column);
          if ((RELATIVE_PATH.equals(name) && showLower
                  || OWNER_PACKAGE_NAME.equals(name) && changedOwner)
              && getLong(getColumnIndexOrThrow(_ID)) == mediaId
              && PRIMARY.equals(super.getString(getColumnIndexOrThrow(VOLUME_NAME))))
            return RELATIVE_PATH.equals(name) ? lowerFolder : "fixture.other.owner";
          return super.getString(column);
        }
      };
    }

    CameraImportLedger.MoveContent selectedContent() {
      String[] source = {alias.toString(), alias.toString(), alias.toString(), alias.toString()};
      return ledger.moveContents(SOURCE_SHA, source).stream()
          .filter(row -> SOURCE_SHA.equals(row.sourceSha()))
          .findFirst()
          .orElse(null);
    }

    String unrelatedUri() {
      return ContentUris.withAppendedId(
              MediaStore.Images.Media.getContentUri(PRIMARY), Long.MAX_VALUE)
          .toString();
    }

    String historyUri() {
      return history.moveEvidence().stream()
          .filter(row -> row.getId() == legacy.getId())
          .map(HistoryDb.MoveEvidence::getUri)
          .findFirst()
          .orElse(null);
    }

    boolean sourceExists() {
      try (Cursor row = f.resolver.query(original, new String[] {_ID}, null, null, null)) {
        require(row != null, "The mounted original query returns a real result");
        return row.moveToFirst();
      }
    }

    void reopen() {
      journal.close();
      archive.close();
      history.close();
      ledger.close();
    }

    PhotoMove.Plan checkedPlan(PhotoMove mover, String volume) throws Exception {
      var plan = mover.plan(volume);
      require(plan.items().size() == 1, "The expected fixture is the sole move candidate");
      CameraImportGate.lock.lock();
      try {
        var checked = mover.preflight(plan, () -> false);
        require(
            checked.items().equals(plan.items()) && checked.archiveRejected() == 0,
            "Verify the selected bytes and witnesses");
        return checked;
      } finally {
        CameraImportGate.lock.unlock();
      }
    }
  }

  private static void checkSuccess(Run run) throws Exception {
    var identity =
        PhotoRepository.moveIdentity(run.f.isolatedContext(), run.journal, run.originalPhoto);
    try (PhotoMove mover = run.mover(ignored -> {})) {
      if (run.kind == Kind.PAIRED) checkInventoryDestinations(run, mover);
      var checked = run.checkedPlan(mover, run.f.secondary);
      var chosen = checked.items().get(0);
      require(
          (chosen.dualProof() != null) == run.kind.pair
              && (chosen.archiveProof() != null) == run.kind.e2
              && run.historyUri().equals(run.alias.toString())
              && run.f.rows(run.f.secondary).isEmpty()
              && mover.batch() == null,
          "Only the expected witnesses are selected and no copy or history write precedes confirmation");
      if (run.kind.pair)
        require(
            run.contents.equals(run.selectedContent())
                && mover.plan(run.f.secondary).archivePreflight() == null,
            "Preflight leaves both history stores unchanged and a fresh proposal has no start authority");
      mover.begin(checked);
      require(
          mover.run(() -> false, ignored -> {}).done() == 1, "Move the single confirmed fixture");
    }
    Uri target = requireCompleted(run);
    var moved = run.f.photo(target);
    require(
        identity.archiveKey().equals(ArchiveStore.key(moved))
            && identity.tagSource().equals(TagStore.source(moved)),
        "The exact archive and tag identities follow the replacement");
    if (!run.kind.pair) return;
    try (PhotoMove inventory = run.mover(ignored -> {})) {
      checkInventoryPair(
          inventory, target, true, PhotoStorageInventory.Status.ALREADY_THERE, List.of());
    }
    require(PhotoStorage.select(run.f.isolatedContext(), PRIMARY), "Choose the return destination");
    try (PhotoMove returning = run.mover(ignored -> {})) {
      var reverse = run.checkedPlan(returning, PRIMARY);
      var chosen = reverse.items().get(0);
      require(
          chosen.sourceAlias() == null
              && chosen.sourceProof() != null
              && chosen.sourceProof().contents() != null
              && chosen.archiveProof() == null
              && chosen.source().equals(target.toString()),
          "Return from the exact URI with carried dual proof");
      returning.begin(reverse);
      require(
          returning.run(() -> false, ignored -> {}).done() == 1,
          "The paired move can run in reverse");
    }
    Uri returned = run.f.rows(PRIMARY).get(0).uri();
    require(
        run.f.rows(run.f.secondary).isEmpty()
            && run.historyUri().equals(returned.toString())
            && run.selectedContent().uri().equals(returned.toString())
            && Arrays.equals(run.bytes, run.f.read(returned))
            && run.history.moveEvidence().size() == 2
            && run.history.moveEvidence().contains(run.unrelatedLegacy),
        "Reverse move relocates both same rows and preserves all original bytes and unrelated history");
  }

  private static void checkInventoryDestinations(Run run, PhotoMove mover) throws Exception {
    Context context = run.f.isolatedContext();
    String unavailable = "d175-cafe";
    require(
        PhotoStorage.directoryIfWritable(context, unavailable) == null,
        "Use an unmounted fixture SD name");
    try {
      require(
          context.getSharedPreferences("settings", 0).edit().remove("photo_volume").commit()
              && PRIMARY.equals(PhotoStorage.selected(context)),
          "Default to internal storage");
      checkInventoryPair(
          mover, run.original, false, PhotoStorageInventory.Status.ALREADY_THERE, List.of());
      require(
          mover.plan(PRIMARY).items().isEmpty(),
          "An existing photo on the selected volume cannot be moved there");

      require(
          PhotoStorage.select(context, unavailable),
          "Model a remembered SD volume that is unavailable");
      checkInventoryPair(
          mover,
          run.original,
          false,
          PhotoStorageInventory.Status.EXCLUDED,
          List.of(PhotoStorageInventory.Reason.DESTINATION_UNAVAILABLE));
      try {
        mover.plan(unavailable);
        throw new CheckFailure("Planning accepted an unavailable destination");
      } catch (PhotoStorage.Unavailable expected) {
        // A source history match does not make the destination writable.
      }
    } finally {
      require(PhotoStorage.select(context, run.f.secondary), "Restore the writable SD selection");
    }
    checkInventoryPair(
        mover,
        run.original,
        false,
        PhotoStorageInventory.Status.ELIGIBLE,
        List.of(PhotoStorageInventory.Reason.ARCHIVE_CHECK_REQUIRED));
    require(
        mover.batch() == null
            && run.f.rows(run.f.secondary).isEmpty()
            && run.historyUri().equals(run.alias.toString())
            && run.selectedContent().equals(run.contents)
            && Arrays.equals(run.bytes, run.f.read(run.original)),
        "Inspecting all three choices leaves files and both histories untouched");
  }

  private static void checkInventoryPair(
      PhotoMove mover,
      Uri row,
      boolean completed,
      PhotoStorageInventory.Status status,
      List<PhotoStorageInventory.Reason> reasons)
      throws Exception {
    var inventory = mover.inventory();
    require(
        inventory.photos().size() == 1, "One fixture photo contributes to the inventory counts");
    var photo = inventory.photos().get(0);
    String summary = PhotoStorageInventoryActivity.summary(inventory);
    int unresolved = completed ? 2 : 4;
    boolean pending = reasons.contains(PhotoStorageInventory.Reason.ARCHIVE_CHECK_REQUIRED);
    require(
        row.equals(photo.uri())
            && photo.historyMatches()
            && photo.recordedName() == null
            && photo.status() == status
            && photo.reasons().equals(reasons)
            && summary.startsWith("履歴と一致した写真 1枚")
            && summary.contains("履歴との照合待ち 0枚")
            && summary.contains("内容の確認待ち 1枚") == pending
            && inventory.unresolved().stream().mapToInt(PhotoStorageInventory.History::count).sum()
                == unresolved
            && summary.endsWith("確認が必要な履歴 " + unresolved + "件"),
        "The selected destination changes move availability without changing the matching photo count: "
            + status);
  }

  private static Uri requireCompleted(Run run) throws Exception {
    var targets = run.f.rows(run.f.secondary);
    require(
        !run.sourceExists()
            && targets.size() == 1
            && !targets.get(0).pending()
            && !targets.get(0).trashed(),
        "Only one verified published target remains");
    Uri target = targets.get(0).uri();
    require(
        run.f.path.equals(path(run.f.resolver, target))
            && Arrays.equals(run.bytes, run.f.read(target))
            && run.historyUri().equals(target.toString())
            && run.journal.batch() == null
            && run.history.moveEvidence().size() == 2
            && run.history.moveEvidence().contains(run.unrelatedLegacy),
        "The same legacy ID and bytes point to the canonical SD folder and unrelated legacy history stays unchanged");
    if (run.kind.pair) {
      var moved = run.selectedContent();
      require(
          moved != null
              && moved.uri().equals(target.toString())
              && run.contents.fingerprint().equals(moved.fingerprint())
              && run.unrelatedUri().equals(run.ledger.find(OTHER_SHA, run.bytes.length + 23).uri)
              && run.ledger.known(run.transport).sourceSha.equals(SOURCE_SHA)
              && run.ledger.receiptCount() == 2,
          "The selected ledger URI changes while both content keys, fingerprints and receipts survive");
      var completed = run.journal.completed(run.legacy.getId());
      require(
          completed != null
              && completed.contents() != null
              && completed.source().equals(target.toString()),
          "Only matching paired evidence grants the completed proof");
    }
    if (run.kind.e2)
      require(
          run.archiveBefore.equals(run.archive.get(run.archiveKey).toString()),
          "The original E2 record is unchanged");
    return target;
  }

  private static final class InterruptedFixture extends RuntimeException {}

  private static void pause(Run run, PhotoMove.Boundary boundary) throws Exception {
    try (PhotoMove mover =
        run.mover(
            at -> {
              if (at == boundary) throw new InterruptedFixture();
            })) {
      mover.begin(run.checkedPlan(mover, run.f.secondary));
      try {
        mover.run(() -> false, ignored -> {});
        throw new CheckFailure("Expected the move to reach " + boundary);
      } catch (InterruptedFixture expected) {
        // The fixture restarts from the real durable boundaries.
      }
    }
    run.reopen();
  }

  private static void checkCopiedResume(Run run) throws Exception {
    pause(run, PhotoMove.Boundary.COPIED);
    var before = run.journal.next();
    require(
        before.stage() == PhotoMoveState.COPYING && run.storedSha.equals(before.sha()),
        "Resume the checkpointed copy");
    try (PhotoMove resumed =
        run.mover(
            ignored -> {},
            run.f.resolver::openInputStream,
            (uri, mode) -> {
              throw new CheckFailure(
                  "Opening the pending photo for writing would replace a complete copy");
            })) {
      require(
          resumed.run(() -> false, ignored -> {}).done() == 1,
          "Resume with both copies matching the durable checkpoint");
    }
    Uri target = Uri.parse(before.target());
    require(
        run.journal.batch() == null
            && !run.sourceExists()
            && !run.f.row(target).pending()
            && run.historyUri().equals(before.target())
            && (!run.kind.pair || run.selectedContent().uri().equals(before.target()))
            && Arrays.equals(run.bytes, run.f.read(target)),
        "Finish on the original copy without rewriting its bytes");
  }

  private static void checkResume(Run run, PhotoMove.Boundary boundary) throws Exception {
    pause(run, boundary);
    var item = run.journal.next();
    require(
        item != null
            && item.dualProof() != null
            && item.targetPin() != null
            && run.selectedContent().uri().equals(item.target()),
        "The selected ledger write is durable at the boundary");
    boolean firstOnly = boundary == PhotoMove.Boundary.PAIRED_LEDGER_UPDATED;
    require(
        run.historyUri().equals(firstOnly ? run.alias.toString() : item.target())
            && run.sourceExists() == (boundary != PhotoMove.Boundary.DELETED)
            && run.journal.completed(run.legacy.getId()) == null,
        "Only the writes before the interruption have committed");
    try (PhotoMove resumed = run.mover(ignored -> {})) {
      require(
          resumed.run(() -> false, ignored -> {}).done() == 1,
          "Resume from the same paired journal at " + boundary);
    }
    require(
        requireCompleted(run).toString().equals(item.target()),
        "Resume keeps the exact originally allocated target");
  }

  private static void checkDeletedPairWithoutPin(Run run) throws Exception {
    pause(run, PhotoMove.Boundary.DELETED);
    var deleted = run.journal.next();
    Uri target = Uri.parse(deleted.target());
    require(
        deleted.stage() == PhotoMoveState.REMAPPED
            && deleted.targetPin() != null
            && deleted.pendingCompletion() != null
            && !run.sourceExists(),
        "Cut off the paired move after deleting the source and before promoting completion");
    run.journal
        .getWritableDatabase()
        .execSQL(
            "UPDATE items SET target_pin=NULL WHERE source=?", new Object[] {deleted.source()});
    run.reopen();
    var withoutPin = run.journal.next();
    try (PhotoMove resumed = run.mover(ignored -> {})) {
      var failure = expectRefused(() -> resumed.run(() -> false, ignored -> {}));
      require(
          PhotoMoveState.FailureReason.TARGET_PIN.code().equals(failure.reason),
          "Paired completion requires its durable pin");
    }
    require(
        withoutPin.targetPin() == null
            && withoutPin.equals(run.journal.next())
            && run.journal.batch().done() == 0
            && !run.sourceExists()
            && run.journal.completed(run.legacy.getId()) == null
            && run.historyUri().equals(target.toString())
            && run.selectedContent().uri().equals(target.toString())
            && Arrays.equals(run.bytes, run.f.read(target)),
        "A missing paired pin preserves the journal, published copy and both target references");
  }

  private static void checkLostBinding(Run run, boolean deleted) throws Exception {
    pause(run, deleted ? PhotoMove.Boundary.DELETED : PhotoMove.Boundary.REMAPPED);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    String moveUri = PhotoMove.galleryUri(target).toString();
    var db = run.journal.getWritableDatabase();
    if (deleted) {
      var changed = new ContentValues();
      changed.put("tag_source", "fixture-changed-tag");
      require(
          db.update("local_photos", changed, "move_uri=?", new String[] {moveUri}) == 1,
          "Change the exact binding only after the source deletion");
    } else {
      require(
          db.delete("local_photos", "move_uri=?", new String[] {moveUri}) == 1,
          "Remove the exact destination binding at the remapped interruption");
    }
    run.reopen();
    try (PhotoMove resumed = run.mover(ignored -> {})) {
      var failure = expectRefused(() -> resumed.run(() -> false, ignored -> {}));
      require(
          PhotoMoveState.FailureReason.TARGET_PIN.code().equals(failure.reason),
          "A missing or changed binding bars recovery");
      if (deleted) {
        failure = expectRefused(resumed::abandon);
        require(
            PhotoMoveState.FailureReason.TARGET_PIN.code().equals(failure.reason),
            "End after deletion also preserves the damaged journal");
      }
    }
    require(
        before.equals(run.journal.next())
            && run.journal.batch().done() == 0
            && run.sourceExists() != deleted
            && run.historyUri().equals(target.toString())
            && (!run.kind.pair || run.selectedContent().uri().equals(target.toString()))
            && Arrays.equals(run.bytes, run.f.read(target))
            && run.journal.completed(run.legacy.getId()) == null,
        "Keep the destination, both applicable histories and the unfinished journal when the binding is missing or changed");
    if (!deleted)
      require(
          Arrays.equals(run.bytes, run.f.read(run.original)),
          "A remapped photo with no binding keeps its original");
  }

  private static void checkRollback(Run run) throws Exception {
    pause(run, PhotoMove.Boundary.REMAPPED);
    var item = run.journal.next();
    try (PhotoMove ending =
        run.mover(
            at -> {
              if (at == PhotoMove.Boundary.PAIRED_HISTORY_ROLLED_BACK)
                throw new InterruptedFixture();
            })) {
      try {
        ending.abandon();
        throw new CheckFailure("Expected the rollback to stop after restoring only legacy history");
      } catch (InterruptedFixture expected) {
        // The ledger is still at the target and the journal retains the binding witness.
      }
    }
    run.reopen();
    require(
        run.historyUri().equals(run.alias.toString())
            && run.selectedContent().uri().equals(item.target()),
        "Rollback restores the old history URI first");
    try (PhotoMove resumed = run.mover(ignored -> {})) {
      expectRefused(() -> resumed.run(() -> false, ignored -> {}));
      resumed.abandon();
    }
    require(
        run.historyUri().equals(run.alias.toString())
            && run.selectedContent().uri().equals(run.alias.toString())
            && run.journal.batch() == null
            && run.journal.completed(run.legacy.getId()) == null
            && Arrays.equals(run.bytes, run.f.read(run.original))
            && Arrays.equals(run.bytes, run.f.read(Uri.parse(item.target()))),
        "Retrying explicit End restores only the old exact spelling and leaves both verified copies");
  }

  private enum Change {
    DUPLICATE_LEGACY(Kind.PAIRED, true),
    DUPLICATE_CONTENT(Kind.PAIRED, true),
    REPLACED_KEY(Kind.PAIRED, false),
    CHANGED_CONTENT(Kind.PAIRED, false),
    CHANGED_SHA(Kind.PAIRED, false),
    CHANGED_SIZE(Kind.PAIRED, true),
    ALIAS_COLLISION(Kind.PAIRED, true),
    SOURCE_FOLDER(Kind.PAIRED, false),
    SOURCE_OWNER(Kind.PAIRED, true),
    SOURCE_EPOCH(Kind.PAIRED, false),
    SOURCE_GENERATION(Kind.PAIRED, false),
    E2_MISSING(Kind.PAIRED_ARCHIVE, true),
    E2_DUPLICATE(Kind.PAIRED_ARCHIVE, true),
    E2_SHA(Kind.PAIRED_ARCHIVE, true),
    E2_WRONG_KEY(Kind.PAIRED_ARCHIVE, true),
    IMPORT_CLOCK(Kind.PAIRED_ARCHIVE, true);

    final Kind kind;
    final boolean excludeNewPlan;

    Change(Kind kind, boolean excludeNewPlan) {
      this.kind = kind;
      this.excludeNewPlan = excludeNewPlan;
    }

    void change(Run run) throws Exception {
      switch (this) {
        case DUPLICATE_LEGACY ->
            run.history.recordImport(
                MODEL,
                "another",
                new ImportedKey(NAME, run.bytes.length, SHOT),
                run.alias.toString());
        case DUPLICATE_CONTENT -> addReplacementKey(run);
        case REPLACED_KEY -> {
          run.ledger.forgetMissing(SOURCE_SHA);
          addReplacementKey(run);
        }
        case CHANGED_CONTENT ->
            run.ledger
                .getWritableDatabase()
                .execSQL(
                    "UPDATE contents SET capture_group='changed' WHERE source_sha=?",
                    new Object[] {SOURCE_SHA});
        case CHANGED_SHA ->
            run.ledger
                .getWritableDatabase()
                .execSQL(
                    "UPDATE contents SET stored_sha=? WHERE source_sha=?",
                    new Object[] {"1".repeat(64), SOURCE_SHA});
        case CHANGED_SIZE ->
            run.ledger
                .getWritableDatabase()
                .execSQL(
                    "UPDATE contents SET stored_bytes=stored_bytes+1 WHERE source_sha=?",
                    new Object[] {SOURCE_SHA});
        case ALIAS_COLLISION -> run.aliasCollision = true;
        case SOURCE_FOLDER -> run.showLower = false;
        case SOURCE_OWNER -> run.changedOwner = true;
        case SOURCE_EPOCH -> {
          SQLiteDatabase db = run.journal.getWritableDatabase();
          try (Cursor row = db.rawQuery("SELECT dual_proof FROM items", null)) {
            require(row.moveToFirst(), "Read the fixture's saved witness");
            String different =
                new JSONObject(row.getString(0)).put("epoch", "fixture-wrong-epoch").toString();
            db.execSQL("UPDATE items SET dual_proof=?", new Object[] {different});
          }
        }
        case SOURCE_GENERATION -> {
          ContentValues favorite = new ContentValues();
          favorite.put(IS_FAVORITE, 1);
          require(
              run.f.resolver.update(run.original, favorite, null, null) == 1,
              "Change the real source generation");
        }
        case E2_MISSING ->
            run.archive
                .getWritableDatabase()
                .delete("photos", "key=?", new String[] {run.archiveKey});
        case E2_DUPLICATE ->
            run.archive.put(run.archive.get(run.archiveKey).put("key", "d".repeat(32)), "pending");
        case E2_SHA ->
            run.archive.put(run.archive.get(run.archiveKey).put("sha", "1".repeat(64)), "verified");
        case E2_WRONG_KEY -> {
          JSONObject wrong = run.archive.get(run.archiveKey).put("key", "d".repeat(32));
          run.archive
              .getWritableDatabase()
              .delete("photos", "key=?", new String[] {run.archiveKey});
          run.archive.put(wrong, "verified");
        }
        case IMPORT_CLOCK ->
            run.history
                .getWritableDatabase()
                .execSQL(
                    "UPDATE imported SET imported_at=imported_at-10 WHERE id=?",
                    new Object[] {run.legacy.getId()});
      }
    }

    private static void addReplacementKey(Run run) {
      var transport =
          new CameraImportFile(
              "new:" + run.f.id,
              "DCIM/100CAM/REPLACEMENT.JPG",
              run.bytes.length + 19,
              run.f.id,
              SHOT);
      run.ledger.adopt(
          transport,
          "c".repeat(64),
          run.storedSha,
          run.bytes.length,
          run.alias.toString(),
          "JPEG",
          "changed");
    }
  }

  private static void checkChange(Run run, Change change) throws Exception {
    try (PhotoMove mover = run.mover(ignored -> {})) {
      var selected = run.checkedPlan(mover, run.f.secondary);
      if (change != Change.SOURCE_EPOCH) change.change(run);
      if (change.excludeNewPlan) {
        require(
            mover.plan(run.f.secondary).items().isEmpty()
                && mover.inventory(run.f.secondary).photos().stream()
                    .noneMatch(photo -> photo.status() == PhotoStorageInventory.Status.ELIGIBLE),
            "An incompatible paired candidate cannot fall back to one history: " + change);
      }
      mover.begin(selected);
      if (change == Change.SOURCE_EPOCH) change.change(run);
      var before = run.journal.next();
      expectRefused(() -> mover.run(() -> false, ignored -> {}));
      require(
          before.equals(run.journal.next())
              && run.historyUri().equals(run.alias.toString())
              && run.f.rows(run.f.secondary).isEmpty()
              && Arrays.equals(run.bytes, run.f.read(run.original)),
          "The unchanged journal and source survive rejection: " + change);
    }
  }

  private static void checkErasure(Run run, boolean legacy, boolean deleted) throws Exception {
    pause(run, deleted ? PhotoMove.Boundary.DELETED : PhotoMove.Boundary.HISTORY_UPDATED);
    var before = run.journal.next();
    if (legacy) run.history.resetHistory(MODEL, run.f.id);
    else run.ledger.forgetMissing(SOURCE_SHA);
    run.reopen();
    try (PhotoMove mover = run.mover(ignored -> {})) {
      expectRefused(() -> mover.run(() -> false, ignored -> {}));
      require(before.equals(run.journal.next()), "Normal resume refuses erased evidence");
      mover.abandon();
    }
    String expected = deleted ? before.target() : run.alias.toString();
    require(
        run.journal.batch() == null
            && run.journal.completed(run.legacy.getId()) == null
            && run.sourceExists() != deleted
            && Arrays.equals(run.bytes, run.f.read(Uri.parse(before.target())))
            && (legacy
                ? run.historyUri() == null && expected.equals(run.selectedContent().uri())
                : run.selectedContent() == null && expected.equals(run.historyUri())),
        "Explicit End preserves the valid copy and the surviving history without recreating evidence");
    if (!deleted)
      require(
          Arrays.equals(run.bytes, run.f.read(run.original)), "Explicit End kept the source bytes");
  }

  private static void checkReversedHistory(Run run) throws Exception {
    pause(run, PhotoMove.Boundary.BEFORE_HISTORY_VERIFY);
    var before = run.journal.next();
    run.history
        .getWritableDatabase()
        .execSQL(
            "UPDATE imported SET dest_uri=? WHERE id=?",
            new Object[] {before.target(), run.legacy.getId()});
    try (PhotoMove mover = run.mover(ignored -> {})) {
      expectRefused(() -> mover.run(() -> false, ignored -> {}));
      expectRefused(mover::abandon);
    }
    require(
        before.equals(run.journal.next())
            && run.historyUri().equals(before.target())
            && run.selectedContent().uri().equals(run.alias.toString())
            && run.sourceExists(),
        "The unintended old-history-first ordering is preserved for review, not silently repaired");
  }

  private static void checkTargetHistoryConflict(Run run) throws Exception {
    pause(run, PhotoMove.Boundary.VERIFIED);
    var before = run.journal.next();
    try (PhotoMove mover =
        run.mover(
            at -> {
              if (at == PhotoMove.Boundary.PUBLISHED) {
                run.history.recordImport(
                    MODEL,
                    "other-target",
                    new ImportedKey("DIFFERENT.JPG", 7, SHOT),
                    before.target());
              }
            })) {
      var failure = expectRefused(() -> mover.run(() -> false, ignored -> {}));
      require(
          PhotoMoveState.FailureReason.LEDGER_OR_HISTORY_CONFLICT.code().equals(failure.reason),
          "Detect the second history reference before either relocation");
    }
    var current = run.journal.next();
    require(
        current.stage() == PhotoMoveState.UPDATING_HISTORY
            && before.source().equals(current.source())
            && before.target().equals(current.target())
            && before.sha().equals(current.sha())
            && current.targetPin() != null
            && run.historyUri().equals(run.alias.toString())
            && run.selectedContent().uri().equals(run.alias.toString())
            && run.sourceExists(),
        "A separate history at the assigned target blocks the first database write");
  }

  private static void checkSourceBytesPreflight(Run run) throws Exception {
    byte[] different = run.bytes.clone();
    different[different.length - 1] ^= 1;
    try (PhotoMove mover = run.mover(ignored -> {}, uri -> new ByteArrayInputStream(different))) {
      var proposal = mover.plan(run.f.secondary);
      require(
          proposal.items().size() == 1 && proposal.items().get(0).dualProof() != null,
          "The ordinary pair requires full-byte preflight");
      expectRefused(() -> mover.begin(proposal));
      CameraImportGate.lock.lock();
      try {
        var checked = mover.preflight(proposal, () -> false);
        require(
            checked.items().isEmpty() && checked.archiveRejected() == 1,
            "A different SHA excludes the ordinary pair");
      } finally {
        CameraImportGate.lock.unlock();
      }
    }
    require(
        run.journal.batch() == null
            && run.f.rows(run.f.secondary).isEmpty()
            && run.sourceExists()
            && run.historyUri().equals(run.alias.toString())
            && run.selectedContent().equals(run.contents),
        "A failed preflight leaves both histories and the source unchanged");
  }

  private static void checkTargetBytes(Run run) throws Exception {
    pause(run, PhotoMove.Boundary.REMAPPED);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    byte[] changed = run.bytes.clone();
    changed[changed.length - 1] ^= 1;
    var revision = targetVersion(run.f, target);
    var finalCheck = new java.util.concurrent.atomic.AtomicBoolean();
    try (ParcelFileDescriptor writer =
            run.f.resolver.openFileDescriptor(MediaStore.setRequireOriginal(target), "rw");
        PhotoMove mover =
            run.mover(
                at -> {
                  if (at != PhotoMove.Boundary.BEFORE_SOURCE_DELETE) return;
                  try {
                    require(
                        writer != null
                            && Os.pwrite(
                                    writer.getFileDescriptor(),
                                    changed,
                                    changed.length - 1,
                                    1,
                                    changed.length - 1)
                                == 1,
                        "Change one destination byte at the source deletion boundary");
                    Os.fsync(writer.getFileDescriptor());
                    require(
                        revision.equals(targetVersion(run.f, target)),
                        "The destination bytes changed without an indexed revision change");
                    finalCheck.set(true);
                  } catch (IOException | ErrnoException failure) {
                    throw new AssertionError(
                        "Observe the real unindexed destination change", failure);
                  }
                })) {
      var rejected = expectRefused(() -> mover.run(() -> false, ignored -> {}));
      require(
          PhotoMoveState.FailureReason.SHA_MISMATCH.code().equals(rejected.reason),
          "Final retained-descriptor reading rejects different destination bytes");
    }
    require(
        finalCheck.get()
            && run.journal.next().pendingCompletion() != null
            && run.sourceExists()
            && run.historyUri().equals(target.toString())
            && run.selectedContent().uri().equals(target.toString())
            && Arrays.equals(run.bytes, run.f.read(run.original))
            && Arrays.equals(changed, run.f.read(target)),
        "The final destination byte check preserves the source and journal");
  }

  private static void checkPendingFolderAfterAttachment(Run run) throws Exception {
    byte[] marker = jpeg(0xff23b662);
    var assigned = new AtomicReference<Uri>();
    var opens = new AtomicInteger();
    String drift = run.f.path + "PendingDrift/";
    try (PhotoMove move =
        run.mover(
            boundary -> {
              if (boundary != PhotoMove.Boundary.ATTACHED) return;
              var active = run.journal.next();
              Uri target = Uri.parse(active.target());
              assigned.set(target);
              try {
                require(
                    active.stage() == PhotoMoveState.COPYING
                        && active.targetPin() != null
                        && active.targetPin().generationAdded() != null
                        && run.f.row(target).pending(),
                    "Change the ordinary lower-root pending row immediately after attachment");
                run.f.write(target, marker);
                updateFixtureFolder(run, target, drift);
                require(
                    drift.equals(path(run.f.resolver, target))
                        && Arrays.equals(marker, run.f.read(target)),
                    "Observe the changed real pending folder and marker before the attempted copy");
              } catch (IOException unavailable) {
                throw new java.io.UncheckedIOException(unavailable);
              }
            },
            run.f.resolver::openInputStream,
            (uri, mode) -> {
              opens.incrementAndGet();
              return run.f.resolver.openFileDescriptor(uri, mode);
            })) {
      var checked = run.checkedPlan(move, run.f.secondary);
      require(!checked.items().get(0).hasHistoricalProof(), "Use the ordinary legacy-only path");
      move.begin(checked);
      var failure = expectRefused(() -> move.run(() -> false, ignored -> {}));
      Uri target = assigned.get();
      require(
          target != null
              && PhotoMoveState.FailureReason.TARGET_PIN.code().equals(failure.reason)
              && opens.get() == 0
              && run.journal.next().stage() == PhotoMoveState.COPYING
              && run.historyUri().equals(run.alias.toString())
              && Arrays.equals(marker, run.f.read(target))
              && Arrays.equals(run.bytes, run.f.read(run.original)),
          "Check the changed folder before opening for writing and never overwrite its marker");
    } finally {
      if (assigned.get() != null) updateFixtureFolder(run, assigned.get(), run.f.path);
    }
  }

  private static void updateFixtureFolder(Run run, Uri target, String path) {
    var change = new ContentValues();
    change.put(RELATIVE_PATH, path);
    var args = new Bundle();
    args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
    require(
        run.f.resolver.update(target, change, args) == 1,
        "Change only the exact isolated target folder");
  }

  private static void checkFolderBeforePublish(Run run) throws Exception {
    var assigned = new AtomicReference<Uri>();
    String drift = run.f.path + "BeforePublish/";
    try (PhotoMove mover =
        run.mover(
            boundary -> {
              if (boundary != PhotoMove.Boundary.LOWER_BEFORE_PUBLISH) return;
              var current = run.journal.next();
              Uri target = Uri.parse(current.target());
              assigned.set(target);
              require(
                  current.stage() == PhotoMoveState.VERIFIED && !current.hasHistoricalProof(),
                  "Change the ordinary pending folder after final byte verification and before its publish update");
              updateFixtureFolder(run, target, drift);
              require(
                  drift.equals(path(run.f.resolver, target)),
                  "The actual provider now reports the changed folder");
            })) {
      mover.begin(run.checkedPlan(mover, run.f.secondary));
      var failure = expectRefused(() -> mover.run(() -> false, ignored -> {}));
      Uri target = assigned.get();
      var active = run.journal.next();
      require(
          target != null
              && PhotoMoveState.FailureReason.TARGET_PIN.code().equals(failure.reason)
              && active.stage() == PhotoMoveState.VERIFIED
              && run.historyUri().equals(run.alias.toString())
              && Arrays.equals(run.bytes, run.f.read(run.original)),
          "A changed folder fails the conditional publication before history updates");
      Bundle pending = new Bundle();
      pending.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
      try (Cursor row =
          run.f.resolver.query(
              target, new String[] {DISPLAY_NAME, RELATIVE_PATH, IS_PENDING}, pending, null)) {
        require(
            row != null
                && row.moveToFirst()
                && active.token().equals(row.getString(0))
                && drift.equals(row.getString(1))
                && row.getInt(2) == 1
                && Arrays.equals(run.bytes, run.f.read(target)),
            "The failed update leaves the exact file pending under its temporary name");
      }
    } finally {
      if (assigned.get() != null) updateFixtureFolder(run, assigned.get(), run.f.path);
    }
  }

  private static void checkLostDualWitness(Run run) throws Exception {
    try (PhotoMove mover = run.mover(ignored -> {})) {
      mover.begin(run.checkedPlan(mover, run.f.secondary));
      run.ledger.forgetMissing(SOURCE_SHA);
      run.journal
          .getWritableDatabase()
          .execSQL(
              "UPDATE items SET dual_proof=NULL WHERE source=?",
              new Object[] {run.original.toString()});
      run.reopen();
      try {
        mover.run(() -> false, ignored -> {});
        throw new CheckFailure("A removed paired witness must not enable ordinary moves");
      } catch (IllegalArgumentException invalid) {
        require(
            "Invalid legacy move source proof".equals(invalid.getMessage()),
            "A missing paired witness is invalid before task dispatch");
      }
      try (Cursor row =
          run.journal
              .getReadableDatabase()
              .rawQuery(
                  "SELECT stage,dual_proof,expected_sha FROM items WHERE source=?",
                  new String[] {run.original.toString()})) {
        require(
            row.moveToFirst()
                && row.getInt(0) == PhotoMoveState.QUEUED
                && row.isNull(1)
                && run.storedSha.equals(row.getString(2)),
            "Retain the corrupt queued item and its original digest");
      }
      require(
          run.selectedContent() == null
              && run.f.rows(run.f.secondary).isEmpty()
              && run.historyUri().equals(run.alias.toString())
              && Arrays.equals(run.bytes, run.f.read(run.original)),
          "A missing paired witness cannot become ordinary legacy authority");
    }
  }

  private static void checkIncompleteMediaQuery(Run run, boolean loading, boolean empty)
      throws Exception {
    if (empty) pause(run, PhotoMove.Boundary.BEFORE_SOURCE_DELETE);
    try (PhotoMove mover = run.mover(ignored -> {})) {
      if (!empty) mover.begin(run.checkedPlan(mover, run.f.secondary));
      var before = run.journal.next();
      require(
          !empty || before.pendingCompletion() != null,
          "An incomplete zero-row result cannot finalize durable pending completion");
      run.incompleteUri = empty ? run.original : run.alias;
      run.incompleteLoading = loading;
      run.incompleteEmpty = empty;
      var failure = expectRefused(() -> mover.run(() -> false, ignored -> {}));
      var reason =
          empty
              ? PhotoMoveState.FailureReason.SOURCE_IDENTITY
              : PhotoMoveState.FailureReason.SOURCE_ALIAS;
      require(
          reason.code().equals(failure.reason)
              && before.equals(run.journal.next())
              && run.journal.batch().done() == 0
              && run.journal.completed(run.legacy.getId()) == null
              && Arrays.equals(run.bytes, run.f.read(run.original)),
          "Neither an error nor a loading cursor proves absence or uniqueness");
      if (empty)
        require(
            run.historyUri().equals(before.target())
                && run.selectedContent().uri().equals(before.target())
                && Arrays.equals(run.bytes, run.f.read(Uri.parse(before.target()))),
            "Incomplete source evidence keeps the published target and histories");
      else
        require(
            run.historyUri().equals(run.alias.toString())
                && run.selectedContent().uri().equals(run.alias.toString())
                && run.f.rows(run.f.secondary).isEmpty(),
            "Incomplete alias evidence stops before either history or destination is written");
    }
  }

  private static final PhotoIdentity FOREIGN_BINDING =
      new PhotoIdentity("fixture-other-archive", "fixture-other-tag", 719L);

  private static PhotoRepository.Photo fixtureMediaPhoto(Run run, Uri uri) throws IOException {
    String[] columns = {DISPLAY_NAME, RELATIVE_PATH, SIZE, DATE_MODIFIED, DATE_TAKEN, DATE_ADDED};
    try (Cursor row = run.f.resolver.query(uri, columns, null, null, null)) {
      require(
          row != null && row.getCount() == 1 && row.moveToFirst(),
          "Read the exact real fixture metadata without creating a binding");
      return new PhotoRepository.Photo(
          PhotoMove.galleryUri(uri),
          row.getString(0),
          row.getString(1),
          row.getLong(2),
          row.getLong(3),
          row.getLong(4),
          row.getLong(5) * 1000,
          0);
    }
  }

  private static PhotoIdentity readBinding(Run run, PhotoRepository.Photo photo) {
    try (Cursor row =
        run.journal
            .getReadableDatabase()
            .rawQuery(
                "SELECT archive_key,tag_source,sort_time FROM local_photos WHERE location=? AND media_version=?",
                new String[] {
                  PhotoIdentityIndex.location(photo), PhotoIdentityIndex.mediaVersion(photo)
                })) {
      return row.moveToFirst()
          ? new PhotoIdentity(row.getString(0), row.getString(1), row.getLong(2))
          : null;
    }
  }

  private static void checkExistingDestinationBinding(Run run, boolean late) throws Exception {
    pause(run, PhotoMove.Boundary.BEFORE_HISTORY_VERIFY);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    var photo = fixtureMediaPhoto(run, target);
    require(
        readBinding(run, photo) == null,
        "The move has published a target without claiming its identity");
    if (!late)
      PhotoIdentityIndex.save(
          run.journal.getWritableDatabase(), photo, FOREIGN_BINDING, photo.uri.toString());
    try (PhotoMove mover =
        run.mover(
            at -> {
              if (late && at == PhotoMove.Boundary.HISTORY_UPDATED)
                PhotoIdentityIndex.save(
                    run.journal.getWritableDatabase(),
                    photo,
                    FOREIGN_BINDING,
                    photo.uri.toString());
            })) {
      var failure = expectRefused(() -> mover.run(() -> false, ignored -> {}));
      require(
          PhotoMoveState.FailureReason.TARGET_PIN.code().equals(failure.reason),
          "Either the pre-write or in-transaction check refuses an existing destination identity");
    }
    require(
        before.equals(run.journal.next())
            && FOREIGN_BINDING.equals(readBinding(run, photo))
            && run.historyUri().equals(late ? target.toString() : run.alias.toString())
            && Arrays.equals(run.bytes, run.f.read(run.original))
            && Arrays.equals(run.bytes, run.f.read(target)),
        "Keep both copies and never replace the independently established destination identity");
  }

  private static void checkIncompleteEnd(Run run, boolean remapped) throws Exception {
    pause(run, remapped ? PhotoMove.Boundary.REMAPPED : PhotoMove.Boundary.BEFORE_HISTORY_VERIFY);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    var photo = fixtureMediaPhoto(run, target);
    var expectedBinding = remapped ? before.identity() : null;
    run.incompleteUri = remapped ? target : run.original;
    run.incompleteEmpty = true;
    run.incompleteLoading = !remapped;
    try (PhotoMove mover = run.mover(ignored -> {})) {
      var failure = expectRefused(mover::abandon);
      var reason =
          remapped
              ? PhotoMoveState.FailureReason.TARGET_PIN
              : PhotoMoveState.FailureReason.SOURCE_IDENTITY;
      require(
          reason.code().equals(failure.reason),
          "An incomplete End query preserves the failure rather than guessing absence");
    }
    require(
        before.equals(run.journal.next())
            && java.util.Objects.equals(expectedBinding, readBinding(run, photo))
            && run.historyUri().equals(remapped ? target.toString() : run.alias.toString())
            && Arrays.equals(run.bytes, run.f.read(run.original))
            && Arrays.equals(run.bytes, run.f.read(target)),
        "Incomplete End evidence leaves the history URI, binding, both files and journal unchanged");
  }

  private static void checkEndWithAbsentTarget(Run run, boolean lostWitnessedRow) throws Exception {
    pause(run, PhotoMove.Boundary.REMAPPED);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    var photo = fixtureMediaPhoto(run, target);
    require(
        before.targetPin() != null
            && before.targetPin().binding() != null
            && before.identity().equals(readBinding(run, photo)),
        "The ordinary move recorded its exact binding when remapped");
    var older =
        new PhotoRepository.Photo(
            photo.uri,
            photo.name,
            photo.folder,
            photo.size,
            photo.modified - 1,
            photo.taken,
            photo.added,
            0);
    require(
        !PhotoIdentityIndex.location(older).equals(PhotoIdentityIndex.location(photo)),
        "Use a separate version at the same URI");
    var db = run.journal.getWritableDatabase();
    PhotoIdentityIndex.save(db, older, before.identity(), photo.uri.toString());
    if (lostWitnessedRow)
      require(
          db.delete(
                  "local_photos",
                  "rowid=?",
                  new String[] {Long.toString(before.targetPin().binding().rowId())})
              == 1,
          "Remove the recorded row while leaving the other version with the same logical identity and move URI");
    run.f.removeOwned(run.f.row(target));
    try (PhotoMove mover = run.mover(ignored -> {})) {
      if (lostWitnessedRow) {
        var failure = expectRefused(mover::abandon);
        require(
            PhotoMoveState.FailureReason.TARGET_PIN.code().equals(failure.reason)
                && before.equals(run.journal.next())
                && run.historyUri().equals(target.toString()),
            "Do not infer rollback authority from a surviving different version");
      } else {
        mover.abandon();
        require(
            run.journal.batch() == null && run.historyUri().equals(run.alias.toString()),
            "Confirmed absence with the original witness permits a precise rollback");
      }
    }
    require(
        readBinding(run, photo) == null
            && before.identity().equals(readBinding(run, older))
            && run.f.rows(run.f.secondary).isEmpty()
            && Arrays.equals(run.bytes, run.f.read(run.original)),
        "Keep another version with the same move URI and logical identity, regardless of whether the exact witness survived");
  }

  private static void checkPairedReplacedBinding(Run run, boolean raced) throws Exception {
    pause(run, PhotoMove.Boundary.REMAPPED);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    var photo = fixtureMediaPhoto(run, target);
    require(
        before.identity().equals(readBinding(run, photo)) && before.targetPin().binding() != null,
        "Use the exact persisted paired mapping before ending the move");
    if (!raced)
      PhotoIdentityIndex.save(
          run.journal.getWritableDatabase(), photo, FOREIGN_BINDING, photo.uri.toString());
    try (PhotoMove mover =
        run.mover(
            boundary -> {
              if (raced && boundary == PhotoMove.Boundary.PAIRED_HISTORY_ROLLED_BACK)
                PhotoIdentityIndex.save(
                    run.journal.getWritableDatabase(),
                    photo,
                    FOREIGN_BINDING,
                    photo.uri.toString());
            })) {
      var failure = expectRefused(mover::abandon);
      require(
          PhotoMoveState.FailureReason.TARGET_PIN.code().equals(failure.reason),
          "The replaced row never grants rollback authority");
    }
    require(
        before.equals(run.journal.next())
            && run.selectedContent().uri().equals(target.toString())
            && run.historyUri().equals(raced ? run.alias.toString() : target.toString())
            && FOREIGN_BINDING.equals(readBinding(run, photo))
            && Arrays.equals(run.bytes, run.f.read(run.original))
            && Arrays.equals(run.bytes, run.f.read(target)),
        "Preserve both copies, the replaced row and the journal before another history write");
  }

  private enum OrdinaryHistoryChange {
    BEFORE_DELETE,
    AFTER_DELETE,
    END,
    AFTER_DELETE_NAME
  }

  private static void checkOrdinaryChangedHistory(Run run, OrdinaryHistoryChange change)
      throws Exception {
    boolean beforeDelete = change == OrdinaryHistoryChange.BEFORE_DELETE;
    boolean deleted =
        change == OrdinaryHistoryChange.AFTER_DELETE
            || change == OrdinaryHistoryChange.AFTER_DELETE_NAME;
    long changedId = run.legacy.getId();
    if (beforeDelete) {
      String anotherCamera = "Fixture second matching history";
      run.history.recordImport(
          anotherCamera,
          run.f.id,
          new ImportedKey(NAME, run.bytes.length, SHOT),
          run.alias.toString());
      changedId =
          run.history.moveEvidence().stream()
              .filter(row -> anotherCamera.equals(row.getCameraModel()))
              .findFirst()
              .orElseThrow()
              .getId();
    }
    final long selected = changedId;
    pause(run, deleted ? PhotoMove.Boundary.DELETED : PhotoMove.Boundary.REMAPPED);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    var photo = fixtureMediaPhoto(run, target);
    require(
        before.identity().equals(readBinding(run, photo)),
        "Use a verified and mapped target before changing legacy evidence");
    if (beforeDelete)
      require(
          before.legacyIds().split(",").length == 2,
          "Select both independently matching legacy IDs");
    boolean wrongName = change == OrdinaryHistoryChange.AFTER_DELETE_NAME;
    String third =
        ContentUris.withAppendedId(
                MediaStore.Images.Media.getContentUri(PRIMARY), Long.MAX_VALUE - 3)
            .toString();
    Runnable corrupt =
        () -> {
          var values = new ContentValues();
          if (wrongName) values.put("file_name", "DIFFERENT.JPG");
          else values.put("dest_uri", third);
          require(
              run.history
                      .getWritableDatabase()
                      .update("imported", values, "id=?", new String[] {Long.toString(selected)})
                  == 1,
              "Change only one selected history row");
        };
    if (!beforeDelete) corrupt.run();
    try (PhotoMove mover =
        run.mover(
            at -> {
              if (beforeDelete && at == PhotoMove.Boundary.BEFORE_SOURCE_DELETE) corrupt.run();
            })) {
      var failure =
          change == OrdinaryHistoryChange.END
              ? expectRefused(mover::abandon)
              : expectRefused(() -> mover.run(() -> false, ignored -> {}));
      var reason =
          wrongName
              ? PhotoMoveState.FailureReason.HISTORY_IDENTITY
              : PhotoMoveState.FailureReason.HISTORY_RELOCATION;
      require(
          reason.code().equals(failure.reason),
          "The selected history no longer authorizes completion or End");
    }
    var saved =
        run.history.moveEvidence().stream()
            .filter(row -> row.getId() == selected)
            .findFirst()
            .orElseThrow();
    require(
        before.equals(run.journal.next())
            && run.journal.batch().done() == 0
            && run.sourceExists() != deleted
            && saved.getUri().equals(wrongName ? target.toString() : third)
            && (!wrongName || saved.getName().equals("DIFFERENT.JPG"))
            && (!beforeDelete || run.historyUri().equals(target.toString()))
            && run.history.moveEvidence().contains(run.unrelatedLegacy)
            && before.identity().equals(readBinding(run, photo))
            && Arrays.equals(run.bytes, run.f.read(target)),
        "Do not repair the changed row or clear the journal; keep the published target, mapping and unrelated history");
    if (!deleted)
      require(
          Arrays.equals(run.bytes, run.f.read(run.original)),
          "Changed history cannot authorize deleting the original");
  }

  private static void checkWithoutPublishedPin(Run run, boolean end) throws Exception {
    pause(run, PhotoMove.Boundary.BEFORE_HISTORY_VERIFY);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    require(
        before.stage() == PhotoMoveState.UPDATING_HISTORY
            && before.targetPin() != null
            && run.historyUri().equals(run.alias.toString()),
        "The pin was saved at publication");
    var lost = new ContentValues();
    lost.putNull("target_pin");
    require(
        run.journal
                .getWritableDatabase()
                .update("items", lost, "source=?", new String[] {before.source()})
            == 1,
        "Remove the published witness from the synthetic journal");
    before = run.journal.next();
    run.f.removeOwned(run.f.row(run.original));
    var renamed = new ContentValues();
    renamed.put(DISPLAY_NAME, "RENAMED-BEFORE-END.JPG");
    require(
        run.f.resolver.update(target, renamed, null, null) == 1,
        "Rename the real published target externally");
    var photo = fixtureMediaPhoto(run, target);
    require(
        photo.name.equals("RENAMED-BEFORE-END.JPG")
            && photo.folder.equals(run.f.path)
            && Arrays.equals(run.bytes, run.f.read(target)),
        "The target still has the same bytes and folder under its new name");
    try (PhotoMove mover = run.mover(ignored -> {})) {
      var failure =
          end
              ? expectRefused(mover::abandon)
              : expectRefused(() -> mover.run(() -> false, ignored -> {}));
      require(
          PhotoMoveState.FailureReason.SOURCE_IDENTITY.code().equals(failure.reason),
          "Resume and End cannot mint a published witness when the original is already gone");
    }
    require(
        before.equals(run.journal.next())
            && run.journal.batch().done() == 0
            && !run.sourceExists()
            && run.historyUri().equals(run.alias.toString())
            && run.history.moveEvidence().contains(run.unrelatedLegacy)
            && readBinding(run, photo) == null
            && Arrays.equals(run.bytes, run.f.read(target)),
        "Leave the renamed published file and old histories in place with the journal open");
  }

  private static void checkSelectedOriginalSpelling(Run run, boolean mixedMatches)
      throws Exception {
    var uri = new ContentValues();
    uri.put("dest_uri", run.original.toString());
    require(
        run.history
                .getWritableDatabase()
                .update("imported", uri, "id=?", new String[] {Long.toString(run.legacy.getId())})
            == 1,
        "The matching legacy row originally stores the exact image URI");
    String otherModel = "Separate aggregate history";
    run.history.recordImport(
        otherModel,
        run.f.id,
        new ImportedKey(mixedMatches ? NAME : "NOT-THE-RECORD.JPG", run.bytes.length, SHOT),
        run.alias.toString());
    var aggregate =
        run.history.moveEvidence().stream()
            .filter(row -> otherModel.equals(row.getCameraModel()))
            .findFirst()
            .orElseThrow();
    if (mixedMatches) {
      try (PhotoMove mover = run.mover(ignored -> {})) {
        require(
            mover.plan(run.f.secondary).items().isEmpty()
                && mover.inventory(run.f.secondary).photos().stream()
                    .noneMatch(photo -> photo.status() == PhotoStorageInventory.Status.ELIGIBLE),
            "Matching histories with different URI spellings cannot be collapsed into one rollback origin");
      }
      require(
          run.journal.batch() == null
              && run.historyUri().equals(run.original.toString())
              && run.history.moveEvidence().contains(aggregate)
              && run.f.rows(run.f.secondary).isEmpty(),
          "A mixed spelling leaves every row and file unchanged");
    } else {
      pause(run, PhotoMove.Boundary.HISTORY_UPDATED);
      var before = run.journal.next();
      require(
          before.sourceAlias() == null
              && before.legacyIds().equals(Long.toString(run.legacy.getId()))
              && run.historyUri().equals(before.target()),
          "An unselected aggregate history cannot choose the saved rollback URI");
      try (PhotoMove mover = run.mover(ignored -> {})) {
        mover.abandon();
      }
      require(
          run.journal.batch() == null
              && run.historyUri().equals(run.original.toString())
              && run.history.moveEvidence().contains(aggregate)
              && Arrays.equals(run.bytes, run.f.read(run.original))
              && Arrays.equals(run.bytes, run.f.read(Uri.parse(before.target()))),
          "Return only the selected history to the same original spelling, preserving the unselected aggregate history");
    }
  }

  private static void checkEndWithOnlyPendingOrPublishedCopy(Run run, PhotoMove.Boundary boundary)
      throws Exception {
    pause(run, boundary);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    boolean pending =
        boundary == PhotoMove.Boundary.COPIED || boundary == PhotoMove.Boundary.VERIFIED;
    int stage =
        switch (boundary) {
          case COPIED -> PhotoMoveState.COPYING;
          case PUBLISHED, BEFORE_HISTORY_VERIFY -> PhotoMoveState.UPDATING_HISTORY;
          default -> PhotoMoveState.VERIFIED;
        };
    require(
        before.stage() == stage
            && run.storedSha.equals(before.sha())
            && run.f.row(target).pending() == pending
            && Arrays.equals(run.bytes, run.f.read(target)),
        "Stop with a durable digest and a complete copy before the history update");
    run.f.removeOwned(run.f.row(run.original));
    try (PhotoMove mover = run.mover(ignored -> {})) {
      var failure = expectRefused(mover::abandon);
      require(
          PhotoMoveState.FailureReason.SOURCE_IDENTITY.code().equals(failure.reason),
          "End requires the intact original before discarding a copy or closing an unremapped journal");
    }
    require(
        before.equals(run.journal.next())
            && run.journal.batch().done() == 0
            && run.historyUri().equals(run.alias.toString())
            && !run.sourceExists()
            && (!run.kind.pair || run.contents.equals(run.selectedContent()))
            && Arrays.equals(run.bytes, run.f.read(target))
            && run.f.row(target).pending() == pending,
        "Keep the only copy and the journal when the original disappears before remapping");
  }

  private static void checkEndWithOriginal(Run run) throws Exception {
    pause(run, PhotoMove.Boundary.COPIED);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    require(
        run.f.row(target).pending() && Arrays.equals(run.bytes, run.f.read(target)),
        "Use an exact pending copy");
    try (PhotoMove mover = run.mover(ignored -> {})) {
      mover.abandon();
    }
    require(
        run.journal.batch() == null
            && run.f.rows(run.f.secondary).isEmpty()
            && run.historyUri().equals(run.alias.toString())
            && (!run.kind.pair || run.contents.equals(run.selectedContent()))
            && Arrays.equals(run.bytes, run.f.read(run.original)),
        "End can clean the proven pending file only while the exact original is intact");
  }

  private static void checkSourceBeforeFirstHistory(Run run, boolean deleted) throws Exception {
    var afterHook = new java.util.concurrent.atomic.AtomicBoolean();
    byte[] different = run.bytes.clone();
    different[different.length - 1] ^= 1;
    Uri sourceOpen = MediaStore.setRequireOriginal(run.original);
    try (var mover =
        run.mover(
            at -> {
              if (at != PhotoMove.Boundary.BEFORE_HISTORY_VERIFY) return;
              afterHook.set(true);
              if (deleted) {
                try {
                  run.f.removeOwned(run.f.row(run.original));
                } catch (IOException unavailable) {
                  throw new java.io.UncheckedIOException(unavailable);
                }
              }
            },
            uri ->
                afterHook.get() && !deleted && sourceOpen.equals(uri)
                    ? new ByteArrayInputStream(different)
                    : run.f.resolver.openInputStream(uri))) {
      mover.begin(run.checkedPlan(mover, run.f.secondary));
      expectRefused(() -> mover.run(() -> false, ignored -> {}));
    }
    var item = run.journal.next();
    require(
        afterHook.get()
            && item.stage() == PhotoMoveState.UPDATING_HISTORY
            && run.sourceExists() != deleted
            && run.historyUri().equals(run.alias.toString())
            && (!run.kind.pair || run.contents.equals(run.selectedContent()))
            && Arrays.equals(run.bytes, run.f.read(Uri.parse(item.target()))),
        "Fail before the first history write when the source changes or disappears");
  }

  private static void checkLateMatchingHistory(Run run) throws Exception {
    try (var mover =
        run.mover(
            at -> {
              if (at == PhotoMove.Boundary.BEFORE_HISTORY_VERIFY)
                run.history.recordImport(
                    "Late matching camera",
                    run.f.id,
                    new ImportedKey(NAME, run.bytes.length, SHOT),
                    run.original.toString());
            })) {
      mover.begin(run.checkedPlan(mover, run.f.secondary));
      var failure = expectRefused(() -> mover.run(() -> false, ignored -> {}));
      require(
          PhotoMoveState.FailureReason.LEDGER_OR_HISTORY_CONFLICT.code().equals(failure.reason),
          "A late matching exact/aggregate history is a new conflict");
    }
    require(
        run.sourceExists()
            && run.historyUri().equals(run.alias.toString())
            && run.history.moveEvidence().stream()
                .anyMatch(
                    row ->
                        "Late matching camera".equals(row.getCameraModel())
                            && run.original.toString().equals(row.getUri()))
            && run.journal.next().stage() == PhotoMoveState.UPDATING_HISTORY,
        "Keep both legacy references and the original without closing the journal");
  }

  private static void checkLateMatchingHistoryAfterRelocation(Run run, PhotoMove.Boundary boundary)
      throws Exception {
    pause(run, boundary);
    var before = run.journal.next();
    run.history.recordImport(
        "Late matching camera",
        run.f.id,
        new ImportedKey(NAME, run.bytes.length, SHOT),
        run.alias.toString());
    try (var mover = run.mover(ignored -> {})) {
      var failure =
          boundary == PhotoMove.Boundary.BEFORE_SOURCE_DELETE
              ? expectRefused(() -> mover.run(() -> false, ignored -> {}))
              : expectRefused(mover::abandon);
      require(
          PhotoMoveState.FailureReason.LEDGER_OR_HISTORY_CONFLICT.code().equals(failure.reason),
          "Late matching history stops both source deletion and End rollback");
    }
    require(
        before.equals(run.journal.next())
            && run.sourceExists()
            && run.historyUri().equals(before.target())
            && Arrays.equals(run.bytes, run.f.read(Uri.parse(before.target()))),
        "Keep both files and the relocated selected reference when another match appears");
  }

  private static void checkLateSourceAlias(Run run) throws Exception {
    try (var mover =
        run.mover(
            at -> {
              if (at == PhotoMove.Boundary.BEFORE_HISTORY_VERIFY) run.aliasCollision = true;
            })) {
      mover.begin(run.checkedPlan(mover, run.f.secondary));
      var failure = expectRefused(() -> mover.run(() -> false, ignored -> {}));
      require(
          PhotoMoveState.FailureReason.SOURCE_ALIAS.code().equals(failure.reason),
          "Refuse an aggregate alias that becomes ambiguous after confirmation");
    }
    require(
        run.sourceExists()
            && run.historyUri().equals(run.alias.toString())
            && run.journal.next().stage() == PhotoMoveState.UPDATING_HISTORY,
        "An ambiguous alias does not grant a history update");
  }

  private static void checkEndWithLateSourceAlias(Run run) throws Exception {
    pause(run, PhotoMove.Boundary.REMAPPED);
    var before = run.journal.next();
    run.aliasCollision = true;
    try (var mover = run.mover(ignored -> {})) {
      var rejected = expectRefused(mover::abandon);
      require(
          PhotoMoveState.FailureReason.SOURCE_ALIAS.code().equals(rejected.reason),
          "End must not adopt a newly ambiguous source reference");
    }
    require(
        before.equals(run.journal.next())
            && run.sourceExists()
            && run.historyUri().equals(before.target())
            && Arrays.equals(run.bytes, run.f.read(Uri.parse(before.target()))),
        "Keep both files and the exact binding if the source alias becomes ambiguous");
  }

  private static void checkEndWithUnreadablePending(Run run) throws Exception {
    pause(run, PhotoMove.Boundary.COPIED_BEFORE_CHECKPOINT);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    Uri targetOpen = MediaStore.setRequireOriginal(target);
    run.staleEmptyPending = target;
    byte[] changed = run.bytes.clone();
    changed[changed.length - 1] ^= 1;
    var unindexedSourceRevision = targetVersion(run.f, run.original);
    try (ParcelFileDescriptor writer =
            run.f.resolver.openFileDescriptor(MediaStore.setRequireOriginal(run.original), "rw");
        var mover =
            run.mover(
                ignored -> {},
                run.f.resolver::openInputStream,
                (uri, mode) -> {
                  if ("r".equals(mode) && targetOpen.equals(uri)) {
                    throw new FileNotFoundException("Injected pending open failure");
                  }
                  return run.f.resolver.openFileDescriptor(uri, mode);
                })) {
      require(
          writer != null
              && Os.pwrite(
                      writer.getFileDescriptor(),
                      changed,
                      changed.length - 1,
                      1,
                      changed.length - 1)
                  == 1,
          "Edit only the original fixture");
      Os.fsync(writer.getFileDescriptor());
      require(
          unindexedSourceRevision.equals(targetVersion(run.f, run.original)),
          "The changed original remains the same indexed revision");
      try {
        mover.abandon();
        throw new CheckFailure("End removed a pending copy after a failed read");
      } catch (FileNotFoundException unavailable) {
        require(
            "Injected pending open failure".equals(unavailable.getMessage()),
            "The pending-open failure is the reason End retains it");
      }
    }
    require(
        before.equals(run.journal.next())
            && before.sha() == null
            && Arrays.equals(changed, run.f.read(run.original))
            && run.f.row(target).pending()
            && Arrays.equals(run.bytes, run.f.read(target)),
        "A stale zero-size row and a failed read do not prove there is no pending copy");
  }

  private static void checkSourceDuringPendingEnd(Run run, PhotoMove.Boundary boundary)
      throws Exception {
    pause(run, boundary);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    Uri targetOpen = MediaStore.setRequireOriginal(target);
    byte[] different = run.bytes.clone();
    different[different.length - 1] ^= 1;
    var changed = new java.util.concurrent.atomic.AtomicBoolean();
    var sourceRevision = targetVersion(run.f, run.original);
    try (ParcelFileDescriptor writer =
            run.f.resolver.openFileDescriptor(MediaStore.setRequireOriginal(run.original), "rw");
        var mover =
            run.mover(
                ignored -> {},
                uri -> {
                  if (targetOpen.equals(uri) && changed.compareAndSet(false, true)) {
                    require(writer != null, "Hold the source file descriptor across End");
                    var fd = writer.getFileDescriptor();
                    try {
                      require(
                          Os.pwrite(fd, different, different.length - 1, 1, different.length - 1)
                              == 1,
                          "Mutate one source byte without changing its length");
                      Os.fsync(fd);
                    } catch (ErrnoException failure) {
                      throw new IOException("Controlled source fixture mutation failed", failure);
                    }
                    require(
                        sourceRevision.equals(targetVersion(run.f, run.original)),
                        "The changed source still has the same indexed revision");
                  }
                  return run.f.resolver.openInputStream(uri);
                })) {
      try {
        mover.abandon();
        throw new CheckFailure("End deleted the only unmodified copy");
      } catch (StagedFileWitness.Changed expected) {
        require(
            changed.get() && sourceRevision.equals(targetVersion(run.f, run.original)),
            "The retained descriptor rejects the unindexed source write");
      }
    }
    require(
        before.equals(run.journal.next())
            && Arrays.equals(different, run.f.read(run.original))
            && run.f.row(target).pending()
            && Arrays.equals(run.bytes, run.f.read(target)),
        "End retains the good pending copy if a raw write changes the source during verification");
  }

  private static void checkCorruptSourceProof(Run run, String corruption) throws Exception {
    pause(run, PhotoMove.Boundary.COPIED);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    require(
        before.sourceEpoch() != null && before.sha().equals(run.storedSha),
        "A scoped lower move persists its source proof before an interruption");
    var corrupt = new ContentValues();
    switch (corruption) {
      case "canonical" ->
          corrupt.put(
              "version", before.version().replace("pictures/CameraSync/", "Pictures/CameraSync/"));
      case "malformed" -> corrupt.put("version", "unreadable fixture revision");
      case "missing-epoch" -> corrupt.putNull("source_epoch");
      default -> throw new AssertionError(corruption);
    }
    var db = run.journal.getWritableDatabase();
    require(
        db.update("items", corrupt, "source=?", new String[] {before.source()}) == 1,
        "Mutate only the synthetic private journal");
    run.f.removeOwned(run.f.row(run.original));
    try (var mover = run.mover(ignored -> {})) {
      for (Operation operation :
          List.<Operation>of(mover::abandon, () -> mover.run(() -> false, ignored -> {}))) {
        try {
          operation.run();
          throw new CheckFailure("A malformed scoped proof must not fall back to an older move");
        } catch (IllegalArgumentException invalid) {
          require(
              "Invalid legacy move source proof".equals(invalid.getMessage()),
              "Refuse inconsistent scope before any mutation");
        }
      }
    }
    try (Cursor row =
        db.rawQuery(
            "SELECT stage,target,sha FROM items WHERE source=?", new String[] {before.source()})) {
      require(
          row.moveToFirst()
              && row.getInt(0) == PhotoMoveState.COPYING
              && before.target().equals(row.getString(1))
              && before.sha().equals(row.getString(2)),
          "Keep the unfinished journal for review");
    }
    require(
        !run.sourceExists()
            && run.f.row(target).pending()
            && Arrays.equals(run.bytes, run.f.read(target))
            && run.historyUri().equals(run.alias.toString()),
        "Keep the sole pending copy and history after private journal corruption");
  }

  private static void checkUncheckpointedCopy(Run run) throws Exception {
    pause(run, PhotoMove.Boundary.COPIED_BEFORE_CHECKPOINT);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    require(
        before.stage() == PhotoMoveState.COPYING
            && before.sha() == null
            && Arrays.equals(run.bytes, run.f.read(target)),
        "Leave a synced copy before the digest write");
    byte[] different = run.bytes.clone();
    different[different.length - 1] ^= 1;
    Uri sourceOpen = MediaStore.setRequireOriginal(run.original);
    try (PhotoMove mover =
        run.mover(
            ignored -> {},
            uri ->
                sourceOpen.equals(uri)
                    ? new ByteArrayInputStream(different)
                    : run.f.resolver.openInputStream(uri))) {
      expectRefused(mover::abandon);
      expectRefused(() -> mover.run(() -> false, ignored -> {}));
    }
    require(
        before.equals(run.journal.next())
            && run.f.row(target).pending()
            && Arrays.equals(run.bytes, run.f.read(target))
            && run.sourceExists(),
        "Preserve complete uncheckpointed bytes if the source no longer matches");
    try (PhotoMove mover = run.mover(ignored -> {})) {
      require(
          mover.run(() -> false, ignored -> {}).done() == 1
              && run.historyUri().equals(target.toString()),
          "An exact surviving copy resumes at the same URI");
    }
  }

  private static void checkUncheckpointedPublication(Run run) throws Exception {
    pause(run, PhotoMove.Boundary.PROVIDER_PUBLISHED);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    require(
        before.stage() == PhotoMoveState.VERIFIED && !run.f.row(target).pending(),
        "Stop after provider publication and before the journal update");
    try (PhotoMove mover = run.mover(ignored -> {})) {
      expectRefused(mover::abandon);
      expectRefused(() -> mover.run(() -> false, ignored -> {}));
    }
    require(
        before.equals(run.journal.next())
            && run.sourceExists()
            && Arrays.equals(run.bytes, run.f.read(target))
            && run.historyUri().equals(run.alias.toString())
            && (!run.kind.pair || run.contents.equals(run.selectedContent())),
        "A publication with no verified revision retains both files, both histories and journal");
  }

  private static void checkChangedOriginalAfterCopy(Run run) throws Exception {
    pause(run, PhotoMove.Boundary.COPIED);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    require(
        before.stage() == PhotoMoveState.COPYING
            && run.storedSha.equals(before.sha())
            && run.f.row(target).pending(),
        "The sync-complete copy digest is durable before interruption");
    byte[] different = run.bytes.clone();
    different[different.length - 1] ^= 1;
    Uri sourceOpen = MediaStore.setRequireOriginal(run.original);
    try (PhotoMove mover =
        run.mover(
            ignored -> {},
            uri ->
                sourceOpen.equals(uri)
                    ? new ByteArrayInputStream(different)
                    : run.f.resolver.openInputStream(uri))) {
      var end = expectRefused(mover::abandon);
      var resume = expectRefused(() -> mover.run(() -> false, ignored -> {}));
      require(
          PhotoMoveState.FailureReason.SHA_MISMATCH.code().equals(end.reason)
              && PhotoMoveState.FailureReason.SHA_MISMATCH.code().equals(resume.reason),
          "The saved copy SHA detects different original bytes even when length and provider metadata match");
    }
    require(
        before.equals(run.journal.next())
            && run.journal.batch().done() == 0
            && run.historyUri().equals(run.alias.toString())
            && (!run.kind.pair || run.contents.equals(run.selectedContent()))
            && Arrays.equals(run.bytes, run.f.read(run.original))
            && Arrays.equals(run.bytes, run.f.read(target))
            && run.f.row(target).pending(),
        "Keep the earlier copy and journal when current original bytes no longer match");
  }

  private static void checkOrdinaryPublishedRevision(Run run, PhotoMove.Boundary boundary)
      throws Exception {
    pause(run, boundary);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    var photo = fixtureMediaPhoto(run, target);
    var pin = before.targetPin();
    require(
        pin != null && pin.generationModified() != null && !run.f.row(target).pending(),
        "Persist the actual published revision at the publication boundary");
    var update = new ContentValues();
    update.put(DISPLAY_NAME, "TEMP-REVISION.JPG");
    require(
        run.f.resolver.update(target, update, null, null) == 1,
        "Change the published file generation");
    update.put(DISPLAY_NAME, photo.name);
    require(
        run.f.resolver.update(target, update, null, null) == 1, "Restore the same published name");
    try (Cursor cursor =
        run.f.resolver.query(
            target,
            new String[] {GENERATION_ADDED, GENERATION_MODIFIED, RELATIVE_PATH, DISPLAY_NAME},
            null,
            null,
            null)) {
      require(
          cursor != null
              && cursor.moveToFirst()
              && cursor.getLong(0) == pin.generationAdded()
              && cursor.getLong(1) > pin.generationModified()
              && run.f.path.equals(cursor.getString(2))
              && photo.name.equals(cursor.getString(3)),
          "Change only the generation relevant to the saved publication proof");
    }
    try (PhotoMove mover = run.mover(ignored -> {})) {
      var resume = expectRefused(() -> mover.run(() -> false, ignored -> {}));
      var end = expectRefused(mover::abandon);
      require(
          PhotoMoveState.FailureReason.TARGET_PIN.code().equals(resume.reason)
              && PhotoMoveState.FailureReason.TARGET_PIN.code().equals(end.reason),
          "Do not replace the actual publication witness with a newer revision");
    }
    require(
        before.equals(run.journal.next())
            && run.journal.batch().done() == 0
            && run.historyUri().equals(run.alias.toString())
            && run.history.moveEvidence().contains(run.unrelatedLegacy)
            && readBinding(run, fixtureMediaPhoto(run, target)) == null
            && Arrays.equals(run.bytes, run.f.read(run.original))
            && Arrays.equals(run.bytes, run.f.read(target)),
        "Preserve the same journal, both files, and original history after a later generation change");
  }

  private static void checkPairedForwardTargetLost(Run run) throws Exception {
    try (PhotoMove mover =
        run.mover(
            at -> {
              if (at == PhotoMove.Boundary.PAIRED_LEDGER_UPDATED) {
                try {
                  run.f.removeOwned(run.f.row(Uri.parse(run.journal.next().target())));
                } catch (IOException unavailable) {
                  throw new java.io.UncheckedIOException(unavailable);
                }
              }
            })) {
      mover.begin(run.checkedPlan(mover, run.f.secondary));
      var failure = expectRefused(() -> mover.run(() -> false, ignored -> {}));
      require(
          PhotoMoveState.FailureReason.TARGET_PIN.code().equals(failure.reason),
          "Reject the lost target after only the ledger is committed");
    }
    var item = run.journal.next();
    require(
        item != null
            && item.stage() == PhotoMoveState.UPDATING_HISTORY
            && item.targetPin() != null
            && run.journal.batch().done() == 0
            && run.journal.completed(run.legacy.getId()) == null
            && run.selectedContent().uri().equals(item.target())
            && run.historyUri().equals(run.alias.toString())
            && run.history.moveEvidence().contains(run.unrelatedLegacy)
            && run.f.rows(run.f.secondary).isEmpty()
            && Arrays.equals(run.bytes, run.f.read(run.original)),
        "Keep the original and the first database's partial journal without moving the legacy row to the lost file");
  }

  private static void checkPairedEndSourceLost(Run run) throws Exception {
    pause(run, PhotoMove.Boundary.REMAPPED);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    var photo = fixtureMediaPhoto(run, target);
    try (PhotoMove mover =
        run.mover(
            at -> {
              if (at == PhotoMove.Boundary.PAIRED_HISTORY_ROLLED_BACK) {
                try {
                  run.f.removeOwned(run.f.row(run.original));
                } catch (IOException unavailable) {
                  throw new java.io.UncheckedIOException(unavailable);
                }
              }
            })) {
      var failure = expectRefused(mover::abandon);
      require(
          PhotoMoveState.FailureReason.SOURCE_IDENTITY.code().equals(failure.reason),
          "Stop after the first database if the original disappears");
    }
    require(
        before.equals(run.journal.next())
            && !run.sourceExists()
            && run.historyUri().equals(run.alias.toString())
            && run.selectedContent().uri().equals(target.toString())
            && before.identity().equals(readBinding(run, photo))
            && Arrays.equals(run.bytes, run.f.read(target)),
        "Retain the one pending journal and the verified copy after an interrupted rollback");
  }

  private static void checkOrdinaryEndSourceBinding(Run run, boolean sourceAbsent)
      throws Exception {
    pause(run, PhotoMove.Boundary.REMAPPED);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    var targetPhoto = fixtureMediaPhoto(run, target);
    var original = run.originalPhoto;
    var exact = readBinding(run, original);
    require(
        exact != null
            && exact.archiveKey().equals(before.identity().archiveKey())
            && exact.tagSource().equals(before.identity().tagSource()),
        "The actual source keeps its recorded logical identity up to End");
    var earlierVersion =
        new PhotoRepository.Photo(
            original.uri,
            original.name,
            original.folder,
            original.size,
            original.modified - 1,
            original.taken,
            original.added,
            0);
    PhotoIdentityIndex.save(run.journal.getWritableDatabase(), earlierVersion, exact, null);
    if (sourceAbsent) run.f.removeOwned(run.f.row(run.original));
    try (PhotoMove mover = run.mover(ignored -> {})) {
      mover.abandon();
    }
    var actual = readBinding(run, original);
    require(
        run.journal.batch() == null
            && run.historyUri().equals(target.toString())
            && run.sourceExists() != sourceAbsent
            && before.identity().equals(readBinding(run, targetPhoto))
            && exact.equals(readBinding(run, earlierVersion))
            && actual != null
            && exact.equals(actual) == sourceAbsent
            && Arrays.equals(run.bytes, run.f.read(target)),
        "Keep the verified target identity and detach only the exact current source row when that source still exists");
    if (!sourceAbsent) {
      require(
          !exact.archiveKey().equals(actual.archiveKey())
              && !exact.tagSource().equals(actual.tagSource())
              && Arrays.equals(run.bytes, run.f.read(run.original)),
          "Only the intact duplicate changed identity, not its bytes");
    }
  }

  private static void checkUnreadableSourceRow(Run run) throws Exception {
    pause(run, PhotoMove.Boundary.BEFORE_SOURCE_DELETE);
    var before = run.journal.next();
    require(
        before.pendingCompletion() != null && run.sourceExists(),
        "The real source still exists with a durable completion witness");
    run.incompleteUri = run.original;
    run.unreadableFirst = true;
    try (PhotoMove resumed = run.mover(ignored -> {})) {
      var failure = expectRefused(() -> resumed.run(() -> false, ignored -> {}));
      require(
          PhotoMoveState.FailureReason.SOURCE_IDENTITY.code().equals(failure.reason),
          "A cursor reporting one row but unable to deliver it must not prove absence");
    }
    require(
        before.equals(run.journal.next())
            && run.journal.batch().done() == 0
            && run.journal.completed(run.legacy.getId()) == null
            && run.historyUri().equals(before.target())
            && run.selectedContent().uri().equals(before.target())
            && Arrays.equals(run.bytes, run.f.read(run.original))
            && Arrays.equals(run.bytes, run.f.read(Uri.parse(before.target()))),
        "Incomplete cursor navigation preserves the source, target, refs and pending completion");
  }

  private static void checkTargetFolderDrift(Run run) throws Exception {
    pause(run, PhotoMove.Boundary.BEFORE_HISTORY_VERIFY);
    var before = run.journal.next();
    Uri target = Uri.parse(before.target());
    String unexpectedFolder = run.f.path + "Drift/";
    require(
        before.stage() == PhotoMoveState.UPDATING_HISTORY
            && before.targetPin().binding() == null
            && !run.f.row(target).pending()
            && run.f.path.equals(path(run.f.resolver, target)),
        "Use the published paired target before either history write");
    ContentValues folder = new ContentValues();
    folder.put(RELATIVE_PATH, unexpectedFolder);
    require(
        run.f.resolver.update(target, folder, null, null) == 1,
        "Move the isolated target to a new on-device folder");
    try {
      require(
          unexpectedFolder.equals(path(run.f.resolver, target)),
          "Observe the actual changed folder through MediaStore");
      try (PhotoMove mover = run.mover(ignored -> {})) {
        var failure = expectRefused(() -> mover.run(() -> false, ignored -> {}));
        require(
            PhotoMoveState.FailureReason.TARGET_PIN.code().equals(failure.reason),
            "The published folder guard refuses the changed target");
      }
      require(
          before.equals(run.journal.next())
              && run.historyUri().equals(run.alias.toString())
              && run.selectedContent().uri().equals(run.alias.toString())
              && run.history.moveEvidence().contains(run.unrelatedLegacy)
              && Arrays.equals(run.bytes, run.f.read(run.original))
              && Arrays.equals(run.bytes, run.f.read(target)),
          "Changed real target folder leaves both histories and both copies unchanged");
    } finally {
      folder.put(RELATIVE_PATH, run.f.path);
      require(
          run.f.resolver.update(target, folder, null, null) == 1,
          "Return only the fixture target to its cleanup folder");
    }
  }

  private static void checkTargetPinDrift(Run run) throws Exception {
    pause(run, PhotoMove.Boundary.ATTACHED);
    var attached = run.journal.next();
    Uri target = Uri.parse(attached.target());
    require(
        attached.stage() == PhotoMoveState.COPYING
            && attached.targetPin().generationAdded() != null
            && run.f.row(target).pending(),
        "Use the still-pending target pinned at allocation");
    byte[] sentinel = jpeg(0xff0d9d91);
    run.f.write(target, sentinel);
    var db = run.journal.getWritableDatabase();
    try (Cursor row =
        db.rawQuery(
            "SELECT target_pin FROM items WHERE source=?", new String[] {attached.source()})) {
      require(row.moveToFirst() && row.getCount() == 1, "Read the exact paired item's pin");
      JSONObject wrongBirth =
          new JSONObject(row.getString(0))
              .put("added", Math.addExact(attached.targetPin().generationAdded(), 1));
      db.execSQL(
          "UPDATE items SET target_pin=? WHERE source=?",
          new Object[] {wrongBirth.toString(), attached.source()});
    }
    var before = run.journal.next();
    try (PhotoMove mover = run.mover(ignored -> {})) {
      var failure = expectRefused(() -> mover.run(() -> false, ignored -> {}));
      require(
          PhotoMoveState.FailureReason.TARGET_PIN.code().equals(failure.reason),
          "The allocation guard refuses the changed birth pin");
    }
    require(
        before.equals(run.journal.next())
            && run.historyUri().equals(run.alias.toString())
            && run.selectedContent().uri().equals(run.alias.toString())
            && run.history.moveEvidence().contains(run.unrelatedLegacy)
            && Arrays.equals(run.bytes, run.f.read(run.original))
            && Arrays.equals(sentinel, run.f.read(target))
            && run.f.row(target).pending(),
        "A changed allocation pin leaves the unverified sentinel, original and both histories intact");
  }

  private static void checkChangedCompletedProof(Run run) throws Exception {
    try (PhotoMove mover = run.mover(ignored -> {})) {
      mover.begin(run.checkedPlan(mover, run.f.secondary));
      require(
          mover.run(() -> false, ignored -> {}).done() == 1,
          "Create a paired proof before reversing");
    }
    Uri moved = requireCompleted(run);
    checkInventoryAfterCompletedChange(run, moved);
    require(
        PhotoStorage.select(run.f.isolatedContext(), PRIMARY), "Choose the reverse destination");
    try (PhotoMove reverse = run.mover(ignored -> {})) {
      reverse.begin(run.checkedPlan(reverse, PRIMARY));
      var before = run.journal.next();
      var db = run.journal.getWritableDatabase();
      try (Cursor row =
          db.rawQuery(
              "SELECT payload FROM completed_legacy_moves WHERE history_id=?",
              new String[] {Long.toString(run.legacy.getId())})) {
        require(row.moveToFirst(), "Read the selected fixture's completed witness");
        String altered =
            new JSONObject(row.getString(0))
                .put("epoch", "fixture-different-completed-epoch")
                .toString();
        db.execSQL(
            "UPDATE completed_legacy_moves SET payload=? WHERE history_id=?",
            new Object[] {altered, run.legacy.getId()});
      }
      expectRefused(() -> reverse.run(() -> false, ignored -> {}));
      require(
          before.equals(run.journal.next())
              && run.f.rows(PRIMARY).isEmpty()
              && Arrays.equals(run.bytes, run.f.read(moved))
              && run.historyUri().equals(moved.toString())
              && run.selectedContent().uri().equals(moved.toString()),
          "A changed prior completed witness cannot start a reverse move or move either history");
    }
  }

  private static void checkInventoryAfterCompletedChange(Run run, Uri moved) throws Exception {
    SQLiteDatabase db = run.ledger.getWritableDatabase();
    String[] args = {run.contents.captureGroup(), SOURCE_SHA};
    db.execSQL(
        "UPDATE contents SET capture_group='fixture-changed' WHERE source_sha=?",
        new Object[] {SOURCE_SHA});
    try (PhotoMove mover = run.mover(ignored -> {})) {
      var inventory = mover.inventory(run.f.secondary);
      require(inventory.photos().size() == 1, "A changed proof still shows its physical reference");
      var photo = inventory.photos().get(0);
      String summary = PhotoStorageInventoryActivity.summary(inventory);
      require(
          moved.equals(photo.uri())
              && !photo.historyMatches()
              && photo.reasons().contains(PhotoStorageInventory.Reason.HISTORICAL_PROOF_CHANGED)
              && summary.startsWith("履歴と一致した写真 0枚")
              && summary.contains("履歴との照合待ち 1枚")
              && mover.plan(PRIMARY).items().isEmpty(),
          "A genuine completed proof change is counted as unresolved and bars reverse move");
    } finally {
      db.execSQL("UPDATE contents SET capture_group=? WHERE source_sha=?", args);
    }
  }

  private interface Operation {
    void run() throws Exception;
  }

  private static PhotoMove.Failure expectRefused(Operation work) throws Exception {
    try {
      work.run();
      throw new CheckFailure("Expected the operation to refuse changed evidence");
    } catch (PhotoMove.Failure expected) {
      return expected;
    }
  }

  private static Uri insert(
      ContentResolver resolver,
      String volume,
      String folder,
      String name,
      byte[] bytes,
      List<Uri> created)
      throws IOException {
    var values = new ContentValues();
    values.put(DISPLAY_NAME, name);
    values.put(RELATIVE_PATH, folder);
    values.put(MIME_TYPE, "image/jpeg");
    values.put(IS_PENDING, 1);
    Uri uri = resolver.insert(MediaStore.Images.Media.getContentUri(volume), values);
    require(uri != null, "The provider returns the exact inserted fixture");
    created.add(uri);
    try (var out = resolver.openOutputStream(uri)) {
      if (out == null) throw new IOException("Cannot write the synthetic image");
      out.write(bytes);
    }
    return uri;
  }

  private static String scanLegacy(
      Context context, File directory, String lower, byte[] bytes, List<Uri> created)
      throws Exception {
    File file = new File(directory, lower + "scanner.JPG");
    try {
      Files.createDirectories(file.toPath().getParent());
      Files.write(file.toPath(), bytes);
    } catch (IOException | SecurityException unavailable) {
      return "cannot_create";
    }
    try {
      var completed = new CountDownLatch(1);
      var result = new AtomicReference<Uri>();
      MediaScannerConnection.scanFile(
          context,
          new String[] {file.getPath()},
          new String[] {"image/jpeg"},
          (ignored, uri) -> {
            result.set(uri);
            completed.countDown();
          });
      if (!completed.await(8, TimeUnit.SECONDS) || result.get() == null) return "not_indexed";
      Uri indexed = result.get();
      created.add(indexed);
      return classify(path(context.getContentResolver(), indexed), lower, "P" + lower.substring(1));
    } finally {
      Files.deleteIfExists(file.toPath());
    }
  }

  private static void publish(ContentResolver resolver, Uri uri) {
    var values = new ContentValues();
    values.put(IS_PENDING, 0);
    require(resolver.update(uri, values, null, null) == 1, "Publish the exact synthetic row");
  }

  private static String path(ContentResolver resolver, Uri uri) {
    Bundle args = new Bundle();
    args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
    try (Cursor row = resolver.query(uri, new String[] {RELATIVE_PATH}, args, null)) {
      require(
          row != null && row.getCount() == 1 && row.moveToFirst(), "Read the exact synthetic row");
      return row.getString(0);
    }
  }

  private static String classify(String actual, String lower, String canonical) {
    if (lower.equals(actual)) return "lower";
    if (canonical.equals(actual)) return "canonical";
    return "other";
  }
}
