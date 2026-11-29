package jp.nano.rawgallery.camera;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Environment;
import android.os.UserManager;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import jp.nano.rawgallery.PhotoStorage;
import jp.nano.rawgallery.camera.SdUsbReprobeController.AndroidUsb;

final class AndroidStagedDestinationPlatform implements StagedDestinationProbe.Platform {
  private final Context app;
  private final AndroidUsb usb;
  private final AtomicLong usbGeneration = new AtomicLong();
  private final BroadcastReceiver connectionObserver =
      new BroadcastReceiver() {
        @Override
        public void onReceive(Context ignored, Intent event) {
          usbGeneration.incrementAndGet();
        }
      };
  private volatile boolean active;

  AndroidStagedDestinationPlatform(Context context) {
    app = context.getApplicationContext();
    usb = new AndroidUsb(app);
    if (!MountedCameraCard.startObserving(app)) return;

    var filter = new IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED);
    filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
    try {
      if (Build.VERSION.SDK_INT >= 33) {
        app.registerReceiver(connectionObserver, filter, Context.RECEIVER_NOT_EXPORTED);
      } else {
        app.registerReceiver(connectionObserver, filter);
      }
      active = true;
    } catch (RuntimeException unavailable) {
      // Missing observers cannot prove that a USB or mount generation stayed stable.
    }
  }

  @Override
  public boolean active() {
    return active;
  }

  @Override
  public boolean sameGeneration(long media, long usb) {
    return active && media == MountedCameraCard.mediaGeneration() && usb == usbGeneration.get();
  }

  @Override
  public StagedDestinationProbe.Snapshot snapshot(String pinned) {
    long media = MountedCameraCard.mediaGeneration();
    long connection = usbGeneration.get();
    if (!active || !unlocked(app)) return null;

    StorageManager storage = app.getSystemService(StorageManager.class);
    if (storage == null) return null;
    var visible = new ArrayList<SdUsbReprobe.VisibleVolume>();
    String writableDirectory = null;
    for (StorageVolume volume : storage.getStorageVolumes()) {
      var found = SdUsbReprobeController.visible(volume);
      visible.add(found);
      if (pinned.equals(found.uuid())
          && pinned.equals(volume.getMediaStoreVolumeName())
          && !found.primary()
          && !found.emulated()
          && found.removable()
          && Environment.MEDIA_MOUNTED.equals(found.state())) {
        writableDirectory = writableDirectory(pinned, volume);
      }
    }

    var connected = CameraUsb.devices(app);
    var devices = new HashSet<StagedDestinationProbe.UsbDeviceId>();
    for (UsbDevice device : connected.values()) {
      devices.add(
          new StagedDestinationProbe.UsbDeviceId(
              device.getDeviceName(),
              device.getDeviceId(),
              device.getVendorId(),
              device.getProductId()));
    }
    UsbDevice device = supportedReaderDevice(connected);
    SdUsbReprobe.Reader reader = device == null ? null : AndroidUsb.reader(device);
    boolean permitted = reader != null && CameraUsb.hasPermission(app, device);
    if (!sameGeneration(media, connection)) return null;
    return new StagedDestinationProbe.Snapshot(
        visible, devices, reader, permitted, writableDirectory, media, connection);
  }

  private String writableDirectory(String pinned, StorageVolume target) {
    try {
      var authorized = PhotoStorage.requireWritable(app, pinned);
      return authorized.equals(target.getDirectory()) ? authorized.getAbsolutePath() : null;
    } catch (PhotoStorage.Unavailable unavailable) {
      return null;
    }
  }

  @Override
  public SdUsbReprobe.Session open(SdUsbReprobe.Reader expected) {
    return usb.open(expected);
  }

  @Override
  public SdUsbReprobe.MountCycle attribute(
      SdUsbReprobe.Snapshot initial, String source, LongSupplier now, long unresolvedUntil) {
    return SdUsbReprobeController.attributeStagedClaim(app, initial, source, now, unresolvedUntil);
  }

  @Override
  public synchronized void close() {
    if (!active) return;
    active = false;
    try {
      app.unregisterReceiver(connectionObserver);
    } catch (RuntimeException unavailable) {
      android.util.Log.w("LoupeSdReprobe", "Could not unregister staged transfer USB observer");
    }
  }

  private static boolean unlocked(Context context) {
    UserManager users = context.getSystemService(UserManager.class);
    return users != null && users.isUserUnlocked();
  }

  private static UsbDevice supportedReaderDevice(Map<String, UsbDevice> devices) {
    if (!SdUsbReprobe.supportedPhone(Build.DEVICE, Build.VERSION.SDK_INT, Build.FINGERPRINT)
        || devices.size() != 1) return null;
    UsbDevice device = devices.values().iterator().next();
    return AndroidUsb.reader(device) == null ? null : device;
  }

  static Closeable requestPermission(Activity activity, Consumer<Boolean> callback)
      throws IOException {
    if (activity.isFinishing()
        || activity.isDestroyed()
        || !activity.hasWindowFocus()
        || !unlocked(activity)) {
      throw new IOException("No active USB permission request");
    }
    UsbDevice device = supportedReaderDevice(CameraUsb.devices(activity));
    if (device == null) throw new IOException("Supported reader is not attached");
    SdUsbReprobe.Reader expected = AndroidUsb.reader(device);
    return CameraUsb.request(
        activity,
        device,
        granted -> {
          boolean matches = false;
          if (granted && !activity.isFinishing() && !activity.isDestroyed()) {
            try {
              UsbDevice current = supportedReaderDevice(CameraUsb.devices(activity));
              matches =
                  current != null
                      && expected.equals(AndroidUsb.reader(current))
                      && CameraUsb.hasPermission(activity, current);
            } catch (RuntimeException unavailable) {
              // Permission is usable only on the same exact supported connection.
            }
          }
          callback.accept(matches);
        });
  }
}
