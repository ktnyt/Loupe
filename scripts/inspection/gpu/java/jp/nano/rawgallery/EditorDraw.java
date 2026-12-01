package jp.nano.rawgallery;

import static jp.nano.rawgallery.DrawComparison.*;

import android.app.Instrumentation;
import android.graphics.*;
import android.os.SystemClock;
import android.view.*;
import java.lang.reflect.Field;
import org.json.JSONObject;

/** Uses the actual point/viewport pointer handlers with precomputed synthetic pixels. */
final class EditorDraw implements DrawComparison.Scene {
  private final MainActivity app;
  private final boolean curve;
  private final Bitmap chart = tile(), overlay = tile();
  private final Field detailBitmap, detailSource;
  private RawEditCurvePanel panel;
  private RawEditImageView viewport;
  private RawEditState state;
  private int moves, changes, uploads, detailDraws, curveDraws, lastBucket = -1;
  private long down;
  private float startX, startY, startDx;
  private long startRevision;

  EditorDraw(MainActivity app, String name) throws Exception {
    this.app = app;
    curve = name.equals("curve");
    detailBitmap = field(RawEditImageView.class, "detail");
    detailSource = field(RawEditImageView.class, "detailSource");
    overlay.eraseColor(0xff79516e);
  }

  @Override
  public void prepare(Instrumentation t) throws Exception {
    ui(
        t,
        () -> {
          require(protectedWindow(app));
          if (curve) {
            state = RawEditState.neutral();
            state = state.withCurve(0, state.curve(0).add(.5f, .5f));
            panel =
                new RawEditCurvePanel(
                    app,
                    state,
                    0,
                    new RawEditCurvePanel.Listener() {
                      public void begin() {}

                      public void end(boolean cancel) {}

                      public void undo() {}

                      public void redo() {}

                      public void changed(RawEditState next) {
                        if (!next.equals(state)) {
                          state = next;
                          changes++;
                        }
                        panel.update(state, true, false);
                      }
                    });
            app.setContentView(panel);
          } else {
            viewport = new RawEditImageView(app);
            viewport.setFullDimensions(4800, 3200);
            viewport.replace(chart);
            viewport.setViewportListener(this::publishDetail);
            app.setContentView(viewport);
          }
        });
    if (!curve) {
      await(
          t,
          () -> {
            require(protectedWindow(app));
            return viewport.getWidth() > 0 && viewport.getHeight() > 0;
          });
      ui(
          t,
          () -> {
            viewport.restorePose(2.5f, 0, 0);
            publishDetail();
          });
    }
  }

  private void publishDetail() {
    RectF source = viewport.visibleSource();
    if (!source.isEmpty()) {
      viewport.setDetail(overlay, source);
      uploads++;
    }
  }

  @Override
  public boolean ready() throws Exception {
    if (curve)
      return panel.graph.isShown()
          && panel.graph.isHardwareAccelerated()
          && panel.graph.getWidth() > 0
          && state.curve(0).size() == 3;
    return viewport.isShown()
        && viewport.isHardwareAccelerated()
        && viewport.zoom > 1
        && detailBitmap.get(viewport) == overlay;
  }

  @Override
  public void begin() {
    down = SystemClock.uptimeMillis();
    View target;
    if (curve) {
      startX = panel.graph.sx(.5f);
      startY = panel.graph.sy(.5f);
      target = panel.graph;
    } else {
      startX = viewport.getWidth() * .3f;
      startY = viewport.getHeight() * .5f;
      startDx = viewport.dx;
      startRevision = viewport.viewportRevision();
      uploads = 0;
      target = viewport;
    }
    touch(target, down, MotionEvent.ACTION_DOWN, startX, startY);
  }

  @Override
  public void step(float progress) {
    int bucket = Math.min(40, (int) (progress * 40));
    if (bucket == lastBucket) return;
    lastBucket = bucket;
    // About 40 ms per move. Leave a natural traversal for the tile posted after a
    // viewport change, which clears its previous detail synchronously.
    float t = bucket / 40f;
    View target = curve ? panel.graph : viewport;
    float x = curve ? panel.graph.sx(.5f + .16f * t) : startX + viewport.getWidth() * .36f * t;
    float y = curve ? panel.graph.sy(.5f + .22f * t) : startY;
    touch(target, down, MotionEvent.ACTION_MOVE, x, y);
    moves++;
    if (bucket == 40) touch(target, down, MotionEvent.ACTION_UP, x, y);
  }

  @Override
  public void observe() throws Exception {
    if (curve) {
      require(panel.graph.isShown() && panel.graph.isHardwareAccelerated());
      if (changes > 0) curveDraws++;
    } else {
      require(viewport.isShown() && viewport.isHardwareAccelerated());
      RectF source = (RectF) detailSource.get(viewport);
      if (viewport.viewportRevision() > startRevision
          && detailBitmap.get(viewport) == overlay
          && source != null
          && !source.isEmpty()) detailDraws++;
    }
  }

  @Override
  public void check(JSONObject report) throws Exception {
    report
        .put("delivered_move_actions", moves)
        .put("curve_changes", changes)
        .put("curve_updated_predraws", curveDraws)
        .put("detail_republications", uploads)
        .put("detail_present_predraws", detailDraws);
    require(moves >= 10);
    if (curve) {
      float x = state.curve(0).x(1), y = state.curve(0).y(1);
      report
          .put("point_end_x_milli", Math.round(1000 * x))
          .put("point_end_y_milli", Math.round(1000 * y));
      require(
          changes >= 5
              && curveDraws >= 3
              && Math.abs(x - .66f) < .015f
              && Math.abs(y - .72f) < .015f);
    } else {
      float dx = viewport.dx - startDx;
      report
          .put("pan_x_px", Math.round(dx))
          .put("viewport_changes", viewport.viewportRevision() - startRevision);
      require(uploads >= 5 && detailDraws >= 3 && dx > viewport.getWidth() * .3f);
    }
  }
}
