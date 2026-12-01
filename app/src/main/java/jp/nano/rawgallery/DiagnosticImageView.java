package jp.nano.rawgallery;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.ViewTreeObserver;

/** Registers before traversal: registering inside onDraw can miss that frame. */
final class DiagnosticImageView extends androidx.appcompat.widget.AppCompatImageView {
  private long request, drawn, visibleDrawn;
  private boolean pending, scrolling;
  private ViewTreeObserver.OnPreDrawListener listener;

  DiagnosticImageView(Context c) {
    super(c);
  }

  void loading() {
    removeListener();
    pending = false;
    drawn = 0;
    visibleDrawn = 0;
  }

  void bound(long request, boolean scrolling) {
    if (pending) DiagnosticLog.event("image.draw_superseded", this.request);
    removeListener();
    this.request = request;
    this.scrolling = scrolling;
    drawn = 0;
    visibleDrawn = 0;
    pending = true;
    final long id = request;
    listener =
        () -> {
          removeListener();
          if (isHardwareAccelerated()) {
            getViewTreeObserver()
                .registerFrameCommitCallback(
                    () -> {
                      // A different bind may have replaced this request before a frame was drawn.
                      if (drawn != id) {
                        DiagnosticLog.event("image.frame_unavailable", id);
                        return;
                      }
                      var recorder = DiagnosticLog.currentRecorder();
                      if (recorder == null) return;
                      long committed = scrolling ? SystemClock.elapsedRealtimeNanos() : 0;
                      DiagnosticLog.event(recorder, "image.frame_commit", id);
                      if (scrolling && visibleDrawn == id && isVisible())
                        DiagnosticLog.event(
                            recorder, "scroll.frame_commit", id, "commit_ns", committed);
                    });
          } else DiagnosticLog.event("image.frame_unavailable", id);
          return true;
        };
    getViewTreeObserver().addOnPreDrawListener(listener);
  }

  private boolean isVisible() {
    if (!isAttachedToWindow() || !isShown()) return false;
    Rect bounds = new Rect();
    return getGlobalVisibleRect(bounds) && !bounds.isEmpty();
  }

  private void removeListener() {
    if (listener != null && getViewTreeObserver().isAlive())
      getViewTreeObserver().removeOnPreDrawListener(listener);
    listener = null;
  }

  @Override
  protected void onDetachedFromWindow() {
    removeListener();
    if (pending) DiagnosticLog.event("image.draw_detached", request);
    pending = false;
    visibleDrawn = 0;
    super.onDetachedFromWindow();
  }

  @Override
  protected void onDraw(Canvas canvas) {
    super.onDraw(canvas);
    if (!pending || getDrawable() == null) return;
    pending = false;
    drawn = request;
    boolean hardware = isHardwareAccelerated();
    if (scrolling && hardware && DiagnosticLog.currentRecorder() != null && isVisible())
      visibleDrawn = request;
    DiagnosticLog.event("image.draw", request, "hardware", hardware);
  }
}
