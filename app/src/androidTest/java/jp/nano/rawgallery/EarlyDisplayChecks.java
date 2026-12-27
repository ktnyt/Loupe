package jp.nano.rawgallery;

import static jp.nano.rawgallery.SdImportLatencyChecks.*;

import android.app.Instrumentation;
import android.content.Context;
import android.os.SystemClock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import jp.nano.rawgallery.camera.CameraImportFile;
import jp.nano.rawgallery.camera.SdLatencyImportFixture;
import org.json.JSONObject;

/** Hold the real inspector, so a frame from a finished index cannot satisfy this test. */
final class EarlyDisplayChecks {
  static String run(Instrumentation test, MainActivity activity, Context logging, String secondary)
      throws Exception {
    var batch = new EarlyDisplay.Batch();
    var deadlines = new java.util.ArrayList<Long>();
    java.util.function.ObjLongConsumer<Runnable> post = (task, at) -> deadlines.add(at);
    Runnable update = () -> {};
    batch.schedule(0, post, update);
    batch.schedule(1, post, update);
    batch.dispatched(10);
    batch.schedule(11, post, update);
    batch.schedule(359, post, update);
    batch.dispatched(360);
    batch.schedule(710, post, update);
    batch.dispatched(720);
    batch.schedule(100, post, update); // A caller paused before acquiring the batch lock.
    batch.dispatched(1070);
    batch.schedule(2000, post, update);
    if (!deadlines.equals(java.util.List.of(0L, 360L, 710L, 1070L, 2000L)))
      throw new AssertionError("first receipt or coalescing deadline " + deadlines);
    try (var fixture = new PhotoStorageChecks.Fixture(activity, secondary);
        var ledger = fixture.ledger()) {
      showFolder(test, activity, fixture.path);
      var attempt = begin();
      byte[] bytes = PhotoStorageChecks.jpeg(0xff634789);
      var source =
          new CameraImportFile(
              "original-byte-v1:sd-saf:" + fixture.id,
              "DCIM/100CAM/EARLY.JPG",
              bytes.length,
              fixture.id,
              System.currentTimeMillis() / 1000);
      var result =
          SdLatencyImportFixture.publish(
              fixture.isolatedContext(), ledger, attempt, source, fixture.id, bytes, null);
      if (!result.imported || fixture.row(result.uri).pending())
        throw new AssertionError("SD receipt missing");
      SdImportLatency.end(attempt, SdImportLatency.End.COMPLETE, 1);
      var inspecting = new CountDownLatch(1);
      var resume = new CountDownLatch(1);
      var index =
          GalleryIndex.WORKER.submit(
              () ->
                  GalleryIndex.rebuild(
                      activity,
                      true,
                      () -> false,
                      ledger,
                      () -> {},
                      (store, photo) -> {
                        if (fixture.path.equals(photo.folder)) {
                          inspecting.countDown();
                          if (!resume.await(30, TimeUnit.SECONDS))
                            throw new AssertionError("inspector timeout");
                        }
                        return store.inspectMetadata(photo);
                      }));
      long grid, cover;
      try {
        if (!inspecting.await(10, TimeUnit.SECONDS))
          throw new AssertionError("new photo not inspected");
        JSONObject shown = waitForFrame(logging, "frame_ns");
        grid = shown.getLong("frame_ns");
        if (shown.getLong("applied_ns") <= 0 || shown.getLong("applied_ns") > grid)
          throw new AssertionError("grid not applied before first frame");
        TagDetailChecks.ui(test, () -> call(activity, "albumHome", new Class<?>[0]));
        cover = waitForFrame(logging, "cover_frame_ns").getLong("cover_frame_ns");
        try (var catalog = new GalleryIndex(activity)) {
          if (!catalog.load(fixture.path, "すべて").photos.isEmpty())
            throw new AssertionError("overlay leaked into durable index");
        }
      } finally {
        resume.countDown();
        if (!index.get(30, TimeUnit.SECONDS)) throw new AssertionError("index not published");
      }
      try (var catalog = new GalleryIndex(activity)) {
        var snapshot = catalog.load(fixture.path, "すべて");
        EarlyGallery.merge(activity, snapshot, fixture.path, "すべて", null);
        if (snapshot.photos.size() != 1 || snapshot.bundles.size() != 1)
          throw new AssertionError("photo not reconciled after indexing");
      }
      var report = report(logging);
      var rebuilds = report.getJSONObject("catalog").getJSONArray("rebuilds");
      var rebuild = rebuilds.getJSONObject(rebuilds.length() - 1);
      long end = rebuild.getLong("metadata_end_ns");
      if (grid >= end || cover >= end || end > rebuild.getLong("commit_ns"))
        throw new AssertionError("frames must precede metadata completion");
      long verified = intake(report).getLong("verified_ns");
      if (verified <= 0 || grid < verified)
        throw new AssertionError("missing verification before grid");
      String timing =
          "verified_to_grid_ms="
              + (grid - verified) / 1000000
              + " verified_to_cover_ms="
              + (cover - verified) / 1000000
              + " verified_to_metadata_end_ms="
              + (end - verified) / 1000000;
      android.util.Log.i("LoupeEarlyCheck", timing);
      return "synthetic_jpeg_index_held verified_to_grid_ms=" + (grid - verified) / 1000000;
    }
  }

  private static JSONObject waitForFrame(Context logging, String field) throws Exception {
    long deadline = SystemClock.uptimeMillis() + 10000;
    do {
      var location = intake(report(logging));
      if (location.optLong(field) > 0) return location;
      SystemClock.sleep(60);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("missing early " + field + ": " + intake(report(logging)));
  }
}
