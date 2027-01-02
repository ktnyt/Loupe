package jp.nano.rawgallery;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.*;
import android.view.*;
import android.widget.*;
import java.io.IOException;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Keep Android's checkable row and read only the visible thumbnails off the UI thread. */
final class E2SpaceRows extends ArrayAdapter<String> {
  interface Image {
    Bitmap read(int index, BooleanSupplier stopped) throws IOException;
  }

  private final DiagnosticExecutor worker;
  private final BooleanSupplier stopped;
  private final Image image;
  private final int edge;

  E2SpaceRows(
      Context context,
      List<String> names,
      boolean selectable,
      DiagnosticExecutor worker,
      BooleanSupplier stopped,
      Image image) {
    super(
        context,
        selectable
            ? android.R.layout.simple_list_item_multiple_choice
            : android.R.layout.simple_list_item_1,
        names);
    this.worker = worker;
    this.stopped = stopped;
    this.image = image;
    edge = GalleryUi.dp(context, 76);
  }

  private static final class Binding {
    final int index;
    volatile boolean detached;
    boolean missing;
    BooleanSupplier dequeue;

    Binding(int index) {
      this.index = index;
    }
  }

  @Override
  public View getView(int index, View recycled, ViewGroup parent) {
    TextView row = (TextView) super.getView(index, recycled, parent);
    if (row.getTag() instanceof Binding old) {
      if (old.index == index) {
        if (old.missing)
          row.setText(getContext().getString(R.string.e2_space_no_preview, getItem(index)));
        return row;
      }
      old.detached = true;
      old.dequeue.getAsBoolean();
    } else {
      int gap = GalleryUi.dp(getContext(), 8);
      row.setTextSize(14);
      row.setSingleLine(false);
      row.setPaddingRelative(0, gap, gap, gap);
      row.setCompoundDrawablePadding(gap);
      row.setLayoutParams(new AbsListView.LayoutParams(-1, -2));
    }
    var binding = new Binding(index);
    row.setTag(binding);
    setImage(row, new ColorDrawable(GalleryUi.PANEL));
    BooleanSupplier stale = () -> binding.detached || stopped.getAsBoolean();
    binding.dequeue =
        worker.executeRemovable(
            () -> {
              if (stale.getAsBoolean()) return;
              Bitmap bitmap;
              try {
                bitmap = image.read(index, stale);
              } catch (IOException | RuntimeException unavailable) {
                bitmap = null;
              }
              Bitmap ready = bitmap;
              row.post(
                  () -> {
                    if (stale.getAsBoolean() || row.getTag() != binding) {
                      if (ready != null) ready.recycle();
                      return;
                    }
                    if (ready == null) {
                      binding.missing = true;
                      row.setText(
                          getContext().getString(R.string.e2_space_no_preview, getItem(index)));
                      return;
                    }
                    int longest = Math.max(ready.getWidth(), ready.getHeight());
                    int x = (edge - edge * ready.getWidth() / longest) / 2;
                    int y = (edge - edge * ready.getHeight() / longest) / 2;
                    setImage(
                        row,
                        new InsetDrawable(
                            new BitmapDrawable(row.getResources(), ready), x, y, x, y));
                  });
            });
    return row;
  }

  private void setImage(TextView row, Drawable drawable) {
    drawable.setBounds(0, 0, edge, edge);
    row.setCompoundDrawablesRelative(drawable, null, null, null);
  }
}
