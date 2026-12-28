package jp.nano.rawgallery;

import static jp.nano.rawgallery.E2AutoSync.reportLowSpace;
import static jp.nano.rawgallery.E2AutoSync.requireDestination;
import static jp.nano.rawgallery.E2AutoSync.state;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Publishes recovery records around a transfer batch and gates local cleanup on publication. */
final class E2CatalogSync {
  private E2CatalogSync() {}

  private static final Pattern ARCHIVE_HTTP_FAILURE =
      Pattern.compile("IDrive e2の転送失敗 \\(HTTP ([0-9]{3})\\)");

  record Publication(E2RecoveryCatalog.Snapshot snapshot, long revision) {}

  static Publication beforeTransfer(
      Context context, E2Photos e2, String bucket, BooleanSupplier stopped) throws Exception {
    return e2.catalogPending(bucket) ? tryPublishCatalog(context, e2, bucket, stopped) : null;
  }

  /** Returns true when the required publication failed. Never reuse a superseded snapshot. */
  static boolean finish(
      Context context,
      E2Photos e2,
      String bucket,
      BooleanSupplier stopped,
      E2Cleanup.Plan cleanup,
      Publication published)
      throws Exception {
    Long snapshotRevision =
        published != null && published.snapshot() != null ? published.revision() : null;
    boolean catalogFailed = false;
    if (needsCatalog(e2, bucket, cleanup != null, snapshotRevision)) {
      published = tryPublishCatalog(context, e2, bucket, stopped);
      catalogFailed = published == null;
    }
    requireDestination(context, bucket, stopped);
    if (cleanup != null && published != null && published.snapshot() != null)
      E2Cleanup.sweep(context, e2, cleanup, bucket, stopped, published.snapshot());

    return catalogFailed;
  }

  static boolean needsCatalog(
      E2Photos photos, String bucket, boolean hasCleanup, Long snapshotRevision) throws Exception {
    return photos.catalogPending(bucket)
        || (hasCleanup
            && (snapshotRevision == null
                || snapshotRevision != photos.settings.records.indexRevision()));
  }

  private static Publication tryPublishCatalog(
      Context context, E2Photos photos, String bucket, BooleanSupplier stopped) throws Exception {
    requireDestination(context, bucket, stopped);
    long revision = photos.settings.records.indexRevision();
    long start = SystemClock.elapsedRealtime();
    try {
      state(context).edit().putBoolean("publishingCatalog", true).apply();
      E2RecoveryCatalog.Snapshot snapshot = photos.publishCatalogIfAny(bucket);
      requireDestination(context, bucket, stopped);
      state(context).edit().remove("failureReason").apply();
      return new Publication(snapshot, revision);
    } catch (Exception failure) {
      requireDestination(context, bucket, stopped);
      String message = failure.getMessage();
      Matcher http = ARCHIVE_HTTP_FAILURE.matcher(message == null ? "" : message);
      Log.w(
          "LoupeE2Sync",
          "Catalog publication failed: "
              + failure.getClass().getSimpleName()
              + " elapsedMs="
              + (SystemClock.elapsedRealtime() - start)
              + (http.matches() ? " http=" + http.group(1) : ""));
      if (E2Archive.isLowSpace(failure)) reportLowSpace(state(context));
      else
        state(context)
            .edit()
            .putString("failureReason", "復元一覧をクラウドに保存できませんでした。端末オリジナルは整理せず、次回の同期で再試行します")
            .apply();
      return null;
    } finally {
      state(context).edit().putBoolean("publishingCatalog", false).apply();
    }
  }
}
