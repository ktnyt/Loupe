package jp.nano.rawgallery;

import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Reads Android storage state without probing files or recording diagnostics. */
final class StorageInventory {
  private StorageInventory() {}

  enum Outcome {
    complete,
    failed,
    state_unavailable
  }

  record UsbInventory(Outcome outcome, int devices, int massStorage) {}

  static String volumeKey(String volume) {
    String normalized = VolumeUuid.normalize(volume);
    return normalized == null ? volume.toLowerCase(Locale.ROOT) : normalized;
  }

  static boolean isRemovable(StorageVolume volume) {
    return volume.isRemovable() && !volume.isEmulated() && !volume.isPrimary();
  }

  static int eventMassStorage(Intent intent) {
    try {
      UsbDevice device =
          Build.VERSION.SDK_INT >= 33
              ? intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class)
              : intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
      if (device != null) return isMassStorage(device) ? 1 : 0;
    } catch (RuntimeException ignored) {
      // The inventory can still be observed without a usable intent extra.
    }
    return -1;
  }

  static UsbInventory usbInventory(Context context) {
    try {
      var manager = context.getSystemService(UsbManager.class);
      if (manager == null) return new UsbInventory(Outcome.state_unavailable, 0, 0);
      var devices = manager.getDeviceList();
      if (devices == null) return new UsbInventory(Outcome.state_unavailable, 0, 0);
      int massStorage = 0;
      for (UsbDevice device : devices.values()) if (isMassStorage(device)) massStorage++;
      return new UsbInventory(Outcome.complete, devices.size(), massStorage);
    } catch (RuntimeException ignored) {
      return new UsbInventory(Outcome.failed, 0, 0);
    }
  }

  record Mount(String lookupKey, String state, boolean mediaNamePresent) {}

  record MountInventory(Outcome outcome, int count, List<Mount> details) {}

  static MountInventory mountInventory(Context context) {
    var details = new ArrayList<Mount>();
    int count = 0;
    Outcome outcome = Outcome.complete;
    try {
      var manager = context.getSystemService(StorageManager.class);
      if (manager == null) outcome = Outcome.state_unavailable;
      else
        for (StorageVolume volume : manager.getStorageVolumes())
          if (isRemovable(volume)) {
            count++;
            if (details.size() < 32) details.add(mount(volume));
          }
    } catch (RuntimeException ignored) {
      outcome = Outcome.failed;
    }
    return new MountInventory(outcome, count, List.copyOf(details));
  }

  private static boolean isMassStorage(UsbDevice device) {
    if (device.getDeviceClass() == UsbConstants.USB_CLASS_MASS_STORAGE) return true;
    for (int i = 0; i < device.getInterfaceCount(); i++)
      if (device.getInterface(i).getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE)
        return true;
    return false;
  }

  static Mount mount(StorageVolume volume) {
    String name = volume.getMediaStoreVolumeName();
    boolean mediaNamePresent = name != null && !name.isEmpty();
    String key = mediaNamePresent ? name : volume.getUuid();
    String state = volume.getState();
    return new Mount(
        key,
        state != null && VOLUME_STATES.contains(state) ? state : Environment.MEDIA_UNKNOWN,
        mediaNamePresent);
  }

  static final Set<String> VOLUME_STATES =
      Set.of(
          Environment.MEDIA_UNKNOWN,
          Environment.MEDIA_REMOVED,
          Environment.MEDIA_UNMOUNTED,
          Environment.MEDIA_CHECKING,
          Environment.MEDIA_NOFS,
          Environment.MEDIA_MOUNTED,
          Environment.MEDIA_MOUNTED_READ_ONLY,
          Environment.MEDIA_SHARED,
          Environment.MEDIA_BAD_REMOVAL,
          Environment.MEDIA_UNMOUNTABLE,
          Environment.MEDIA_EJECTING);
}
