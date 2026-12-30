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

/** A read-only review of prepared previews. Nothing here selects, shares or deletes originals. */
public final class PhotoReviewActivity extends DiagnosticActivity {
  interface Source {
    boolean busy();

    String blocker();

    default String stage() {
      return "セレクトと共有履歴を照合中";
    }

    boolean unchanged();

    boolean current(Photo photo) throws IOException;

    List<Photo> eligible(BooleanSupplier stopped) throws IOException;

    Bitmap read(Photo photo, int edge) throws IOException;
  }

  Source source;
  ListView list;
  private final DiagnosticExecutor scans = new DiagnosticExecutor("PhotoReview.scan", 1);
  private final DiagnosticExecutor images = new DiagnosticExecutor("PhotoReview.display", 1);
  private final Rows rows = new Rows();
  private TextView status, detail;
  private LinearProgressIndicator progress;
  private Button action;
  private volatile int generation;
  private Future<?> task;
  private volatile AlertDialog dialog;
  private boolean waiting;
  private long started, settleUntil;
  private PhotoReviewTime timing;
  private String hintsText = "";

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
    status = text(root, "露出やピントが気になる写真を探します", 16, GalleryUi.ACCENT);
    progress = new LinearProgressIndicator(this);
    progress.setVisibility(View.GONE);
    root.addView(progress, new LinearLayout.LayoutParams(-1, -2));
    detail =
        text(root, "保存先の写真を端末のプレビューで確認します。セレクト済み・共有済みの写真は除きます。写真は削除されません。", 14, GalleryUi.MUTED);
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
    list = new ListView(this);
    list.setDivider(null);
    list.setDividerHeight(dp(8));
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
          // MediaStore can deliver the change after the writing job has already finished.
          if (task != null) {
            settleUntil = now() + 1000;
            waitForWork();
          } else if (rows.getCount() > 0) discard("保存先の写真が変わりました。もう一度確認してください。");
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
  }

  // Check for background handoffs and imports even after the last batch has been displayed.
  private final Runnable checkDisplay =
      new Runnable() {
        @Override
        public void run() {
          if (rows.getCount() > 0 && canDisplay()) list.postDelayed(this, 1000);
        }
      };

  private boolean canDisplay() {
    if (source.busy()) waitForWork();
    else if (!source.unchanged()) discard(CHANGED);
    else return true;
    return false;
  }

  private void discard(String message) {
    if (dialog != null) dialog.dismiss();
    rows.reset();
    finishScan(message);
  }

  private void start() {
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
                  if (new PhotoReviewScan(input)
                      .run(
                          stopped,
                          update ->
                              runOnUiThread(
                                  () -> {
                                    if (token == generation) showProgress(update);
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
    boolean wasEmpty = rows.getCount() == 0;
    rows.add(update.additions());
    if (wasEmpty && rows.getCount() > 0) list.postDelayed(checkDisplay, 1000);
    int reviewed = update.visited() - update.unavailable();
    if (update.done()) {
      String result =
          update.total() == 0
              ? "確認対象の写真はありません"
              : reviewed == 0
                  ? "写真を確認できませんでした"
                  : rows.getCount() == 0
                      ? "候補は見つかりませんでした"
                      : getString(R.string.photo_review_candidates, reviewed, rows.getCount());
      finishScan(result);
    } else {
      if (timing == null) timing = new PhotoReviewTime();
      timing.update(now(), update.visited(), update.total());
      progress.setIndeterminate(false);
      progress.setMax(update.total());
      progress.setProgress(update.visited());
      status.setText(
          getString(
              R.string.photo_review_progress, update.visited(), update.total(), rows.getCount()));
    }
    var hints = new ArrayList<String>();
    if (update.done() && reviewed > 0 && rows.getCount() == 0)
      hints.add(getString(R.string.photo_review_count, reviewed));
    if (update.unavailable() > 0)
      hints.add(getString(R.string.photo_review_unavailable, update.unavailable()));
    if (rows.getCount() > 0) hints.add("タップでプレビューを拡大できます。");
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
        rows.getCount() == 0
            ? "写真は削除されません。"
            : getString(R.string.photo_review_partial, rows.getCount()));
  }

  private void open(Candidate candidate) {
    if (!canDisplay()) return;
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
        candidate,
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
      Candidate candidate,
      int edge,
      BooleanSupplier current,
      java.util.function.Consumer<Bitmap> display) {
    Source input = source;
    int token = displayGeneration;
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
            result =
                edge == CompactPreview.EDGE && !input.current(candidate.photo())
                    ? null
                    : input.read(candidate.photo(), edge);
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
    return switch (candidate.reason()) {
      case BRIGHT -> "明るすぎる";
      case DARK -> "暗すぎる";
      case BLUR -> "ブレ・ピンボケの疑い";
    };
  }

  private final class Rows extends BaseAdapter {
    private final List<Candidate> items = new ArrayList<>();

    void reset() {
      displayGeneration++;
      list.removeCallbacks(checkDisplay);
      items.clear();
      images.getQueue().clear();
      notifyDataSetChanged();
    }

    void add(List<Candidate> batch) {
      if (batch.isEmpty()) return;
      items.addAll(batch);
      notifyDataSetChanged();
    }

    @Override
    public int getCount() {
      return items.size();
    }

    @Override
    public Candidate getItem(int index) {
      return items.get(index);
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
    final TextView reason, name;
    volatile Candidate bound;

    Row() {
      super(PhotoReviewActivity.this);
      setGravity(Gravity.CENTER_VERTICAL);
      setPadding(dp(8), dp(8), dp(10), dp(8));
      setBackground(GalleryUi.shape(getContext(), GalleryUi.PANEL, 16));
      image.setScaleType(ImageView.ScaleType.FIT_CENTER);
      image.setBackgroundColor(0xff000000);
      addView(image, new LinearLayout.LayoutParams(dp(104), dp(86)));
      var labels = column();
      labels.setPadding(dp(12), 0, 0, 0);
      addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
      reason = text(labels, "", 16, GalleryUi.TEXT);
      name = text(labels, "", 13, GalleryUi.MUTED);
      name.setMaxLines(2);
      name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
    }

    void bind(Candidate candidate) {
      if (bound == candidate) return;
      bound = candidate;
      reason.setText(label(candidate));
      name.setText(candidate.photo().name);
      image.setImageDrawable(null);
      read(
          candidate,
          320,
          () -> bound == candidate,
          bitmap -> {
            if (bitmap == null) reason.setText("プレビューを表示できません");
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
    if (dialog != null) dialog.dismiss();
    if (task != null || rows.getCount() > 0) {
      rows.reset();
      finishScan("最新の状態でもう一度確認してください");
    }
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
