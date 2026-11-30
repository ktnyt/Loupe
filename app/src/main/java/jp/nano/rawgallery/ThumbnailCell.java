package jp.nano.rawgallery;

import android.content.Context;
import android.graphics.*;
import android.util.TypedValue;
import android.view.View;
import android.widget.*;

/** Square photo tile. Metadata occupies only small overlays, never a separate row. */
final class ThumbnailCell extends FrameLayout {
  final ImageView image;
  final Badges badges;
  int fixedHeight;

  ThumbnailCell(Context context) {
    super(context);
    setBackgroundColor(0xff22272a);
    image = new DiagnosticImageView(context);
    image.setScaleType(ImageView.ScaleType.CENTER_CROP);
    image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    addView(image, new LayoutParams(-1, -1));
    badges = new Badges(context);
    badges.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    addView(badges, new LayoutParams(-1, -1));
  }

  protected void onMeasure(int width, int height) {
    int side = MeasureSpec.getSize(width);
    super.onMeasure(
        MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY),
        MeasureSpec.makeMeasureSpec(fixedHeight > 0 ? fixedHeight : side, MeasureSpec.EXACTLY));
  }

  private final Path selectedClip = new Path();

  @Override
  protected boolean drawChild(Canvas canvas, View child, long time) {
    if (child == image && badges.photoSelection && badges.selected) {
      int save = canvas.save();
      float inset = GalleryUi.dp(getContext(), 10), radius = GalleryUi.dp(getContext(), 6);
      selectedClip.rewind();
      selectedClip.addRoundRect(
          inset, inset, getWidth() - inset, getHeight() - inset, radius, radius, Path.Direction.CW);
      canvas.clipPath(selectedClip);
      boolean drawn = super.drawChild(canvas, child, time);
      canvas.restoreToCount(save);
      return drawn;
    }
    return super.drawChild(canvas, child, time);
  }

  static final class Badges extends View {
    private static final Typeface BOLD = Typeface.create(Typeface.DEFAULT, Typeface.BOLD);
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path badgePath = new Path();
    private final float density;
    private final android.graphics.drawable.Drawable selectionCloud;
    String camera = "", rank = "";
    int count;
    java.util.List<ShareHistoryUi.Item> shared = java.util.Collections.emptyList();
    private final ShareHistoryUi.Painter sharePainter;
    private String sharedKey;
    private long shareAppeared;

    void shared(String key, java.util.List<ShareHistoryUi.Item> value) {
      shareAppeared =
          key.equals(sharedKey) && ShareHistoryUi.added(shared, value)
              ? ShareHistoryUi.animationStart()
              : 0;
      sharedKey = key;
      shared = value;
    }

    StatusView.Symbol tagState;
    boolean cloud, failed, rankFailed, selectionMode, selected, partial, tagAtRight, photoSelection;
    boolean burstSelection, video;

    Badges(Context context) {
      super(context);
      density = getResources().getDisplayMetrics().density;
      selectionCloud = context.getDrawable(R.drawable.ic_selection_cloud);
      sharePainter = new ShareHistoryUi.Painter(context);
    }

    protected void onDraw(Canvas canvas) {
      canvas.save();
      canvas.scale(density, density);
      float w = getWidth() / density, h = getHeight() / density;
      paint.setTextSize(10);
      paint.setTypeface(BOLD);
      if (!camera.isEmpty() && !camera.equals("その他")) {
        box(canvas, 5, 5, paint.measureText(camera) + 12, 21);
        paint.setColor(Color.WHITE);
        canvas.drawText(camera, 11, 19, paint);
      }
      if (shared.isEmpty() && cloud && photoSelection && selectionMode) {
        float edge = selected ? 14 : 5, left = w - edge - 24, top = h - edge - 20;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0x9e000000);
        canvas.drawRoundRect(left, top, left + 24, top + 20, 10, 10, paint);
        int save = canvas.save();
        canvas.translate(left + 5, top + 3);
        selectionCloud.setBounds(0, 0, 14, 14);
        selectionCloud.draw(canvas);
        canvas.restoreToCount(save);
      }
      if (shared.isEmpty() && cloud && !selectionMode) {
        box(canvas, w - 29, h - 26, 24, 21);
        paint.setColor(Color.WHITE);
        canvas.drawCircle(w - 21, h - 14, 3, paint);
        canvas.drawCircle(w - 16, h - 17, 5, paint);
        canvas.drawCircle(w - 11, h - 14, 3, paint);
        canvas.drawRect(w - 21, h - 15, w - 11, h - 11, paint);
      }
      boolean selectionStyle = photoSelection && selectionMode;
      float edge = selectionStyle ? (selected ? 14 : 4) : 5;
      if (selectionStyle) paint.setTextSize(12);
      if (count > 1) {
        String number = Integer.toString(count);
        float width = 26 + paint.measureText(number), left = w - edge - width;
        if (selectionStyle) {
          paint.setStyle(Paint.Style.FILL);
          paint.setColor(0x9e000000);
          canvas.drawRoundRect(left, edge, left + width, edge + 20, 10, 10, paint);
        } else box(canvas, left, edge, width, 21);
        paint.setColor(Color.WHITE);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.3f);
        canvas.drawRoundRect(left + 5, edge + 5, left + 13, edge + 13, 1, 1, paint);
        canvas.drawRoundRect(left + 8, edge + 8, left + 16, edge + 16, 1, 1, paint);
        paint.setStyle(Paint.Style.FILL);
        canvas.drawText(number, left + 21, edge + 14, paint);
      }
      float rankWidth = rankFailed ? 20 : 0;
      if (!rank.isEmpty()) {
        rankWidth = selectionStyle && rank.equals("1位") ? 20 : paint.measureText(rank) + 12;
        if (selectionStyle && rank.equals("1位")) {
          paint.setStyle(Paint.Style.FILL);
          paint.setColor(0xfff5b947);
          float top = h - edge - 20;
          canvas.drawRoundRect(edge, top, edge + 20, top + 20, 5, 5, paint);
          paint.setColor(0xff241800);
          badgePath.rewind();
          for (int i = 0; i < 10; i++) {
            double angle = -Math.PI / 2 + i * Math.PI / 5;
            float radius = i % 2 == 0 ? 6 : 2.8f;
            float x = edge + 10 + (float) Math.cos(angle) * radius,
                y = top + 10 + (float) Math.sin(angle) * radius;
            if (i == 0) badgePath.moveTo(x, y);
            else badgePath.lineTo(x, y);
          }
          badgePath.close();
          canvas.drawPath(badgePath, paint);
        } else if (burstSelection) {
          paint.setTypeface(MEDIUM);
          paint.setTextSize(
              TypedValue.applyDimension(
                      TypedValue.COMPLEX_UNIT_SP, 12, getResources().getDisplayMetrics())
                  / density);
          rankWidth = paint.measureText(rank) + 12;
          float height = Math.max(20, paint.descent() - paint.ascent() + 2);
          float bottom = h - edge;
          paint.setStyle(Paint.Style.FILL);
          paint.setColor(0x9e000000);
          canvas.drawRoundRect(
              edge,
              bottom - height,
              edge + paint.measureText(rank) + 12,
              bottom,
              height / 2,
              height / 2,
              paint);
          paint.setColor(Color.WHITE);
          canvas.drawText(
              rank, edge + 6, bottom - (height + paint.ascent() + paint.descent()) / 2, paint);
          paint.setTypeface(Typeface.DEFAULT_BOLD);
          paint.setTextSize(12);
        } else {
          box(canvas, edge, h - edge - 21, paint.measureText(rank) + 12, 21);
          paint.setColor(0xfff5b947);
          canvas.drawText(rank, edge + 6, h - edge - 7, paint);
        }
      }
      if (!shared.isEmpty()) {
        int opacity = ShareHistoryUi.alpha(shareAppeared);
        drawShareBadge(canvas, w, h, edge, rankWidth, opacity);
        if (opacity < 255) postInvalidateOnAnimation();
      }
      if (tagState != null) {
        if (tagAtRight) box(canvas, w - 30, h - 26, 24, 20);
        StatusView.glyph(
            canvas, paint, tagState, tagAtRight ? w - 28 : 5, h - 26, 20, GalleryUi.TEXT, 0);
      }
      if (rankFailed)
        StatusView.glyph(canvas, paint, StatusView.Symbol.FAILED, 5, h - 26, 20, 0xffff8a7a, 0);
      if (video) {
        box(canvas, w / 2 - 14, h / 2 - 14, 28, 28);
        paint.setColor(Color.WHITE);
        badgePath.rewind();
        badgePath.moveTo(w / 2 - 4, h / 2 - 7);
        badgePath.lineTo(w / 2 + 7, h / 2);
        badgePath.lineTo(w / 2 - 4, h / 2 + 7);
        badgePath.close();
        canvas.drawPath(badgePath, paint);
      }
      if (selectionMode && !video) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(selected ? GalleryUi.ACCENT : 0xaa141719);
        canvas.drawCircle(17, 17, 11, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.8f);
        paint.setColor(selected && !photoSelection ? GalleryUi.BG : Color.WHITE);
        if (selected) {
          badgePath.rewind();
          badgePath.moveTo(12, 17);
          badgePath.lineTo(16, 21);
          badgePath.lineTo(23, 13);
          canvas.drawPath(badgePath, paint);
          if (!photoSelection) {
            paint.setColor(GalleryUi.ACCENT);
            canvas.drawRect(1, 1, w - 1, h - 1, paint);
          }
        } else {
          canvas.drawCircle(17, 17, 10, paint);
          if (partial) canvas.drawLine(12, 17, 22, 17, paint);
        }
        paint.setStyle(Paint.Style.FILL);
      }
      if (failed) {
        box(canvas, w / 2 - 12, h / 2 - 12, 24, 24);
        paint.setColor(Color.WHITE);
        StatusView.glyph(
            canvas, paint, StatusView.Symbol.FAILED, w / 2 - 10, h / 2 - 10, 20, 0xffff8a7a, 0);
      }
      canvas.restore();
    }

    void drawShareBadge(Canvas canvas, float w, float h, float edge, float rankWidth, int opacity) {
      float inset = photoSelection && selectionMode && selected ? 15 : 5;
      float reserved = rankWidth == 0 ? inset : edge + rankWidth + 2;
      int layer = opacity < 255 ? canvas.saveLayerAlpha(0, 0, w, h, opacity) : -1;
      sharePainter.draw(
          canvas,
          shared,
          w - inset,
          h - inset,
          w - inset - reserved,
          w - inset * 2,
          14,
          20,
          2,
          cloud,
          false);
      if (layer != -1) canvas.restoreToCount(layer);
    }

    private void box(Canvas canvas, float x, float y, float width, float height) {
      paint.setStyle(Paint.Style.FILL);
      paint.setColor(0xaa141719);
      canvas.drawRoundRect(x, y, x + width, y + height, 5, 5, paint);
    }
  }
}
