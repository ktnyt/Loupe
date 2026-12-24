package jp.nano.rawgallery;

import android.Manifest;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.File;
import java.io.FileOutputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import jp.nano.rawgallery.camera.CameraDocumentSourceChecks;
import jp.nano.rawgallery.camera.ImportProgress;
import jp.nano.rawgallery.camera.MountedCameraCard;
import jp.nano.rawgallery.camera.SdManualFormats;
import jp.nano.rawgallery.camera.SdSourceRegistrations;

/**
 * Captures the actual confirmation for already validated synthetic cards. No source or service is
 * opened.
 */
final class CameraDualSlotUiChecks {
  static final String MODE = "camera-pilot-dual-slot-ui";
  private static final List<String> ISOLATED_PACKAGES =
      List.of("jp.nano.rawgallery.sd162", "jp.nano.rawgallery.sd166");
  private static final String SOURCE_ID = "166A-0001";
  private static final String TARGET_ID = "166B-0002";
  private static final String TITLE = "SDカードから取り込む";
  private static final String VIDEO = "動画";
  private static final String CONFIRM = "取り込む";
  private static final String PHOTO_ROUTE = "写真は内部ストレージに取り込んだあと、保存先へ転送します。";
  private static final String VIDEO_ROUTE = "動画は保存先へ直接書き込みます。";
  private static final String CANCEL = "キャンセル";
  private static final String SOURCE_LABEL = "取り込み元　USBストレージ（" + SOURCE_ID + "）";
  private static final String TARGET_LABEL = "保存先　USBストレージ（" + TARGET_ID + "）";
  private static final String LONG_SOURCE = "取り込み元　旅行とカメラの写真を保存した長い名前のUSBストレージ（" + SOURCE_ID + "）";
  private static final String LONG_TARGET = "保存先　家族の写真を整理する長い名前のUSBストレージ（" + TARGET_ID + "）";
  private static final Uri TREE =
      DocumentsContract.buildTreeDocumentUri(
          "com.android.externalstorage.documents", SOURCE_ID + ":DCIM");

  private record Scenario(
      String kind,
      String capture,
      boolean jpeg,
      boolean raw,
      boolean video,
      String toggle,
      boolean enabledAfterToggle) {}

  static String run(Instrumentation test, int width, float font) throws Exception {
    var context = test.getTargetContext();
    require(
        ISOLATED_PACKAGES.contains(context.getPackageName()),
        "Dual-slot UI capture requires the isolated APK");
    require(
        "ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE),
        "Dual-slot UI capture requires an Android emulator");
    require(
        (width == 400 && font == 1f) || (width == 320 && font == 1.3f),
        "Use the 400dp/1.0 or 320dp/1.3 capture profile");

    var importSettings = context.getSharedPreferences("camera_import", 0);
    var settings = context.getSharedPreferences("settings", 0);
    var originalImportSettings = new HashMap<>(importSettings.getAll());
    var originalSettings = new HashMap<>(settings.getAll());
    File directory = new File(context.getCacheDir(), "camera-dual-slot-checks");
    require(
        directory.isDirectory() || directory.mkdirs(), "Create dual-slot capture cache directory");

    var progress = ImportProgress.INSTANCE;
    require(!progress.getActive(), "Import is idle before opening the fixture");
    AtomicBoolean started = new AtomicBoolean();
    Runnable observeProgress =
        () -> {
          if (progress.getActive()) started.set(true);
        };
    progress.addListener(observeProgress);
    CameraImportActivity activity = null;
    try {
      activity =
          (CameraImportActivity)
              test.startActivitySync(
                  new Intent(context, CameraImportActivity.class)
                      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      assertProfile(test, activity, width, font);
      UiAutomation automation = test.getUiAutomation();
      for (var scenario :
          List.of(
              new Scenario(null, "default", true, true, false, VIDEO, true),
              new Scenario("JPEG", "jpeg-only", true, false, false, "JPEG", false),
              new Scenario("RAW", "raw-only", false, true, false, "RAW", false),
              new Scenario("VIDEO", "video-only", false, false, true, VIDEO, false),
              new Scenario("JPEG,RAW,VIDEO", "mixed", true, true, true, VIDEO, true),
              new Scenario("JPEG", "long-labels", true, false, false, "JPEG", false))) {
        capture(test, automation, activity, directory, width, font, scenario);
        require(!started.get() && !progress.getActive(), "Cancel never starts import progress");
      }
      require(
          originalImportSettings.equals(importSettings.getAll())
              && originalSettings.equals(settings.getAll()),
          "Showing, changing format selection and cancelling leave preferences unchanged");
      assertRememberedFormats(test, automation, activity, directory, width, font);
    } finally {
      if (activity != null) {
        CameraImportActivity close = activity;
        test.runOnMainSync(close::finish);
        test.waitForIdleSync();
      }
      progress.removeListener(observeProgress);
    }
    require(
        !started.get() && !progress.getActive(), "Closing the capture screen leaves import idle");
    return "PASS dual-slot import UI at "
        + width
        + "dp/"
        + font
        + ": same-name cards with distinct IDs,"
        + " default JPEG/RAW, single and mixed formats, 48dp targets,"
        + " cancellation and remembered selections for synthetic cards. "
        + directory.getAbsolutePath();
  }

  private static void assertRememberedFormats(
      Instrumentation test,
      UiAutomation automation,
      CameraImportActivity screen,
      File directory,
      int width,
      float font)
      throws Exception {
    String photoPermission =
        Build.VERSION.SDK_INT >= 33
            ? Manifest.permission.READ_MEDIA_IMAGES
            : Manifest.permission.READ_EXTERNAL_STORAGE;
    for (String permission : List.of(photoPermission, Manifest.permission.ACCESS_MEDIA_LOCATION)) {
      if (screen.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED)
        automation.grantRuntimePermission(screen.getPackageName(), permission);
    }
    var preferences = screen.getSharedPreferences("camera_import", 0);
    var before = new HashMap<>(preferences.getAll());
    var storage = screen.getSharedPreferences("settings", 0);
    String originalDestination = storage.getString("photo_volume", null);
    String destination = TARGET_ID.toLowerCase(Locale.ROOT);
    String changedDestination = "166b-0003";
    var otherCard = DocumentsContract.buildTreeDocumentUri(TREE.getAuthority(), "166A-0002:DCIM");
    var otherFolder =
        DocumentsContract.buildTreeDocumentUri(TREE.getAuthority(), SOURCE_ID + ":DCIM/Subfolder");
    var submitted = new AtomicReference<CameraImportActivity.SdStart>();
    CameraImportActivity.SdSourceProbe realProbe = screen.sdSourceProbe;
    CameraImportActivity.SdSubmission realSubmission = screen.sdSubmission;
    try {
      require(PhotoStorage.select(screen, destination), "Select the fixture destination");
      require(
          SdManualFormats.saved(screen, TREE, destination) == null,
          "Fixture pair starts without saved formats");
      TagDetailChecks.ui(
          test,
          () -> {
            screen.sdSourceProbe =
                (request, stop) ->
                    new CameraImportActivity.SdLocation(
                        SdSourceRegistrations.volumeUuid(request.tree()),
                        SOURCE_LABEL + "\n" + TARGET_LABEL);
            screen.sdSubmission =
                (request, registrationOnly, confirmation) -> {
                  require(
                      !registrationOnly && submitted.compareAndSet(null, request),
                      "One manual import submission");
                  CameraDocumentSourceChecks.acknowledgeSdUiFixture(confirmation);
                };
          });
      var initial = pickedRequest(screen, TREE, destination);
      showReview(test, automation, screen, initial, CameraImportActivity.SdStartMode.MANUAL);
      dismissReview(test, automation);
      require(
          submitted.get() == null && SdManualFormats.saved(screen, TREE, destination) == null,
          "Cancelling the first format review neither submits nor saves");

      var review =
          showReview(test, automation, screen, initial, CameraImportActivity.SdStartMode.MANUAL);
      require(
          hasText(review, "JPEG").isChecked()
              && hasText(review, "RAW").isChecked()
              && !hasText(review, VIDEO).isChecked(),
          "Default to JPEG and RAW without video");
      click(hasText(review, "JPEG"));
      review =
          awaitWindow(
              automation,
              window -> hasText(window, "JPEG") != null && !hasText(window, "JPEG").isChecked());
      click(hasText(review, CONFIRM));
      var first = awaitSubmission(test, submitted);
      require(
          first.rememberFormats() && "RAW".equals(first.kinds()),
          "First confirmation submits the chosen RAW format");
      require(
          SdManualFormats.saved(screen, TREE, destination) == null,
          "UI submission alone does not persist formats");
      SdManualFormats.remember(screen, first.tree(), first.destination(), first.kinds());

      var repeat = pickedRequest(screen, TREE, destination);
      review =
          showReview(test, automation, screen, repeat, CameraImportActivity.SdStartMode.MANUAL);
      require(
          !hasText(review, "JPEG").isChecked()
              && hasText(review, "RAW").isChecked()
              && !hasText(review, VIDEO).isChecked(),
          "A picker asks again and preserves the existing RAW-only preference");
      dismissReview(test, automation);
      require(submitted.get() == null, "A remembered format does not approve a new registration");

      showReview(test, automation, screen, repeat, CameraImportActivity.SdStartMode.ATTACH);
      dismissReview(test, automation);
      require(
          submitted.get() == null,
          "Selecting a folder after USB attach still requires a positive import action");

      review =
          showReview(
              test, automation, screen, repeat, CameraImportActivity.SdStartMode.REVIEW_FORMATS);
      require(
          !hasText(review, "JPEG").isChecked()
              && hasText(review, "RAW").isChecked()
              && !hasText(review, VIDEO).isChecked(),
          "Explicit format review starts with saved RAW");
      saveCapture(
          automation, directory, "camera-dual-slot-" + width + "-" + font + "-saved-format-review");
      dismissReview(test, automation);
      require(
          submitted.get() == null && "RAW".equals(SdManualFormats.saved(screen, TREE, destination)),
          "Cancelling explicit review keeps the saved selection");
      review =
          showReview(
              test, automation, screen, repeat, CameraImportActivity.SdStartMode.REVIEW_FORMATS);
      click(hasText(review, VIDEO));
      review =
          awaitWindow(
              automation,
              window -> hasText(window, VIDEO) != null && hasText(window, VIDEO).isChecked());
      click(hasText(review, CONFIRM));
      var mixed = awaitSubmission(test, submitted);
      require(
          mixed.rememberFormats()
              && "RAW,VIDEO".equals(mixed.kinds())
              && "RAW".equals(SdManualFormats.saved(screen, TREE, destination)),
          "Mixed confirmation submits RAW and video and defers saving to the service");
      SdManualFormats.remember(screen, mixed.tree(), mixed.destination(), mixed.kinds());

      review =
          showReview(
              test, automation, screen, repeat, CameraImportActivity.SdStartMode.REVIEW_FORMATS);
      require(
          !hasText(review, "JPEG").isChecked()
              && hasText(review, "RAW").isChecked()
              && hasText(review, VIDEO).isChecked(),
          "Explicit format review starts with the stored mixed selection");
      click(hasText(review, "RAW"));
      review =
          awaitWindow(
              automation,
              window -> hasText(window, "RAW") != null && !hasText(window, "RAW").isChecked());
      click(hasText(review, CONFIRM));
      var videoOnly = awaitSubmission(test, submitted);
      require(
          videoOnly.rememberFormats() && "VIDEO".equals(videoOnly.kinds()),
          "Explicit format review submits video as the only selected format");
      SdManualFormats.remember(
          screen, videoOnly.tree(), videoOnly.destination(), videoOnly.kinds());
      review =
          showReview(
              test, automation, screen, repeat, CameraImportActivity.SdStartMode.REVIEW_FORMATS);
      require(
          !hasText(review, "JPEG").isChecked()
              && !hasText(review, "RAW").isChecked()
              && hasText(review, VIDEO).isChecked()
              && hasText(review, CONFIRM).isEnabled(),
          "Video-only confirmation reopens with just video and is actionable");
      dismissReview(test, automation);

      for (Uri tree : List.of(otherCard, otherFolder)) {
        showReview(
            test,
            automation,
            screen,
            pickedRequest(screen, tree, destination),
            CameraImportActivity.SdStartMode.MANUAL);
        dismissReview(test, automation);
      }
      require(PhotoStorage.select(screen, changedDestination), "Switch the fixture destination");
      showReview(
          test,
          automation,
          screen,
          pickedRequest(screen, TREE, changedDestination),
          CameraImportActivity.SdStartMode.MANUAL);
      dismissReview(test, automation);
      require(
          submitted.get() == null,
          "Other cards, folders and destinations require a separate confirmation");
    } finally {
      TagDetailChecks.ui(
          test,
          () -> {
            screen.sdSourceProbe = realProbe;
            screen.sdSubmission = realSubmission;
          });
      var restore = preferences.edit();
      for (var entry : preferences.getAll().entrySet()) {
        var original = before.get(entry.getKey());
        if (!before.containsKey(entry.getKey())) restore.remove(entry.getKey());
        else if (!Objects.equals(original, entry.getValue()) && original instanceof String value)
          restore.putString(entry.getKey(), value);
      }
      boolean formatsRestored = restore.commit();
      boolean destinationRestored =
          storage.edit().putString("photo_volume", originalDestination).commit();
      require(
          formatsRestored && before.equals(preferences.getAll()),
          "Restore format preferences after the fixture");
      require(destinationRestored, "Restore the original destination");
    }
  }

  private static CameraImportActivity.SdStart pickedRequest(
      CameraImportActivity screen, Uri tree, String destination) {
    return new CameraImportActivity.SdStart(
        tree,
        destination,
        destination,
        "JPEG,RAW",
        MountedCameraCard.detachGeneration(),
        true,
        screen.getSharedPreferences("camera_import", 0).getString("sd_tree_uri", null));
  }

  private static AccessibilityNodeInfo showReview(
      Instrumentation test,
      UiAutomation automation,
      CameraImportActivity screen,
      CameraImportActivity.SdStart request,
      CameraImportActivity.SdStartMode mode) {
    TagDetailChecks.ui(test, () -> screen.confirmSdSource(request, false, mode));
    return awaitWindow(
        automation,
        window ->
            hasText(window, TITLE) != null
                && hasText(window, "JPEG") != null
                && hasText(window, "RAW") != null
                && hasText(window, VIDEO) != null
                && hasText(window, CANCEL) != null);
  }

  private static void dismissReview(Instrumentation test, UiAutomation automation) {
    click(hasText(automation.getRootInActiveWindow(), CANCEL));
    awaitWindow(
        automation, window -> hasText(window, CONFIRM) == null && hasText(window, "取り込み") != null);
    test.waitForIdleSync();
  }

  private static CameraImportActivity.SdStart awaitSubmission(
      Instrumentation test, AtomicReference<CameraImportActivity.SdStart> submitted) {
    long deadline = SystemClock.uptimeMillis() + 6000;
    do {
      test.waitForIdleSync();
      var request = submitted.getAndSet(null);
      if (request != null) {
        test.waitForIdleSync();
        return request;
      }
      SystemClock.sleep(50);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("Verified SD request did not reach the submission seam");
  }

  private static void assertProfile(
      Instrumentation test, CameraImportActivity activity, int width, float font) throws Exception {
    var decor = activity.getWindow().getDecorView();
    ConsistencyLayoutChecks.frame(test, decor);
    TagDetailChecks.ui(
        test,
        () -> {
          var configuration = activity.getResources().getConfiguration();
          require(
              configuration.screenWidthDp == width && configuration.fontScale == font,
              "The activity uses the requested capture configuration");
          require(
              Math.abs(decor.getWidth() - GalleryUi.dp(activity, width)) <= 1,
              "The composed activity window has the requested width");
        });
  }

  private static void capture(
      Instrumentation test,
      UiAutomation automation,
      CameraImportActivity activity,
      File directory,
      int width,
      float font,
      Scenario scenario)
      throws Exception {
    boolean longLabels = "long-labels".equals(scenario.capture());
    String sourceLabel = longLabels ? LONG_SOURCE : SOURCE_LABEL;
    String targetLabel = longLabels ? LONG_TARGET : TARGET_LABEL;
    boolean autoEnabled =
        activity.getSharedPreferences("camera_import", 0).getBoolean("sd_auto", false);
    TagDetailChecks.ui(
        test,
        () -> {
          String target = TARGET_ID.toLowerCase(Locale.ROOT);
          var request =
              new CameraImportActivity.SdStart(
                  TREE,
                  target,
                  target,
                  scenario.kind(),
                  jp.nano.rawgallery.camera.MountedCameraCard.detachGeneration(),
                  true,
                  activity.getSharedPreferences("camera_import", 0).getString("sd_tree_uri", null));
          activity.confirmSdKinds(request, sourceLabel + "\n" + targetLabel);
        });
    AccessibilityNodeInfo root =
        awaitWindow(
            automation,
            window ->
                hasText(window, TITLE) != null
                    && hasText(window, CANCEL) != null
                    && hasText(window, CONFIRM) != null);
    Rect safe = PhotoStorageChecks.availableDisplay(activity);
    int minimum = GalleryUi.dp(activity, 48);
    var jpeg = assertTarget(root, "JPEG", minimum, safe);
    var raw = assertTarget(root, "RAW", minimum, safe);
    var video = assertTarget(root, VIDEO, minimum, safe);
    var confirm = assertTarget(root, CONFIRM, minimum, safe);
    assertTarget(root, CANCEL, minimum, safe);
    require(
        jpeg.isCheckable() && jpeg.isEnabled() && jpeg.isChecked() == scenario.jpeg(),
        "Default JPEG selection");
    require(
        raw.isCheckable() && raw.isEnabled() && raw.isChecked() == scenario.raw(),
        "Default RAW selection");
    require(
        video.isCheckable() && video.isEnabled() && video.isChecked() == scenario.video(),
        "Default video selection");
    require(
        confirm.isEnabled() == (scenario.jpeg() || scenario.raw() || scenario.video()),
        "Confirm enabled whenever at least one format is selected");
    require(
        (hasText(root, PHOTO_ROUTE) != null) == (scenario.jpeg() || scenario.raw()),
        "External save explains staged photo transfer while a photo format is selected");
    require(
        (hasText(root, VIDEO_ROUTE) != null) == scenario.video(),
        "External save explains direct video storage while video is selected");
    var labels =
        find(
            root,
            node ->
                node.getText() != null
                    && node.getText().toString().contains(sourceLabel)
                    && node.getText().toString().contains(targetLabel));
    require(labels != null, "Source and destination name the correct distinct card IDs");
    Rect labelBounds = new Rect();
    labels.getBoundsInScreen(labelBounds);
    require(safe.contains(labelBounds), "Source and destination labels fit inside system insets");
    require(
        labels.getText().toString().contains("カード接続時の自動取り込みに使います") == autoEnabled,
        "confirmation explains the auto-import effect only when it can occur");
    saveCapture(
        automation, directory, "camera-dual-slot-" + width + "-" + font + "-" + scenario.capture());

    // Exercise a safe edit of the native selection, then cancel without invoking the import button.
    var toggled = hasText(root, scenario.toggle());
    boolean selectedAfterClick = !toggled.isChecked();
    click(toggled);
    awaitWindow(
        automation,
        window -> {
          var box = hasText(window, scenario.toggle());
          var action = hasText(window, CONFIRM);
          return box != null
              && action != null
              && box.isChecked() == selectedAfterClick
              && action.isEnabled() == scenario.enabledAfterToggle()
              && (hasText(window, VIDEO_ROUTE) != null)
                  == (VIDEO.equals(scenario.toggle()) ? selectedAfterClick : scenario.video());
        });
    click(hasText(automation.getRootInActiveWindow(), CANCEL));
    awaitWindow(
        automation, window -> hasText(window, CONFIRM) == null && hasText(window, "取り込み") != null);
    test.waitForIdleSync();
  }

  private static AccessibilityNodeInfo assertTarget(
      AccessibilityNodeInfo root, String label, int minimum, Rect safe) {
    var node = hasText(root, label);
    require(node != null, "Visible accessibility control: " + label);
    var bounds = new Rect();
    node.getBoundsInScreen(bounds);
    require(
        bounds.width() >= minimum && bounds.height() >= minimum && safe.contains(bounds),
        "Unclipped 48dp target for " + label + ": " + bounds);
    require(
        !node.isEnabled() || node.isClickable(),
        "Enabled accessibility control can be activated: " + label);
    return node;
  }

  private static AccessibilityNodeInfo awaitWindow(
      UiAutomation automation, Predicate<AccessibilityNodeInfo> ready) {
    long deadline = SystemClock.uptimeMillis() + 6000;
    do {
      var root = automation.getRootInActiveWindow();
      if (root != null && ready.test(root)) return root;
      SystemClock.sleep(60);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("Expected dual-slot dialog or return to import screen");
  }

  private static AccessibilityNodeInfo hasText(AccessibilityNodeInfo root, String value) {
    return find(root, node -> node.getText() != null && value.contentEquals(node.getText()));
  }

  private static AccessibilityNodeInfo find(
      AccessibilityNodeInfo root, Predicate<AccessibilityNodeInfo> matches) {
    if (root == null) return null;
    if (root.isVisibleToUser() && matches.test(root)) return root;
    for (int i = 0; i < root.getChildCount(); i++) {
      var result = find(root.getChild(i), matches);
      if (result != null) return result;
    }
    return null;
  }

  private static void click(AccessibilityNodeInfo node) {
    require(
        node != null && node.isEnabled() && node.performAction(AccessibilityNodeInfo.ACTION_CLICK),
        "Click native format or cancel control");
  }

  private static void saveCapture(UiAutomation automation, File directory, String name)
      throws Exception {
    try {
      automation.waitForIdle(250, 2000);
    } catch (TimeoutException busyScreen) {
      // The import screen underneath the dialog may still report its background status reads.
    }
    require(
        hasText(automation.getRootInActiveWindow(), TITLE) != null,
        "Confirmation still owns the visible window");
    Bitmap bitmap = automation.takeScreenshot();
    require(bitmap != null, "Capture the full Android display");
    try (var output = new FileOutputStream(new File(directory, name + ".png"))) {
      require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output), "Write Android UI capture");
    } finally {
      bitmap.recycle();
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }
}
