package jp.nano.rawgallery;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.provider.MediaStore;
import android.view.View;
import android.view.ViewGroup;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Baseline-format recipes, owned synthetic JPEGs only. */
final class LookRemovalChecks {
  static Object get(Object object, String name) throws Exception {
    java.lang.reflect.Field f = object.getClass().getDeclaredField(name);
    f.setAccessible(true);
    return f.get(object);
  }

  static void set(Object object, String name, Object value) throws Exception {
    java.lang.reflect.Field f = object.getClass().getDeclaredField(name);
    f.setAccessible(true);
    f.set(object, value);
  }

  static Object call(Object object, String name, Class<?>[] types, Object... args)
      throws Exception {
    java.lang.reflect.Method m = object.getClass().getDeclaredMethod(name, types);
    m.setAccessible(true);
    return m.invoke(object, args);
  }

  static void ui(Instrumentation t, GenerationIndicatorChecks.Check check) {
    TagDetailChecks.ui(
        t,
        () -> {
          try {
            check.ok();
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        });
  }

  static String digest(byte[] bytes) throws Exception {
    return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  static byte[] bytes(File file) throws Exception {
    try (InputStream input = new FileInputStream(file)) {
      return input.readAllBytes();
    }
  }

  static void tree(File file, String key, Map<String, String> result) throws Exception {
    if (!file.exists()) return;
    if (file.isDirectory()) {
      result.put(key, "directory");
      File[] children = file.listFiles();
      if (children == null) throw new IOException("fixture directory unreadable");
      for (File child : children) tree(child, key + "/" + child.getName(), result);
    } else result.put(key, file.length() + ":" + file.lastModified() + ":" + digest(bytes(file)));
  }

  static Map<String, String> snapshot(Context c) throws Exception {
    Map<String, String> result = new TreeMap<>();
    for (String name : new String[] {"look-library", "look-sessions"})
      tree(new File(c.getFilesDir(), name), name, result);
    return result;
  }

  static void seed(Instrumentation t, File root, String folder, List<File> created)
      throws Exception {
    File directory = new File(root, folder);
    directory.mkdirs();
    for (String name : t.getContext().getAssets().list("legacy-look/" + folder)) {
      File target = new File(directory, name);
      byte[] fixture;
      try (InputStream input =
          t.getContext().getAssets().open("legacy-look/" + folder + "/" + name)) {
        fixture = input.readAllBytes();
      }
      if (target.exists()) {
        TagDetailChecks.require(
            Arrays.equals(bytes(target), fixture), "existing fixture differs; never overwrite");
        continue;
      }
      try (FileOutputStream output = new FileOutputStream(target)) {
        output.write(fixture);
      }
      created.add(target);
    }
  }

  static void noLook(View view) {
    if (view.getVisibility() != View.VISIBLE) return;
    CharSequence description = view.getContentDescription();
    TagDetailChecks.require(
        description == null || !description.toString().contains("ルック"),
        "removed look accessibility action");
    if (view instanceof android.widget.TextView)
      TagDetailChecks.require(
          !((android.widget.TextView) view).getText().toString().contains("ルック"),
          "removed look label");
    if (view instanceof ViewGroup)
      for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++)
        noLook(((ViewGroup) view).getChildAt(i));
  }

  static void safe(Activity activity, PhotoViewerUi viewer) {
    android.view.WindowInsets insets = activity.getWindow().getDecorView().getRootWindowInsets();
    TagDetailChecks.require(insets != null, "actual OS insets");
    android.graphics.Insets bars =
        insets.getInsets(
            android.view.WindowInsets.Type.systemBars()
                | android.view.WindowInsets.Type.displayCutout());
    android.graphics.Rect available =
        new android.graphics.Rect(
            activity.getWindowManager().getCurrentWindowMetrics().getBounds());
    available.inset(bars.left, bars.top, bars.right, bars.bottom);
    List<View> actions = new ArrayList<>();
    actions.add(ExpressiveUiChecks.description(viewer, "写真一覧に戻る"));
    actions.add(ExpressiveUiChecks.description(viewer, "写真のその他の操作"));
    for (int i = 0; i < viewer.dock.getChildCount(); i++) actions.add(viewer.dock.getChildAt(i));
    for (int i = 0; i < viewer.paging.getChildCount(); i++)
      actions.add(viewer.paging.getChildAt(i));
    if (viewer.actionButton("Nano Banana") != null) actions.add(viewer.actionButton("Nano Banana"));
    for (View action : actions) {
      TagDetailChecks.require(action != null && action.isShown(), "viewer action is visible");
      int[] xy = new int[2];
      action.getLocationOnScreen(xy);
      TagDetailChecks.require(
          available.contains(
              new android.graphics.Rect(
                  xy[0], xy[1], xy[0] + action.getWidth(), xy[1] + action.getHeight())),
          "viewer action fits actual OS safe bounds");
    }
  }

  static String run(Instrumentation t, int width, float font) throws Exception {
    Context c = t.getTargetContext();
    List<File> created = new ArrayList<>();
    Uri uri = null;
    MainActivity main = null;
    boolean hadLibrary = new File(c.getFilesDir(), "look-library").exists(),
        hadSessions = new File(c.getFilesDir(), "look-sessions").exists();
    byte[] jpeg = GenerationIndicatorChecks.jpeg();
    try {
      seed(t, c.getFilesDir(), "look-library", created);
      seed(t, c.getFilesDir(), "look-sessions", created);
      ContentValues v = new ContentValues();
      v.put(MediaStore.Images.Media.DISPLAY_NAME, "look-removal-synthetic.jpg");
      v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
      v.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/LoupeSyntheticChecks");
      uri = c.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
      TagDetailChecks.require(uri != null, "owned source inserted");
      try (OutputStream output = c.getContentResolver().openOutputStream(uri)) {
        output.write(jpeg);
      }
      PhotoRepository.Photo photo =
          new PhotoRepository.Photo(
              uri, "look-removal-synthetic.jpg", "synthetic", jpeg.length, 1, 1);
      // Baseline selection files are indexed by the hash of the actual photo key.
      File[] old =
          new File(c.getFilesDir(), "look-library")
              .listFiles((dir, name) -> name.startsWith("photo-"));
      TagDetailChecks.require(old != null && old.length > 0, "valid baseline photo snapshot");
      File selected =
          new File(
              c.getFilesDir(),
              "look-library/photo-"
                  + digest(ArchiveStore.key(photo).getBytes(StandardCharsets.UTF_8))
                  + ".look");
      TagDetailChecks.require(!selected.exists(), "do not overwrite photo selection");
      try (FileOutputStream output = new FileOutputStream(selected)) {
        output.write(bytes(old[0]));
      }
      created.add(selected);
      Map<String, String> expected = snapshot(c);
      main =
          (MainActivity)
              t.startActivitySync(
                  new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      final MainActivity gallery = main;
      GalleryScreenChecks.finishInitialIndex(t, gallery);
      GalleryScreenChecks.portraitFixture(t, gallery, width, font);
      ui(
          t,
          () -> {
            set(gallery, "albumHome", false);
            set(gallery, "photos", new ArrayList<>(List.of(photo)));
            call(gallery, "showPhoto", new Class<?>[] {int.class}, 0);
            return true;
          });
      GenerationIndicatorChecks.await(
          t,
          "viewer original loaded",
          () -> {
            ZoomImageView image = ViewerScreenChecks.viewer(gallery).image;
            return android.text.TextUtils.equals("元のファイルを表示しています", image.getStateDescription())
                && image.photoBounds() != null;
          });
      ui(
          t,
          () -> {
            PhotoViewerUi viewer = ViewerScreenChecks.viewer(gallery);
            noLook(viewer);
            safe(gallery, viewer);
            TagDetailChecks.require(
                GenerationIndicatorChecks.find(viewer, "viewer-look") == null
                    && GenerationIndicatorChecks.find(viewer, "viewer-before") == null,
                "no viewer look controls");
            return true;
          });
      Bitmap expectedImage = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
      ui(
          t,
          () -> {
            Bitmap actual = (Bitmap) get(ViewerScreenChecks.viewer(gallery).image, "bitmap");
            TagDetailChecks.require(
                actual.sameAs(expectedImage), "saved look never auto-applies to original pixels");
            return true;
          });
      expectedImage.recycle();
      GenerationIndicatorChecks.capture(t, "look-removed-viewer-" + width);
      TagDetailChecks.require(snapshot(c).equals(expected), "viewer preserves all legacy data");
      try (InputStream input = c.getContentResolver().openInputStream(uri)) {
        TagDetailChecks.require(
            Arrays.equals(input.readAllBytes(), jpeg), "original synthetic photo unchanged");
      }
      return "PASS look-removal: viewer has no Look controls, source pixels and legacy preset/photo/session bytes and timestamps preserved; width="
          + width
          + " font="
          + font
          + ". Synthetic data only, no physical camera/API.\n";
    } finally {
      if (main != null) TagDetailChecks.ui(t, main::finish);
      if (uri != null) c.getContentResolver().delete(uri, null, null);
      for (File file : created)
        if (!file.delete() && file.exists()) throw new IOException("fixture cleanup failed");
      if (!hadLibrary) new File(c.getFilesDir(), "look-library").delete();
      if (!hadSessions) new File(c.getFilesDir(), "look-sessions").delete();
    }
  }
}
