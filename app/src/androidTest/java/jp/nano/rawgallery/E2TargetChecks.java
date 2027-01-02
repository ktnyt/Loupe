package jp.nano.rawgallery;

import static jp.nano.rawgallery.PhotoStorageChecks.require;

import android.app.Instrumentation;
import android.app.job.JobScheduler;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import jp.nano.rawgallery.PhotoStorageChecks.Fixture;
import org.json.JSONObject;

/** Runs last on CI's disposable loop disk. Two invocations share only durable app and card data. */
final class E2TargetChecks {
  private static final String BUCKET = "synthetic-target";
  private static final String JPEG = "E2_TARGET_0001.JPG", RAW = "E2_SPACE_0002.DNG";
  private static final long TAKEN = java.time.Instant.parse("2019-12-28T03:00:00Z").toEpochMilli();
  private final Instrumentation test;
  private final Context app;
  private final Fixture fixture;
  private final File cloud;
  private final PowerManager power;
  private boolean requestedWake;

  static String run(Instrumentation test, Bundle args) throws Exception {
    Context app = test.getTargetContext();
    String card = args.getString("virtualCard", "");
    require(
        app.getPackageName().equals("jp.nano.rawgallery.sd162")
            && "1".equals(shell(test, "getprop ro.kernel.qemu"))
            && card.matches("[a-f0-9]{4}-[a-f0-9]{4}")
            && card.equals(PhotoStorageChecks.secondaryVolume(app))
            && Environment.isExternalStorageManager()
            && !app.getSharedPreferences("e2_connection", 0).contains("connection"),
        "Only the isolated APK on the unconfigured disposable AVD may release synthetic media");
    var check = new E2TargetChecks(test, new Fixture(app, card, "e2-target-572"));
    if ("e2-target-start".equals(args.getString("mode"))) {
      check.seed();
      check.start();
      return "PASS e2-target-start approval, JobScheduler, screen-off interruption after one release, pause";
    }
    check.resume();
    return "PASS e2-target-resume screen-off JobService after force-stop, exact JPEG and synthetic RAW restore, document readback and retention, dispatch="
        + (check.requestedWake ? "shell-requested" : "automatic");
  }

  private E2TargetChecks(Instrumentation test, Fixture fixture) {
    this.test = test;
    this.fixture = fixture;
    app = test.getTargetContext();
    cloud = new File(app.getFilesDir(), "target-test-cloud");
    power = app.getSystemService(PowerManager.class);
  }

  private void seed() throws Exception {
    require(
        cloud.mkdir() && fixture.rows(fixture.secondary).isEmpty(),
        "New private cloud and empty fixture folder");
    require(PhotoStorage.select(app, fixture.secondary), "Select the owned loop volume");
    require(
        app.getSharedPreferences("e2_connection", 0).edit().putString("bucket", BUCKET).commit(),
        "Store synthetic destination");
    // A fresh AVD may be more than 99% empty. Allocate a bounded, private file on this loop disk.
    File card = PhotoStorage.requireWritable(app, fixture.secondary);
    File dir =
        Arrays.stream(app.getExternalFilesDirs(null))
            .filter(d -> d != null && d.toPath().startsWith(card.toPath()))
            .findFirst()
            .orElseThrow();
    try (var out = new FileOutputStream(new File(dir, "target-reservation"))) {
      byte[] block = new byte[1024 * 1024];
      for (int i = 0; i < 64 && card.getUsableSpace() > card.getTotalSpace() * 0.95; i++)
        out.write(block);
    }
    require(
        card.getUsableSpace() < card.getTotalSpace() * 0.99,
        "Room for a two-photo approval below 99%");
    var jpeg =
        PhotoStorageChecks.jpegWithCaptureTime(fixture, 0xff179992, TAKEN / 1000, TAKEN / 1000 + 1);
    var raw = ExifParityData.embedded(1, PhotoStorageChecks.jpeg(0xffc36620));
    fixture.insert(fixture.secondary, JPEG, jpeg, TAKEN);
    fixture.insert(
        fixture.secondary,
        RAW,
        raw,
        java.time.Instant.parse("2020-01-01T18:04:05Z").toEpochMilli());
    require(GalleryIndex.rebuild(app, true, () -> false), "Index both card files");
    var versions = new org.json.JSONArray();
    try (var store = E2Settings.openRecords(app)) {
      require(store.all().isEmpty(), "No other backup records on the isolated AVD");
      for (var candidate : E2AutoSync.candidates(app)) {
        var photo = candidate.photo();
        if (!fixture.secondary.equals(candidate.volume()) || !fixture.path.equals(photo.folder))
          continue;
        require(
            photo.taken > 0 && candidate.generation() > 0,
            "Indexed capture date and version: " + photo.name);
        require(photo.name.equals(JPEG) || photo.name.equals(RAW), "Owned synthetic filename");
        var body = photo.name.equals(JPEG) ? jpeg : raw;
        String key = E2AutoSync.key(candidate, BUCKET, Long.toString(candidate.generation()));
        var row =
            ArchiveStore.base(photo)
                .put("key", key)
                .put("provider", "idrive-e2")
                .put("bucket", BUCKET)
                .put("version", "original-" + key)
                .put("sha", E2Archive.sha256(body))
                .put("mime", RawFormats.mime(photo.name))
                .put("verifiedAt", System.currentTimeMillis());
        Files.write(new File(cloud, key).toPath(), body);
        versions.put(new JSONObject(row.toString()).put("state", "verified"));
        store.put(row, "verified");
      }
      require(store.verifiedKeys().size() == 2, "Exactly two synthetic backup receipts");
    }
    Files.write(
        new File(cloud, "versions.json").toPath(),
        versions.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var proposal = E2Target.prepare(app, () -> false);
    require(proposal.preview(99).count() == 2, "Both old card originals must be included");
    guards(proposal);
  }

  private void guards(E2Target.Proposal proposal) throws Exception {
    // No scheduler or cloud credentials. A stale delivery must not act on a cancelled request.
    var remote = new Remote();
    try (var store = new E2TargetStore(app)) {
      store.create("enough", proposal, 99);
      var goal = store.read();
      require(
          store.checkpoint(goal, 1, proposal.pins.get(0).bytes(), 1200, goal.goal(), 1, false),
          "Reaching the goal records a terminal state with the same write");
      try (var reopened = new E2TargetStore(app)) {
        require(
            reopened.read().phase() == E2Target.Phase.COMPLETE
                && !E2Target.execute(app, "enough", () -> false, remote)
                && reopened.read().done() == 1,
            "Lower free space does not reopen a completed request");
      }
      store.dismiss("enough");
      store.create("lost", proposal, 99);
      var last = store.read();
      require(
          store.checkpoint(last, last.count(), last.limit(), 2000, -1, last.count(), false)
              && store.read().phase() == E2Target.Phase.BLOCKED
              && store.read().free() < 0
              && store.read().done() == last.count()
              && store.read().bytes() == last.limit(),
          "A disconnect at the last commit must preserve progress with an unknown goal result");
      store.dismiss("lost");
      var restricted =
          new android.content.ContextWrapper(app) {
            @Override
            public int checkSelfPermission(String permission) {
              return android.Manifest.permission.ACCESS_MEDIA_LOCATION.equals(permission)
                  ? android.content.pm.PackageManager.PERMISSION_DENIED
                  : super.checkSelfPermission(permission);
            }
          };
      store.create("hidden", proposal, 99);
      store.checkpoint(store.read(), 0, 0, 0, goal.free(), 1, true);
      require(
          !E2Target.execute(restricted, "hidden", () -> false, remote)
              && store.read().phase() == E2Target.Phase.BLOCKED
              && store.read().pending()
              && store.read().done() == 0,
          "A hidden media row cannot count as a release");
      require(E2Target.status(restricted).unresolved(), "Unconfirmed result remains visible");
      try {
        store.dismiss("hidden");
        throw new AssertionError("Unconfirmed result cannot be erased");
      } catch (IllegalStateException expected) {
        require(store.read().pending(), "Pending receipt survives dismissal");
      }
      require(
          !E2Target.status(app).unresolved() && store.read().done() == 0,
          "Visible original is retained");
      store.dismiss("hidden");
      store.create("cancel", proposal, 99);
      E2Target.cancel(app, "cancel");
      require(
          !E2Target.execute(app, "cancel", () -> false, remote)
              && store.read().phase() == E2Target.Phase.CANCELLED,
          "Cancelled work stays cancelled");
      store.dismiss("cancel");
      store.create("changed", proposal, 99);
      require(!E2Target.execute(app, "cancel", () -> false, remote), "Reject stale token");
      // A version that changes after approval may not be substituted or skipped.
      String key = proposal.pins.get(0).key();
      try (var records = E2Settings.openRecords(app)) {
        var row = records.get(key);
        records.put(new JSONObject(row.toString()).put("version", "replacement"), "verified");
        require(
            !E2Target.execute(app, "changed", () -> false, remote)
                && store.read().phase() == E2Target.Phase.BLOCKED,
            "Changed version blocks the job");
        records.put(row, "verified");
      }
      store.dismiss("changed");
      require(
          remote.downloaded.isEmpty() && fixture.rows(fixture.secondary).size() == 2,
          "Cancelled and changed plans never touch the originals");
    }
  }

  private final class Remote implements E2Space.Remote {
    private final E2CatalogChecks.Bucket catalog = new E2CatalogChecks.Bucket();
    private final Map<String, JSONObject> originals = new ConcurrentHashMap<>();
    private final java.util.Set<String> downloaded = ConcurrentHashMap.newKeySet();

    Remote() throws Exception {
      // The published versions stay independent of local receipt changes across a force-stop.
      var pinned =
          new org.json.JSONArray(
              new String(
                  Files.readAllBytes(new File(cloud, "versions.json").toPath()),
                  java.nio.charset.StandardCharsets.UTF_8));
      for (int index = 0; index < pinned.length(); index++) {
        var row = pinned.getJSONObject(index);
        String key = row.getString("key");
        require(
            key.matches("[0-9a-f]{32}") && BUCKET.equals(row.getString("bucket")),
            "Synthetic receipt");
        originals.put(key, row);
      }
      require(originals.size() == 2, "Only the two pinned versions may be served");
      E2RecoveryCatalog.publish(catalog, BUCKET, List.copyOf(originals.values()));
    }

    public E2RecoveryCatalog.Storage catalog() {
      return catalog;
    }

    byte[] original(JSONObject row) throws Exception {
      String key = row.getString("key");
      require(E2RecoveryCatalog.sameOriginal(originals.get(key), row), "Exact synthetic version");
      var body = Files.readAllBytes(new File(cloud, key).toPath());
      require(E2Archive.sha256(body).equals(row.getString("sha")), "Version checksum");
      return body;
    }

    public File fetch(JSONObject row) throws Exception {
      require(!power.isInteractive(), "Worker download must occur with the screen off");
      byte[] body = original(row);
      downloaded.add(row.getString("name"));
      File dir = Files.createTempDirectory(app.getCacheDir().toPath(), "e2-export-").toFile();
      return Files.write(new File(dir, "original").toPath(), body).toFile();
    }

    public void confirm(JSONObject row) throws Exception {
      require(!power.isInteractive(), "Release must occur with the screen off");
      original(row);
    }
  }

  private void start() throws Exception {
    open();
    var slider =
        PhotoStorageChecks.awaitNode(
            test.getUiAutomation(),
            n -> n.getRangeInfo() != null && n.getRangeInfo().getMax() == 99);
    var control = new Bundle();
    control.putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 99);
    require(
        slider.performAction(
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.getId(), control),
        "Set free-space goal");
    capture("review", "解放条件を確認");
    tap("解放条件を確認");
    capture("confirmation", "今回だけ開始");
    require(E2Target.status(app) == null, "Review must not grant approval");
    tap("今回だけ開始");
    capture("waiting", "一時停止");
    tap("中止");
    capture("cancel", "中止する");
    tap("戻る");
    tap("一時停止");
    offScreen(
        () -> {
          long until = SystemClock.elapsedRealtime() + 5000;
          while (E2Target.status(app).phase() != E2Target.Phase.PAUSED
              && SystemClock.elapsedRealtime() < until) SystemClock.sleep(50);
          require(
              E2Target.status(app).phase() == E2Target.Phase.PAUSED,
              "Leaving immediately keeps pause");
        });
    // Returning to the existing task need not create a new activity.
    app.startActivity(intent());
    tap("再開");
    await("一時停止");
    var run = E2Target.status(app);
    require(run.count() == 2 && run.done() == 0 && run.percent() == 99, "Exact approved inventory");
    verifyJob(run.id());
    var notice =
        java.util.Arrays.stream(
                app.getSystemService(android.app.NotificationManager.class)
                    .getActiveNotifications())
            .map(n -> n.getNotification())
            .filter(n -> "space_target".equals(n.getChannelId()))
            .findFirst()
            .orElseThrow(() -> new AssertionError("Charging wait notification missing"));
    require(
        notice
                .extras
                .getCharSequence(android.app.Notification.EXTRA_TEXT)
                .toString()
                .contains("充電待ち")
            && notice.actions != null
            && notice.actions.length == 1
            && "一時停止".contentEquals(notice.actions[0].title),
        "Actionable charging wait notification");
    tap("閉じる");
    var remote = new Remote();
    offScreen(
        () -> {
          boolean retry =
              E2Target.execute(
                  app,
                  run.id(),
                  () -> {
                    var progress = E2TargetRun.progress(run.id());
                    return progress != null && progress.done() == 1;
                  },
                  remote);
          require(retry, "Interrupted worker requests retry");
        });
    require(
        remote.downloaded.equals(java.util.Set.of(JPEG)),
        "Oldest JPEG alone was fetched before interruption");
    require(
        fixture.rows(fixture.secondary).size() == 1 && E2Target.status(app).done() == 1,
        "Interrupt after one physical removal");
    notice.actions[0].actionIntent.send();
    var deadline = SystemClock.elapsedRealtime() + 8000;
    while (E2Target.status(app).phase() != E2Target.Phase.PAUSED
        && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(60);
    open();
    capture("paused", "再開");
    require(
        E2Target.status(app).phase() == E2Target.Phase.PAUSED, "Pause persisted before force stop");
    Files.write(
        new File(cloud, "prior-token").toPath(),
        run.id().getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  private void resume() throws Exception {
    String prior =
        new String(
            Files.readAllBytes(new File(cloud, "prior-token").toPath()),
            java.nio.charset.StandardCharsets.UTF_8);
    var paused = E2Target.status(app);
    require(
        paused.phase() == E2Target.Phase.PAUSED && paused.done() == 1 && paused.count() == 2,
        "Durable paused progress");
    require(
        fixture.rows(fixture.secondary).size() == 1,
        "Force stop did not release a second original");
    var remote = new Remote();
    open();
    capture("restarted", "再開");
    tap("再開");
    await("一時停止");
    var resumed = E2Target.status(app);
    require(
        !prior.equals(resumed.id()) && resumed.done() == 1,
        "Resume creates a fresh token and keeps the cursor");
    verifyJob(resumed.id());
    // Replay the crash window after physical removal, before accounting. The archived receipt
    // and its preview survived force-stop. Only that evidence may advance the pending cursor.
    try (var store = new E2TargetStore(app)) {
      var task = store.read();
      require(task.checkedUntil() == 1, "First verified group ended at the interrupted cursor");
      store.checkpoint(task, 0, 0, task.elapsed(), task.free(), 1, true);
    }
    tap("閉じる");
    // Only the isolated build supplies this service factory. A normal APK cannot install a remote.
    var transport = Class.forName("jp.nano.rawgallery.IsolatedTargetFactory").getField("remote");
    transport.set(null, remote);
    try {
      offScreen(this::awaitJob);
    } finally {
      transport.set(null, null);
    }
    var result = E2Target.status(app);
    require(
        result.phase() == E2Target.Phase.COMPLETE
            && result.done() == 2
            && result.bytes() == result.limit(),
        "Finished both originals once");
    require(
        fixture.rows(fixture.secondary).isEmpty(), "No pending, trashed or live SD rows remain");
    require(
        remote.downloaded.equals(java.util.Set.of(RAW)),
        "Only the uncommitted RAW was retrieved again");
    open();
    capture("complete", "結果を閉じる");
    try (var store = E2Settings.openRecords(app)) {
      var released = store.all();
      require(released.size() == 2, "Both receipts survive physical deletion");
      for (var row : released) {
        require(E2Cleanup.released(row), "Durable release receipt");
        var picture = E2Cleanup.galleryPhoto(row);
        var archived = E2SpaceChecks.verifyPreview(app, row.getString("key"), picture);
        var fetched = new java.util.concurrent.atomic.AtomicBoolean();
        var restored =
            OriginalCache.obtain(
                app,
                archived,
                null,
                (receipt, partial, transfer) -> {
                  fetched.set(true);
                  Files.write(partial.toPath(), remote.original(receipt));
                });
        require(fetched.get(), "Recover from the pinned cloud copy after the card row is gone");
        File local = new File(restored.uri.getPath());
        try {
          require(
              Arrays.equals(remote.original(row), Files.readAllBytes(local.toPath())),
              "All restored bytes match " + picture.name);
          E2ExportDiagnosticChecks.restoreReleased(
              app,
              new E2Photos.PreparedRestore(local, row.getLong("size"), row.getString("sha")),
              remote.original(row));
        } finally {
          Files.deleteIfExists(local.toPath());
        }
      }
    }
    try (var store = new E2TargetStore(app)) {
      var finished = store.read();
      var proposal =
          new E2Target.Proposal(
              finished.volume(),
              finished.epoch(),
              finished.bucket(),
              java.time.ZoneId.of(finished.zone()),
              finished.days(),
              finished.total(),
              0,
              store.pins(finished));
      tap("結果を閉じる");
      var until = SystemClock.elapsedRealtime() + 5000;
      while (store.read() != null && SystemClock.elapsedRealtime() < until) SystemClock.sleep(50);
      // Model process death after the receipt is durable and cancellation before rescheduling.
      store.create("cancel-pending", proposal, 99);
      store.checkpoint(store.read(), 0, 0, 0, 0, 1, true);
      E2Target.cancel(app, "cancel-pending");
      var resultAfterCancel = E2Target.status(app);
      require(
          resultAfterCancel.phase() == E2Target.Phase.CANCELLED
              && !resultAfterCancel.unresolved()
              && resultAfterCancel.done() == 1
              && resultAfterCancel.bytes() == proposal.pins.get(0).bytes()
              && !E2Target.execute(app, "cancel-pending", () -> false, remote)
              && E2Target.status(app).done() == 1,
          "Cancellation reconciles the single pending release without restarting");
      store.dismiss("cancel-pending");
    }
  }

  private void verifyJob(String token) {
    var job = app.getSystemService(JobScheduler.class).getPendingJob(E2TargetJob.ID);
    require(
        job != null
            && job.getService().getClassName().equals(E2TargetJob.class.getName())
            && job.isRequireCharging()
            && job.isUserInitiated()
            && job.getRequiredNetwork().hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            && job.getRequiredNetwork()
                .hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            && token.equals(E2TargetJob.token(app)),
        "Real scheduler has approved charging and Wi-Fi job");
  }

  private void awaitJob() throws Exception {
    shell(test, "dumpsys battery reset");
    shell(test, "dumpsys battery set ac 1");
    long started = SystemClock.elapsedRealtime();
    String forced = "";
    while (SystemClock.elapsedRealtime() - started < 75000) {
      var state = E2Target.status(app);
      if (state.phase() == E2Target.Phase.COMPLETE) return;
      if (state.phase() != E2Target.Phase.WAITING && state.phase() != E2Target.Phase.RUNNING) break;
      if (forced.isEmpty()
          && state.phase() == E2Target.Phase.WAITING
          && SystemClock.elapsedRealtime() - started > 40000) {
        // Wake only the disposable application's job. The service still checks the real AVD
        // conditions.
        requestedWake = true;
        forced =
            "requested "
                + shell(test, "cmd jobscheduler run -f jp.nano.rawgallery.sd162 " + E2TargetJob.ID);
      }
      SystemClock.sleep(200);
    }
    var state = E2Target.status(app);
    var cm = app.getSystemService(android.net.ConnectivityManager.class);
    var caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
    throw new AssertionError(
        "AVD worker did not complete: "
            + state.phase()
            + ", "
            + state.message()
            + ", charging="
            + app.getSystemService(android.os.BatteryManager.class).isCharging()
            + ", wifi="
            + (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
            + ", validated="
            + (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            + ", unmetered="
            + (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            + ", scheduler="
            + forced);
  }

  private interface WhileAsleep {
    void run() throws Exception;
  }

  private void offScreen(WhileAsleep task) throws Exception {
    shell(test, "input keyevent KEYCODE_HOME");
    shell(test, "input keyevent KEYCODE_SLEEP");
    try {
      long deadline = SystemClock.elapsedRealtime() + 5000;
      while (power.isInteractive() && SystemClock.elapsedRealtime() < deadline)
        SystemClock.sleep(40);
      require(!power.isInteractive(), "AVD display off before worker");
      task.run();
    } finally {
      shell(test, "input keyevent KEYCODE_WAKEUP");
      shell(test, "wm dismiss-keyguard");
      var keyguard = app.getSystemService(android.app.KeyguardManager.class);
      long until = SystemClock.elapsedRealtime() + 5000;
      while ((!power.isInteractive() || keyguard.isKeyguardLocked())
          && SystemClock.elapsedRealtime() < until) SystemClock.sleep(50);
      require(power.isInteractive() && !keyguard.isKeyguardLocked(), "Disposable AVD awake");
    }
  }

  private Intent intent() {
    return new Intent(app, E2TargetActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
  }

  private void open() {
    test.startActivitySync(intent());
  }

  private AccessibilityNodeInfo await(String label) throws Exception {
    try {
      return PhotoStorageChecks.awaitStorageControl(
          test.getUiAutomation(),
          node ->
              PhotoStorageChecks.hasText(node, label)
                  && node.isEnabled()
                  && node.isVisibleToUser());
    } catch (PhotoStorageChecks.CheckFailure absent) {
      var state = E2Target.status(app);
      throw new PhotoStorageChecks.CheckFailure(
          "Expected target control: "
              + label
              + ", phase="
              + (state == null ? "none" : state.phase())
              + ", awake="
              + power.isInteractive());
    }
  }

  private void tap(String label) throws Exception {
    await(label);
    test.getUiAutomation().waitForIdle(200, 4000);
    var node = await(label);
    var bounds = new Rect();
    node.getBoundsInScreen(bounds);
    require(!bounds.isEmpty(), "Visible action " + label);
    shell(test, "input tap " + bounds.centerX() + " " + bounds.centerY());
  }

  private void capture(String name, String action) throws Exception {
    await(action);
    SystemClock.sleep(850);
    await(action);
    // The accessibility window can precede the composited frame on a cold start.
    long deadline = SystemClock.elapsedRealtime() + 6000;
    Bitmap screen;
    while (true) {
      screen = test.getUiAutomation().takeScreenshot();
      if (screen != null && painted(screen)) break;
      if (screen != null) screen.recycle();
      if (SystemClock.elapsedRealtime() >= deadline)
        throw new PhotoStorageChecks.CheckFailure("Missing rendered frame: " + name);
      SystemClock.sleep(150);
      await(action);
    }
    try (var out = new FileOutputStream(new File(app.getCacheDir(), "target-" + name + ".png"))) {
      require(
          screen.compress(Bitmap.CompressFormat.PNG, 100, out), "Composed display capture " + name);
    } finally {
      screen.recycle();
    }
  }

  private static boolean painted(Bitmap frame) {
    int dark = 0, light = 0;
    for (int y = frame.getHeight() / 10; y < frame.getHeight() * 9 / 10; y += 8)
      for (int x = frame.getWidth() / 10; x < frame.getWidth() * 9 / 10; x += 8) {
        int v = android.graphics.Color.green(frame.getPixel(x, y));
        if (v < 90) dark++;
        if (v > 150) light++;
      }
    return dark > 50 && light > 50;
  }

  private static String shell(Instrumentation test, String command) throws Exception {
    try (var input =
        new ParcelFileDescriptor.AutoCloseInputStream(
            test.getUiAutomation().executeShellCommand(command))) {
      return new java.io.BufferedReader(
              new java.io.InputStreamReader(input, java.nio.charset.StandardCharsets.UTF_8))
          .lines()
          .collect(java.util.stream.Collectors.joining("\n"))
          .trim();
    }
  }
}
