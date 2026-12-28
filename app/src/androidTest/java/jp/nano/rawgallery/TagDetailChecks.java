package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.view.*;
import android.widget.*;

final class TagDetailChecks {
  static Button button(View v, String name) {
    if (v instanceof Button
        && (name.equals(((Button) v).getText().toString())
            || name.contentEquals(
                v.getContentDescription() == null ? "" : v.getContentDescription())))
      return (Button) v;
    if (v instanceof ViewGroup)
      for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) {
        Button b = button(((ViewGroup) v).getChildAt(i), name);
        if (b != null) return b;
      }
    return null;
  }

  static void ui(Instrumentation t, Runnable action) {
    Throwable[] error = {null};
    t.runOnMainSync(
        () -> {
          try {
            action.run();
          } catch (Throwable e) {
            error[0] = e;
          }
        });
    if (error[0] != null) throw new AssertionError(error[0]);
  }

  static void require(boolean value, String message) {
    if (!value) throw new AssertionError(message);
  }

  static void inspect(View v) {
    if (v.getVisibility() != View.VISIBLE) return;
    if (v instanceof TextView) {
      TextView text = (TextView) v;
      android.text.Layout layout = text.getLayout();
      if (layout != null) {
        if (layout.getHeight()
            > text.getHeight() - text.getCompoundPaddingTop() - text.getCompoundPaddingBottom())
          android.util.Log.e(
              "LoupeFixtureGeometry",
              "layout="
                  + layout.getHeight()
                  + " view="
                  + text.getHeight()
                  + " measured="
                  + text.getMeasuredHeight()
                  + " paddingTop="
                  + text.getCompoundPaddingTop()
                  + " paddingBottom="
                  + text.getCompoundPaddingBottom()
                  + " lines="
                  + layout.getLineCount()
                  + " textSize="
                  + text.getTextSize()
                  + " lineHeight="
                  + text.getLineHeight());
        require(
            layout.getHeight()
                <= text.getHeight()
                    - text.getCompoundPaddingTop()
                    - text.getCompoundPaddingBottom(),
            "text height: " + text.getText());
        for (int i = 0; i < layout.getLineCount(); i++) {
          require(layout.getEllipsisCount(i) == 0, "ellipsis: " + text.getText());
          int available =
              text.getWidth() - text.getCompoundPaddingLeft() - text.getCompoundPaddingRight();
          require(
              layout.getLineLeft(i) >= -1 && layout.getLineRight(i) <= available + 1,
              "text width: " + text.getText());
        }
      }
    }
    if (v instanceof Button)
      require(
          v.getHeight() >= Math.round(48 * v.getResources().getDisplayMetrics().density),
          "touch height");
    if (v instanceof ViewGroup)
      for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++)
        inspect(((ViewGroup) v).getChildAt(i));
  }
}
