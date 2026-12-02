package jp.nano.rawgallery;

import static jp.nano.rawgallery.OwnedScrollMedia.check;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.MediaStore;
import android.view.View;
import android.view.ViewGroup;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipFile;
import org.json.JSONObject;

/** Owner-scoped MediaStore capability probe, with no performance assertions. */
public final class ScrollMediaPreflight extends Instrumentation {
  private static final String APP = "jp.nano.rawgallery.scrollmeasure";
  private static final String TEST = APP + ".test";
  private static final String SOURCE = "7cc3868a14fe966469dcf1413b12d2046eabb8c0";
  private static final String TREE = "28064d50690f30d568d1879069657f8480485646";
  private static final String SOURCE_ASSET = "assets/scroll-preflight-source.json";
  private static final Set<String> ALLOWED =
      Set.of(
          "android.permission.RECEIVE_BOOT_COMPLETED",
          APP + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION");
  private static final String[] DENIED = {
    "INTERNET",
    "READ_MEDIA_IMAGES",
    "READ_MEDIA_VIDEO",
    "READ_MEDIA_VISUAL_USER_SELECTED",
    "READ_EXTERNAL_STORAGE",
    "WRITE_EXTERNAL_STORAGE",
    "ACCESS_MEDIA_LOCATION",
    "MANAGE_EXTERNAL_STORAGE",
    "MANAGE_MEDIA"
  };
  private String mode;
  private String session;
  private String profileTree;

  @Override
  public void onCreate(Bundle arguments) {
    super.onCreate(arguments);
    if (arguments != null && arguments.size() == 3) {
      mode = arguments.getString("mode");
      session = arguments.getString("session");
      profileTree = arguments.getString("profileTree");
    }
    start();
  }

  @Override
  public void onStart() {
    String phase = "isolation";
    boolean files = false;
    int thumbnails = 0;
    try {
      Context target = getTargetContext();
      checkIsolation(target);
      check(mode != null, "invalid-arguments");
      var fixture = new OwnedScrollMedia(target, session);
      switch (mode) {
        case "guard" -> {
          OwnedScrollMedia.checkCleanupAbsence();
          phase = "files";
          fixture.files(false, false);
          respond(true, "PASS guard isolation=pass files=empty cleanup_guard=pass");
        }
        case "seed" -> {
          phase = "seed";
          fixture.seed();
          respond(true, "PASS seed count=4");
        }
        case "probe" -> {
          phase = "ledger";
          fixture.load();
          phase = "files";
          fixture.files(true, true);
          files = true;
          phase = "provider";
          thumbnails = fixture.thumbnails();
          phase = "main";
          if (!mainFrame(target, fixture)) {
            respond(false, "PARTIAL probe files=pass thumbnails=4 main_frame=unobserved");
            return;
          }
          respond(true, "PASS probe files=pass thumbnails=4 main_frame=observed");
        }
        case "cleanup" -> {
          phase = "ledger";
          fixture.load();
          phase = "cleanup";
          fixture.cleanup();
          respond(true, "PASS cleanup rows=absent ledger=retained");
        }
        default -> respond(false, "FAIL isolation reason=unknown-mode");
      }
    } catch (Exception | AssertionError evidence) {
      String reason =
          evidence instanceof OwnedScrollMedia.Failure
              ? evidence.getMessage()
              : "operation-unavailable";
      respond(
          false,
          (files ? "PARTIAL" : "FAIL")
              + " phase="
              + phase
              + " reason="
              + reason
              + " files="
              + (files ? "pass" : "unconfirmed")
              + " thumbnails="
              + (thumbnails == 4 ? "pass" : "unconfirmed"));
    }
  }

  private void checkIsolation(Context target) throws Exception {
    Context test = getContext();
    check(
        Build.VERSION.SDK_INT == 35
            && ("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE)),
        "dedicated-api35-emulator-required");
    check(
        APP.equals(target.getPackageName()) && TEST.equals(test.getPackageName()),
        "package-mismatch");
    int uid = target.getApplicationInfo().uid;
    int testUid = test.getApplicationInfo().uid;
    check(
        uid == Process.myUid()
            && uid != testUid
            && UserHandle.getUserHandleForUid(uid).equals(UserHandle.getUserHandleForUid(testUid)),
        "uid-mismatch");
    File targetData = target.getDataDir().getCanonicalFile();
    File testData = test.getDataDir().getCanonicalFile();
    check(
        APP.equals(targetData.getName())
            && TEST.equals(testData.getName())
            && !targetData.equals(testData)
            && targetData.equals(new File(target.getApplicationInfo().dataDir).getCanonicalFile())
            && testData.equals(new File(test.getApplicationInfo().dataDir).getCanonicalFile()),
        "private-data-mismatch");
    check(
        (target.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0
            && (test.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0,
        "expected-debug-pair");
    check(
        target.getPackageManager().checkSignatures(APP, TEST) == PackageManager.SIGNATURE_MATCH,
        "signer-mismatch");
    check(profileTree != null && profileTree.matches("[a-f0-9]{40}"), "invalid-profile-tree");
    checkSource(target, "app");
    checkSource(test, "test");
    check(
        requests(target).equals(ALLOWED) && requests(test).isEmpty(),
        "unexpected-requested-permission");
    for (String permission : DENIED) {
      String name = "android.permission." + permission;
      check(
          target.checkSelfPermission(name) == PackageManager.PERMISSION_DENIED
              && test.checkSelfPermission(name) == PackageManager.PERMISSION_DENIED,
          "unexpected-permission-grant");
    }
    check(
        !Environment.isExternalStorageManager()
            && !MediaStore.canManageMedia(target)
            && target.getContentResolver().getPersistedUriPermissions().isEmpty()
            && target.getContentResolver().getOutgoingPersistedUriPermissions().isEmpty(),
        "unexpected-storage-access");
  }

  private void checkSource(Context context, String role) throws Exception {
    // Read from each APK itself because instrumentation can combine the two asset managers.
    try (var apk = new ZipFile(context.getApplicationInfo().sourceDir)) {
      var assets = apk.stream().filter(entry -> SOURCE_ASSET.equals(entry.getName())).toList();
      check(assets.size() == 1, "source-asset-missing-or-duplicated");
      try (var input = apk.getInputStream(assets.get(0))) {
        byte[] bytes = input.readNBytes(257);
        check(bytes.length > 0 && bytes.length <= 256, "invalid-source-asset-size");
        var asset = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        check(
            asset.length() == 5
                && "owned-scroll-preflight".equals(asset.opt("profile"))
                && profileTree.equals(asset.opt("profile_tree"))
                && SOURCE.equals(asset.opt("source"))
                && TREE.equals(asset.opt("tree"))
                && role.equals(asset.opt("role")),
            "apk-source-mismatch");
      }
    }
  }

  private static Set<String> requests(Context context) throws PackageManager.NameNotFoundException {
    var info =
        context
            .getPackageManager()
            .getPackageInfo(
                context.getPackageName(),
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS));
    return info.requestedPermissions == null
        ? Set.of()
        : new HashSet<>(Arrays.asList(info.requestedPermissions));
  }

  private boolean mainFrame(Context target, OwnedScrollMedia fixture) throws Exception {
    check(GalleryIndex.rebuild(target, true, () -> false), "main-index-unavailable");
    var photoTokens = new HashSet<Long>();
    try (GalleryIndex index = new GalleryIndex(target)) {
      var photos = index.load(null, "すべて").photos;
      check(fixture.exactlyIndexed(photos), "main-index-row-set-mismatch");
      for (var photo : photos)
        check(photoTokens.add(DiagnosticLog.photo(photo)), "main-photo-token-collision");
    }
    DiagnosticLog.Recorder recorder = DiagnosticLog.currentRecorder();
    check(recorder != null, "clone-diagnostics-unavailable");
    long marker = DiagnosticLog.id();
    DiagnosticLog.event(recorder, "input.back", marker);
    Activity activity =
        startActivitySync(
            new Intent(target, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    try {
      check(activity instanceof MainActivity, "main-activity-unavailable");
      long deadline = SystemClock.uptimeMillis() + 5000;
      do {
        waitForIdleSync();
        Set<Long> submitted = observedMainFrames(target, marker, photoTokens);
        boolean[] current = {false};
        if (!submitted.isEmpty())
          runOnMainSync(
              () -> current[0] = currentBinding(activity.getWindow().getDecorView(), submitted));
        if (current[0]) {
          fixture.files(true, true);
          return true;
        }
        SystemClock.sleep(120);
      } while (SystemClock.uptimeMillis() < deadline);
      return false;
    } finally {
      runOnMainSync(activity::finish);
      waitForIdleSync();
    }
  }

  private static Set<Long> observedMainFrames(Context target, long marker, Set<Long> photos)
      throws Exception {
    // The URI-derived token is intentionally absent from shared diagnostics. Read only this
    // clone's private event files and keep the token inside the instrumented process.
    List<byte[]> snapshots = new ArrayList<>();
    synchronized (DiagnosticLog.FILES) {
      var folder = target.getFilesDir().toPath().resolve("diagnostics");
      for (String name : List.of("previous.jsonl", "events.jsonl")) {
        var path = folder.resolve(name);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
          byte[] bytes = input.readNBytes(DiagnosticExport.EVENT_FILE_LIMIT + 1);
          check(bytes.length <= DiagnosticExport.EVENT_FILE_LIMIT, "diagnostic-file-too-large");
          snapshots.add(bytes);
        }
      }
    }
    String session = null;
    long dropped = -1;
    var stages = new HashMap<Long, Integer>();
    for (byte[] bytes : snapshots) {
      for (String line : new String(bytes, StandardCharsets.UTF_8).split("\n")) {
        if (line.isEmpty()) continue;
        var event = new JSONObject(line);
        long request = event.optLong("request");
        String kind = event.optString("event");
        if (kind.equals("input.back") && request == marker) {
          session = event.getString("session");
          dropped = event.getLong("dropped");
        }
        if (session == null || !session.equals(event.optString("session"))) continue;
        if (event.optLong("dropped", -1) != dropped) return Set.of();
        int stage = stages.getOrDefault(request, 0);
        if (kind.equals("image.request")
            && event.optInt("scrolling") == 1
            && photos.contains(event.optLong("photo"))) stages.put(request, 1);
        else if (kind.equals("image.bind") && stage == 1) stages.put(request, 2);
        else if (kind.equals("image.draw") && stage == 2 && event.optBoolean("hardware"))
          stages.put(request, 3);
        else if (kind.equals("image.frame_commit") && stage == 3) stages.put(request, 4);
        else if (kind.equals("scroll.frame_commit") && stage == 4) stages.put(request, 5);
        else if (kind.equals("scroll.release")) stages.remove(request);
      }
    }
    stages.values().removeIf(stage -> stage != 5);
    return stages.keySet();
  }

  private static boolean currentBinding(View view, Set<Long> submitted) {
    if (view instanceof DiagnosticImageView image
        && image.isAttachedToWindow()
        && image.isShown()
        && image.isHardwareAccelerated()
        && image.getGlobalVisibleRect(new Rect())
        && image.getDrawable() instanceof BitmapDrawable drawable
        && drawable.getBitmap() != null
        && !drawable.getBitmap().isRecycled()) {
      Object tag = image.getTag();
      if (tag != null
          && tag.getClass().getName().equals("jp.nano.rawgallery.MainActivity$ImageLoad")) {
        try {
          var request = tag.getClass().getDeclaredField("request");
          request.setAccessible(true);
          if (submitted.contains(request.getLong(tag))) return true;
        } catch (ReflectiveOperationException unavailable) {
          return false;
        }
      }
    }
    if (view instanceof ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++) {
        if (currentBinding(group.getChildAt(i), submitted)) return true;
      }
    }
    return false;
  }

  private void respond(boolean pass, String line) {
    var result = new Bundle();
    result.putString("stream", line + "\n");
    finish(pass ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
  }
}
