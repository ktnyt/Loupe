package jp.nano.rawgallery;

import android.Manifest;
import android.app.Instrumentation;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import androidx.appcompat.app.AlertDialog;
import java.lang.reflect.Field;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import jp.nano.rawgallery.camera.CameraDifferentialService;
import jp.nano.rawgallery.camera.CameraImportGate;
import jp.nano.rawgallery.camera.MountedCameraCard;
import jp.nano.rawgallery.camera.SdSourceRegistrations;
import org.json.JSONObject;

/**
 * Normal confirmation/submission with an unavailable test source and a controlled permission
 * result.
 */
final class SdLatencyActivityFixture {
  private static final String SOURCE_REJECTION = "接続したSDカードのDCIMフォルダを選んでください。";
  private static final String DESTINATION_REJECTION = "保存先が変わりました。取り込み元と保存先を確認してください。";

  static void run(Instrumentation test, Context app, String secondary, Callable<JSONObject> read)
      throws Exception {
    require(
        !android.provider.MediaStore.getExternalVolumeNames(app).contains("0d43-e001"),
        "rejection control must not identify a mounted volume");
    CameraImportActivity activity =
        (CameraImportActivity)
            test.startActivitySync(
                new Intent(app, CameraImportActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    try {
      CameraImportActivity original = activity;
      prepareProbe(test, original);
      var choice = request(original);
      TagDetailChecks.ui(test, () -> original.confirmSdKinds(choice, "合成入力"));
      test.waitForIdleSync();
      TagDetailChecks.ui(
          test,
          () -> {
            var button =
                ((AlertDialog) field(original, "sdConfirmation"))
                    .getButton(DialogInterface.BUTTON_POSITIVE);
            require(
                button.isEnabled() && button.performClick(), "click actual format confirmation");
          });
      JSONObject rejected = await(read, -1, "REJECTED");
      verifySubmission(test, original, rejected, SOURCE_REJECTION);
      var empty = SdImportLatency.indexObservations();
      require(empty != null, "submitted source fixture did not have a current recorder");
      empty.applied(0, true, false);
      var initiallyKnown =
          read.call().getJSONObject("catalog").getJSONArray("applies").getJSONObject(0);
      require(
          "COMPLETE".equals(initiallyKnown.getString("destination_coverage"))
              && initiallyKnown.getInt("destination_rows") == 0,
          "checked destination was not available before any publication");

      // Seed exactly the state held while request 406 waits. The OS permission dialog is not
      // shown: the test APK already has the permissions needed to resume this boundary.
      var pending =
          SdImportLatency.accept(
              SdImportLatency.input(), SdImportLatency.Action.FORMAT_CONFIRMATION);
      require(pending != null, "accepted pending permission attempt");
      long id = read.call().getLong("attempt");
      TagDetailChecks.ui(test, () -> setPending(original, request(original).withLatency(pending)));
      var monitor = test.addMonitor(CameraImportActivity.class.getName(), null, false);
      try {
        TagDetailChecks.ui(test, original::recreate);
        var recreated = test.waitForMonitorWithTimeout(monitor, 10000);
        require(
            recreated instanceof CameraImportActivity && recreated != original,
            "real activity recreation");
        activity = (CameraImportActivity) recreated;
      } finally {
        test.removeMonitor(monitor);
      }
      CameraImportActivity recreated = activity;
      test.waitForIdleSync();
      TagDetailChecks.ui(
          test,
          () -> {
            var restored = (CameraImportActivity.SdStart) field(recreated, "pendingSdStart");
            require(
                restored != null
                    && restored.latency() == pending
                    && Boolean.TRUE.equals(field(recreated, "pendingSdPermission")),
                "pending request lost its opaque latency attempt");
          });
      require(
          read.call().getLong("attempt") == id && "OPEN".equals(read.call().getString("end")),
          "configuration recreation cancelled the pending attempt");
      prepareProbe(test, recreated);
      String saved = PhotoStorage.selected(app);
      String changed = saved.equalsIgnoreCase(secondary) ? PhotoStorage.PRIMARY : secondary;
      var beforeService = new AtomicReference<SdImportLatency.IndexObservations>();
      CameraImportActivity.SdSubmission realSubmission = recreated.sdSubmission;
      try {
        TagDetailChecks.ui(
            test,
            () -> {
              recreated.sdSubmission =
                  (start, registrationOnly, confirmation) -> {
                    var load = SdImportLatency.indexObservations();
                    require(
                        load != null && saved.equals(start.destination()), "wrong queued target");
                    var oldRow =
                        ContentUris.withAppendedId(MediaStore.Files.getContentUri(saved), 912001);
                    load.read(new PhotoRepository.Photo(oldRow, "SYNTHETIC.JPG", "", 0, 0, 0));
                    beforeService.set(load);
                    require(
                        PhotoStorage.select(app, changed),
                        "switch owned fixture storage preference");
                    realSubmission.submit(start, registrationOnly, confirmation);
                  };
              recreated.onRequestPermissionsResult(
                  406,
                  new String[] {
                    Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.ACCESS_MEDIA_LOCATION
                  },
                  new int[] {PackageManager.PERMISSION_GRANTED, PackageManager.PERMISSION_GRANTED});
            });
        JSONObject resumed = await(read, id, "REJECTED");
        verifySubmission(test, recreated, resumed, DESTINATION_REJECTION);
        var load = beforeService.get();
        require(load != null, "fixture did not submit through the real service");
        load.applied(1, true, false);
        var invalidated =
            read.call().getJSONObject("catalog").getJSONArray("applies").getJSONObject(0);
        require(
            invalidated.getInt("rows") == 1
                && "UNKNOWN".equals(invalidated.getString("destination_coverage"))
                && invalidated.getInt("destination_rows") == 0,
            "service-observed target replacement retained the old destination scope");
      } finally {
        TagDetailChecks.ui(
            test,
            () -> {
              recreated.sdSubmission = realSubmission;
              require(PhotoStorage.select(app, saved), "restore fixture storage preference");
            });
      }

      var cancelled =
          SdImportLatency.accept(
              SdImportLatency.input(), SdImportLatency.Action.FORMAT_CONFIRMATION);
      require(cancelled != null, "accepted cancellation fixture");
      id = read.call().getLong("attempt");
      TagDetailChecks.ui(
          test,
          () -> {
            setPending(recreated, request(recreated).withLatency(cancelled));
            recreated.finish();
          });
      await(read, id, "CANCELLED");
      checkLateWorkerScopes(test, app, secondary, read);
    } finally {
      CameraImportActivity closing = activity;
      TagDetailChecks.ui(test, closing::finish);
      test.waitForIdleSync();
    }
  }

  private static void checkLateWorkerScopes(
      Instrumentation test, Context app, String secondary, Callable<JSONObject> read)
      throws Exception {
    String names = "sd-worker-target-fixture-" + UUID.randomUUID();
    var selectedA = app.getSharedPreferences(names + "-a", Context.MODE_PRIVATE);
    var selectedB = app.getSharedPreferences(names + "-b", Context.MODE_PRIVATE);
    var attach = ContextWrapper.class.getDeclaredMethod("attachBaseContext", Context.class);
    var run =
        CameraDifferentialService.class.getDeclaredMethod(
            "runOwnedRequest",
            Intent.class,
            CameraDifferentialService.SdConfirmation.class,
            boolean.class,
            boolean.class,
            String.class,
            String.class,
            long.class,
            CameraImportGate.Admission.class);
    attach.setAccessible(true);
    run.setAccessible(true);
    try {
      require(
          PhotoStorage.select(workerPreferences(app, () -> selectedA), PhotoStorage.PRIMARY),
          "seed queued worker destination");
      require(
          PhotoStorage.select(workerPreferences(app, () -> selectedB), secondary),
          "seed changed worker destination");
      // Registration-only takes the real picked worker path before any source I/O.
      var request =
          new Intent()
              .setData(
                  DocumentsContract.buildTreeDocumentUri(
                      "com.android.externalstorage.documents", "0D43-E001:DCIM"))
              .putExtra("sd_picked_tree", true)
              .putExtra("sd_register_only", true);
      for (boolean replaceAttempt : new boolean[] {false, true}) {
        var owned = SdImportLatencyChecks.begin();
        SdImportLatency.expectedDestination(owned, PhotoStorage.PRIMARY);
        long ownedId = read.call().getLong("attempt");
        var uri =
            ContentUris.withAppendedId(
                MediaStore.Files.getContentUri(PhotoStorage.PRIMARY), 912002);
        var row = new PhotoRepository.Photo(uri, "SYNTHETIC.JPG", "", 0, 0, 0);
        var held = SdImportLatency.indexObservations();
        require(held != null, "late worker fixture has no recorder");
        held.read(row);

        var reads = new AtomicInteger();
        Context controlled =
            workerPreferences(
                app,
                () -> {
                  int number = reads.incrementAndGet();
                  if (number == 2 && replaceAttempt) {
                    var replacement = SdImportLatencyChecks.begin();
                    SdImportLatency.expectedDestination(replacement, PhotoStorage.PRIMARY);
                  }
                  return number == 1 ? selectedA : selectedB;
                });
        var worker = new CameraDifferentialService();
        attach.invoke(worker, controlled);
        var response = new AtomicReference<String>();
        var confirmation =
            new CameraDifferentialService.SdConfirmation(
                owned, (ignored, failure) -> response.set(failure));
        try (var admission = CameraImportGate.tryAdmit()) {
          require(admission != null, "late worker fixture requires admission");
          CameraImportGate.lock.lock();
          try {
            run.invoke(
                worker,
                request,
                confirmation,
                false,
                true,
                PhotoStorage.PRIMARY,
                null,
                MountedCameraCard.detachGeneration(),
                admission);
          } finally {
            CameraImportGate.lock.unlock();
          }
        }
        test.waitForIdleSync();
        require(
            reads.get() == 2 && DESTINATION_REJECTION.equals(response.get()),
            "worker did not reject at its second destination read");
        if (replaceAttempt) {
          var current = SdImportLatency.indexObservations();
          require(current != null, "replacement attempt has no recorder");
          current.read(row);
          current.applied(1, true, false);
        } else held.applied(1, true, false);
        var result = read.call();
        var applied = result.getJSONObject("catalog").getJSONArray("applies").getJSONObject(0);
        require(
            (replaceAttempt
                    ? result.getLong("attempt") != ownedId
                    : result.getLong("attempt") == ownedId)
                && (replaceAttempt ? "OPEN" : "REJECTED").equals(result.getString("end"))
                && (replaceAttempt ? "COMPLETE" : "UNKNOWN")
                    .equals(applied.getString("destination_coverage"))
                && applied.getInt("destination_rows") == (replaceAttempt ? 1 : 0),
            "late worker mismatch did not invalidate only its own attempt");
      }
    } finally {
      app.deleteSharedPreferences(names + "-a");
      app.deleteSharedPreferences(names + "-b");
    }
  }

  private static Context workerPreferences(Context app, Supplier<SharedPreferences> prefs) {
    return new ContextWrapper(app) {
      @Override
      public SharedPreferences getSharedPreferences(String name, int mode) {
        return prefs.get();
      }

      @Override
      public ContentResolver getContentResolver() {
        throw new AssertionError("mismatched late fixture reached source access");
      }
    };
  }

  private static CameraImportActivity.SdStart request(CameraImportActivity activity) {
    return new CameraImportActivity.SdStart(
        DocumentsContract.buildTreeDocumentUri(
            "com.android.externalstorage.documents", "0D43-E001:DCIM"),
        null,
        PhotoStorage.selected(activity),
        "JPEG",
        MountedCameraCard.detachGeneration(),
        true,
        SdSourceRegistrations.latest(activity));
  }

  private static void prepareProbe(Instrumentation test, CameraImportActivity activity) {
    TagDetailChecks.ui(
        test,
        () ->
            activity.sdSourceProbe =
                (request, cancellation) ->
                    new CameraImportActivity.SdLocation("0d43-e001", "合成入力"));
  }

  private static void verifySubmission(
      Instrumentation test,
      CameraImportActivity activity,
      JSONObject result,
      String expectedRejection)
      throws Exception {
    require(
        "FORMAT_CONFIRMATION".equals(result.getString("action"))
            && result.getLong("source_verified_ns") > 0
            && result.getLong("submitted_ns") >= result.getLong("source_verified_ns")
            && result.getLong("claimed_ns") == 0,
        "format confirmation did not reach real service rejection");
    // The real service replies before it claims/copies anything.
    long until = SystemClock.uptimeMillis() + 5000;
    while (SystemClock.uptimeMillis() < until) {
      boolean[] replied = {false};
      TagDetailChecks.ui(
          test, () -> replied[0] = expectedRejection.equals(field(activity, "connectionFailure")));
      if (replied[0]) return;
      SystemClock.sleep(30);
    }
    throw new AssertionError("real service rejection reply did not arrive");
  }

  private static JSONObject await(Callable<JSONObject> read, long id, String end) throws Exception {
    long until = SystemClock.uptimeMillis() + 8000;
    while (SystemClock.uptimeMillis() < until) {
      JSONObject state = read.call();
      if (state != null
          && (id < 0 || state.getLong("attempt") == id)
          && end.equals(state.getString("end"))) return state;
      SystemClock.sleep(30);
    }
    throw new AssertionError("SD Activity fixture did not reach " + end);
  }

  private static Object field(CameraImportActivity activity, String name) {
    try {
      Field field = CameraImportActivity.class.getDeclaredField(name);
      field.setAccessible(true);
      return field.get(activity);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError("camera fixture field " + name, failure);
    }
  }

  private static void setPending(
      CameraImportActivity activity, CameraImportActivity.SdStart request) {
    try {
      Field start = CameraImportActivity.class.getDeclaredField("pendingSdStart");
      Field permission = CameraImportActivity.class.getDeclaredField("pendingSdPermission");
      start.setAccessible(true);
      permission.setAccessible(true);
      start.set(activity, request);
      permission.setBoolean(activity, true);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError("camera permission fixture", failure);
    }
  }

  private static void require(boolean condition, String description) {
    if (!condition) {
      android.util.Log.e("LoupeSdLatencyFixture", description);
      throw new AssertionError(description);
    }
  }
}
