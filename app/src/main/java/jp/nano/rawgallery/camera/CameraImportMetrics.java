package jp.nano.rawgallery.camera;

import android.content.Context;
import java.io.*;
import jp.nano.rawgallery.SdImportLatency;
import jp.nano.rawgallery.SdImportTrace;

/** Closed counters only: never writes photo names, paths, source IDs, or credentials. */
public final class CameraImportMetrics {
  private final Context context;
  private final String route;
  int currentOrdinal;
  private final long start = android.os.SystemClock.elapsedRealtime();
  public long sourceBytes, destinationBytes, legacyBytes, listingMs = -1, historyMs = -1;
  private long firstSavedMs = -1;
  boolean stagedPhases;
  long sourcePrepareNs, internalPublishNs;
  SdImportLatency.Attempt latency;
  public int listed = -1,
      checked,
      known,
      candidates = -1,
      processed,
      saved,
      savedVideos,
      matches,
      indexPending,
      savedOffline;
  public int attempt;
  int failedItems;
  final SdItemFailure.ReadStreak sdReads = new SdItemFailure.ReadStreak();
  final java.util.Map<CameraDocumentSource.Entry, Integer> pendingOrdinals =
      new java.util.IdentityHashMap<>();
  SdItemFailure.Phase itemPhase = SdItemFailure.Phase.SOURCE_CHECK;

  java.util.function.LongConsumer intakeProgress;

  void advanced() {
    if (!"saf-sd".equals(route)) return;
    long now = android.os.SystemClock.elapsedRealtime();
    if (intakeProgress != null) intakeProgress.accept(now);
    SdImportTrace.advanced(now);
  }

  void readDestination(long n) {
    destinationBytes += n;
    if (n > 0) advanced();
  }

  void traceProgress() {
    if ("saf-sd".equals(route)) SdImportTrace.progress(processed, saved, indexPending);
  }

  /** Classification belongs to the current attempt; committed saves and body bytes span retries. */
  public void beginAttempt() {
    attempt++;
    listed = -1;
    checked = 0;
    known = 0;
    candidates = -1;
    processed = 0;
    matches = 0;
    indexPending = 0;
    failedItems = 0;
    sdReads.reset();
    pendingOrdinals.clear();
    savedOffline = 0;
    listingMs = -1;
    historyMs = -1;
  }

  private Runnable savingListener = () -> {};

  public void setSavingListener(Runnable listener) {
    savingListener = listener;
  }

  public void saving() {
    ImportProgress.INSTANCE.photoSaving(saved);
    savingListener.run();
  }

  void savedPhoto() {
    if (saved++ == 0) firstSavedMs = android.os.SystemClock.elapsedRealtime() - start;
  }

  public CameraImportMetrics(Context context, String route) {
    this.context = context.getApplicationContext();
    this.route = route;
  }

  public CameraImportCopy.Copy countSource(CameraImportCopy.Copy copy) {
    return out ->
        copy.write(
            new FilterOutputStream(out) {
              @Override
              public void write(int b) throws IOException {
                sourceBytes++;
                out.write(b);
                advanced();
              }

              @Override
              public void write(byte[] b, int off, int len) throws IOException {
                sourceBytes += len;
                out.write(b, off, len);
                if (len > 0) advanced();
              }
            });
  }

  public void content() {
    ImportProgress.INSTANCE.photoContent(
        processed,
        candidates,
        saved,
        matches,
        sourceBytes,
        destinationBytes + legacyBytes,
        indexPending);
  }

  public void terminal(String outcome) {
    terminal(outcome, "");
  }

  public void terminal(String outcome, String message) {
    content();
    ImportProgress.INSTANCE.photoTerminal(outcome, message);
    if (latency != null)
      SdImportLatency.end(
          latency,
          switch (outcome) {
            case "complete" -> SdImportLatency.End.COMPLETE;
            case "no_candidates" -> SdImportLatency.End.NO_CANDIDATES;
            case "index_pending" -> SdImportLatency.End.INDEX_PENDING;
            case "cancelled" -> SdImportLatency.End.CANCELLED;
            default -> SdImportLatency.End.FAILED;
          },
          saved);
    persist(outcome, "operation");
  }

  /**
   * An attempt may end while the service remains active and retries; do not publish terminal UI.
   */
  public void recordAttempt(String outcome) {
    persist(outcome, "attempt");
  }

  private void persist(String outcome, String scope) {
    String line =
        "route="
            + route
            + " outcome="
            + outcome
            + " scope="
            + scope
            + " attempt="
            + attempt
            + " classificationScope=attempt savedScope=operation bytesScope=operation"
            + " listed="
            + listed
            + " checked="
            + checked
            + " known="
            + known
            + " needsContent="
            + candidates
            + " savedOffline="
            + savedOffline
            + " processed="
            + processed
            + " saved="
            + saved
            + " contentMatches="
            + matches
            + " indexPending="
            + indexPending
            + " sourceBytes="
            + sourceBytes
            + " destinationVerifyBytes="
            + destinationBytes
            + " legacyReadBytes="
            + legacyBytes
            + " listingMs="
            + listingMs
            + " historyMs="
            + historyMs
            + " elapsedMs="
            + (android.os.SystemClock.elapsedRealtime() - start);
    if ("saf-sd".equals(route))
      line += " firstSavedMs=" + firstSavedMs + " failedItems=" + failedItems;
    if (stagedPhases)
      line +=
          " phaseScope=operation source_prepare_ns="
              + sourcePrepareNs
              + " internal_publish_ns="
              + internalPublishNs;
    android.util.Log.i("CameraImportMetrics", line);
    context.getSharedPreferences("camera_import_metrics", 0).edit().putString("last", line).apply();
  }
}
