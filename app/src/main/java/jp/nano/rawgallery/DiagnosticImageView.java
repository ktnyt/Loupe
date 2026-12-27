package jp.nano.rawgallery;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.ViewTreeObserver;

/** Correlates a view's hardware draw with the commit callback for that traversal. */
final class DiagnosticImageView extends androidx.appcompat.widget.AppCompatImageView {
  private long request;
  int burstVersion;
  int stripIndex = -1;
  private java.util.function.IntSupplier selection;

  void stripCell(int index, java.util.function.IntSupplier current) {
    stripIndex = index;
    selection = current;
  }

  int selectionVersion() {
    return selection == null ? burstVersion : selection.getAsInt();
  }

  private boolean pending, scrolling;
  private DiagnosticLog.Recorder recorder;
  private SdImportLatency.ImageObservation sdObservation;
  private ViewTreeObserver observer;
  private ViewTreeObserver.OnPreDrawListener listener;
  private FrameAttempt frame;

  DiagnosticImageView(Context context) {
    super(context);
  }

  void loading(long nextRequest, boolean scrolling) {
    loading(nextRequest, scrolling, null);
  }

  void loading(long nextRequest, boolean scrolling, SdImportLatency.Publication sdPublication) {
    loadingObserved(nextRequest, scrolling, SdImportLatency.ImageObservation.direct(sdPublication));
  }

  void loadingObserved(
      long nextRequest, boolean scrolling, SdImportLatency.ImageObservation observation) {
    release(1);
    sdObservation = observation;
    request = nextRequest;
    this.scrolling = scrolling;
    recorder = DiagnosticLog.currentRecorder();
  }

  void bound(long request) {
    if (this.request != request || recorder == null || recorder != DiagnosticLog.currentRecorder())
      return;
    pending = true;
    observer = getViewTreeObserver();
    listener =
        () -> {
          if (!pending || recorder != DiagnosticLog.currentRecorder()) {
            clearPending();
          } else if (!isHardwareAccelerated()) {
            DiagnosticLog.event(recorder, "image.frame_unavailable", request);
            SdImportLatency.frameUnavailable(sdObservation);
            clearPending();
          } else {
            if (frame != null) frame.unregister();
            observer = getViewTreeObserver();
            frame = new FrameAttempt(request, observer, recorder);
            observer.registerFrameCommitCallback(frame);
          }
          return true;
        };
    observer.addOnPreDrawListener(listener);
  }

  private boolean isVisible() {
    if (!isAttachedToWindow() || !isShown()) return false;
    Rect bounds = new Rect();
    return getGlobalVisibleRect(bounds) && !bounds.isEmpty();
  }

  private void removePreDraw() {
    if (listener == null) return;
    if (observer.isAlive()) observer.removeOnPreDrawListener(listener);
    ViewTreeObserver current = getViewTreeObserver();
    if (current != observer && current.isAlive()) current.removeOnPreDrawListener(listener);
    listener = null;
    observer = null;
  }

  private void clearPending() {
    sdObservation = null;
    removePreDraw();
    if (frame != null) frame.unregister();
    frame = null;
    pending = false;
  }

  private void release(int reason) {
    if (scrolling && request != 0 && recorder == DiagnosticLog.currentRecorder())
      DiagnosticLog.event(recorder, "scroll.release", request, "reason_code", reason);
    clearPending();
    recorder = null;
    request = 0;
  }

  @Override
  protected void onDetachedFromWindow() {
    if (pending) DiagnosticLog.event(recorder, "image.draw_detached", request);
    release(2);
    super.onDetachedFromWindow();
  }

  @Override
  protected void onDraw(Canvas canvas) {
    super.onDraw(canvas);
    if (!pending || frame == null || getDrawable() == null || !canvas.isHardwareAccelerated())
      return;
    if (scrolling && !isVisible()) {
      SdImportLatency.notVisible(sdObservation);
      return;
    }
    pending = false;
    frame.drawn = true;
    if (stripIndex >= 0) {
      frame.visibleAtDraw = isVisible();
      frame.selectionAtDraw = selectionVersion();
    }
    if (sdObservation != null) frame.sdDrawnNs = SystemClock.elapsedRealtimeNanos();
    removePreDraw();
    DiagnosticLog.event(recorder, "image.draw", request, "hardware", true);
  }

  private final class FrameAttempt implements Runnable {
    private final long request;
    private final ViewTreeObserver observer;
    private final DiagnosticLog.Recorder recorder;
    private boolean drawn, visibleAtDraw;
    private int selectionAtDraw;
    private long sdDrawnNs;

    FrameAttempt(long request, ViewTreeObserver observer, DiagnosticLog.Recorder recorder) {
      this.request = request;
      this.observer = observer;
      this.recorder = recorder;
    }

    void unregister() {
      if (observer.isAlive()) observer.unregisterFrameCommitCallback(this);
    }

    @Override
    public void run() {
      if (frame != this || !drawn) return;
      frame = null;
      var observation = sdObservation;
      sdObservation = null;
      if (recorder != DiagnosticLog.currentRecorder()) return;
      long committedNs = SystemClock.elapsedRealtimeNanos();
      if (stripIndex >= 0) {
        DiagnosticLog.event(
            recorder,
            "image.frame_commit",
            request,
            "strip_index",
            stripIndex,
            "draw_selection",
            selectionAtDraw,
            "commit_selection",
            selectionVersion(),
            "visible_draw",
            visibleAtDraw,
            "visible_commit",
            isVisible());
      } else DiagnosticLog.event(recorder, "image.frame_commit", request);
      if (scrolling && isVisible()) {
        DiagnosticLog.event(recorder, "scroll.frame_commit", request, "commit_ns", committedNs);
        if (sdDrawnNs != 0) SdImportLatency.frameObserved(observation, sdDrawnNs, committedNs);
      } else if (sdDrawnNs != 0) {
        SdImportLatency.notVisible(observation);
      }
    }
  }
}
