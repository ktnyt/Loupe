package jp.nano.rawgallery;

import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AlertDialog;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.PhotoRepository.Photo;
import jp.nano.rawgallery.PhotoReviewScan.Candidate;
import jp.nano.rawgallery.PhotoReviewScan.Member;

/** A read-only review of prepared previews. Nothing here selects, shares or deletes originals. */
public final class PhotoReviewActivity extends DiagnosticActivity {
  interface Source {
    boolean busy();

    String blocker();

    default String stage() {
      return "セレクトと共有履歴を照合中";
    }

    boolean unchanged();

    default Object stamp() {
      return null;
    }

    default boolean resume(Object stamp) {
      return false;
    }

    default boolean adjacent(Photo before, Photo after) {
      return false;
    }

    default float[] bird(int[] pixels, int width, int height) {
      return null;
    }

    boolean current(Photo photo) throws IOException;

    List<Photo> eligible(BooleanSupplier stopped) throws IOException;

    Bitmap read(Photo photo, int edge) throws IOException;
  }

  Source source;
  GridView list;
  private final DiagnosticExecutor scans = new DiagnosticExecutor("PhotoReview.scan", 1);
  private final DiagnosticExecutor images = new DiagnosticExecutor("PhotoReview.display", 1);
  private final Rows rows = new Rows();
  private TextView status, detail;
  private LinearProgressIndicator progress;
  private Button action;
  private Button filter;
  private volatile int generation;
  private Future<?> task;
  private volatile AlertDialog dialog;
  private boolean waiting;
  private long started, settleUntil;
  private PhotoReviewTime timing;
  private String hintsText = "";

  // Main-thread handoff. Only metadata for one finished result, never Views, bitmaps or an
  // Activity.
  private record Previous(
      Object stamp,
      PhotoReviewScan.Progress result,
      String selected,
      int position,
      int top,
      long at) {}

  private static Previous previous;
  private Object completedStamp;
  private PhotoReviewScan.Progress completed;
  private long completedAt;
  private boolean restored;

  private static long now() {
    return android.os.SystemClock.elapsedRealtime();
  }

  private final Runnable refresh =
      new Runnable() {
        public void run() {
          if (task == null || waiting) return;
          if (source.busy()) {
            waitForWork();
            return;
          }
          showTime();
          list.postDelayed(this, 1000);
        }
      };

  private void showTime() {
    String text =
        timing == null
            ? source.stage() + "（" + (now() - started) / 1000 + "秒経過）\n対象枚数が決まると残り時間を見積もります。"
            : timing.remaining(now());
    detail.setText(hintsText.isEmpty() ? text : text + "\n" + hintsText);
  }

  private void waitForWork() {
    if (waiting) return;
    if (task == null) {
      discard("保存先の更新が始まりました。「もう一度確認」で更新状況を確認できます。");
      return;
    }
    waiting = true;
    ++generation;
    task.cancel(true);
    if (dialog != null) dialog.dismiss();
    rows.reset();
    list.removeCallbacks(refresh);
    progress.setVisibility(View.GONE);
    status.setText("待機中　処理が終わると自動で確認します");
    status.announceForAccessibility(status.getText());
    detail.setText("進行中の処理を確認しています。");
    poll.run();
  }

  private final Runnable poll = () -> pollBlocker();

  private void pollBlocker() {
    int token = generation;
    Source input = source;
    task =
        scans.submit(
            () -> {
              try {
                String reason = input.busy() ? input.blocker() : "";
                runOnUiThread(
                    () -> {
                      if (token != generation) return;
                      if (reason == null || reason.isEmpty()) {
                        long delay = settleUntil - now();
                        if (delay <= 0) start();
                        else {
                          detail.setText("保存先の写真が更新されました。更新が1秒間なければ一覧を照合し直します。");
                          list.postDelayed(poll, delay);
                        }
                      } else {
                        detail.setText(reason);
                        list.postDelayed(poll, 1000);
                      }
                    });
              } catch (RuntimeException error) {
                runOnUiThread(
                    () -> {
                      if (token == generation) discard("転送状況を取得できません。保存先の接続を確認してください。");
                    });
              }
            });
  }

  @Override
  public void onCreate(Bundle saved) {
    super.onCreate(saved);
    source = new PhotoReviewScan.Local(this);
    var root = column();
    root.setBackgroundColor(GalleryUi.BG);
    root.setOnApplyWindowInsetsListener(
        (v, insets) -> {
          var safe =
              insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
          v.setPadding(
              safe.left + dp(16), safe.top + dp(12), safe.right + dp(16), safe.bottom + dp(8));
          return insets;
        });
    var heading = text(root, "写真を見直す", 22, GalleryUi.TEXT);
    heading.setAccessibilityHeading(true);
    status = text(root, "連写の中の鳥、露出、ピントを確認", 16, GalleryUi.ACCENT);
    progress = new LinearProgressIndicator(this);
    progress.setVisibility(View.GONE);
    root.addView(progress, new LinearLayout.LayoutParams(-1, -2));
    detail =
        text(root, "鳥が写った連写で、鳥が見当たらないコマも探します。セレクト済み・共有済みの写真は除きます。写真は削除されません。", 14, GalleryUi.MUTED);
    action =
        new SyncSettingsUi.ActionButton(
            this,
            "確認を始める",
            () -> {
              if (task == null) start();
              else finishScan("確認を中止しました");
            });
    action.setMinimumHeight(dp(48));
    root.addView(action, new LinearLayout.LayoutParams(-1, -2));
    var choose =
        new com.google.android.material.button.MaterialButton(
            this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
    choose.setIconResource(R.drawable.ic_filter);
    choose.setOnClickListener(v -> rows.choose());
    choose.setTag("review-filter");
    choose.setMinHeight(dp(48));
    choose.setVisibility(View.GONE);
    root.addView(choose, new LinearLayout.LayoutParams(-1, -2));
    filter = choose;
    list = new GridView(this);
    list.setNumColumns(GridView.AUTO_FIT);
    list.setColumnWidth(
        dp(Math.round(104 * Math.max(1f, getResources().getConfiguration().fontScale))));
    list.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
    list.setHorizontalSpacing(dp(6));
    list.setVerticalSpacing(dp(8));
    list.setPadding(0, dp(6), 0, dp(8));
    list.setClipToPadding(false);
    list.setAdapter(rows);
    list.setOnItemClickListener((parent, view, position, id) -> open(rows.getItem(position)));
    root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
    setContentView(root);
  }

  private static final String CHANGED = "履歴が変わりました。もう一度確認してください。";
  private volatile int displayGeneration;
  final ContentObserver mediaChanges =
      new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override
        public void onChange(boolean selfChange) {
          previous = null;
          completed = null;
          // MediaStore can deliver the change after the writing job has already finished.
          if (task == null) generation++;
          if (task != null) {
            settleUntil = now() + 1000;
            waitForWork();
          } else if (rows.hasItems()) discard("保存先の写真が変わりました。もう一度確認してください。");
        }
      };

  @Override
  protected void onStart() {
    super.onStart();
    String volume = PhotoStorage.selected(this);
    getContentResolver()
        .registerContentObserver(MediaStore.Files.getContentUri(volume), true, mediaChanges);
    getContentResolver()
        .registerContentObserver(MediaStore.Images.Media.getContentUri(volume), true, mediaChanges);
    restorePrevious();
  }

  void restorePrevious() {
    var saved = previous;
    if (saved == null || task != null) return;
    int token = ++generation;
    var input = source;
    status.setText("前回の結果を確認中…");
    scans.execute(
        () -> {
          boolean valid = input.resume(saved.stamp());
          runOnUiThread(
              () -> {
                if (isDestroyed() || token != generation || source != input) return;
                if (previous != saved) return;
                previous = null;
                if (!valid || input.busy() || !input.unchanged()) {
                  status.setText("前回の結果を使えません。もう一度確認してください。");
                  return;
                }
                restored = true;
                completedStamp = saved.stamp();
                completedAt = saved.at();
                showProgress(saved.result());
                if (completed == null) return;
                rows.select(saved.selected());
                list.setSelectionFromTop(saved.position(), saved.top());
                var time =
                    new java.text.SimpleDateFormat("M/d HH:mm", java.util.Locale.JAPAN)
                        .format(new java.util.Date(saved.at()));
                status.setText(getString(R.string.review_previous, time, status.getText()));
              });
        });
  }

  void leaveResults() {
    generation++;
    if (completed != null && completedStamp != null && !source.busy() && source.unchanged()) {
      previous =
          new Previous(
              completedStamp,
              completed,
              rows.selected,
              list.getFirstVisiblePosition(),
              list.getChildCount() == 0 ? 0 : list.getChildAt(0).getTop() - list.getPaddingTop(),
              completedAt);
    }
    completed = null;
    if (dialog != null) dialog.dismiss();
    if (task != null || rows.hasItems()) {
      rows.reset();
      finishScan("最新の状態でもう一度確認してください");
    }
  }

  // Check for background handoffs and imports even after the last batch has been displayed.
  private final Runnable checkDisplay =
      new Runnable() {
        @Override
        public void run() {
          if (rows.hasItems() && canDisplay()) list.postDelayed(this, 1000);
        }
      };

  private boolean canDisplay() {
    if (source.busy()) waitForWork();
    else if (!source.unchanged()) discard(CHANGED);
    else return true;
    return false;
  }

  private void discard(String message) {
    completed = null;
    if (dialog != null) dialog.dismiss();
    rows.reset();
    finishScan(message);
  }

  private void start() {
    previous = null;
    completed = null;
    completedStamp = null;
    restored = false;
    waiting = false;
    timing = null;
    started = now();
    hintsText = "";
    int token = ++generation;
    rows.reset();
    action.setText("中止");
    status.setText("確認する写真を準備中…");
    detail.setText("対象枚数が決まると残り時間を見積もります。");
    list.postDelayed(refresh, 1000);
    progress.setVisibility(View.GONE);
    progress.setIndeterminate(true);
    progress.setVisibility(View.VISIBLE);
    Source input = source;
    task =
        scans.submit(
            () -> {
              android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
              boolean[] blocked = {false};
              BooleanSupplier stopped =
                  () ->
                      generation != token
                          || Thread.currentThread().isInterrupted()
                          || (blocked[0] |= input.busy());
              String failure = "写真や履歴を確認できません。保存先を確かめてください。";
              try {
                if (!stopped.getAsBoolean()) {
                  var stamp = input.stamp();
                  if (new PhotoReviewScan(input)
                      .run(
                          stopped,
                          update ->
                              runOnUiThread(
                                  () -> {
                                    if (token == generation) {
                                      if (update.done()) {
                                        completedStamp = stamp;
                                        completedAt = System.currentTimeMillis();
                                      }
                                      showProgress(update);
                                    }
                                  }))) return;
                }
                failure = CHANGED;
              } catch (IOException | RuntimeException unavailable) {
                if (generation != token) return;
                if (unavailable instanceof PhotoReviewSource.Problem)
                  failure = unavailable.getMessage();
                if (unavailable instanceof java.io.InterruptedIOException && !blocked[0])
                  failure = "写真の照合が中断されました。保存先の接続を確認してください。";
              }
              String message = failure;
              runOnUiThread(
                  () -> {
                    if (token != generation) return;
                    if (blocked[0] || input.busy()) waitForWork();
                    else discard(message);
                  });
            });
  }

  private void showProgress(PhotoReviewScan.Progress update) {
    if (!canDisplay()) return;
    boolean wasEmpty = !rows.hasItems();
    rows.add(update.additions());
    if (wasEmpty && rows.hasItems()) list.postDelayed(checkDisplay, 1000);
    int reviewed = update.visited() - update.unavailable();
    if (update.done()) {
      String result =
          update.total() == 0
              ? "確認対象の写真はありません"
              : reviewed == 0
                  ? "写真を確認できませんでした"
                  : !rows.hasItems() ? "候補は見つかりませんでした" : rows.summary(reviewed);
      finishScan(result);
      if (completedStamp != null)
        completed =
            new PhotoReviewScan.Progress(
                update.visited(),
                update.total(),
                update.unavailable(),
                List.copyOf(rows.items),
                true);
    } else {
      if (timing == null) timing = new PhotoReviewTime();
      timing.update(now(), update.visited(), update.total());
      progress.setIndeterminate(false);
      progress.setMax(update.total());
      progress.setProgress(update.visited());
      status.setText(
          getString(
              R.string.photo_review_progress, update.visited(), update.total(), rows.memberCount));
    }
    var hints = new ArrayList<String>();
    if (update.done() && reviewed > 0 && !rows.hasItems())
      hints.add(getString(R.string.photo_review_count, reviewed));
    if (update.unavailable() > 0)
      hints.add(getString(R.string.photo_review_unavailable, update.unavailable()));
    if (rows.hasItems())
      hints.add(rows.groupCount > 0 ? "タップで比較・拡大できます。判定は目安です。" : "タップでプレビューを拡大できます。");
    hintsText = String.join("\n", hints);
    if (update.done()) detail.setText(hintsText);
    else showTime();
  }

  private void finishScan(String message) {
    generation++;
    waiting = false;
    list.removeCallbacks(refresh);
    list.removeCallbacks(poll);
    if (task != null) task.cancel(true);
    task = null;
    progress.setVisibility(View.GONE);
    action.setText("もう一度確認");
    status.setText(message);
    status.announceForAccessibility(message);
    detail.setText(
        !rows.hasItems()
            ? "写真は削除されません。"
            : getString(R.string.photo_review_partial, rows.memberCount));
  }

  private void open(Candidate candidate) {
    if (!canDisplay()) return;
    if (candidate.members().size() > 1) {
      new Comparison(candidate).show();
      return;
    }
    var frame = new FrameLayout(this);
    var zoom = new ZoomImageView(this);
    var loading = new TextView(this);
    loading.setGravity(Gravity.CENTER);
    loading.setText("読み込み中…");
    loading.setTextColor(GalleryUi.TEXT);
    frame.addView(zoom);
    frame.addView(loading);
    frame.setMinimumHeight(Math.min(dp(380), getResources().getDisplayMetrics().heightPixels / 2));
    var content = column();
    var filename = text(content, candidate.photo().name, 14, GalleryUi.MUTED);
    filename.setSingleLine(true);
    filename.setEllipsize(TextUtils.TruncateAt.MIDDLE);
    filename.setPadding(dp(24), dp(4), dp(24), dp(12));
    content.addView(frame, new LinearLayout.LayoutParams(-1, -2));
    var shown =
        new GalleryUi.Sheet(this)
            .setTitle(label(candidate))
            .setView(content)
            .setPositiveButton("閉じる", null)
            .show();
    dialog = shown;
    shown.setOnDismissListener(
        d -> {
          if (dialog == shown) dialog = null;
        });
    read(
        candidate.photo(),
        CompactPreview.EDGE,
        () -> dialog == shown,
        image -> {
          if (image == null) discard("写真を確認できません。もう一度確認してください。");
          else {
            zoom.setBitmap(image);
            loading.setVisibility(View.GONE);
          }
        });
  }

  private void read(
      Photo photo, int edge, BooleanSupplier current, java.util.function.Consumer<Bitmap> display) {
    Source input = source;
    int token = displayGeneration;
    boolean recheck = restored || edge == CompactPreview.EDGE;
    images.execute(
        () -> {
          android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
          if (token != displayGeneration || !current.getAsBoolean()) return;
          if (input.busy() || !input.unchanged()) {
            runOnUiThread(
                () -> {
                  if (token != displayGeneration) return;
                  if (input.unchanged()) waitForWork();
                  else discard(CHANGED);
                });
            return;
          }
          Bitmap result;
          try {
            result = recheck && !input.current(photo) ? null : input.read(photo, edge);
          } catch (IOException | RuntimeException missing) {
            result = null;
          }
          Bitmap image = result;
          runOnUiThread(
              () -> {
                if (!isDestroyed()
                    && token == displayGeneration
                    && current.getAsBoolean()
                    && canDisplay()) display.accept(image);
                else if (image != null) image.recycle();
              });
        });
  }

  private static String label(Candidate candidate) {
    return candidate.featured().reason();
  }

  private final class Comparison {
    final Candidate group;
    final ZoomImageView zoom = new ZoomImageView(PhotoReviewActivity.this);
    final LinearLayout content = column();
    final TextView position = text(content, "", 16, GalleryUi.ACCENT);
    final TextView filename = text(content, "", 13, GalleryUi.MUTED);
    final TextView reason = text(content, "", 16, GalleryUi.TEXT);
    final Button previous = button("前へ", () -> move(-1));
    final Button next = button("次へ", () -> move(1));
    final Button eye = button("目の周辺を拡大", this::toggleEye);
    AlertDialog shown;
    int index;
    volatile int request;
    boolean closeup;

    Comparison(Candidate group) {
      this.group = group;
      previous.setContentDescription("前の写真");
      next.setContentDescription("次の写真");
      index = group.highlight();
    }

    private Button button(String title, Runnable action) {
      var button = new SyncSettingsUi.ActionButton(PhotoReviewActivity.this, title, action);
      button.setMinHeight(dp(48));
      return button;
    }

    void show() {
      content.setPadding(dp(16), dp(12), dp(16), 0);
      filename.setSingleLine(true);
      filename.setEllipsize(TextUtils.TruncateAt.MIDDLE);
      position.setAccessibilityHeading(true);
      reason.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
      zoom.setPageListener(this::move);
      zoom.setZoomListener(
          enlarged -> {
            if (!enlarged && closeup && eye.isEnabled()) {
              closeup = false;
              updateLabel();
            }
          });
      zoom.setBackgroundColor(0xff000000);
      content.addView(
          zoom,
          new LinearLayout.LayoutParams(
              -1, Math.min(dp(380), getResources().getDisplayMetrics().heightPixels * 38 / 100)));
      var controls = new LinearLayout(PhotoReviewActivity.this);
      controls.addView(previous, new LinearLayout.LayoutParams(0, -2, 1));
      controls.addView(
          new Space(PhotoReviewActivity.this), new LinearLayout.LayoutParams(dp(8), 1));
      controls.addView(next, new LinearLayout.LayoutParams(0, -2, 1));
      content.addView(controls);
      content.addView(eye, new LinearLayout.LayoutParams(-1, -2));
      var scroll = new ScrollView(PhotoReviewActivity.this);
      scroll.addView(content);
      shown =
          new GalleryUi.Sheet(PhotoReviewActivity.this)
              .setView(scroll)
              .setPositiveButton("閉じる", null)
              .show();
      dialog = shown;
      shown.setOnDismissListener(
          d -> {
            if (dialog == shown) dialog = null;
          });
      bind();
    }

    void move(int step) {
      int target = index + step;
      if (target < 0 || target >= group.members().size() || dialog != shown || !canDisplay())
        return;
      index = target;
      bind();
    }

    void toggleEye() {
      closeup = !closeup;
      if (closeup) centerEye(group.members().get(index));
      else if (zoom.isZoomed()) zoom.toggleZoom();
      updateLabel();
    }

    void updateLabel() {
      eye.setText(closeup ? "全体を表示" : "目の周辺を拡大");
    }

    void centerEye(Member member) {
      zoom.focusOn(member.eyeX(), member.eyeY());
    }

    void bind() {
      int token = ++request;
      Member member = group.members().get(index);
      position.setText(getString(R.string.review_position, index + 1, group.members().size()));
      filename.setText(member.photo().name);
      reason.setText(member.reason());
      previous.setEnabled(index > 0);
      next.setEnabled(index + 1 < group.members().size());
      boolean found = member.eyeX() >= 0 && member.eyeY() >= 0;
      eye.setVisibility(found ? View.VISIBLE : View.GONE);
      eye.setEnabled(false);
      if (!found) closeup = false;
      updateLabel();
      zoom.setBitmap(null);
      zoom.setContentDescription(
          member.photo().name + "、" + member.reason() + "。左右にスワイプで比較、ピンチで拡大");
      read(
          member.photo(),
          CompactPreview.EDGE,
          () -> dialog == shown && request == token,
          image -> {
            if (image == null) {
              discard("写真を確認できません。もう一度確認してください。");
              return;
            }
            zoom.setBitmap(image);
            eye.setEnabled(found);
            if (closeup)
              zoom.post(
                  () -> {
                    if (dialog == shown && request == token && closeup) centerEye(member);
                  });
          });
    }
  }

  private final class Rows extends BaseAdapter {
    private final List<Candidate> items = new ArrayList<>();
    private static final String ALL = "すべて", CONCERNS = "気になる点あり";
    private final java.util.Map<String, List<Candidate>> groups = new java.util.LinkedHashMap<>();
    private List<Candidate> visible = items;
    private String selected = ALL;
    private int groupCount, memberCount;

    boolean hasItems() {
      return !items.isEmpty();
    }

    String summary(int reviewed) {
      return groupCount == 0
          ? getString(R.string.photo_review_candidates, reviewed, items.size())
          : getString(R.string.review_groups, reviewed, groupCount, items.size() - groupCount);
    }

    private String choice(String key) {
      int count = ALL.equals(key) ? items.size() : groups.get(key).size();
      return getString(R.string.review_filter_count, key, count);
    }

    private void updateFilter() {
      filter.setText(getString(R.string.review_filter_title, choice(selected)));
      filter.setVisibility(View.VISIBLE);
    }

    void select(String key) {
      selected = key;
      visible = ALL.equals(selected) ? items : groups.get(selected);
      if (hasItems()) updateFilter();
      notifyDataSetChanged();
    }

    void choose() {
      if (!canDisplay() || !hasItems()) return;
      var keys = new ArrayList<String>();
      keys.add(ALL);
      if (groups.containsKey(CONCERNS) && groups.get(CONCERNS).size() < items.size())
        keys.add(CONCERNS);
      for (String key : groups.keySet()) if (!key.equals(CONCERNS)) keys.add(key);
      var options = keys.stream().map(this::choice).toArray(String[]::new);
      var shown =
          new GalleryUi.Sheet(PhotoReviewActivity.this)
              .setTitle("理由で絞り込む")
              .setSingleChoiceItems(
                  options,
                  keys.indexOf(selected),
                  (d, index) -> {
                    d.dismiss();
                    if (!canDisplay() || !hasItems()) return;
                    select(keys.get(index));
                    list.setSelectionFromTop(0, 0);
                    filter.announceForAccessibility(filter.getText());
                  })
              .setNegativeButton("閉じる", null)
              .show();
      dialog = shown;
      shown.setOnDismissListener(
          d -> {
            if (dialog == shown) dialog = null;
          });
    }

    void reset() {
      displayGeneration++;
      list.removeCallbacks(checkDisplay);
      items.clear();
      groups.clear();
      visible = items;
      selected = ALL;
      groupCount = memberCount = 0;
      filter.setVisibility(View.GONE);
      images.getQueue().clear();
      notifyDataSetChanged();
    }

    void add(List<Candidate> batch) {
      if (batch.isEmpty()) return;
      for (Candidate item : batch) {
        int count = item.members().size();
        memberCount += count;
        if (count > 1) groupCount++;
        var keys = new java.util.LinkedHashSet<String>();
        for (Member member : item.members()) keys.addAll(member.reasons());
        if (keys.stream().anyMatch(key -> !BurstReview.SIMILAR.equals(key)))
          groups.computeIfAbsent(CONCERNS, ignored -> new ArrayList<>()).add(item);
        for (String key : keys)
          groups.computeIfAbsent(key, ignored -> new ArrayList<>()).addAll(item.matching(key));
      }
      items.addAll(batch);
      updateFilter();
      notifyDataSetChanged();
    }

    @Override
    public int getCount() {
      return visible.size();
    }

    @Override
    public Candidate getItem(int index) {
      return visible.get(index);
    }

    @Override
    public long getItemId(int index) {
      return index;
    }

    @Override
    public View getView(int position, View recycled, ViewGroup parent) {
      Row row = recycled == null ? new Row() : (Row) recycled;
      row.bind(getItem(position));
      return row;
    }
  }

  private final class Row extends LinearLayout {
    final ImageView image = new ImageView(PhotoReviewActivity.this);
    final TextView reason, count;
    volatile Candidate bound;

    Row() {
      super(PhotoReviewActivity.this);
      setOrientation(VERTICAL);
      setBackground(GalleryUi.shape(getContext(), GalleryUi.PANEL, 10));
      setClipToOutline(true);
      setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
      var preview =
          new FrameLayout(getContext()) {
            @Override
            protected void onMeasure(int width, int height) {
              super.onMeasure(
                  width,
                  MeasureSpec.makeMeasureSpec(
                      MeasureSpec.getSize(width) * 3 / 4, MeasureSpec.EXACTLY));
            }
          };
      image.setScaleType(ImageView.ScaleType.FIT_CENTER);
      image.setBackgroundColor(0xff000000);
      preview.addView(image, new FrameLayout.LayoutParams(-1, -1));
      count = new TextView(getContext());
      count.setTextColor(0xffffffff);
      count.setTextSize(12);
      count.setBackground(GalleryUi.shape(getContext(), 0xcc101116, 6));
      count.setPadding(dp(5), dp(2), dp(5), dp(2));
      var badge = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
      badge.setMargins(dp(4), dp(4), dp(4), dp(4));
      preview.addView(count, badge);
      addView(preview, new LinearLayout.LayoutParams(-1, -2));
      reason = text(this, "", 13, GalleryUi.TEXT);
      reason.setPadding(dp(6), dp(4), dp(6), dp(5));
      reason.setLines(2);
      reason.setEllipsize(TextUtils.TruncateAt.END);
      reason.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
      count.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void bind(Candidate candidate) {
      if (bound == candidate) return;
      bound = candidate;
      reason.setText(
          candidate.filter().isEmpty()
              ? candidate.featured().reasons().get(0)
              : candidate.filter());
      int size = candidate.members().size();
      count.setVisibility(size > 1 ? View.VISIBLE : View.GONE);
      count.setText(getString(R.string.review_tile_count, size));
      String name =
          size == 1
              ? candidate.photo().name
              : getString(R.string.review_group_name, size, candidate.photo().name);
      setContentDescription(label(candidate) + "、" + name);
      image.setImageDrawable(null);
      read(
          candidate.photo(),
          320,
          () -> bound == candidate,
          bitmap -> {
            if (bitmap == null) {
              reason.setText("表示できません");
              setContentDescription("表示できません、" + name);
            }
            image.setImageBitmap(bitmap);
          });
    }
  }

  private LinearLayout column() {
    var view = new LinearLayout(this);
    view.setOrientation(LinearLayout.VERTICAL);
    return view;
  }

  private TextView text(LinearLayout parent, String value, int size, int color) {
    var view = new TextView(this);
    view.setText(value);
    view.setTextColor(color);
    view.setTextSize(size);
    view.setPadding(0, dp(3), 0, dp(5));
    parent.addView(view, new LinearLayout.LayoutParams(-1, -2));
    return view;
  }

  private int dp(int value) {
    return GalleryUi.dp(this, value);
  }

  @Override
  protected void onStop() {
    getContentResolver().unregisterContentObserver(mediaChanges);
    leaveResults();
    super.onStop();
  }

  @Override
  protected void onDestroy() {
    generation++;
    scans.shutdownNow();
    images.shutdownNow();
    super.onDestroy();
  }
}
