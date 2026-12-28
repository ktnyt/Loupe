package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.ContentUris;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.UserManager;
import android.provider.MediaStore;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import java.io.File;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import jp.nano.rawgallery.camera.CameraImportLedger;
import jp.nano.rawgallery.camera.SdLatencyImportFixture;
import org.json.JSONObject;

/** Platform publication, rendering and retained-ZIP checks with owned synthetic media only. */
final class SdImportLatencyChecks {
  static final String MODE = "sd-import-latency";
  static final String RESTART_SEED_MODE = "sd-import-latency-restart-seed";
  static final String STARTUP_CONTROL = "sd_restart_startup_control";
  private static final String PRIVATE = "fixture-private:content://media/secret/photo.jpg";
  private static final String FILL = "f".repeat(48 * 1024);
  private static final int BATCHES = 11, LINES = 16;
  private static final int COLOR = 0xff4874b1;

  static String run(Instrumentation test) throws Exception {
    Context app = test.getTargetContext();
    require("ranchu".equals(Build.HARDWARE), "dedicated emulator required");
    String secondary = PhotoStorageChecks.secondaryVolume(app);
    Path root = Files.createTempDirectory(app.getCacheDir().toPath(), "sd-latency-check");
    String prefsName = root.getFileName().toString();
    Context logging = scoped(app, root.toFile(), prefsName);
    var fixtureRecorder = new FixtureRecorder();
    MainActivity activity = null;
    try {
      fixtureRecorder.acquire(logging);
      require(optionalReport(logging) == null, "fresh recorder already has a retained attempt");
      var beforeAcceptance = SdImportLatency.indexObservations();
      require(beforeAcceptance != null, "observer missing before first accepted attempt");
      SdLatencyActivityFixture.run(test, app, secondary, () -> optionalReport(logging));
      activity =
          (MainActivity)
              test.startActivitySync(
                  new Intent(app, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      GalleryScreenChecks.finishInitialIndex(test, activity);
      EarlyGalleryChecks.run(test);
      String earlyTiming = EarlyDisplayChecks.run(test, activity, logging, secondary);
      normal(test, activity, logging, secondary);
      rotate(logging);
      publicationOverlap(test, activity, logging, secondary);
      indexInterleave(test, activity, logging, secondary, beforeAcceptance);
      SdCatalogLatencyChecks.run(test, activity, logging, secondary);
      stage(test, activity, logging, secondary, false, false);
      stage(test, activity, logging, secondary, true, false);
      stage(test, activity, logging, secondary, true, true);
      saturate(logging);
      boundsAndOptOut(logging);
      checkWriteRetry(logging);
      checkProofRetirement(logging);
      SdLatencyExportFixture.run(test, app, logging);
      return "PASS SD import latency: MediaStore publish, catalog rebuild and cached apply,"
          + " hardware frame, staged verification, >8 MiB rotation, saturation, bounded"
          + " export and opt-out "
          + earlyTiming;
    } finally {
      MainActivity closing = activity;
      if (closing != null) TagDetailChecks.ui(test, closing::finish);
      var original = fixtureRecorder.original;
      var active = DiagnosticLog.currentRecorder();
      boolean stopped =
          active == null || active == original || DiagnosticLog.stopRecording(logging, active);
      boolean restored =
          original == null
              ? DiagnosticLog.currentRecorder() == null
              : DiagnosticLog.currentRecorder() != null
                  || DiagnosticLog.startRecording(scoped(app, app.getFilesDir(), prefsName));
      app.deleteSharedPreferences(prefsName);
      deleteTree(root);
      require(stopped && restored, "restore recorder state");
    }
  }

  private static final String RESTART = "sd-latency-restart";
  private static final Uri RESTART_ITEM =
      ContentUris.withAppendedId(MediaStore.Files.getContentUri(PhotoStorage.PRIMARY), 970000);

  static String restart(Instrumentation test, boolean seed) throws Exception {
    Context app = test.getTargetContext();
    require("ranchu".equals(Build.HARDWARE), "dedicated emulator required");
    Path root = app.getCacheDir().toPath().resolve(RESTART);
    Context logging = scoped(app, root.toFile(), RESTART);
    Path receipt = root.resolve("fixture.json");
    if (seed) {
      Files.createDirectory(root);
      var fixtureRecorder = new FixtureRecorder();
      fixtureRecorder.acquire(logging);
      long id = checkedRestartPayload(logging, fixtureRecorder.owner);
      Files.write(
          receipt,
          new JSONObject()
              .put("pid", android.os.Process.myPid())
              .put("attempt", id)
              .toString()
              .getBytes(StandardCharsets.UTF_8));
      // Instrumentation ends the process. Opt-out here would intentionally delete the seed.
      return "PASS SD import latency restart seed: retained attempt flushed";
    }
    try {
      JSONObject seedResult =
          new JSONObject(new String(Files.readAllBytes(receipt), StandardCharsets.UTF_8));
      require(
          seedResult.getInt("pid") != android.os.Process.myPid(),
          "restart fixture process was reused");
      JSONObject persisted = report(logging);
      require(
          persisted.getLong("attempt") == seedResult.getLong("attempt")
              && persisted.getJSONArray("photos").length() == 1
              && persisted
                      .getJSONObject("catalog")
                      .getJSONArray("applies")
                      .getJSONObject(0)
                      .getInt("rows")
                  == 0,
          "restart lost persisted photo or empty-list observation");
      var old = new PhotoRepository.Photo(RESTART_ITEM, "fixture.jpg", "", 0, 0, 0);
      require(
          SdImportLatency.match(old) == null, "restart inferred a lost publication association");
      var observer = SdImportLatency.indexObservations();
      if (observer != null) {
        observer.read(old);
        observer.applied();
      }
      var handle = SdImportLatency.observe(old);
      long now = SystemClock.elapsedRealtimeNanos();
      SdImportLatency.frameObserved(handle, now, now);
      var after = report(logging);
      require(
          handle == null
              && after.getLong("attempt") == persisted.getLong("attempt")
              && after
                  .getJSONObject("catalog")
                  .toString()
                  .equals(persisted.getJSONObject("catalog").toString())
              && intake(after).getLong("applied_ns") == 0
              && intake(after).getLong("frame_ns") == 0,
          "restart observer changed saved observation");
      return "PASS SD import latency restart: persisted ZIP report and no live photo association";
    } finally {
      app.deleteSharedPreferences(RESTART);
      deleteTree(root);
    }
  }

  private static final class FixtureRecorder {
    DiagnosticLog.Recorder original;
    DiagnosticLog.Recorder owner;

    void acquire(Context logging) throws Exception {
      // startRecording also succeeds for an existing recorder. Take the caller snapshot and
      // install our recorder without allowing default initialization between those operations.
      synchronized (recorderConfig()) {
        original = DiagnosticLog.currentRecorder();
        if (original != null) {
          require(DiagnosticLog.stopRecording(logging, original), "stop caller for SD fixture");
        }
        require(DiagnosticLog.startRecording(logging), "start SD fixture recorder");
        owner = DiagnosticLog.currentRecorder();
        requireFixtureOwner(logging, owner, OwnerPhase.ACQUIRE);
      }
    }

    void stopOwned(Context logging) {
      if (owner != null && owner == DiagnosticLog.currentRecorder()) {
        require(DiagnosticLog.stopRecording(logging, owner), "stop owned startup fixture");
      }
    }
  }

  private static Object recorderConfig() throws ReflectiveOperationException {
    return recorderField(DiagnosticLog.class, "CONFIG").get(null);
  }

  private static Field recorderField(Class<?> type, String name)
      throws ReflectiveOperationException {
    Field field = type.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  private static boolean recorderConsentMatches(DiagnosticLog.Recorder owner, String consent)
      throws ReflectiveOperationException {
    return owner != null
        && consent != null
        && consent.equals(recorderField(DiagnosticLog.Recorder.class, "sdConsent").get(owner));
  }

  private enum OwnerPhase {
    ACQUIRE,
    BEFORE_BEGIN,
    PAYLOAD_OWNER_CHANGED,
    ZIP_MISSING
  }

  private record OwnerState(
      boolean current, boolean folder, boolean consent, boolean consentMatches) {
    boolean ownsFixture() {
      return current && folder && consentMatches;
    }
  }

  private static OwnerState ownerState(Context logging, DiagnosticLog.Recorder owner)
      throws Exception {
    String consent = DiagnosticLog.sdImportConsent(logging);
    return new OwnerState(
        owner != null && owner == DiagnosticLog.currentRecorder(),
        new File(logging.getFilesDir(), "diagnostics").isDirectory(),
        consent != null,
        recorderConsentMatches(owner, consent));
  }

  private static void requireFixtureOwner(
      Context logging, DiagnosticLog.Recorder owner, OwnerPhase phase) throws Exception {
    var state = ownerState(logging, owner);
    if (!state.ownsFixture()) throw new OwnerFailure(phase, state);
  }

  static final class OwnerFailure extends AssertionError {
    final String detail;

    private OwnerFailure(OwnerPhase phase, OwnerState state) {
      detail =
          phase
              + " owner_is_fixture="
              + state.ownsFixture()
              + " fixture_diagnostics_exists="
              + state.folder
              + " scope_consent_present="
              + state.consent
              + " scope_consent_matches="
              + state.consentMatches;
    }
  }

  private static SdImportLatency.Attempt restartPayload() {
    var attempt = begin();
    var photo = SdImportLatency.intake(attempt, RESTART_ITEM, null, null, "fixture-epoch", 1);
    SdImportLatency.published(photo);
    SdImportLatency.verified(photo);
    SdImportLatency.end(attempt, SdImportLatency.End.COMPLETE, 1);
    var emptyList = SdImportLatency.indexObservations();
    emptyList.applied(0, true, false);
    return attempt;
  }

  private static long checkedRestartPayload(Context logging, DiagnosticLog.Recorder owner)
      throws Exception {
    requireFixtureOwner(logging, owner, OwnerPhase.BEFORE_BEGIN);
    var attempt = restartPayload();
    if (owner.sdImport != attempt || owner != DiagnosticLog.currentRecorder()) {
      throw new OwnerFailure(OwnerPhase.PAYLOAD_OWNER_CHANGED, ownerState(logging, owner));
    }
    JSONObject zip = optionalReport(logging);
    if (zip == null) throw new OwnerFailure(OwnerPhase.ZIP_MISSING, ownerState(logging, owner));
    require(
        zip.getJSONArray("photos").length() == 1 && hasEmptyCatalogApply(zip),
        "restart ZIP includes one photo and an empty-list observation");
    long id = zip.getLong("attempt");
    JSONObject disk = waitDisk(logging, id, "COMPLETE", -1, true);
    require(disk.getJSONArray("photos").length() == 1, "restart disk includes one photo");
    return id;
  }

  private enum StartupOrder {
    LEGACY,
    DEFAULT_FIRST,
    FIXTURE_FIRST
  }

  static StartupControl prepareStartupControl(Context app, Bundle args, Bundle results)
      throws Exception {
    results.putString("sd_restart_startup_stage", "CONTEXT");
    require(
        RESTART_SEED_MODE.equals(args.getString("mode"))
            && "jp.nano.rawgallery.sd339".equals(app.getPackageName())
            && (app.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0
            && "ranchu".equals(Build.HARDWARE)
            && app.getSystemService(UserManager.class).isSystemUser(),
        "SD restart startup control requires its seed mode and debug emulator clone in user 0");
    StartupOrder order =
        switch (args.getString(STARTUP_CONTROL, "")) {
          case "legacy" -> StartupOrder.LEGACY;
          case "default_first" -> StartupOrder.DEFAULT_FIRST;
          case "fixture_first" -> StartupOrder.FIXTURE_FIRST;
          default -> throw new AssertionError("unsupported SD restart startup control");
        };
    // Instrumentation.onCreate runs before the real Application.onCreate on the same thread.
    results.putString("sd_restart_startup_stage", "COLD_SAMPLE");
    synchronized (recorderConfig()) {
      boolean cold = !diagnosticsInitialized() && DiagnosticLog.currentRecorder() == null;
      results.putBoolean("sd_restart_initially_cold", cold);
      require(cold, "SD restart control requires an uninitialized process");
      var control = new StartupControl(app, order);
      try {
        control.prepare();
        return control;
      } catch (Exception | Error failure) {
        try {
          control.close();
        } catch (Exception | Error cleanupFailure) {
          failure.addSuppressed(cleanupFailure);
        }
        throw failure;
      }
    }
  }

  private static boolean diagnosticsInitialized() throws ReflectiveOperationException {
    return recorderField(DiagnosticLog.class, "initialized").getBoolean(null);
  }

  static final class StartupControl implements AutoCloseable {
    private static final byte[] SENTINEL = {0x53, 0x44};
    private final Context app;
    private final StartupOrder order;
    private final SharedPreferences defaultPrefs;
    private final FixtureRecorder fixture = new FixtureRecorder();
    private Context logging;
    private Path root, sentinel;
    private String prefsName;
    private boolean fixturePrefsUsed;
    private Map<String, ?> beforePrefs;
    private byte[] beforeReport;

    private StartupControl(Context app, StartupOrder order) {
      this.app = app;
      this.order = order;
      defaultPrefs = app.getSharedPreferences("diagnostics", Context.MODE_PRIVATE);
    }

    private void prepare() throws Exception {
      root = Files.createTempDirectory(app.getCacheDir().toPath(), "sd339-startup-");
      prefsName = root.getFileName().toString();
      logging = scoped(app, root.toFile(), prefsName);
      sentinel = Files.createTempFile(app.getFilesDir().toPath(), "sd339-sentinel-", ".tmp");
      Files.write(sentinel, SENTINEL);
      if (order == StartupOrder.FIXTURE_FIRST) {
        snapshotDefault();
        acquireFixture();
        require(fixture.original == null, "cold fixture acquired before default startup");
      }
    }

    String run(Instrumentation test, Bundle results) throws Exception {
      results.putString("sd_restart_startup_stage", "AFTER_APPLICATION");
      // The main thread must finish the application bind, including DiagnosticLog.init, before
      // servicing this runnable. The null sample above is therefore stale in the legacy control.
      String outcome;
      try (StartupControl cleanup = this) {
        test.runOnMainSync(() -> {});
        require(diagnosticsInitialized(), "real Application diagnostic init was not observed");
        results.putBoolean("sd_restart_application_initialized", true);
        var defaultOwner = DiagnosticLog.currentRecorder();
        if (order != StartupOrder.FIXTURE_FIRST) {
          require(
              recorderConsentMatches(defaultOwner, DiagnosticLog.sdImportConsent(app))
                  && new File(app.getFilesDir(), "diagnostics").isDirectory(),
              "expected real default recorder after application startup");
          snapshotDefault();
        }

        results.putString("sd_restart_startup_stage", "PAYLOAD");
        if (order == StartupOrder.LEGACY) {
          require(beforeReport == null, "legacy control requires a fresh default SD report slot");
          requireLegacyBorrow(defaultOwner);
          var attempt = restartPayload();
          require(
              DiagnosticLog.currentRecorder() == defaultOwner && defaultOwner.sdImport == attempt,
              "legacy payload ran on the borrowed default recorder");
          boolean noFixtureFolder = Files.notExists(root.resolve("diagnostics"));
          boolean noFixtureZip = optionalReport(logging) == null;
          results.putBoolean("sd_restart_default_borrowed", true);
          results.putBoolean("sd_restart_fixture_folder_absent", noFixtureFolder);
          results.putBoolean("sd_restart_fixture_zip_absent", noFixtureZip);
          require(noFixtureFolder && noFixtureZip, "legacy fixture has no SD ZIP entry");
          long id = recorderField(SdImportLatency.Attempt.class, "id").getLong(attempt);
          JSONObject disk = waitDisk(app, id, "COMPLETE", -1, true);
          require(
              "PERSISTED".equals(disk.getString("storage"))
                  && disk.getJSONArray("photos").length() == 1,
              "default disk includes one persisted photo");
          outcome = "LEGACY_BORROWED";
        } else {
          if (order == StartupOrder.DEFAULT_FIRST) {
            acquireFixture();
            require(fixture.original == defaultOwner, "fixture acquired from actual default owner");
          }
          checkedRestartPayload(logging, fixture.owner);
          results.putBoolean("sd_restart_fixture_owner_and_consent", true);
          results.putBoolean("sd_restart_fixture_zip_and_disk", true);
          outcome =
              order == StartupOrder.DEFAULT_FIRST ? "DEFAULT_FIRST_OWNED" : "FIXTURE_FIRST_OWNED";
        }

        results.putBoolean("sd_restart_default_report_present", true);
        results.putString("sd_restart_startup_stage", "PRESERVATION");
        fixture.stopOwned(logging);
        boolean defaultPreserved =
            beforePrefs.equals(defaultPrefs.getAll())
                && Arrays.equals(Files.readAllBytes(sentinel), SENTINEL)
                && (order == StartupOrder.LEGACY || Arrays.equals(beforeReport, defaultReport()));
        results.putBoolean("sd_restart_default_preserved", defaultPreserved);
        require(defaultPreserved, "default diagnostics settings and sentinel are preserved");
      }
      results.putString("sd_restart_startup_stage", "COMPLETE");
      return outcome;
    }

    @Override
    public void close() throws Exception {
      // Each owned resource is attempted even if any earlier cleanup fails.
      try (AutoCloseable removeSentinel =
              () -> {
                if (sentinel != null) Files.deleteIfExists(sentinel);
              };
          AutoCloseable removeRoot =
              () -> {
                if (root != null) deleteTree(root);
              };
          AutoCloseable removePrefs =
              () -> {
                if (prefsName != null) {
                  boolean deleted = app.deleteSharedPreferences(prefsName);
                  require(deleted || !fixturePrefsUsed, "delete owned startup fixture preferences");
                }
              }) {
        // The borrowed default recorder and its synthetic report stay in the disposable clone.
        fixture.stopOwned(logging);
      }
    }

    private void requireLegacyBorrow(DiagnosticLog.Recorder defaultOwner) throws Exception {
      synchronized (recorderConfig()) {
        require(
            DiagnosticLog.currentRecorder() == defaultOwner,
            "default recorder before legacy start");
        boolean started = DiagnosticLog.startRecording(logging);
        var active = DiagnosticLog.currentRecorder();
        if (active != defaultOwner) {
          // An asynchronous writer failure could let legacy start open the scoped recorder.
          fixturePrefsUsed = true;
          if (ownerState(logging, active).ownsFixture()) fixture.owner = active;
        }
        require(
            started && active == defaultOwner && defaultOwner.sdImport == null,
            "legacy start borrowed the existing default recorder");
      }
    }

    private void acquireFixture() throws Exception {
      fixturePrefsUsed = true;
      fixture.acquire(logging);
    }

    private void snapshotDefault() throws Exception {
      beforePrefs = defaultPrefs.getAll();
      beforeReport = defaultReport();
      if (order != StartupOrder.LEGACY) {
        JSONObject report = SdImportLatency.export(beforeReport, new HashMap<>());
        require(
            report != null
                && SdImportLatency.sameConsent(beforeReport, DiagnosticLog.sdImportConsent(app))
                && "PERSISTED".equals(report.getString("storage"))
                && "COMPLETE".equals(report.getString("end"))
                && report.getJSONArray("photos").length() == 1
                && hasEmptyCatalogApply(report),
            "fixed startup control requires a retained default SD fixture");
      }
    }

    private byte[] defaultReport() throws Exception {
      Path path = retained(app);
      synchronized (DiagnosticLog.FILES) {
        if (Files.notExists(path)) return null;
        require(
            Files.isRegularFile(path) && Files.size(path) <= SdImportLatency.LIMIT,
            "unexpected default SD report file");
        return Files.readAllBytes(path);
      }
    }
  }

  private static Context scoped(Context app, File files, String prefsName) {
    return new ContextWrapper(app) {
      @Override
      public File getFilesDir() {
        return files;
      }

      @Override
      public SharedPreferences getSharedPreferences(String name, int mode) {
        return app.getSharedPreferences(prefsName, mode);
      }
    };
  }

  static SdImportLatency.Attempt begin() {
    var attempt =
        SdImportLatency.accept(SdImportLatency.input(), SdImportLatency.Action.REMEMBERED_SD);
    require(attempt != null, "recorded SD acceptance");
    for (var stage : SdImportLatency.Stage.values()) SdImportLatency.stage(attempt, stage);
    SdImportLatency.listing(attempt, 1, 0);
    SdImportLatency.classified(attempt, 1, 0, 1, 0);
    return attempt;
  }

  private static void normal(
      Instrumentation test, MainActivity activity, Context logging, String secondary)
      throws Exception {
    byte[] bytes = PhotoStorageChecks.jpeg(COLOR);
    try (var fixture = new PhotoStorageChecks.Fixture(activity, secondary);
        var ledger = fixture.ledger()) {
      // Live publication can draw before the importer returns. Keep the target offscreen
      // until applyIndex opens its album, so negative draw checks have a controlled baseline.
      showFolder(test, activity, fixture.path + "empty/");
      var attempt = begin();
      var source = fixture.source("sd-usb:", "LATENCY.JPG", bytes);
      var result =
          SdLatencyImportFixture.publish(
              fixture.isolatedContext(), ledger, attempt, source, fixture.id, bytes, null);
      require(
          result.imported && !fixture.row(result.uri).pending(),
          "normal publication cleared IS_PENDING");
      require(Arrays.equals(bytes, fixture.read(result.uri)), "published fixture bytes");
      var photo = fixture.photo(result.uri);
      long before = intake(report(logging)).getLong("returned_ns");
      require(before > 0, "publication returned");
      require(intake(report(logging)).getLong("frame_ns") == 0, "publication without draw");
      verifyNonMatching(test, activity, logging, photo, secondary);
      checkSafIdentity(logging, publishedTarget(fixture, result.uri));
      applyIndex(test, activity, ledger, fixture.path);
      JSONObject shown = awaitFrame(logging, "intake");
      JSONObject publication = intake(shown);
      long first = publication.getLong("frame_ns");
      require(
          "OBSERVED".equals(publication.getString("frame_state"))
              && publication.getLong("begin_ns") <= before
              && before <= publication.getLong("verified_ns")
              && publication.getLong("applied_ns") <= publication.getLong("drawn_ns")
              && publication.getLong("drawn_ns") <= first,
          "exact index applied before usable real gallery frame");
      draw(test, activity, logging, photo, true);
      require(intake(report(logging)).getLong("frame_ns") == first, "redraw overwrote first frame");
      SdImportLatency.end(attempt, SdImportLatency.End.COMPLETE, 1);
      require(report(logging).getInt("saved") == 1, "normal completion saved count");
    }
  }

  private static void publicationOverlap(
      Instrumentation test, MainActivity activity, Context logging, String secondary)
      throws Exception {
    byte[] image = PhotoStorageChecks.jpeg(COLOR);
    try (var fixture = new PhotoStorageChecks.Fixture(activity, secondary);
        var ledger = fixture.ledger()) {
      showFolder(test, activity, fixture.path + "empty/");
      var attempt = begin();
      var source = fixture.source("sd-usb:", "OVERLAP.JPG", image);
      long[] hardware = {0};
      var gated =
          SdLatencyPublicationGate.wrap(
              fixture.isolatedContext(),
              uri -> {
                try {
                  require(!fixture.row(uri).pending(), "delegate really published the owned row");
                  var photo = fixture.photo(uri);
                  applyIndex(test, activity, ledger, fixture.path);
                  hardware[0] = draw(test, activity, logging, photo, true);
                  var cover = SdImportLatency.observeCover(photo);
                  require(cover != null, "cover publication during pending verification");
                  long coverCommit = SystemClock.elapsedRealtimeNanos();
                  SdImportLatency.frameObserved(cover, coverCommit, coverCommit);
                  JSONObject provisional = intake(report(logging));
                  require(
                      provisional.getLong("begin_ns") > 0
                          && provisional.getLong("returned_ns") == 0
                          && provisional.getLong("verified_ns") == 0
                          && !provisional.has("cover_frame_ns")
                          && provisional.getLong("frame_ns") == 0,
                      "pre-return frame escaped unverified publication");
                } catch (Exception failure) {
                  throw new AssertionError(
                      "capture frame during real publisher update call", failure);
                }
              });
      var result =
          SdLatencyImportFixture.publish(
              fixture.isolatedContext(), ledger, attempt, source, fixture.id, image, null, gated);
      require(
          result.imported && hardware[0] > 0,
          "publisher update was not held through hardware submission");
      var retained = intake(report(logging));
      long frame = retained.getLong("frame_ns");
      require(
          retained.getLong("begin_ns") <= frame
              && frame > 0
              && frame <= hardware[0]
              && hardware[0] < retained.getLong("returned_ns")
              && frame <= retained.getLong("cover_frame_ns")
              && retained.getLong("cover_frame_ns") < retained.getLong("returned_ns")
              && retained.getLong("returned_ns") <= retained.getLong("verified_ns"),
          "overlap was overwritten or incorrectly ordered after publication return");
      SdImportLatency.end(attempt, SdImportLatency.End.COMPLETE, 1);
    }
  }

  private static void indexInterleave(
      Instrumentation test,
      MainActivity activity,
      Context logging,
      String secondary,
      SdImportLatency.IndexObservations beforeAcceptance)
      throws Exception {
    try (var fixture = new PhotoStorageChecks.Fixture(activity, secondary);
        var ledger = fixture.ledger()) {
      showFolder(test, activity, fixture.path + "empty/");
      var attempt = begin();
      int[] colors = {COLOR, 0xff36634a, 0xff65482f};
      for (int i = 0; i < colors.length; i++) {
        // Reserve before acceptance, after acceptance with empty keys, and with one key present.
        if (i == 1) {
          SdImportLatency.end(attempt, SdImportLatency.End.COMPLETE, 1);
          attempt = begin();
        }
        var observations = i == 0 ? beforeAcceptance : SdImportLatency.indexObservations();
        require(observations != null, "index observer excluded an active recorder");
        byte[] image = PhotoStorageChecks.jpeg(colors[i]);
        var source = fixture.source("sd-usb:", "LATE-" + i + ".JPG", image);
        var imported =
            SdLatencyImportFixture.publish(
                fixture.isolatedContext(), ledger, attempt, source, fixture.id, image, null);
        require(imported.imported, "publish after reserving index observer");
        require(
            GalleryIndex.rebuild(activity, true, () -> false, ledger, () -> {}),
            "rebuild cursor after the new publication");
        try (var index = new GalleryIndex(activity)) {
          var snapshot = index.load(fixture.path, "すべて", observations);
          require(
              snapshot.photos.stream()
                  .anyMatch(
                      photo -> ContentUris.parseId(photo.uri) == ContentUris.parseId(imported.uri)),
              "real snapshot did not include late publication");
        }
        observations.applied();
        int photoIndex = i == 2 ? 1 : 0;
        JSONObject late =
            report(logging)
                .getJSONArray("photos")
                .getJSONObject(photoIndex)
                .getJSONObject("intake");
        require(
            late.getLong("applied_ns") > 0 && late.getLong("frame_ns") == 0,
            "publication between observer creation and index query was not applied");
      }
      SdImportLatency.end(attempt, SdImportLatency.End.COMPLETE, 2);
    }
  }

  private static void checkSafIdentity(Context logging, PhotoRepository.Photo media)
      throws Exception {
    Uri document =
        android.provider.DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents", "primary:" + media.folder + media.name);
    var correct = new PhotoIdentity("fixture-archive", "fixture-identity");
    var wrong = new PhotoIdentity("different-archive", "different-identity");
    var same = documentPhoto(media, document, correct);
    var replacement = documentPhoto(media, document, wrong);
    require(
        SdImportLatency.match(media) != null
            && SdImportLatency.match(same) == null
            && SdImportLatency.match(replacement) == null,
        "inherited media data was mistaken for physical SAF proof");

    // Models the already-existing descriptor witness result, not an actual SAF grant.
    SdImportLatency.documentVerified(same, media.mediaRevision, correct);
    require(
        SdImportLatency.match(same) != null && SdImportLatency.match(replacement) == null,
        "verified SAF identity was applied to a reused document path");
    var captured = SdImportLatency.observe(same);
    require(captured != null, "proved SAF handle cannot be observed");
    SdImportLatency.documentUnproved(replacement, media.mediaRevision);
    long ns = SystemClock.elapsedRealtimeNanos();
    SdImportLatency.frameObserved(captured, ns, ns);
    require(
        SdImportLatency.match(same) == null && intake(report(logging)).getLong("frame_ns") == 0,
        "revoked SAF observation accepted a late callback");
  }

  private static PhotoRepository.Photo documentPhoto(
      PhotoRepository.Photo media, Uri document, PhotoIdentity identity) {
    return new PhotoRepository.Photo(
        document,
        media.name,
        media.folder,
        media.size,
        media.modified,
        media.taken,
        media.added,
        media.created,
        identity,
        media.mediaRevision);
  }

  private static void verifyNonMatching(
      Instrumentation test,
      MainActivity activity,
      Context logging,
      PhotoRepository.Photo photo,
      String secondary)
      throws Exception {
    long id = ContentUris.parseId(photo.uri);
    var source =
        new PhotoRepository.Photo(
            Uri.parse(
                "content://com.android.externalstorage.documents/document/fixture%3ALATENCY.JPG"),
            photo.name,
            photo.folder,
            photo.size,
            photo.modified,
            photo.taken);
    var wrongVolume = samePhoto(MediaStore.Files.getContentUri(secondary), id, photo);
    var wrongItem = samePhoto(MediaStore.Files.getContentUri(PhotoStorage.PRIMARY), id + 1, photo);
    require(
        SdImportLatency.match(source) == null
            && SdImportLatency.match(wrongVolume) == null
            && SdImportLatency.match(wrongItem) == null,
        "source, wrong volume or item matched");
    if (photo.mediaRevision != null) {
      var revision = photo.mediaRevision;
      var reused =
          new PhotoRepository.Photo(
              photo.uri,
              photo.name,
              photo.folder,
              photo.size,
              photo.modified,
              photo.taken,
              photo.added,
              photo.created,
              null,
              new MediaRevision(
                  revision.canonical(),
                  revision.epoch(),
                  revision.added() + 1,
                  revision.modified()));
      require(
          SdImportLatency.match(reused) == null,
          "new MediaStore birth reused previous observation");
    }
    draw(test, activity, logging, photo, false);
    require(intake(report(logging)).getLong("frame_ns") == 0, "offscreen image counted");

    FrameLayout host = new FrameLayout(activity);
    var display = new DiagnosticImageView(activity);
    long stale = DiagnosticLog.id(), replacement = DiagnosticLog.id();
    var fixtureBitmap =
        android.graphics.Bitmap.createBitmap(24, 24, android.graphics.Bitmap.Config.ARGB_8888);
    var target = SdImportLatency.match(photo);
    require(target != null, "exact published photo recognized");
    try {
      TagDetailChecks.ui(
          test,
          () -> {
            activity.addContentView(host, new FrameLayout.LayoutParams(88, 88));
            host.addView(display, new FrameLayout.LayoutParams(88, 88));
            display.loading(stale, true, target);
            display.bound(stale);
            display.setImageBitmap(fixtureBitmap);
            display.loading(replacement, false, null);
            display.bound(replacement);
            display.setImageBitmap(fixtureBitmap);
          });
      awaitGenericFrame(logging, replacement);
      require(intake(report(logging)).getLong("frame_ns") == 0, "rebound old image counted");
    } finally {
      remove(test, host);
      fixtureBitmap.recycle();
    }
  }

  private static PhotoRepository.Photo samePhoto(
      Uri collection, long id, PhotoRepository.Photo photo) {
    return new PhotoRepository.Photo(
        ContentUris.withAppendedId(collection, id),
        photo.name,
        photo.folder,
        photo.size,
        photo.modified,
        photo.taken);
  }

  private static void stage(
      Instrumentation test,
      MainActivity activity,
      Context logging,
      String secondary,
      boolean drawBeforeVerify,
      boolean fail)
      throws Exception {
    byte[] bytes = PhotoStorageChecks.jpeg(COLOR);
    try (var fixture = new PhotoStorageChecks.Fixture(activity, secondary);
        var ledger = fixture.ledger();
        var history = fixture.history();
        var journal = new PhotoMoveStore(fixture.isolatedContext(), true)) {
      showFolder(test, activity, fixture.path + "empty/");
      var attempt = begin();
      var source = fixture.source("sd-usb:", "STAGED-LATENCY.JPG", bytes);
      var result =
          SdLatencyImportFixture.publish(
              fixture.isolatedContext(), ledger, attempt, source, fixture.id, bytes, secondary);
      require(
          result.imported && PhotoStorage.PRIMARY.equals(PhotoStorage.volumeOf(result.uri)),
          "staged intake used real primary MediaStore");
      SdImportLatency.end(attempt, SdImportLatency.End.COMPLETE, 1);
      var transfer = ledger.stagedTransfers().get(0);
      File corrupt =
          File.createTempFile(
              "sd-latency-corrupt-", ".jpg", fixture.isolatedContext().getCacheDir());
      byte[] changed = bytes.clone();
      changed[changed.length - 1] ^= 1;
      Files.write(corrupt.toPath(), changed);
      boolean[] provisional = {false};
      long[] frame = {0};
      Uri[] exactTarget = {null};
      try (var mover =
          new PhotoMove(
              fixture.isolatedContext(),
              ledger,
              history,
              new PhotoMoveStore(fixture.isolatedContext(), true),
              boundary -> {
                if (!drawBeforeVerify || boundary != PhotoMove.Boundary.BEFORE_HISTORY_VERIFY)
                  return;
                try {
                  Uri uri = Uri.parse(journal.next().target());
                  require(!fixture.row(uri).pending(), "actual staged target published");
                  exactTarget[0] = uri;
                  // The ordinary scan hides this in-flight row. This controlled display uses the
                  // actual owned MediaStore row and the real thumbnail/hardware frame path.
                  frame[0] = draw(test, activity, logging, publishedTarget(fixture, uri), true);
                  JSONObject captured = report(logging);
                  JSONObject pending = photo(captured).getJSONObject("destination");
                  require(
                      pending.getLong("returned_ns") > 0
                          && pending.getLong("verified_ns") == 0
                          && pending.getLong("frame_ns") == 0
                          && intake(captured).getLong("frame_ns") == 0,
                      "provisional target frame escaped before verification");
                  provisional[0] = true;
                } catch (Exception error) {
                  throw new AssertionError("staged provisional frame", error);
                }
              },
              uri ->
                  fail
                          && provisional[0]
                          && exactTarget[0].equals(uri.buildUpon().clearQuery().build())
                      ? Files.newInputStream(corrupt.toPath())
                      : fixture.resolver.openInputStream(uri))) {
        mover.prepareStaged(transfer, () -> true);
        try {
          require(
              mover.run(() -> false, batch -> {}).done() == 1 && !fail,
              "verified staged move result");
        } catch (PhotoMove.Failure failure) {
          if (!fail || !PhotoMoveState.FailureReason.SHA_MISMATCH.code().equals(failure.reason))
            throw failure;
          require(
              fixture.rows(PhotoStorage.PRIMARY).size() == 1, "failed verification removed intake");
        }
      } finally {
        Files.deleteIfExists(corrupt.toPath());
      }
      require(provisional[0] == drawBeforeVerify, "staged provisional boundary not reached");
      if (!drawBeforeVerify) applyIndex(test, activity, ledger, fixture.path);
      JSONObject captured = drawBeforeVerify ? report(logging) : awaitFrame(logging, "destination");
      JSONObject target = photo(captured).getJSONObject("destination");
      long observed = target.getLong("frame_ns");
      if (fail) {
        require(
            target.getLong("verified_ns") == 0 && observed == 0,
            "failed staged target was attributed");
      } else {
        require(
            target.getLong("begin_ns") >= captured.getLong("end_ns")
                && observed > captured.getLong("end_ns")
                && "DESTINATION".equals(photo(captured).getString("first_observed_origin"))
                && intake(captured).getLong("frame_ns") == 0,
            "verified destination did not supply the first real frame");
        if (drawBeforeVerify) {
          require(
              target.getLong("verified_ns") >= observed && observed <= frame[0],
              "verification did not promote the earlier hardware frame");
        } else {
          require(
              "OBSERVED".equals(target.getString("frame_state"))
                  && target.getLong("verified_ns") <= target.getLong("applied_ns")
                  && target.getLong("applied_ns") <= target.getLong("drawn_ns"),
              "normal gallery applied the verified destination before its first frame");
        }
        Uri moved = Uri.parse(ledger.known(source).uri);
        require(
            secondary.equals(PhotoStorage.volumeOf(moved))
                && Arrays.equals(bytes, fixture.read(moved)),
            "actual staged destination bytes");
        ledger.acknowledgeStaged(transfer);
        journal.finish();
      }
    }
  }

  private static PhotoRepository.Photo publishedTarget(
      PhotoStorageChecks.Fixture fixture, Uri uri) {
    String volume = PhotoStorage.volumeOf(uri);
    String[] columns = {
      MediaStore.MediaColumns.DISPLAY_NAME,
      MediaStore.MediaColumns.RELATIVE_PATH,
      MediaStore.MediaColumns.SIZE,
      MediaStore.MediaColumns.DATE_MODIFIED,
      MediaStore.MediaColumns.DATE_TAKEN,
      MediaStore.MediaColumns.GENERATION_ADDED,
      MediaStore.MediaColumns.GENERATION_MODIFIED
    };
    try (var row = fixture.resolver.query(uri, columns, null, null, null)) {
      require(
          row != null
              && row.moveToFirst()
              && row.getCount() == 1
              && fixture.path.equals(row.getString(1)),
          "exact owned published target metadata");
      return new PhotoRepository.Photo(
          ContentUris.withAppendedId(
              MediaStore.Files.getContentUri(volume), ContentUris.parseId(uri)),
          row.getString(0),
          row.getString(1),
          row.getLong(2),
          row.getLong(3),
          row.getLong(4),
          0,
          0,
          null,
          new MediaRevision(
              uri,
              MediaStore.getVersion(fixture.isolatedContext(), volume),
              row.getLong(5),
              row.getLong(6)));
    }
  }

  static void showFolder(Instrumentation test, MainActivity activity, String folder)
      throws Exception {
    Field album = MainActivity.class.getDeclaredField("albumFolder");
    album.setAccessible(true);
    Field restore = MainActivity.class.getDeclaredField("pendingRestore");
    restore.setAccessible(true);
    TagDetailChecks.ui(
        test,
        () -> {
          try {
            restore.set(activity, null);
            album.set(activity, folder);
            call(activity, "gallery", new Class<?>[0]);
          } catch (ReflectiveOperationException error) {
            throw new AssertionError("open owned gallery folder", error);
          }
        });
    GalleryScreenChecks.settle(test, activity);
  }

  private static void applyIndex(
      Instrumentation test, MainActivity activity, CameraImportLedger ledger, String folder)
      throws Exception {
    require(
        GalleryIndex.rebuild(activity, true, () -> false, ledger, () -> {}),
        "rebuild real gallery index");
    showFolder(test, activity, folder);
    TagDetailChecks.ui(test, () -> call(activity, "loadIndexedPhotos", new Class<?>[0]));
    GalleryScreenChecks.settle(test, activity);
  }

  private static long draw(
      Instrumentation test,
      MainActivity activity,
      Context logging,
      PhotoRepository.Photo photo,
      boolean visible)
      throws Exception {
    FrameLayout host = new FrameLayout(activity);
    var display = new DiagnosticImageView(activity);
    Field request = DiagnosticImageView.class.getDeclaredField("request");
    request.setAccessible(true);
    long[] id = {0};
    try {
      TagDetailChecks.ui(
          test,
          () -> {
            activity.addContentView(host, new FrameLayout.LayoutParams(96, 96));
            host.addView(display, new FrameLayout.LayoutParams(96, 96));
            if (!visible)
              display.setTranslationX(activity.getWindow().getDecorView().getWidth() * 2f);
            call(
                activity,
                "scrollingThumbnailInto",
                new Class<?>[] {
                  ImageView.class, PhotoRepository.Photo.class, int.class, Consumer.class
                },
                display,
                photo,
                128,
                (Consumer<Boolean>) result -> {});
            try {
              id[0] = request.getLong(display);
            } catch (IllegalAccessException error) {
              throw new AssertionError("read real image request", error);
            }
          });
      if (visible) return awaitGenericFrame(logging, id[0]);
      GalleryScreenChecks.settle(test, activity);
      TagDetailChecks.ui(
          test,
          () -> {
            require(
                display.getDrawable() != null
                    && !display.getGlobalVisibleRect(new android.graphics.Rect()),
                "offscreen control did not load an actual offscreen image");
          });
      return 0;
    } finally {
      remove(test, host);
    }
  }

  private static void remove(Instrumentation test, View host) {
    TagDetailChecks.ui(
        test,
        () -> {
          if (host.getParent() instanceof ViewGroup parent) parent.removeView(host);
        });
  }

  static void call(MainActivity activity, String name, Class<?>[] types, Object... args) {
    try {
      Method method = MainActivity.class.getDeclaredMethod(name, types);
      method.setAccessible(true);
      method.invoke(activity, args);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError("real MainActivity " + name, error);
    }
  }

  private static long awaitGenericFrame(Context logging, long request) throws Exception {
    long deadline = SystemClock.uptimeMillis() + 5000;
    do {
      for (String name : List.of("events.jsonl", "previous.jsonl")) {
        for (String line : archive(logging).getOrDefault(name, "").split("\n")) {
          if (line.isEmpty()) continue;
          var event = new JSONObject(line);
          if (event.getLong("request") == request
              && "image.frame_commit".equals(event.optString("event"))) return event.getLong("ns");
        }
      }
      SystemClock.sleep(30);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("real hardware frame was not submitted");
  }

  private static JSONObject awaitFrame(Context logging, String branch) throws Exception {
    long deadline = SystemClock.uptimeMillis() + 5000;
    do {
      JSONObject doc = report(logging);
      if (photo(doc).getJSONObject(branch).getLong("frame_ns") > 0) return doc;
      SystemClock.sleep(30);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("retained usable frame was not observed");
  }

  private static Map<String, String> archive(Context logging) throws Exception {
    return DiagnosticExportChecks.unzip(DiagnosticExport.capture(logging));
  }

  static JSONObject report(Context logging) throws Exception {
    JSONObject result = optionalReport(logging);
    require(result != null, "retained SD ZIP entry");
    return result;
  }

  private static JSONObject optionalReport(Context logging) throws Exception {
    String json = archive(logging).get(SdImportLatency.FILE);
    return json == null ? null : new JSONObject(json);
  }

  private static JSONObject photo(JSONObject doc) throws Exception {
    return doc.getJSONArray("photos").getJSONObject(0);
  }

  static JSONObject intake(JSONObject doc) throws Exception {
    return photo(doc).getJSONObject("intake");
  }

  static Path retained(Context logging) {
    return new File(logging.getFilesDir(), "diagnostics/" + SdImportLatency.FILE).toPath();
  }

  private static JSONObject waitDisk(Context logging, long attempt, String end) throws Exception {
    return waitDisk(logging, attempt, end, -1);
  }

  private static JSONObject waitDisk(Context logging, long attempt, String end, int overflow)
      throws Exception {
    return waitDisk(logging, attempt, end, overflow, false);
  }

  private static JSONObject waitDisk(
      Context logging, long attempt, String end, int overflow, boolean emptyCatalogApply)
      throws Exception {
    Path file = retained(logging);
    long deadline = SystemClock.uptimeMillis() + 5000;
    do {
      synchronized (DiagnosticLog.FILES) {
        if (Files.isRegularFile(file)) {
          var data = new JSONObject(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
          if (data.getLong("attempt") == attempt
              && end.equals(data.getString("end"))
              && (overflow < 0 || data.getInt("overflow") == overflow)
              && (!emptyCatalogApply || hasEmptyCatalogApply(data))) return data;
        }
      }
      SystemClock.sleep(20);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("retained attempt not written to disk");
  }

  private static boolean hasEmptyCatalogApply(JSONObject data) {
    var catalog = data.optJSONObject("catalog");
    var applies = catalog == null ? null : catalog.optJSONArray("applies");
    var first = applies == null ? null : applies.optJSONObject(0);
    return first != null && first.optInt("rows", -1) == 0;
  }

  private static long marker() {
    return ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
  }

  private static JSONObject waitMarker(Context logging, long request) throws Exception {
    File file = new File(logging.getFilesDir(), "diagnostics/events.jsonl");
    long deadline = SystemClock.uptimeMillis() + 5000;
    do {
      synchronized (DiagnosticLog.FILES) {
        try (var input = new RandomAccessFile(file, "r")) {
          long tail = Math.min(input.length(), 2048);
          input.seek(input.length() - tail);
          byte[] data = new byte[(int) tail];
          input.readFully(data);
          for (String line : new String(data, StandardCharsets.UTF_8).split("\n")) {
            if (line.startsWith("{") && line.contains("\"request\":" + request + ",")) {
              var row = new JSONObject(line);
              if ("input.back".equals(row.getString("event"))) return row;
            }
          }
        }
      }
      SystemClock.sleep(10);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("ordinary writer did not flush paced fixture marker");
  }

  private static boolean hasAnchor(Context logging, long request) throws Exception {
    for (String file : List.of("events.jsonl", "previous.jsonl")) {
      if (archive(logging).getOrDefault(file, "").contains("\"request\":" + request + ","))
        return true;
    }
    return false;
  }

  private static void rotate(Context logging) throws Exception {
    JSONObject before = report(logging);
    long attempt = before.getLong("attempt");
    long first = intake(before).getLong("frame_ns");
    require(first > 0, "rotation fixture requires retained real frame");
    waitDisk(logging, attempt, "COMPLETE");
    DiagnosticLog.event("input.back", attempt);
    long dropped = waitMarker(logging, attempt).getLong("dropped");
    require(hasAnchor(logging, attempt), "generic attempt anchor was never archived");
    long written = 0;
    for (int batch = 0; batch < BATCHES; batch++) {
      for (int line = 0; line < LINES; line++)
        DiagnosticLog.event("video.prepared", 0, "padding", FILL);
      long progress = marker();
      DiagnosticLog.event("input.back", progress);
      require(
          waitMarker(logging, progress).getLong("dropped") == dropped,
          "paced fixture lost generic records");
      written += (long) LINES * FILL.length();
    }
    require(
        written > 8L * 1024 * 1024 && !hasAnchor(logging, attempt),
        "generic attempt anchor did not leave both real ring segments");
    JSONObject after = report(logging);
    require(
        after.getLong("attempt") == attempt
            && intake(after).getLong("frame_ns") == first
            && before.getJSONObject("catalog").getJSONArray("applies").length() > 0
            && before
                .getJSONObject("catalog")
                .toString()
                .equals(after.getJSONObject("catalog").toString()),
        "rotation lost retained catalog or exact first frame");
  }

  private static void saturate(Context logging) throws Exception {
    long before = marker();
    DiagnosticLog.event("input.back", before);
    long droppedBefore = waitMarker(logging, before).getLong("dropped");
    long attemptId;
    synchronized (DiagnosticLog.FILES) {
      for (int i = 0; i < 2100; i++) DiagnosticLog.event("video.prepared", 0, "elapsed_ms", 3);
      var attempt = begin();
      SdImportLatency.end(attempt, SdImportLatency.End.NO_CANDIDATES, 0);
      attemptId = report(logging).getLong("attempt");
      DiagnosticLog.event("input.back", attemptId);
    }
    waitDisk(logging, attemptId, "NO_CANDIDATES");
    long last = marker();
    // No pressure is generated during drain. Observe an accepted end marker after space opens.
    long until = SystemClock.uptimeMillis() + 5000;
    while (SystemClock.uptimeMillis() < until && !hasAnchor(logging, last)) {
      DiagnosticLog.event("input.back", last);
      SystemClock.sleep(25);
    }
    JSONObject event = waitMarker(logging, last);
    require(
        event.getLong("dropped") > droppedBefore && !hasAnchor(logging, attemptId),
        "ordinary queue drop or missing saturated evidence not demonstrated");
    require(report(logging).getLong("attempt") == attemptId, "retention lost saturated attempt");
  }

  private static void boundsAndOptOut(Context logging) throws Exception {
    var attempt = begin();
    long attemptId = report(logging).getLong("attempt");
    SdImportLatency.Publication last = null;
    Uri original = null;
    for (int i = 0; i < 35; i++) {
      Uri candidate =
          ContentUris.withAppendedId(
              MediaStore.Images.Media.getContentUri(PhotoStorage.PRIMARY), 900000 + i);
      var publication = SdImportLatency.intake(attempt, candidate, PRIVATE, PRIVATE, PRIVATE, i);
      if (i == 0) {
        original = candidate;
        last = publication;
      }
      if (i == 32) waitDisk(logging, attemptId, "OPEN", 1);
    }
    waitDisk(logging, attemptId, "OPEN", 3);
    SdImportLatency.published(last);
    SdImportLatency.verified(last);
    SdImportLatency.end(attempt, SdImportLatency.End.COMPLETE, 35);
    JSONObject retained = report(logging);
    require(
        retained.getJSONArray("photos").length() == 32 && retained.getInt("overflow") == 3,
        "bounded photo overflow");
    JSONObject raw = waitDisk(logging, retained.getLong("attempt"), "COMPLETE");
    byte[] valid = raw.toString().getBytes(StandardCharsets.UTF_8);
    require(
        valid.length <= 32 * 1024
            && !raw.toString().contains(PRIVATE)
            && !raw.toString().contains(original.toString()),
        "raw file escaped bounds or retained identity");
    raw.put("credential", PRIVATE);
    raw.getJSONArray("photos").getJSONObject(0).getJSONObject("intake").put("source_uri", PRIVATE);
    var safe = fixtureArchive(raw.toString().getBytes(StandardCharsets.UTF_8));
    require(
        safe.containsKey(SdImportLatency.FILE)
            && !safe.get(SdImportLatency.FILE).contains(PRIVATE)
            && !safe.get(SdImportLatency.FILE).contains(raw.getString("consent"))
            && !safe.get(SdImportLatency.FILE).contains(raw.getString("session")),
        "unknown private export field");
    JSONObject bad = new JSONObject(new String(valid, StandardCharsets.UTF_8));
    bad.put("action", PRIVATE);
    require(
        !fixtureArchive(bad.toString().getBytes(StandardCharsets.UTF_8))
            .containsKey(SdImportLatency.FILE),
        "unknown action exported");
    bad = new JSONObject(new String(valid, StandardCharsets.UTF_8));
    bad.getJSONArray("photos").put(bad.getJSONArray("photos").getJSONObject(0));
    require(
        !fixtureArchive(bad.toString().getBytes(StandardCharsets.UTF_8))
            .containsKey(SdImportLatency.FILE),
        "over-cap export");
    require(
        !fixtureArchive("{bad".getBytes(StandardCharsets.UTF_8)).containsKey(SdImportLatency.FILE),
        "malformed file exported");
    var afterEnd = new JSONObject(new String(valid, StandardCharsets.UTF_8));
    long end = afterEnd.getLong("end_ns");
    afterEnd.put("observed_ns", Math.max(end + 1, afterEnd.getLong("observed_ns")));
    var unpublished = afterEnd.getJSONArray("photos").getJSONObject(31).getJSONObject("intake");
    require(unpublished.getLong("verified_ns") == 0, "fixture row has no later validation");
    unpublished.put("begin_ns", end + 1);
    require(
        !fixtureArchive(afterEnd.toString().getBytes(StandardCharsets.UTF_8))
            .containsKey(SdImportLatency.FILE),
        "intake start after terminal time exported");
    var sized = new JSONObject(new String(valid, StandardCharsets.UTF_8)).put("padding", "");
    int pad = 32 * 1024 - sized.toString().getBytes(StandardCharsets.UTF_8).length;
    require(pad > 0, "bounded data leaves fixture padding");
    byte[] atLimit =
        sized.put("padding", "x".repeat(pad)).toString().getBytes(StandardCharsets.UTF_8);
    byte[] overLimit =
        sized.put("padding", "x".repeat(pad + 1)).toString().getBytes(StandardCharsets.UTF_8);
    require(
        atLimit.length == 32 * 1024
            && fixtureArchive(atLimit).containsKey(SdImportLatency.FILE)
            && overLimit.length == atLimit.length + 1
            && !fixtureArchive(overLimit).containsKey(SdImportLatency.FILE),
        "well-formed JSON did not obey exact byte cap");

    var prior = DiagnosticLog.currentRecorder();
    require(DiagnosticLog.stopRecording(logging, prior), "stop retained fixture");
    SdImportLatency.frame(
        last, SystemClock.elapsedRealtimeNanos(), SystemClock.elapsedRealtimeNanos());
    require(
        !Files.exists(retained(logging)) && !archive(logging).containsKey(SdImportLatency.FILE),
        "disabled retention survived or resurrected");
    require(DiagnosticLog.startRecording(logging), "start new epoch for purge-failure check");
    var blocked = begin();
    SdImportLatency.end(blocked, SdImportLatency.End.FAILED, 0);
    long staleAttempt = report(logging).getLong("attempt");
    waitDisk(logging, staleAttempt, "FAILED");
    Path tmp = retained(logging).resolveSibling(SdImportLatency.FILE + ".tmp");
    Files.createDirectory(tmp);
    Path blocker = Files.write(tmp.resolve("fixture"), new byte[] {1});
    try {
      require(
          !DiagnosticLog.stopRecording(logging, DiagnosticLog.currentRecorder()),
          "forced temporary deletion failure not detected");
      require(
          Files.exists(blocker)
              && !Files.exists(retained(logging))
              && !archive(logging).containsKey(SdImportLatency.FILE),
          "temporary deletion failure skipped regular main file cleanup");
    } finally {
      Files.deleteIfExists(blocker);
      Files.deleteIfExists(tmp);
    }

    require(DiagnosticLog.startRecording(logging), "start owned main-file deletion control");
    var protectedAttempt = begin();
    SdImportLatency.end(protectedAttempt, SdImportLatency.End.FAILED, 0);
    long protectedId = report(logging).getLong("attempt");
    waitDisk(logging, protectedId, "FAILED");
    var directory = retained(logging).getParent();
    var ownerPermissions = Files.getPosixFilePermissions(directory);
    var readOnly = new java.util.HashSet<>(ownerPermissions);
    readOnly.remove(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE);
    readOnly.remove(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE);
    readOnly.remove(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE);
    byte[] protectedBytes = Files.readAllBytes(retained(logging));
    try {
      Files.setPosixFilePermissions(directory, readOnly);
      require(
          !DiagnosticLog.stopRecording(logging, DiagnosticLog.currentRecorder()),
          "protected regular main file deletion did not fail");
      require(
          Arrays.equals(protectedBytes, Files.readAllBytes(retained(logging)))
              && !archive(logging).containsKey(SdImportLatency.FILE),
          "undeletable regular file escaped disabled export");
    } finally {
      Files.setPosixFilePermissions(directory, ownerPermissions);
    }

    require(DiagnosticLog.startRecording(logging), "re-enable after genuine main deletion failure");
    require(
        Files.isRegularFile(retained(logging))
            && !archive(logging).containsKey(SdImportLatency.FILE),
        "old consent resurrected retention");
    SdImportLatency.end(blocked, SdImportLatency.End.COMPLETE, 2);
    SdImportLatency.frame(
        last, SystemClock.elapsedRealtimeNanos(), SystemClock.elapsedRealtimeNanos());
    require(
        !archive(logging).containsKey(SdImportLatency.FILE), "late callback joined newer recorder");
    var fresh = begin();
    SdImportLatency.end(fresh, SdImportLatency.End.NO_CANDIDATES, 0);
    var after = report(logging);
    require(
        after.getLong("attempt") != staleAttempt && after.getJSONArray("photos").length() == 0,
        "new recording reused stale photo associations");
  }

  private static void checkWriteRetry(Context logging) throws Exception {
    var first = begin();
    SdImportLatency.end(first, SdImportLatency.End.COMPLETE, 0);
    long firstId = report(logging).getLong("attempt");
    waitDisk(logging, firstId, "COMPLETE");

    Path tmp =
        Files.createDirectory(retained(logging).resolveSibling(SdImportLatency.FILE + ".tmp"));
    Path blocker = Files.write(tmp.resolve("fixture"), new byte[] {1});
    long secondId;
    try {
      var second = begin();
      SdImportLatency.end(second, SdImportLatency.End.COMPLETE, 0);
      secondId = report(logging).getLong("attempt");
      long marker = marker();
      DiagnosticLog.event("input.back", marker);
      waitMarker(logging, marker);
      waitDisk(logging, firstId, "COMPLETE");
      JSONObject live = report(logging);
      require(
          live.getLong("attempt") == secondId && "LIVE_ONLY".equals(live.getString("storage")),
          "latest in-memory ZIP or failed durability state missing");
    } finally {
      Files.delete(blocker);
      Files.delete(tmp);
    }
    // No new SD event is allowed to turn the retry into a new write opportunity.
    long ordinary = marker();
    DiagnosticLog.event("input.back", ordinary);
    waitMarker(logging, ordinary);
    waitDisk(logging, secondId, "COMPLETE");
    long until = SystemClock.uptimeMillis() + 1000;
    while (SystemClock.uptimeMillis() < until) {
      if ("PERSISTED".equals(report(logging).getString("storage"))) return;
      SystemClock.sleep(20);
    }
    throw new AssertionError("durable retry not reflected in ZIP");
  }

  private record HeldProof(
      SdImportLatency.Publication publication,
      SdImportLatency.ImageObservation image,
      SdImportLatency.IndexObservations index) {}

  private static void checkProofRetirement(Context logging) throws Exception {
    Field proof = SdImportLatency.Publication.class.getDeclaredField("documentProof");
    proof.setAccessible(true);
    HeldProof superseded = heldProof();
    require(proof.get(superseded.publication) != null, "first active publication has no proof");
    HeldProof stopped = heldProof();
    require(
        proof.get(superseded.publication) == null && proof.get(stopped.publication) != null,
        "replacing the attempt retained its old private document proof");
    rejectLateProof(superseded, logging);

    require(
        DiagnosticLog.stopRecording(logging, DiagnosticLog.currentRecorder()),
        "stop proof recorder");
    require(proof.get(stopped.publication) == null, "opt-out retained a private document proof");
    require(!archive(logging).containsKey(SdImportLatency.FILE), "opt-out exported document proof");
    require(DiagnosticLog.startRecording(logging), "restart proof recorder");
    heldProof();
    rejectLateProof(stopped, logging);
  }

  private static HeldProof heldProof() {
    var attempt = begin();
    Uri canonical =
        ContentUris.withAppendedId(
            MediaStore.Images.Media.getContentUri(PhotoStorage.PRIMARY), 980000);
    var publication = SdImportLatency.intake(attempt, canonical, null, null, "proof-epoch", 7);
    require(publication != null, "create exact proof binding");
    SdImportLatency.published(publication);
    SdImportLatency.verified(publication);
    var revision = new MediaRevision(canonical, "proof-epoch", 7, 8);
    var identity = new PhotoIdentity("proof-archive", "proof-tags");
    Uri document =
        android.provider.DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:Pictures/CameraSync/proof-fixture/LATENCY.JPG");
    var photo =
        new PhotoRepository.Photo(
            document,
            "LATENCY.JPG",
            "Pictures/CameraSync/proof-fixture/",
            1,
            0,
            0,
            0,
            0,
            identity,
            revision);
    SdImportLatency.documentVerified(photo, revision, identity);
    var image = SdImportLatency.observe(photo);
    var index = SdImportLatency.indexObservations();
    require(
        image != null
            && image.publication() == publication
            && image.proofGeneration() > 0
            && index != null,
        "capture active verified image and index handles");
    require(
        Arrays.stream(image.getClass().getDeclaredFields())
            .filter(field -> !java.lang.reflect.Modifier.isStatic(field.getModifiers()))
            .allMatch(
                field ->
                    field.getType() == SdImportLatency.Publication.class
                        || field.getType() == long.class
                        || field.getType() == boolean.class),
        "view/index handle owns a private proof reference");
    index.read(photo);
    return new HeldProof(publication, image, index);
  }

  private static void rejectLateProof(HeldProof stale, Context logging) throws Exception {
    long now = SystemClock.elapsedRealtimeNanos();
    stale.index.applied();
    SdImportLatency.frameObserved(stale.image, now, now);
    var active = intake(report(logging));
    require(
        active.getLong("applied_ns") == 0 && active.getLong("frame_ns") == 0,
        "retired proof changed the new same-photo attempt");
  }

  static Map<String, String> fixtureArchive(byte[] raw) throws Exception {
    return DiagnosticExportChecks.unzip(
        DiagnosticExport.archive(Map.of(SdImportLatency.FILE, raw)));
  }

  private static void deleteTree(Path root) throws Exception {
    try (var paths = Files.walk(root)) {
      for (Path path :
          paths.sorted(Comparator.reverseOrder()).collect(java.util.stream.Collectors.toList()))
        Files.deleteIfExists(path);
    }
  }

  static void require(boolean condition, String description) {
    if (!condition) {
      android.util.Log.e("LoupeSdLatencyFixture", description);
      throw new AssertionError(description);
    }
  }
}
