package jp.nano.rawgallery;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import java.io.Closeable;
import java.io.IOException;
import jp.nano.rawgallery.camera.StagedDestinationProbe;

/** Shows durable external transfer separately from the completed SD intake. */
@SuppressLint("ViewConstructor") // Built by its owning Activity; never inflated from XML.
final class StagedTransferStatusView extends LinearLayout {
  private final Activity activity;
  private final boolean compact;
  private final TextView message, counts;
  private final LinearProgressIndicator progress;
  private final MaterialButton retry, pause, openDetails;
  private Runnable unsubscribe;
  private Closeable permission;
  private int permissionRequest;
  private boolean requestingPermission;
  private String permissionFailure;

  StagedTransferStatusView(Activity activity, boolean compact) {
    super(activity);
    this.activity = activity;
    this.compact = compact;
    setOrientation(VERTICAL);
    setTag(compact ? "staged-transfer-banner" : "staged-transfer-status");
    setPadding(dp(16), dp(12), dp(16), dp(12));
    if (compact) {
      setMinimumHeight(dp(48));
      setGravity(Gravity.CENTER_VERTICAL);
    } else {
      GradientDrawable background = new GradientDrawable();
      background.setColor(GalleryUi.PANEL);
      background.setCornerRadius(dp(20));
      setBackground(background);
      TextView title = text("外部ストレージへの転送", 16, GalleryUi.TEXT);
      title.setTypeface(null, Typeface.BOLD);
      title.setAccessibilityHeading(true);
      addView(title);
    }
    message = text("", 14, GalleryUi.TEXT);
    message.setTag("staged-transfer-message");
    message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    openDetails = MaterialUi.button(activity);
    openDetails.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    openDetails.setTag("staged-transfer-open");
    openDetails.setIconResource(R.drawable.ic_viewer_next);
    openDetails.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_END);
    MaterialUi.outlined(openDetails);
    openDetails.setOnClickListener(
        v -> activity.startActivity(new Intent(activity, PhotoStorageActivity.class)));
    if (compact) addView(openDetails, new LayoutParams(-1, -2));
    else addView(message);
    counts = text("", 13, GalleryUi.MUTED);
    counts.setTag("staged-transfer-counts");
    if (!compact) addView(counts);
    progress = new LinearProgressIndicator(activity);
    progress.setIndeterminate(true);
    progress.setContentDescription("外部ストレージへの転送中");
    if (!compact) addView(progress, new LayoutParams(-1, -2));
    retry = MaterialUi.button(activity);
    retry.setTag("staged-transfer-retry");
    retry.setText("再試行");
    MaterialUi.filled(retry);
    retry.setOnClickListener(v -> retry());
    pause = MaterialUi.button(activity);
    pause.setTag("staged-transfer-pause");
    pause.setText("一時停止");
    pause.setOnClickListener(
        v -> {
          StagedPhotoTransfer.pause(activity);
          renderCurrent();
        });
    if (!compact) {
      // Stack actions so labels and 48dp targets also fit 320dp at enlarged font sizes.
      LayoutParams actions = new LayoutParams(-1, -2);
      actions.topMargin = dp(8);
      addView(retry, actions);
      addView(pause, new LayoutParams(-1, -2));
    }
    renderCurrent();
  }

  @Override
  protected void onAttachedToWindow() {
    super.onAttachedToWindow();
    unsubscribe =
        StagedPhotoTransfer.observe(
            activity,
            () ->
                post(
                    () -> {
                      if (isAttachedToWindow()) renderCurrent();
                    }));
    renderCurrent();
  }

  @Override
  protected void onDetachedFromWindow() {
    if (unsubscribe != null) unsubscribe.run();
    unsubscribe = null;
    ++permissionRequest;
    closePermission();
    requestingPermission = false;
    super.onDetachedFromWindow();
  }

  private StagedTransferState rendered;
  private long renderedTrace;
  private long revision, drawn = -1;

  @Override
  protected void dispatchDraw(android.graphics.Canvas canvas) {
    super.dispatchDraw(canvas);
    if (rendered != null && drawn != revision && isShown()) {
      drawn = revision;
      OperationTimeline.mark(
          renderedTrace,
          compact ? OperationTimeline.Point.BANNER_DRAW : OperationTimeline.Point.DETAILS_DRAW,
          rendered.phase(),
          rendered.pending(),
          rendered.moved());
    }
  }

  private void renderCurrent() {
    var snapshot = StagedPhotoTransfer.presentation();
    render(snapshot.state(), snapshot.trace(), snapshot.revision());
  }

  void render(StagedTransferState state) {
    render(state, 0, revision + 1);
  }

  private void render(StagedTransferState state, long trace, long version) {
    rendered = state;
    renderedTrace = trace;
    revision = version;
    if (!state.showsStatus(compact)) drawn = -1;
    setVisibility(state.showsStatus(compact) ? VISIBLE : GONE);
    if (!state.needsPermission()) permissionFailure = null;
    String current = permissionFailure != null ? permissionFailure : state.message();
    if (!TextUtils.equals(message.getText(), current)) message.setText(current);
    if (compact) {
      if (!TextUtils.equals(openDetails.getText(), current)) openDetails.setText(current);
      String description = StagedTransferState.detailsDescription(current);
      if (!TextUtils.equals(openDetails.getContentDescription(), description))
        openDetails.setContentDescription(description);
      return;
    }
    String count = state.countsLabel();
    if (!TextUtils.equals(counts.getText(), count)) counts.setText(count);
    progress.setVisibility(state.transferring() ? VISIBLE : GONE);
    retry.setVisibility(state.showsRetry() ? VISIBLE : GONE);
    retry.setEnabled(!requestingPermission);
    retry.setText(state.retryLabel(requestingPermission));
    pause.setVisibility(state.showsPause() ? VISIBLE : GONE);
    pause.setEnabled(!requestingPermission);
  }

  private void retry() {
    if (requestingPermission || activity.isFinishing() || activity.isDestroyed()) return;
    permissionFailure = null;
    if (!StagedPhotoTransfer.state(activity).needsPermission()) {
      StagedPhotoTransfer.retry(activity);
      renderCurrent();
      return;
    }
    requestingPermission = true;
    int request = ++permissionRequest;
    renderCurrent();
    try {
      permission =
          StagedDestinationProbe.requestPermission(
              activity,
              granted ->
                  post(
                      () -> {
                        if (request != permissionRequest || !isAttachedToWindow()) return;
                        closePermission();
                        requestingPermission = false;
                        if (granted) StagedPhotoTransfer.retry(activity);
                        else permissionFailure = "USBへのアクセスが許可されていません。";
                        renderCurrent();
                      }));
    } catch (IOException | RuntimeException unavailable) {
      closePermission();
      requestingPermission = false;
      permissionFailure = "USBの許可を確認できませんでした。もう一度お試しください。";
      renderCurrent();
    }
  }

  private void closePermission() {
    Closeable old = permission;
    permission = null;
    if (old != null) {
      try {
        old.close();
      } catch (IOException ignored) {
        // The receiver no longer owns a UI request; a later explicit retry may register again.
      }
    }
  }

  private TextView text(String value, int size, int color) {
    TextView view = new TextView(activity);
    view.setText(value);
    view.setTextSize(size);
    view.setTextColor(color);
    view.setPadding(0, dp(4), 0, dp(4));
    return view;
  }

  private int dp(int value) {
    return Math.round(value * getResources().getDisplayMetrics().density);
  }
}
