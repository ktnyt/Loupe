package jp.nano.rawgallery;

import android.graphics.Typeface;
import android.os.Bundle;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.text.format.Formatter;
import android.view.*;
import android.widget.*;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

public final class StorageUsageActivity extends DiagnosticActivity {
  interface Source {
    StorageUsage read(BooleanSupplier stopped);
  }

  Source source;
  private final ExecutorService reads = new DiagnosticExecutor("StorageUsage.read", 1);
  private final StorageManager.StorageVolumeCallback volumes =
      new StorageManager.StorageVolumeCallback() {
        @Override
        public void onStateChanged(StorageVolume volume) {
          if (active) refresh();
        }
      };
  private LinearLayout body;
  private TextView status;
  private boolean active;
  private volatile int generation;
  private Future<?> task;
  private Runnable stopListening;

  @Override
  public void onCreate(Bundle saved) {
    super.onCreate(saved);
    LinearLayout root = column();
    root.setBackgroundColor(GalleryUi.BG);
    root.setOnApplyWindowInsetsListener(
        (v, insets) -> {
          var safe =
              insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
          v.setPadding(safe.left, safe.top, safe.right, safe.bottom);
          return insets;
        });
    var scroll = new ScrollView(this);
    root.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
    var content = column();
    content.setPadding(dp(16), dp(12), dp(16), dp(24));
    scroll.addView(content);
    title(content, "ストレージ", 22);
    status = text(content, "", 13, GalleryUi.MUTED);
    status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    body = column();
    content.addView(body);
    var reload = new SyncSettingsUi.ActionButton(this, "再読み込み", this::refresh);
    reload.setMinimumHeight(dp(48));
    content.addView(reload, new LinearLayout.LayoutParams(-1, -2));
    setContentView(root);
  }

  @Override
  protected void onResume() {
    super.onResume();
    active = true;
    getSystemService(StorageManager.class)
        .registerStorageVolumeCallback(getMainExecutor(), volumes);
    stopListening = PhotoStorage.observeSelection(this, this::refresh);
    refresh();
  }

  @Override
  protected void onPause() {
    active = false;
    getSystemService(StorageManager.class).unregisterStorageVolumeCallback(volumes);
    if (stopListening != null) stopListening.run();
    generation++;
    if (task != null) task.cancel(true);
    super.onPause();
  }

  @Override
  protected void onDestroy() {
    reads.shutdownNow();
    super.onDestroy();
  }

  void refresh() {
    if (!active) return;
    int token = ++generation;
    if (task != null) task.cancel(true);
    body.removeAllViews();
    status.setText("容量を確認中…");
    Source current = source;
    task =
        reads.submit(
            () -> {
              android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
              try {
                BooleanSupplier stopped =
                    () -> token != generation || Thread.currentThread().isInterrupted();
                var snapshot =
                    current != null
                        ? current.read(stopped)
                        : StorageUsage.read(
                            getApplicationContext(),
                            stopped,
                            initial ->
                                runOnUiThread(
                                    () -> {
                                      if (token != generation) return;
                                      if (initial.destination() != null)
                                        volume("保存先　" + initial.destination(), initial.card());
                                      volume(
                                          initial.destination() == null ? "保存先　内部ストレージ" : "内部ストレージ",
                                          initial.device());
                                      status.setText("写真とプレビューを集計中…");
                                    }));
                runOnUiThread(
                    () -> {
                      if (token == generation) show(snapshot);
                    });
              } catch (RuntimeException error) {
                runOnUiThread(
                    () -> {
                      if (token == generation) status.setText("容量を確認できませんでした");
                    });
              }
            });
  }

  private void show(StorageUsage usage) {
    body.removeAllViews();
    status.setText(
        usage.busy()
            ? "取り込み・転送を優先しています。終了後に再読み込みしてください。"
            : "最終更新　"
                + android.text.format.DateFormat.getTimeFormat(this).format(new java.util.Date()));
    boolean external = usage.destination() != null;
    if (external) volume("保存先　" + usage.destination(), usage.card());
    var internal = volume(external ? "内部ストレージ" : "保存先　内部ストレージ", usage.device());
    row(internal, "端末のプレビュー", size(usage.previews()));
    var photos = usage.photos();
    var summary = panel("保存先の写真");
    if (photos == null) {
      note(summary, external && usage.card() == null ? "保存先を接続してください。" : "写真の内訳は未計測です。");
    } else {
      row(summary, "写真", amount(photos.count(), photos.bytes()));
      row(summary, "セレクト", amount(photos.selectedCount(), photos.selectedBytes()));
      if (photos.selectedCount() >= 0 && photos.count() >= photos.selectedCount()) {
        long other =
            photos.selectedBytes() < 0 || photos.bytes() < 0
                ? -1
                : photos.bytes() - photos.selectedBytes();
        row(summary, "未セレクト", amount(photos.count() - photos.selectedCount(), other));
      }
      note(summary, "Loupeの一覧に登録された写真の集計です。動画は含みません。");
    }
    row(summary, "解放できる容量", "未確認");
    if (photos != null && photos.backedUpUnselectedBytes() >= 0) {
      note(summary, "未セレクトのうち、クラウドへの保管記録がある写真は " + size(photos.backedUpUnselectedBytes()) + " です。");
    }
    note(summary, "原本の照合が必要です。この画面で写真が削除されることはありません。");
    if (photos != null && !photos.months().isEmpty()) {
      var months = panel("撮影月別");
      note(months, "撮影日がない写真は一覧の日付を使います。");
      for (var group : photos.months())
        row(months, group.month(), amount(group.count(), group.bytes()));
    }
  }

  private LinearLayout volume(String name, StorageUsage.Space value) {
    var card = panel(name);
    if (value == null || !value.known()) {
      text(card, value == null ? "未接続" : "容量不明", 18, GalleryUi.MUTED);
      return card;
    }
    text(card, "空き " + size(value.free()), 23, GalleryUi.ACCENT);
    var bar = new LinearProgressIndicator(this);
    bar.setIndicatorColor(GalleryUi.ACCENT);
    bar.setTrackColor(0xff43474e);
    bar.setTrackThickness(dp(7));
    bar.setTrackCornerRadius(dp(4));
    bar.setMax(1000);
    bar.setProgress(value.perMille());
    bar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    var params = new LinearLayout.LayoutParams(-1, -2);
    params.setMargins(0, dp(8), 0, dp(6));
    card.addView(bar, params);
    note(card, "使用中 " + size(value.used()) + " / 全体 " + size(value.total()));
    return card;
  }

  private String amount(int count, long bytes) {
    return count < 0 ? "未計測" : String.format(java.util.Locale.JAPAN, "%,d枚　%s", count, size(bytes));
  }

  private String size(long n) {
    return n < 0 ? "未計測" : Formatter.formatFileSize(this, n);
  }

  private int dp(int n) {
    return GalleryUi.dp(this, n);
  }

  private LinearLayout column() {
    var box = new LinearLayout(this);
    box.setOrientation(LinearLayout.VERTICAL);
    return box;
  }

  private LinearLayout panel(String name) {
    var box = column();
    box.setPadding(dp(16), dp(10), dp(16), dp(10));
    box.setBackground(GalleryUi.shape(this, GalleryUi.PANEL, 16));
    var params = new LinearLayout.LayoutParams(-1, -2);
    params.setMargins(0, dp(8), 0, dp(4));
    body.addView(box, params);
    title(box, name, 17);
    return box;
  }

  private void title(LinearLayout parent, String value, int sp) {
    var t = text(parent, value, sp, GalleryUi.TEXT);
    t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    t.setAccessibilityHeading(true);
  }

  private void note(LinearLayout parent, String value) {
    text(parent, value, 13, GalleryUi.MUTED);
  }

  private void row(LinearLayout parent, String name, String value) {
    LinearLayout line = new LinearLayout(this);
    line.setGravity(Gravity.CENTER_VERTICAL);
    var label = text(line, name, 14, GalleryUi.MUTED);
    var amount = text(line, value, 14, GalleryUi.TEXT);
    float required =
        label.getPaint().measureText(name) + amount.getPaint().measureText(value) + dp(16);
    if (required > dp(getResources().getConfiguration().screenWidthDp - 64)) {
      line.setOrientation(LinearLayout.VERTICAL);
      line.setPadding(0, dp(4), 0, dp(4));
    } else {
      label.setLayoutParams(new LinearLayout.LayoutParams(-2, -2));
      amount.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
      amount.setGravity(Gravity.END);
    }
    line.setScreenReaderFocusable(true);
    parent.addView(line);
  }

  private TextView text(LinearLayout parent, String value, int sp, int color) {
    var t = new TextView(this);
    t.setTextSize(sp);
    t.setTextColor(color);
    t.setText(value);
    t.setPadding(0, dp(3), 0, dp(3));
    parent.addView(t);
    return t;
  }
}
