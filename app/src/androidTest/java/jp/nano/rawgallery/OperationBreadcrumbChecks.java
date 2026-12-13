package jp.nano.rawgallery;

import android.content.Context;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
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
    for (Phase phase : Phase.values()) {
      OperationBreadcrumbs.record(phase, Result.STARTED);
      OperationBreadcrumbs.record(phase, Result.SUCCEEDED);
    }
    require(OperationBreadcrumbs.snapshot().length() == OperationBreadcrumbs.MAX_ROWS, "ring size");
    for (int i = 0; i < 100; i++) OperationBreadcrumbs.record(Phase.RAW_LOAD, Result.FAILED);
    JSONArray recent = OperationBreadcrumbs.snapshot();
    int matching = 0;
    for (int i = 0; i < recent.length(); i++) {
      JSONObject row = recent.getJSONObject(i);
      if ("RAW_LOAD".equals(row.getString("phase")) && "FAILED".equals(row.getString("result")))
        matching++;
    }
    require(matching == 1, "burst of identical failures is coalesced");
    require(
        recent.getJSONObject(recent.length() - 1).getString("result").equals("FAILED"),
        "snapshot retains most recent event");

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
      var initial = new OperationBreadcrumbs.FailureStore(fixture, Runnable::run);
      initial.save(cleaned);
      require(initial.previous() == null, "same-process failure is never labeled previous");
      var pending = new ArrayDeque<Runnable>();
      var restarted = new OperationBreadcrumbs.FailureStore(fixture, pending::add);
      require(
          restarted.previous().operations().getJSONObject(0).getString("phase").equals("RAW_LOAD"),
          "handled failure is readable from disk after store initialization");
      restarted.save(new JSONArray().put(label("SHARE_PREPARE", "FAILED", 0)));
      restarted.save(new JSONArray().put(label("PHOTO_MOVE", "UNAVAILABLE", 0)));
      require(pending.size() == 1, "pending failure snapshots are coalesced");
      require(
          restarted.previous().wallMs() > 0
              && restarted.previous().versionCode() == BuildConfig.VERSION_CODE,
          "previous operation retains its capture time and app version");
      pending.remove().run();
      require(
          restarted.previous().operations().getJSONObject(0).getString("phase").equals("RAW_LOAD"),
          "writing preserves the captured previous process context");
      var reopened = new OperationBreadcrumbs.FailureStore(fixture, Runnable::run);
      require(
          reopened.previous().operations().getJSONObject(0).getString("phase").equals("PHOTO_MOVE"),
          "only the newest handled failure context persists");
      Files.write(
          fixture.toPath(),
          new JSONObject()
              .put("captured_at_ms", 1)
              .put("version_code", BuildConfig.VERSION_CODE)
              .put("operations", cleaned)
              .toString()
              .getBytes(java.nio.charset.StandardCharsets.UTF_8));
      require(
          new OperationBreadcrumbs.FailureStore(fixture, Runnable::run).previous() == null,
          "expired context is absent");
      Files.write(
          fixture.toPath(),
          new JSONObject()
              .put("captured_at_ms", System.currentTimeMillis())
              .put("version_code", BuildConfig.VERSION_CODE)
              .put("operations", cleaned)
              .put("extra", new JSONArray("[[[[[[[0]]]]]]]"))
              .toString()
              .getBytes(java.nio.charset.StandardCharsets.UTF_8));
      require(
          new OperationBreadcrumbs.FailureStore(fixture, Runnable::run).previous() == null,
          "malformed deeply nested context cannot prevent export");
    } finally {
      Files.deleteIfExists(fixture.toPath());
    }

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

  private static JSONObject label(String phase, String result, Object age) throws Exception {
    return new JSONObject().put("phase", phase).put("result", result).put("age_ms", age);
  }

  private static void require(boolean fact, String message) {
    if (!fact) throw new AssertionError(message);
  }
}
