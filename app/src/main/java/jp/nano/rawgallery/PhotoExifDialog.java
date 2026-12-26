package jp.nano.rawgallery;

import android.content.Context;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.function.BooleanSupplier;

final class PhotoExifDialog {
  private PhotoExifDialog() {}

  static void show(
      AppCompatActivity activity,
      PhotoRepository.Photo photo,
      ExecutorService reads,
      BooleanSupplier current) {
    var scroll = new ScrollView(activity);
    var content = new LinearLayout(activity);
    content.setOrientation(LinearLayout.VERTICAL);
    int side = GalleryUi.dp(activity, 24);
    content.setPadding(side, 0, side, GalleryUi.dp(activity, 8));
    content.setTag("photo-exif");
    content.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    scroll.addView(content);
    var status = text(activity, "撮影情報を読み込んでいます", 15, GalleryUi.MUTED);
    content.addView(status);
    var dialog =
        new GalleryUi.Sheet(activity)
            .setTitle("撮影情報")
            .setView(scroll)
            .setPositiveButton("閉じる", null)
            .show();
    if (photo.isArchived()) {
      status.setText("端末に原本がないため、撮影情報を読み取れません");
      return;
    }
    var task =
        reads.submit(
            () -> {
              List<PhotoExif.Field> fields;
              try {
                fields = read(activity.getApplicationContext(), photo);
              } catch (IOException | RuntimeException unavailable) {
                fields = null;
              }
              if (Thread.currentThread().isInterrupted()) return;
              var result = fields;
              activity.runOnUiThread(
                  () -> {
                    if (!dialog.isShowing()
                        || activity.isFinishing()
                        || activity.isDestroyed()
                        || !current.getAsBoolean()) return;
                    if (result == null) status.setText("撮影情報を読み取れませんでした");
                    else if (result.isEmpty()) status.setText("撮影情報が記録されていません");
                    else {
                      content.removeAllViews();
                      for (var field : result) addField(content, field);
                    }
                  });
            });
    dialog.setOnDismissListener(ignored -> task.cancel(true));
  }

  static List<PhotoExif.Field> read(Context context, PhotoRepository.Photo photo)
      throws IOException {
    // Ordinary MediaStore reads can omit GPS. Staged originals still require their verified handle.
    var proof = PhotoRepository.stagedRead(context, photo);
    try (var stream =
        proof == null
            ? context.getContentResolver().openInputStream(photo.uri)
            : PhotoRepository.original(context, photo, proof)) {
      if (stream == null) throw new IOException("Photo stream unavailable");
      return PhotoExif.read(stream);
    }
  }

  private static void addField(LinearLayout content, PhotoExif.Field field) {
    var context = content.getContext();
    var row = new LinearLayout(context);
    var config = context.getResources().getConfiguration();
    boolean stacked = config.fontScale > 1.25f || config.screenWidthDp < 360;
    row.setOrientation(stacked ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
    row.setGravity(Gravity.CENTER_VERTICAL);
    row.setScreenReaderFocusable(true);
    int gap = GalleryUi.dp(context, 8);
    row.setPadding(0, gap, 0, gap);
    var label = text(context, field.label(), 13, GalleryUi.MUTED);
    var value = text(context, field.value(), 16, GalleryUi.TEXT);
    value.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    if (stacked) {
      row.addView(label);
      row.addView(value);
    } else {
      row.addView(label, new LinearLayout.LayoutParams(GalleryUi.dp(context, 112), -2));
      row.addView(value, new LinearLayout.LayoutParams(0, -2, 1));
    }
    content.addView(row);
  }

  private static TextView text(Context context, String value, int size, int color) {
    TextView text = new TextView(context);
    text.setText(value);
    text.setTextSize(size);
    text.setTextColor(color);
    return text;
  }
}
