package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.ContentUris;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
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
    var original = DiagnosticLog.currentRecorder();
    MainActivity activity = null;
    try {
      if (original != null)
        require(DiagnosticLog.stopRecording(logging, original), "stop original recorder");
      require(DiagnosticLog.startRecording(logging), "start fixture recorder");
      activity =
          (MainActivity)
              test.startActivitySync(
                  new Intent(app, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      GalleryScreenChecks.finishInitialIndex(test, activity);
      normal(test, activity, logging, secondary);
      rotate(logging);
      stage(test, activity, logging, secondary, false);
      stage(test, activity, logging, secondary, true);
      saturate(logging);
      boundsAndOptOut(logging);
      return "PASS SD import latency: MediaStore publish, gallery index and hardware frame, staged verification, >8 MiB rotation, saturation, bounded export and opt-out";
    } finally {
      MainActivity closing = activity;
      if (closing != null) TagDetailChecks.ui(test, closing::finish);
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
      var original = DiagnosticLog.currentRecorder();
      if (original != null)
        require(
            DiagnosticLog.stopRecording(logging, original), "stop original recorder before seed");
      require(DiagnosticLog.startRecording(logging), "start restart fixture recorder");
      var attempt = begin();
      var photo = SdImportLatency.intake(attempt, RESTART_ITEM, null, null, "fixture-epoch", 1);
      SdImportLatency.published(photo);
      SdImportLatency.verified(photo);
      SdImportLatency.end(attempt, SdImportLatency.End.COMPLETE, 1);
      long id = report(logging).getLong("attempt");
      waitDisk(logging, id, "COMPLETE");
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
              && persisted.getJSONArray("photos").length() == 1,
          "restart lost persisted observation");
      var old = new PhotoRepository.Photo(RESTART_ITEM, "fixture.jpg", "", 0, 0, 0);
      require(
          SdImportLatency.match(old) == null && SdImportLatency.indexObservations() == null,
          "restart inferred a lost publication association");
      return "PASS SD import latency restart: persisted ZIP report and no live photo association";
    } finally {
      app.deleteSharedPreferences(RESTART);
      deleteTree(root);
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

  private static SdImportLatency.Attempt begin() {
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
      showFolder(test, activity, fixture.path);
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
      require(
          before > 0 && intake(report(logging)).getLong("frame_ns") == 0,
          "publication without draw");
      verifyNonMatching(test, activity, logging, photo, secondary);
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
              new PhotoRepository.MediaRevision(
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
      Instrumentation test, MainActivity activity, Context logging, String secondary, boolean fail)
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
      try (var mover =
          new PhotoMove(
              fixture.isolatedContext(),
              ledger,
              history,
              new PhotoMoveStore(fixture.isolatedContext(), true),
              boundary -> {
                if (boundary != PhotoMove.Boundary.BEFORE_HISTORY_VERIFY) return;
                try {
                  Uri uri = Uri.parse(journal.next().target());
                  require(!fixture.row(uri).pending(), "actual staged target published");
                  frame[0] = draw(test, activity, logging, fixture.photo(uri), true);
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
              fixture.resolver::openInputStream,
              (uri, mode) ->
                  fail && provisional[0]
                      ? ParcelFileDescriptor.open(corrupt, ParcelFileDescriptor.MODE_READ_ONLY)
                      : fixture.resolver.openFileDescriptor(uri, mode))) {
        mover.prepareStaged(transfer, () -> true);
        try {
          require(
              mover.run(() -> false, batch -> {}).done() == 1 && !fail,
              "verified staged move result");
        } catch (PhotoMove.Failure failure) {
          if (!fail) throw failure;
          require(
              fixture.rows(PhotoStorage.PRIMARY).size() == 1, "failed verification removed intake");
        }
      } finally {
        Files.deleteIfExists(corrupt.toPath());
      }
      require(provisional[0], "staged PhotoMove did not reach post-publication verification");
      JSONObject captured = report(logging);
      JSONObject target = photo(captured).getJSONObject("destination");
      long observed = target.getLong("frame_ns");
      if (fail) {
        require(
            target.getLong("verified_ns") == 0 && observed == 0,
            "failed staged target was attributed");
      } else {
        require(
            target.getLong("verified_ns") >= observed
                && observed > 0
                && observed <= frame[0]
                && "DESTINATION".equals(photo(captured).getString("first_observed_origin"))
                && intake(captured).getLong("frame_ns") == 0,
            "verified destination did not keep early real frame");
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

  private static void showFolder(Instrumentation test, MainActivity activity, String folder)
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

  private static void call(MainActivity activity, String name, Class<?>[] types, Object... args) {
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

  private static JSONObject report(Context logging) throws Exception {
    String json = archive(logging).get(SdImportLatency.FILE);
    require(json != null, "retained SD ZIP entry");
    return new JSONObject(json);
  }

  private static JSONObject photo(JSONObject doc) throws Exception {
    return doc.getJSONArray("photos").getJSONObject(0);
  }

  private static JSONObject intake(JSONObject doc) throws Exception {
    return photo(doc).getJSONObject("intake");
  }

  private static Path retained(Context logging) {
    return new File(logging.getFilesDir(), "diagnostics/" + SdImportLatency.FILE).toPath();
  }

  private static JSONObject waitDisk(Context logging, long attempt, String end) throws Exception {
    Path file = retained(logging);
    long deadline = SystemClock.uptimeMillis() + 5000;
    do {
      synchronized (DiagnosticLog.FILES) {
        if (Files.isRegularFile(file)) {
          var data = new JSONObject(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
          if (data.getLong("attempt") == attempt && end.equals(data.getString("end"))) return data;
        }
      }
      SystemClock.sleep(20);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("retained attempt not written to disk");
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
        after.getLong("attempt") == attempt && intake(after).getLong("frame_ns") == first,
        "rotation lost retained photo or exact first frame");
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
    }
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
        !fixtureArchive("{bad".getBytes(StandardCharsets.UTF_8)).containsKey(SdImportLatency.FILE)
            && !fixtureArchive(new byte[32 * 1024 + 1]).containsKey(SdImportLatency.FILE),
        "corrupt or oversized file exported");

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
    require(
        !DiagnosticLog.stopRecording(logging, DiagnosticLog.currentRecorder()),
        "forced retention purge failure not detected");
    require(
        Files.exists(retained(logging)) && !archive(logging).containsKey(SdImportLatency.FILE),
        "failed purge escaped disabled export");
    Files.delete(blocker);
    Files.delete(tmp);
    require(DiagnosticLog.startRecording(logging), "re-enable after purge failure");
    require(
        !archive(logging).containsKey(SdImportLatency.FILE), "old consent resurrected retention");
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

  private static Map<String, String> fixtureArchive(byte[] raw) throws Exception {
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

  private static void require(boolean condition, String description) {
    if (!condition) throw new AssertionError(description);
  }
}
