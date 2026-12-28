package jp.nano.rawgallery;

import android.content.Context;
import android.graphics.Typeface;
import android.widget.*;
import com.google.android.material.button.MaterialButton;

final class RankingControls {
  static Button action(Context c, String title, boolean primary, Runnable action) {
    Button b = new ActionButton(c);
    if (primary) MaterialUi.filled(b);
    else MaterialUi.outlined(b);
    b.setText(title);
    b.setContentDescription(title);
    b.setAllCaps(false);
    b.setMinWidth(0);
    b.setMinimumWidth(0);
    b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    b.setOnClickListener(
        v -> {
          GalleryUi.feedback(v);
          try (DiagnosticLog.Scope ignored = DiagnosticLog.span("action.button")) {
            action.run();
          }
        });
    b.setTextSize(primary ? 15 : 14);
    b.setIncludeFontPadding(false);
    b.setMinHeight(GalleryUi.dp(c, primary ? 52 : 48));
    b.setMinimumHeight(GalleryUi.dp(c, primary ? 52 : 48));
    b.setPadding(GalleryUi.dp(c, 16), GalleryUi.dp(c, 6), GalleryUi.dp(c, 16), GalleryUi.dp(c, 6));
    android.text.SpannableString label = new android.text.SpannableString(" " + title);
    label.setSpan(
        new android.text.style.ReplacementSpan() {
          public int getSize(
              android.graphics.Paint paint,
              CharSequence value,
              int start,
              int end,
              android.graphics.Paint.FontMetricsInt fm) {
            return GalleryUi.dp(c, 26);
          }

          public void draw(
              android.graphics.Canvas canvas,
              CharSequence value,
              int start,
              int end,
              float x,
              int top,
              int y,
              int bottom,
              android.graphics.Paint paint) {
            int n = GalleryUi.dp(c, 18);
            int center = Math.round(y + (paint.ascent() + paint.descent()) / 2);
            if (b.getTag() == StatusView.Symbol.RUNNING) {
              StatusView.glyph(
                  canvas,
                  new android.graphics.Paint(3),
                  StatusView.Symbol.RUNNING,
                  x,
                  center - n / 2,
                  n,
                  paint.getColor(),
                  android.animation.ValueAnimator.areAnimatorsEnabled()
                      ? (android.os.SystemClock.uptimeMillis() % 1000) * .36f
                      : 0);
              if (b.isShown() && android.animation.ValueAnimator.areAnimatorsEnabled())
                b.postInvalidateDelayed(50);
              return;
            }
            ActionIcon icon = new ActionIcon(title, c.getResources().getDisplayMetrics().density);
            icon.setBounds((int) x, center - n / 2, (int) x + n, center + n / 2);
            icon.setTintList(android.content.res.ColorStateList.valueOf(paint.getColor()));
            icon.draw(canvas);
          }
        },
        0,
        1,
        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    b.setText(label);
    return b;
  }

  private static final class ActionButton extends MaterialButton {
    private final android.graphics.Paint badge = new android.graphics.Paint(3);

    ActionButton(Context c) {
      super(c);
      setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
    }

    protected void onDraw(android.graphics.Canvas canvas) {
      super.onDraw(canvas);
      if (getTag() == StatusView.Symbol.FAILED) {
        int d = GalleryUi.dp(getContext(), 18),
            x = getWidth() - GalleryUi.dp(getContext(), 24),
            y = GalleryUi.dp(getContext(), 3);
        badge.setStyle(android.graphics.Paint.Style.FILL);
        badge.setColor(0xff0b0b0d);
        canvas.drawCircle(x + d / 2f, y + d / 2f, d / 2f + GalleryUi.dp(getContext(), 2), badge);
        StatusView.glyph(canvas, badge, StatusView.Symbol.FAILED, x, y, d, 0xffff8a7a, 0);
      }
    }
  }

  static Button dockButton(Context c, String title, Runnable action) {
    Button b = GalleryUi.button(c, title, action);
    MaterialUi.text(b);
    b.setTextSize(12);
    b.setIncludeFontPadding(false);
    b.setMinHeight(GalleryUi.dp(c, 64));
    b.setMinimumHeight(GalleryUi.dp(c, 64));
    ActionIcon icon = new ActionIcon(title, c.getResources().getDisplayMetrics().density);
    int size = GalleryUi.dp(c, 24);
    icon.setBounds(0, 0, size, size);
    b.setCompoundDrawables(null, icon, null, null);
    b.setCompoundDrawablePadding(GalleryUi.dp(c, 4));
    return b;
  }

  static LinearLayout dock(Context c, Button... buttons) {
    LinearLayout row = new LinearLayout(c);
    for (Button b : buttons) row.addView(b, new LinearLayout.LayoutParams(0, -2, 1));
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
    p.leftMargin = -GalleryUi.dp(c, 8);
    p.rightMargin = -GalleryUi.dp(c, 8);
    row.setLayoutParams(p);
    return row;
  }

  static void footer(LinearLayout root, int first) {
    GalleryUi.bottomControls(root, first);
    ScrollView scroll = (ScrollView) root.getChildAt(root.getChildCount() - 1);
    LinearLayout panel = (LinearLayout) scroll.getChildAt(0);
    Context c = root.getContext();
    panel.setBackgroundColor(0xff0b0b0d);
    panel.setPadding(
        GalleryUi.dp(c, 16), GalleryUi.dp(c, 10), GalleryUi.dp(c, 16), GalleryUi.dp(c, 20));
  }

  static void gaps(LinearLayout box) {
    for (int i = 1; i < box.getChildCount(); i++) {
      LinearLayout.LayoutParams p =
          box.getChildAt(i).getLayoutParams() instanceof LinearLayout.LayoutParams
              ? (LinearLayout.LayoutParams) box.getChildAt(i).getLayoutParams()
              : new LinearLayout.LayoutParams(-1, -2);
      p.topMargin = GalleryUi.dp(box.getContext(), 8);
      box.getChildAt(i).setLayoutParams(p);
    }
  }
}
