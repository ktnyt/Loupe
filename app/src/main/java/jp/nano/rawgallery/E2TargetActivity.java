package jp.nano.rawgallery;

import android.Manifest;
import android.app.NotificationManager;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AlertDialog;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.slider.Slider;
import java.util.Locale;

/** A proposal is valid only for the visible review. A confirmed run belongs to the job. */
public final class E2TargetActivity extends DiagnosticActivity {
  private final DiagnosticExecutor worker = new DiagnosticExecutor("E2TargetActivity", 1);
  private final Runnable poll = () -> read(false);
  private ScrollView scroll;
  private LinearLayout body;
  private TextView message, progress, timing;
  private LinearProgressIndicator bar;
  private AlertDialog dialog;
  private E2Target.Status displayed;
  private volatile int generation;
  private boolean active;
  private int percent = 50;

  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    if (state != null) percent = state.getInt("percent", 50);
    scroll = new ScrollView(this);
    scroll.setBackgroundColor(GalleryUi.BG);
    scroll.setOnApplyWindowInsetsListener(
        (v, insets) -> {
          var safe =
              insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
          v.setPadding(safe.left, safe.top, safe.right, safe.bottom);
          return insets;
        });
    body = new LinearLayout(this);
    body.setOrientation(LinearLayout.VERTICAL);
    body.setPadding(dp(20), dp(16), dp(20), dp(24));
    scroll.addView(body);
    setContentView(scroll);
  }

  @Override
  protected void onSaveInstanceState(Bundle state) {
    state.putInt("percent", percent);
    super.onSaveInstanceState(state);
  }

  @Override
  protected void onResume() {
    super.onResume();
    active = true;
    read(true);
  }

  @Override
  protected void onPause() {
    active = false;
    invalidateWork();
    super.onPause();
  }

  @Override
  protected void onDestroy() {
    worker.shutdown();
    super.onDestroy();
  }

  private void invalidateWork() {
    generation++;
    scroll.removeCallbacks(poll);
    if (dialog != null) dialog.dismiss();
    dialog = null;
  }

  private boolean current(int token) {
    return active && generation == token && !isFinishing() && !isDestroyed();
  }

  private void read(boolean initial) {
    if (initial) screen("容量を確認中…");
    int token = generation;
    var app = getApplicationContext();
    worker.execute(
        () -> {
          try {
            var status = E2Target.status(app);
            if (token != generation) return;
            if (status != null) {
              runOnUiThread(
                  () -> {
                    if (current(token)) showStatus(status);
                  });
            } else if (initial) {
              runOnUiThread(
                  () -> {
                    if (current(token)) message.setText("写真とクラウドの保管記録を確認中…");
                  });
              var proposal = E2Target.prepare(app, () -> generation != token);
              runOnUiThread(
                  () -> {
                    if (current(token)) showProposal(proposal);
                  });
            } else {
              runOnUiThread(
                  () -> {
                    if (current(token)) finish();
                  });
            }
          } catch (Exception e) {
            report(token, e);
          }
        });
  }

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private void perform(String title, Action action) {
    if (!active || isFinishing()) return;
    screen(title);
    int token = generation;
    worker.execute(
        () -> {
          // A confirmed control is independent of the Activity lifecycle. Only UI callbacks expire.
          try {
            action.run();
            runOnUiThread(
                () -> {
                  if (current(token)) read(false);
                });
          } catch (Exception e) {
            report(token, e);
          }
        });
  }

  private void report(int token, Exception error) {
    runOnUiThread(
        () -> {
          if (!current(token)) return;
          screen("空き容量の確認や操作ができませんでした");
          text(
              error instanceof E2Space.Problem || error instanceof PhotoReviewSource.Problem
                  ? error.getMessage()
                  : "保存先とクラウドの設定を確認してください。",
              15,
              GalleryUi.TEXT);
          button("もう一度確認", true, () -> read(true));
          button("閉じる", false, this::finish);
        });
  }

  void showProposal(E2Target.Proposal proposal) {
    screen("今回だけ空きを増やす");
    var goal = text("", 26, GalleryUi.TEXT);
    var slider = new Slider(this);
    slider.setValueFrom(1);
    slider.setValueTo(99);
    slider.setStepSize(1);
    slider.setValue(percent);
    slider.setTickVisible(false);
    slider.setContentDescription("目標の空き容量");
    slider.setLabelFormatter(value -> Math.round(value) + "%");
    body.addView(slider, new LinearLayout.LayoutParams(-1, -2));
    var gap = text("", 16, GalleryUi.TEXT);
    var scope = text("", 15, GalleryUi.MUTED);
    var result = text("", 15, GalleryUi.TEXT);
    result.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    var review = button("解放条件を確認", true, () -> confirm(proposal, percent));
    Runnable update =
        () -> {
          var e = proposal.preview(percent);
          long needed = Math.max(0, e.target() - e.free());
          goal.setText(getString(R.string.space_target_goal, percent));
          gap.setText(getString(R.string.space_target_gap, size(e.target()), size(needed)));
          scope.setText(needed == 0 || e.count() == 0 ? "" : candidates(e));
          scope.setVisibility(scope.getText().length() == 0 ? View.GONE : View.VISIBLE);
          result.setText(
              needed == 0
                  ? "すでに目標に達しています。"
                  : e.count() == 0
                      ? "解放できる写真がありません。"
                      : e.bytes() < needed
                          ? "候補をすべて解放しても目標に届きません。空きは最大 " + size(e.free() + e.bytes()) + " の見込みです。"
                          : "");
          result.setVisibility(result.getText().length() == 0 ? View.GONE : View.VISIBLE);
          review.setEnabled(needed > 0 && e.count() > 0);
        };
    slider.addOnChangeListener(
        (s, value, user) -> {
          percent = Math.round(value);
          update.run();
        });
    var initial = proposal.preview(percent);
    message.setText(
        getString(
            R.string.space_target_current,
            PhotoStorage.label(this, initial.volume()),
            size(initial.free()),
            size(initial.total())));
    update.run();
    text("原本の保管先　" + initial.bucket(), 14, GalleryUi.MUTED);
    text("撮影から" + initial.days() + "日以上たった写真を古い順に照合します。開始後に対象は増えません。", 14, GalleryUi.MUTED);
    text("充電中で、従量制ではないWi-Fiに接続すると、画面を閉じても処理が進みます。発熱などで待機する場合があります。", 14, GalleryUi.MUTED);
    if (!notifications()) {
      text("通知がオフです。進捗の確認や一時停止は、この画面からもできます。", 14, GalleryUi.MUTED);
      if (Build.VERSION.SDK_INT >= 33
          && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
              != PackageManager.PERMISSION_GRANTED)
        button(
            "進捗の通知を許可",
            false,
            () -> requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 572));
    }
    button("閉じる", false, this::finish);
  }

  private boolean notifications() {
    return getSystemService(NotificationManager.class).areNotificationsEnabled();
  }

  private String candidates(E2Target.Estimate e) {
    String first = date(e.first()), last = date(e.last());
    return "撮影日　"
        + (first.equals(last) ? first : first + "〜" + last)
        + "\n対象　最大"
        + count(e.count())
        + "（"
        + size(e.bytes())
        + "）"
        + "\n原本の取得　約"
        + size(e.bytes())
        + "\n一覧の取得・追加の照合・再試行で通信量が増えます。";
  }

  private void confirm(E2Target.Proposal proposal, int selected) {
    if (!active || dialog != null) return;
    var e = proposal.preview(selected);
    var volume = PhotoStorage.label(this, e.volume());
    int token = generation;
    dialog =
        new MaterialAlertDialogBuilder(this)
            .setTitle("原本を削除しますか？")
            .setMessage(
                "削除元　"
                    + volume
                    + "\n目標　空き"
                    + selected
                    + "%（"
                    + size(e.target())
                    + "）\n"
                    + candidates(e)
                    + "\n削除する原本の合計上限　"
                    + String.format(Locale.JAPAN, "%,d バイト", e.bytes())
                    + "\n\n原本はクラウド（"
                    + e.bucket()
                    + "）に残します。照合後に"
                    + volume
                    + "から原本を削除し、端末にプレビューを残します。拡大・編集・共有には通信が必要です。"
                    + "\n\n目標か上限に達するか、対象がなくなると終了します。後で空きが減っても再開しません。")
            .setNegativeButton("戻る", null)
            .setPositiveButton(
                "今回だけ開始",
                (d, which) -> {
                  if (current(token))
                    perform("対象を記録中…", () -> E2Target.start(this, proposal, selected));
                })
            .setOnDismissListener(
                d -> {
                  if (dialog == d) dialog = null;
                })
            .show();
  }

  void showStatus(E2Target.Status status) {
    scroll.removeCallbacks(poll);
    if (displayed == null
        || !displayed.id().equals(status.id())
        || displayed.phase() != status.phase()
        || displayed.unresolved() != status.unresolved()) {
      screen(
          switch (status.phase()) {
            case WAITING -> "開始条件を待っています";
            case RUNNING -> "空き容量を増やしています";
            case PAUSED -> "一時停止中";
            case BLOCKED -> "安全のため停止しました";
            case COMPLETE -> "今回の処理は終了しました";
            case CANCELLED -> "中止しました";
          });
      displayed = status;
      text("対象のうち解放した枚数", 14, GalleryUi.MUTED);
      bar = new LinearProgressIndicator(this);
      bar.setMax(1000);
      bar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
      body.addView(bar, new LinearLayout.LayoutParams(-1, -2));
      progress = text("", 16, GalleryUi.TEXT);
      timing = text("", 14, GalleryUi.MUTED);
      String id = status.id();
      switch (status.phase()) {
        case RUNNING, WAITING, PAUSED -> {
          if (status.phase() == E2Target.Phase.PAUSED)
            button("再開", true, () -> perform("再開中…", () -> E2Target.resume(this, id)));
          else button("一時停止", true, () -> perform("一時停止しています…", () -> E2Target.pause(this, id)));
          button("中止", false, () -> confirmCancel(id));
          text("中止すると再開できません。解放済みの原本はクラウドに残ります。", 14, GalleryUi.MUTED);
          button("閉じる", false, this::finish);
        }
        default -> {
          text("空き容量が減っても自動では再開しません。", 14, GalleryUi.MUTED);
          if (status.unresolved()) {
            button("中断した1枚を再確認", true, () -> read(true));
            button("閉じる", false, this::finish);
          } else {
            button("結果を閉じる", true, () -> perform("結果を閉じています…", () -> E2Target.dismiss(this, id)));
          }
        }
      }
    }
    if (!android.text.TextUtils.equals(message.getText(), status.message()))
      message.setText(status.message());
    bar.setProgress((int) (1000L * status.done() / Math.max(1, status.count())));
    progress.setText(
        getString(
            R.string.space_target_progress,
            status.free() < 0 ? "未確認" : size(status.free()),
            size(status.target()),
            status.percent(),
            count(status.done()),
            count(status.count()),
            size(status.bytes()),
            size(status.limit())));
    if (status.phase() == E2Target.Phase.RUNNING) {
      long remaining = status.remainingMillis();
      long minutes = Math.max(1, (remaining + 59999) / 60000);
      String estimate =
          remaining < 0
              ? "残り時間を計算中…"
              : "残り約"
                  + (minutes >= 60 ? minutes / 60 + "時間" : "")
                  + (minutes % 60 == 0 ? "" : minutes % 60 + "分");
      timing.setText(
          status.day() > 0
              ? getString(R.string.space_target_estimate, date(status.day()), estimate)
              : estimate);
    } else timing.setVisibility(View.GONE);
    if (status.phase() == E2Target.Phase.RUNNING
        || status.phase() == E2Target.Phase.WAITING
        || status.phase() == E2Target.Phase.PAUSED) scroll.postDelayed(poll, 2000);
  }

  private void confirmCancel(String id) {
    int token = generation;
    dialog =
        new MaterialAlertDialogBuilder(this)
            .setTitle("今回の処理を中止しますか？")
            .setMessage("解放済みの原本はクラウドに残ります。中止すると今回の続きは再開できません。")
            .setNegativeButton("戻る", null)
            .setPositiveButton(
                "中止する",
                (d, which) -> {
                  if (current(token)) perform("中止しています…", () -> E2Target.cancel(this, id));
                })
            .setOnDismissListener(
                d -> {
                  if (dialog == d) dialog = null;
                })
            .show();
  }

  private void screen(String title) {
    invalidateWork();
    displayed = null;
    body.removeAllViews();
    scroll.scrollTo(0, 0);
    text(title, 22, GalleryUi.TEXT).setAccessibilityHeading(true);
    message = text("", 16, GalleryUi.ACCENT);
    message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
  }

  private TextView text(String value, int sp, int color) {
    var view = new TextView(this);
    view.setText(value);
    view.setTextSize(sp);
    view.setTextColor(color);
    view.setPadding(0, dp(6), 0, dp(6));
    body.addView(view);
    return view;
  }

  private Button button(String label, boolean primary, Runnable action) {
    var button = GalleryUi.button(this, label, action);
    if (primary) MaterialUi.filled(button);
    button.setMinimumHeight(dp(48));
    button.setSingleLine(false);
    var params = new LinearLayout.LayoutParams(-1, -2);
    params.topMargin = dp(8);
    body.addView(button, params);
    return button;
  }

  private String date(long millis) {
    return millis <= 0
        ? "不明"
        : android.text.format.DateFormat.format("yyyy/M/d", millis).toString();
  }

  private String size(long bytes) {
    return bytes < 0 ? "未確認" : Formatter.formatFileSize(this, bytes);
  }

  private String count(int n) {
    return String.format(Locale.JAPAN, "%,d枚", n);
  }

  private int dp(int value) {
    return GalleryUi.dp(this, value);
  }
}
