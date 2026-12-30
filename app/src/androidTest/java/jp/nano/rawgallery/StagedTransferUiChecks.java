package jp.nano.rawgallery;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Composed UI evidence for distinct intake/transfer states on an isolated USB-free emulator. */
final class StagedTransferUiChecks {
  static final String MODE = "camera-pilot-staged-transfer-ui";

  static String run(Instrumentation test, int width, float font) throws Exception {
    var diagnostic = new android.os.Bundle();
    diagnostic.putInt("loupeStagedTransferUiPid", android.os.Process.myPid());
    test.sendStatus(0, diagnostic);
    var app = test.getTargetContext();
    require("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE), "Emulator only");
    require(app.getSystemService(UsbManager.class).getDeviceList().isEmpty(), "No USB devices");
    require((width == 400 || width == 320) && (font == 1f || font == 1.3f), "UI profile");
    verifySelectionIdentity();
    var previousConfiguration =
        new android.content.res.Configuration(app.getResources().getConfiguration());
    String previousSize = override(shell(test, "wm size"), "Override size: ");
    String previousDensity = override(shell(test, "wm density"), "Override density: ");
    File directory = new File(app.getCacheDir(), "staged-transfer-ui");
    require(directory.isDirectory() || directory.mkdirs(), "Capture directory");
    Activity activity = null;
    Activity storage = null;
    StringBuilder operations = new StringBuilder("viewport=" + width + "dp font=" + font + "\n");
    try {
      shell(test, "wm density 480");
      shell(test, "wm size " + width * 3 + "x2400");
      test.waitForIdleSync();
      activity =
          test.startActivitySync(
              new Intent(app, CameraImportActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      test.waitForIdleSync();
      Activity current = activity;
      StagedTransferStatusView[] view = new StagedTransferStatusView[1];
      test.runOnMainSync(
          () -> {
            View decor = current.getWindow().getDecorView();
            require(decor.getWidth() == width * 3, "Actual composed viewport width");
            require(current.getResources().getConfiguration().fontScale == font, "Font profile");
            view[0] = decor.findViewWithTag("staged-transfer-status");
            require(view[0] != null, "Transfer status is part of the import screen");
            require(view[0].getVisibility() == View.GONE, "No empty transfer card");
          });
      for (var state :
          List.of(
              state(3, 0, StagedTransferState.Phase.QUEUED),
              state(2, 1, StagedTransferState.Phase.TRANSFERRING),
              state(3, 0, StagedTransferState.Phase.WAITING_DESTINATION),
              state(3, 0, StagedTransferState.Phase.PERMISSION_NEEDED),
              state(2, 1, StagedTransferState.Phase.RETRY_WAIT),
              state(2, 1, StagedTransferState.Phase.PAUSED),
              state(0, 3, StagedTransferState.Phase.COMPLETE))) {
        test.runOnMainSync(
            () -> {
              view[0].render(state);
              TextView message = view[0].findViewWithTag("staged-transfer-message");
              require(state.message().contentEquals(message.getText()), "Distinct transfer status");
              require(
                  message.getAccessibilityLiveRegion() == View.ACCESSIBILITY_LIVE_REGION_POLITE,
                  "Accessible progress announcements");
              view[0].requestRectangleOnScreen(
                  new Rect(0, 0, view[0].getWidth(), view[0].getHeight()), true);
            });
        test.waitForIdleSync();
        ConsistencyLayoutChecks.frame(test, current.getWindow().getDecorView());
        test.runOnMainSync(
            () -> {
              Rect card = new Rect();
              require(view[0].getGlobalVisibleRect(card), "Transfer status is visible");
              require(card.left >= 0 && card.right <= width * 3, "No horizontal overflow");
              operations
                  .append("state=")
                  .append(state.phase())
                  .append(" visible=")
                  .append(card)
                  .append('\n');
              Button retry = view[0].findViewWithTag("staged-transfer-retry");
              Button pause = view[0].findViewWithTag("staged-transfer-pause");
              boolean active = state.phase() == StagedTransferState.Phase.TRANSFERRING;
              require(
                  (retry.getVisibility() == View.VISIBLE) == (state.pending() > 0 && !active),
                  "Retry appears only for pending inactive work");
              for (Button action : List.of(retry, pause)) {
                if (action.getVisibility() == View.VISIBLE) {
                  require(action.getHeight() >= GalleryUi.dp(current, 48), "48dp action height");
                  require(action.getWidth() <= view[0].getWidth(), "Action fits narrow screen");
                  operations
                      .append("action=")
                      .append(action.getText())
                      .append(" size=")
                      .append(action.getWidth())
                      .append('x')
                      .append(action.getHeight())
                      .append('\n');
                }
              }
              if (state.phase() == StagedTransferState.Phase.PERMISSION_NEEDED)
                require(
                    "USBアクセスを許可".contentEquals(retry.getText()), "Explicit USB permission action");
              if (state.phase() == StagedTransferState.Phase.PAUSED)
                require("転送を再開".contentEquals(retry.getText()), "Explicit resume action");
              if (state.phase() == StagedTransferState.Phase.QUEUED)
                require("転送を開始".contentEquals(retry.getText()), "Queued work has a start action");
            });
        CameraSdUsbReprobeChecks.capture(
            test,
            current.getWindow(),
            directory,
            width,
            font,
            state.phase().name().toLowerCase(java.util.Locale.ROOT));
      }
      test.runOnMainSync(current::finish);
      test.waitForIdleSync();
      activity =
          test.startActivitySync(
              new Intent(app, MainActivity.class)
                  .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
      test.waitForIdleSync();
      Activity library = activity;
      Rect link = new Rect();
      test.runOnMainSync(
          () -> {
            StagedTransferStatusView banner =
                library.getWindow().getDecorView().findViewWithTag("staged-transfer-banner");
            require(banner != null, "Library transfer link");
            Button open = banner.findViewWithTag("staged-transfer-open");
            for (var phase : StagedTransferState.Phase.values()) {
              boolean idle = phase == StagedTransferState.Phase.IDLE;
              var fixture = state(idle ? 0 : 3, 0, phase);
              assertCompactDescription(banner, open, fixture, fixture.message(), operations);
            }
            String unpunctuated = "外部ストレージへの転送を待っています";
            assertCompactDescription(
                banner,
                open,
                new StagedTransferState(3, 0, StagedTransferState.Phase.QUEUED, unpunctuated),
                unpunctuated + "。",
                operations);
            banner.render(state(3, 0, StagedTransferState.Phase.WAITING_DESTINATION));
          });
      ConsistencyLayoutChecks.frame(test, library.getWindow().getDecorView());
      test.runOnMainSync(
          () -> {
            View banner =
                library.getWindow().getDecorView().findViewWithTag("staged-transfer-banner");
            require(banner != null && banner.getGlobalVisibleRect(link), "Visible library link");
            View details = banner.findViewWithTag("staged-transfer-open");
            require(
                details.getHeight() >= GalleryUi.dp(library, 48), "Library action touch height");
            require(details.isFocusable(), "Library action stays focusable");
            require(
                details != null
                    && details.isShown()
                    && details.getAccessibilityLiveRegion()
                        == View.ACCESSIBILITY_LIVE_REGION_POLITE,
                "Visible library transfer status is a polite live region");
          });
      CameraSdUsbReprobeChecks.capture(
          test, library.getWindow(), directory, width, font, "library-link");
      var monitor = test.addMonitor(PhotoStorageActivity.class.getName(), null, false);
      try {
        long down = SystemClock.uptimeMillis();
        for (int action : new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
          MotionEvent event =
              MotionEvent.obtain(
                  down,
                  SystemClock.uptimeMillis(),
                  action,
                  link.exactCenterX(),
                  link.exactCenterY(),
                  0);
          try {
            test.sendPointerSync(event);
          } finally {
            event.recycle();
          }
        }
        storage = test.waitForMonitorWithTimeout(monitor, 5000);
        require(storage instanceof PhotoStorageActivity, "Library link opens transfer details");
      } finally {
        test.removeMonitor(monitor);
      }
      test.waitForIdleSync();
      Activity details = storage;
      test.runOnMainSync(
          () -> {
            StagedTransferStatusView transfer =
                details.getWindow().getDecorView().findViewWithTag("staged-transfer-status");
            require(transfer != null, "Storage screen transfer details");
            transfer.render(state(2, 1, StagedTransferState.Phase.RETRY_WAIT));
            transfer.requestRectangleOnScreen(
                new Rect(0, 0, transfer.getWidth(), transfer.getHeight()), true);
          });
      settledCapture(test, details, directory, width + "-" + font + "-storage-details.png");
      operations.append("pointer=").append(link).append(" opened=PhotoStorageActivity\n");
      try (var output =
          new FileOutputStream(new File(directory, width + "-" + font + "-operations.txt"))) {
        output.write(operations.toString().getBytes(StandardCharsets.UTF_8));
      }
      return "PASS staged transfer UI "
          + width
          + "dp/"
          + font
          + ": transfer states, accessible descriptions, 48dp actions and pointer navigation; "
          + directory;
    } finally {
      Activity closingStorage = storage;
      if (closingStorage != null) test.runOnMainSync(closingStorage::finish);
      Activity closing = activity;
      if (closing != null) test.runOnMainSync(closing::finish);
      test.waitForIdleSync();
      shell(test, "wm size " + previousSize);
      shell(test, "wm density " + previousDensity);
      app.getResources()
          .updateConfiguration(previousConfiguration, app.getResources().getDisplayMetrics());
    }
  }

  private static void assertCompactDescription(
      StagedTransferStatusView banner,
      Button open,
      StagedTransferState state,
      String statusWithSeparator,
      StringBuilder operations) {
    String expected = statusWithSeparator + "転送状況を開く";
    for (int render = 0; render < 2; render++) {
      banner.render(state);
      require(state.message().contentEquals(open.getText()), "Visible transfer label");
      CharSequence actual = open.createAccessibilityNodeInfo().getContentDescription();
      require(expected.contentEquals(actual), "Compact description for " + state.phase());
    }
    operations
        .append("accessibility=")
        .append(state.phase())
        .append(' ')
        .append(expected)
        .append('\n');
  }

  private static StagedTransferState state(
      int pending, int moved, StagedTransferState.Phase phase) {
    return StagedTransferState.of(pending, moved, phase);
  }

  private static void verifySelectionIdentity() throws Exception {
    var before =
        new PhotoRepository.Photo(
            android.net.Uri.parse("content://media/external/file/41"),
            "STAGED.JPG",
            "Pictures/CameraSync/Test/",
            100,
            10,
            1000,
            20,
            30);
    var other =
        new PhotoRepository.Photo(
            android.net.Uri.parse("content://media/external/file/42"),
            "OTHER.JPG",
            before.folder,
            100,
            11,
            1000,
            21,
            31);
    var moved =
        new PhotoRepository.Photo(
                android.net.Uri.parse("content://media/external/file/101"),
                before.name,
                before.folder,
                before.size,
                50,
                before.taken,
                60,
                70)
            .withIdentity(
                new PhotoIdentity(ArchiveStore.key(before), before.tagSource(), before.sortTime()));
    var replacement =
        new PhotoRepository.Photo(
            before.uri, before.name, before.folder, before.size, 90, before.taken, 91, 92);
    var keys =
        GallerySelection.selectionKeys(
            java.util.Set.of(before.uri.toString()), List.of(before, other));
    require(
        GallerySelection.restoreSelection(keys, null, List.of(moved, replacement, other))
            .equals(java.util.Set.of(moved.uri.toString())),
        "Selection follows exact moved photo, not reused URI");
    require(
        GallerySelection.restoreSelection(keys, null, List.of(replacement, other)).isEmpty(),
        "A replacement does not inherit selection");
    var burst =
        GallerySelection.selectionKeys(
            java.util.Set.of(before.uri.toString(), other.uri.toString()), List.of(before, other));
    require(
        List.of(0, 1)
            .equals(
                GallerySelection.restoreBurstKeys(
                    burst, List.of(moved, other), List.of(List.of(0, 1)))),
        "Burst survives relocation");
    require(
        GallerySelection.restoreBurstKeys(
                burst, List.of(replacement, other), List.of(List.of(0, 1)))
            == null,
        "Burst does not accept a recycled row");
    require(
        GallerySelection.restoreSelection(keys, null, List.of(moved, moved)).isEmpty(),
        "Two matching rows cannot receive a single selection");
    var reversed = List.of(List.of(1, 0));
    require(
        List.of(1, 0)
            .equals(
                GallerySelection.restoreLegacyBurst(
                    List.of(before.uri.toString(), other.uri.toString()),
                    List.of(before, other),
                    reversed)),
        "Legacy burst reopens in current gallery order");
    require(
        GallerySelection.restoreLegacyBurst(
                List.of(before.uri.toString(), other.uri.toString()),
                List.of(moved, other),
                reversed)
            == null,
        "Legacy URIs cannot establish a move");
    require(
        GallerySelection.restoreBurstKeys(
                List.of(keys.get(0), keys.get(0)), List.of(moved, moved), reversed)
            == null,
        "Duplicate keys cannot restore a burst");
  }

  private static void settledCapture(
      Instrumentation test, Activity activity, File directory, String name) throws Exception {
    Bitmap previous = null;
    int identical = 0;
    long until = SystemClock.uptimeMillis() + 6000;
    try {
      while (SystemClock.uptimeMillis() < until) {
        ConsistencyLayoutChecks.frame(test, activity.getWindow().getDecorView());
        Bitmap current = test.getUiAutomation().takeScreenshot();
        require(current != null, "Composed details screenshot");
        identical = previous != null && current.sameAs(previous) ? identical + 1 : 0;
        if (previous != null) previous.recycle();
        previous = current;
        if (identical >= 2) {
          try (var output = new FileOutputStream(new File(directory, name))) {
            require(
                current.compress(Bitmap.CompressFormat.PNG, 100, output), "Write settled details");
          }
          return;
        }
        Thread.sleep(100);
      }
      throw new AssertionError("Details screen did not settle");
    } finally {
      if (previous != null) previous.recycle();
    }
  }

  private static String override(String output, String prefix) {
    for (String line : output.split("\\R")) {
      if (line.startsWith(prefix)) {
        String value = line.substring(prefix.length()).trim();
        require(value.matches("[0-9]+(?:x[0-9]+)?"), "Existing display override");
        return value;
      }
    }
    return "reset";
  }

  private static String shell(Instrumentation test, String command) throws Exception {
    try (var input =
        new ParcelFileDescriptor.AutoCloseInputStream(
            test.getUiAutomation().executeShellCommand(command))) {
      return new String(input.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }
}
