package jp.nano.rawgallery;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;

/** Keeps recording storage changes when the gallery screen loses focus. */
final class StorageDiagnosticObserver extends BroadcastReceiver {
  private final Context context;
  private final StorageDiagnosticRetention history;
  private volatile boolean active;
  private boolean usbRegistered;
  private StorageManager volumes;
  private final StorageManager.StorageVolumeCallback volumeChanges =
      new StorageManager.StorageVolumeCallback() {
        @Override
        public void onStateChanged(StorageVolume volume) {
          if (active && volume.isRemovable() && !volume.isEmulated() && !volume.isPrimary()) {
            GalleryRemount.changed(volume.getUuid(), volume.getState());
            StorageDiagnostics.volumeChanged(history, volume);
          }
        }
      };

  StorageDiagnosticObserver(Context context, StorageDiagnosticRetention history) {
    this.context = context.getApplicationContext();
    this.history = history;
  }

  synchronized void start() {
    active = true;
    var filter = new IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED);
    filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
    try {
      if (Build.VERSION.SDK_INT >= 33)
        context.registerReceiver(this, filter, Context.RECEIVER_NOT_EXPORTED);
      else context.registerReceiver(this, filter);
      usbRegistered = true;
    } catch (RuntimeException ignored) {
      // Current USB inventory remains available on export.
    }
    try {
      var manager = context.getSystemService(StorageManager.class);
      if (manager != null) {
        manager.registerStorageVolumeCallback(context.getMainExecutor(), volumeChanges);
        volumes = manager;
      }
    } catch (RuntimeException ignored) {
      // Current mount inventory remains available on export.
    }
    StorageDiagnostics.listeners(history, usbRegistered, volumes != null);
    // A device already connected at process start may never deliver an attach broadcast.
    // Leave both application startup and the persistence worker independent of storage services.
    Thread initial =
        new Thread(
            () -> {
              if (active) StorageDiagnostics.initialInventory(context, history);
            },
            "loupe-storage-initial");
    initial.setDaemon(true);
    initial.start();
  }

  synchronized void stop() {
    active = false;
    if (usbRegistered) {
      try {
        context.unregisterReceiver(this);
      } catch (RuntimeException ignored) {
        // Late callbacks also check whether the observer is active.
      }
      usbRegistered = false;
    }
    if (volumes != null) {
      try {
        volumes.unregisterStorageVolumeCallback(volumeChanges);
      } catch (RuntimeException ignored) {
        // An unavailable storage service cannot be unregistered.
      }
      volumes = null;
    }
  }

  @Override
  public void onReceive(Context ignored, Intent intent) {
    if (!active) return;
    if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(intent.getAction()))
      GalleryRemount.state.detached();
    StorageDiagnostics.usbChanged(context, history, intent);
  }
}
