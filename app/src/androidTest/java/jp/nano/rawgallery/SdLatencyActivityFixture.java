package jp.nano.rawgallery;

import android.Manifest;
import android.app.Instrumentation;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import androidx.appcompat.app.AlertDialog;
import java.lang.reflect.Field;
import java.util.concurrent.Callable;
import jp.nano.rawgallery.camera.MountedCameraCard;
import jp.nano.rawgallery.camera.SdSourceRegistrations;
import org.json.JSONObject;

/**
 * Normal confirmation/submission with an unavailable test source and a controlled permission
 * result.
 */
final class SdLatencyActivityFixture {
  private static final String SOURCE_REJECTION = "接続したSDカードのDCIMフォルダを選んでください。";

  static void run(Instrumentation test, Context app, Callable<JSONObject> read) throws Exception {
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
      verifySubmission(test, original, rejected, read);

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
      TagDetailChecks.ui(
          test,
          () ->
              recreated.onRequestPermissionsResult(
                  406,
                  new String[] {
                    Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.ACCESS_MEDIA_LOCATION
                  },
                  new int[] {
                    PackageManager.PERMISSION_GRANTED, PackageManager.PERMISSION_GRANTED
                  }));
      JSONObject resumed = await(read, id, "REJECTED");
      verifySubmission(test, recreated, resumed, read);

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
    } finally {
      CameraImportActivity closing = activity;
      TagDetailChecks.ui(test, closing::finish);
      test.waitForIdleSync();
    }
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
      Callable<JSONObject> read)
      throws Exception {
    require(
        "FORMAT_CONFIRMATION".equals(result.getString("action"))
            && result.getLong("source_verified_ns") > 0
            && result.getLong("submitted_ns") >= result.getLong("source_verified_ns")
            && result.getLong("claimed_ns") == 0,
        "format confirmation did not reach real service rejection");
    var load = SdImportLatency.indexObservations();
    require(load != null, "submitted source fixture did not have a current recorder");
    load.applied(0, true, false);
    var applied = read.call().getJSONObject("catalog").getJSONArray("applies").getJSONObject(0);
    require(
        "COMPLETE".equals(applied.getString("destination_coverage"))
            && applied.getInt("destination_rows") == 0,
        "checked destination was not available before any publication");
    // The real service replies with its missing-volume reason, before it claims/copies anything.
    long until = SystemClock.uptimeMillis() + 5000;
    while (SystemClock.uptimeMillis() < until) {
      boolean[] replied = {false};
      TagDetailChecks.ui(
          test, () -> replied[0] = SOURCE_REJECTION.equals(field(activity, "connectionFailure")));
      if (replied[0]) return;
      SystemClock.sleep(30);
    }
    throw new AssertionError("real service missing-volume reply did not arrive");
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
