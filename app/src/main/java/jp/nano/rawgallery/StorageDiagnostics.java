package jp.nano.rawgallery;

import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONException;
import org.json.JSONObject;

/** Observes the same storage APIs as the gallery without opening a device or probing for files. */
public final class StorageDiagnostics {
  static final String FILE = "storage.jsonl";
  private static final int MAX_BATCH = 128;
  private static volatile CrashObservation recentStorage;
  private static final long REMOUNT_OBSERVATION_MS = 30_000;
  private static final ConcurrentHashMap<StorageDiagnosticRetention, RemountWatch> REMOUNTS =
      new ConcurrentHashMap<>();
  private static final java.util.concurrent.ConcurrentHashMap<Context, StorageDiagnosticRetention>
      HISTORIES = new java.util.concurrent.ConcurrentHashMap<>();

  static void install(Context context) {
    Context app = context.getApplicationContext();
    HISTORIES.computeIfAbsent(
        app,
        key -> {
          var history = new StorageDiagnosticRetention(key);
          history.start();
          return history;
        });
  }

  static void uninstall(Context context) {
    var history = HISTORIES.remove(context.getApplicationContext());
    if (history != null) {
      REMOUNTS.remove(history);
      history.stop();
    }
  }

  static byte[] snapshot(Context context) {
    var history = history(context);
    return history == null ? null : history.snapshot();
  }

  private static StorageDiagnosticRetention history(Context context) {
    var history = HISTORIES.get(context.getApplicationContext());
    return history != null && history.belongsTo(context) ? history : null;
  }

  enum Phase {
    process_start,
    foreground,
    volume_callback,
    usb_attach,
    usb_detach,
    scan_before,
    scan_after,
    media_query,
    export_now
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

  private final StorageDiagnosticRetention history;
  private DiagnosticLog.Recorder detailedRecorder;
  private final long request;
  private final ArrayList<String> rows = new ArrayList<>();
  private int omitted;

  private StorageDiagnostics(StorageDiagnosticRetention history, long request) {
    this.history = history;
    this.request = request;
  }

  static StorageDiagnostics begin(Context context, DiagnosticLog.Recorder recorder, long request) {
    var history = history(context);
    if (history == null) return null;
    var observation = new StorageDiagnostics(history, request == 0 ? DiagnosticLog.id() : request);
    if (recorder != null && recorder == DiagnosticLog.currentRecorder()) {
      observation.detailedRecorder = recorder;
      observation.inventory(context, Phase.scan_before, -1);
      observation.publish();
    }
    return observation;
  }

  void finish(Context context, int photos) {
    if (detailed()) {
      inventory(context, Phase.scan_after, -1);
      note(
          "storage.scan",
          "outcome",
          photos >= 0 ? Outcome.complete : Outcome.failed,
          "gallery_media_entries",
          Math.max(0, photos),
          "omitted",
          omitted);
    }
    publish();
  }

  private boolean detailed() {
    return detailedRecorder != null && detailedRecorder == DiagnosticLog.currentRecorder();
  }

  static void foreground(Context context) {
    if (DiagnosticLog.currentRecorder() == null) return;
    var history = history(context);
    if (history == null) return;
    var observation = new StorageDiagnostics(history, 0);
    observation.inventory(context, Phase.foreground, -1);
    observation.publish();
  }

  static void initialInventory(Context context, StorageDiagnosticRetention history) {
    var observation = new StorageDiagnostics(history, 0);
    observation.inventory(context, Phase.process_start, -1);
    observation.publish();
  }

  static void listeners(StorageDiagnosticRetention history, boolean usb, boolean volumes) {
    var observation = new StorageDiagnostics(history, 0);
    observation.note("storage.listeners", "usb", usb, "volumes", volumes);
    observation.publish();
  }

  static void volumeChanged(StorageDiagnosticRetention history, StorageVolume volume) {
    var observation = new StorageDiagnostics(history, 0);
    try {
      Mount mount = mount(volume);
      observation.recordMount(mount, Phase.volume_callback);
      var watch = REMOUNTS.get(history);
      if (watch != null && SystemClock.elapsedRealtime() < watch.expiry()) {
        String uuid = volume.getUuid();
        boolean admitted = uuid != null && watch.admitted().contains(uuid.toLowerCase(Locale.ROOT));
        watch
            .request()
            .record(
                "storage.reprobe.mount",
                "state",
                mount.state(),
                "volume",
                observation.ordinal(mount.lookupKey()),
                "admitted",
                admitted);
      }
      recentStorage =
          new CrashStorage(
              Phase.volume_callback, System.currentTimeMillis(), null, null, 0, mount.state());
    } catch (RuntimeException ignored) {
      return;
    }
    observation.publish();
  }

  static void usbChanged(Context context, StorageDiagnosticRetention history, Intent intent) {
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
    var observation = new StorageDiagnostics(history, 0);
    observation.inventory(context, phase, eventMassStorage);
    observation.publish();
  }

  private record RemountWatch(Reprobe request, Set<String> admitted, long expiry) {}

  /** An import opening supplies the first reprobe ID. Retries link back to that opening. */
  public static final class Reprobe {
    public enum Mode {
      manual,
      automatic,
      retry
    }

    public enum Result {
      accepted,
      rejected,
      failed
    }

    private final StorageDiagnosticRetention history;
    private final long request;
    private boolean requested;

    public static Reprobe open(Context context) {
      var result = new Reprobe(history(context), DiagnosticLog.id());
      result.record("storage.reprobe.open");
      return result;
    }

    private Reprobe(StorageDiagnosticRetention history, long request) {
      this.history = history;
      this.request = request;
    }

    public Reprobe request(Mode mode) {
      var attempt = requested ? new Reprobe(history, DiagnosticLog.id()) : this;
      requested = true;
      attempt.record("storage.reprobe.request", "import_open", request, "mode", mode);
      return attempt;
    }

    public void claimStart(Set<String> admitted) {
      record("storage.reprobe.claim_start", "volumes", admitted.size());
      if (history == null) return;
      var watch =
          new RemountWatch(
              this, Set.copyOf(admitted), SystemClock.elapsedRealtime() + REMOUNT_OBSERVATION_MS);
      REMOUNTS.put(history, watch);
      new Handler(Looper.getMainLooper())
          .postDelayed(() -> REMOUNTS.remove(history, watch), REMOUNT_OBSERVATION_MS);
    }

    public void claimResult(Result result) {
      record("storage.reprobe.claim_result", "result", result);
    }

    public void release(Result result) {
      record("storage.reprobe.release", "result", result);
    }

    public void finish(String outcome) {
      if (REPROBE_OUTCOMES.contains(outcome)) record("storage.reprobe.finish", "outcome", outcome);
    }

    private void record(String event, Object... fields) {
      if (history == null) return;
      var observation = new StorageDiagnostics(history, request);
      observation.note(event, fields);
      observation.publish();
    }
  }

  private void inventory(Context context, Phase phase, int eventMassStorage) {
    UsbInventory usb = usbInventory(context);
    note(
        "storage.usb",
        "phase",
        phase,
        "outcome",
        usb.outcome(),
        "devices",
        usb.devices(),
        "mass_storage",
        usb.massStorage(),
        "event_mass_storage",
        eventMassStorage);
    MountInventory mounts = mountInventory(context);
    for (Mount mount : mounts.details()) recordMount(mount, phase);
    note(
        "storage.volume_inventory",
        "phase",
        phase,
        "outcome",
        mounts.outcome(),
        "volumes",
        mounts.count());
    observedInventory(phase, usb, mounts);
  }

  static void observedInventory(Phase phase, UsbInventory usb, MountInventory mounts) {
    recentStorage =
        new CrashStorage(
            phase, System.currentTimeMillis(), usb, mounts.outcome(), mounts.count(), null);
  }

  record UsbInventory(Outcome outcome, int devices, int massStorage) {}

  private interface CrashObservation {}

  private record CrashQuery(long wallMillis, boolean primary, Outcome outcome, int visited)
      implements CrashObservation {}

  private record CrashStorage(
      Phase phase,
      long wallMillis,
      UsbInventory usb,
      Outcome mounts,
      int removableCount,
      String volumeState)
      implements CrashObservation {}

  static JSONObject crashSnapshot() throws JSONException {
    CrashObservation recent = recentStorage;
    if (recent instanceof CrashQuery query)
      return new JSONObject()
          .put("phase", Phase.media_query.name())
          .put("wall_ms", query.wallMillis())
          .put("primary", query.primary())
          .put("query", query.outcome().name())
          .put("rows_visited", query.visited());
    if (!(recent instanceof CrashStorage storage)) return null;
    var result =
        new JSONObject().put("phase", storage.phase().name()).put("wall_ms", storage.wallMillis());
    if (storage.usb() != null)
      result
          .put("usb_outcome", storage.usb().outcome().name())
          .put("usb_device_count", storage.usb().devices())
          .put("usb_mass_storage_count", storage.usb().massStorage())
          .put("mounts_outcome", storage.mounts().name())
          .put("removable_count", storage.removableCount());
    else result.put("volume_state", storage.volumeState());
    return result;
  }

  static JSONObject sanitizeCrashSnapshot(JSONObject input) throws JSONException {
    if (input == null) return null;
    var output = new JSONObject();
    Object wallMillis = input.opt("wall_ms");
    if (!(wallMillis instanceof Long || wallMillis instanceof Integer)
        || ((Number) wallMillis).longValue() <= 0
        || !label(input, output, "phase", PHASES)) return null;
    output.put("wall_ms", wallMillis);
    if (Phase.volume_callback.name().equals(output.getString("phase")))
      return label(input, output, "volume_state", VOLUME_STATES) ? output : null;
    if (Phase.media_query.name().equals(output.getString("phase")))
      return flag(input, output, "primary")
              && label(input, output, "query", OUTCOMES)
              && counts(input, output, "rows_visited")
          ? output
          : null;
    return label(input, output, "usb_outcome", OUTCOMES)
            && label(input, output, "mounts_outcome", OUTCOMES)
            && counts(
                input, output, "usb_device_count", "usb_mass_storage_count", "removable_count")
        ? output
        : null;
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

  record MountInventory(Outcome outcome, int count, java.util.List<Mount> details) {}

  static MountInventory mountInventory(Context context) {
    var details = new ArrayList<Mount>();
    int count = 0;
    Outcome outcome = Outcome.complete;
    try {
      var manager = context.getSystemService(StorageManager.class);
      if (manager == null) outcome = Outcome.state_unavailable;
      else
        for (StorageVolume volume : manager.getStorageVolumes())
          if (volume.isRemovable() && !volume.isEmulated() && !volume.isPrimary()) {
            count++;
            if (details.size() < 32) details.add(mount(volume));
          }
    } catch (RuntimeException ignored) {
      outcome = Outcome.failed;
    }
    return new MountInventory(outcome, count, java.util.List.copyOf(details));
  }

  private static boolean isMassStorage(UsbDevice device) {
    if (device.getDeviceClass() == UsbConstants.USB_CLASS_MASS_STORAGE) return true;
    for (int i = 0; i < device.getInterfaceCount(); i++)
      if (device.getInterface(i).getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE)
        return true;
    return false;
  }

  private static Mount mount(StorageVolume volume) {
    String name = volume.getMediaStoreVolumeName();
    boolean mediaNamePresent = name != null && !name.isEmpty();
    String key = mediaNamePresent ? name : volume.getUuid();
    String state = volume.getState();
    return new Mount(
        key,
        state != null && VOLUME_STATES.contains(state) ? state : Environment.MEDIA_UNKNOWN,
        mediaNamePresent);
  }

  private void recordMount(Mount mount, Phase phase) {
    note(
        "storage.volume",
        "phase",
        phase,
        "volume",
        ordinal(mount.lookupKey()),
        "media_name_present",
        mount.mediaNamePresent(),
        "state",
        mount.state());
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
      recentStorage = new CrashQuery(System.currentTimeMillis(), primary, query, visited);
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
          "gallery_media_entries",
          accepted);
    }
  }

  void saf(String volume, boolean removable, Outcome outcome, int photos) {
    if (!detailed()) return;
    note(
        "storage.saf",
        "volume",
        ordinal(volume),
        "removable",
        removable,
        "outcome",
        outcome,
        "gallery_media_entries",
        photos);
  }

  private int ordinal(String volume) {
    return volume == null || volume.isEmpty()
        ? 0
        : history.ordinal(volume.toLowerCase(Locale.ROOT));
  }

  private void note(String event, Object... fields) {
    // Leave room to always report the scan result, even after many roots or volumes.
    if (rows.size() >= MAX_BATCH - 1 && !event.equals("storage.scan")) {
      omitted++;
      return;
    }
    String row = DiagnosticLog.storageRow(event, request, fields);
    if (row != null) rows.add(row);
  }

  private void publish() {
    if (!rows.isEmpty()) history.add(rows);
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
      case "storage.listeners" -> flag(input, output, "usb") && flag(input, output, "volumes");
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
                  "gallery_media_entries")
              && label(input, output, "query", OUTCOMES)
              && label(input, output, "validation", OUTCOMES);
      case "storage.saf" ->
          counts(input, output, "volume", "gallery_media_entries")
              && flag(input, output, "removable")
              && label(input, output, "outcome", OUTCOMES);
      case "storage.scan" ->
          label(input, output, "outcome", OUTCOMES)
              && counts(input, output, "gallery_media_entries", "omitted");
      case "storage.reprobe.open" -> true;
      case "storage.reprobe.request" ->
          positiveId(input, output, "import_open") && label(input, output, "mode", REPROBE_MODES);
      case "storage.reprobe.claim_start" -> integer(input, output, "volumes", 1, 2);
      case "storage.reprobe.claim_result", "storage.reprobe.release" ->
          label(input, output, "result", REPROBE_RESULTS);
      case "storage.reprobe.finish" -> label(input, output, "outcome", REPROBE_OUTCOMES);
      case "storage.reprobe.mount" ->
          label(input, output, "state", VOLUME_STATES)
              && counts(input, output, "volume")
              && flag(input, output, "admitted");
      default -> false;
    };
  }

  private static final Set<String> PHASES = labels(Phase.values());
  private static final Set<String> OUTCOMES = labels(Outcome.values());

  private static final Set<String> REPROBE_MODES = labels(Reprobe.Mode.values());
  private static final Set<String> REPROBE_RESULTS = labels(Reprobe.Result.values());
  private static final Set<String> REPROBE_OUTCOMES =
      Set.of(
          "UNSUPPORTED",
          "UNAVAILABLE",
          "OBSERVER_UNAVAILABLE",
          "SOURCE_REQUIRED",
          "READY",
          "BUSY",
          "CHANGED",
          "DENIED",
          "PERMISSION",
          "TIMEOUT",
          "FAILED",
          "CANCELLED");

  private static boolean positiveId(JSONObject in, JSONObject out, String key)
      throws JSONException {
    Object value = in.opt(key);
    if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() <= 0)
      return false;
    out.put(key, value);
    return true;
  }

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
