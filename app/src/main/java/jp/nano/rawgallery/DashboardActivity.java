package jp.nano.rawgallery;

import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;

/** Read-only display of small persisted observations. Never enumerates photos on the UI thread. */
public final class DashboardActivity extends DiagnosticActivity {
  private static final String[] NAMES = {"読み込み中の仮画像", "表示用プレビュー", "写真の解析"};
  private static final String[] TECH = {"ThumbHash", "プレビューキャッシュ", "画像の特徴量"};
  private static final String[] ABOUT = {
    "写真一覧で、サムネイルが届くまでのあいだに出す、ぼかした仮画像を準備します。表示用プレビューと同じ準備ジョブで作ります。",
    "写真を開いたときにすぐ表示できるよう、表示用の縮小画像を前もって作ります。",
    "「写真を見直す」で使う画像の特徴を記録します。",
  };
  private static final String[] COUNTS = {
    "準備済みは、直近の確認で仮画像の記録があった写真の枚数です。対象は端末や接続先にある写真です。",
    "準備済みは、プレビューのファイルがあることを確認できた写真の枚数です。対象は端末や接続先にある写真です。",
    "解析済みは、解析結果を保存した写真の枚数です。対象は端末や接続先にあるRAW・JPEG写真です。",
  };

  interface Source {
    DashboardObservation read();
  }

  java.util.function.Supplier<GalleryProgress.Run> scanSource = () -> GalleryProgress.scan;
  java.util.function.Supplier<GalleryProgress.Run> recoverySource = () -> GalleryProgress.recovery;
  java.util.function.Supplier<GalleryProgress.Run> previewSource = () -> GalleryProgress.preview;
  private GalleryProgress.Run observedPreview;
  private boolean preparing;

  private boolean previewChanged() {
    var run = previewSource.get();
    boolean running = run != null && run.snapshot().active();
    boolean changed = run != observedPreview || running != preparing;
    observedPreview = run;
    preparing = running;
    return changed;
  }

  private volatile PreviewPreparationJob.Foreground reservation;
  Source source =
      () -> {
        var session = reservation;
        if (session != null) session.check(getApplicationContext());
        return PreviewPreparationJob.observation(this);
      };
  private final ExecutorService worker = new DiagnosticExecutor("Dashboard.read", 1);
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final DiagnosticControls diagnostics = new DiagnosticControls(this);
  private final ArrayList<Runnable> bindings = new ArrayList<>();
  private final Runnable refresh = this::read;
  private final ArrayList<Runnable> progressBindings = new ArrayList<>();
  private final Runnable tick =
      new Runnable() {
        public void run() {
          if (!foreground) return;
          if (previewChanged()) {
            epoch++;
            handler.removeCallbacks(refresh);
            read();
          }
          for (var bind : progressBindings) bind.run();
          handler.postDelayed(this, 500);
        }
      };
  private DashboardObservation observation = DashboardObservation.empty();
  private LinearLayout root, content;
  private ScrollView scroll;
  private TextView heading, announcement;
  private int detail = -1, listY, epoch;
  private final View[] cards = new View[NAMES.length];
  private boolean returnAccessibilityFocus, returnKeyboardFocus;
  private boolean foreground;

  @Override
  public void onCreate(Bundle saved) {
    super.onCreate(saved);
    if (saved != null) {
      detail = saved.getInt("detail", -1);
      if (detail >= NAMES.length) detail = -1;
      listY = saved.getInt("listY");
      observation = DashboardObservation.restore(saved.getBundle("observation"));
      returnAccessibilityFocus = saved.getBoolean("returnAX");
      returnKeyboardFocus = saved.getBoolean("returnKeyboard");
    }
    root = column();
    root.setBackgroundColor(GalleryUi.BG);
    root.setOnApplyWindowInsetsListener(
        (v, insets) -> {
          Insets i =
              insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
          v.setPadding(i.left, i.top, i.right, i.bottom);
          return insets;
        });
    heading = text("", 22, GalleryUi.TEXT);
    heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    heading.setPadding(dp(20), dp(12), dp(20), dp(10));
    heading.setAccessibilityHeading(true);
    root.addView(heading);
    // Only this stable node is live: changing counts must not announce on every refresh.
    announcement = new TextView(this);
    announcement.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    root.addView(announcement, new LinearLayout.LayoutParams(1, 1));
    scroll = new ScrollView(this);
    scroll.setFillViewport(false);
    root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
    setContentView(root);
    screen();
    if (saved == null && "jp.nano.rawgallery.OPEN_DIAGNOSTICS".equals(getIntent().getAction()))
      diagnostics.show();
    if (saved != null) {
      int y = saved.getInt("scrollY");
      scroll.post(() -> scroll.scrollTo(0, y));
    }
  }

  @Override
  protected void onResume() {
    super.onResume();
    reservation = new PreviewPreparationJob.Foreground();
    foreground = true;
    handler.removeCallbacks(tick);
    previewChanged();
    tick.run();
    epoch++;
    read();
  }

  @Override
  protected void onPause() {
    foreground = false;
    if (reservation != null) reservation.close();
    reservation = null;
    handler.removeCallbacks(tick);
    epoch++;
    handler.removeCallbacks(refresh);
    super.onPause();
  }

  @Override
  protected void onStop() {
    handler.removeCallbacks(refresh);
    super.onStop();
  }

  @Override
  protected void onDestroy() {
    worker.shutdownNow();
    super.onDestroy();
  }

  @Override
  protected void onSaveInstanceState(Bundle b) {
    super.onSaveInstanceState(b);
    b.putBoolean("returnAX", returnAccessibilityFocus);
    b.putBoolean("returnKeyboard", returnKeyboardFocus);
    b.putInt("detail", detail);
    b.putInt("listY", detail < 0 ? scroll.getScrollY() : listY);
    b.putInt("scrollY", scroll.getScrollY());
    b.putBundle("observation", observation.save());
  }

  private void read() {
    if (!foreground) return;
    handler.removeCallbacks(refresh);
    final int token = epoch;
    worker.execute(
        () -> {
          DashboardObservation next;
          try (DiagnosticLog.Scope ignored = DiagnosticLog.span("dashboard.snapshot")) {
            next = source.read();
          } catch (RuntimeException e) {
            next = null;
            DiagnosticLog.event("dashboard.read_failed", 0, "type", e.getClass().getSimpleName());
          }
          final DashboardObservation result = next;
          handler.post(
              () -> {
                if (!foreground || epoch != token) return;
                if (previewChanged()) {
                  read();
                  return;
                }
                String previous = observation.stateKey();
                observation = result == null ? observation.unreadable() : result;
                for (Runnable bind : bindings) bind.run();
                if (!previous.equals(observation.stateKey()))
                  announcement.setContentDescription(observation.jobDescription());
                handler.postDelayed(refresh, preparing ? 1000 : 5000);
              });
        });
  }

  private void progressCard(String tag, java.util.function.Supplier<GalleryProgress.Run> source) {
    LinearLayout box = column();
    box.setTag("progress-" + tag);
    box.setBackground(GalleryUi.shape(this, GalleryUi.PANEL, 14));
    box.setPadding(dp(16), dp(12), dp(16), dp(12));
    box.setScreenReaderFocusable(true);
    TextView title = text("", 16, GalleryUi.ACCENT),
        count = text("", 15, GalleryUi.TEXT),
        time = text("", 13, GalleryUi.MUTED);
    title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    title.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    count.setPadding(0, dp(3), 0, 0);
    time.setPadding(0, dp(3), 0, 0);
    box.addView(title);
    box.addView(count);
    box.addView(time);
    margin(box, 16, 0, 16, 8);
    Runnable bind =
        new Runnable() {
          GalleryProgress.Snapshot previous;

          public void run() {
            var run = source.get();
            var current = run == null ? null : run.snapshot();
            if (current == null) {
              box.setVisibility(View.GONE);
              previous = null;
              return;
            }
            if (current.equals(previous)) return;
            previous = current;
            box.setVisibility(View.VISIBLE);
            if (!current.title().contentEquals(title.getText())) title.setText(current.title());
            String line = current.detail();
            count.setVisibility(line.isEmpty() ? View.GONE : View.VISIBLE);
            if (!line.contentEquals(count.getText())) count.setText(line);
            time.setText(current.time());
          }
        };
    progressBindings.add(bind);
    bind.run();
  }

  private void screen() {
    bindings.clear();
    progressBindings.clear();
    content = column();
    content.setPadding(0, 0, 0, dp(20));
    scroll.removeAllViews();
    scroll.addView(content);
    heading.setText(detail < 0 ? "処理の状況" : NAMES[detail]);
    if (detail < 0) {
      card(1);
      label("並行して進める処理", 6);
      card(0);
      card(2);
      progressCard("scan", () -> scanSource.get());
      progressCard("recovery", () -> recoverySource.get());
      if (!E2Settings.configuredBucket(this).isEmpty()) {
        label("クラウド", 16);
        Button e2 =
            new SyncSettingsUi.ActionButton(
                this,
                E2Panel.DASHBOARD_TITLE,
                () -> startActivity(new android.content.Intent(this, E2SyncActivity.class)));
        margin(e2, 16, 0, 16, 8);
      }
      margin(
          new SyncSettingsUi.ActionButton(
              this,
              "ストレージ",
              () -> startActivity(new android.content.Intent(this, StorageUsageActivity.class))),
          16,
          8,
          16,
          0);
      margin(new SyncSettingsUi.ActionButton(this, "診断記録", diagnostics::show), 16, 8, 16, 8);
    } else {
      LinearLayout panel = column();
      panel.setPadding(dp(14), dp(12), dp(14), dp(12));
      panel.setMinimumHeight(dp(56));
      panel.setBackground(GalleryUi.shape(this, GalleryUi.PANEL, 14));
      stageSummary(panel, detail);
      margin(panel, 16, 0, 16, 12);
      String[] labels = DashboardObservation.fields(detail);
      for (int n = 0; n < labels.length; n++) detailField(labels[n], detail, n);
      detailTime();
      View gap = new View(this);
      content.addView(gap, new LinearLayout.LayoutParams(1, dp(12)));
      job();
      fixed("", ABOUT[detail]);
      fixed("技術名", TECH[detail]);
      fixed(
          "数値について",
          COUNTS[detail]
              + " 各工程は並行して進むため、残り時間は合算しません。速度は、表示期間中にこの工程で処理した枚数を、写真の準備に使った時間で割った平均です。残り時間は同じ速さで処理を続けた場合の目安で、停止時間は含みません。");
      LinearLayout legend = column();
      fixedInto(legend, "印について", "時計に戻る矢印の印は、前回の観測値と時刻を表します。現在の進行状況を確かめた値ではありません。");
      content.addView(legend);
      bindings.add(
          () ->
              legend.setVisibility(
                  observation.old() && observation.stageTime(detail) > 0
                      ? View.VISIBLE
                      : View.GONE));
    }
    for (Runnable bind : bindings) bind.run();
  }

  @Override
  public void onBackPressed() {
    if (detail >= 0) {
      int selected = detail;
      detail = -1;
      screen();
      scroll.post(
          () -> {
            if (returnKeyboardFocus) {
              cards[selected].setFocusableInTouchMode(true);
              cards[selected].requestFocus();
            }
            scroll.scrollTo(0, listY);
            if (returnAccessibilityFocus)
              cards[selected].performAccessibilityAction(
                  android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
                  null);
          });
    } else super.onBackPressed();
  }

  private void card(int index) {
    LinearLayout card = column();
    cards[index] = card;
    card.setTag("stage-" + index);
    card.setPadding(dp(14), dp(12), dp(14), dp(12));
    card.setMinimumHeight(dp(72));
    card.setBackground(
        new RippleDrawable(
            ColorStateList.valueOf(0xff26262a),
            GalleryUi.shape(this, GalleryUi.PANEL, 14),
            GalleryUi.shape(this, Color.WHITE, 14)));
    LinearLayout title = row();
    TextView name = text(NAMES[index], 15, GalleryUi.TEXT);
    name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    title.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
    TextView chevron = text("›", 24, GalleryUi.MUTED);
    chevron.setGravity(Gravity.CENTER);
    title.addView(chevron, new LinearLayout.LayoutParams(dp(26), -2));
    card.addView(title);
    boolean primary = index == 1;
    if (primary) card.setPadding(dp(16), dp(14), dp(16), dp(14));
    TextView state = summaryText(card, primary ? 18 : 13, GalleryUi.ACCENT);
    TextView help = summaryText(card, 14, GalleryUi.TEXT);
    TextView counts = summaryText(card, primary ? 18 : 15, GalleryUi.TEXT);
    counts.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    var bar = track(card);
    TextView progress = summaryText(card, 14, GalleryUi.ACCENT);
    TextView note = summaryText(card, 13, GalleryUi.MUTED);
    PreviewLine live = primary ? new PreviewLine(card) : null;
    bindings.add(
        () -> {
          var stage = observation.stage(index);
          String usage = index == 0 ? "一覧で写真が読み込まれるまで表示" : "「写真を見直す」で使用";
          String status = primary ? observation.status() : usage;
          if (primary
              && observation.known
              && !observation.old()
              && observation.total > 0
              && observation.ready == observation.total
              && observation.active()) status = "プレビューの準備完了";
          String guidance = primary ? observation.guidance() : modelNote(index).trim();
          String total = observation.stageTotal(index);
          String delta = observation.summaryProgress(index, index == 2 && !guidance.isEmpty());
          String info = primary ? observation.summaryPeriod() : "";
          if (primary && observation.failed > 0 && observation.known)
            info += "\n全工程で失敗 " + observation.count(observation.failed) + "件";
          if (!primary && !observation.old() && stage.total() > 0 && stage.ready() == stage.total())
            info = observation.stageStatus(index);
          show(state, status);
          show(help, guidance);
          setValue(counts, total, observation.old() && stage.ready() >= 0);
          bindTrack(bar, stage);
          show(progress, delta);
          show(note, info);
          String spoken =
              NAMES[index]
                  + "。"
                  + status
                  + "。"
                  + guidance
                  + "。"
                  + total.replace(" / ", "、対象")
                  + "。";
          if (observation.old() && stage.ready() >= 0) spoken += "前回の観測値。";
          if (!delta.isEmpty()) spoken += delta + "。";
          if (!info.isEmpty()) spoken += info.replace("〜", "から").replace("\n", "。") + "。";
          if (primary) {
            live.description = spoken;
            live.run();
          } else card.setContentDescription(spoken + "詳細を開く");
        });
    card.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
    card.setFocusable(true);
    card.setClickable(true);
    for (int i = 0; i < card.getChildCount(); i++)
      card.getChildAt(i)
          .setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    card.setOnClickListener(
        v -> {
          returnAccessibilityFocus = card.isAccessibilityFocused();
          returnKeyboardFocus = card.hasFocus();
          listY = scroll.getScrollY();
          detail = index;
          screen();
          scroll.scrollTo(0, 0);
          if (returnAccessibilityFocus)
            heading.post(
                () ->
                    heading.performAccessibilityAction(
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
                        null));
        });
    margin(card, 16, 0, 16, 8);
  }

  java.util.function.Supplier<String> modelStatus = () -> ReviewModelJob.status(this);

  private String modelNote(int index) {
    String model = index == 2 ? modelStatus.get() : "";
    return model.isEmpty() ? "" : "\n" + model;
  }

  private TextView summaryText(LinearLayout parent, int size, int color) {
    var line = text("", size, color);
    line.setPadding(0, dp(3), 0, dp(3));
    parent.addView(line);
    return line;
  }

  private static void show(TextView line, String value) {
    line.setVisibility(value.isEmpty() ? View.GONE : View.VISIBLE);
    if (!value.contentEquals(line.getText())) line.setText(value);
  }

  // A position in the preparation queue is not a count of ready previews.
  private final class PreviewLine implements Runnable {
    private final View card;
    private final TextView line;
    private GalleryProgress.Stage announced;
    private String description = "";

    PreviewLine(LinearLayout parent) {
      card = parent;
      line = summaryText(parent, 13, GalleryUi.MUTED);
      progressBindings.add(this);
    }

    public void run() {
      var run = previewSource.get();
      var current = run == null ? null : run.snapshot();
      var stage = current != null && current.active() ? current.stage() : null;
      if (stage != announced) {
        announced = stage;
        if (stage != null) announcement.setContentDescription(stage.label);
      }
      String value = previewLine(current);
      show(line, value);
      String spoken = description + (value.isEmpty() ? "" : value + "。") + "詳細を開く";
      if (!android.text.TextUtils.equals(spoken, card.getContentDescription()))
        card.setContentDescription(spoken);
    }
  }

  static String previewLine(GalleryProgress.Snapshot current) {
    if (current == null || !current.active()) return "";
    String count =
        current.stage() == GalleryProgress.Stage.INVENTORY && current.done() >= 0
            ? "一覧を確認中　" + current.detail() + "　"
            : "";
    return count + current.time();
  }

  private LinearProgressIndicator track(LinearLayout parent) {
    LinearProgressIndicator bar = new LinearProgressIndicator(this);
    bar.setIndicatorColor(GalleryUi.ACCENT);
    bar.setTrackColor(0xff43474e);
    bar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    bar.setTrackCornerRadius(dp(2));
    var params = new LinearLayout.LayoutParams(-1, dp(8));
    params.topMargin = params.bottomMargin = dp(4);
    parent.addView(bar, params);
    return bar;
  }

  private void bindTrack(LinearProgressIndicator bar, DashboardObservation.Stage stage) {
    bar.setVisibility(stage.total() > 0 ? View.VISIBLE : View.GONE);
    if (stage.total() > 0) {
      bar.setMax(stage.total());
      bar.setProgress(stage.ready());
    }
    bar.setIndicatorColor(observation.old() ? GalleryUi.MUTED : GalleryUi.ACCENT);
  }

  private void stageSummary(LinearLayout parent, int index) {
    TextView status = text("", 14, GalleryUi.ACCENT);
    status.setPadding(0, dp(4), 0, dp(4));
    parent.addView(status);
    var bar = track(parent);
    TextView speed = text("", 14, GalleryUi.TEXT);
    speed.setPadding(0, dp(6), 0, 0);
    parent.addView(speed);
    bindings.add(
        () -> {
          DashboardObservation.Stage stage = observation.stage(index);
          status.setText(
              android.text.TextUtils.concat(observation.stageStatus(index), modelNote(index)));
          bindTrack(bar, stage);
          String progress =
              observation.stageProgress(index, index == 2 && !modelNote(index).isEmpty());
          speed.setText(progress.replace("　残り", "\n残り"));
          speed.setContentDescription(DashboardObservation.spokenProgress(progress));
          speed.setVisibility(progress.isEmpty() ? View.GONE : View.VISIBLE);
        });
  }

  private void job() {
    LinearLayout box = column();
    box.setTag("preparation-status");
    box.setPadding(dp(16), dp(12), dp(16), dp(12));
    box.setMinimumHeight(dp(56));
    box.setBackground(GalleryUi.shape(this, GalleryUi.PANEL, 14));
    box.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
    box.setFocusable(true);
    TextView state = text("", 18, GalleryUi.TEXT);
    state.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    TextView counts = text("", 15, GalleryUi.TEXT);
    TextView time = text("", 12, GalleryUi.MUTED);
    for (TextView line : new TextView[] {state, counts, time}) {
      line.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
      line.setPadding(0, dp(2), 0, dp(2));
      box.addView(line);
    }
    bindings.add(
        () -> {
          show(state, "写真の準備全体　" + observation.status());
          String guide = observation.guidance();
          if (observation.known && observation.failed > 0)
            guide +=
                "\n"
                    + (observation.old() ? "前回の失敗 " : "失敗 ")
                    + observation.count(observation.failed)
                    + "件";
          show(counts, guide);
          time.setText(observation.timestamp());
          box.setContentDescription(observation.jobDescription());
        });
    margin(box, 16, 0, 16, 8);
  }

  private void detailField(String name, int index, int field) {
    LinearLayout row = row();
    row.setPadding(dp(20), dp(6), dp(20), dp(6));
    row.setMinimumHeight(dp(56));
    row.addView(text(name, 14, GalleryUi.MUTED), new LinearLayout.LayoutParams(0, -2, 1));
    TextView value = text("—", 15, GalleryUi.TEXT);
    row.addView(value);
    bindings.add(
        () -> {
          setValue(
              value,
              observation.value(index, field) + (observation.stage(index).ready() >= 0 ? "枚" : ""),
              observation.stage(index).ready() >= 0 && observation.old());
          row.setContentDescription(name + "、" + observation.spokenValue(index, field));
        });
    content.addView(row);
    View line = new View(this);
    line.setBackgroundColor(0xff1f1f22);
    content.addView(line, new LinearLayout.LayoutParams(-1, dp(1)));
  }

  private void detailTime() {
    LinearLayout row = row();
    row.setPadding(dp(20), dp(6), dp(20), dp(6));
    row.setMinimumHeight(dp(56));
    row.addView(text("観測時刻", 14, GalleryUi.MUTED), new LinearLayout.LayoutParams(0, -2, 1));
    TextView time = text("—", 15, GalleryUi.TEXT);
    row.addView(time);
    bindings.add(
        () -> {
          setValue(
              time,
              observation.stageTime(detail) > 0 ? observation.time() : "—",
              observation.stageTime(detail) > 0 && observation.old());
          time.setContentDescription(
              observation.stageTime(detail) > 0
                  ? (observation.old() ? "前回の観測時刻、" : "観測時刻、") + observation.time()
                  : "時刻の記録はありません");
        });
    content.addView(row);
  }

  private void fixed(String label, String value) {
    fixedInto(content, label, value);
  }

  private void fixedInto(LinearLayout parent, String label, String value) {
    LinearLayout box = column();
    box.setPadding(dp(20), dp(14), dp(20), 0);
    if (!label.isEmpty()) box.addView(text(label, 12, GalleryUi.MUTED));
    TextView copy = text(value, 13, 0xffc9c9c4);
    copy.setLineSpacing(0, 1.25f);
    box.addView(copy);
    parent.addView(box);
  }

  private void label(String value, int top) {
    TextView t = text(value, 13, GalleryUi.MUTED);
    t.setPadding(dp(20), dp(top), dp(20), dp(6));
    content.addView(t);
  }

  private void setValue(TextView text, String value, boolean old) {
    text.setText(value);
    text.setTextColor(old ? GalleryUi.MUTED : GalleryUi.TEXT);
    History icon = old ? new History() : null;
    if (icon != null)
      icon.setBounds(
          0,
          0,
          dp(16 * getResources().getConfiguration().fontScale),
          dp(16 * getResources().getConfiguration().fontScale));
    text.setCompoundDrawables(icon, null, null, null);
    text.setCompoundDrawablePadding(dp(3));
  }

  private TextView text(String value, int size, int color) {
    TextView t = new TextView(this);
    t.setText(value);
    t.setTextSize(size);
    t.setTextColor(color);
    t.setIncludeFontPadding(false);
    return t;
  }

  private LinearLayout column() {
    LinearLayout v = new LinearLayout(this);
    v.setOrientation(LinearLayout.VERTICAL);
    return v;
  }

  private LinearLayout row() {
    LinearLayout v = new LinearLayout(this);
    v.setGravity(Gravity.CENTER_VERTICAL);
    return v;
  }

  private int dp(float n) {
    return GalleryUi.dp(this, n);
  }

  private void margin(View v, int l, int t, int r, int b) {
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
    p.setMargins(dp(l), dp(t), dp(r), dp(b));
    content.addView(v, p);
  }

  private final class History extends Drawable {
    final Paint p = new Paint(3);

    @Override
    public void draw(Canvas c) {
      int s = c.save();
      c.translate(getBounds().left, getBounds().top);
      c.scale(getBounds().width() / 24f, getBounds().height() / 24f);
      p.setColor(GalleryUi.MUTED);
      p.setStrokeWidth(1.8f);
      p.setStyle(Paint.Style.STROKE);
      p.setStrokeCap(Paint.Cap.ROUND);
      c.drawArc(4, 4, 21, 21, -135, 315, false, p);
      c.drawLine(3, 4, 3, 10, p);
      c.drawLine(3, 10, 9, 10, p);
      c.drawLine(12.5f, 8, 12.5f, 12.5f, p);
      c.drawLine(12.5f, 12.5f, 16, 14.5f, p);
      c.restoreToCount(s);
    }

    @Override
    public void setAlpha(int a) {
      p.setAlpha(a);
    }

    @Override
    public void setColorFilter(ColorFilter f) {
      p.setColorFilter(f);
    }

    @Override
    public int getOpacity() {
      return PixelFormat.TRANSLUCENT;
    }
  }
}
