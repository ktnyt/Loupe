package jp.nano.rawgallery;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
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
    var app = test.getTargetContext();
    require("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE), "Emulator only");
    require(app.getSystemService(UsbManager.class).getDeviceList().isEmpty(), "No USB devices");
    require((width == 400 && font == 1f) || (width == 320 && font == 1.3f), "UI profile");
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
              new StagedPhotoTransfer.State(
                  3, 0, StagedPhotoTransfer.Phase.QUEUED, "内部への取り込みが完了しました。外部ストレージへの転送を待っています。"),
              new StagedPhotoTransfer.State(
                  2, 1, StagedPhotoTransfer.Phase.TRANSFERRING, "外部ストレージへ転送しています。"),
              new StagedPhotoTransfer.State(
                  3,
                  0,
                  StagedPhotoTransfer.Phase.WAITING_DESTINATION,
                  "指定したmicroSDを接続してください。内部の写真は保持しています。"),
              new StagedPhotoTransfer.State(
                  3, 0, StagedPhotoTransfer.Phase.PERMISSION_NEEDED, "転送先の確認にはUSBアクセスの許可が必要です。"),
              new StagedPhotoTransfer.State(
                  2, 1, StagedPhotoTransfer.Phase.RETRY_WAIT, "内部ストレージの写真を保持しています。後でもう一度転送します。"),
              new StagedPhotoTransfer.State(
                  2, 1, StagedPhotoTransfer.Phase.PAUSED, "外部ストレージへの転送を一時停止しています。"),
              new StagedPhotoTransfer.State(
                  0, 3, StagedPhotoTransfer.Phase.COMPLETE, "外部ストレージへの転送が完了しました。"))) {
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
              boolean active = state.phase() == StagedPhotoTransfer.Phase.TRANSFERRING;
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
              if (state.phase() == StagedPhotoTransfer.Phase.PERMISSION_NEEDED)
                require(
                    "USBアクセスを許可".contentEquals(retry.getText()), "Explicit USB permission action");
              if (state.phase() == StagedPhotoTransfer.Phase.PAUSED)
                require("転送を再開".contentEquals(retry.getText()), "Explicit resume action");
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
            banner.render(
                new StagedPhotoTransfer.State(
                    3,
                    0,
                    StagedPhotoTransfer.Phase.WAITING_DESTINATION,
                    "転送先のmicroSDカードを接続してください。"));
          });
      ConsistencyLayoutChecks.frame(test, library.getWindow().getDecorView());
      test.runOnMainSync(
          () -> {
            View banner =
                library.getWindow().getDecorView().findViewWithTag("staged-transfer-banner");
            require(banner != null && banner.getGlobalVisibleRect(link), "Visible library link");
            require(link.height() >= GalleryUi.dp(library, 48), "Library link touch height");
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
            transfer.render(
                new StagedPhotoTransfer.State(
                    2, 1, StagedPhotoTransfer.Phase.RETRY_WAIT, "内部ストレージの写真を保持しています。後でもう一度転送します。"));
            transfer.requestRectangleOnScreen(
                new Rect(0, 0, transfer.getWidth(), transfer.getHeight()), true);
          });
      CameraSdUsbReprobeChecks.capture(
          test, details.getWindow(), directory, width, font, "storage-details");
      operations.append("pointer=").append(link).append(" opened=PhotoStorageActivity\n");
      try (var output =
          new FileOutputStream(new File(directory, width + "-" + font + "-operations.txt"))) {
        output.write(operations.toString().getBytes(StandardCharsets.UTF_8));
      }
      return "PASS staged transfer UI "
          + width
          + "dp/"
          + font
          + ": transfer states, 48dp actions and pointer navigation from library to storage; "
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
