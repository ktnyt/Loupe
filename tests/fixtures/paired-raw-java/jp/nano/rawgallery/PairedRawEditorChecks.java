package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.TextView;
import androidx.appcompat.app.AlertDialog;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/** Checks one synthetic CFA DNG and its real editor export in either installed app. */
final class PairedRawEditorChecks implements AutoCloseable {
  private static final String INPUT_SHA =
      "4023becedf958580cc4a9a6f1118ea66cbd34c9ded887ea8fb893a033717bee1";
  private static final Uri IMAGES =
      MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
  private static final int EDGE = 64;
  private static final float EXPOSURE = 1.0f;
  private final Instrumentation test;
  private final Context context;
  private final Map<Long, Integer> baseline;
  private final Set<String> cacheBaseline;
  private RawEditActivity activity;
  private boolean saving;

  PairedRawEditorChecks(Instrumentation test) {
    this.test = test;
    context = test.getTargetContext();
    require(
        MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(PhotoStorage.selected(context)),
        "paired RAW uses primary output volume");
    baseline = outputs();
    cacheBaseline = editorCaches();
  }

  static void require(boolean ok, String why) {
    if (!ok) throw new AssertionError(why);
  }

  static byte[] source(Instrumentation test) throws Exception {
    byte[] data = read(test.getContext().getAssets().open("paired-raw.dng"));
    verifySource(data);
    return data;
  }

  static void verifySource(byte[] data) throws Exception {
    require(
        data.length == 8374 && INPUT_SHA.equals(sha(data)), "paired RAW source identity differs");
  }

  static byte[] read(InputStream stream) throws Exception {
    require(stream != null, "paired RAW input stream missing");
    try (InputStream in = stream;
        ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      byte[] block = new byte[8192];
      int count;
      while ((count = in.read(block)) != -1) {
        require(out.size() + count <= 1024 * 1024, "paired RAW fixture exceeds byte bound");
        out.write(block, 0, count);
      }
      return out.toByteArray();
    }
  }

  private static String sha(byte[] data) throws Exception {
    StringBuilder result = new StringBuilder(64);
    for (byte value : MessageDigest.getInstance("SHA-256").digest(data)) {
      result.append(Character.forDigit((value >>> 4) & 15, 16));
      result.append(Character.forDigit(value & 15, 16));
    }
    return result.toString();
  }

  void attach(RawEditActivity opened) {
    activity = opened;
  }

  private boolean ui(BooleanSupplier predicate) {
    boolean[] result = {false};
    test.runOnMainSync(() -> result[0] = predicate.getAsBoolean());
    return result[0];
  }

  private static void await(BooleanSupplier predicate, String why) throws Exception {
    long until = SystemClock.uptimeMillis() + 20000;
    do {
      if (predicate.getAsBoolean()) return;
      Thread.sleep(25);
    } while (SystemClock.uptimeMillis() < until);
    throw new AssertionError(why);
  }

  private static <T> T field(Object owner, String name, Class<T> type) {
    try {
      Field member = owner.getClass().getDeclaredField(name);
      member.setAccessible(true);
      return type.cast(member.get(owner));
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError("paired RAW state observation unavailable", failure);
    }
  }

  private static Button button(View view, String label) {
    if (view instanceof Button selected && label.contentEquals(selected.getText())) return selected;
    if (view instanceof ViewGroup parent) {
      for (int i = 0; i < parent.getChildCount(); i++) {
        Button found = button(parent.getChildAt(i), label);
        if (found != null) return found;
      }
    }
    return null;
  }

  private Button button(String label) {
    return button(activity.getWindow().getDecorView(), label);
  }

  private boolean ready() {
    RawEditFullSession session = field(activity, "fullSession", RawEditFullSession.class);
    return activity.hasWindowFocus()
        && session != null
        && session.isPrepared()
        && field(activity, "pendingFullPreview", RawEditFullSource.Preview.class) == null
        && !field(activity, "previewSwapQueued", Boolean.class)
        && field(activity, "rendered", Long.class)
            == field(activity, "revision", AtomicLong.class).get()
        && button("保存") != null
        && button("保存").isEnabled();
  }

  private Bitmap image() {
    RawEditImageView view = field(activity, "image", RawEditImageView.class);
    Bitmap image = field(view, "image", Bitmap.class);
    require(
        view.isShown()
            && view.getWidth() > 0
            && view.getHeight() > 0
            && image != null
            && !image.isRecycled(),
        "paired RAW visible frame missing");
    return image;
  }

  private static int brightness(int color) {
    return ((color >>> 16 & 255) + (color >>> 8 & 255) + (color & 255)) / 3;
  }

  /** Compare the center half in linear image coordinates, avoiding view controls. */
  private static int average(Bitmap image) {
    long sum = 0;
    int count = 0, low = 255, high = 0;
    for (int y = image.getHeight() / 4; y < image.getHeight() * 3 / 4; y++) {
      for (int x = image.getWidth() / 4; x < image.getWidth() * 3 / 4; x++) {
        int value = brightness(image.getPixel(x, y));
        sum += value;
        count++;
        low = Math.min(low, value);
        high = Math.max(high, value);
      }
    }
    require(count > 0 && high - low > 8, "paired RAW frame has no CFA detail");
    return (int) (sum / count);
  }

  private int presentedFrame() throws Exception {
    CountDownLatch presented = new CountDownLatch(1);
    int[] brightness = {0};
    test.runOnMainSync(
        () -> {
          RawEditImageView view = field(activity, "image", RawEditImageView.class);
          require(view.isHardwareAccelerated(), "paired RAW view has no hardware frame");
          brightness[0] = average(image());
          view.getViewTreeObserver().registerFrameCommitCallback(presented::countDown);
          view.invalidate();
        });
    require(presented.await(5, TimeUnit.SECONDS), "paired RAW rendered frame was not committed");
    return brightness[0];
  }

  private Set<String> editorCaches() {
    String[] names =
        context
            .getCacheDir()
            .list(
                (dir, name) ->
                    name.startsWith("raw-full-")
                        || name.startsWith("raw-edit-") && name.endsWith(".input"));
    require(names != null, "paired RAW cache listing unavailable");
    return Set.of(names);
  }

  private Map<Long, Integer> outputs() {
    Map<Long, Integer> result = new HashMap<>();
    Bundle query = new Bundle();
    query.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
    query.putString(
        ContentResolver.QUERY_ARG_SQL_SELECTION,
        "owner_package_name=? AND relative_path IN (?,?) AND mime_type=? AND _display_name LIKE ?");
    query.putStringArray(
        ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
        new String[] {
          context.getPackageName(),
          "Pictures/LoupeDevelop",
          "Pictures/LoupeDevelop/",
          "image/jpeg",
          "Loupe-%.jpg"
        });
    try (Cursor rows =
        context
            .getContentResolver()
            .query(IMAGES, new String[] {"_id", "is_pending"}, query, null)) {
      require(rows != null, "paired RAW output query unavailable");
      while (rows.moveToNext()) result.put(rows.getLong(0), rows.getInt(1));
    }
    return result;
  }

  private Map<Long, Integer> created() {
    Map<Long, Integer> current = outputs();
    current.keySet().removeAll(baseline.keySet());
    require(current.size() <= 1, "paired RAW ambiguous outputs retained");
    return current;
  }

  String verifyEditor() throws Exception {
    require(
        activity != null && context.getPackageName().equals(activity.getPackageName()),
        "paired RAW Activity belongs to a different app");
    await(() -> ui(this::ready), "paired RAW Activity did not render and prepare full source");
    test.runOnMainSync(
        () -> {
          RawEditFullSession session = field(activity, "fullSession", RawEditFullSession.class);
          RawEditSource source = field(session, "source", RawEditSource.class);
          require(
              source.raw
                  && field(activity, "width", Integer.class) == EDGE
                  && field(activity, "height", Integer.class) == EDGE,
              "paired RAW native full size differs");
        });
    int neutral = presentedFrame();
    test.runOnMainSync(
        () -> {
          Button brightness = button("明るさ");
          require(
              brightness != null && brightness.performClick(),
              "paired RAW brightness tab unavailable");
          RawEditPad pad = field(activity, "pad", RawEditPad.class);
          Bundle progress = new Bundle();
          progress.putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, EXPOSURE);
          require(
              pad.getChildAt(2)
                      .performAccessibilityAction(
                          AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.getId(),
                          progress)
                  && field(activity, "state", RawEditState.class).get(RawEditState.EXPOSURE)
                      == EXPOSURE,
              "paired RAW exposure accessibility action did not edit state");
        });
    await(() -> ui(this::ready), "paired RAW edited frame did not settle");
    int edited = presentedFrame();
    require(edited > neutral + 4, "paired RAW exposure did not brighten preview");
    require(created().isEmpty(), "paired RAW output exists before saving");

    test.runOnMainSync(() -> require(button("保存").performClick(), "paired RAW Save unavailable"));
    await(
        () ->
            ui(
                () -> {
                  AlertDialog dialog = field(activity, "saveDialog", AlertDialog.class);
                  return dialog != null && dialog.isShowing();
                }),
        "paired RAW full-size Save confirmation missing");
    saving = true;
    test.runOnMainSync(
        () -> {
          AlertDialog dialog = field(activity, "saveDialog", AlertDialog.class);
          TextView message = dialog.findViewById(android.R.id.message);
          require(
              message != null && message.getText().toString().startsWith("64 × 64 px"),
              "paired RAW Save confirmation dimensions differ");
          require(
              dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(),
              "paired RAW confirm Save unavailable");
        });
    await(
        () -> {
          Map<Long, Integer> rows = created();
          return rows.size() == 1
              && rows.containsValue(0)
              && ui(
                  () ->
                      field(activity, "saved", RawEditState.class).get(RawEditState.EXPOSURE)
                              == EXPOSURE
                          && !field(activity, "saving", Boolean.class));
        },
        "paired RAW JPEG publication did not complete");

    Uri uri = ContentUris.withAppendedId(IMAGES, created().keySet().iterator().next());
    ContentResolver resolver = context.getContentResolver();
    byte[] first = read(resolver.openInputStream(uri));
    byte[] second = read(resolver.openInputStream(uri));
    require(
        first.length > 3
            && (first[0] & 255) == 255
            && (first[1] & 255) == 216
            && (first[2] & 255) == 255
            && Arrays.equals(first, second),
        "paired RAW JPEG readbacks differ or have no JPEG marker");
    Bitmap jpeg = BitmapFactory.decodeByteArray(first, 0, first.length);
    require(jpeg != null, "paired RAW published JPEG cannot be decoded");
    try {
      require(
          jpeg.getWidth() == EDGE && jpeg.getHeight() == EDGE,
          "paired RAW published dimensions differ");
      int output = average(jpeg);
      require(
          output > neutral + 4 && Math.abs(output - edited) <= 12,
          "paired RAW JPEG does not preserve the visible exposure edit");
      return "dng_sha256="
          + INPUT_SHA
          + " dng_bytes=8374 output_sha256="
          + sha(first)
          + " output_bytes="
          + first.length
          + " dimensions=64x64 preview_luma="
          + neutral
          + " edited_luma="
          + edited
          + " output_luma="
          + output;
    } finally {
      jpeg.recycle();
    }
  }

  @Override
  public void close() throws Exception {
    if (activity != null) {
      ExecutorService worker = field(activity, "worker", ExecutorService.class);
      test.runOnMainSync(activity::finish);
      await(() -> ui(activity::isDestroyed), "paired RAW Activity did not finish");
      require(
          worker.awaitTermination(10, TimeUnit.SECONDS), "paired RAW editor worker did not finish");
    }
    await(
        () -> cacheBaseline.containsAll(editorCaches()),
        "paired RAW editor cache cleanup did not settle");
    if (saving) {
      Map<Long, Integer> remaining = created();
      if (remaining.size() == 1) {
        long id = remaining.keySet().iterator().next();
        require(
            context.getContentResolver().delete(ContentUris.withAppendedId(IMAGES, id), null, null)
                == 1,
            "paired RAW owned JPEG cleanup failed");
      }
      require(created().isEmpty(), "paired RAW owned output remains after cleanup");
    }
  }
}
