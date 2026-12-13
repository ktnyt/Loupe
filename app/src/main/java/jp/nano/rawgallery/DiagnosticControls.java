package jp.nano.rawgallery;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.widget.NestedScrollView;
import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;
import com.google.android.material.R;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.io.IOException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

final class DiagnosticControls {
  // The user's operations finish in order even if DashboardActivity is recreated.
  private static final Executor WORKER = Executors.newSingleThreadExecutor();
  // Displayed only in this app process. Never store destination names in diagnostic records.
  private static String lastDestination;
  private static String lastFailure;
  private final AppCompatActivity activity;
  private final ActivityResultLauncher<Intent> picker;

  DiagnosticControls(AppCompatActivity activity) {
    this.activity = activity;
    picker =
        activity.registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), this::onFolder);
  }

  public static final class ExportState extends ViewModel {
    private DiagnosticExport.Prepared pending;
    private boolean exporting;

    public ExportState() {}
  }

  private ExportState state() {
    return new ViewModelProvider(activity).get(ExportState.class);
  }

  void show() {
    DiagnosticLog.Recorder displayedRecorder = DiagnosticLog.currentRecorder();
    boolean recording = displayedRecorder != null;
    String message =
        recording
            ? "詳細記録はオンです。不具合が起きたら、ZIPを保存してください。"
            : "詳細記録はオフです。クラッシュや直近の操作、接続の概要は自動で残ります。不具合が起きたら、ZIPを保存してください。";
    if (lastFailure != null) message += "\n\n" + lastFailure;
    if (lastDestination != null) message += "\n\n直近の保存先\n" + lastDestination;
    MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(activity).setTitle("診断記録");
    Context context = builder.getContext();
    LinearLayout panel = new LinearLayout(context);
    panel.setOrientation(LinearLayout.VERTICAL);

    TextView body = new TextView(context);
    body.setTextAppearance(R.style.TextAppearance_Material3_BodyLarge);
    body.setTextColor(MaterialColors.getColor(body, R.attr.colorOnSurfaceVariant));
    body.setText(message);
    int gutter = dp(context, 24);
    body.setPadding(gutter, dp(context, 16), gutter, dp(context, 12));

    NestedScrollView scroll = new NestedScrollView(context);
    scroll.addView(body, new NestedScrollView.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
    // The body can shrink and scroll, leaving the full height for the actions.
    panel.addView(scroll, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1));

    LinearLayout actions =
        new LinearLayout(context) {
          @Override
          protected void onMeasure(int widthSpec, int heightSpec) {
            int inlineWidth = getPaddingLeft() + getPaddingRight();
            int natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
            for (int i = 0; i < getChildCount(); i++) {
              View child = getChildAt(i);
              child.measure(natural, natural);
              inlineWidth += child.getMeasuredWidth();
            }
            setOrientation(inlineWidth > MeasureSpec.getSize(widthSpec) ? VERTICAL : HORIZONTAL);
            super.onMeasure(widthSpec, heightSpec);
          }
        };
    int inset = dp(context, 16);
    actions.setPadding(inset, 0, inset, dp(context, 12));
    actions.setGravity(Gravity.END);
    panel.addView(actions, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

    AlertDialog dialog = builder.setView(panel).create();
    addAction(
        actions,
        recording ? "記録を止める" : "記録を始める",
        () -> {
          dialog.dismiss();
          changeRecording(displayedRecorder);
        });
    addAction(actions, "閉じる", dialog::dismiss);
    addAction(
        actions,
        "ZIPを保存",
        () -> {
          dialog.dismiss();
          chooseLocation();
        });
    dialog.show();
  }

  private static void addAction(LinearLayout actions, String label, Runnable action) {
    var button = MaterialUi.button(actions.getContext());
    button.setText(label);
    button.setOnClickListener(view -> action.run());
    actions.addView(button, new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
  }

  private static int dp(Context context, int value) {
    return Math.round(context.getResources().getDisplayMetrics().density * value);
  }

  private void changeRecording(DiagnosticLog.Recorder displayedRecorder) {
    Context app = activity.getApplicationContext();
    WORKER.execute(
        () -> {
          boolean enabled = displayedRecorder == null;
          boolean saved =
              enabled
                  ? DiagnosticLog.startRecording(app)
                  : DiagnosticLog.stopRecording(app, displayedRecorder);
          feedback(
              saved
                  ? (enabled ? "診断の記録を開始しました" : "診断の記録を停止しました")
                  : (enabled ? "診断の記録を開始できませんでした" : "診断の停止処理を完了できませんでした"));
        });
  }

  private void chooseLocation() {
    if (state().exporting) return;
    new MaterialAlertDialogBuilder(activity)
        .setTitle("診断ZIPの保存先")
        .setItems(
            new String[] {"ダウンロード", "別のフォルダを選ぶ"}, (dialog, which) -> prepareArchive(which == 1))
        .setNegativeButton("キャンセル", null)
        .show();
  }

  private void prepareArchive(boolean selectFolder) {
    ExportState export = state();
    if (export.exporting) return;
    export.exporting = true;
    Context app = activity.getApplicationContext();
    WORKER.execute(
        () -> {
          DiagnosticExport.Prepared archive;
          try {
            archive = DiagnosticExport.prepare(app);
          } catch (IOException | SecurityException error) {
            exportFailed(export, "診断記録を読み込めませんでした");
            return;
          }
          if (archive.isEmpty()) {
            exportFailed(export, "保存できる診断記録がありません");
          } else if (selectFolder) {
            activity.runOnUiThread(() -> openFolderPicker(export, archive));
          } else {
            save(export, app, null, archive);
          }
        });
  }

  private void openFolderPicker(ExportState export, DiagnosticExport.Prepared archive) {
    if (activity.isDestroyed() || activity.isFinishing()) {
      exportFailed(export, "保存先を選び直してください");
      return;
    }
    try {
      Intent target = DiagnosticDestination.folderPicker(activity);
      if (target != null) {
        export.pending = archive;
        picker.launch(target);
        return;
      }
    } catch (ActivityNotFoundException | SecurityException unavailable) {
      // The resolved system activity may no longer be available when Android launches it.
    }
    offerDownloads(export, archive);
  }

  private void offerDownloads(ExportState export, DiagnosticExport.Prepared archive) {
    export.pending = null;
    export.exporting = false;
    lastFailure = "フォルダの選択画面を開けませんでした";
    new MaterialAlertDialogBuilder(activity)
        .setTitle("診断ZIPの保存先")
        .setMessage(lastFailure + "。")
        .setPositiveButton(
            "ダウンロードに保存",
            (dialog, which) -> {
              if (export.exporting) return;
              export.exporting = true;
              Context app = activity.getApplicationContext();
              WORKER.execute(() -> save(export, app, null, archive));
            })
        .setNegativeButton("キャンセル", null)
        .show();
  }

  private void onFolder(ActivityResult result) {
    ExportState export = state();
    DiagnosticExport.Prepared selected = export.pending;
    export.pending = null;
    Uri uri =
        result.getResultCode() == Activity.RESULT_OK && result.getData() != null
            ? result.getData().getData()
            : null;
    if (uri == null) {
      export.exporting = false;
      return;
    }
    if (selected == null) {
      exportFailed(export, "診断記録を保存し直してください");
      return;
    }
    Context app = activity.getApplicationContext();
    WORKER.execute(() -> save(export, app, uri, selected));
  }

  private void save(
      ExportState export, Context app, Uri folder, DiagnosticExport.Prepared prepared) {
    try {
      byte[] archive = prepared.bytesForSave(app);
      if (archive.length == 0) {
        exportFailed(export, "保存できる診断記録がありません");
        return;
      }
      String location =
          folder == null
              ? DiagnosticDestination.downloads(app, archive)
              : DiagnosticDestination.folder(app, folder, archive);
      activity.runOnUiThread(
          () -> {
            lastDestination = location;
            lastFailure = null;
            export.exporting = false;
            if (activity
                    .getLifecycle()
                    .getCurrentState()
                    .isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                && !activity.isFinishing()) {
              new MaterialAlertDialogBuilder(activity)
                  .setTitle("診断ZIPを保存しました")
                  .setMessage(location)
                  .setPositiveButton("閉じる", null)
                  .show();
            } else {
              feedback("診断ZIPを保存しました");
            }
          });
    } catch (DiagnosticDestination.CleanupFailed error) {
      exportFailed(export, "保存できませんでした。保存先に一時ファイルが残った可能性があります");
    } catch (IOException | RuntimeException error) {
      exportFailed(export, "診断記録を保存できませんでした");
    }
  }

  private void exportFailed(ExportState export, String message) {
    activity.runOnUiThread(
        () -> {
          lastFailure = message;
          export.exporting = false;
          feedback(message);
        });
  }

  private void feedback(String message) {
    Context app = activity.getApplicationContext();
    activity.runOnUiThread(() -> Toast.makeText(app, message, Toast.LENGTH_SHORT).show());
  }
}
