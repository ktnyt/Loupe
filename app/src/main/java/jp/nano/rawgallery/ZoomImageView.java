package jp.nano.rawgallery;

import android.content.Context;
import android.graphics.*;
import android.view.*;
import java.lang.ref.WeakReference;
import java.util.function.BooleanSupplier;

public final class ZoomImageView extends View {
  private Bitmap bitmap;
  private java.util.function.IntConsumer pageListener;

  public void setPageListener(java.util.function.IntConsumer listener) {
    pageListener = listener;
  }

  private java.util.function.Consumer<Boolean> zoomListener;

  void setZoomListener(java.util.function.Consumer<Boolean> listener) {
    zoomListener = listener;
  }

  private void zoomChanged() {
    if (zoomListener != null) zoomListener.accept(zoom > 1);
  }

  boolean isZoomed() {
    return zoom > 1;
  }

  RectF photoBounds() {
    if (bitmap == null) return null;
    float fit =
        Math.min(getWidth() / (float) bitmap.getWidth(), getHeight() / (float) bitmap.getHeight());
    float w = bitmap.getWidth() * fit * zoom, h = bitmap.getHeight() * fit * zoom;
    return new RectF(
        (getWidth() - w) / 2 + dx,
        (getHeight() - h) / 2 + dy,
        (getWidth() + w) / 2 + dx,
        (getHeight() + h) / 2 + dy);
  }

  private boolean multiTouch, doubleTap;
  private float zoom = 1, dx = 0, dy = 0, lastX, lastY;
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
  private final RectF drawDestination = new RectF();
  private final ScaleGestureDetector scale;
  private final GestureDetector gesture;
  private ViewerBind viewerBind;

  private static final class ViewerBind {
    final ViewerTrace trace;
    final int stage;
    final BooleanSupplier current;
    ViewTreeObserver observer;
    ViewTreeObserver.OnPreDrawListener listener;
    ViewerFrame frame;

    ViewerBind(ViewerTrace trace, int stage, BooleanSupplier current) {
      this.trace = trace;
      this.stage = stage;
      this.current = current;
    }

    boolean pending() {
      return trace.pending(stage) && current.getAsBoolean();
    }
  }

  /** A callback already taken by ViewRoot can outlive cancellation and the entire viewer. */
  private static final class ViewerFrame implements Runnable {
    final WeakReference<ZoomImageView> view;
    final boolean hardware;
    boolean drawn;

    ViewerFrame(ZoomImageView view, boolean hardware) {
      this.view = new WeakReference<>(view);
      this.hardware = hardware;
    }

    @Override
    public void run() {
      ZoomImageView target = view.get();
      if (target != null) target.viewerFrameCompleted(this);
    }
  }

  public ZoomImageView(Context c) {
    super(c);
    setContentDescription("写真。ピンチで拡大、ダブルタップで切り替え");
    scale =
        new ScaleGestureDetector(
            c,
            new ScaleGestureDetector.SimpleOnScaleGestureListener() {
              public boolean onScale(ScaleGestureDetector d) {
                zoom = Math.max(1, Math.min(8, zoom * d.getScaleFactor()));
                if (zoom == 1) {
                  dx = 0;
                  dy = 0;
                }
                zoomChanged();
                invalidate();
                return true;
              }
            });
    gesture =
        new GestureDetector(
            c,
            new GestureDetector.SimpleOnGestureListener() {
              public boolean onDown(android.view.MotionEvent e) {
                return true;
              }

              @Override
              public void onLongPress(MotionEvent event) {
                if (!isLongClickable()
                    || multiTouch
                    || doubleTap
                    || scale.isInProgress()
                    || !isAttachedToWindow()) return;
                RectF bounds = photoBounds();
                if (bounds != null && bounds.contains(event.getX(), event.getY()))
                  performLongClick();
              }

              public boolean onFling(MotionEvent first, MotionEvent last, float vx, float vy) {
                if (pageListener == null || multiTouch || zoom > 1 || first == null) return false;
                float dx = last.getX() - first.getX(), dy = last.getY() - first.getY();
                if (Math.abs(dx) < 64 * getResources().getDisplayMetrics().density
                    || Math.abs(dx) < Math.abs(dy) * 1.5
                    || Math.abs(vx) < 200) return false;
                pageListener.accept(dx < 0 ? 1 : -1);
                return true;
              }

              public boolean onDoubleTap(MotionEvent e) {
                doubleTap = true;
                zoom = zoom > 1 ? 1 : 2.5f;
                dx = 0;
                dy = 0;
                zoomChanged();
                invalidate();
                return true;
              }
            });
  }

  void focusOn(float x, float y) {
    if (bitmap == null || getWidth() == 0 || getHeight() == 0) return;
    float fit =
        Math.min(getWidth() / (float) bitmap.getWidth(), getHeight() / (float) bitmap.getHeight());
    zoom = 4;
    dx = (.5f - x) * bitmap.getWidth() * fit * zoom;
    dy = (.5f - y) * bitmap.getHeight() * fit * zoom;
    zoomChanged();
    invalidate();
  }

  public void toggleZoom() {
    zoom = zoom > 1 ? 1 : 2.5f;
    dx = 0;
    dy = 0;
    zoomChanged();
    invalidate();
  }

  public void setBitmap(Bitmap b) {
    setBitmap(b, false);
  }

  /** A same-photo presentation change can retain its normalized zoom pose. */
  public void setBitmap(Bitmap b, boolean preservePose) {
    setViewerBitmap(b, preservePose, null, ViewerTrace.PREVIEW, null);
  }

  void setViewerBitmap(
      Bitmap b, boolean preservePose, ViewerTrace trace, int stage, BooleanSupplier current) {
    finishViewerBind(ViewerTrace.SUPERSEDED);
    bitmap = b;
    if (b != null && trace != null && trace.pending(stage)) {
      viewerBind = new ViewerBind(trace, stage, current);
      trace.bound(stage);
      if (isAttachedToWindow()) observeViewerBind();
    }
    if (!preservePose) {
      zoom = 1;
      dx = 0;
      dy = 0;
    }
    zoomChanged();
    invalidate();
  }

  @Override
  protected void onAttachedToWindow() {
    super.onAttachedToWindow();
    if (viewerBind != null) observeViewerBind();
  }

  @Override
  protected void onDetachedFromWindow() {
    finishViewerBind(ViewerTrace.DETACHED);
    super.onDetachedFromWindow();
  }

  private void observeViewerBind() {
    ViewerBind binding = viewerBind;
    if (!binding.pending()) {
      finishViewerBind(ViewerTrace.STALE);
      return;
    }
    binding.observer = getViewTreeObserver();
    binding.listener = () -> viewerPreDraw(binding);
    binding.observer.addOnPreDrawListener(binding.listener);
  }

  private boolean viewerPreDraw(ViewerBind binding) {
    if (viewerBind != binding) return true;
    if (!binding.pending() || !isAttachedToWindow()) finishViewerBind(ViewerTrace.STALE);
    else if (binding.frame == null) {
      ViewerFrame frame = new ViewerFrame(this, isHardwareAccelerated());
      binding.frame = frame;
      if (frame.hardware) binding.observer.registerFrameCommitCallback(frame);
      // Software traversal has no submission callback. End after this UI turn's draw, if any.
      else if (!post(frame)) finishViewerBind(ViewerTrace.UNAVAILABLE);
    } else if (!binding.frame.drawn) finishViewerBind(ViewerTrace.UNAVAILABLE);
    return true;
  }

  private void viewerDrawn(Canvas canvas) {
    ViewerBind binding = viewerBind;
    ViewerFrame frame = binding.frame;
    // An offscreen software snapshot of a hardware window does not consume its observation.
    if (frame == null || frame.drawn || frame.hardware != canvas.isHardwareAccelerated()) return;
    if (!binding.pending()) {
      finishViewerBind(ViewerTrace.STALE);
      return;
    }
    frame.drawn = true;
    binding.trace.drawn(binding.stage, frame.hardware);
  }

  private void viewerFrameCompleted(ViewerFrame frame) {
    ViewerBind binding = viewerBind;
    if (binding == null || binding.frame != frame) return;
    if (!binding.pending() || !isAttachedToWindow()) finishViewerBind(ViewerTrace.STALE);
    else if (!frame.hardware || !frame.drawn) finishViewerBind(ViewerTrace.UNAVAILABLE);
    else {
      finishViewerBind(null);
      binding.trace.committed(binding.stage);
    }
  }

  void finishViewerBind(String reason) {
    ViewerBind binding = viewerBind;
    if (binding == null) return;
    viewerBind = null;
    if (binding.observer != null && binding.observer.isAlive()) {
      binding.observer.removeOnPreDrawListener(binding.listener);
      if (binding.frame != null && binding.frame.hardware)
        binding.observer.unregisterFrameCommitCallback(binding.frame);
    }
    if (binding.frame != null && !binding.frame.hardware) removeCallbacks(binding.frame);
    if (reason != null) binding.trace.end(binding.stage, reason);
  }

  protected void onDraw(Canvas c) {
    super.onDraw(c);
    if (bitmap == null) return;
    float fit =
        Math.min(getWidth() / (float) bitmap.getWidth(), getHeight() / (float) bitmap.getHeight());
    float w = bitmap.getWidth() * fit * zoom, h = bitmap.getHeight() * fit * zoom;
    dx =
        Math.max(
            -Math.max(0, (w - getWidth()) / 2), Math.min(Math.max(0, (w - getWidth()) / 2), dx));
    dy =
        Math.max(
            -Math.max(0, (h - getHeight()) / 2), Math.min(Math.max(0, (h - getHeight()) / 2), dy));
    float x = (getWidth() - w) / 2 + dx, y = (getHeight() - h) / 2 + dy;
    drawDestination.set(x, y, x + w, y + h);
    c.drawBitmap(bitmap, null, drawDestination, paint);
    if (viewerBind != null && !drawDestination.isEmpty() && !c.quickReject(drawDestination))
      viewerDrawn(c);
  }

  public boolean onTouchEvent(MotionEvent e) {
    if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
      multiTouch = false;
      doubleTap = false;
    }
    if (e.getPointerCount() > 1) multiTouch = true;
    scale.onTouchEvent(e);
    gesture.onTouchEvent(e);
    if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
      lastX = e.getX();
      lastY = e.getY();
    } else if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
      if (!scale.isInProgress() && e.getPointerCount() == 1 && zoom > 1) {
        dx += e.getX() - lastX;
        dy += e.getY() - lastY;
        invalidate();
      }
      lastX = e.getX();
      lastY = e.getY();
    } else if (e.getActionMasked() == MotionEvent.ACTION_UP) performClick();
    return true;
  }

  public boolean performClick() {
    super.performClick();
    return true;
  }
}
