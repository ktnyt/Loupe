package jp.nano.rawgallery;

import android.os.Bundle;
import android.text.format.Formatter;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AlertDialog;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.Future;

/** Foreground only. Leaving the screen invalidates the confirmation and stops new removals. */
public final class E2SpaceActivity extends DiagnosticActivity {
  private final DiagnosticExecutor worker = new DiagnosticExecutor("E2Space", 1);
  private final DiagnosticExecutor thumbnails = new DiagnosticExecutor("E2SpacePreview", 1);
  private LinearLayout actions;
  private TextView heading, status, detail;
  private boolean byCaptureDay;
  private String dateLabel = "";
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
    heading = text(root, 22, GalleryUi.TEXT);
    heading.setAccessibilityHeading(true);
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
    thumbnails.shutdownNow();
    worker.shutdownNow();
    super.onDestroy();
  }

  private void cancel() {
    generation++;
    if (dialog != null) dialog.dismiss();
    if (task != null) task.cancel(true);
    task = null;
  }

  private void message(String title, String more) {
    cancel();
    list.setOnItemClickListener(null);
    list.clearChoices();
    list.setAdapter(null);
    status.setText(title);
    detail.setText(more);
    actions.removeAllViews();
  }

  private void reset(String title, String more) {
    message(title, more);
    button(
        "クラウド同期の状況", () -> startActivity(new android.content.Intent(this, E2SyncActivity.class)));
    button("もう一度確認", this::load);
  }

  private void switchMode() {
    button(
        byCaptureDay ? "通常の候補に戻る" : "最も古い撮影日から確認",
        () -> {
          byCaptureDay = !byCaptureDay;
          load();
        });
  }

  private void load() {
    dateLabel = "";
    heading.setText(byCaptureDay ? "最も古い撮影日から確認" : "外部ストレージの容量を解放");
    var work = new E2Space(this, byCaptureDay);
    run(
        work,
        "保存先の写真と保管記録を確認中",
        token -> {
          var items = work.list(() -> token != generation);
          post(token, () -> showList(work, items));
        });
  }

  void showList(E2Space work, List<E2Space.Item> items) {
    byCaptureDay = work.byCaptureDay;
    dateLabel =
        byCaptureDay && !items.isEmpty()
            ? DateTimeFormatter.ofPattern("uuuu/MM/dd 撮影", Locale.JAPAN)
                .format(E2Space.day(items.get(0).date(), work.zone))
            : "";
    heading.setText(
        byCaptureDay ? (dateLabel.isEmpty() ? "最も古い撮影日から確認" : dateLabel) : "外部ストレージの容量を解放");
    if (items.isEmpty()) {
      if (byCaptureDay) {
        message("解放の候補はありません", getString(R.string.e2_space_day_empty, work.days));
        button("もう一度確認", this::load);
      } else {
        reset("解放の候補はありません", getString(R.string.e2_space_normal_empty, work.days));
      }
      switchMode();
      return;
    }
    actions.removeAllViews();
    detail.setText(
        getString(byCaptureDay ? R.string.e2_space_day : R.string.e2_space_days, work.days));
    list.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
    var names = new ArrayList<String>();
    var seen = new HashSet<String>();
    var repeated = new HashSet<String>();
    for (var item : items) {
      if (!seen.add(item.gallery().name)) repeated.add(item.gallery().name);
    }
    for (var item : items) {
      var photo = item.gallery();
      names.add(
          (byCaptureDay ? "" : android.text.format.DateFormat.format("yyyy/M/d", item.date()) + "　")
              + size(photo.size)
              + "\n"
              + photo.name
              + (repeated.contains(photo.name) ? "\n" + photo.albumFolder() : ""));
    }
    list.clearChoices();
    int token = generation;
    var repo = new PhotoRepository(this);
    list.setAdapter(
        new E2SpaceRows(
            this,
            names,
            true,
            thumbnails,
            () -> generation != token,
            (index, stopped) ->
                repo.thumbnailForDisplay(items.get(index).gallery(), 256, stopped)));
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
        if (selected.isEmpty()) {
          switchMode();
          button(
              "古い順に" + Math.min(E2Space.LIMIT, items.size()) + "枚選ぶ",
              () -> {
                for (int i = 0; i < Math.min(E2Space.LIMIT, items.size()); i++)
                  list.setItemChecked(i, true);
                run();
              });
        } else button("選んだ写真を照合", () -> verify(work, selected));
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
          var omitted = new ArrayList<PhotoRepository.Photo>();
          for (var item : selected)
            if (verified.stream().noneMatch(row -> row.photo() == item.gallery()))
              omitted.add(item.gallery());
          post(token, () -> showVerified(work, verified, omitted));
        });
  }

  void showVerified(
      E2Space work, List<E2Space.Verified> verified, List<PhotoRepository.Photo> omitted) {
    if (verified.isEmpty()) {
      reset("解放できる写真はありません", "復元一覧と保管記録が一致しない写真や、最近復元した写真は残します。");
      showOmitted(omitted);
      return;
    }
    long bytes = 0;
    var names = new ArrayList<String>();
    for (var entry : verified) {
      var photo = entry.photo();
      names.add(photo.name + "\n" + photo.albumFolder());
      bytes += photo.size;
    }
    String amount = verified.size() + "枚 · " + size(bytes);
    status.setText(getString(R.string.e2_space_amount, amount));
    detail.setText(
        omitted.isEmpty()
            ? getString(R.string.e2_space_all_match, verified.size())
            : getString(R.string.e2_space_ready, omitted.size()));
    list.setOnItemClickListener(null);
    list.setChoiceMode(ListView.CHOICE_MODE_NONE);
    int token = generation;
    list.setAdapter(
        new E2SpaceRows(
            this,
            names,
            false,
            thumbnails,
            () -> generation != token,
            (index, stopped) -> {
              byte[] image = verified.get(index).preview();
              return android.graphics.BitmapFactory.decodeByteArray(image, 0, image.length);
            }));
    actions.removeAllViews();
    showOmitted(omitted);
    button("選び直す", this::load);
    button("解放の確認へ", () -> confirm(work, amount));
  }

  private void showOmitted(List<PhotoRepository.Photo> omitted) {
    if (!omitted.isEmpty()) {
      button(
          "対象外の写真を確認",
          () -> {
            var entries = new ArrayList<String>();
            for (var photo : omitted) entries.add(photo.name + "\n" + photo.albumFolder());
            dialog =
                new GalleryUi.Sheet(this)
                    .setOnDismissListener(this::dialogClosed)
                    .setTitle("解放せずに残す写真")
                    .setMessage(String.join("\n\n", entries))
                    .setPositiveButton("閉じる", null)
                    .show();
          });
    }
  }

  private void dialogClosed(android.content.DialogInterface closed) {
    // The positive action owns the previous batch until the dialog is released.
    if (dialog == closed) dialog = null;
  }

  void confirm(E2Space work, String amount) {
    dialog =
        new GalleryUi.Sheet(this)
            .setOnDismissListener(this::dialogClosed)
            .setTitle("外部ストレージから原本を削除しますか？")
            .setMessage(
                (work.byCaptureDay ? dateLabel + "\n" : "")
                    + PhotoStorage.label(this, work.volume)
                    + "　"
                    + amount
                    + "\nIDrive e2（"
                    + work.bucket
                    + "）に原本を残し、端末にプレビューを残します。"
                    + (work.byCaptureDay ? "\n拡大・編集・共有には通信が必要です。" : ""))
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
                          post(token, () -> complete(work));
                        }))
            .show();
  }

  void complete(E2Space work) {
    if (!work.byCaptureDay) {
      reset("容量を解放しました", result(work));
      return;
    }
    message("容量を解放しました", result(work));
    switchMode();
    button("次の候補を確認", this::load);
  }

  private String result(E2Space work) {
    return "解放済み　" + work.removed + "枚 · " + size(work.freed);
  }

  private interface Step {
    void run(int token) throws Exception;
  }

  private void run(E2Space work, String message, Step step) {
    int token = ++generation;
    list.setOnItemClickListener(null);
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
