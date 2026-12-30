package jp.nano.rawgallery;

import static jp.nano.rawgallery.SdImportLatencyChecks.begin;
import static jp.nano.rawgallery.SdImportLatencyChecks.call;
import static jp.nano.rawgallery.SdImportLatencyChecks.fixtureArchive;
import static jp.nano.rawgallery.SdImportLatencyChecks.require;
import static jp.nano.rawgallery.SdImportLatencyChecks.retained;
import static jp.nano.rawgallery.SdImportLatencyChecks.showFolder;

import android.app.Instrumentation;
import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.database.sqlite.SQLiteException;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import jp.nano.rawgallery.camera.CameraImportLedger;
import org.json.JSONArray;
import org.json.JSONObject;

/** Retained catalog evidence checked at the observed boundaries and after ZIP export. */
final class SdCatalogLatencyChecks {
  private static final String PRIVATE = "private-catalog://fixture/never-export";
  private static final String EPOCH = "catalog-birth-fixture";

  static void run(Instrumentation test, MainActivity activity, Context logging, String secondary)
      throws Exception {
    unchangedIndex(activity, logging, secondary);
    realIndexAndMain(test, activity, logging, secondary);
    coverageAndProof(logging, secondary);
    interleavedBuildsAndConsent(logging, secondary);
    boundsAndArchive(logging, secondary);
  }

  private static void unchangedIndex(Context app, Context logging, String secondary)
      throws Exception {
    // Keep the no-change control independent of the live provider and archive databases.
    try (var fixture = new PhotoStorageChecks.Fixture(app, secondary);
        var ledger = fixture.ledger()) {
      var provider = new EmptyCatalogProvider();
      var info = new ProviderInfo();
      info.authority = MediaStore.AUTHORITY;
      provider.attachInfo(app, info);
      var resolver = ContentResolver.wrap(provider);
      Context context =
          new ContextWrapper(fixture.isolatedContext()) {
            @Override
            public Context getApplicationContext() {
              return this;
            }

            @Override
            public ContentResolver getContentResolver() {
              return resolver;
            }
          };
      var attempt = begin();
      try (var index = new GalleryIndex(context);
          var archive = new ArchiveStore(context)) {
        require(
            GalleryIndex.rebuild(context, true, () -> false, ledger, () -> {}),
            "isolated empty catalog did not commit");
        var first = builds(logging).getJSONObject(0);
        String committed = indexSignature(index);
        int rows = index.load(null, "すべて").photos.size();
        android.util.Log.i(
            "LoupeSdLatencyFixture",
            "catalog_fixture scans="
                + provider.scans
                + " generation_reads="
                + provider.generationReads
                + " media_signature_unavailable="
                + committed.contains(":unavailable:move-v1:")
                + " outcome="
                + first.getString("outcome")
                + " committed_rows="
                + first.getInt("commit_count")
                + " sqlite_rows="
                + rows);
        require(
            provider.scans == 1
                && first.getString("outcome").equals("PUBLISHED")
                && first.getLong("commit_ns") > 0
                && first.getInt("commit_count") == 0
                && rows == 0,
            "isolated index did not publish the empty provider scan");
        require(
            !GalleryIndex.rebuild(context, false, () -> false, ledger, () -> {}),
            "stable index signature did not skip the scan");
        var unchanged = builds(logging).getJSONObject(1);
        require(
            provider.scans == 1
                && committed.equals(indexSignature(index))
                && unchanged.getString("outcome").equals("UNCHANGED")
                && unchanged.getLong("scan_start_ns") == 0
                && unchanged.getLong("commit_ns") == 0
                && unchanged.getLong("finish_ns") > 0,
            "no-change path scanned the provider or altered the SQLite index");
        // The wrapped resolver cannot acquire a MediaStore provider client on all Android builds.
        // Change the isolated archive revision through a pending receipt with no visible photo.
        long priorRevision = archive.indexRevision();
        archive.put(new JSONObject().put("key", "catalog-fixture-pending"), "pending");
        require(
            archive.indexRevision() > priorRevision, "isolated archive revision did not change");
        require(
            GalleryIndex.rebuild(context, false, () -> false, ledger, () -> {}),
            "archive revision change did not invalidate the no-change path");
        var changed = builds(logging);
        require(
            provider.scans == 2
                && !committed.equals(indexSignature(index))
                && changed.length() == 3
                && changed.getJSONObject(2).getString("outcome").equals("PUBLISHED")
                && changed.getJSONObject(2).getInt("commit_count") == 0,
            "new signature did not scan and commit a new SQLite state");
      } finally {
        PhotoContentIndex.drain();
      }
      SdImportLatency.end(attempt, SdImportLatency.End.COMPLETE, 0);
    }
  }

  private static String indexSignature(GalleryIndex index) {
    try (var row =
        index.getReadableDatabase().rawQuery("SELECT signature FROM state WHERE id=1", null)) {
      require(row.moveToFirst(), "the isolated SQLite state was never published");
      return row.getString(0);
    }
  }

  private static final class EmptyCatalogProvider extends ContentProvider {
    int scans, generationReads;

    @Override
    public boolean onCreate() {
      return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
      Bundle result = new Bundle();
      switch (method) {
        case "get_version" -> result.putString(Intent.EXTRA_TEXT, "catalog-fixture");
        case "get_generation" -> {
          generationReads++;
          result.putLong(Intent.EXTRA_INDEX, 1);
        }
        default -> throw new AssertionError("unexpected MediaStore method " + method);
      }
      return result;
    }

    @Override
    public Cursor query(Uri uri, String[] columns, String selection, String[] args, String order) {
      String volume = MediaStore.getVolumeName(uri);
      require(
          !MediaStore.VOLUME_EXTERNAL.equals(volume)
              && MediaStore.Files.getContentUri(volume).equals(uri),
          "empty catalog enumerates concrete MediaStore volumes");
      if (MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(volume)) scans++;
      return new MatrixCursor(columns);
    }

    @Override
    public String getType(Uri uri) {
      throw new AssertionError("unexpected type lookup on the empty provider");
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
      throw new AssertionError("unexpected insert on the empty provider");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
      throw new AssertionError("unexpected update on the empty provider");
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
      throw new AssertionError("unexpected delete on the empty provider");
    }
  }

  private static void realIndexAndMain(
      Instrumentation test, MainActivity activity, Context logging, String secondary)
      throws Exception {
    byte[] jpg = PhotoStorageChecks.jpeg(0xff4874b1);
    try (var mixed = new PhotoStorageChecks.Fixture(activity, secondary);
        var other = new PhotoStorageChecks.Fixture(activity, secondary);
        var ledger = mixed.ledger();
        var index = new GalleryIndex(activity)) {
      mixed.insert(PhotoStorage.PRIMARY, "CATALOG-PRIMARY.JPG", jpg);
      mixed.insert(secondary, "CATALOG-OTHER-VOLUME.JPG", jpg);
      other.insert(secondary, "CATALOG-TARGET-FREE.JPG", jpg);
      var attempt = begin();
      SdImportLatency.expectedDestination(attempt, "primary");
      require(
          GalleryIndex.rebuild(activity, true, () -> false, ledger, () -> {}),
          "fixture catalog did not commit");
      var published = builds(logging).getJSONObject(0);
      int indexed = index.load(null, "すべて").photos.size();
      require(
          published.getString("outcome").equals("PUBLISHED")
              && indexed >= 3
              && published.getInt("scan_count") >= indexed
              && published.getInt("commit_count") == indexed
              && published.getLong("start_ns") <= published.getLong("scan_start_ns")
              && published.getLong("scan_start_ns") <= published.getLong("scan_end_ns")
              && published.getLong("scan_end_ns") <= published.getLong("commit_ns")
              && published.getLong("commit_ns") <= published.getLong("finish_ns"),
          "committed milestone disagreed with the on-disk snapshot");

      var db = index.getWritableDatabase();
      db.execSQL(
          "CREATE TRIGGER catalog_fixture_rollback BEFORE INSERT ON photos "
              + "BEGIN SELECT RAISE(ABORT, 'fixture rollback'); END");
      boolean failed = false;
      try {
        GalleryIndex.rebuild(activity, true, () -> false, ledger, () -> {});
      } catch (SQLiteException expected) {
        failed =
            expected.getMessage() != null && expected.getMessage().contains("fixture rollback");
      } finally {
        db.execSQL("DROP TRIGGER catalog_fixture_rollback");
      }
      var rolledBack = builds(logging).getJSONObject(1);
      require(
          failed
              && rolledBack.getString("outcome").equals("UNPUBLISHED")
              && rolledBack.getLong("scan_end_ns") > 0
              && rolledBack.getLong("commit_ns") == 0
              && rolledBack.getLong("finish_ns") > 0
              && index.load(mixed.path, "すべて").photos.size() == 2,
          "rolled-back publication replaced the cache or claimed a commit");

      SdImportLatency.end(attempt, SdImportLatency.End.COMPLETE, 0);
      long terminal = report(logging).getLong("end_ns");
      JSONObject mixedApply = applyMain(test, activity, logging, mixed.path, "すべて");
      checkScope(mixedApply, 2, "COMPLETE", 1, 0);
      require(mixedApply.getLong("applied_ns") > terminal, "post-terminal cached apply was lost");
      checkScope(applyMain(test, activity, logging, other.path, "すべて"), 1, "COMPLETE", 0, 0);
      JSONObject empty = applyMain(test, activity, logging, mixed.path, "No such fixture camera");
      checkScope(empty, 0, "COMPLETE", 0, 0);
      require(empty.getBoolean("camera_filtered"), "empty camera filter was not reported");
      require(builds(logging).length() == 2, "cached Main applications falsely started a rebuild");
      int beforeDiscard = applies(logging).length();
      TagDetailChecks.ui(
          test,
          () -> {
            call(activity, "loadIndexedPhotos", new Class<?>[0]);
            call(activity, "gallery", new Class<?>[0]);
            RankingResultChecks.set(activity, "filter", "すべて");
          });
      GalleryScreenChecks.settle(test, activity);
      require(
          applies(logging).length() == beforeDiscard,
          "discarded Main load claimed an actual apply");
    }
  }

  private static JSONObject applyMain(
      Instrumentation test, MainActivity activity, Context logging, String folder, String camera)
      throws Exception {
    showFolder(test, activity, folder);
    int before = applies(logging).length();
    TagDetailChecks.ui(
        test,
        () -> {
          RankingResultChecks.set(activity, "filter", camera);
          call(activity, "loadIndexedPhotos", new Class<?>[0]);
        });
    GalleryScreenChecks.settle(test, activity);
    JSONArray applied = applies(logging);
    var actual = (List<?>) RankingResultChecks.get(activity, "photos");
    require(applied.length() == before + 1, "guarded Main list applied without one catalog row");
    JSONObject row = applied.getJSONObject(before);
    require(
        row.getInt("rows") == actual.size()
            && row.getBoolean("album_filtered")
            && row.getBoolean("match_coverage")
            && row.getInt("exact_intake") == 0
            && row.getInt("exact_destination") == 0
            && row.getInt("weak_unmatched") == 0
            && row.getLong("read_ns") <= row.getLong("applied_ns"),
        "retained cached Main list disagreed with actual applied scope");
    return row;
  }

  private static void coverageAndProof(Context logging, String secondary) throws Exception {
    var attempt = begin();
    Uri canonical = item(PhotoStorage.PRIMARY, 901000);
    var exact = photo(canonical, canonical, 1);
    var reused = photo(canonical, canonical, 2);
    var opaque = photo(Uri.parse(PRIVATE), null, 0);
    var unproved = photo(document("primary"), canonical, 1);
    bind(attempt, canonical, null, null, 1);

    var early = SdImportLatency.indexObservations();
    early.read(exact);
    SdImportLatency.expectedDestination(attempt, "external_primary");
    early.applied(1, false, false);
    checkScope(applies(logging).getJSONObject(0), 1, "UNKNOWN", 0, 0);

    // Keep the early valid photo from masking an erroneous apply due only to a weak sighting.
    attempt = begin();
    SdImportLatency.expectedDestination(attempt, "external_primary");
    bind(attempt, canonical, null, null, 1);
    observe(List.of(reused, opaque)).applied(2, false, false);
    JSONObject wrongBirth = applies(logging).getJSONObject(0);
    checkScope(wrongBirth, 2, "PARTIAL", 1, 1);
    require(wrongBirth.getInt("weak_unmatched") == 1, "reused MediaStore locator was not weak");
    observe(List.of(unproved)).applied(1, false, false);
    JSONObject noProof = applies(logging).getJSONObject(1);
    checkScope(noProof, 1, "COMPLETE", 1, 0);
    require(
        noProof.getInt("weak_unmatched") == 1
            && noProof.getInt("exact_intake") == 0
            && wrongBirth.getInt("exact_intake") == 0
            && publication(report(logging), 0, "intake").getLong("applied_ns") == 0
            && SdImportLatency.match(reused) == null
            && SdImportLatency.match(unproved) == null,
        "wrong birth or unproved SAF locator credited a positive match");

    var identity = new PhotoIdentity("fixture-archive", "fixture-tag");
    var proved =
        new PhotoRepository.Photo(
            unproved.uri,
            unproved.name,
            unproved.folder,
            unproved.size,
            0,
            0,
            0,
            0,
            identity,
            unproved.mediaRevision);
    SdImportLatency.documentVerified(proved, proved.mediaRevision, identity);
    var capturedImage = SdImportLatency.observe(proved);
    require(capturedImage != null, "SAF proof was never recognized");
    var proofWithdrawn = observe(List.of(proved));
    SdImportLatency.documentUnproved(proved, proved.mediaRevision);
    proofWithdrawn.applied(1, false, false);
    long frame = SystemClock.elapsedRealtimeNanos();
    SdImportLatency.frameObserved(capturedImage, frame, frame);
    var revoked = applies(logging).getJSONObject(2);
    var untouched = publication(report(logging), 0, "intake");
    require(
        revoked.getInt("exact_intake") == 0
            && revoked.getInt("weak_unmatched") == 1
            && untouched.getLong("applied_ns") == 0
            && untouched.getLong("frame_ns") == 0,
        "withdrawn SAF proof lost the current locator or credited a positive observation");

    observe(List.of(reused, exact)).applied(2, false, false);
    var both = applies(logging).getJSONObject(3);
    require(
        both.getInt("exact_intake") == 1 && both.getInt("weak_unmatched") == 0,
        "a current exact match did not supersede a weak sighting for the same slot");
    var changed = observe(List.of(exact));
    SdImportLatency.expectedDestination(attempt, secondary);
    changed.applied(1, false, false);
    checkScope(applies(logging).getJSONObject(4), 1, "UNKNOWN", 0, 0);

    // A weak reference to a provisional target cannot be inherited by its replacement.
    attempt = begin();
    SdImportLatency.expectedDestination(attempt, secondary);
    var staged = staging(attempt, canonical, secondary, 1);
    Uri target = item(secondary, 901001);
    var provisional = SdImportLatency.destination(staged, target, secondary, true, EPOCH, 2);
    require(provisional != null, "provisional destination");
    SdImportLatency.published(provisional);
    observe(List.of(photo(target, target, 2))).applied(1, false, false);
    var weak = observe(List.of(photo(target, target, 3)));
    var replacement = SdImportLatency.destination(staged, target, secondary, true, EPOCH, 3);
    require(replacement != null, "replace provisional slot");
    SdImportLatency.published(replacement);
    SdImportLatency.verified(replacement);
    weak.applied(1, false, false);
    var afterReplacement = report(logging);
    var applied = afterReplacement.getJSONObject("catalog").getJSONArray("applies");
    var earlier = applied.getJSONObject(0);
    var currentDestination = publication(afterReplacement, 0, "destination");
    long priorApply = earlier.getLong("applied_ns");
    require(
        earlier.getInt("exact_destination") == 1
            && publication(afterReplacement, 0, "intake").getLong("verified_ns") <= priorApply
            && priorApply < currentDestination.getLong("begin_ns")
            && applied.getJSONObject(1).getInt("weak_unmatched") == 0
            && currentDestination.getLong("applied_ns") == 0,
        "destination replacement erased historical scope or inherited the old observation");
  }

  private static void interleavedBuildsAndConsent(Context logging, String secondary)
      throws Exception {
    var carry = SdImportLatency.rebuildStarted();
    carry.scanStarted();
    var alreadyScanned = SdImportLatency.rebuildStarted();
    alreadyScanned.scanStarted();
    alreadyScanned.scanReturned(4);
    alreadyScanned.metadataStarted();
    var first = begin();
    SdImportLatency.expectedDestination(first, secondary);
    var active = SdImportLatency.rebuildStarted();
    active.scanStarted();
    Uri row = item(secondary, 901100);
    bind(first, row, null, null, 1);
    var old = observe(List.of(photo(row, row, 1)));
    active.scanReturned(6);
    active.committed(6);
    active.finished();
    carry.scanReturned(5);
    carry.committed(5);
    carry.finished();

    var firstRows = builds(logging);
    var priorScan = firstRows.getJSONObject(0);
    var returnedBefore = firstRows.getJSONObject(1);
    var lastStart = firstRows.getJSONObject(2);
    require(
        firstRows.length() == 3
            && priorScan.getBoolean("carry_in")
            && priorScan.getBoolean("scan_started_before_input")
            && !priorScan.getBoolean("scan_ended_before_input")
            && priorScan.getLong("start_ns") == 0
            && priorScan.getLong("scan_start_ns") == 0
            && priorScan.getLong("scan_end_ns") > 0
            && priorScan.getInt("scan_count") == 5
            && returnedBefore.getBoolean("scan_ended_before_input")
            && returnedBefore.getLong("scan_end_ns") == 0
            && returnedBefore.getInt("scan_count") == 4
            && returnedBefore.getBoolean("metadata_started_before_input")
            && returnedBefore.getLong("metadata_start_ns") == 0
            && returnedBefore.getLong("metadata_end_ns") == 0
            && !returnedBefore.has("inspect_metadata")
            && !lastStart.getBoolean("carry_in")
            && lastStart.getInt("commit_count") == 6
            && lastStart.getLong("finish_ns") < priorScan.getLong("finish_ns"),
        "interleaved builds lost their own stages or fabricated a carry-in time");

    var second = begin();
    SdImportLatency.expectedDestination(second, secondary);
    bind(second, row, null, null, 1);
    old.applied(1, true, false);
    var across = applies(logging).getJSONObject(0);
    checkScope(across, 1, "UNKNOWN", 0, 0);
    require(
        !across.getBoolean("match_coverage")
            && across.getInt("exact_intake") == 0
            && publication(report(logging), 0, "intake").getLong("applied_ns") == 0,
        "same-recorder apply reused the retired attempt's proof");
    require(
        builds(logging).length() == 1
            && builds(logging).getJSONObject(0).getBoolean("scan_ended_before_input"),
        "only the still-live build should be re-enrolled");
    SdImportLatency.end(second, SdImportLatency.End.COMPLETE, 1);
    alreadyScanned.metadataFinished(0, 1, 0, 1, 0, 1);
    alreadyScanned.committed(4);
    alreadyScanned.finished();
    JSONObject reEnrolled = builds(logging).getJSONObject(0);
    require(
        reEnrolled.getInt("commit_count") == 4
            && reEnrolled.getLong("metadata_end_ns") > report(logging).getLong("end_ns")
            && reEnrolled.getJSONArray("inspect_metadata").getInt(1) == 1
            && reEnrolled.getLong("commit_ns") > report(logging).getLong("end_ns"),
        "explicit carry-in lost a legitimate post-terminal commit");
    carry.finished();
    require(builds(logging).length() == 1, "retired finished build created a new row");

    var previousRecorder = DiagnosticLog.currentRecorder();
    var staleBuild = SdImportLatency.rebuildStarted();
    staleBuild.scanStarted();
    var staleLoad = observe(List.of(photo(row, row, 1)));
    require(
        DiagnosticLog.stopRecording(logging, previousRecorder), "stop catalog fixture recorder");
    require(DiagnosticLog.startRecording(logging), "restart catalog fixture recorder");
    var fresh = begin();
    SdImportLatency.expectedDestination(fresh, secondary);
    bind(fresh, row, null, null, 1);
    long before = DiagnosticLog.currentRecorder().sdImportVersion;
    staleBuild.scanReturned(7);
    staleBuild.committed(7);
    staleBuild.finished();
    staleLoad.applied(1, false, false);
    require(
        builds(logging).length() == 0
            && applies(logging).length() == 0
            && DiagnosticLog.currentRecorder().sdImportVersion == before
            && publication(report(logging), 0, "intake").getLong("applied_ns") == 0,
        "old consent callback enrolled in the new recorder");

    List<SdImportLatency.RebuildObservation> running = new ArrayList<>();
    for (int i = 0; i < 9; i++) running.add(SdImportLatency.rebuildStarted());
    begin();
    var capacity = report(logging).getJSONObject("catalog");
    require(
        capacity.getBoolean("carry_in_overflow") && capacity.getJSONArray("rebuilds").length() == 8,
        "overlapping carry-in beyond registry capacity was not disclosed");
    for (var build : running) build.finished();
    begin();
    require(
        !report(logging).getJSONObject("catalog").getBoolean("carry_in_overflow")
            && builds(logging).length() == 0,
        "completed operations remained enrolled in the active registry");
  }

  private static void boundsAndArchive(Context logging, String secondary) throws Exception {
    var attempt = begin();
    SdImportLatency.expectedDestination(attempt, secondary);
    SdImportLatency.listing(attempt, 32, 1);
    SdImportLatency.classified(attempt, 32, 0, 32, 1);
    List<PhotoRepository.Photo> locations = new ArrayList<>();
    for (int i = 0; i < 32; i++) {
      Uri intake = item(PhotoStorage.PRIMARY, 902000 + i);
      Uri target = item(secondary, 902100 + i);
      var staged = staging(attempt, intake, secondary, i);
      var destination = SdImportLatency.destination(staged, target, secondary, true, EPOCH, i);
      require(destination != null, "create staged destination at catalog size limit");
      SdImportLatency.published(destination);
      SdImportLatency.verified(destination);
      locations.add(photo(intake, intake, i));
      locations.add(photo(target, target, i));
    }
    SdImportLatency.end(attempt, SdImportLatency.End.COMPLETE, 32);

    var firstBuild = SdImportLatency.rebuildStarted();
    firstBuild.scanStarted();
    for (int i = 1; i < 8; i++) completeBuild(i);
    for (int i = 0; i < 8; i++) observe(locations.subList(0, i)).applied(i, i > 0, false);

    var recorder = DiagnosticLog.currentRecorder();
    completeBuild(8);
    observe(List.of()).applied(0, false, false);
    long overflowVersion;
    synchronized (DiagnosticLog.class) {
      overflowVersion = recorder.sdImportVersion;
    }
    for (int i = 0; i < 3; i++) {
      completeBuild(9);
      observe(List.of()).applied(0, false, false);
    }
    synchronized (DiagnosticLog.class) {
      require(
          overflowVersion == recorder.sdImportVersion,
          "saturated catalog generated further retained writes");
    }
    firstBuild.scanReturned(12);
    finishMetadata(firstBuild);
    firstBuild.committed(12);
    firstBuild.finished();
    observe(locations).applied(locations.size(), false, false);
    for (var location : locations) {
      var image = SdImportLatency.observe(location);
      var cover = SdImportLatency.observeCover(location);
      require(image != null, "full fixture location has no current proof");
      require(cover != null, "full fixture cover has no current proof");
      SdImportLatency.frameUnavailable(image);
      SdImportLatency.notVisible(image);
      long frame = SystemClock.elapsedRealtimeNanos();
      SdImportLatency.frameObserved(cover, frame, frame);
      SdImportLatency.frameObserved(image, frame, frame);
    }
    JSONObject current = report(logging);
    var catalog = current.getJSONObject("catalog");
    var rebuilds = catalog.getJSONArray("rebuilds");
    var applied = catalog.getJSONArray("applies");
    require(
        rebuilds.length() == 8
            && applied.length() == 8
            && catalog.getBoolean("rebuild_overflow")
            && catalog.getBoolean("apply_overflow")
            && rebuilds.getJSONObject(0).getInt("commit_count") == 12
            && rebuilds.getJSONObject(0).getJSONArray("inspect_metadata").getInt(1) == 1
            && rebuilds.getJSONObject(0).getJSONArray("burst_probe").getInt(1) == 1
            && rebuilds.getJSONObject(0).getJSONArray("batch_write").getInt(1) == 1
            && rebuilds.getJSONObject(0).getLong("metadata_start_ns")
                <= rebuilds.getJSONObject(0).getLong("metadata_end_ns")
            && rebuilds.getJSONObject(7).getInt("commit_count") == 7
            && applied.getJSONObject(0).getInt("rows") == 0
            && applied.getJSONObject(7).getInt("rows") == 7,
        "overflow displaced early rows or prevented an assigned rebuild from finishing");
    long terminal = current.getLong("end_ns");
    for (int i = 0; i < 32; i++) {
      for (String branch : List.of("intake", "destination")) {
        var location = publication(current, i, branch);
        require(
            location.getLong("applied_ns") > terminal
                && location.getLong("frame_ns") >= location.getLong("applied_ns")
                && (branch.equals("intake")
                    ? location.getLong("cover_frame_ns") == location.getLong("frame_ns")
                    : !location.has("cover_frame_ns")),
            "catalog overflow lost the exact per-photo apply/frame for " + i + "/" + branch);
      }
    }
    JSONObject persisted = waitForFullWriter(logging, current.getLong("attempt"));
    require(
        persisted
                .getJSONObject("catalog")
                .toString()
                .equals(current.getJSONObject("catalog").toString())
            && !persisted.toString().contains(PRIVATE)
            && !persisted.toString().contains(EPOCH)
            && !persisted.toString().contains(locations.get(63).uri.toString()),
        "actual retention file lost final catalog or retained raw identity");
    assertArchive(persisted);
  }

  private static JSONObject waitForFullWriter(Context logging, long attempt) throws Exception {
    long deadline = SystemClock.uptimeMillis() + 5000;
    do {
      synchronized (DiagnosticLog.FILES) {
        if (Files.isRegularFile(retained(logging))) {
          var disk =
              new JSONObject(
                  new String(Files.readAllBytes(retained(logging)), StandardCharsets.UTF_8));
          if (disk.getLong("attempt") == attempt
              && disk.getJSONArray("photos").length() == 32
              && disk.getJSONArray("photos").getJSONObject(31).has("destination")
              && publication(disk, 31, "destination").getLong("frame_ns") > 0) return disk;
        }
      }
      SystemClock.sleep(20);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("full retained attempt did not reach the writer");
  }

  private static void assertArchive(JSONObject raw) throws Exception {
    // Only absolute times shift. Durations use *_ms or the first element of a metadata pair.
    expandTimes(raw, false);
    byte[] largest = encoded(raw);
    String exported = fixtureArchive(largest).get(SdImportLatency.FILE);
    require(
        largest.length < 32 * 1024
            && exported != null
            && exported.getBytes(StandardCharsets.UTF_8).length < 32 * 1024,
        "maximum populated catalog and both publication locations exceeded retained ZIP bounds");
    var upperBound = copy(raw);
    expandTimes(upperBound, true);
    require(
        encoded(upperBound).length < 32 * 1024,
        "producer shape exceeds a conservative byte bound with 19 digits in every time field");

    var injected = copy(raw);
    injected.getJSONObject("catalog").put("volume", PRIVATE);
    injected
        .getJSONObject("catalog")
        .getJSONArray("rebuilds")
        .getJSONObject(0)
        .put("signature", PRIVATE);
    injected
        .getJSONObject("catalog")
        .getJSONArray("applies")
        .getJSONObject(0)
        .put("selection", PRIVATE)
        .put("row_id", 987123456);
    String safe = fixtureArchive(encoded(injected)).get(SdImportLatency.FILE);
    require(
        exported.equals(safe) && !safe.contains(PRIVATE) && !safe.contains(EPOCH),
        "catalog export retained non-allowlisted input");

    var legacy = copy(raw);
    legacy.remove("catalog");
    String prior = fixtureArchive(encoded(legacy)).get(SdImportLatency.FILE);
    require(
        prior != null && !new JSONObject(prior).has("catalog"),
        "legacy retained record reported observed zero catalog milestones");

    var bad = copy(raw);
    bad.getJSONObject("catalog").put("version", "1");
    rejects(bad, "coerced version");
    bad = copy(raw);
    var rebuilds = bad.getJSONObject("catalog").getJSONArray("rebuilds");
    rebuilds.put(rebuilds.getJSONObject(0));
    rejects(bad, "rebuild row cap");
    bad = copy(raw);
    var applied = bad.getJSONObject("catalog").getJSONArray("applies");
    applied.put(applied.getJSONObject(0));
    rejects(bad, "apply row cap");
    bad = copy(raw);
    bad.getJSONObject("catalog").put("apply_overflow", 1);
    rejects(bad, "coerced overflow flag");
    bad = copy(raw);
    rebuilds = bad.getJSONObject("catalog").getJSONArray("rebuilds");
    rebuilds.getJSONObject(0).put("scan_end_ns", raw.getLong("input_ns"));
    rejects(bad, "scan phase order");
    bad = copy(raw);
    bad.getJSONObject("catalog")
        .getJSONArray("rebuilds")
        .getJSONObject(0)
        .getJSONArray("burst_probe")
        .put(0, Long.MAX_VALUE);
    rejects(bad, "metadata subphase duration");
    bad = copy(raw);
    publication(bad, 0, "intake").put("cover_frame_ns", raw.getLong("input_ns") - 1);
    rejects(bad, "cover before publication");
    bad = copy(raw);
    var destination = publication(bad, 0, "destination");
    destination.put("cover_frame_ns", destination.getLong("frame_ns"));
    rejects(bad, "two first cover frames");
    bad = copy(raw);
    applied = bad.getJSONObject("catalog").getJSONArray("applies");
    applied.getJSONObject(0).put("applied_ns", raw.getLong("observed_ns") + 1);
    rejects(bad, "observation ceiling");
    bad = copy(raw);
    bad.getJSONObject("catalog").getJSONArray("applies").getJSONObject(0).put("rows", 0.25);
    rejects(bad, "fractional count");

    bad = copy(raw);
    bad.put("photos", new JSONArray());
    singleApply(bad, 1).put("exact_intake", 1);
    rejects(bad, "exact intake with no retained photos");

    bad = copy(raw);
    var intakeOnly = bad.getJSONArray("photos").getJSONObject(0);
    intakeOnly.remove("destination");
    bad.put("photos", new JSONArray().put(intakeOnly));
    singleApply(bad, 1).put("exact_destination", 1);
    rejects(bad, "exact destination with no retained destination");

    bad = copy(raw);
    var bothLocations = bad.getJSONArray("photos").getJSONObject(0);
    bad.put("photos", new JSONArray().put(bothLocations));
    singleApply(bad, 3).put("exact_intake", 1).put("exact_destination", 1).put("weak_unmatched", 1);
    rejects(bad, "combined matches exceed the retained publication slots");

    bad = copy(raw);
    retainFirstPhoto(bad);
    long input = bad.getLong("input_ns");
    require(input < publication(bad, 0, "intake").getLong("begin_ns"), "intake chronology control");
    singleApply(bad, 1).put("read_ns", input).put("applied_ns", input).put("exact_intake", 1);
    rejects(bad, "exact intake before the only intake began");

    bad = copy(raw);
    retainFirstPhoto(bad);
    long intakeVerified = publication(bad, 0, "intake").getLong("verified_ns");
    require(input < intakeVerified, "destination chronology control");
    var earlyTarget = singleApply(bad, 1).put("read_ns", input).put("exact_destination", 1);
    earlyTarget.put("applied_ns", intakeVerified - 1);
    rejects(bad, "exact destination before intake verification");
    earlyTarget.put("applied_ns", intakeVerified);
    require(
        fixtureArchive(encoded(bad)).containsKey(SdImportLatency.FILE),
        "destination slot should be available at its parent verification boundary");
  }

  private static void retainFirstPhoto(JSONObject raw) throws Exception {
    raw.put("photos", new JSONArray().put(raw.getJSONArray("photos").getJSONObject(0)));
  }

  private static JSONObject singleApply(JSONObject raw, int rows) throws Exception {
    var catalog = raw.getJSONObject("catalog");
    var first = catalog.getJSONArray("applies").getJSONObject(0).put("rows", rows);
    catalog.put("applies", new JSONArray().put(first)).put("apply_overflow", false);
    return first;
  }

  private static void expandTimes(Object value, boolean sizeBoundOnly) throws Exception {
    if (value instanceof JSONObject object) {
      for (var keys = object.keys(); keys.hasNext(); ) {
        String key = keys.next();
        Object child = object.get(key);
        if (sizeBoundOnly && key.endsWith("_ns") && child instanceof Number)
          object.put(key, Long.MAX_VALUE);
        else if (sizeBoundOnly
            && (key.equals("inspect_metadata")
                || key.equals("burst_probe")
                || key.equals("batch_write"))
            && child instanceof JSONArray measurement)
          measurement.put(0, Long.MAX_VALUE).put(1, Integer.MAX_VALUE);
        else if (key.endsWith("_ns") && child instanceof Number number && number.longValue() > 0)
          object.put(key, 1_000_000_000_000_000_000L + number.longValue());
        else expandTimes(child, sizeBoundOnly);
      }
    } else if (value instanceof JSONArray rows) {
      for (int i = 0; i < rows.length(); i++) expandTimes(rows.get(i), sizeBoundOnly);
    }
  }

  private static void rejects(JSONObject raw, String reason) throws Exception {
    require(
        !fixtureArchive(encoded(raw)).containsKey(SdImportLatency.FILE),
        "invalid catalog export accepted " + reason);
  }

  private static byte[] encoded(JSONObject object) {
    return object.toString().getBytes(StandardCharsets.UTF_8);
  }

  private static JSONObject copy(JSONObject object) throws Exception {
    return new JSONObject(object.toString());
  }

  private static void completeBuild(int count) {
    var build = SdImportLatency.rebuildStarted();
    build.scanStarted();
    build.scanReturned(count);
    finishMetadata(build);
    build.committed(count);
    build.finished();
  }

  private static void finishMetadata(SdImportLatency.RebuildObservation build) {
    build.metadataStarted();
    build.metadataFinished(0, 1, 0, 1, 0, 1);
  }

  private static SdImportLatency.IndexObservations observe(List<PhotoRepository.Photo> photos) {
    var load = SdImportLatency.indexObservations();
    require(load != null, "catalog observer requires fixture recorder");
    for (var photo : photos) load.read(photo);
    return load;
  }

  private static void checkScope(
      JSONObject apply, int rows, String coverage, int target, int unclassified) throws Exception {
    require(
        apply.getInt("rows") == rows
            && apply.getString("destination_coverage").equals(coverage)
            && apply.getInt("destination_rows") == target
            && apply.getInt("unknown_local_rows") == unclassified,
        "wrong retained destination scope for " + coverage + ": " + apply);
  }

  private static PhotoRepository.Photo photo(Uri display, Uri canonical, long added) {
    return new PhotoRepository.Photo(
        display,
        "FIXTURE.JPG",
        "Pictures/CameraSync/catalog/",
        1,
        0,
        0,
        0,
        0,
        null,
        canonical == null ? null : new MediaRevision(canonical, EPOCH, added, 8));
  }

  private static Uri document(String volume) {
    return DocumentsContract.buildDocumentUri(
        "com.android.externalstorage.documents",
        volume + ":Pictures/CameraSync/catalog/FIXTURE.JPG");
  }

  private static Uri item(String volume, long row) {
    return ContentUris.withAppendedId(MediaStore.Files.getContentUri(volume), row);
  }

  private static void bind(
      SdImportLatency.Attempt attempt, Uri uri, String staged, String target, long birth) {
    var binding = SdImportLatency.intake(attempt, uri, staged, target, EPOCH, birth);
    require(binding != null, "create retained publication binding");
    SdImportLatency.published(binding);
    SdImportLatency.verified(binding);
  }

  private static CameraImportLedger.StagedTransfer staging(
      SdImportLatency.Attempt attempt, Uri intake, String destination, int birth) {
    String id = PRIVATE + birth;
    bind(attempt, intake, id, destination, birth);
    return new CameraImportLedger.StagedTransfer(
        id,
        PRIVATE,
        PRIVATE,
        intake.toString(),
        PRIVATE,
        1,
        destination,
        PhotoStorage.PRIMARY,
        EPOCH,
        birth,
        birth);
  }

  private static JSONObject publication(JSONObject doc, int index, String branch) throws Exception {
    return doc.getJSONArray("photos").getJSONObject(index).getJSONObject(branch);
  }

  private static JSONArray builds(Context logging) throws Exception {
    return report(logging).getJSONObject("catalog").getJSONArray("rebuilds");
  }

  private static JSONArray applies(Context logging) throws Exception {
    return report(logging).getJSONObject("catalog").getJSONArray("applies");
  }

  private static JSONObject report(Context logging) {
    byte[] snapshot = DiagnosticLog.activeSdImport(DiagnosticLog.sdImportConsent(logging));
    var report = SdImportLatency.export(snapshot, new HashMap<>());
    require(report != null, "live retained catalog failed export validation");
    return report;
  }
}
