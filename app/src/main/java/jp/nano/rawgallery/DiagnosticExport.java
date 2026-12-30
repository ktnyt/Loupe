package jp.nano.rawgallery;

import android.content.Context;
import android.util.JsonReader;
import android.util.JsonToken;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import jp.nano.rawgallery.DiagnosticArchive.Entry;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** A ZIP contains reconstructed diagnostic data, with no copy of the source file bytes. */
final class DiagnosticExport {
  static final String UNKNOWN_PRIMARY_EXCEPTION = "unknown";
  static final int EVENT_FILE_LIMIT = 2 * 1024 * 1024;
  static final int CRASH_FILE_LIMIT = DiagnosticCrashHandler.FILE_LIMIT;
  private static final int CRASH_JSON_DEPTH = 4;
  private static final int EVENT_LINE_LIMIT = 8192;
  private static final Pattern SESSION =
      Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
  private static final String[] EVENT_FILES = {"previous.jsonl", "events.jsonl"};
  private static final String CRASH_FILE = "last-crash.json";
  private static final Set<String> VIEWER_EVENTS =
      Set.of(
          "viewer.open",
          "viewer.start",
          "viewer.decoded",
          "viewer.bind",
          "viewer.draw",
          "viewer.frame_commit",
          "viewer.end");
  private static final Set<String> ADMISSION_EVENTS =
      Set.of(
          "repository.admission_start", "repository.admission_end", "repository.admission_bypass");
  private static final Set<String> SCROLL_EVENTS =
      Set.of(
          "scroll.motion",
          "scroll.stop",
          "scroll.cell",
          "scroll.end",
          "scroll.frame_commit",
          "scroll.release",
          "scroll.cancel",
          "scroll.discard",
          "thumbnail.call",
          "thumbnail.discard");
  private static final Set<String> PREPARATION_EVENTS =
      Set.of("preparation.phase", "preparation.sample", "preparation.stop", "preparation.exit");
  private static final String[] PREPARATION_COUNTS = {
    "index_rows",
    "inventory_checked",
    "prune_checked",
    "preparation_visited",
    "previews_returned",
    "placeholders_returned",
    "total",
    "ready",
    "failed"
  };
  private static final Set<String> VIEWER_REASONS =
      Set.of(
          ViewerTrace.FAILED,
          ViewerTrace.SUPERSEDED,
          ViewerTrace.DETACHED,
          ViewerTrace.STALE,
          ViewerTrace.REJECTED,
          ViewerTrace.UNAVAILABLE);
  private static final Set<String> EVENTS =
      Set.of(
          "action.back",
          "action.button.end",
          "action.button.start",
          "action.grid",
          "action.grid_mount_wait",
          "action.grid_group_wait",
          "screen.grid_patch",
          "activity.create",
          "activity.destroy",
          "activity.pause",
          "activity.resume",
          "bitmap.decode.end",
          "bitmap.decode.start",
          "burst.open",
          "burst.updated",
          "burst.select",
          "cache.compact",
          "cache.compact_invalidated",
          "cache.imported_tile",
          "cache.imported_viewer",
          "cache.source",
          "cache.trim.end",
          "cache.trim.start",
          "dashboard.read_failed",
          "dashboard.snapshot.end",
          "dashboard.snapshot.start",
          "dialog.first_draw",
          "dialog.frame_commit",
          "dialog.frame_unavailable",
          "dialog.input",
          "dialog.show",
          "operation.exception",
          "image.bind",
          "image.discard",
          "image.draw",
          "image.draw_detached",
          "image.draw_superseded",
          "image.fail",
          "image.recovery",
          "records.recovered",
          "storage.breakdown",
          "image.failure_applied",
          "image.frame_commit",
          "image.frame_unavailable",
          "image.memory",
          "image.placeholder",
          "image.post",
          "image.provisional",
          "image.request",
          "index.burst_probe",
          "index.early_bursts",
          "index.end",
          "index.metadata_end",
          "index.metadata_start",
          "index.publish_start",
          "index.published",
          "index.storage_changed",
          "index.scan_end",
          "index.scan_start",
          "index.start",
          "input.back",
          "input.dispatch_end",
          "input.key",
          "input.touch",
          "jpeg.source.end",
          "jpeg.source.start",
          "library.tab",
          "media.changed",
          "nano.complete",
          "nano.failed",
          "nano.start",
          "photo.edit.chooser.denied",
          "photo.edit.chooser.open",
          "photo.edit.chooser.unavailable",
          "photo.edit.external.open",
          "photo.edit.internal.open",
          "photo.edit.prepare.cancelled",
          "photo.edit.prepare.complete",
          "photo.edit.prepare.failed",
          "photo.edit.prepare.start",
          "photo_move.confirmation_ready",
          "photo_move.preflight",
          "photo_move.run",
          "preparation.item_cancel",
          "preparation.item_end",
          "preparation.item_fail",
          "preparation.item_start",
          "preparation.pause",
          "preparation.progress",
          "preview.compact.end",
          "preview.compact.start",
          "ranking.bulk.failed",
          "ranking.bulk.frame",
          "ranking.bulk.saved",
          "ranking.bulk.start",
          "ranking.direct.failed",
          "ranking.direct.frame",
          "ranking.direct.saved",
          "ranking.direct.start",
          "ranking.persistence.failed",
          "ranking.single.failed",
          "ranking.single.frame",
          "ranking.single.saved",
          "ranking.single.start",
          "raw.extract.end",
          "raw.extract.start",
          "raw.inspect.end",
          "raw.inspect.start",
          "repository.fail",
          "repository.lock_acquired",
          "repository.lock_wait",
          "repository.preview.end",
          "repository.preview.start",
          "repository.sourcePreview.end",
          "repository.sourcePreview.start",
          "screen.albumHome",
          "screen.album_tap",
          "screen.burstDetail",
          "screen.editTargets",
          "screen.gallery",
          "screen.galleryMenu",
          "screen.index_applied",
          "screen.loadAlbums",
          "screen.loadIndexedPhotos",
          "screen.openRanking",
          "screen.photo",
          "screen.photoFilter",
          "screen.photoMenu",
          "screen.refresh",
          "screen.selectionControls",
          "screen.shareSelection",
          "screen.showRanking",
          "session",
          "clock.anchor",
          "share.history.failed",
          "share.history.ignored",
          "share.history.saved",
          "share.history.start",
          "tag.confidence.end",
          "tag.confidence.insufficient",
          "tag.confidence.result",
          "tag.confidence.start",
          "tag.distribution.display",
          "tag.distribution.end",
          "tag.distribution.start",
          "tag.selection.complete",
          "tag.selection.failed",
          "tag.selection.start",
          "tag.threshold.preview",
          "task.cancel",
          "task.end",
          "task.enqueue",
          "task.fail",
          "task.start",
          "thumbnail.provider.end",
          "thumbnail.provider.start",
          "video.complete",
          "video.error",
          "video.open",
          "video.pause",
          "video.play",
          "video.prepared");
  private static final Set<String> NUMBERS =
      Set.of(
          "parent",
          "thread",
          "dropped",
          "version",
          "wall_ms",
          "elapsed_ms",
          "elapsedMs",
          "elapsed_ns",
          "completed",
          "copied_bytes",
          "completed_bytes",
          "target_verified_passes",
          "target_verified_bytes",
          "target_verify_ns",
          "source_verify_ns",
          "copy_ns",
          "sync_ns",
          "allocate_ns",
          "publish_ns",
          "history_ns",
          "delete_ns",
          "input_uptime_ms",
          "action",
          "code",
          "position",
          "count",
          "size",
          "burst",
          "ready",
          "total",
          "failed",
          "queued",
          "groups",
          "numbered",
          "positive",
          "negative",
          "scored",
          "threshold",
          "visible",
          "chosen",
          "together",
          "what",
          "extra",
          "x",
          "y",
          "width",
          "height");
  private static final Set<String> FLAGS =
      Set.of("hardware", "albums", "hit", "force", "resume", "applied");
  private static final Map<String, Set<String>> LABELS =
      Map.of(
          "format", Set.of("JPEG", "RAW", "VIDEO", "jpeg", "raw", "video"),
          "mode", Set.of("default", "long-press"),
          "kind", Set.of("thumbnail", "dispatchTouchEvent", "dispatchKeyEvent"),
          "result", Set.of("success", "complete", "completed", "cancelled", "paused", "failed"),
          "phase",
              Set.of(
                  "display.receipt",
                  "display.open",
                  "display.digest",
                  "display.decode",
                  "display.recheck",
                  "camera.source_lookup",
                  "camera.wifi_profiles",
                  "camera.sd_status",
                  "camera.sd_verify",
                  "index.archive_metadata",
                  "index.scan_removable_media",
                  "index.scan_removable_tree",
                  "index.e2_metadata",
                  "index.e2_metadata_row",
                  "e2.restore.export",
                  "e2_cleanup.current_revision",
                  "e2_cleanup.plan",
                  "e2_cleanup.remove",
                  "e2_cleanup.preview",
                  "nano.admission",
                  "nano.foreground",
                  "nano.foreground_stop",
                  "nano.resume",
                  "nano.worker_start",
                  "nano.result_recovery",
                  "nano.discard",
                  "nano.execute",
                  "nano.settings_commit",
                  "nano.settings_restore",
                  "nano.credentials_api_save",
                  "nano.credentials_api_read",
                  "nano.credentials_e2_save",
                  "nano.credentials_e2_read",
                  "nano.job_read",
                  "preparation.item",
                  "preparation.run",
                  "ranking.commit",
                  "ranking.restore",
                  "amazon.candidate_preview",
                  "amazon.scan",
                  "amazon.sync_item",
                  "amazon.sync",
                  "amazon.local_revision"),
          "outcome",
              Set.of(
                  "cancelled",
                  "failed",
                  "busy",
                  "unavailable",
                  "skipped",
                  "paused",
                  "auth_required"),
          "error",
              Set.of(
                  "IOException",
                  "InterruptedIOException",
                  "FileNotFoundException",
                  "Failure",
                  "PendingSafDocument",
                  "NoPreview",
                  "OutOfMemoryError",
                  "SQLiteFullException",
                  "SQLiteDatabaseLockedException",
                  "SQLiteDiskIOException",
                  "SQLiteConstraintException",
                  "RejectedExecutionException",
                  "ConcurrentModificationException",
                  "IndexOutOfBoundsException",
                  "OperationCanceledException",
                  "SecurityException",
                  "IllegalStateException",
                  "IllegalArgumentException",
                  "SQLiteException",
                  "NullPointerException"));

  private DiagnosticExport() {}

  /** A one-time sanitized capture that carries only the SD consent generation until save. */
  static final class Prepared {
    private final List<Entry> entries;
    private final String sdConsent;

    private Prepared(List<Entry> entries, String sdConsent) {
      this.entries = List.copyOf(entries);
      this.sdConsent = sdConsent;
    }

    boolean isEmpty() {
      return entries.isEmpty();
    }

    byte[] bytesForSave(Context context) throws IOException {
      boolean includeSd =
          sdConsent != null && sdConsent.equals(DiagnosticLog.sdImportConsent(context));
      return DiagnosticArchive.zip(entries, includeSd);
    }
  }

  static byte[] capture(Context context) throws IOException {
    return prepare(context).bytesForSave(context);
  }

  private interface Snapshot {
    JSONObject read() throws JSONException;
  }

  private static Entry supportEntry(String name, Snapshot snapshot) {
    try {
      return new Entry(name, snapshot.read() + "\n");
    } catch (RuntimeException | JSONException unavailable) {
      return new Entry(name, "{\"status\":\"unavailable\"}\n");
    }
  }

  static Prepared prepare(Context context) throws IOException {
    List<Entry> support =
        List.of(
            supportEntry(
                DiagnosticReportContext.FILE, () -> DiagnosticReportContext.capture(context)),
            supportEntry("recent-operations.json", OperationBreadcrumbs::export),
            supportEntry(DiagnosticProcessExit.FILE, () -> DiagnosticProcessExit.snapshot(context)),
            supportEntry(StorageSnapshot.FILE, () -> StorageSnapshot.capture(context)));
    File folder = new File(context.getFilesDir(), "diagnostics");
    Map<String, byte[]> snapshots = new HashMap<>();
    String sdConsent = DiagnosticLog.sdImportConsent(context);
    if (Files.isDirectory(folder.toPath(), LinkOption.NOFOLLOW_LINKS)) {
      synchronized (DiagnosticLog.FILES) {
        for (String name : EVENT_FILES) readOptional(snapshots, folder, name, EVENT_FILE_LIMIT);
        readOptional(snapshots, folder, CRASH_FILE, CRASH_FILE_LIMIT);
        try {
          snapshots.put(
              StorageDiagnostics.FILE,
              read(folder, StorageDiagnostics.FILE, StorageDiagnosticRetention.LIMIT));
        } catch (IOException | SecurityException ignored) {
          // Storage retention is supplemental.
        }
        if (sdConsent != null) {
          try {
            byte[] saved = read(folder, SdImportLatency.FILE, SdImportLatency.LIMIT);
            if (SdImportLatency.sameConsent(saved, sdConsent))
              snapshots.put(SdImportLatency.FILE, saved);
          } catch (IOException | SecurityException ignored) {
            // A retained trace is supplemental.
          }
        }
        try {
          snapshots.put(
              PreparationRetention.FILE,
              read(folder, PreparationRetention.FILE, PreparationRetention.LIMIT));
        } catch (IOException | SecurityException ignored) {
          // Retention is supplemental to the current and previous event files.
        }
      }
    }
    byte[] sdImport = DiagnosticLog.activeSdImport(sdConsent);
    byte[] timeline = OperationTimeline.snapshot(context);
    if (timeline != null) snapshots.put(OperationTimeline.FILE, timeline);
    byte[] storage = StorageDiagnostics.snapshot(context);
    if (storage != null) snapshots.put(StorageDiagnostics.FILE, storage);
    if (!Objects.equals(sdConsent, DiagnosticLog.sdImportConsent(context))) {
      snapshots.remove(SdImportLatency.FILE);
      sdConsent = null;
    } else if (sdImport != null) {
      snapshots.put(SdImportLatency.FILE, sdImport);
    }
    List<Entry> prepared = entries(snapshots);
    prepared.addAll(support);
    return new Prepared(prepared, sdConsent);
  }

  private static void readOptional(
      Map<String, byte[]> snapshots, File folder, String name, int limit) {
    try {
      snapshots.put(name, read(folder, name, limit));
    } catch (IOException | SecurityException ignored) {
      // Other independent evidence remains available when a single file cannot be read.
    }
  }

  static byte[] read(File folder, String name, int limit) throws IOException {
    var path = new File(folder, name).toPath();
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return new byte[0];
    try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
      int length;
      byte[] chunk = new byte[8192];
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      while ((length = input.read(chunk)) != -1) {
        if (length > limit - bytes.size()) return new byte[0];
        bytes.write(chunk, 0, length);
      }
      return bytes.toByteArray();
    }
  }

  static byte[] archive(Map<String, byte[]> snapshots) throws IOException {
    return DiagnosticArchive.zip(entries(snapshots), true);
  }

  private static List<Entry> entries(Map<String, byte[]> snapshots) throws IOException {
    List<Entry> entries = new ArrayList<>();
    Map<String, Integer> sessions = new HashMap<>();
    for (String name : EVENT_FILES) {
      byte[] source = snapshots.get(name);
      if (source == null || source.length > EVENT_FILE_LIMIT) continue;
      String events = events(new String(source, StandardCharsets.UTF_8), sessions);
      if (!events.isEmpty()) entries.add(new Entry(name, events));
    }
    JSONObject retained = retainedPreparation(snapshots.get(PreparationRetention.FILE), sessions);
    if (retained.length() != 0)
      entries.add(new Entry(PreparationRetention.FILE, retained.toString() + "\n"));
    JSONObject sdImport = SdImportLatency.export(snapshots.get(SdImportLatency.FILE), sessions);
    if (sdImport != null) entries.add(new Entry(SdImportLatency.FILE, sdImport.toString() + "\n"));
    byte[] timeline = snapshots.get(OperationTimeline.FILE);
    if (timeline != null && timeline.length <= StorageDiagnosticRetention.LIMIT) {
      String safe =
          events(new String(timeline, StandardCharsets.UTF_8), sessions, OperationTimeline.FILE);
      if (!safe.isEmpty()) entries.add(new Entry(OperationTimeline.FILE, safe));
    }
    byte[] storage = snapshots.get(StorageDiagnostics.FILE);
    if (storage != null && storage.length <= StorageDiagnosticRetention.LIMIT) {
      String retainedStorage =
          events(new String(storage, StandardCharsets.UTF_8), sessions, StorageDiagnostics.FILE);
      if (!retainedStorage.isEmpty())
        entries.add(new Entry(StorageDiagnostics.FILE, retainedStorage));
    }
    byte[] crash = snapshots.get(CRASH_FILE);
    if (crash != null && crash.length <= CRASH_FILE_LIMIT) {
      JSONObject sanitized = crash(new String(crash, StandardCharsets.UTF_8));
      if (sanitized != null) entries.add(new Entry(CRASH_FILE, sanitized.toString() + "\n"));
    }
    return entries;
  }

  private static String events(String source, Map<String, Integer> sessions) throws IOException {
    return events(source, sessions, null);
  }

  private static String events(String source, Map<String, Integer> sessions, String history)
      throws IOException {
    StringBuilder safe = new StringBuilder();
    try (BufferedReader reader = new BufferedReader(new StringReader(source))) {
      String line;
      while ((line = reader.readLine()) != null) {
        if (line.length() > EVENT_LINE_LIMIT) continue;
        try {
          JSONObject data = new JSONObject(line);
          String event = data.optString("event");
          String session = data.optString("session");
          boolean viewer = VIEWER_EVENTS.contains(event);
          boolean admission = ADMISSION_EVENTS.contains(event);
          boolean preparation = PREPARATION_EVENTS.contains(event);
          boolean scroll = SCROLL_EVENTS.contains(event);
          boolean indexScan =
              "index.scan_mediastore".equals(event) || "index.scan_saf".equals(event);
          // Accept only fixed labels from diagnostics recorded before the upgrade.
          boolean legacyRawLoad =
              "raw_edit.load.start".equals(event) || "raw_edit.load.end".equals(event);
          if ((history == null
                  && !viewer
                  && !admission
                  && !preparation
                  && !scroll
                  && !indexScan
                  && !legacyRawLoad
                  && !EVENTS.contains(event))
              || !SESSION.matcher(session).matches()
              || number(data.opt("seq")) == null
              || number(data.opt("ns")) == null
              || number(data.opt("request")) == null) continue;
          JSONObject output =
              new JSONObject()
                  .put("event", event)
                  .put("seq", data.get("seq"))
                  .put("ns", data.get("ns"))
                  .put("request", data.get("request"));
          if (history != null) {
            if (number(data.opt("wall_ms")) == null
                || !(OperationTimeline.FILE.equals(history)
                    ? OperationTimeline.copyFields(event, data, output)
                    : StorageDiagnostics.copyFields(event, data, output))) continue;
            output.put("wall_ms", data.get("wall_ms"));
            output.put(
                "session", sessions.computeIfAbsent(session, ignored -> sessions.size() + 1));
            safe.append(output).append('\n');
            continue;
          }
          if ("storage.breakdown".equals(event) || "records.recovered".equals(event)) {
            boolean valid = true;
            for (String field :
                "records.recovered".equals(event)
                    ? List.of("candidates", "verified", "selected", "shared", "rejected")
                    : List.of(
                        "photos",
                        "size_unknown",
                        "selected_here",
                        "selected_other",
                        "selection_unmatched",
                        "receipt_matches",
                        "receipt_missing",
                        "receipt_unknown")) {
              if (!scrollNumber(data, output, field, -1, Integer.MAX_VALUE)) {
                valid = false;
                break;
              }
            }
            if ("records.recovered".equals(event) && data.has("legacy_verified")) {
              for (var field : List.of("different_references", "conflicting_references"))
                if (data.has(field))
                  valid &= scrollNumber(data, output, field, 0, Integer.MAX_VALUE);
              if (data.has("persisted"))
                valid &= scrollNumber(data, output, "persisted", 0, Integer.MAX_VALUE);
              valid &= scrollNumber(data, output, "legacy_verified", 0, Integer.MAX_VALUE);
              for (var stage : RecordEvidence.Stage.values())
                valid &= scrollNumber(data, output, stage.field(), 0, Integer.MAX_VALUE);
              for (var detail : RecordEvidence.Detail.values())
                if (data.has(detail.field()))
                  valid &= scrollNumber(data, output, detail.field(), 0, Integer.MAX_VALUE);
            }
            if (!valid) continue;
            output.put(
                "session", sessions.computeIfAbsent(session, ignored -> sessions.size() + 1));
            safe.append(output).append('\n');
            continue;
          }
          if (legacyRawLoad) {
            if (!legacyRawLoadFields(event, data, output)) continue;
            output.put(
                "session", sessions.computeIfAbsent(session, ignored -> sessions.size() + 1));
            safe.append(output).append('\n');
            continue;
          }
          if (viewer || admission || preparation || scroll || indexScan) {
            boolean valid =
                viewer
                    ? viewerFields(event, data, output)
                    : admission
                        ? admissionFields(event, data, output)
                        : preparation
                            ? preparationFields(event, data, output)
                            : scroll
                                ? scrollFields(event, data, output)
                                : indexScanFields(data, output);
            if (!valid) continue;
            output.put(
                "session", sessions.computeIfAbsent(session, ignored -> sessions.size() + 1));
            safe.append(output).append('\n');
            continue;
          }
          for (String name : NUMBERS) {
            Number value = number(data.opt(name));
            if (value != null) output.put(name, value);
          }
          if (event.startsWith("activity.") || event.equals("action.back")) {
            if (data.has("screen"))
              output.put("screen", DiagnosticCrashHandler.knownActivity(data.opt("screen")));
          }
          for (String name : FLAGS) {
            if (data.opt(name) instanceof Boolean value) output.put(name, value);
          }
          for (var entry : LABELS.entrySet()) {
            if (data.opt(entry.getKey()) instanceof String value
                && entry.getValue().contains(value)) {
              output.put(entry.getKey(), value);
            }
          }
          if (event.equals("task.enqueue")
              || event.equals("task.start")
              || event.equals("task.end")
              || event.equals("task.fail")) {
            Object pool = data.opt("pool");
            boolean imagePool =
                "MainActivity.images".equals(pool)
                    || "MainActivity.importedTiles".equals(pool)
                    || "MainActivity.burstFrames".equals(pool);
            if ("task.fail".equals(event)
                && pool instanceof String name
                && Set.of(
                        "MainActivity.scans",
                        "MainActivity.history",
                        "GalleryIndex.worker",
                        "Placeholder.read",
                        "Placeholder.write",
                        "E2SyncJob.worker",
                        "PhotoStorage.inventory",
                        "E2AutoSync.transfer",
                        "share.capacity",
                        "E2Panel.worker",
                        "Dashboard.read")
                    .contains(name)) output.put("pool", name);
            if ("MainActivity.actions".equals(pool)
                || imagePool
                || "PreviewPreparation.worker".equals(pool)) output.put("pool", pool);
            if (event.equals("task.enqueue") && imagePool)
              scrollNumber(data, output, "parent", 1, Long.MAX_VALUE);
          }
          if ("image.request".equals(event)) {
            scrollNumber(data, output, "scrolling", 1, 1);
            scrollNumber(data, output, "album_request", 1, Long.MAX_VALUE);
            scrollNumber(data, output, "strip_index", 0, Integer.MAX_VALUE);
            scrollNumber(data, output, "selection", 1, Integer.MAX_VALUE);
          }
          if ("image.frame_commit".equals(event)
              && scrollNumber(data, output, "strip_index", 0, Integer.MAX_VALUE)) {
            scrollNumber(data, output, "draw_selection", 1, Integer.MAX_VALUE);
            scrollNumber(data, output, "commit_selection", 1, Integer.MAX_VALUE);
            if (data.opt("visible_draw") instanceof Boolean flag) output.put("visible_draw", flag);
            if (data.opt("visible_commit") instanceof Boolean flag)
              output.put("visible_commit", flag);
          }
          if ("session".equals(event))
            scrollNumber(data, output, "started_ns", 1, data.getLong("ns"));
          if ("operation.exception".equals(event)) {
            Class<?> exception = exceptionClass(data.optString("exception"));
            if (exception != null) output.put("exception", exception.getName());
          }
          // Keep the fields required by the existing timeline analyzer.
          if ("image.request".equals(event)
              && (!output.has("size") || !output.has("burst") || !output.has("format"))) continue;
          output.put("session", sessions.computeIfAbsent(session, ignored -> sessions.size() + 1));
          safe.append(output).append('\n');
        } catch (JSONException | StackOverflowError ignored) {
          // Files from older versions can contain malformed lines.
        }
      }
    }
    return safe.toString();
  }

  private static boolean legacyRawLoadFields(String event, JSONObject data, JSONObject output)
      throws JSONException {
    if (data.getLong("request") <= 0 || data.getLong("seq") <= 0 || data.getLong("ns") <= 0)
      return false;
    if ("raw_edit.load.start".equals(event)) return true;
    if (!(data.opt("outcome") instanceof String outcome)) return false;
    if (!Set.of("PREVIEW_APPLIED", "IO", "NATIVE", "MEMORY", "RUNTIME", "CANCELLED")
        .contains(outcome)) return false;
    output.put("outcome", outcome);
    return true;
  }

  private static boolean indexScanFields(JSONObject data, JSONObject output) throws JSONException {
    Number elapsed = number(data.opt("elapsed_ns"));
    if (elapsed == null
        || data.getLong("request") <= 0
        || elapsed.longValue() < 0
        || elapsed.longValue() > data.getLong("ns")) return false;
    output.put("elapsed_ns", elapsed);
    return true;
  }

  private static boolean scrollFields(String event, JSONObject data, JSONObject output)
      throws JSONException {
    long ns = data.getLong("ns");
    if (ns < 0
        || data.getLong("request") <= 0
        || data.getLong("seq") <= 0
        || !scrollNumber(data, output, "dropped", 0, Long.MAX_VALUE)) return false;
    return switch (event) {
      case "scroll.motion" -> scrollNumber(data, output, "motion_ns", 1, ns);
      case "scroll.stop" ->
          scrollNumber(data, output, "stop_ns", 1, ns)
              && scrollNumber(data, output, "grid", 1, Long.MAX_VALUE)
              && scrollNumber(data, output, "surface", 1, 2)
              && scrollNumber(data, output, "generation", 0, Integer.MAX_VALUE)
              && scrollNumber(data, output, "count", 0, Integer.MAX_VALUE);
      case "scroll.cell" ->
          scrollNumber(data, output, "position", 0, Integer.MAX_VALUE)
              && scrollNumber(data, output, "image_request", 0, Long.MAX_VALUE);
      case "scroll.end" ->
          scrollNumber(data, output, "end_ns", 1, ns)
              && scrollNumber(data, output, "reason_code", 1, 2);
      case "scroll.release" -> scrollNumber(data, output, "reason_code", 1, 2);
      case "scroll.frame_commit" -> scrollNumber(data, output, "commit_ns", 1, ns);
      case "scroll.cancel" ->
          scrollNumber(data, output, "signal_ns", 1, ns)
              && scrollNumber(data, output, "queue_removed", 0, 1);
      case "scroll.discard" -> scrollNumber(data, output, "reason_code", 1, 3);
      case "thumbnail.call" ->
          scrollNumber(data, output, "task", 1, Long.MAX_VALUE)
              && scrollNumber(data, output, "started_ns", 1, ns)
              && scrollNumber(data, output, "ended_ns", output.getLong("started_ns"), ns)
              && scrollNumber(data, output, "outcome", 1, 4);
      case "thumbnail.discard" -> scrollNumber(data, output, "task", 1, Long.MAX_VALUE);
      default -> false;
    };
  }

  private static boolean scrollNumber(
      JSONObject data, JSONObject output, String key, long min, long max) throws JSONException {
    Number value = number(data.opt(key));
    if (value == null || value.longValue() < min || value.longValue() > max) return false;
    output.put(key, value);
    return true;
  }

  /** Null sessions preserves the internal session token for the writer's stopped slot. */
  static JSONObject retainedPreparation(byte[] source, Map<String, Integer> sessions) {
    JSONObject kept = new JSONObject();
    if (source == null || source.length == 0 || source.length > PreparationRetention.LIMIT)
      return kept;
    try {
      JSONObject data = new JSONObject(new String(source, StandardCharsets.UTF_8));
      JSONObject latest = retainedAttempt(data.optJSONObject("latest"), false);
      JSONObject stopped = retainedAttempt(data.optJSONObject("stopped"), true);
      if (latest != null && stopped != null) {
        JSONObject latestAccepted = latest.getJSONObject("accepted");
        JSONObject stoppedAccepted = stopped.getJSONObject("accepted");
        if (latestAccepted.getString("session").equals(stoppedAccepted.getString("session"))
            && latestAccepted.getLong("request") == stoppedAccepted.getLong("request")
            && conflictingPreparationStart(
                latest.optJSONObject("observation"),
                latest.optJSONObject("stop"),
                latest.optJSONObject("exit"),
                stopped.optJSONObject("observation"),
                stopped.optJSONObject("stop"),
                stopped.optJSONObject("exit"))) {
          latest = withoutStartedRows(latest, false);
          stopped = withoutStartedRows(stopped, true);
        }
      }
      if (sessions != null) {
        remapRetainedSession(latest, sessions);
        remapRetainedSession(stopped, sessions);
      }
      kept.put("latest", latest).put("stopped", stopped);
    } catch (JSONException | StackOverflowError ignored) {
      // Retention can outlive a process or an app version.
    }
    return kept;
  }

  private static JSONObject retainedAttempt(JSONObject data, boolean requiresStop)
      throws JSONException {
    if (data == null) return null;
    JSONObject accepted = retainedRow(data.optJSONObject("accepted"), "preparation.accepted", null);
    if (accepted == null) return null;
    JSONObject observation = data.optJSONObject("observation");
    observation =
        retainedRow(
            observation,
            observation != null && "preparation.sample".equals(observation.optString("event"))
                ? "preparation.sample"
                : "preparation.phase",
            accepted);
    JSONObject stop = retainedRow(data.optJSONObject("stop"), "preparation.stop", accepted);
    JSONObject exit = retainedRow(data.optJSONObject("exit"), "preparation.exit", accepted);
    if (requiresStop && stop == null) return null;
    JSONObject attempt =
        new JSONObject()
            .put("accepted", accepted)
            .put("observation", observation)
            .put("stop", stop)
            .put("exit", exit)
            .put("exit_state", exit == null ? "unknown" : "observed");
    return conflictingPreparationStart(observation, stop, exit)
        ? withoutStartedRows(attempt, requiresStop)
        : attempt;
  }

  private static JSONObject withoutStartedRows(JSONObject attempt, boolean requiresStop)
      throws JSONException {
    // No positive anchor can be chosen as authoritative. A queued stop is independent.
    JSONObject stop = attempt.optJSONObject("stop");
    if (stop != null && stop.getLong("worker_started_ns") > 0) attempt.remove("stop");
    if (requiresStop && !attempt.has("stop")) return null;
    attempt.remove("observation");
    attempt.remove("exit");
    return attempt.put("exit_state", "unknown");
  }

  private static boolean conflictingPreparationStart(JSONObject... rows) throws JSONException {
    long started = 0;
    for (JSONObject row : rows) {
      if (row == null) continue;
      long candidate = row.getLong("worker_started_ns");
      if (candidate == 0) continue;
      if (started != 0 && started != candidate) return true;
      started = candidate;
    }
    return false;
  }

  private static void remapRetainedSession(JSONObject attempt, Map<String, Integer> sessions)
      throws JSONException {
    if (attempt == null) return;
    String token = attempt.getJSONObject("accepted").getString("session");
    int session = sessions.computeIfAbsent(token, ignored -> sessions.size() + 1);
    for (String key : new String[] {"accepted", "observation", "stop", "exit"}) {
      JSONObject row = attempt.optJSONObject(key);
      if (row != null) row.put("session", session);
    }
  }

  private static JSONObject retainedRow(JSONObject data, String event, JSONObject accepted)
      throws JSONException {
    if (data == null || !event.equals(data.opt("event"))) return null;
    String session = data.optString("session");
    Number request = number(data.opt("request"));
    Number seq = number(data.opt("seq"));
    Number timestamp = number(data.opt("ns"));
    if (!SESSION.matcher(session).matches() || request == null || seq == null || timestamp == null)
      return null;
    JSONObject row =
        new JSONObject()
            .put("event", event)
            .put("session", session)
            .put("request", request)
            .put("seq", seq)
            .put("ns", timestamp);
    if (!preparationFields(event, data, row)) return null;
    if (accepted != null
        && (!session.equals(accepted.getString("session"))
            || request.longValue() != accepted.getLong("request")
            || row.getLong("queued_ns") != accepted.getLong("queued_ns")
            || seq.longValue() <= accepted.getLong("seq")
            || timestamp.longValue() < accepted.getLong("ns"))) return null;
    return row;
  }

  private static boolean preparationFields(String event, JSONObject data, JSONObject output)
      throws JSONException {
    if (data.getLong("request") <= 0 || data.getLong("seq") <= 0 || data.getLong("ns") < 0)
      return false;
    String stage = data.optString("stage");
    try {
      PreparationTrace.Stage.valueOf(stage);
    } catch (IllegalArgumentException unknownStage) {
      return false;
    }
    long timestamp = data.getLong("ns");
    Number queued = number(data.opt("queued_ns"));
    Number started = number(data.opt("worker_started_ns"));
    boolean waiting = "QUEUED".equals(stage);
    if (queued == null
        || queued.longValue() <= 0
        || queued.longValue() > timestamp
        || started == null
        || started.longValue() > timestamp
        || (waiting ? started.longValue() != 0 : started.longValue() < queued.longValue())) {
      return false;
    }
    output.put("stage", stage).put("queued_ns", queued).put("worker_started_ns", started);
    Number dropped = number(data.opt("dropped"));
    if (dropped != null && dropped.longValue() >= 0) output.put("dropped", dropped);
    if ("preparation.accepted".equals(event)) return waiting;
    if ("preparation.stop".equals(event)) {
      Number reason = number(data.opt("stop_reason"));
      if (reason == null || reason.longValue() < -1 || reason.longValue() > Integer.MAX_VALUE)
        return false;
      output.put("stop_reason", reason);
    } else {
      // The worker enters WORKER_SETUP before the first observation and its final exit.
      if (waiting) return false;
      for (String field : PREPARATION_COUNTS) {
        Number value = number(data.opt(field));
        if (value == null || value.longValue() < 0 || value.longValue() > Integer.MAX_VALUE)
          return false;
        output.put(field, value);
      }

      long elapsed = timestamp - started.longValue();
      Number preview = number(data.opt("preview_ns"));
      Number placeholder = number(data.opt("placeholder_ns"));
      // The two worker stages do not overlap. Subtract before comparing to avoid overflow.
      if (preview == null
          || preview.longValue() < 0
          || preview.longValue() > elapsed
          || placeholder == null
          || placeholder.longValue() < 0
          || placeholder.longValue() > elapsed - preview.longValue()) return false;
      output.put("preview_ns", preview).put("placeholder_ns", placeholder);
    }
    return true;
  }

  private static boolean viewerFields(String event, JSONObject data, JSONObject output)
      throws JSONException {
    if (data.getLong("request") <= 0 || data.getLong("seq") <= 0 || data.getLong("ns") < 0)
      return false;
    Number dropped = number(data.opt("dropped"));
    if (dropped != null && dropped.longValue() >= 0) output.put("dropped", dropped);
    if (event.equals("viewer.open")) {
      Object origin = data.opt("origin");
      if (!ViewerTrace.GRID.equals(origin) && !ViewerTrace.OTHER.equals(origin)) return false;
      output.put("origin", origin);
      return true;
    }
    Object stage = data.opt("stage");
    if (!"preview".equals(stage) && !"original".equals(stage)) return false;
    output.put("stage", stage);
    switch (event) {
      case "viewer.start":
        Number parent = number(data.opt("parent"));
        if (parent != null && parent.longValue() > 0) output.put("parent", parent);
        break;
      case "viewer.decoded":
        for (String name : new String[] {"width", "height", "allocation_bytes"}) {
          Number value = number(data.opt(name));
          if (value == null || value.longValue() <= 0 || value.longValue() > Integer.MAX_VALUE)
            return false;
          output.put(name, value);
        }
        break;
      case "viewer.draw":
        if (!(data.opt("hardware") instanceof Boolean hardware)) return false;
        output.put("hardware", hardware);
        break;
      case "viewer.end":
        if (!(data.opt("reason") instanceof String reason) || !VIEWER_REASONS.contains(reason))
          return false;
        output.put("reason", reason);
        break;
    }
    return true;
  }

  private static boolean admissionFields(String event, JSONObject data, JSONObject output)
      throws JSONException {
    Number parent = number(data.opt("parent"));
    if (parent == null
        || parent.longValue() <= 0
        || data.getLong("request") <= 0
        || data.getLong("seq") <= 0
        || data.getLong("ns") < 0) return false;
    output.put("parent", parent);
    Number dropped = number(data.opt("dropped"));
    if (dropped != null && dropped.longValue() >= 0) output.put("dropped", dropped);
    Object lane = data.opt("lane");
    boolean candidate = "normal".equals(lane) || "viewer".equals(lane) || "background".equals(lane);
    if (event.equals("repository.admission_bypass")) {
      if (lane != null && !candidate) return false;
      if (candidate) output.put("lane", lane);
      Object reason = data.opt("reason");
      if (!"prepared_hit".equals(reason)
          && !"imported_hit".equals(reason)
          && !"jpeg_full".equals(reason)) return false;
      output.put("reason", reason);
      return true;
    }
    if (!candidate && !"serial".equals(lane)) return false;
    output.put("lane", lane);
    if (event.equals("repository.admission_end")) {
      Object outcome = data.opt("outcome");
      Number wait = number(data.opt("wait_ns"));
      if ((!"acquired".equals(outcome)
              && !"cancelled".equals(outcome)
              && !"interrupted".equals(outcome))
          || wait == null
          || wait.longValue() < 0
          || wait.longValue() > data.getLong("ns")) return false;
      output.put("outcome", outcome).put("wait_ns", wait);
      if (candidate) {
        Number reasons = number(data.opt("reason_bits"));
        if (reasons == null
            || reasons.longValue() < 0
            || reasons.longValue() > 3
            || ("background".equals(lane) && reasons.longValue() != 0)) return false;
        output.put("reason_bits", reasons);
      }
    }
    return true;
  }

  // JSONTokener recursively parses nested JSON. Bound nesting before parsing a retained record.
  static boolean jsonDepthAllowed(String source) {
    try (JsonReader reader = new JsonReader(new StringReader(source))) {
      int depth = 0;
      while (reader.peek() != JsonToken.END_DOCUMENT) {
        switch (reader.peek()) {
          case BEGIN_OBJECT -> {
            if (++depth > CRASH_JSON_DEPTH) return false;
            reader.beginObject();
          }
          case BEGIN_ARRAY -> {
            if (++depth > CRASH_JSON_DEPTH) return false;
            reader.beginArray();
          }
          case END_OBJECT -> {
            reader.endObject();
            depth--;
          }
          case END_ARRAY -> {
            reader.endArray();
            depth--;
          }
          case NAME -> reader.nextName();
          default -> reader.skipValue();
        }
      }
      return depth == 0;
    } catch (IOException | IllegalStateException ignored) {
      return false;
    }
  }

  private static JSONObject crash(String source) {
    if (!jsonDepthAllowed(source)) return null;
    try {
      JSONObject input = new JSONObject(source);
      Integer version = crashInteger(input.opt("version_code"));
      String exception = knownPrimaryException(input.opt("exception"));
      if (version == null || exception == null) return null;
      JSONObject output = new JSONObject().put("version_code", version).put("exception", exception);
      Number timestamp = number(input.opt("timestamp_ms"));
      if (timestamp != null && timestamp.longValue() > 0) output.put("timestamp_ms", timestamp);
      Integer sdk = crashInteger(input.opt("sdk_int"));
      if (sdk != null && DiagnosticBuild.validSdk(sdk)) output.put("sdk_int", sdk);
      Object abi = input.opt("preferred_abi");
      if (DiagnosticBuild.validAbi(abi)) output.put("preferred_abi", abi);
      Object thread = input.opt("thread");
      if ("main".equals(thread) || "background".equals(thread)) output.put("thread", thread);
      output.put("last_activity", DiagnosticCrashHandler.knownActivity(input.opt("last_activity")));
      JSONArray operations = OperationBreadcrumbs.sanitize(input.optJSONArray("operations"));
      if (operations.length() > 0) output.put("operations", operations);
      output.put(
          "last_storage",
          StorageDiagnostics.sanitizeCrashSnapshot(input.optJSONObject("last_storage")));
      JSONObject frame = knownFrame(input.optJSONObject("frame"));
      if (frame != null) output.put("frame", frame);

      JSONArray frames = input.optJSONArray("frames");
      if (frames != null) {
        JSONArray safeFrames = new JSONArray();
        for (int index = 0;
            index < Math.min(frames.length(), DiagnosticCrashHandler.MAX_FRAMES);
            index++) {
          JSONObject safeFrame = knownFrame(frames.optJSONObject(index));
          if (safeFrame != null) safeFrames.put(safeFrame);
        }
        output.put("frames", safeFrames);
      }
      JSONArray causes = input.optJSONArray("causes");
      JSONObject appFrame = input.optJSONObject("app_frame");
      if (appFrame != null
          && appFrame.opt("class") instanceof String owner
          && owner.startsWith(DiagnosticCrashHandler.APP_CLASS_PREFIX)) {
        JSONObject safeAppFrame = knownFrame(appFrame);
        if (safeAppFrame != null) {
          output.put("app_frame", safeAppFrame);
          Integer causeDepth = crashInteger(input.opt("app_frame_cause_depth"));
          if (causes != null
              && causeDepth != null
              && causeDepth > 0
              && causeDepth <= Math.min(causes.length(), DiagnosticCrashHandler.MAX_CAUSES))
            output.put("app_frame_cause_depth", causeDepth);
        }
      }
      if (causes != null) {
        JSONArray safeCauses = new JSONArray();
        for (int index = 0;
            index < Math.min(causes.length(), DiagnosticCrashHandler.MAX_CAUSES);
            index++) {
          Class<?> cause = exceptionClass(causes.opt(index));
          if (cause != null) safeCauses.put(cause.getName());
        }
        output.put("causes", safeCauses);
      }
      return output;
    } catch (JSONException | LinkageError | SecurityException ignored) {
      return null;
    }
  }

  static JSONObject knownFrame(JSONObject frame) throws JSONException {
    if (frame == null
        || !(frame.opt("method") instanceof String method)
        || method.length() > DiagnosticCrashHandler.MAX_CODE_LABEL_LENGTH) return null;
    Class<?> owner = codeClass(frame.opt("class"));
    Integer line = crashInteger(frame.opt("line"));
    if (owner == null || line == null || !knownMethod(owner, method)) return null;
    return new JSONObject().put("class", owner.getName()).put("method", method).put("line", line);
  }

  private static Number number(Object value) {
    return value instanceof Integer || value instanceof Long ? (Number) value : null;
  }

  private static Integer crashInteger(Object value) {
    Number candidate = number(value);
    if (candidate == null) return null;
    long number = candidate.longValue();
    return number >= Integer.MIN_VALUE && number <= Integer.MAX_VALUE ? (int) number : null;
  }

  static String knownPrimaryException(Object value) {
    if (UNKNOWN_PRIMARY_EXCEPTION.equals(value)) return UNKNOWN_PRIMARY_EXCEPTION;
    Class<?> type = exceptionClass(value);
    return type == null ? null : type.getName();
  }

  private static Class<?> exceptionClass(Object value) {
    Class<?> type = codeClass(value);
    return type != null && Throwable.class.isAssignableFrom(type) ? type : null;
  }

  private static Class<?> codeClass(Object value) {
    if (!(value instanceof String name)
        || name.length() > DiagnosticCrashHandler.MAX_CODE_LABEL_LENGTH
        || (!name.startsWith(DiagnosticCrashHandler.APP_CLASS_PREFIX)
            && !name.startsWith("java.")
            && !name.startsWith("android.")
            && !name.startsWith("androidx."))) return null;
    try {
      return Class.forName(name, false, DiagnosticExport.class.getClassLoader());
    } catch (ClassNotFoundException | LinkageError | SecurityException ignored) {
      return null;
    }
  }

  private static boolean knownMethod(Class<?> owner, String name) {
    try {
      return "<init>".equals(name)
          || "<clinit>".equals(name)
          || Arrays.stream(owner.getDeclaredMethods())
              .anyMatch(method -> method.getName().equals(name));
    } catch (LinkageError | SecurityException ignored) {
      return false;
    }
  }
}
