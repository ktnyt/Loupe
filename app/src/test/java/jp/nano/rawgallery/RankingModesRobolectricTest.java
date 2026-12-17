package jp.nano.rawgallery;

import android.app.Application;
import android.content.Context;
import android.content.res.Configuration;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class, qualifiers = "ja-rJP-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class RankingModesRobolectricTest {
  @Test
  public void layouts() {
    int count = 0;
    for (int width : new int[] {320, 400, 640, 800})
      for (float scale : new float[] {1f, 1.3f})
        for (boolean best : new boolean[] {true, false}) {
          verify(width, scale, best);
          count++;
        }
    if (count != 16) throw new AssertionError("missing cases");
    System.out.println("PASS layouts=" + count);
  }

  private static void verify(int width, float scale, boolean best) {
    Context app = RuntimeEnvironment.getApplication();
    Configuration cfg = new Configuration(app.getResources().getConfiguration());
    cfg.orientation =
        width >= 640 ? Configuration.ORIENTATION_LANDSCAPE : Configuration.ORIENTATION_PORTRAIT;
    cfg.screenWidthDp = width;
    cfg.screenHeightDp = width >= 640 ? 400 : 800;
    cfg.fontScale = scale;
    Context c = new ContextThemeWrapper(app.createConfigurationContext(cfg), R.style.AppTheme);
    Configuration actual = c.getResources().getConfiguration();
    if (actual.orientation != cfg.orientation
        || actual.screenWidthDp != width
        || actual.fontScale != scale
        || actual.densityDpi != 420) throw new AssertionError(actual);
    int[] clicks = {0};
    LinearLayout modes = RankingModes.create(c, best, () -> clicks[0]++, () -> clicks[0]++);
    modes.measure(
        View.MeasureSpec.makeMeasureSpec(GalleryUi.dp(c, width), View.MeasureSpec.EXACTLY),
        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
    modes.layout(0, 0, modes.getMeasuredWidth(), modes.getMeasuredHeight());
    if (modes.getHeight() <= 0) throw new AssertionError("empty layout");
    LinearLayout panel = (LinearLayout) modes.getChildAt(0);
    if (panel.getImportantForAccessibility() != View.IMPORTANT_FOR_ACCESSIBILITY_YES
        || !"ソート方式".contentEquals(panel.getContentDescription()))
      throw new AssertionError("group semantics");
    for (int i = 0; i < 2; i++) {
      Button b = (Button) panel.getChildAt(i);
      check(b);
      if (b.isSelected() != (i == 0 ? best : !best)) throw new AssertionError("selection");
      AccessibilityNodeInfo info = b.createAccessibilityNodeInfo();
      if (!info.isCheckable()
          || info.isChecked() != b.isSelected()
          || !RadioButton.class.getName().contentEquals(info.getClassName()))
        throw new AssertionError("radio semantics");
      if (!b.getContentDescription().toString().contains(i == 0 ? "同率2位" : "同じ順位も選べる"))
        throw new AssertionError("meaning missing");
      int diagram = b.getCompoundDrawables()[3].getBounds().width();
      if (diagram > b.getWidth() - b.getPaddingLeft() - b.getPaddingRight())
        throw new AssertionError("diagram clipped");
      b.performClick();
      if (b.isSelected() != (i == 0 ? best : !best))
        throw new AssertionError("optimistic selection");
    }
    if (clicks[0] != 2) throw new AssertionError("callbacks");
  }

  static void check(Button b) {
    if (b.getLayout().getLineCount() != 1) throw new AssertionError("wrap: " + b.getText());
    checkFit(b);
  }

  static void checkFit(Button b) {
    int available = b.getWidth() - b.getCompoundPaddingLeft() - b.getCompoundPaddingRight();
    for (int line = 0; line < b.getLayout().getLineCount(); line++)
      if (b.getLayout().getEllipsisCount(line) != 0
          || b.getLayout().getLineWidth(line) > available + 1)
        throw new AssertionError("clip: " + b.getText());
    if (b.getLayout().getHeight() + b.getCompoundPaddingTop() + b.getCompoundPaddingBottom()
        > b.getHeight()) throw new AssertionError("height clip");
    if (b.getWidth() < GalleryUi.dp(b.getContext(), 48)
        || b.getHeight() < GalleryUi.dp(b.getContext(), 64)) throw new AssertionError("touch size");
  }
}
