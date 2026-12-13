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
import java.util.Locale;
import java.util.Set;
import org.json.JSONObject;

/** Observes the same storage APIs as the gallery without opening a device or probing for files. */
final class StorageDiagnostics {
  static final String FILE = "storage.jsonl";
  private static final int MAX_BATCH = 128;

  enum Phase {
    foreground,
    volume_callback,
    usb_attach,
    usb_detach,
    scan_before,
    scan_after
  }

  enum Outcome {
    complete,
    denied,
    failed,
    null_cursor,
    wrong_volume,
    state_unavailable,
    volume_changed,
    generation_changed,
    not_mounted,
    incomplete,
    not_attempted,
    not_applicable
  }

  private final DiagnosticLog.Recorder recorder;
  private final long request;
  private final ArrayList<String> rows = new ArrayList<>();
  private int omitted;

  private StorageDiagnostics(DiagnosticLog.Recorder recorder, long request) {
    this.recorder = recorder;
    this.request = request;
  }

  static StorageDiagnostics begin(Context context, DiagnosticLog.Recorder recorder, long request) {
    if (recorder == null || recorder != DiagnosticLog.currentRecorder()) return null;
    var observation = new StorageDiagnostics(recorder, request);
    observation.inventory(context, Phase.scan_before, -1);
    observation.publish();
    return observation;
  }

  void finish(Context context, int photos) {
    if (recorder != DiagnosticLog.currentRecorder()) return;
    inventory(context, Phase.scan_after, -1);
    note(
        "storage.scan",
        "outcome",
        photos >= 0 ? Outcome.complete : Outcome.failed,
        "photos",
        Math.max(0, photos),
        "omitted",
        omitted);
    publish();
  }

  static void foreground(Context context) {
    var recorder = DiagnosticLog.currentRecorder();
    if (recorder == null) return;
    var observation = new StorageDiagnostics(recorder, 0);
    observation.inventory(context, Phase.foreground, -1);
    observation.publish();
  }

  static void volumeChanged(StorageVolume volume) {
    var recorder = DiagnosticLog.currentRecorder();
    if (recorder == null) return;
    var observation = new StorageDiagnostics(recorder, 0);
    try {
      observation.volume(volume, Phase.volume_callback);
    } catch (RuntimeException ignored) {
      return;
    }
    observation.publish();
  }

  static void usbChanged(Context context, Intent intent) {
    var recorder = DiagnosticLog.currentRecorder();
    if (recorder == null) return;
    String action = intent.getAction();
    Phase phase;
    if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) phase = Phase.usb_attach;
    else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) phase = Phase.usb_detach;
    else return;
    int eventMassStorage = -1;
    try {
      UsbDevice device =
          Build.VERSION.SDK_INT >= 33
              ? intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class)
              : intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
      if (device != null) eventMassStorage = isMassStorage(device) ? 1 : 0;
    } catch (RuntimeException ignored) {
      // The inventory can still be observed without a usable intent extra.
    }
    var observation = new StorageDiagnostics(recorder, 0);
    observation.inventory(context, phase, eventMassStorage);
    observation.publish();
  }

  private void inventory(Context context, Phase phase, int eventMassStorage) {
    int usbDevices = 0, massStorageDevices = 0;
    Outcome usbOutcome = Outcome.complete;
    try {
      var manager = context.getSystemService(UsbManager.class);
      if (manager == null) usbOutcome = Outcome.state_unavailable;
      else {
        var devices = manager.getDeviceList();
        if (devices == null) usbOutcome = Outcome.state_unavailable;
        else {
          usbDevices = devices.size();
          for (UsbDevice device : devices.values()) if (isMassStorage(device)) massStorageDevices++;
        }
      }
    } catch (RuntimeException ignored) {
      usbOutcome = Outcome.failed;
    }
    if (usbOutcome != Outcome.complete) usbDevices = massStorageDevices = 0;
    note(
        "storage.usb",
        "phase",
        phase,
        "outcome",
        usbOutcome,
        "devices",
        usbDevices,
        "mass_storage",
        massStorageDevices,
        "event_mass_storage",
        eventMassStorage);
    int removable = 0;
    Outcome volumeOutcome = Outcome.complete;
    try {
      var manager = context.getSystemService(StorageManager.class);
      if (manager == null) volumeOutcome = Outcome.state_unavailable;
      else
        for (StorageVolume volume : manager.getStorageVolumes())
          if (volume.isRemovable() && !volume.isEmulated() && !volume.isPrimary()) {
            removable++;
            volume(volume, phase);
          }
    } catch (RuntimeException ignored) {
      volumeOutcome = Outcome.failed;
    }
    note(
        "storage.volume_inventory", "phase", phase, "outcome", volumeOutcome, "volumes", removable);
  }

  private static boolean isMassStorage(UsbDevice device) {
    if (device.getDeviceClass() == UsbConstants.USB_CLASS_MASS_STORAGE) return true;
    for (int i = 0; i < device.getInterfaceCount(); i++)
      if (device.getInterface(i).getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE)
        return true;
    return false;
  }

  private void volume(StorageVolume volume, Phase phase) {
    String name = volume.getMediaStoreVolumeName();
    String key = name == null ? volume.getUuid() : name;
    String state = volume.getState();
    note(
        "storage.volume",
        "phase",
        phase,
        "volume",
        ordinal(key),
        "media_name_present",
        name != null && !name.isEmpty(),
        "state",
        state != null && VOLUME_STATES.contains(state) ? state : Environment.MEDIA_UNKNOWN);
  }

  void mediaVolumes(Set<String> volumes, Outcome outcome) {
    note(
        "storage.media_volumes",
        "outcome",
        outcome,
        "primary_present",
        volumes.contains(PhotoStorage.PRIMARY),
        "volumes",
        volumes.size());
  }

  MediaQuery mediaQuery(String volume) {
    return new MediaQuery(PhotoStorage.PRIMARY.equals(volume), ordinal(volume));
  }

  final class MediaQuery {
    private final boolean primary;
    private final int volume;
    Outcome query = Outcome.not_attempted;
    Outcome validation;
    int visited;
    int missing;
    int wrongVolume;
    int accepted;

    private MediaQuery(boolean primary, int volume) {
      this.primary = primary;
      this.volume = volume;
      validation = primary ? Outcome.not_applicable : Outcome.state_unavailable;
    }

    void record() {
      note(
          "storage.media_query",
          "primary",
          primary,
          "volume",
          volume,
          "query",
          query,
          "validation",
          validation,
          "rows_visited",
          visited,
          "rows_missing",
          missing,
          "rows_wrong_volume",
          wrongVolume,
          "photos",
          accepted);
    }
  }

  void saf(String volume, boolean removable, Outcome outcome, int photos) {
    note(
        "storage.saf",
        "volume",
        ordinal(volume),
        "removable",
        removable,
        "outcome",
        outcome,
        "photos",
        photos);
  }

  private int ordinal(String volume) {
    return volume == null || volume.isEmpty()
        ? 0
        : DiagnosticLog.storageOrdinal(recorder, volume.toLowerCase(Locale.ROOT));
  }

  private void note(String event, Object... fields) {
    // Leave room to always report the scan result, even after many roots or volumes.
    if (rows.size() >= MAX_BATCH - 1 && !event.equals("storage.scan")) {
      omitted++;
      return;
    }
    String row = DiagnosticLog.storageRow(recorder, event, request, fields);
    if (row != null) rows.add(row);
  }

  private void publish() {
    if (!rows.isEmpty()) DiagnosticLog.retainStorage(recorder, rows);
    rows.clear();
    omitted = 0;
  }

  private static final Set<String> VOLUME_STATES =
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

  static boolean copyFields(String event, JSONObject input, JSONObject output)
      throws org.json.JSONException {
    return switch (event) {
      case "storage.usb" ->
          label(input, output, "phase", PHASES)
              && label(input, output, "outcome", OUTCOMES)
              && counts(input, output, "devices", "mass_storage")
              && integer(input, output, "event_mass_storage", -1, 1);
      case "storage.volume_inventory" ->
          label(input, output, "phase", PHASES)
              && label(input, output, "outcome", OUTCOMES)
              && counts(input, output, "volumes");
      case "storage.volume" ->
          label(input, output, "phase", PHASES)
              && label(input, output, "state", VOLUME_STATES)
              && counts(input, output, "volume")
              && flag(input, output, "media_name_present");
      case "storage.media_volumes" ->
          label(input, output, "outcome", OUTCOMES)
              && counts(input, output, "volumes")
              && flag(input, output, "primary_present");
      case "storage.media_query" ->
          flag(input, output, "primary")
              && counts(
                  input,
                  output,
                  "volume",
                  "rows_visited",
                  "rows_missing",
                  "rows_wrong_volume",
                  "photos")
              && label(input, output, "query", OUTCOMES)
              && label(input, output, "validation", OUTCOMES);
      case "storage.saf" ->
          counts(input, output, "volume", "photos")
              && flag(input, output, "removable")
              && label(input, output, "outcome", OUTCOMES);
      case "storage.scan" ->
          label(input, output, "outcome", OUTCOMES) && counts(input, output, "photos", "omitted");
      default -> false;
    };
  }

  private static final Set<String> PHASES = labels(Phase.values());
  private static final Set<String> OUTCOMES = labels(Outcome.values());

  private static Set<String> labels(Enum<?>[] values) {
    var names = new java.util.HashSet<String>();
    for (var value : values) names.add(value.name());
    return Set.copyOf(names);
  }

  private static boolean label(JSONObject in, JSONObject out, String key, Set<String> labels)
      throws org.json.JSONException {
    if (!(in.opt(key) instanceof String value) || !labels.contains(value)) return false;
    out.put(key, value);
    return true;
  }

  private static boolean counts(JSONObject in, JSONObject out, String... keys)
      throws org.json.JSONException {
    for (String key : keys) if (!integer(in, out, key, 0, Integer.MAX_VALUE)) return false;
    return true;
  }

  private static boolean integer(JSONObject in, JSONObject out, String key, int min, int max)
      throws org.json.JSONException {
    Object value = in.opt(key);
    if (!(value instanceof Integer || value instanceof Long)
        || ((Number) value).longValue() < min
        || ((Number) value).longValue() > max) return false;
    out.put(key, value);
    return true;
  }

  private static boolean flag(JSONObject in, JSONObject out, String key)
      throws org.json.JSONException {
    if (!(in.opt(key) instanceof Boolean value)) return false;
    out.put(key, value);
    return true;
  }
}
