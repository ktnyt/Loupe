package jp.nano.rawgallery;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Delivers Android storage notifications for the application lifetime. */
final class StorageChangeMonitor extends BroadcastReceiver {
  private final Context context;
  private final Consumer<StorageVolume> volumeChanged;
  private final BiConsumer<Intent, Boolean> usbChanged;
  private volatile boolean active;
  private boolean usbRegistered;
  private StorageManager volumes;
  private final StorageManager.StorageVolumeCallback volumeChanges =
      new StorageManager.StorageVolumeCallback() {
        @Override
        public void onStateChanged(StorageVolume volume) {
          if (active && StorageInventory.isRemovable(volume)) volumeChanged.accept(volume);
        }
      };

  StorageChangeMonitor(
      Context context,
      Consumer<StorageVolume> volumeChanged,
      BiConsumer<Intent, Boolean> usbChanged) {
    this.context = context.getApplicationContext();
    this.volumeChanged = volumeChanged;
    this.usbChanged = usbChanged;
  }

  synchronized void start(BiConsumer<Boolean, Boolean> listeners, Runnable initialInventory) {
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
    listeners.accept(usbRegistered, volumes != null);
    // A device already connected at process start may never deliver an attach broadcast.
    // Leave both application startup and the persistence worker independent of storage services.
    Thread initial =
        new Thread(
            () -> {
              if (active) initialInventory.run();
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
    String action = intent.getAction();
    if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) usbChanged.accept(intent, true);
    else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) usbChanged.accept(intent, false);
  }
}
