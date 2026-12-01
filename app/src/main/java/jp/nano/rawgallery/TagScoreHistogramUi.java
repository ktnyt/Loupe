package jp.nano.rawgallery;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.view.*;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.*;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import java.util.*;

/** Raw score distribution only; never changes learning, judgments or the displayed photo. */
final class TagScoreHistogramUi {
  private static final int BINS = TagScoreDistribution.BIN_COUNT;

  enum State {
    LOADING,
    READY,
    COMPUTING,
    INSUFFICIENT,
    STALE,
    FAILED,
    NO_MODEL
  }

  static final class Data {
    final TagScoreDistribution raw;
    final boolean hasModel, stale;
    final long revision, trace;
    final double threshold;

    Data(Collection<String> inventory, TagScores.Snapshot snapshot) {
      this(inventory, snapshot, 0);
    }

    Data(Collection<String> inventory, TagScores.Snapshot snapshot, long trace) {
      this.trace = trace;
      hasModel = snapshot != null && snapshot.model != null;
      stale = snapshot != null && snapshot.stale;
      revision = snapshot == null ? -1 : snapshot.revision;
      threshold =
          snapshot == null ? TagConfidence.DEFAULT_THRESHOLD : snapshot.preferences.threshold;
      raw = new TagScoreDistribution(inventory, snapshot == null ? Map.of() : snapshot.scores);
    }
  }

  private static int dp(Context c, float value) {
    return GalleryUi.dp(c, value);
  }

  private static TextView text(Context c, int size) {
    TextView v = new TextView(c);
    v.setTextColor(GalleryUi.TEXT);
    v.setTextSize(size);
    v.setIncludeFontPadding(false);
    v.setLineHeight(Math.round(v.getTextSize() * 4 / 3));
    return v;
  }

  static String stateName(State state) {
    switch (state) {
      case LOADING:
        return "分布を取得中";
      case COMPUTING:
        return "現在の基準から計算中";
      case INSUFFICIENT:
        return "見本不足。現在の基準は未反映";
      case STALE:
        return "現在の基準は未反映";
      case FAILED:
        return "更新できませんでした";
      case NO_MODEL:
        return "モデルがありません";
      default:
        return "最新の結果";
    }
  }

  private static StatusView.Symbol symbol(State state) {
    if (state == State.READY) return null;
    if (state == State.FAILED) return StatusView.Symbol.FAILED;
    if (state == State.NO_MODEL || state == State.INSUFFICIENT) return StatusView.Symbol.UNKNOWN;
    return StatusView.Symbol.WAITING;
  }

  private static String threshold(double value) {
    return String.format(Locale.ROOT, "%.2f", value);
  }

  private static String thresholdCount(Context context, Data data, double threshold) {
    boolean known = data != null && (data.hasModel || data.raw.total == 0);
    if (known)
      return context.getString(
          R.string.tag_score_threshold_count, threshold(threshold), data.raw.atOrAbove(threshold));
    return context.getString(R.string.tag_score_threshold_unknown, threshold(threshold));
  }

  private static String visibleState(Data data, State state) {
    return (data != null && data.hasModel ? "前回の分布 · " : "") + stateName(state);
  }

  static String description(Data data, State state, double threshold) {
    StringBuilder s = new StringBuilder("スコアの分布。全写真。").append(stateName(state)).append('。');
    if (data != null) {
      s.append("全写真 ")
          .append(data.raw.total)
          .append("枚、スコアあり ")
          .append(data.raw.scored)
          .append("枚、未計算 ")
          .append(data.raw.unscored)
          .append("枚。");
      if (data.hasModel) {
        if (state != State.READY) s.append("前回の完成分布。");
        s.append("スコア ")
            .append(threshold(threshold))
            .append("以上 ")
            .append(data.raw.atOrAbove(threshold))
            .append("枚（生のスコアによる枚数）。");
      } else if (data.raw.total > 0) s.append("分布はまだありません。");
    }
    return s.append("適合スコアは未校正で、正解率ではありません。自分の判断を優先します。").toString();
  }

  static final class Teaching extends LinearLayout {
    final Plot plot;
    private final TextView summary;
    private final StatusView icon;
    private Data bound;
    private State boundState;
    private double boundThreshold = Double.NaN;

    Teaching(Context c) {
      super(c);
      setOrientation(VERTICAL);
      setMinimumHeight(dp(c, 48));
      setClickable(true);
      setFocusable(true);
      setBackground(
          new RippleDrawable(
              ColorStateList.valueOf(0x22ffffff), new ColorDrawable(Color.TRANSPARENT), null));
      LinearLayout row = new LinearLayout(c);
      row.setGravity(Gravity.CENTER_VERTICAL);
      addView(row, new LayoutParams(-1, -2));
      icon = new StatusView(c);
      icon.asCompact();
      icon.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
      row.addView(icon, new LayoutParams(dp(c, 20), dp(c, 20)));
      summary = text(c, 13);
      summary.setLineHeight(Math.round(summary.getTextSize() * 18 / 13));
      summary.setTextColor(0xffa9a9a4);
      summary.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
      row.addView(summary, new LayoutParams(0, -2, 1));
      plot = new Plot(c);
      plot.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
      LayoutParams p = new LayoutParams(-1, -2);
      p.topMargin = dp(c, 4);
      addView(plot, p);
    }

    void bind(Data data, State state, double threshold) {
      if (bound == data && boundState == state && boundThreshold == threshold) return;
      bound = data;
      boundState = state;
      boundThreshold = threshold;
      plot.bind(data, state, threshold);
      StatusView.Symbol glyph = symbol(state);
      if (glyph == null) {
        icon.clear();
        icon.setVisibility(GONE);
      } else {
        icon.show(glyph, stateName(state));
        icon.setVisibility(VISIBLE);
      }
      String score = thresholdCount(getContext(), data, threshold);
      String line =
          "全写真  "
              + score
              + "  未計算 "
              + (data == null ? "—" : data.raw.unscored + "枚")
              + (state == State.READY ? "" : "\n" + visibleState(data, state));
      android.text.SpannableString styled = new android.text.SpannableString(line);
      int start = line.indexOf(score), end = start + score.length();
      styled.setSpan(new android.text.style.ForegroundColorSpan(GalleryUi.TEXT), start, end, 0);
      styled.setSpan(new android.text.style.RelativeSizeSpan(14f / 13), start, end, 0);
      styled.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), start, end, 0);
      summary.setText(styled);
      setStateDescription(stateName(state));
      setContentDescription(description(data, state, threshold) + "押すと各区間の枚数を見られます。");
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
      super.onInitializeAccessibilityNodeInfo(info);
      info.setClassName(Button.class.getName());
    }
  }

  static final class Plot extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Typeface axisTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private final PathEffect unknownOutline = new DashPathEffect(new float[] {3, 3}, 0);
    private final boolean detailed;
    private final float labelSize, labelLine;
    private Data data;
    private State state = State.LOADING;
    private double threshold = .6;
    private float[] heights = new float[BINS];
    private ValueAnimator animation;

    Plot(Context c) {
      this(c, false);
    }

    Plot(Context c, boolean detailed) {
      super(c);
      this.detailed = detailed;
      TextView unit = text(c, 12);
      float density = getResources().getDisplayMetrics().density;
      labelSize = unit.getTextSize() / density;
      labelLine = unit.getLineHeight() / density;
    }

    void bind(Data next, State state, double threshold) {
      if (next == data) {
        this.state = state;
        this.threshold = threshold;
        setContentDescription(description(next, state, threshold));
        invalidate();
        return;
      }
      float[] target = new float[BINS];
      if (next != null && next.hasModel) {
        int max = next.raw.maximum();
        for (int i = 0; i < BINS; i++) target[i] = max == 0 ? 0 : next.raw.count(i) / (float) max;
      }
      boolean changed = !Arrays.equals(heights, target), had = data != null && data.hasModel;
      if (animation != null) animation.cancel();
      data = next;
      this.state = state;
      this.threshold = threshold;
      if (had && changed && ValueAnimator.areAnimatorsEnabled()) {
        float[] start = heights.clone();
        animation = ValueAnimator.ofFloat(0, 1);
        animation.setDuration(180);
        animation.addUpdateListener(
            a -> {
              float f = (float) a.getAnimatedValue();
              for (int i = 0; i < BINS; i++) heights[i] = start[i] + (target[i] - start[i]) * f;
              invalidate();
            });
        animation.start();
      } else heights = target;
      setContentDescription(description(next, state, threshold));
      invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
      if (animation != null) animation.cancel();
      super.onDetachedFromWindow();
    }

    @Override
    protected void onMeasure(int width, int height) {
      setMeasuredDimension(
          resolveSize(dp(getContext(), 72), width),
          resolveSize(
              dp(getContext(), detailed ? 124 + labelLine * 3 + 12 : 48 + labelLine + 8), height));
    }

    @Override
    protected void onDraw(Canvas original) {
      float density = getResources().getDisplayMetrics().density;
      int saved = original.save();
      original.scale(density, density);
      Canvas c = original;
      float w = getWidth() / density;
      paint.setTypeface(axisTypeface);
      paint.setTextSize(labelSize);
      paint.setTextAlign(Paint.Align.LEFT);
      boolean known = data != null && data.hasModel;
      String maximum =
          known
              ? Integer.toString(data.raw.maximum())
              : data != null && data.raw.total == 0 ? "0" : "—";
      float left = detailed ? 0 : paint.measureText(maximum) + 6,
          right = w,
          top = detailed ? labelLine * 2 + 4 : 4,
          bottom = top + (detailed ? 124 : 48);
      if (!known) {
        paint.setColor(0xff3e3e44);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1);
        paint.setPathEffect(unknownOutline);
        c.drawRoundRect(left + .5f, top + .5f, right - .5f, bottom - .5f, 3, 3, paint);
        paint.setPathEffect(null);
        if (data != null && data.raw.total == 0) {
          paint.setStyle(Paint.Style.FILL);
          paint.setColor(0xffa9a9a4);
          paint.setTextAlign(Paint.Align.CENTER);
          c.drawText(
              "0枚",
              (left + right) / 2,
              (top + bottom - paint.ascent() - paint.descent()) / 2,
              paint);
          paint.setTextAlign(Paint.Align.LEFT);
        }
      } else {
        float step = (right - left) / BINS;
        paint.setColor(state == State.READY ? 0xff8a8a85 : 0xff3e3e44);
        paint.setStyle(Paint.Style.FILL);
        for (int i = 0; i < BINS; i++) {
          float bar = heights[i] <= 0 ? 0 : Math.max(2, heights[i] * (bottom - top));
          c.drawRoundRect(
              left + i * step, bottom - bar, left + (i + 1) * step - 1, bottom, 2, 2, paint);
        }
        paint.setColor(GalleryUi.TEXT);
        paint.setStrokeWidth(2);
        float x = Math.min(right - 1, left + (float) threshold * (right - left));
        c.drawLine(x, top - 3, x, bottom, paint);
      }
      paint.setStyle(Paint.Style.FILL);
      paint.setColor(0xffa9a9a4);
      if (detailed) {
        c.drawText(maximum + "枚", left, labelLine - 2, paint);
        String value = threshold(threshold);
        float tw = paint.measureText(value),
            x =
                Math.max(
                    left, Math.min(right - tw, left + (float) threshold * (right - left) - tw / 2));
        paint.setColor(GalleryUi.TEXT);
        c.drawText(value, x, labelLine * 2 - 2, paint);
      } else {
        paint.setTextAlign(Paint.Align.RIGHT);
        c.drawText(maximum, left - 6, top - paint.ascent(), paint);
        if (known && data.raw.maximum() > 0) c.drawText("0", left - 6, bottom, paint);
        paint.setTextAlign(Paint.Align.LEFT);
      }
      paint.setColor(0xffa9a9a4);
      paint.setTextAlign(Paint.Align.LEFT);
      c.drawText("0", left, bottom + labelLine, paint);
      paint.setTextAlign(Paint.Align.CENTER);
      c.drawText("0.5", (left + right) / 2, bottom + labelLine, paint);
      paint.setTextAlign(Paint.Align.RIGHT);
      c.drawText("1", right, bottom + labelLine, paint);
      paint.setTextAlign(Paint.Align.LEFT);
      c.restoreToCount(saved);
    }
  }

  static final class Detail extends ScrollView {
    final LinearLayout column, table;
    final Plot plot;
    final TextView count, status, above;
    final TextView[] values = new TextView[BINS];
    private final Rect visible = new Rect();
    private Runnable onClose;
    private int columns;
    private Data bound;
    private State boundState;
    private double boundThreshold = Double.NaN;

    Detail(Context c) {
      super(c);
      setFillViewport(false);
      column = new LinearLayout(c);
      column.setOrientation(LinearLayout.VERTICAL);
      column.setPadding(0, 0, 0, dp(c, 20));
      addView(column, new LayoutParams(-1, -2));
      View handle = new View(c);
      handle.setBackground(GalleryUi.shape(c, 0xff4a4a50, 2));
      handle.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
      LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(dp(c, 32), dp(c, 4));
      hp.gravity = Gravity.CENTER_HORIZONTAL;
      hp.topMargin = hp.bottomMargin = dp(c, 12);
      column.addView(handle, hp);
      TextView title = text(c, 20);
      title.setText("スコアの分布");
      title.setTypeface(Typeface.create(Typeface.DEFAULT, 600, false));
      title.setAccessibilityHeading(true);
      add(title, 24, 0, 24, 4);
      count = text(c, 14);
      count.setTextColor(0xffa9a9a4);
      add(count, 24, 0, 24, 0);
      status = text(c, 12);
      status.setTextColor(0xffa9a9a4);
      add(status, 24, 4, 24, 0);
      plot = new Plot(c, true);
      add(plot, 24, 12, 24, 0);
      above = text(c, 15);
      above.setTypeface(Typeface.create(Typeface.DEFAULT, 600, false));
      above.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
      add(above, 24, 12, 24, 0);
      table = new LinearLayout(c);
      table.setOrientation(LinearLayout.VERTICAL);
      add(table, 24, 12, 24, 0);
      for (int i = 0; i < BINS; i++) values[i] = text(c, 14);
      Button close =
          TagDetailUi.action(
              c,
              "閉じる",
              false,
              () -> {
                if (onClose != null) onClose.run();
              });
      add(close, 16, 16, 16, 0);
    }

    private void add(View v, int left, int top, int right, int bottom) {
      LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
      p.setMargins(
          dp(getContext(), left),
          dp(getContext(), top),
          dp(getContext(), right),
          dp(getContext(), bottom));
      column.addView(v, p);
    }

    @Override
    protected void onMeasure(int width, int height) {
      int availableWidth =
          MeasureSpec.getMode(width) == MeasureSpec.UNSPECIFIED
              ? MaterialUi.width(getContext())
              : MeasureSpec.getSize(width);
      prepareRows(availableWidth);
      getWindowVisibleDisplayFrame(visible);
      int available =
          visible.height() > 0 ? visible.height() : getResources().getDisplayMetrics().heightPixels;
      int cap = (int) (available * .9f);
      if (MeasureSpec.getMode(height) != MeasureSpec.UNSPECIFIED)
        cap = Math.min(MeasureSpec.getSize(height), cap);
      super.onMeasure(width, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST));
    }

    private void prepareRows(int width) {
      int needed =
          (int) Math.ceil(values[0].getPaint().measureText("0.00–0.05") + dp(getContext(), 16));
      int next = (width - dp(getContext(), 48)) / 4 >= needed ? 4 : 2;
      if (next != columns) {
        columns = next;
        table.removeAllViews();
        for (int start = 0; start < BINS; start += columns) {
          LinearLayout row = new LinearLayout(getContext());
          for (int i = start; i < start + columns; i++) {
            LinearLayout cell = new LinearLayout(getContext());
            cell.setOrientation(LinearLayout.VERTICAL);
            TextView range = text(getContext(), 12);
            range.setText(
                String.format(
                    Locale.ROOT, "%.2f–%.2f", i / (double) BINS, (i + 1) / (double) BINS));
            range.setTextColor(0xffa9a9a4);
            range.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            cell.addView(range);
            if (values[i].getParent() != null)
              ((android.view.ViewGroup) values[i].getParent()).removeView(values[i]);
            cell.addView(values[i]);
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, -2, 1);
            cp.rightMargin = i % columns == columns - 1 ? 0 : dp(getContext(), 8);
            row.addView(cell, cp);
          }
          LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-1, -2);
          rp.topMargin = dp(getContext(), 4);
          table.addView(row, rp);
        }
      }
    }

    void bind(Data data, State state, double threshold) {
      if (bound == data && boundState == state && boundThreshold == threshold) return;
      bound = data;
      boundState = state;
      boundThreshold = threshold;
      count.setText(
          data == null
              ? "全写真 · 未取得"
              : "全写真 " + data.raw.total + "枚 · 未計算 " + data.raw.unscored + "枚");
      status.setText(state == State.READY ? stateName(state) : visibleState(data, state));
      status.setVisibility(state == State.READY ? GONE : VISIBLE);
      plot.bind(data, state, threshold);
      boolean have = data != null && data.hasModel;
      above.setText(thresholdCount(getContext(), data, threshold));
      table.setVisibility(have ? VISIBLE : GONE);
      for (int i = 0; i < BINS; i++) {
        values[i].setText(have ? Integer.toString(data.raw.count(i)) : "—");
        values[i].setContentDescription(
            String.format(Locale.ROOT, "%.2fから%.2f", i / (double) BINS, (i + 1) / (double) BINS)
                + (i == BINS - 1 ? "、1を含む" : "")
                + "、"
                + values[i].getText()
                + "枚");
      }
    }
  }

  static Dialog dialog(Activity activity, Detail content) {
    BottomSheetDialog dialog = new BottomSheetDialog(activity);
    dialog.setCanceledOnTouchOutside(true);
    content.onClose = dialog::dismiss;
    dialog.setContentView(content);
    dialog.create();
    DiagnosticWindow.install(dialog.getWindow());
    SheetDiagnostics.install(dialog);
    MaterialUi.sheet(dialog);
    dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
    WindowManager.LayoutParams attrs = dialog.getWindow().getAttributes();
    attrs.dimAmount = .64f;
    dialog.getWindow().setAttributes(attrs);
    dialog.getWindow().getDecorView().setAccessibilityPaneTitle("スコアの分布");
    return dialog;
  }
}
