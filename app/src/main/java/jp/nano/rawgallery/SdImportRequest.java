package jp.nano.rawgallery;

import android.content.Context;
import android.net.Uri;
import java.util.Objects;
import jp.nano.rawgallery.camera.MountedCameraCard;
import jp.nano.rawgallery.camera.SdSourceRegistrations;

/** Revalidate the same SD selection after each asynchronous step, including permission dialogs. */
record SdImportRequest(
    Uri tree,
    String target,
    String destination,
    String kinds,
    long generation,
    boolean picked,
    String previousRegistration,
    boolean rememberFormats,
    SdImportLatency.Attempt latency) {
  SdImportRequest(
      Uri tree,
      String target,
      String destination,
      String kinds,
      long generation,
      boolean picked,
      String previousRegistration,
      boolean rememberFormats) {
    this(
        tree,
        target,
        destination,
        kinds,
        generation,
        picked,
        previousRegistration,
        rememberFormats,
        null);
  }

  SdImportRequest(
      Uri tree,
      String target,
      String destination,
      String kinds,
      long generation,
      boolean picked,
      String previousRegistration) {
    this(tree, target, destination, kinds, generation, picked, previousRegistration, false);
  }

  SdImportRequest withKinds(String kinds, boolean remember) {
    return new SdImportRequest(
        tree,
        target,
        destination,
        kinds,
        generation,
        picked,
        previousRegistration,
        remember,
        latency);
  }

  SdImportRequest withLatency(SdImportLatency.Attempt attempt) {
    return new SdImportRequest(
        tree,
        target,
        destination,
        kinds,
        generation,
        picked,
        previousRegistration,
        rememberFormats,
        attempt);
  }

  enum Selection {
    CURRENT,
    CHANGED,
    PICK_FOLDER
  }

  Selection selection(Context context) {
    if (!matchesSelection(
        PhotoStorage.selected(context),
        MountedCameraCard.detachGeneration(),
        picked ? SdSourceRegistrations.latest(context) : null)) return Selection.CHANGED;
    if (!picked && !CameraQuickImportSources.matchesRegisteredSelection(context, tree))
      return Selection.PICK_FOLDER;
    return Selection.CURRENT;
  }

  boolean matchesSelection(String selected, long currentGeneration, String registration) {
    return generation == currentGeneration
        && destination != null
        && destination.equals(selected)
        && (!picked || Objects.equals(previousRegistration, registration));
  }
}
