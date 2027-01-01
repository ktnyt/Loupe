package jp.nano.rawgallery;

import android.os.Bundle;
import android.text.format.Formatter;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AlertDialog;
import java.util.*;
import java.util.concurrent.Future;

/** Foreground only. Leaving the screen invalidates the confirmation and stops new removals. */
public final class E2SpaceActivity extends DiagnosticActivity {
  private final DiagnosticExecutor worker = new DiagnosticExecutor("E2Space", 1);
  private LinearLayout actions;
  private TextView status, detail;
  private ListView list;
  private volatile int generation;
  private Future<?> task;
  private AlertDialog dialog;
  private boolean started;

  @Override
  public void onCreate(Bundle saved) {
    super.onCreate(saved);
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
    var title = text(root, 22, GalleryUi.TEXT);
    title.setText("外部ストレージの容量を解放");
    title.setAccessibilityHeading(true);
    status = text(root, 17, GalleryUi.ACCENT);
    status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    detail = text(root, 14, GalleryUi.MUTED);
    list = new ListView(this);
    list.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
    root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
    actions = column();
    root.addView(actions);
    setContentView(root);
  }

  @Override
  protected void onStart() {
    super.onStart();
    if (!started) {
      started = true;
      load();
    } else reset("画面を離れたため中止しました。", "");
  }

  @Override
  protected void onStop() {
    cancel();
    super.onStop();
  }

  @Override
  protected void onDestroy() {
    worker.shutdownNow();
    super.onDestroy();
  }

  private void cancel() {
    generation++;
    if (dialog != null) dialog.dismiss();
    if (task != null) task.cancel(true);
    task = null;
  }

  private void reset(String title, String more) {
    cancel();
    list.clearChoices();
    list.setAdapter(null);
    status.setText(title);
    detail.setText(more);
    actions.removeAllViews();
    button(
        "クラウド同期の状況", () -> startActivity(new android.content.Intent(this, E2SyncActivity.class)));
    button("もう一度確認", this::load);
  }

  private void load() {
    var work = new E2Space(this);
    run(
        work,
        "保存先の写真と保管記録を確認中",
        token -> {
          var items = work.list(() -> token != generation);
          post(token, () -> showList(work, items));
        });
  }

  void showList(E2Space work, List<E2Space.Item> items) {
    if (items.isEmpty()) {
      reset(
          "解放の候補はありません",
          "保存期間（" + work.days + "日）を過ぎた写真のうち、保管記録が一致するものが対象です。セレクト済み・共有済み・転送中の写真は残します。");
      return;
    }
    actions.removeAllViews();
    detail.setText(getString(R.string.e2_space_days, work.days));
    list.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
    var names = new ArrayList<String>();
    for (var item : items) {
      var photo = item.gallery();
      names.add(
          android.text.format.DateFormat.format("yyyy/M/d", item.date())
              + "　"
              + size(photo.size)
              + "\n"
              + photo.name);
    }
    list.clearChoices();
    list.setAdapter(
        new ArrayAdapter<>(this, android.R.layout.simple_list_item_multiple_choice, names));
    class Selection implements Runnable {
      public void run() {
        var selected = new ArrayList<E2Space.Item>();
        long bytes = 0;
        var choices = list.getCheckedItemPositions();
        for (int i = 0; i < choices.size(); i++)
          if (choices.valueAt(i)) {
            var item = items.get(choices.keyAt(i));
            selected.add(item);
            bytes += item.gallery().size;
          }
        status.setText(
            getString(R.string.e2_space_selected, items.size(), selected.size(), size(bytes)));
        actions.removeAllViews();
        if (selected.isEmpty())
          button(
              "古い順に" + Math.min(E2Space.LIMIT, items.size()) + "枚選ぶ",
              () -> {
                for (int i = 0; i < Math.min(E2Space.LIMIT, items.size()); i++)
                  list.setItemChecked(i, true);
                run();
              });
        else button("選んだ写真を照合", () -> verify(work, selected));
      }
    }
    var update = new Selection();
    list.setOnItemClickListener(
        (parent, v, index, id) -> {
          if (list.getCheckedItemCount() > E2Space.LIMIT) {
            list.setItemChecked(index, false);
            Toast.makeText(this, "一度に照合できるのは" + E2Space.LIMIT + "枚までです", Toast.LENGTH_SHORT).show();
          }
          update.run();
        });
    update.run();
  }

  private void verify(E2Space work, List<E2Space.Item> selected) {
    run(
        work,
        "IDrive e2の復元一覧を確認中",
        token -> {
          var verified =
              work.verify(
                  selected,
                  () -> generation != token,
                  message -> post(token, () -> status.setText(message)));
          post(token, () -> showVerified(work, verified, selected.size()));
        });
  }

  void showVerified(E2Space work, List<PhotoRepository.Photo> verified, int requested) {
    if (verified.isEmpty()) {
      reset("解放できる写真はありません", "復元一覧と保管記録が一致しない写真や、最近復元した写真は残します。");
      return;
    }
    long bytes = 0;
    var names = new ArrayList<String>();
    for (var photo : verified) {
      names.add(photo.name + "\n" + photo.albumFolder());
      bytes += photo.size;
    }
    String amount = verified.size() + "枚 · " + size(bytes);
    status.setText(getString(R.string.e2_space_amount, amount));
    detail.setText(getString(R.string.e2_space_ready, requested - verified.size()));
    list.setOnItemClickListener(null);
    list.setChoiceMode(ListView.CHOICE_MODE_NONE);
    list.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, names));
    actions.removeAllViews();
    button("選び直す", this::load);
    button("解放の確認へ", () -> confirm(work, amount));
  }

  void confirm(E2Space work, String amount) {
    dialog =
        new GalleryUi.Sheet(this)
            .setTitle("外部ストレージから原本を削除しますか？")
            .setMessage(
                PhotoStorage.label(this, work.volume)
                    + "　"
                    + amount
                    + "\nIDrive e2（"
                    + work.bucket
                    + "）に原本を残し、端末にプレビューを残します。")
            .setNegativeButton("キャンセル", null)
            .setPositiveButton(
                "原本を削除",
                (d, i) ->
                    run(
                        work,
                        "復元一覧を再確認中",
                        token -> {
                          work.release(
                              () -> token != generation,
                              message -> post(token, () -> status.setText(message)));
                          post(token, () -> reset("容量を解放しました", result(work)));
                        }))
            .show();
  }

  private String result(E2Space work) {
    return "解放済み　" + work.removed + "枚 · " + size(work.freed);
  }

  private interface Step {
    void run(int token) throws Exception;
  }

  private void run(E2Space work, String message, Step step) {
    int token = ++generation;
    list.clearChoices();
    list.setAdapter(null);
    list.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
    status.setText(message);
    detail.setText("画面を離れると中止します。すでに解放した写真はクラウドに残ります。");
    actions.removeAllViews();
    button(
        "中止",
        () -> {
          actions.removeAllViews();
          status.setText("中止しています");
          generation++;
          if (task != null) task.cancel(true);
          int stopped = generation;
          worker.execute(() -> post(stopped, () -> reset("中止しました", result(work))));
        });
    task =
        worker.submit(
            () -> {
              try {
                step.run(token);
              } catch (Exception error) {
                DiagnosticLog.exception("e2_space.check", "stopped", error);
                String reason =
                    error instanceof E2Space.Problem || error instanceof PhotoReviewSource.Problem
                        ? error.getMessage()
                        : E2Archive.isLowSpace(error)
                            ? E2Archive.LOW_SPACE_MESSAGE
                            : "通信、保存先の接続、復元一覧と原本の一致を確認できません。クラウド同期の状況を確認してください。";
                post(token, () -> reset(reason, result(work)));
              }
            });
  }

  private void post(int token, Runnable ui) {
    runOnUiThread(
        () -> {
          if (generation == token) ui.run();
        });
  }

  private String size(long bytes) {
    return Formatter.formatFileSize(this, bytes);
  }

  private int dp(int value) {
    return GalleryUi.dp(this, value);
  }

  private void button(String name, Runnable action) {
    var button = GalleryUi.button(this, name, action);
    button.setMinimumHeight(dp(48));
    actions.addView(button, new LinearLayout.LayoutParams(-1, -2));
  }

  private LinearLayout column() {
    var column = new LinearLayout(this);
    column.setOrientation(LinearLayout.VERTICAL);
    return column;
  }

  private TextView text(LinearLayout root, int sp, int color) {
    var text = new TextView(this);
    text.setTextColor(color);
    text.setTextSize(sp);
    text.setPadding(0, 0, 0, dp(10));
    root.addView(text);
    return text;
  }
}
