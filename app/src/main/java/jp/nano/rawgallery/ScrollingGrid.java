package jp.nano.rawgallery;

import android.content.Context;
import android.database.DataSetObserver;
import android.view.*;
import android.widget.*;

/** A recycled grid of rows with a normal, non-sticky full-width list header. */
final class ScrollingGrid extends ListView {
  private int columns = 1, gap, cellInset, rowGap;
  private AdapterView.OnItemClickListener click;
  private AdapterView.OnItemLongClickListener longClick;
  private java.util.function.IntConsumer doubleClick;
  private boolean touching, scrolling;
  private long confirmAfter;
  private Runnable afterGesture;
  private final Runnable resumeUpdates =
      () -> {
        if (touching || scrolling || afterGesture == null) return;
        Runnable resume = afterGesture;
        afterGesture = null;
        resume.run();
      };

  boolean deferBurstUpdate(Runnable reload) {
    if (!touching && !scrolling && android.os.SystemClock.uptimeMillis() >= confirmAfter)
      return false;
    afterGesture = reload;
    scheduleResume();
    return true;
  }

  private void scheduleResume() {
    if (afterGesture == null) return;
    removeCallbacks(resumeUpdates);
    if (!touching && !scrolling)
      postDelayed(resumeUpdates, Math.max(0, confirmAfter - android.os.SystemClock.uptimeMillis()));
  }

  void scrolling(boolean active) {
    scrolling = active;
    scheduleResume();
  }

  @Override
  public boolean dispatchTouchEvent(MotionEvent event) {
    if (doubleClick != null) {
      int action = event.getActionMasked();
      if (action == MotionEvent.ACTION_DOWN) touching = true;
      if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
        touching = false;
        confirmAfter =
            android.os.SystemClock.uptimeMillis() + ViewConfiguration.getDoubleTapTimeout();
        scheduleResume();
      }
    }
    return super.dispatchTouchEvent(event);
  }

  void onCellDoubleClick(java.util.function.IntConsumer listener) {
    doubleClick = listener;
  }

  // The confirmed single tap calls performClick in the GestureDetector callback.
  @android.annotation.SuppressLint("ClickableViewAccessibility")
  private void bindGestures(View cell, int index) {
    // The ListView sends CANCEL when a drag takes over. Ignore delayed confirmations
    // for detached/recycled cells, keeping keyboard and accessibility clicks immediate.
    cell.setTag(R.id.burst_gesture_item, cells.getItem(index));
    GestureDetector gestures =
        new GestureDetector(
            getContext(),
            new GestureDetector.SimpleOnGestureListener() {
              final Object bound = cells.getItem(index);

              boolean valid() {
                return cell.isAttachedToWindow()
                    && index < cells.getCount()
                    && bound == cell.getTag(R.id.burst_gesture_item)
                    && bound == cells.getItem(index);
              }

              @Override
              public boolean onDown(MotionEvent event) {
                return true;
              }

              @Override
              public boolean onSingleTapConfirmed(MotionEvent event) {
                return valid() && cell.performClick();
              }

              @Override
              public boolean onDoubleTap(MotionEvent event) {
                if (valid()) {
                  cell.performHapticFeedback(
                      HapticFeedbackConstants.CONTEXT_CLICK,
                      HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
                  doubleClick.accept(index);
                }
                return true;
              }

              @Override
              public void onLongPress(MotionEvent event) {
                if (valid()) cell.performLongClick();
              }
            });
    cell.setOnTouchListener(
        (v, event) -> {
          gestures.onTouchEvent(event);
          return true;
        });
    androidx.core.view.ViewCompat.replaceAccessibilityAction(
        cell,
        androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
            .ACTION_LONG_CLICK,
        "複数選択",
        (v, args) -> v.performLongClick());
  }

  private BaseAdapter cells;
  private DataSetObserver observer;

  ScrollingGrid(Context context) {
    super(context);
    setDivider(null);
    setDividerHeight(0);
    setItemsCanFocus(true);
  }

  void setNumColumns(int count) {
    columns = count;
  }

  void setCellInset(int inset) {
    cellInset = inset;
  }

  void setCellRowGap(int spacing) {
    rowGap = spacing;
    setDividerHeight(0);
  }

  void setHorizontalSpacing(int spacing) {
    gap = spacing;
  }

  void setVerticalSpacing(int spacing) {
    setDividerHeight(spacing);
  }

  void onCellClick(AdapterView.OnItemClickListener listener) {
    click = listener;
  }

  void onCellLongClick(AdapterView.OnItemLongClickListener listener) {
    longClick = listener;
  }

  int firstCellPosition() {
    return Math.max(0, getFirstVisiblePosition() - getHeaderViewsCount()) * columns;
  }

  void selectCell(int position) {
    // Position zero includes the header, so returning to the beginning exposes the carousel.
    setSelection(position == 0 ? 0 : position / columns + getHeaderViewsCount());
  }

  void restoreCell(int position, int top, boolean header) {
    setSelectionFromTop(
        header ? 0 : position / columns + getHeaderViewsCount(), top - getListPaddingTop());
  }

  void setCells(BaseAdapter source) {
    if (cells != null && observer != null) cells.unregisterDataSetObserver(observer);
    cells = source;
    BaseAdapter rows =
        new BaseAdapter() {
          public int getCount() {
            return (source.getCount() + columns - 1) / columns;
          }

          public Object getItem(int position) {
            return source.getItem(position * columns);
          }

          public long getItemId(int position) {
            return position;
          }

          public boolean areAllItemsEnabled() {
            return false;
          }

          public boolean isEnabled(int position) {
            return false;
          }

          public View getView(int position, View recycled, ViewGroup parent) {
            LinearLayout row =
                recycled instanceof LinearLayout
                    ? (LinearLayout) recycled
                    : new LinearLayout(getContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(cellInset, 0, cellInset, position + 1 < getCount() ? rowGap : 0);
            for (int column = 0; column < columns; column++) {
              final int index = position * columns + column;
              View previous = column < row.getChildCount() ? row.getChildAt(column) : null;
              View cell =
                  index < source.getCount()
                      ? source.getView(index, previous, row)
                      : new View(getContext());
              if (previous != cell) {
                if (previous != null) row.removeViewAt(column);
                row.addView(cell, column);
              }
              LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
              params.setMarginEnd(column < columns - 1 ? gap : 0);
              cell.setLayoutParams(params);
              cell.setVisibility(index < source.getCount() ? VISIBLE : INVISIBLE);
              cell.setOnClickListener(
                  v -> {
                    if (click != null)
                      click.onItemClick(ScrollingGrid.this, v, index, source.getItemId(index));
                  });
              cell.setOnLongClickListener(
                  v ->
                      longClick != null
                          && longClick.onItemLongClick(
                              ScrollingGrid.this, v, index, source.getItemId(index)));
              if (doubleClick != null && index < source.getCount()) bindGestures(cell, index);
              cell.setHapticFeedbackEnabled(false);
            }
            return row;
          }
        };
    observer =
        new DataSetObserver() {
          public void onChanged() {
            rows.notifyDataSetChanged();
          }

          public void onInvalidated() {
            rows.notifyDataSetInvalidated();
          }
        };
    source.registerDataSetObserver(observer);
    setAdapter(rows);
  }
}
