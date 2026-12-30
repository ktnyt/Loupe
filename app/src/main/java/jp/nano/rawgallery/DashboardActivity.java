package jp.nano.rawgallery;

import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;

/** Read-only display of small persisted observations. Never enumerates photos or starts jobs. */
public final class DashboardActivity extends DiagnosticActivity {
  private static final String[] NAMES = {"読み込み中の仮画像", "表示用プレビュー"};
  private static final String[] TECH = {"ThumbHash", "プレビューキャッシュ"};
  private static final String[] ABOUT = {
    "写真一覧で、サムネイルが届くまでのあいだに出す、ぼかした仮画像を準備します。表示用プレビューと同じ準備ジョブで作ります。",
    "写真を開いたときにすぐ表示できるよう、表示用の縮小画像を前もって作ります。仮画像と同じ準備ジョブで作ります。",
  };
  private static final String[] COUNTS = {
    "この工程だけの件数と結果はまだ記録していません。",
    "準備済みは、ファイルがあることを確かめて準備に成功した数です（すべてを読み込んで確かめた数ではありません）。対象は直近に数えた端末内の写真です。",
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

  Source source = () -> PreviewPreparationJob.observation(this);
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

  private void progressCard(
      String tag, java.util.function.Supplier<GalleryProgress.Run> source, boolean activeOnly) {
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
            if (current == null || activeOnly && !current.active()) {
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

  private static final java.util.concurrent.atomic.AtomicBoolean savingRecovery =
      new java.util.concurrent.atomic.AtomicBoolean();

  androidx.appcompat.app.AlertDialog confirmRecoveryExport() {
    var app = getApplicationContext();
    return new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
        .setTitle("復元用の記録を保存しますか？")
        .setMessage(
            "セレクトと共有の記録を写真と照合するため、ファイル名、保存場所、更新日時、写真の識別情報などをZIPにまとめます。写真本体やログイン情報は含みません。\n\n端末のダウンロードに保存します。個人情報を含むため、取り扱いにご注意ください。保存だけで写真や記録は変わりません。")
        .setNegativeButton("キャンセル", null)
        .setPositiveButton(
            "保存",
            (dialog, which) -> {
              if (!savingRecovery.compareAndSet(false, true)) {
                Toast.makeText(app, "保存中です", Toast.LENGTH_SHORT).show();
                return;
              }
              Toast.makeText(app, "復元用の記録を保存しています", Toast.LENGTH_SHORT).show();
              new Thread(
                      () -> {
                        String message;
                        try {
                          var name =
                              "Loupe-recovery-"
                                  + new java.text.SimpleDateFormat(
                                          "yyyyMMdd-HHmmss", java.util.Locale.US)
                                      .format(new java.util.Date())
                                  + ".zip";
                          String location =
                              DiagnosticDestination.downloads(
                                  app,
                                  name,
                                  stream -> {
                                    try {
                                      RecoveryExport.write(app, stream);
                                    } catch (Exception failure) {
                                      throw new java.io.IOException(
                                          "Recovery export failed", failure);
                                    }
                                  });
                          message = "保存しました\n" + location;
                        } catch (DiagnosticDestination.CleanupFailed failed) {
                          message = "保存に失敗しました。ダウンロードに未完成のファイルが残っている可能性があります";
                        } catch (Exception failure) {
                          message = "復元用の記録を保存できませんでした。処理が終わってから再度お試しください";
                        } finally {
                          savingRecovery.set(false);
                        }
                        String result = message;
                        new Handler(Looper.getMainLooper())
                            .post(() -> Toast.makeText(app, result, Toast.LENGTH_LONG).show());
                      },
                      "RecoveryExport")
                  .start();
            })
        .show();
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
      progressCard("scan", () -> scanSource.get(), false);
      progressCard("recovery", () -> recoverySource.get(), false);
      label("表示の準備", 4);
      progressCard("preview", () -> previewSource.get(), true);
      job();
      card(0);
      card(1);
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
      margin(
          new SyncSettingsUi.ActionButton(this, "復元用の記録を保存", this::confirmRecoveryExport),
          16,
          0,
          16,
          8);
    } else {
      LinearLayout panel = row();
      panel.setPadding(dp(14), dp(12), dp(14), dp(12));
      panel.setMinimumHeight(dp(56));
      panel.setBackground(GalleryUi.shape(this, GalleryUi.PANEL, 14));
      panel.addView(
          new Mark(StatusView.Symbol.UNKNOWN), new LinearLayout.LayoutParams(dp(24), dp(24)));
      panel.setContentDescription(NAMES[detail] + "。この工程だけの状態は記録されていません。");
      margin(panel, 16, 0, 16, 12);
      String[] labels = DashboardObservation.fields(detail);
      for (int n = 0; n < labels.length; n++) detailField(labels[n], detail, n);
      detailTime();
      View gap = new View(this);
      content.addView(gap, new LinearLayout.LayoutParams(1, dp(12)));
      job();
      fixed("", ABOUT[detail]);
      fixed("技術名", TECH[detail]);
      fixed("数値について", COUNTS[detail]);
      LinearLayout legend = column();
      fixedInto(legend, "印について", "時計に戻る矢印の印は、前回の観測値と時刻を表します。現在の進行状況を確かめた値ではありません。");
      content.addView(legend);
      bindings.add(
          () ->
              legend.setVisibility(
                  detail == 1 && observation.old() && (observation.known || observation.at > 0)
                          || detail == 0 && observation.old() && observation.at > 0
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
    title.addView(
        new Mark(StatusView.Symbol.UNKNOWN), new LinearLayout.LayoutParams(dp(24), dp(24)));
    TextView chevron = text("›", 24, GalleryUi.MUTED);
    chevron.setGravity(Gravity.CENTER);
    title.addView(chevron, new LinearLayout.LayoutParams(dp(26), -2));
    card.addView(title);
    Flow fields = new Flow();
    String[] labels = DashboardObservation.fields(index);
    for (int n = 0; n < labels.length; n++) {
      final int field = n;
      LinearLayout value = row();
      value.addView(text(labels[n] + "  ", 12, GalleryUi.MUTED));
      TextView number = text("—", 14, GalleryUi.TEXT);
      value.addView(number);
      fields.addView(value);
      bindings.add(
          () ->
              setValue(
                  number,
                  observation.value(index, field),
                  index == 1 && observation.known && observation.old()));
    }
    TextView time = text("—", 12, GalleryUi.MUTED);
    time.setTag("trailing");
    fields.addView(time);
    bindings.add(
        () ->
            setValue(
                time,
                index == 1 ? observation.time() : "—",
                index == 1 && observation.at > 0 && observation.old()));
    LinearLayout.LayoutParams fieldsParams = new LinearLayout.LayoutParams(-1, -2);
    fieldsParams.topMargin = dp(6);
    card.addView(fields, fieldsParams);
    if (index == 1) {
      Progress bar = new Progress();
      LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, dp(20));
      card.addView(bar, bp);
      bindings.add(
          () -> {
            bar.setVisibility(
                observation.known && observation.total > 0 ? View.VISIBLE : View.GONE);
            bar.invalidate();
          });
    }
    card.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
    card.setFocusable(true);
    card.setClickable(true);
    title.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    fields.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    bindings.add(
        () ->
            card.setContentDescription(
                observation.cardDescription(index, NAMES[index]) + "。詳細を開く"));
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
    TextView speed = text("", 14, GalleryUi.TEXT);
    TextView time = text("", 12, GalleryUi.MUTED);
    for (TextView line : new TextView[] {state, counts, speed, time}) {
      line.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
      line.setPadding(0, dp(2), 0, dp(2));
      box.addView(line);
    }
    bindings.add(
        () -> {
          state.setText(observation.status());
          counts.setText(
              observation.known
                  ? "準備済み "
                      + observation.count(observation.ready)
                      + " / "
                      + observation.count(observation.total)
                      + "枚"
                      + (observation.failed > 0
                          ? "　失敗 " + observation.count(observation.failed) + "件"
                          : "")
                  : "枚数は未計測です");
          speed.setText(observation.progress());
          speed.setVisibility(observation.added < 0 ? View.GONE : View.VISIBLE);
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
              observation.value(index, field) + (index == 1 && observation.known ? "枚" : ""),
              index == 1 && observation.known && observation.old());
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
              detail == 1 ? observation.time() : "—",
              detail == 1 && observation.at > 0 && observation.old());
          time.setContentDescription(
              detail == 1 && observation.at > 0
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

  private final class Mark extends View {
    StatusView.Symbol symbol;
    boolean noObservation;
    final Paint p = new Paint(3);

    Mark(StatusView.Symbol s) {
      super(DashboardActivity.this);
      symbol = s;
      setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    @Override
    protected void onDraw(Canvas c) {
      float size = Math.min(getWidth(), getHeight()) * 20f / 24f, offset = (getWidth() - size) / 2;
      StatusView.glyph(
          c,
          p,
          noObservation ? StatusView.Symbol.VIEWING : symbol,
          offset,
          offset,
          size,
          noObservation ? GalleryUi.MUTED : StatusView.error(symbol) ? 0xffff8a7a : GalleryUi.TEXT,
          symbol == StatusView.Symbol.RUNNING
                  && android.animation.ValueAnimator.areAnimatorsEnabled()
              ? (SystemClock.uptimeMillis() % 1000) * .36f
              : 0);
      if (!noObservation
          && symbol == StatusView.Symbol.RUNNING
          && android.animation.ValueAnimator.areAnimatorsEnabled()
          && isShown()) postInvalidateDelayed(50);
      if (noObservation) {
        p.setColor(GalleryUi.MUTED);
        p.setStrokeWidth(dp(1.8f));
        c.drawLine(
            offset + size * .15f,
            offset + size * .15f,
            offset + size * .85f,
            offset + size * .85f,
            p);
      }
    }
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

  private final class Progress extends View {
    final Paint p = new Paint(3);

    Progress() {
      super(DashboardActivity.this);
      setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    @Override
    protected void onDraw(Canvas c) {
      float
          end =
              getWidth()
                  - (observation.old() ? dp(22 * getResources().getConfiguration().fontScale) : 0),
          y = getHeight() / 2f;
      p.setColor(0xff2e2e32);
      c.drawRoundRect(0, y - dp(2), end, y + dp(2), dp(2), dp(2), p);
      p.setColor(observation.old() ? 0xff6b6b70 : GalleryUi.TEXT);
      if (observation.total > 0)
        c.drawRoundRect(
            0, y - dp(2), end * observation.ready / observation.total, y + dp(2), dp(2), dp(2), p);
      if (observation.old()) {
        History h = new History();
        int size = dp(16 * getResources().getConfiguration().fontScale);
        h.setBounds(
            getWidth() - size, (getHeight() - size) / 2, getWidth(), (getHeight() + size) / 2);
        h.draw(c);
      }
    }
  }

  /** Wraps complete number fields at narrow widths without reducing their font size. */
  private final class Flow extends ViewGroup {
    Flow() {
      super(DashboardActivity.this);
    }

    @Override
    protected void onMeasure(int w, int h) {
      int width = MeasureSpec.getSize(w),
          available = width - getPaddingLeft() - getPaddingRight(),
          x = 0,
          y = 0,
          line = 0;
      for (int i = 0; i < getChildCount(); i++) {
        View child = getChildAt(i);
        if (child.getVisibility() == GONE) continue;
        LayoutParams p = child.getLayoutParams();
        child.measure(
            MeasureSpec.makeMeasureSpec(
                p.width >= 0 ? Math.min(p.width, available) : available,
                p.width >= 0 ? MeasureSpec.EXACTLY : MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(
                p.height >= 0 ? p.height : 0,
                p.height >= 0 ? MeasureSpec.EXACTLY : MeasureSpec.UNSPECIFIED));
        int cw = child.getMeasuredWidth(), ch = child.getMeasuredHeight();
        if (x > 0 && x + cw > available) {
          y += line + dp(4);
          x = 0;
          line = 0;
        }
        x += cw + dp(12);
        line = Math.max(line, ch);
      }
      setMeasuredDimension(
          width,
          Math.max(getSuggestedMinimumHeight(), y + line + getPaddingTop() + getPaddingBottom()));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
      int available = getWidth() - getPaddingLeft() - getPaddingRight(), x = 0, y = 0, line = 0;
      for (int i = 0; i < getChildCount(); i++) {
        View child = getChildAt(i);
        if (child.getVisibility() == GONE) continue;
        int cw = child.getMeasuredWidth(), ch = child.getMeasuredHeight();
        if (x > 0 && x + cw > available) {
          y += line + dp(4);
          x = 0;
          line = 0;
        }
        if ("trailing".equals(child.getTag())) x = Math.max(x, available - cw);
        child.layout(
            getPaddingLeft() + x,
            getPaddingTop() + y,
            getPaddingLeft() + x + cw,
            getPaddingTop() + y + ch);
        x += cw + dp(12);
        line = Math.max(line, ch);
      }
    }

    @Override
    protected LayoutParams generateDefaultLayoutParams() {
      return new LayoutParams(-2, -2);
    }
  }
}
