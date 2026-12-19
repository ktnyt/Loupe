package jp.nano.rawgallery;

import android.net.Uri;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import jp.nano.rawgallery.camera.StagedTransferBinding;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** The latest SD import, with exact item identity kept only in the active recorder. */
public final class SdImportLatency {
  static final String FILE = "sd-import-latency.json";
  static final int LIMIT = 32 * 1024;
  static final int PHOTO_LIMIT = 32;

  /** Values read synchronously from a photo. Never retain the gallery object in the recorder. */
  interface ObservedPhoto {
    Uri uri();

    MediaRevision mediaRevision();

    PhotoIdentity movedIdentity();

    boolean isCameraSyncDocument();

    boolean isArchived();
  }

  enum Storage {
    PERSISTED,
    LIVE_ONLY
  }

  public enum Action {
    SD_BUTTON,
    REMEMBERED_SD,
    FORMAT_CONFIRMATION,
    AUTOMATIC_SD
  }

  public enum End {
    COMPLETE,
    NO_CANDIDATES,
    INDEX_PENDING,
    FAILED,
    CANCELLED,
    REJECTED
  }

  public enum Stage {
    SOURCE_VERIFIED,
    SUBMITTED,
    CLAIMED,
    WORKER_STARTED
  }

  public static final class Input {
    private final DiagnosticLog.Recorder recorder;
    private final long ns = now();

    private Input(DiagnosticLog.Recorder recorder) {
      this.recorder = recorder;
    }
  }

  public static final class Attempt {
    private final DiagnosticLog.Recorder recorder;
    private final Action action;
    private final long inputNs;
    private final long id = DiagnosticLog.id();
    private final long[] stages = new long[Stage.values().length];
    private final List<Photo> photos = new ArrayList<>();
    private final Map<Key, Publication> keys = new HashMap<>();
    private final Map<String, Photo> staged = new HashMap<>();
    private final SdImportCatalog catalog = new SdImportCatalog();
    private volatile boolean hasKeys;
    private volatile String expectedDestination;
    private boolean destinationAmbiguous;
    private long listedNs, classifiedNs, endNs;
    private long listingMs, historyMs;
    private int listed, checked, known, candidates, saved, overflow;
    private End end;

    private Attempt(Input input, Action action) {
      recorder = input.recorder;
      inputNs = input.ns;
      this.action = action;
    }
  }

  private static final class Photo {
    private final int token;
    private final Publication intake;
    private final String targetVolume;
    private Publication destination;

    private Photo(
        int token, Attempt owner, long beganNs, String targetVolume, String epoch, long added) {
      this.token = token;
      this.targetVolume = targetVolume;
      intake = new Publication(owner, (token - 1) * 2, beganNs, epoch, added);
    }
  }

  /** Read at draw time only while this exact binding is in the active attempt. */
  public static final class Publication {
    private final Attempt attempt;
    private final long beginNs, added;
    private final int slot;
    private final String epoch;
    private DocumentProof documentProof;
    private long documentProofGeneration;
    private long returnedNs, verifiedNs, appliedNs, drawnNs, frameNs, unavailableNs, notVisibleNs;
    private long coverFrameNs;

    private Publication(Attempt attempt, int slot, long beginNs, String epoch, long added) {
      this.attempt = attempt;
      this.slot = slot;
      this.beginNs = beginNs;
      this.epoch = epoch;
      this.added = added;
    }
  }

  private record Key(String volume, long id) {}

  private record DocumentProof(Uri uri, PhotoIdentity identity) {}

  record ImageObservation(Publication publication, long proofGeneration, boolean cover) {
    static ImageObservation direct(Publication publication) {
      return publication == null ? null : new ImageObservation(publication, 0, false);
    }

    boolean current() {
      return stillBound(publication)
          && (proofGeneration == 0
              || publication.documentProof != null
                  && proofGeneration == publication.documentProofGeneration);
    }
  }

  private SdImportLatency() {}

  private static long now() {
    return SystemClock.elapsedRealtimeNanos();
  }

  public static Input input() {
    var recorder = DiagnosticLog.currentRecorder();
    return recorder == null ? null : new Input(recorder);
  }

  public static Attempt accept(Input input, Action action) {
    if (input == null) return null;
    synchronized (DiagnosticLog.class) {
      if (input.recorder != DiagnosticLog.currentRecorder()) return null;
      var old = input.recorder.sdImport;
      if (old != null && old.inputNs >= input.ns) return null;
      retire(old);
      var attempt = new Attempt(input, action);
      input.recorder.sdImport = attempt;
      input.recorder.sdRebuilds.enroll(attempt);
      changed(attempt);
      return attempt;
    }
  }

  // Release private lookup keys even when a stale worker or view still owns its handle.
  static void retire(Attempt attempt) {
    if (attempt == null) return;
    attempt.hasKeys = false;
    for (Publication publication : attempt.keys.values()) publication.documentProof = null;
    attempt.keys.clear();
    attempt.staged.clear();
    attempt.photos.clear();
    attempt.expectedDestination = null;
    attempt.catalog.clear();
  }

  public static void expectedDestination(Attempt attempt, String volume) {
    if (attempt == null) return;
    String normalized = storageVolume(volume);
    synchronized (DiagnosticLog.class) {
      if (!active(attempt) || attempt.end != null || attempt.destinationAmbiguous) return;
      if (normalized == null
          || (attempt.expectedDestination != null
              && !attempt.expectedDestination.equals(normalized))) {
        attempt.expectedDestination = null;
        attempt.destinationAmbiguous = true;
      } else {
        attempt.expectedDestination = normalized;
      }
    }
  }

  public static void destinationChanged(Attempt attempt) {
    expectedDestination(attempt, null);
  }

  private static String storageVolume(String volume) {
    if ("primary".equalsIgnoreCase(volume)
        || "external".equalsIgnoreCase(volume)
        || PhotoStorage.PRIMARY.equalsIgnoreCase(volume)) return PhotoStorage.PRIMARY;
    return VolumeUuid.normalize(volume);
  }

  /** Running rebuilds observed under one consent, including rebuilds before any import input. */
  static final class ActiveRebuilds {
    private final List<RebuildObservation> running = new ArrayList<>();
    private int omitted;

    void enroll(Attempt attempt) {
      attempt.catalog.carryInOverflow = omitted != 0;
      for (RebuildObservation observation : running) observation.enroll(attempt);
    }

    void clear() {
      running.clear();
      omitted = 0;
    }
  }

  static RebuildObservation rebuildStarted() {
    var recorder = DiagnosticLog.currentRecorder();
    if (recorder == null) return null;
    synchronized (DiagnosticLog.class) {
      if (recorder != DiagnosticLog.currentRecorder()) return null;
      var active = recorder.sdRebuilds;
      var observation =
          new RebuildObservation(recorder, active.running.size() < SdImportCatalog.ROW_LIMIT);
      if (observation.registered) active.running.add(observation);
      else active.omitted++;
      Attempt attempt = recorder.sdImport;
      if (attempt != null && observation.enroll(attempt)) changed(attempt);
      return observation;
    }
  }

  static final class RebuildObservation {
    private final DiagnosticLog.Recorder recorder;
    private final boolean registered;
    private final SdImportCatalog.Rebuild row = new SdImportCatalog.Rebuild(now());
    private Attempt attempt;

    private RebuildObservation(DiagnosticLog.Recorder recorder, boolean registered) {
      this.recorder = recorder;
      this.registered = registered;
    }

    private boolean enroll(Attempt latest) {
      attempt = null;
      if (latest.catalog.rebuilds.size() < SdImportCatalog.ROW_LIMIT) {
        attempt = latest;
        latest.catalog.rebuilds.add(row);
        return true;
      }
      if (latest.catalog.rebuildOverflow) return false;
      latest.catalog.rebuildOverflow = true;
      return true;
    }

    void scanStarted() {
      synchronized (DiagnosticLog.class) {
        if (!recording()) return;
        row.scanStart = now();
        retain();
      }
    }

    void scanReturned(int count) {
      synchronized (DiagnosticLog.class) {
        if (!recording()) return;
        row.scanEnd = now();
        row.scanCount = count;
        retain();
      }
    }

    void metadataStarted() {
      synchronized (DiagnosticLog.class) {
        if (!recording()) return;
        row.metadataStart = now();
        retain();
      }
    }

    void metadataFinished(
        long inspectMetadataNs,
        int inspectMetadataCount,
        long burstProbeNs,
        int burstProbeCount,
        long batchWriteNs,
        int batchWriteCount) {
      synchronized (DiagnosticLog.class) {
        if (!recording()) return;
        row.metadataEnd = now();
        row.metadataWork =
            new SdImportCatalog.MetadataWork(
                inspectMetadataNs,
                inspectMetadataCount,
                burstProbeNs,
                burstProbeCount,
                batchWriteNs,
                batchWriteCount);
        retain();
      }
    }

    void committed(int count) {
      synchronized (DiagnosticLog.class) {
        if (!recording()) return;
        row.commit = now();
        row.commitCount = count;
        retain();
      }
    }

    void unchanged() {
      synchronized (DiagnosticLog.class) {
        if (recording()) row.unchanged = true;
      }
    }

    void finished() {
      synchronized (DiagnosticLog.class) {
        if (!recording()) return;
        row.finish = now();
        if (registered) recorder.sdRebuilds.running.remove(this);
        else recorder.sdRebuilds.omitted--;
        retain();
        attempt = null;
      }
    }

    private boolean recording() {
      return recorder == DiagnosticLog.currentRecorder() && row.finish == 0;
    }

    private void retain() {
      if (active(attempt)) changed(attempt);
    }
  }

  private static boolean active(Attempt attempt) {
    return attempt != null
        && attempt.recorder == DiagnosticLog.currentRecorder()
        && attempt.recorder.sdImport == attempt;
  }

  private static void changed(Attempt attempt) {
    attempt.recorder.sdImportVersion++;
    attempt.recorder.wakeRetention();
  }

  public static void stage(Attempt attempt, Stage stage) {
    if (attempt == null) return;
    synchronized (DiagnosticLog.class) {
      if (!active(attempt) || attempt.end != null || attempt.stages[stage.ordinal()] != 0) return;
      attempt.stages[stage.ordinal()] = now();
      changed(attempt);
    }
  }

  public static void listing(Attempt attempt, int listed, long durationMs) {
    if (attempt == null) return;
    synchronized (DiagnosticLog.class) {
      if (!active(attempt) || attempt.end != null) return;
      attempt.listedNs = now();
      attempt.listed = listed;
      attempt.listingMs = durationMs;
      changed(attempt);
    }
  }

  public static void classified(
      Attempt attempt, int checked, int known, int candidates, long durationMs) {
    if (attempt == null) return;
    synchronized (DiagnosticLog.class) {
      if (!active(attempt) || attempt.end != null) return;
      attempt.classifiedNs = now();
      attempt.checked = checked;
      attempt.known = known;
      attempt.candidates = candidates;
      attempt.historyMs = durationMs;
      changed(attempt);
    }
  }

  public static void end(Attempt attempt, End end, int saved) {
    if (attempt == null) return;
    synchronized (DiagnosticLog.class) {
      if (!active(attempt) || attempt.end != null) return;
      attempt.end = end;
      attempt.endNs = now();
      attempt.saved = saved;
      changed(attempt);
    }
  }

  private static Key media(Uri uri, boolean gallery) {
    if (uri == null || !"content".equals(uri.getScheme()) || !"media".equals(uri.getAuthority()))
      return null;
    List<String> parts = uri.getPathSegments();
    boolean file = parts.size() == 3 && parts.get(1).equals("file");
    boolean image =
        parts.size() == 4 && parts.get(1).equals("images") && parts.get(2).equals("media");
    if (gallery ? !file : !file && !image) return null;
    String volume = parts.get(0).toLowerCase(Locale.ROOT);
    if (volume.equals("external")) {
      if (!gallery) return null;
      volume = PhotoStorage.PRIMARY;
    }
    try {
      long id = Long.parseLong(parts.get(parts.size() - 1));
      return id > 0 ? new Key(volume, id) : null;
    } catch (NumberFormatException invalid) {
      return null;
    }
  }

  private static Publication matchingRevision(Attempt attempt, MediaRevision revision) {
    if (revision == null) return null;
    Publication found = attempt.keys.get(media(revision.canonical(), false));
    return found != null
            && Objects.equals(found.epoch, revision.epoch())
            && found.added == revision.added()
        ? found
        : null;
  }

  private static Publication matching(Attempt attempt, ObservedPhoto photo) {
    Key direct = media(photo.uri(), true);
    var revision = photo.mediaRevision();
    if (direct != null) {
      if (revision == null) return attempt.keys.get(direct);
      if (!direct.equals(media(revision.canonical(), false))) return null;
      return matchingRevision(attempt, revision);
    }
    Publication found = matchingRevision(attempt, revision);
    DocumentProof proof = found == null ? null : found.documentProof;
    return proof != null
            && proof.uri.equals(photo.uri())
            && proof.identity.equals(photo.movedIdentity())
        ? found
        : null;
  }

  /** Accept only the successful file-descriptor witness from the existing move identity check. */
  static void documentVerified(
      ObservedPhoto display, MediaRevision revision, PhotoIdentity identity) {
    updateDocument(display, revision, identity);
  }

  static void documentUnproved(ObservedPhoto display, MediaRevision revision) {
    updateDocument(display, revision, null);
  }

  private static void updateDocument(
      ObservedPhoto display, MediaRevision revision, PhotoIdentity identity) {
    var recorder = DiagnosticLog.currentRecorder();
    if (recorder == null || !display.isCameraSyncDocument()) return;
    synchronized (DiagnosticLog.class) {
      Attempt attempt = recorder.sdImport;
      if (!active(attempt)) return;
      Publication found = matchingRevision(attempt, revision);
      if (found == null) return;
      if (identity == null) {
        if (found.documentProof != null && found.documentProof.uri.equals(display.uri()))
          found.documentProof = null;
        return;
      }
      var proof = new DocumentProof(display.uri(), identity);
      if (!proof.equals(found.documentProof)) {
        found.documentProof = proof;
        found.documentProofGeneration++;
      }
    }
  }

  public static Publication intake(
      Attempt attempt,
      Uri published,
      String stagedId,
      String targetVolume,
      String epoch,
      long added) {
    if (attempt == null) return null;
    Key key = media(published, false);
    if (key == null || epoch == null || epoch.isEmpty() || added < 0) return null;
    synchronized (DiagnosticLog.class) {
      if (!active(attempt) || attempt.end != null || attempt.keys.containsKey(key)) return null;
      if (attempt.photos.size() == PHOTO_LIMIT) {
        if (attempt.overflow < Integer.MAX_VALUE) {
          attempt.overflow++;
          changed(attempt);
        }
        return null;
      }
      var photo = new Photo(attempt.photos.size() + 1, attempt, now(), targetVolume, epoch, added);
      attempt.photos.add(photo);
      attempt.keys.put(key, photo.intake);
      attempt.hasKeys = true;
      if (stagedId != null && targetVolume != null) attempt.staged.put(stagedId, photo);
      changed(attempt);
      return photo.intake;
    }
  }

  public static void published(Publication publication) {
    if (publication == null) return;
    synchronized (DiagnosticLog.class) {
      if (!active(publication.attempt) || publication.returnedNs != 0) return;
      publication.returnedNs = now();
      changed(publication.attempt);
    }
  }

  public static void verified(Publication publication) {
    if (publication == null) return;
    synchronized (DiagnosticLog.class) {
      if (!active(publication.attempt) || publication.verifiedNs != 0) return;
      publication.verifiedNs = now();
      changed(publication.attempt);
    }
  }

  static Publication destination(
      StagedTransferBinding staged,
      Uri target,
      String targetVolume,
      boolean publishing,
      String targetEpoch,
      long targetAdded) {
    var recorder = DiagnosticLog.currentRecorder();
    if (recorder == null
        || staged.sourceUri() == null
        || targetEpoch == null
        || targetEpoch.isEmpty()
        || targetAdded < 0) return null;
    Key from = media(Uri.parse(staged.sourceUri()), false), to = media(target, false);
    if (from == null
        || to == null
        || from.equals(to)
        || to.volume.equalsIgnoreCase(staged.sourceVolume())
        || !to.volume.equalsIgnoreCase(staged.volume())
        || !to.volume.equalsIgnoreCase(targetVolume)) return null;
    synchronized (DiagnosticLog.class) {
      Attempt attempt = recorder.sdImport;
      if (!active(attempt)) return null;
      Photo photo = attempt.staged.get(staged.id());
      if (photo == null
          || attempt.keys.get(from) != photo.intake
          || photo.intake.verifiedNs == 0
          || !to.volume.equalsIgnoreCase(photo.targetVolume)
          || !Objects.equals(staged.epoch(), photo.intake.epoch)
          || staged.added() != photo.intake.added) return null;
      Publication old = photo.destination;
      if (old != null) {
        if (attempt.keys.get(to) == old
            && !publishing
            && old.added == targetAdded
            && old.epoch.equals(targetEpoch)) return old;
        if (old.verifiedNs != 0) return null;
        old.documentProof = null;
        attempt.keys.values().remove(old);
      }
      if (attempt.keys.containsKey(to)) return null;
      photo.destination =
          new Publication(
              attempt, photo.intake.slot + 1, publishing ? now() : 0, targetEpoch, targetAdded);
      attempt.keys.put(to, photo.destination);
      changed(attempt);
      return photo.destination;
    }
  }

  static Publication match(ObservedPhoto photo) {
    var observation = observe(photo);
    return observation == null ? null : observation.publication;
  }

  static ImageObservation observe(ObservedPhoto photo) {
    return observe(photo, false);
  }

  static ImageObservation observeCover(ObservedPhoto photo) {
    return observe(photo, true);
  }

  private static ImageObservation observe(ObservedPhoto photo, boolean cover) {
    var recorder = DiagnosticLog.currentRecorder();
    if (recorder == null) return null;
    synchronized (DiagnosticLog.class) {
      return observation(recorder.sdImport, photo, cover);
    }
  }

  private static ImageObservation observation(Attempt attempt, ObservedPhoto photo) {
    return observation(attempt, photo, false);
  }

  private static ImageObservation observation(Attempt attempt, ObservedPhoto photo, boolean cover) {
    if (!active(attempt) || attempt.keys.isEmpty()) return null;
    Publication found = matching(attempt, photo);
    if (found == null) return null;
    return new ImageObservation(
        found,
        "media".equals(photo.uri().getAuthority()) ? 0 : found.documentProofGeneration,
        cover);
  }

  /**
   * Captures read rows for this attempt against live bindings, with two slots per tracked photo.
   */
  static final class IndexObservations {
    private final DiagnosticLog.Recorder recorder;
    private final long readNs = now();
    private final Attempt readAttempt;
    private final boolean aggregateAtRead, destinationAtRead;
    private final ImageObservation[] loaded = new ImageObservation[PHOTO_LIMIT * 2];
    private final Publication[] weak;
    private Attempt attempt;
    private int destinationRows, unknownLocalRows;
    private boolean applied;

    private IndexObservations(DiagnosticLog.Recorder recorder) {
      this.recorder = recorder;
      readAttempt = recorder.sdImport;
      aggregateAtRead =
          readAttempt != null && readAttempt.catalog.applies.size() < SdImportCatalog.ROW_LIMIT;
      destinationAtRead = aggregateAtRead && readAttempt.expectedDestination != null;
      weak = aggregateAtRead ? new Publication[PHOTO_LIMIT * 2] : null;
    }

    void read(ObservedPhoto photo) {
      Attempt current = recorder.sdImport;
      if (current == null) return;
      if (destinationAtRead && current == readAttempt) {
        String destination = current.expectedDestination;
        if (destination != null && !photo.isArchived()) {
          String volume = localVolume(photo.uri());
          if (volume == null) unknownLocalRows++;
          else if (volume.equals(destination)) destinationRows++;
        }
      }
      if (!current.hasKeys) return;
      synchronized (DiagnosticLog.class) {
        if (recorder != DiagnosticLog.currentRecorder()) return;
        Attempt latest = recorder.sdImport;
        if (attempt != latest) {
          Arrays.fill(loaded, null);
          if (weak != null) Arrays.fill(weak, null);
          attempt = latest;
        }
        boolean aggregate = aggregateAtRead && latest == readAttempt;
        var observation = observation(attempt, photo);
        if (observation != null) loaded[observation.publication.slot] = observation;
        else if (aggregate && latest.hasKeys) {
          Key key = media(photo.uri(), true);
          if (key == null && photo.mediaRevision() != null)
            key = media(photo.mediaRevision().canonical(), false);
          Publication candidate = latest.keys.get(key);
          if (candidate != null) weak[candidate.slot] = candidate;
        }
      }
    }

    void applied() {
      applied(0, false, false, false);
    }

    void applied(int rows, boolean albumFiltered, boolean cameraFiltered) {
      applied(rows, albumFiltered, cameraFiltered, true);
    }

    private void applied(int rows, boolean albumFiltered, boolean cameraFiltered, boolean catalog) {
      synchronized (DiagnosticLog.class) {
        if (recorder != DiagnosticLog.currentRecorder() || applied) return;
        applied = true;
        Attempt latest = recorder.sdImport;
        if (latest == null) return;
        long timestamp = now();
        boolean saveCatalog = catalog && latest.catalog.applies.size() < SdImportCatalog.ROW_LIMIT;
        boolean matchCoverage = saveCatalog && aggregateAtRead && latest == readAttempt;
        boolean changed = false;
        int exactIntake = 0, exactDestination = 0, weakUnmatched = 0;
        for (int slot = 0; slot < loaded.length; slot++) {
          ImageObservation observation = loaded[slot];
          if (observation != null && observation.current()) {
            Publication publication = observation.publication;
            if (publication.appliedNs == 0) {
              publication.appliedNs = timestamp;
              changed = true;
            }
            if (matchCoverage) {
              if (slot % 2 == 0) exactIntake++;
              else exactDestination++;
            }
          } else if (matchCoverage
              && ((observation != null && stillBound(observation.publication))
                  || (weak[slot] != null && stillBound(weak[slot])))) {
            // A withdrawn document proof still leaves a locator sighting for a live binding.
            weakUnmatched++;
          }
        }
        if (saveCatalog) {
          boolean known = matchCoverage && destinationAtRead && latest.expectedDestination != null;
          var coverage =
              !known
                  ? SdImportCatalog.Coverage.UNKNOWN
                  : unknownLocalRows == 0
                      ? SdImportCatalog.Coverage.COMPLETE
                      : SdImportCatalog.Coverage.PARTIAL;
          latest.catalog.applies.add(
              new SdImportCatalog.Apply(
                  readNs < latest.inputNs ? 0 : readNs,
                  timestamp,
                  rows,
                  albumFiltered,
                  cameraFiltered,
                  coverage,
                  known ? destinationRows : 0,
                  known ? unknownLocalRows : 0,
                  matchCoverage,
                  exactIntake,
                  exactDestination,
                  weakUnmatched));
          changed = true;
        } else if (catalog && !latest.catalog.applyOverflow) {
          latest.catalog.applyOverflow = true;
          changed = true;
        }
        if (changed) changed(latest);
      }
    }
  }

  private static String localVolume(Uri uri) {
    if (uri == null || !"content".equals(uri.getScheme())) return null;
    if ("media".equals(uri.getAuthority())) {
      List<String> parts = uri.getPathSegments();
      return parts.isEmpty() ? null : storageVolume(parts.get(0));
    }
    if (!"com.android.externalstorage.documents".equals(uri.getAuthority())) return null;
    try {
      String id = DocumentsContract.getDocumentId(uri);
      int separator = id.indexOf(':');
      return separator <= 0 ? null : storageVolume(id.substring(0, separator));
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  static IndexObservations indexObservations() {
    var recorder = DiagnosticLog.currentRecorder();
    if (recorder == null) return null;
    synchronized (DiagnosticLog.class) {
      return recorder == DiagnosticLog.currentRecorder() ? new IndexObservations(recorder) : null;
    }
  }

  private static boolean stillBound(Publication publication) {
    return active(publication.attempt) && publication.attempt.keys.containsValue(publication);
  }

  static void frame(Publication publication, long drawn, long committed) {
    frameObserved(ImageObservation.direct(publication), drawn, committed);
  }

  static void frameObserved(ImageObservation observation, long drawn, long committed) {
    if (observation == null) return;
    synchronized (DiagnosticLog.class) {
      Publication publication = observation.publication;
      if (!observation.current()) return;
      if (observation.cover) {
        if (publication.coverFrameNs != 0) return;
        publication.coverFrameNs = committed;
      } else {
        if (publication.frameNs != 0) return;
        publication.drawnNs = drawn;
        publication.frameNs = committed;
      }
      changed(publication.attempt);
    }
  }

  static void frameUnavailable(ImageObservation observation) {
    if (observation == null || observation.cover) return;
    synchronized (DiagnosticLog.class) {
      Publication publication = observation.publication;
      if (!observation.current() || publication.frameNs != 0 || publication.unavailableNs != 0)
        return;
      publication.unavailableNs = now();
      changed(publication.attempt);
    }
  }

  static void notVisible(ImageObservation observation) {
    if (observation == null || observation.cover) return;
    synchronized (DiagnosticLog.class) {
      Publication publication = observation.publication;
      if (!observation.current() || publication.frameNs != 0 || publication.notVisibleNs != 0)
        return;
      publication.notVisibleNs = now();
      changed(publication.attempt);
    }
  }

  // Called with the recorder producer lock, never from a camera or gallery I/O boundary.
  static byte[] snapshot(Attempt attempt, String session, String consent, Storage storage) {
    try {
      var photos = new JSONArray();
      for (Photo photo : attempt.photos) {
        Publication cover = firstCover(photo);
        var row =
            new JSONObject()
                .put("token", photo.token)
                .put("intake", encode(photo.intake, cover == photo.intake));
        if (photo.destination != null)
          row.put("destination", encode(photo.destination, cover == photo.destination));
        photos.put(row);
      }
      var doc =
          new JSONObject()
              .put("schema", 1)
              .put("session", session)
              .put("consent", consent)
              .put("storage", storage.name())
              .put("attempt", attempt.id)
              .put("action", attempt.action.name())
              .put("input_ns", attempt.inputNs)
              .put("observed_ns", now())
              .put("source_verified_ns", attempt.stages[0])
              .put("submitted_ns", attempt.stages[1])
              .put("claimed_ns", attempt.stages[2])
              .put("worker_ns", attempt.stages[3])
              .put("listed_ns", attempt.listedNs)
              .put("classified_ns", attempt.classifiedNs)
              .put("listing_ms", attempt.listingMs)
              .put("history_ms", attempt.historyMs)
              .put("listed", attempt.listed)
              .put("checked", attempt.checked)
              .put("known", attempt.known)
              .put("candidates", attempt.candidates)
              .put("saved", attempt.saved)
              .put("overflow", attempt.overflow)
              .put("end", attempt.end == null ? "OPEN" : attempt.end.name())
              .put("end_ns", attempt.endNs)
              .put("photos", photos)
              .put("catalog", attempt.catalog.encode(attempt.inputNs));
      byte[] bytes = doc.toString().getBytes(StandardCharsets.UTF_8);
      return bytes.length <= LIMIT ? bytes : null;
    } catch (JSONException error) {
      return null;
    }
  }

  private static Publication firstCover(Photo photo) {
    var intake =
        photo.intake.verifiedNs == 0 || photo.intake.coverFrameNs == 0 ? null : photo.intake;
    var dest = photo.destination;
    return dest != null
            && dest.verifiedNs != 0
            && dest.coverFrameNs != 0
            && (intake == null || dest.coverFrameNs < intake.coverFrameNs)
        ? dest
        : intake;
  }

  private static JSONObject encode(Publication publication, boolean cover) throws JSONException {
    JSONObject result =
        new JSONObject()
            .put("begin_ns", publication.beginNs)
            .put("returned_ns", publication.returnedNs)
            .put("verified_ns", publication.verifiedNs)
            .put("applied_ns", publication.verifiedNs == 0 ? 0 : publication.appliedNs)
            .put("drawn_ns", publication.verifiedNs == 0 ? 0 : publication.drawnNs)
            .put("frame_ns", publication.verifiedNs == 0 ? 0 : publication.frameNs)
            .put(
                "frame_unavailable_ns", publication.verifiedNs == 0 ? 0 : publication.unavailableNs)
            .put("not_visible_ns", publication.verifiedNs == 0 ? 0 : publication.notVisibleNs);
    if (cover) result.put("cover_frame_ns", publication.coverFrameNs);
    return result;
  }

  static void persist(File folder, byte[] bytes) throws IOException {
    var directory = folder.toPath();
    if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
      throw new IOException("SD retention directory");
    var temporary = directory.resolve(FILE + ".tmp");
    Files.deleteIfExists(temporary);
    Files.createFile(temporary);
    try {
      Files.write(temporary, bytes, LinkOption.NOFOLLOW_LINKS);
      Files.move(
          temporary,
          directory.resolve(FILE),
          StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  static void purge(File folder) throws IOException {
    var path = folder.toPath();
    if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return;
    Exception first = null;
    for (String name : List.of(FILE + ".tmp", FILE)) {
      try {
        Files.deleteIfExists(path.resolve(name));
      } catch (IOException | SecurityException error) {
        if (first == null) first = error;
        else first.addSuppressed(error);
      }
    }
    if (first instanceof IOException error) throw error;
    if (first instanceof SecurityException error) throw error;
  }

  static JSONObject export(byte[] bytes, Map<String, Integer> sessions) {
    if (bytes == null || bytes.length == 0 || bytes.length > LIMIT) return null;
    try {
      var raw = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
      String session = raw.getString("session");
      if (!UUID.fromString(session).toString().equals(session)) return null;
      if (integer(raw, "schema", 1, 1) != 1) return null;
      long input = integer(raw, "input_ns", 1, Long.MAX_VALUE);
      long observed = integer(raw, "observed_ns", input, Long.MAX_VALUE);
      var result =
          new JSONObject()
              .put("schema", 1)
              .put("attempt", integer(raw, "attempt", 1, Long.MAX_VALUE))
              .put("storage", Storage.valueOf(raw.getString("storage")).name())
              .put("action", Action.valueOf(raw.getString("action")).name())
              .put("input_ns", input)
              .put("observed_ns", observed);
      long previous = input;
      for (String name :
          List.of(
              "source_verified_ns",
              "submitted_ns",
              "claimed_ns",
              "worker_ns",
              "listed_ns",
              "classified_ns",
              "end_ns")) {
        long value = time(raw, name, input, observed);
        if (value != 0 && value < previous) return null;
        if (value != 0) previous = value;
        result.put(name, value);
      }
      String end = raw.getString("end");
      if (!"OPEN".equals(end)) end = End.valueOf(end).name();
      if ("OPEN".equals(end) != (result.getLong("end_ns") == 0)) return null;
      result.put("end", end);
      for (String name : List.of("listed", "checked", "known", "candidates", "saved", "overflow"))
        result.put(name, integer(raw, name, 0, Integer.MAX_VALUE));
      for (String name : List.of("listing_ms", "history_ms"))
        result.put(name, integer(raw, name, 0, (observed - input) / 1_000_000 + 1));
      JSONArray rows = raw.getJSONArray("photos");
      if (rows.length() > PHOTO_LIMIT
          || (result.getLong("overflow") > 0 && rows.length() != PHOTO_LIMIT)) return null;
      var photos = new JSONArray();
      var slots = new ArrayList<SdImportCatalog.SlotTimes>(rows.length());
      for (int i = 0; i < rows.length(); i++) {
        JSONObject row = rows.getJSONObject(i);
        long token = integer(row, "token", i + 1, i + 1);
        JSONObject intake = publication(row.getJSONObject("intake"), input, observed, true);
        long intakeBegin = intake.getLong("begin_ns");
        long terminal = result.getLong("end_ns");
        if (terminal != 0 && intakeBegin > terminal) return null;
        var resultRow = new JSONObject().put("token", token).put("intake", intake);
        long destinationEarliest = 0;
        if (row.has("destination")) {
          destinationEarliest = intake.getLong("verified_ns");
          if (destinationEarliest == 0) return null;
          resultRow.put(
              "destination",
              publication(row.getJSONObject("destination"), destinationEarliest, observed, false));
        }
        slots.add(new SdImportCatalog.SlotTimes(intakeBegin, destinationEarliest));
        JSONObject destination = resultRow.optJSONObject("destination");
        if (intake.has("cover_frame_ns")
            && destination != null
            && destination.has("cover_frame_ns")) return null;
        long first = intake.getLong("frame_ns");
        long finalFrame = destination == null ? 0 : destination.getLong("frame_ns");
        String origin = first == 0 ? "UNKNOWN" : "INTAKE";
        if (finalFrame != 0 && (first == 0 || finalFrame < first)) {
          first = finalFrame;
          origin = "DESTINATION";
        }
        resultRow.put("first_observed_frame_ns", first).put("first_observed_origin", origin);
        photos.put(resultRow);
      }
      result.put("photos", photos);
      if (raw.has("catalog"))
        result.put(
            "catalog",
            SdImportCatalog.sanitize(raw.getJSONObject("catalog"), input, observed, slots));
      result.put("session", sessions.computeIfAbsent(session, ignored -> sessions.size() + 1));
      return result;
    } catch (JSONException | IllegalArgumentException | StackOverflowError invalid) {
      return null;
    }
  }

  static boolean sameConsent(byte[] bytes, String consent) {
    if (bytes == null || bytes.length == 0 || bytes.length > LIMIT || consent == null) return false;
    try {
      return consent.equals(
          new JSONObject(new String(bytes, StandardCharsets.UTF_8)).getString("consent"));
    } catch (JSONException | StackOverflowError invalid) {
      return false;
    }
  }

  private static JSONObject publication(JSONObject raw, long input, long observed, boolean intake)
      throws JSONException {
    var result = new JSONObject();
    for (String name :
        List.of(
            "begin_ns",
            "returned_ns",
            "verified_ns",
            "applied_ns",
            "drawn_ns",
            "frame_ns",
            "frame_unavailable_ns",
            "not_visible_ns")) result.put(name, time(raw, name, input, observed));
    long begin = result.getLong("begin_ns"), returned = result.getLong("returned_ns");
    long verified = result.getLong("verified_ns"), applied = result.getLong("applied_ns");
    long draw = result.getLong("drawn_ns"), frame = result.getLong("frame_ns");
    long unavailable = result.getLong("frame_unavailable_ns");
    long notVisible = result.getLong("not_visible_ns");
    if (intake && begin == 0
        || returned != 0 && (begin == 0 || returned < begin)
        || verified != 0 && begin != 0 && (returned == 0 || verified < returned)
        || verified == 0 && (applied != 0 || frame != 0 || unavailable != 0 || notVisible != 0)
        || applied != 0 && applied < begin
        || (frame == 0) != (draw == 0)
        || frame != 0 && (draw < begin || draw > frame)
        || unavailable != 0 && unavailable < begin
        || notVisible != 0 && notVisible < begin) throw new JSONException("SD publication order");
    if (raw.has("cover_frame_ns")) {
      if (verified == 0) throw new JSONException("SD cover frame");
      result.put(
          "cover_frame_ns", integer(raw, "cover_frame_ns", Math.max(input, begin), observed));
    }
    return result.put(
        "frame_state",
        frame != 0
            ? applied == 0 || applied > draw ? "INDEX_UNKNOWN" : "OBSERVED"
            : verified == 0
                ? "UNVERIFIED"
                : unavailable != 0
                    ? "FRAME_UNAVAILABLE"
                    : notVisible != 0
                        ? "NOT_VISIBLE_OBSERVED"
                        : applied != 0 ? "INDEXED_NOT_DRAWN" : "NOT_OBSERVED");
  }

  static long time(JSONObject row, String key, long start, long end) throws JSONException {
    long n = integer(row, key, 0, end);
    if (n != 0 && n < start) throw new JSONException("SD time");
    return n;
  }

  static long integer(JSONObject row, String key, long min, long max) throws JSONException {
    return integer(row.get(key), min, max);
  }

  static long integer(Object o, long min, long max) throws JSONException {
    if (!(o instanceof Integer || o instanceof Long)) throw new JSONException("SD integer");
    long n = ((Number) o).longValue();
    if (n < min || n > max) throw new JSONException("SD bounds");
    return n;
  }
}
