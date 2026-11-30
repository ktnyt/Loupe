package jp.nano.rawgallery;

import android.graphics.Bitmap;

/** One accepted still-photo opening and its two independent display stages. */
final class ViewerTrace {
  static final String GRID = "grid", OTHER = "other";
  static final int PREVIEW = 0, ORIGINAL = 1;
  static final String FAILED = "failed",
      SUPERSEDED = "superseded",
      DETACHED = "detached",
      STALE = "stale",
      REJECTED = "post_rejected",
      UNAVAILABLE = "unavailable";
  private final DiagnosticLog.Recorder recorder;
  private final long request;
  private int ended;

  private ViewerTrace(DiagnosticLog.Recorder recorder, String origin) {
    this.recorder = recorder;
    request = DiagnosticLog.id();
    DiagnosticLog.event(recorder, "viewer.open", request, "origin", origin);
  }

  static ViewerTrace open(String origin) {
    DiagnosticLog.Recorder recorder = DiagnosticLog.currentRecorder();
    return recorder == null ? null : new ViewerTrace(recorder, origin);
  }

  synchronized boolean pending(int stage) {
    return (ended & (1 << stage)) == 0 && DiagnosticLog.currentRecorder() == recorder;
  }

  private static String label(int stage) {
    return stage == ORIGINAL ? "original" : "preview";
  }

  synchronized void started(int stage) {
    if (pending(stage))
      DiagnosticLog.event(recorder, "viewer.start", request, "stage", label(stage));
  }

  synchronized void decoded(int stage, Bitmap bitmap) {
    if (!pending(stage)) return;
    DiagnosticLog.event(
        recorder,
        "viewer.decoded",
        request,
        "stage",
        label(stage),
        "width",
        bitmap.getWidth(),
        "height",
        bitmap.getHeight(),
        "allocation_bytes",
        bitmap.getAllocationByteCount());
  }

  synchronized void bound(int stage) {
    if (pending(stage))
      DiagnosticLog.event(recorder, "viewer.bind", request, "stage", label(stage));
  }

  synchronized void drawn(int stage, boolean hardware) {
    if (pending(stage))
      DiagnosticLog.event(
          recorder, "viewer.draw", request, "stage", label(stage), "hardware", hardware);
  }

  synchronized void committed(int stage) {
    if (!pending(stage)) return;
    ended |= 1 << stage;
    DiagnosticLog.event(recorder, "viewer.frame_commit", request, "stage", label(stage));
  }

  synchronized void end(int stage, String reason) {
    if (!pending(stage)) return;
    ended |= 1 << stage;
    DiagnosticLog.event(recorder, "viewer.end", request, "stage", label(stage), "reason", reason);
  }

  void endAll(String reason) {
    end(PREVIEW, reason);
    end(ORIGINAL, reason);
  }
}
