package jp.nano.rawgallery;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inspector.WindowInspector;
import android.widget.*;
import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipInputStream;
import org.json.JSONObject;

final class PhotoEditChecks {
  static final class MissingAppFailure extends AssertionError {
    MissingAppFailure(String message, AssertionError cause) {
      super(message);
      initCause(cause);
    }
  }

  static void await(BooleanSupplier condition) throws Exception {
    long until = android.os.SystemClock.uptimeMillis() + 5000;
    while (!condition.getAsBoolean()) {
      if (android.os.SystemClock.uptimeMillis() > until)
        throw new AssertionError("edit condition timed out");
      Thread.sleep(20);
    }
  }

  static final class Fixture {
    PhotoViewerUi viewer;
    PhotoEditor editor;
  }

  static Fixture fixture(
      Instrumentation t,
      MainActivity a,
      PhotoRepository.Photo photo,
      ExecutorService worker,
      SharePreparation preparation)
      throws Exception {
    Fixture f = new Fixture();
    TagDetailChecks.ui(
        t,
        () -> {
          f.viewer = new PhotoViewerUi(a, photo);
          f.viewer.zoom();
          f.editor = new PhotoEditor(a, f.viewer, photo, worker, preparation);
          a.setContentView(f.viewer);
        });
    t.waitForIdleSync();
    await(() -> f.viewer.hasWindowFocus());
    return f;
  }

  static void click(Instrumentation t, Fixture f) throws Exception {
    TagDetailChecks.ui(t, () -> f.editor.button.performLongClick());
  }

  static String label(Instrumentation t, Fixture f) throws Exception {
    String[] result = {""};
    TagDetailChecks.ui(t, () -> result[0] = f.editor.button.getText().toString());
    return result[0];
  }

  private static Button findButton(View root, String text) {
    if (root instanceof Button && text.contentEquals(((Button) root).getText()))
      return (Button) root;
    if (root instanceof ViewGroup)
      for (int i = 0; i < ((ViewGroup) root).getChildCount(); i++) {
        Button found = findButton(((ViewGroup) root).getChildAt(i), text);
        if (found != null) return found;
      }
    return null;
  }

  private static AccessibilityNodeInfo node(
      AccessibilityNodeInfo root, String text, boolean clickable) {
    if (root == null) return null;
    if (text.contentEquals(root.getText() == null ? "" : root.getText())
        && (!clickable || root.isClickable())) return root;
    for (int i = 0; i < root.getChildCount(); i++) {
      AccessibilityNodeInfo found = node(root.getChild(i), text, clickable);
      if (found != null) return found;
    }
    return null;
  }

  static void dialog(Instrumentation t, String title, String action) throws Exception {
    long until = android.os.SystemClock.uptimeMillis() + 5000;
    while (android.os.SystemClock.uptimeMillis() < until) {
      AccessibilityNodeInfo root = t.getUiAutomation().getRootInActiveWindow();
      if (node(root, title, false) != null) {
        AccessibilityNodeInfo choice = node(root, action, true);
        if (choice != null && choice.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
          t.waitForIdleSync();
          return;
        }
      }
      Thread.sleep(25);
    }
    throw new AssertionError("dialog action timed out: " + title + " / " + action);
  }

  private static boolean hasText(View root, String text) {
    if (root instanceof TextView && text.contentEquals(((TextView) root).getText())) return true;
    if (root instanceof ViewGroup)
      for (int i = 0; i < ((ViewGroup) root).getChildCount(); i++)
        if (hasText(((ViewGroup) root).getChildAt(i), text)) return true;
    return false;
  }

  private static Button dialogButton(String title, String action) {
    for (View root : WindowInspector.getGlobalWindowViews())
      if (root.isShown() && root.hasWindowFocus() && hasText(root, title)) {
        Button found = findButton(root, action);
        if (found != null && found.isEnabled()) return found;
      }
    return null;
  }

  private static AccessibilityNodeInfo activeNode(Instrumentation t, String text) {
    return node(t.getUiAutomation().getRootInActiveWindow(), text, false);
  }

  static void capture(Instrumentation t, File directory, String name) throws Exception {
    // Material checkbox and window entrance drawables can finish after focus arrives.
    Thread.sleep(350);
    Bitmap screen = t.getUiAutomation().takeScreenshot();
    TagDetailChecks.require(screen != null, "composed picker screenshot");
    try (FileOutputStream out = new FileOutputStream(new File(directory, name + ".png"))) {
      TagDetailChecks.require(
          screen.compress(Bitmap.CompressFormat.PNG, 100, out), "write picker screenshot");
    } finally {
      screen.recycle();
    }
  }

  private static void select(Instrumentation t, String app) throws Exception {
    dialog(t, PhotoEditor.PICKER_TITLE, app);
  }

  private static String editorEvents(Context context, long sinceNs) {
    // DiagnosticExport already bounds and sanitizes the files. Emit only event names and request
    // IDs.
    List<String> events = new ArrayList<>();
    try (var zip =
        new ZipInputStream(new ByteArrayInputStream(DiagnosticExport.capture(context)))) {
      for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
        if (!entry.getName().equals("events.jsonl") && !entry.getName().equals("previous.jsonl"))
          continue;
        String lines = new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        for (String line : lines.split("\n")) {
          JSONObject event = new JSONObject(line);
          String name = event.optString("event");
          if (event.optLong("ns") >= sinceNs && name.startsWith("photo.edit.")) {
            events.add(name + "#" + event.optLong("request"));
            if (events.size() == 16) return String.join(",", events) + ",truncated";
          }
        }
      }
    } catch (Exception ignored) {
      return "unavailable";
    }
    return events.isEmpty() ? "none-captured" : String.join(",", events);
  }

  private static String boundedEditorEvents(Context context, long sinceNs) {
    if (Thread.currentThread().isInterrupted()) return "unavailable";
    FutureTask<String> capture = new FutureTask<>(() -> editorEvents(context, sinceNs));
    try {
      Thread thread = new Thread(capture, "photo-edit-failure-trace");
      thread.setDaemon(true);
      thread.start();
      return capture.get(250, TimeUnit.MILLISECONDS);
    } catch (InterruptedException ignored) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | RuntimeException | TimeoutException ignored) {
    } finally {
      capture.cancel(true);
    }
    return "unavailable";
  }

  private static String savedAppDiagnostic(SharedPreferences preferences, String testPackage) {
    try {
      Object value = preferences.getAll().get(PhotoEditor.DEFAULT_APP);
      if (value == null) return "unset";
      if (!(value instanceof String saved)) return "invalid-type";
      if (testPackage.equals(saved)) return "expected";
      return "jp.nano.rawgallery.synthetic.missing".equals(saved) ? "missing-sentinel" : "other";
    } catch (RuntimeException ignored) {
      return "unavailable";
    }
  }

  private static MissingAppFailure missingAppFailure(
      MainActivity activity,
      Fixture fixture,
      SharedPreferences preferences,
      String testPackage,
      AtomicInteger launches,
      long sinceNs,
      AssertionError cause) {
    int launchCount = launches.get();
    String savedClass = savedAppDiagnostic(preferences, testPackage);
    FutureTask<String> snapshot =
        new FutureTask<>(
            () -> {
              Button button = fixture.editor.button;
              String description = String.valueOf(button.getContentDescription());
              String state = String.valueOf(button.getStateDescription());
              String editor =
                  description.contains("編集の準備ができませんでした")
                      ? "copy-failed"
                      : description.contains("この形式で編集アプリを開けませんでした")
                          ? "recipient-unavailable"
                          : description.contains("編集アプリに写真を渡せませんでした")
                              ? "recipient-denied"
                              : state.equals("準備中")
                                  ? "preparing"
                                  : state.equals("失敗、再試行できます") ? "other-failure" : "idle";
              return "activityFocus="
                  + activity.hasWindowFocus()
                  + " viewerFocus="
                  + fixture.viewer.hasWindowFocus()
                  + " viewerAttached="
                  + fixture.viewer.isAttachedToWindow()
                  + " viewerVisible="
                  + (fixture.viewer.getWindowVisibility() == View.VISIBLE)
                  + " pickerFocused="
                  + (dialogButton(PhotoEditor.PICKER_TITLE, "閉じる") != null)
                  + " editor="
                  + editor;
            });
    String ui = "ui=unavailable";
    try {
      activity.runOnUiThread(snapshot);
      ui = snapshot.get(250, TimeUnit.MILLISECONDS);
    } catch (InterruptedException ignored) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | RuntimeException | TimeoutException ignored) {
    } finally {
      snapshot.cancel(false);
    }
    return new MissingAppFailure(
        "missing-app fallback: launches="
            + launchCount
            + " expected=5 saved="
            + savedClass
            + " "
            + ui
            + " editorEvents="
            + boundedEditorEvents(activity.getApplicationContext(), sinceNs),
        cause);
  }

  static String run(Instrumentation t, int width, float font) throws Exception {
    TagDetailChecks.require(
        EditorCopy.probe("private-source.orf").equals(EditorCopy.probe("another.orf"))
            && !EditorCopy.probe("private-source.orf")
                .equals(EditorCopy.probe("private-source.jpg")),
        "editor discovery exposes the format but not the original name");
    MainActivity a =
        (MainActivity)
            t.startActivitySync(
                new Intent(t.getTargetContext(), MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    ExecutorService worker = Executors.newSingleThreadExecutor();
    AtomicReference<Intent> chosen = new AtomicReference<>();
    AtomicInteger launches = new AtomicInteger();
    AtomicBoolean allowExternal = new AtomicBoolean();
    String testPackage = t.getContext().getPackageName();
    String testLabel = "Loupeの内蔵編集\n" + testPackage;
    SharedPreferences preferences =
        a.getSharedPreferences(PhotoEditor.PREFERENCES, Context.MODE_PRIVATE);
    String previous = preferences.getString(PhotoEditor.DEFAULT_APP, null);
    Set<String> previousCertificates =
        preferences.getStringSet(PhotoEditor.DEFAULT_CERTIFICATES, null);
    Instrumentation.ActivityMonitor monitor =
        new Instrumentation.ActivityMonitor() {
          public Instrumentation.ActivityResult onStartActivity(Intent intent) {
            if (intent.getComponent() == null
                || !testPackage.equals(intent.getComponent().getPackageName())) return null;
            chosen.set(intent);
            launches.incrementAndGet();
            return allowExternal.get()
                ? null
                : new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null);
          }
        };
    File original = new File(a.getCacheDir(), "edit-synthetic-original.jpg");
    List<File> copies = new ArrayList<>();
    try (AutoCloseable cleanup =
        () -> {
          preferences
              .edit()
              .putString(PhotoEditor.DEFAULT_APP, previous)
              .putStringSet(PhotoEditor.DEFAULT_CERTIFICATES, previousCertificates)
              .commit();
          t.removeMonitor(monitor);
          worker.shutdownNow();
          TagDetailChecks.ui(t, () -> a.finish());
          original.delete();
          for (File copy : copies) copy.delete();
        }) {
      preferences
          .edit()
          .remove(PhotoEditor.DEFAULT_APP)
          .remove(PhotoEditor.DEFAULT_CERTIFICATES)
          .commit();
      GalleryScreenChecks.portraitFixture(t, a, width, font);
      GalleryScreenChecks.finishInitialIndex(t, a);
      t.addMonitor(monitor);
      Bitmap bitmap = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888);
      bitmap.eraseColor(Color.GRAY);
      try (OutputStream out = new FileOutputStream(original)) {
        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out);
      }
      bitmap.recycle();
      byte[] before = Files.readAllBytes(original.toPath());
      PhotoRepository.Photo photo =
          new PhotoRepository.Photo(
              Uri.fromFile(original), "edit-synthetic.jpg", "/synthetic", original.length(), 0, 0);
      Fixture real = fixture(t, a, photo, worker, new SharePreparation(a, new PhotoRepository(a)));
      TagDetailChecks.ui(t, () -> real.editor.button.performClick());
      await(() -> activeNode(t, PhotoEditor.FIRST_USE_HINT) != null);
      TagDetailChecks.require(
          activeNode(t, PhotoEditor.REMEMBER_LABEL) == null, "short tap explains the gesture");
      TagDetailChecks.require(
          activeNode(t, "Loupeの内蔵編集") == null && activeNode(t, testLabel) != null,
          "chooser offers the external recipient only");
      select(t, "閉じる");
      await(a::hasWindowFocus);
      TagDetailChecks.require(
          !preferences.contains(PhotoEditor.DEFAULT_APP), "first choice cancel leaves no default");
      preferences.edit().putString(PhotoEditor.DEFAULT_APP, "internal").commit();
      TagDetailChecks.ui(t, () -> real.editor.button.performClick());
      await(() -> activeNode(t, PhotoEditor.FIRST_USE_HINT) != null);
      TagDetailChecks.require(
          activeNode(t, testLabel) != null && launches.get() == 0,
          "the legacy built-in default returns to the external picker");
      capture(t, a.getCacheDir(), "external-editor");
      select(t, "閉じる");
      await(a::hasWindowFocus);

      TagDetailChecks.ui(
          t,
          () -> {
            AccessibilityNodeInfo buttonNode = real.editor.button.createAccessibilityNodeInfo();
            TagDetailChecks.require(
                buttonNode.isLongClickable()
                    && buttonNode.getActionList().stream()
                        .anyMatch(
                            action ->
                                PhotoEditor.PICKER_ACTION.contentEquals(
                                    action.getLabel() == null ? "" : action.getLabel())),
                "enabled edit button exposes a named long-click action");
          });
      click(t, real);
      await(() -> activeNode(t, PhotoEditor.REMEMBER_LABEL) != null);
      AccessibilityNodeInfo remember = activeNode(t, PhotoEditor.REMEMBER_LABEL);
      TagDetailChecks.require(
          remember.isCheckable() && !remember.isChecked(), "long press defaults to opening once");
      allowExternal.set(true);
      select(t, testLabel);
      await(() -> activeNode(t, "Loupe editor receipt OK") != null);
      TagDetailChecks.require(
          "internal".equals(preferences.getString(PhotoEditor.DEFAULT_APP, null)),
          "open once retains prior default");
      t.getUiAutomation()
          .performGlobalAction(
              android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);
      await(a::hasWindowFocus);
      allowExternal.set(false);
      Intent edit = chosen.get();
      TagDetailChecks.require(
          Intent.ACTION_EDIT.equals(edit.getAction()) && "image/jpeg".equals(edit.getType()),
          "ACTION_EDIT with original MIME");
      TagDetailChecks.require(
          edit.getFlags() == Intent.FLAG_GRANT_READ_URI_PERMISSION, "read grant only");
      TagDetailChecks.require(
          edit.getData().equals(edit.getClipData().getItemAt(0).getUri())
              && "jp.nano.rawgallery.share".equals(edit.getData().getAuthority()),
          "same copy URI in data and ClipData");
      File copy = new File(a.getCacheDir(), "shares/" + edit.getData().getLastPathSegment());
      copies.add(copy);
      TagDetailChecks.require(
          !copy.equals(original)
              && Arrays.equals(before, Files.readAllBytes(copy.toPath()))
              && Arrays.equals(before, Files.readAllBytes(original.toPath())),
          "byte-identical copy and unchanged original");
      try {
        a.getContentResolver().openFileDescriptor(edit.getData(), "w");
        throw new AssertionError("copy must reject write");
      } catch (FileNotFoundException expected) {
      }
      click(t, real);
      dialog(t, PhotoEditor.PICKER_TITLE, PhotoEditor.REMEMBER_LABEL);
      await(
          () -> {
            AccessibilityNodeInfo checked = activeNode(t, PhotoEditor.REMEMBER_LABEL);
            return checked != null && checked.isChecked();
          });
      select(t, testLabel);
      await(
          () ->
              launches.get() == 2
                  && testPackage.equals(preferences.getString(PhotoEditor.DEFAULT_APP, null)));
      copies.add(
          new File(a.getCacheDir(), "shares/" + chosen.get().getData().getLastPathSegment()));
      Set<String> realCertificates =
          preferences.getStringSet(PhotoEditor.DEFAULT_CERTIFICATES, Set.of());
      TagDetailChecks.require(
          realCertificates.size() == 1
              && Base64.getDecoder().decode(realCertificates.iterator().next()).length == 32,
          "successful external launch saves its SHA-256 certificate fingerprint");
      TagDetailChecks.ui(t, () -> real.editor.button.performClick());
      await(() -> launches.get() == 3);
      copies.add(
          new File(a.getCacheDir(), "shares/" + chosen.get().getData().getLastPathSegment()));

      PhotoRepository.Photo raw =
          new PhotoRepository.Photo(
              Uri.fromFile(original), "edit-synthetic.dng", "/synthetic", original.length(), 0, 0);
      Fixture viewOnly =
          fixture(t, a, raw, worker, new SharePreparation(a, new PhotoRepository(a)));
      TagDetailChecks.ui(t, () -> viewOnly.editor.button.performClick());
      await(() -> launches.get() == 4);
      Intent viewIntent = chosen.get();
      TagDetailChecks.require(
          Intent.ACTION_VIEW.equals(viewIntent.getAction())
              && "image/x-adobe-dng".equals(viewIntent.getType()),
          "VIEW-only handler retains RAW MIME");
      copies.add(new File(a.getCacheDir(), "shares/" + viewIntent.getData().getLastPathSegment()));
      PhotoRepository.Photo orf =
          new PhotoRepository.Photo(
              Uri.fromFile(original), "edit-synthetic.orf", "/synthetic", original.length(), 0, 0);
      Fixture incompatible =
          fixture(t, a, orf, worker, new SharePreparation(a, new PhotoRepository(a)));
      TagDetailChecks.ui(t, () -> incompatible.editor.button.performClick());
      await(() -> activeNode(t, PhotoEditor.FIRST_USE_HINT) != null);
      TagDetailChecks.require(
          activeNode(t, testLabel) == null, "unmatched MIME filters out the remembered app");
      select(t, "閉じる");
      await(a::hasWindowFocus);
      TagDetailChecks.require(
          testPackage.equals(preferences.getString(PhotoEditor.DEFAULT_APP, null)),
          "format fallback cancel preserves default");
      Fixture changedSignature =
          fixture(t, a, photo, worker, new SharePreparation(a, new PhotoRepository(a)));
      for (Set<String> injected :
          List.of(Set.<String>of(), Set.of(Base64.getEncoder().encodeToString(new byte[32])))) {
        preferences.edit().putStringSet(PhotoEditor.DEFAULT_CERTIFICATES, injected).commit();
        TagDetailChecks.ui(t, () -> changedSignature.editor.button.performClick());
        await(() -> activeNode(t, PhotoEditor.FIRST_USE_HINT) != null);
        select(t, "閉じる");
        await(a::hasWindowFocus);
        TagDetailChecks.require(
            launches.get() == 4, "missing or mismatched certificate requires a new selection");
      }
      preferences
          .edit()
          .putString(PhotoEditor.DEFAULT_APP, "jp.nano.rawgallery.synthetic.missing")
          .commit();
      Fixture missing =
          fixture(t, a, photo, worker, new SharePreparation(a, new PhotoRepository(a)));
      long missingSelectionStarted = android.os.SystemClock.elapsedRealtimeNanos();
      TagDetailChecks.ui(t, () -> missing.editor.button.performClick());
      await(() -> activeNode(t, PhotoEditor.FIRST_USE_HINT) != null);
      select(t, testLabel);
      try {
        await(
            () ->
                launches.get() == 5
                    && testPackage.equals(preferences.getString(PhotoEditor.DEFAULT_APP, null)));
      } catch (AssertionError timeout) {
        throw missingAppFailure(
            a, missing, preferences, testPackage, launches, missingSelectionStarted, timeout);
      }
      copies.add(
          new File(a.getCacheDir(), "shares/" + chosen.get().getData().getLastPathSegment()));
      int initial = launches.get();
      for (int scenario : new int[] {0, 1, 2}) {
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger writes = new AtomicInteger();
        AtomicReference<File> made = new AtomicReference<>();
        SharePreparation slow =
            new SharePreparation(
                new File(a.getCacheDir(), "shares"),
                (p, rawFormat, destination) -> {
                  writes.incrementAndGet();
                  made.set(destination);
                  started.countDown();
                  boolean waiting = true;
                  while (waiting)
                    try {
                      release.await();
                      waiting = false;
                    } catch (InterruptedException ignored) {
                    }
                  Files.write(destination.toPath(), before);
                });
        Fixture f = fixture(t, a, photo, worker, slow);
        TagDetailChecks.ui(
            t,
            () -> {
              f.editor.button.performClick();
              f.editor.button.performClick();
            });
        TagDetailChecks.require(started.await(3, TimeUnit.SECONDS), "copy started");
        TagDetailChecks.ui(
            t,
            () -> {
              AccessibilityNodeInfo buttonNode = f.editor.button.createAccessibilityNodeInfo();
              TagDetailChecks.require(
                  !buttonNode.isLongClickable()
                      && buttonNode.getActionList().stream()
                          .noneMatch(
                              action -> action.getId() == AccessibilityNodeInfo.ACTION_LONG_CLICK),
                  "active copy preparation offers no unusable long press");
            });
        try {
          if (scenario == 1) TagDetailChecks.ui(t, () -> a.setContentView(new FrameLayout(a)));
          else if (scenario == 2)
            TagDetailChecks.ui(
                t,
                () -> {
                  f.viewer.onWindowFocusChanged(false);
                  f.viewer.onWindowFocusChanged(true);
                });
          else {
            long until = android.os.SystemClock.uptimeMillis() + 3000;
            while (!"中止".equals(label(t, f))) {
              if (android.os.SystemClock.uptimeMillis() > until)
                throw new AssertionError("cancel label");
              Thread.sleep(20);
            }
            TagDetailChecks.ui(t, () -> f.editor.button.performClick());
          }
        } finally {
          release.countDown();
        }
        worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
        t.waitForIdleSync();
        TagDetailChecks.require(
            writes.get() == 1 && launches.get() == initial && !made.get().exists(),
            "cancel/detach/focus loss-return prevents late launch and discards copy");
      }
      AtomicInteger attempts = new AtomicInteger();
      SharePreparation failing =
          new SharePreparation(
              new File(a.getCacheDir(), "shares"),
              (p, rawFormat, destination) -> {
                if (attempts.incrementAndGet() == 1) throw new IOException("synthetic");
                Files.write(destination.toPath(), before);
              });
      Fixture retry = fixture(t, a, photo, worker, failing);
      TagDetailChecks.ui(t, () -> retry.editor.button.performClick());
      worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
      t.waitForIdleSync();
      TagDetailChecks.ui(
          t,
          () ->
              TagDetailChecks.require(
                  retry.editor.button.getContentDescription().toString().contains("再試行"),
                  "failure offers retry on the same button"));
      TagDetailChecks.ui(t, () -> retry.editor.button.performClick());
      await(() -> launches.get() == initial + 1);
      Intent retried = chosen.get();
      copies.add(new File(a.getCacheDir(), "shares/" + retried.getData().getLastPathSegment()));
      TagDetailChecks.require(
          attempts.get() == 2 && Arrays.equals(before, Files.readAllBytes(original.toPath())),
          "retry succeeds without original mutation");
      return "PASS first choice, legacy default fallback/remembered tap, long-press once/change, missing app/MIME/certificate mismatch, EDIT priority/VIEW fallback, real test APK read-only receipt, unchanged original, original-format MIME, duplicate prevention, inline cancel, detach/focus loss-return/late completion cleanup, prepare failure/retry. Third-party edit/save compatibility is separate.\n";
    }
  }
}
