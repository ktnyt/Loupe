package jp.nano.rawgallery;

import android.content.Context;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import jp.nano.rawgallery.OperationBreadcrumbs.Phase;
import jp.nano.rawgallery.OperationBreadcrumbs.Result;
import org.json.JSONArray;
import org.json.JSONObject;

final class OperationBreadcrumbChecks {
  private static final String PRIVATE = "content://private/synthetic-secret.jpg";

  private OperationBreadcrumbChecks() {}

  static void run(Context context) throws Exception {
    // The same test APK runs against an older Debug fixture and the newer Release APK.
    int installedVersion =
        Math.toIntExact(
            context
                .getPackageManager()
                .getPackageInfo(context.getPackageName(), 0)
                .getLongVersionCode());
    for (Phase phase : Phase.values()) {
      OperationBreadcrumbs.record(phase, Result.STARTED);
      OperationBreadcrumbs.record(phase, Result.SUCCEEDED);
    }
    require(OperationBreadcrumbs.snapshot().length() == OperationBreadcrumbs.MAX_ROWS, "ring size");
    for (int i = 0; i < 100; i++)
      OperationBreadcrumbs.record(Phase.CLOUD_ORIGINAL_DOWNLOAD, Result.FAILED);
    JSONArray recent = OperationBreadcrumbs.snapshot();
    int matching = 0;
    for (int i = 0; i < recent.length(); i++) {
      JSONObject row = recent.getJSONObject(i);
      if ("CLOUD_ORIGINAL_DOWNLOAD".equals(row.getString("phase"))
          && "FAILED".equals(row.getString("result"))) matching++;
    }
    require(matching == 1, "burst of identical failures is coalesced");
    require(
        recent.getJSONObject(recent.length() - 1).getString("result").equals("FAILED"),
        "snapshot retains most recent event");

    // Legacy RAW_LOAD rows must survive sanitization and restart after upgrading.
    JSONArray malformed =
        new JSONArray()
            .put(label("RAW_LOAD", PRIVATE, 0))
            .put(label(PRIVATE, "FAILED", 0))
            .put(label("RAW_LOAD", "FAILED", -1))
            .put(label("RAW_LOAD", "FAILED", "1"))
            .put(label("RAW_LOAD", "FAILED", 5).put("message", PRIVATE));
    JSONArray cleaned = OperationBreadcrumbs.sanitize(malformed);
    require(cleaned.length() == 1, "reject unknown labels and invalid ages");
    JSONObject row = cleaned.getJSONObject(0);
    require(
        row.length() == 3
            && row.has("phase")
            && row.has("result")
            && row.has("age_ms")
            && !cleaned.toString().contains(PRIVATE),
        "only operation fields cross the support boundary");

    File fixture = File.createTempFile("operation-failure", ".json", context.getCacheDir());
    try {
      var initial = new OperationBreadcrumbs.SnapshotStore(fixture, Runnable::run);
      initial.save(cleaned);
      require(initial.previous() == null, "same-process failure is never labeled previous");
      var pending = new ArrayDeque<Runnable>();
      var restarted = new OperationBreadcrumbs.SnapshotStore(fixture, pending::add);
      require(
          restarted.previous().operations().getJSONObject(0).getString("phase").equals("RAW_LOAD"),
          "handled failure is readable from disk after store initialization");
      restarted.save(new JSONArray().put(label("SHARE_PREPARE", "FAILED", 0)));
      restarted.save(new JSONArray().put(label("PHOTO_MOVE", "UNAVAILABLE", 0)));
      require(pending.size() == 1, "pending failure snapshots are coalesced");
      require(
          restarted.previous().wallMs() > 0
              && restarted.previous().versionCode() == installedVersion,
          "previous operation retains its capture time and app version");
      pending.remove().run();
      require(
          restarted.previous().operations().getJSONObject(0).getString("phase").equals("RAW_LOAD"),
          "writing preserves the captured previous process context");
      var reopened = new OperationBreadcrumbs.SnapshotStore(fixture, Runnable::run);
      require(
          reopened.previous().operations().getJSONObject(0).getString("phase").equals("PHOTO_MOVE"),
          "only the newest handled failure context persists");
      Files.write(
          fixture.toPath(),
          new JSONObject()
              .put("captured_at_ms", 1)
              .put("version_code", installedVersion)
              .put("operations", cleaned)
              .toString()
              .getBytes(java.nio.charset.StandardCharsets.UTF_8));
      require(
          new OperationBreadcrumbs.SnapshotStore(fixture, Runnable::run).previous() == null,
          "expired context is absent");
      Files.write(
          fixture.toPath(),
          new JSONObject()
              .put("captured_at_ms", System.currentTimeMillis())
              .put("version_code", installedVersion)
              .put("operations", cleaned)
              .put("extra", new JSONArray("[[[[[[[0]]]]]]]"))
              .toString()
              .getBytes(java.nio.charset.StandardCharsets.UTF_8));
      require(
          new OperationBreadcrumbs.SnapshotStore(fixture, Runnable::run).previous() == null,
          "malformed deeply nested context cannot prevent export");
    } finally {
      Files.deleteIfExists(fixture.toPath());
    }

    recentCapture(context, cleaned, installedVersion);

    try (ZipInputStream archive =
        new ZipInputStream(new ByteArrayInputStream(DiagnosticExport.capture(context)))) {
      for (ZipEntry entry; (entry = archive.getNextEntry()) != null; ) {
        if (!"recent-operations.json".equals(entry.getName())) continue;
        JSONObject payload =
            new JSONObject(new String(archive.readAllBytes(), StandardCharsets.UTF_8));
        JSONArray current = payload.getJSONArray("current_process");
        require(
            current.length() > 0 && current.length() <= OperationBreadcrumbs.MAX_ROWS,
            "support ZIP includes bounded current process operations");
        require(!payload.toString().contains(PRIVATE), "archive omits fixture private text");
        return;
      }
    }
    throw new AssertionError("support ZIP lacks recent-operations.json");
  }

  private record Scheduled(Runnable job, long delayMs) {}

  private static void recentCapture(Context context, JSONArray failureRows, int installedVersion)
      throws Exception {
    require(
        OperationBreadcrumbs.checkpoint(Phase.SHARE_PREPARE),
        "major share preparation checkpoints");
    require(OperationBreadcrumbs.checkpoint(Phase.PHOTO_MOVE), "major photo move checkpoints");
    require(OperationBreadcrumbs.checkpoint(Phase.GALLERY_INDEX), "normal launch checkpoints");
    require(
        !OperationBreadcrumbs.checkpoint(Phase.GRID_PREVIEW)
            && !OperationBreadcrumbs.checkpoint(Phase.VIEWER)
            && !OperationBreadcrumbs.checkpoint(Phase.VIEWER_PREVIEW)
            && !OperationBreadcrumbs.checkpoint(Phase.VIEWER_ORIGINAL),
        "per-photo events never request disk checkpoints");

    OperationBreadcrumbs.record(Phase.SHARE_PREPARE, Result.PARTIAL);
    for (Phase phase : Phase.values()) {
      if (OperationBreadcrumbs.checkpoint(phase)) continue;
      for (Result result : Result.values()) OperationBreadcrumbs.record(phase, result);
    }
    JSONArray live = OperationBreadcrumbs.snapshot();
    JSONArray checkpoint = OperationBreadcrumbs.checkpointSnapshot();
    require(
        live.length() == OperationBreadcrumbs.MAX_ROWS, "minor storm still fills the live ring");
    for (int i = 0; i < live.length(); i++)
      require(
          !OperationBreadcrumbs.checkpoint(Phase.valueOf(live.getJSONObject(i).getString("phase"))),
          "minor storm displaces the major entry from the live ring");
    JSONObject trigger = checkpoint.getJSONObject(checkpoint.length() - 1);
    require(
        trigger.getString("phase").equals("SHARE_PREPARE")
            && trigger.getString("result").equals("PARTIAL"),
        "checkpoint retains its major trigger despite minor churn");
    for (int i = 0; i < checkpoint.length(); i++)
      require(
          OperationBreadcrumbs.checkpoint(
              Phase.valueOf(checkpoint.getJSONObject(i).getString("phase"))),
          "only major operation rows reach a checkpoint");

    var time = new AtomicLong(50);
    var jobs = new ArrayDeque<Scheduled>();
    var captures = new AtomicInteger();
    var capture =
        new OperationBreadcrumbs.RecentCapture(
            time::get,
            (task, delay) -> jobs.add(new Scheduled(task, delay)),
            captures::incrementAndGet);
    require(jobs.isEmpty() && captures.get() == 0, "idle store schedules no writes");
    for (int i = 0; i < 1000; i++) capture.request();
    require(
        jobs.size() == 1 && jobs.element().delayMs() == 0,
        "first burst queues one immediate write");
    jobs.remove().job().run();
    require(jobs.isEmpty() && captures.get() == 1, "capture runs without a periodic retry");
    time.incrementAndGet();
    for (int i = 0; i < 1000; i++) capture.request();
    require(
        jobs.size() == 1
            && jobs.element().delayMs() == OperationBreadcrumbs.RecentCapture.WRITE_INTERVAL_MS - 1,
        "a second burst is coalesced and rate limited");
    time.addAndGet(jobs.element().delayMs());
    jobs.remove().job().run();
    require(jobs.isEmpty() && captures.get() == 2, "last write drains and the worker stays idle");

    File recentFile =
        File.createTempFile("recent-operation-context", ".json", context.getCacheDir());
    File failureFile =
        File.createTempFile("recent-operation-failure", ".json", context.getCacheDir());
    try {
      var recent = new OperationBreadcrumbs.SnapshotStore(recentFile, Runnable::run);
      var failure = new OperationBreadcrumbs.SnapshotStore(failureFile, Runnable::run);
      var cameraStart = new JSONArray().put(label("CAMERA_USB_IMPORT", "STARTED", 0));
      recent.save(cameraStart);
      failure.save(failureRows);
      var restarted = new OperationBreadcrumbs.SnapshotStore(recentFile, Runnable::run);
      var priorFailure = new OperationBreadcrumbs.SnapshotStore(failureFile, Runnable::run);
      String recentBeforeExport =
          new String(Files.readAllBytes(recentFile.toPath()), StandardCharsets.UTF_8);
      JSONObject exported = OperationBreadcrumbs.export(priorFailure, restarted);
      JSONObject prior = exported.getJSONObject("previous_process_operations");
      require(
          prior
                  .getJSONArray("operations")
                  .getJSONObject(0)
                  .getString("phase")
                  .equals("CAMERA_USB_IMPORT")
              && prior.getLong("captured_at_ms") > 0
              && prior.getInt("version_code") == installedVersion,
          "prior operation without handled failure is readable from app-private storage");
      require(
          exported
              .getJSONObject("previous_process_failure")
              .getJSONArray("operations")
              .getJSONObject(0)
              .getString("phase")
              .equals("RAW_LOAD"),
          "handled failure file remains independent");
      require(
          recentBeforeExport.equals(
              new String(Files.readAllBytes(recentFile.toPath()), StandardCharsets.UTF_8)),
          "export from a new process leaves the previous checkpoint file intact");
      restarted.save(new JSONArray());
      require(
          recentBeforeExport.equals(
              new String(Files.readAllBytes(recentFile.toPath()), StandardCharsets.UTF_8)),
          "empty captures leave the prior checkpoint intact");
    } finally {
      Files.deleteIfExists(recentFile.toPath());
      Files.deleteIfExists(failureFile.toPath());
    }
  }

  private static JSONObject label(String phase, String result, Object age) throws Exception {
    return new JSONObject().put("phase", phase).put("result", result).put("age_ms", age);
  }

  private static void require(boolean fact, String message) {
    if (!fact) throw new AssertionError(message);
  }
}
