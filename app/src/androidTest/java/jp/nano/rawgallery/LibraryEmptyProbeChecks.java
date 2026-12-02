package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import java.util.List;

/** Samples the existing library fixture admission check in one instrumentation process. */
final class LibraryEmptyProbeChecks {
  static String run(Instrumentation test, Context context, Bundle arguments) throws Exception {
    if (!"jp.nano.rawgallery".equals(context.getPackageName())) throw new IllegalStateException();
    String duration =
        arguments.containsKey("probe_seconds") ? arguments.getString("probe_seconds") : "0";
    int[] samples =
        switch (duration == null ? "" : duration) {
          case "0" -> new int[] {0};
          case "180" -> new int[] {0, 30, 180};
          default -> throw new IllegalArgumentException();
        };
    checkFailureDetail();
    long observerStart = SystemClock.elapsedRealtime();
    for (int seconds : samples) {
      long deadline = observerStart + 1000L * seconds;
      SystemClock.sleep(Math.max(0L, deadline - SystemClock.elapsedRealtime()));
      long sampleStart = SystemClock.elapsedRealtime();
      String outcome = "ERROR";
      try {
        new LibraryMediaFixture(context);
        outcome = "EMPTY";
      } catch (LibraryMediaFixture.GuardFailure failure) {
        outcome = "GUARD_FAILURE";
        throw failure;
      } finally {
        long sampleFinish = SystemClock.elapsedRealtime();
        Bundle status = new Bundle();
        status.putString(
            "stream",
            "\nLIBRARY_EMPTY_PROBE observer_start_elapsed_ms="
                + observerStart
                + " requested_offset_s="
                + seconds
                + " actual_start_offset_ms="
                + (sampleStart - observerStart)
                + " actual_finish_offset_ms="
                + (sampleFinish - observerStart)
                + " outcome="
                + outcome
                + "\n");
        test.sendStatus(0, status);
      }
    }
    return "PASS library-empty-probe samples=" + samples.length + "\n";
  }

  private static void checkFailureDetail() {
    String uuid = "29ae38f5-169c-4f1f-b325-c1a215368943";
    String camera = "Pictures/CameraSync/";
    String staged = camera + "LoupeStagedBackground/";
    var rows =
        List.of(
            photo(staged + uuid + "/"),
            photo(camera + uuid + "/"),
            photo(camera + uuid + "-RAW/"),
            photo(staged + uuid + "/PrivateNested/"),
            photo(staged + "PrivateNotUuid/"),
            photo(camera + "PrivateAlbum/" + uuid + "/"),
            photo(camera + "1-1-4-8-1/"),
            photo("Movies/CameraSync/" + uuid + "-RAW/"));
    String detail = new LibraryMediaFixture.GuardFailure(true, true, rows).detail;
    if (!detail.equals(
        "ranchu=true mediaImagesGranted=true scanRows=8 mediaPrimary=8 mediaSecondary=0"
            + " documents=0 archived=0 other=0 cameraSyncMedia=8 libraryFixtureMedia=0"
            + " stagedBackgroundFolder=1 cameraUuidFolder=1 cameraUuidRawFolder=1")) {
      throw new AssertionError();
    }
  }

  private static PhotoRepository.Photo photo(String folder) {
    return new PhotoRepository.Photo(
        Uri.parse("content://media/external/file/987654321"), "PrivatePhoto.JPG", folder, 1, 0, 0);
  }
}
