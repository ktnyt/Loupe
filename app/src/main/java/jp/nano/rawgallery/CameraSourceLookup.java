package jp.nano.rawgallery;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.usb.UsbDevice;
import java.io.IOException;
import jp.nano.rawgallery.camera.Camera;
import jp.nano.rawgallery.camera.CameraCardRouting;
import jp.nano.rawgallery.camera.CameraUsb;
import jp.nano.rawgallery.camera.HistoryDb;
import jp.nano.rawgallery.camera.MediaTypes;
import jp.nano.rawgallery.camera.MountedCameraCard;
import jp.nano.rawgallery.camera.SdManualFormats;
import jp.nano.rawgallery.camera.SdSourceRegistrations;
import jp.nano.rawgallery.camera.UsbMassStorage;

/** One discovery attempt. Recheck the destination, attachment and USB device before using it. */
record CameraSourceLookup(
    String destination, String expectedTarget, long detachGeneration, boolean manualSd) {
  boolean sdOnly() {
    return manualSd || expectedTarget != null;
  }

  boolean matchesDestination(String selected, String retryDestination) {
    return destination.equals(selected)
        && (retryDestination == null || retryDestination.equals(destination))
        && (expectedTarget == null || expectedTarget.equals(destination));
  }

  boolean preferUsb(boolean connected) {
    return !sdOnly() && connected;
  }

  enum Route {
    READY_SD,
    PICK_SD,
    LOOKUP_FAILED,
    WIFI,
    CHOOSE_WIFI,
    REGISTER
  }

  record Result(
      CameraSourceLookup lookup,
      CameraQuickImportSources.Sources sources,
      String kinds,
      String destinationFailure) {
    // Called only after a fresh USB check and after handling automatic SD open.
    Route route(CameraQuickImportSources.SdSource validated) {
      var inspected = sources == null ? null : sources.sdSource;
      if (validated != null && validated.reachableTree() != null) return Route.READY_SD;
      if (lookup.sdOnly()
          || inspected != null
              && (inspected.reachableTree() != null
                  || inspected.state() == CameraQuickImportSources.SdState.AMBIGUOUS
                  || validated.state() == CameraQuickImportSources.SdState.AMBIGUOUS))
        return Route.PICK_SD;
      if (sources == null) return Route.LOOKUP_FAILED;
      return switch (sources.profiles.size()) {
        case 0 -> Route.REGISTER;
        case 1 -> Route.WIFI;
        default -> Route.CHOOSE_WIFI;
      };
    }
  }

  interface SdDiscovery {
    CameraQuickImportSources.Sources inspect(
        Context context, boolean sdOnly, android.os.CancellationSignal cancellation)
        throws IOException;
  }

  record UsbObservation(
      UsbDevice device, boolean granted, boolean genericReader, boolean available) {}

  static UsbObservation observeUsb(Context context) {
    try {
      var devices = CameraUsb.devices(context).values();
      UsbDevice device =
          devices.stream()
              .filter(CameraUsb::supported)
              .min(
                  java.util.Comparator.<UsbDevice, Boolean>comparing(d -> !CameraUsb.knownCamera(d))
                      .thenComparing(UsbDevice::getDeviceName))
              .orElse(null);
      boolean genericReader =
          devices.stream()
              .anyMatch(
                  d -> !CameraUsb.knownCamera(d) && UsbMassStorage.Companion.isMassStorage(d));
      boolean granted = device != null && CameraUsb.hasPermission(context, device);
      return new UsbObservation(device, granted, genericReader, true);
    } catch (RuntimeException unavailable) {
      return new UsbObservation(null, false, false, false);
    }
  }

  static String observedSdTarget(UsbObservation observation, String selected) {
    return observation.genericReader() && !PhotoStorage.PRIMARY.equals(selected) ? selected : null;
  }

  static String guardedSdTarget(UsbDevice device, String selected) {
    if (device == null) return null;
    var route =
        CameraCardRouting.route(
            UsbMassStorage.Companion.isMassStorage(device),
            CameraUsb.knownCamera(device),
            !PhotoStorage.PRIMARY.equals(selected));
    return route == CameraCardRouting.Route.MOUNTED_SOURCE ? selected : null;
  }

  static Result inspect(
      Context context,
      SharedPreferences settings,
      SdDiscovery sdDiscovery,
      boolean manualSd,
      String attachedSdTarget,
      boolean automatic,
      android.os.CancellationSignal cancellation) {
    UsbObservation observation = observeUsb(context);
    if (!observation.available()) return null;
    String destination = PhotoStorage.selected(context);
    UsbDevice usb = observation.device();
    String expectedTarget =
        attachedSdTarget != null
            ? attachedSdTarget
            : manualSd
                ? observedSdTarget(observation, destination)
                : guardedSdTarget(usb, destination);
    CameraSourceLookup lookup =
        new CameraSourceLookup(
            destination, expectedTarget, MountedCameraCard.detachGeneration(), manualSd);
    if (lookup.preferUsb(usb != null)) return new Result(lookup, null, null, null);
    CameraQuickImportSources.Sources sources = null;
    try {
      sources = sdDiscovery.inspect(context.getApplicationContext(), lookup.sdOnly(), cancellation);
    } catch (IOException | RuntimeException unavailable) {
      DiagnosticLog.exception(
          "camera.source_lookup", cancellation.isCanceled() ? "cancelled" : "failed", unavailable);
    }
    if (automatic) {
      String destinationFailure = null;
      if (sources != null && SdSourceRegistrations.volumeUuid(sources.sd) != null) {
        try {
          PhotoStorage.requireWritable(context, destination);
        } catch (PhotoStorage.Unavailable unavailable) {
          destinationFailure = unavailable.getMessage();
        }
      }
      return new Result(lookup, sources, null, destinationFailure);
    }
    String kinds;
    if (lookup.expectedTarget() != null) {
      kinds =
          requestedUsbKinds(
              context, settings, guardedSdTarget(usb, lookup.destination()) != null ? usb : null);
    } else {
      kinds = lookup.manualSd() ? SdManualFormats.DEFAULT_KINDS : null;
    }
    return new Result(lookup, sources, kinds, null);
  }

  static String requestedUsbKinds(Context context, SharedPreferences settings, UsbDevice device) {
    String configured = configuredUsbKinds(context, device);
    return configured == null
        ? settings.getString("initial_kinds", SdManualFormats.DEFAULT_KINDS)
        : configured;
  }

  private static String configuredUsbKinds(Context context, UsbDevice device) {
    if (device != null)
      try {
        if (CameraUsb.hasPermission(context, device)) {
          String model = device.getProductName();
          String serial = device.getSerialNumber();
          Camera camera =
              HistoryDb.Companion.get(context)
                  .findCamera(model == null ? "USB Camera" : model, serial == null ? "" : serial);
          if (camera != null) return MediaTypes.INSTANCE.kindsToString(camera.getDefaultKinds());
        }
      } catch (RuntimeException unavailable) {
      }
    return null;
  }
}
