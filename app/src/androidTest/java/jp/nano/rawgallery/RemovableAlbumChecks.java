package jp.nano.rawgallery;

import android.app.Instrumentation;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.os.storage.StorageManager;
import android.provider.MediaStore;
import android.view.KeyEvent;
import android.view.View;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

/** Real MediaStore albums on the CI AVD's loop-backed removable volume. */
final class RemovableAlbumChecks {
  private static final String DISCONNECTED = "SDカードの接続待ち";
  private static final String WAITING = "接続後に開きます";

  private record Card(String id, String volume) {}

  static final class DeletionFailure extends AssertionError {
    final String detail;

    DeletionFailure(String detail, AssertionError cause) {
      super("Removable album deletion", cause);
      this.detail = detail;
    }
  }

  static String run(Instrumentation test, boolean legacy, boolean capture) throws Exception {
    Context app = test.getTargetContext();
    Card card = guardedCard(test, app);
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    String camera = "Pictures/CameraSync/Loupe-Album-" + suffix + "/";
    String dcim = "DCIM/Loupe-DCIM-" + suffix + "/";
    String primary = "Pictures/Loupe-Primary-" + suffix + "/";
    long now = System.currentTimeMillis();
    MainActivity activity = null;
    List<Uri> owned = new ArrayList<>();
    boolean remount = false;
    long absentMillis;
    long recoveredMillis;
    Throwable testFailure = null;
    try {
      Uri first = insert(app, owned, card.volume(), camera, 1, now);
      Uri second = insert(app, owned, card.volume(), camera, 2, now - 60_000);
      Uri other = insert(app, owned, card.volume(), dcim, 3, now - 120_000);
      insert(app, owned, MediaStore.VOLUME_EXTERNAL_PRIMARY, primary, 4, now - 180_000);
      require(
          mediaIds(app, card.volume(), camera).equals(ids(first, second)),
          "initial merged MediaStore query must contain exactly the two owned CameraSync rows");
      activity =
          (MainActivity)
              test.startActivitySync(
                  new Intent(app, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      // Detach the MediaStore observer so only StorageVolumeCallback can refresh on eject/remount.
      GalleryScreenChecks.finishInitialIndex(test, activity);
      refresh(test, activity);
      require(
          new PhotoRepository(app).scanWithVolumes("すべて", null, 0, () -> true) == null,
          "an obsolete traversal cannot return a partial inventory");
      try (GalleryIndex index = new GalleryIndex(app)) {
        var db = index.getReadableDatabase();
        require(
            GalleryIndex.containsAlbumOn(
                db, camera, card.volume(), GalleryRemount.Access.read(app)),
            "the selected folder is readable on the current card");
        require(
            GalleryIndex.containsAlbumOn(
                db,
                camera,
                card.volume(),
                new GalleryRemount.Access(true, false, false, false, Set.of())),
            "photo album needs no video access");
        require(
            !GalleryIndex.containsAlbumOn(
                db,
                camera,
                card.volume(),
                new GalleryRemount.Access(false, false, false, false, Set.of())),
            "a revoked grant cannot release the tap");
        require(
            GalleryIndex.containsAlbumOn(
                db,
                camera,
                card.volume(),
                new GalleryRemount.Access(false, false, true, false, Set.of()),
                app.getContentResolver()),
            "individually visible MediaStore rows can release the tap");
      }
      Point cameraPosition = tile(test, activity, camera, 2, false);
      Point dcimPosition = tile(test, activity, dcim, 1, false);
      Point primaryPosition = tile(test, activity, primary, 1, false);
      if (capture) capture(test, activity, "mounted");

      long started = SystemClock.elapsedRealtime();
      remount = true;
      shell(test, "sm unmount " + card.id());
      await(() -> !MediaStore.getExternalVolumeNames(app).contains(card.volume()), "card unmount");
      require(
          mediaIds(app, card.volume(), camera).isEmpty(), "unmounted rows hidden by MediaStore");
      require(mediaIds(app, card.volume(), dcim).isEmpty(), "unmounted DCIM hidden by MediaStore");
      if (legacy) {
        refresh(test, activity);
        tile(test, activity, camera, 0, false);
        tile(test, activity, dcim, 0, false);
      } else {
        require(
            cameraPosition.equals(tile(test, activity, camera, 2, true)),
            "unavailable CameraSync tile stays in its original position");
        require(
            dcimPosition.equals(tile(test, activity, dcim, 1, true)),
            "unavailable DCIM tile stays in its original position");
      }
      Point primaryWhileUnmounted = tile(test, activity, primary, 1, false);
      require(
          legacy || primaryPosition.equals(primaryWhileUnmounted),
          "primary tile stays in its original position during card unmount");
      absentMillis = SystemClock.elapsedRealtime() - started;
      if (capture) capture(test, activity, legacy ? "legacy-unmounted" : "unmounted");

      if (!legacy) {
        tapAlbum(test, activity, camera);
        require(
            cameraPosition.equals(tile(test, activity, camera, 2, WAITING)),
            "only the tapped CameraSync tile waits in place");
        require(
            dcimPosition.equals(tile(test, activity, dcim, 1, DISCONNECTED)),
            "DCIM stays idle while CameraSync waits");
        if (capture) capture(test, activity, "waiting");
      }

      started = SystemClock.elapsedRealtime();
      // Keep the remounted index unpublished until the selected tile reflects the new mount.
      CountDownLatch publish = new CountDownLatch(1);
      if (!legacy) GalleryIndex.WORKER.submit(() -> publish.await(20, TimeUnit.SECONDS));
      try {
        mount(test, app, card);
        remount = false;
        if (!legacy) {
          MainActivity waitingActivity = activity;
          await(
              () -> {
                AtomicBoolean checkingPhotos = new AtomicBoolean();
                TagDetailChecks.ui(
                    test,
                    () -> {
                      String status =
                          (String) RankingResultChecks.get(waitingActivity, "pendingAlbumStatus");
                      checkingPhotos.set(
                          status != null
                              && status.startsWith("写真を確認中")
                              && ExpressiveUiChecks.description(
                                      waitingActivity.getWindow().getDecorView(),
                                      "アルバム、" + camera + "、" + status)
                                  != null
                              && (boolean) RankingResultChecks.get(waitingActivity, "albumHome"));
                    });
                return checkingPhotos.get();
              },
              "mounted card shows progress while the index is still blocked");
          if (capture) capture(test, activity, "indexing");
          // Hold durable publication behind the latch while browsing a real MediaStore scan.
          await(
              () -> mediaIds(app, card.volume(), camera).equals(ids(first, second)),
              "both MediaStore rows are readable before folder completion");
          long generation = GalleryRemount.state.generation();
          try (var catalog = new GalleryIndex(app)) {
            var db = catalog.getReadableDatabase();
            new PhotoRepository(app)
                .scanWithVolumes(
                    "すべて",
                    null,
                    0,
                    () -> false,
                    null,
                    GalleryIndex.mountedReader(
                        app,
                        db,
                        GalleryRemount.Access.read(app),
                        GalleryRemount.inventory(app),
                        generation,
                        0,
                        () -> false));
            awaitAlbum(test, activity, camera, ids(first, second));
            if (capture) capture(test, activity, "provisional");
            require(
                GalleryRemount.state.pending() && catalog.load(camera, "すべて").photos.isEmpty(),
                "first tap opens the provisional album without replacing the durable gallery");
          } finally {
            EarlyGallery.clearMounted(app, generation);
          }
        }
      } finally {
        publish.countDown();
      }
      await(
          () -> mediaIds(app, card.volume(), camera).equals(ids(first, second)),
          "same two distinct MediaStore rows return");
      require(
          mediaIds(app, card.volume(), dcim).equals(ids(other)),
          "same DCIM MediaStore row returns");
      if (legacy) {
        refresh(test, activity);
      } else {
        awaitAlbum(test, activity, camera, ids(first, second));
        if (capture) GalleryWaitChecks.run(test, activity);
        test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
      }
      List<Point> recoveredPositions =
          List.of(
              tile(test, activity, camera, 2, false),
              tile(test, activity, dcim, 1, false),
              tile(test, activity, primary, 1, false));
      require(
          legacy
              || List.of(cameraPosition, dcimPosition, primaryPosition).equals(recoveredPositions),
          "remount restores tiles in their original positions");
      recoveredMillis = SystemClock.elapsedRealtime() - started;
      if (capture) capture(test, activity, "recovered");

      delete(app, owned, first);
      refresh(test, activity);
      tile(test, activity, camera, 1, false);
      require(
          mediaIds(app, card.volume(), camera).equals(ids(second)), "one CameraSync row remains");
      long lastDeletionStarted = SystemClock.elapsedRealtimeNanos();
      delete(app, owned, second);
      delete(app, owned, other);
      refresh(test, activity);
      deletedTile(test, activity, card, camera, "camera", lastDeletionStarted);
      deletedTile(test, activity, card, dcim, "dcim", lastDeletionStarted);
      tile(test, activity, primary, 1, false);
      if (capture) capture(test, activity, "deleted");
    } catch (Throwable failure) {
      testFailure = failure;
      throw failure;
    } finally {
      try {
        if (activity != null) test.runOnMainSync(activity::finish);
        if (remount) {
          mount(test, app, card);
          await(
              () -> ownedRowsReadable(app, owned, card.volume(), camera, dcim),
              "owned rows return for cleanup");
        }
        for (Uri uri : List.copyOf(owned)) delete(app, owned, uri);
        GalleryIndex.WORKER
            .submit(() -> GalleryIndex.rebuild(app, true, () -> false))
            .get(30, TimeUnit.SECONDS);
      } catch (Throwable cleanup) {
        if (testFailure == null) throw cleanup;
        testFailure.addSuppressed(cleanup);
      }
    }
    return "PASS removable album: "
        + (legacy ? "forced refresh" : "storage volume callback")
        + ", mounted counts 2+1, unmounted "
        + (legacy
            ? "both card albums gone"
            : "both card albums tappable, selected album opens on remount")
        + " in "
        + absentMillis
        + "ms, remounted original unique rows with enabled counts 2+1 in "
        + recoveredMillis
        + "ms, successful deletion changes 2 to 1 to absent; primary stays visible.\n";
  }

  private static Card guardedCard(Instrumentation test, Context app) throws Exception {
    require(
        BuildConfig.DEBUG && ("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE)),
        "the removable album fixture requires a debug AVD");
    UsbManager usb = app.getSystemService(UsbManager.class);
    require(usb != null && usb.getDeviceList().isEmpty(), "no attached USB devices are allowed");
    List<String> mounted =
        shell(test, "sm list-volumes public")
            .lines()
            .filter(line -> line.contains(" mounted "))
            .toList();
    require(
        mounted.size() == 1
            && mounted.get(0).matches("public:7,[0-9]+ mounted [0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}"),
        "exactly one mounted loop-backed public volume is required");
    String[] fields = mounted.get(0).split(" ");
    String volume = fields[2].toLowerCase(Locale.ROOT);
    StorageManager storage = app.getSystemService(StorageManager.class);
    require(
        storage.getStorageVolumes().stream()
            .anyMatch(
                v ->
                    v.isRemovable()
                        && !v.isPrimary()
                        && !v.isEmulated()
                        && Environment.MEDIA_MOUNTED.equals(v.getState())
                        && volume.equals(v.getMediaStoreVolumeName())),
        "the exact loop volume must be writable removable MediaStore");
    return new Card(fields[0], volume);
  }

  private static void mount(Instrumentation test, Context app, Card card) throws Exception {
    shell(test, "sm mount " + card.id());
    await(() -> MediaStore.getExternalVolumeNames(app).contains(card.volume()), "card remount");
  }

  private static String shell(Instrumentation test, String command) throws Exception {
    try (var input =
        new ParcelFileDescriptor.AutoCloseInputStream(
            test.getUiAutomation().executeShellCommand(command))) {
      return new String(input.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static Uri insert(
      Context app, List<Uri> owned, String volume, String folder, int number, long taken)
      throws Exception {
    var resolver = app.getContentResolver();
    ContentValues values = new ContentValues();
    values.put(MediaStore.MediaColumns.DISPLAY_NAME, "Fixture-" + number + ".jpg");
    values.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
    values.put(MediaStore.MediaColumns.RELATIVE_PATH, folder);
    values.put(MediaStore.Images.Media.DATE_TAKEN, taken);
    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
    Uri uri = resolver.insert(MediaStore.Images.Media.getContentUri(volume), values);
    require(uri != null, "owned JPEG insert");
    owned.add(uri);
    Bitmap bitmap = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888);
    try (var output = resolver.openOutputStream(uri)) {
      bitmap.eraseColor(0xff262448 + number * 0x00141715);
      require(
          output != null && bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output),
          "owned JPEG write");
    } finally {
      bitmap.recycle();
    }
    values.clear();
    values.put(MediaStore.MediaColumns.IS_PENDING, 0);
    require(resolver.update(uri, values, null, null) == 1, "owned JPEG publish");
    return uri;
  }

  private static void delete(Context app, List<Uri> owned, Uri uri) {
    require(app.getContentResolver().delete(uri, null, null) == 1, "owned JPEG delete");
    owned.remove(uri);
  }

  private static Set<Long> ids(Uri... uris) {
    Set<Long> ids = new HashSet<>();
    for (Uri uri : uris) require(ids.add(ContentUris.parseId(uri)), "unique fixture IDs");
    return ids;
  }

  private static boolean ownedRowsReadable(
      Context app, List<Uri> owned, String volume, String camera, String dcim) {
    Set<Long> visible = mediaIds(app, volume, camera);
    visible.addAll(mediaIds(app, volume, dcim));
    return owned.stream()
        .filter(uri -> volume.equals(uri.getPathSegments().get(0)))
        .map(ContentUris::parseId)
        .allMatch(visible::contains);
  }

  private static Set<Long> mediaIds(Context app, String volume, String folder) {
    Set<Long> ids = new HashSet<>();
    try (var cursor =
        app.getContentResolver()
            .query(
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL),
                new String[] {MediaStore.MediaColumns._ID},
                MediaStore.MediaColumns.VOLUME_NAME
                    + "=? AND "
                    + MediaStore.MediaColumns.RELATIVE_PATH
                    + "=? AND "
                    + MediaStore.MediaColumns.MIME_TYPE
                    + "=?",
                new String[] {volume, folder, "image/jpeg"},
                null)) {
      require(cursor != null, "MediaStore query returned a cursor");
      while (cursor.moveToNext()) require(ids.add(cursor.getLong(0)), "duplicate MediaStore ID");
    }
    return ids;
  }

  private static void refresh(Instrumentation test, MainActivity activity) throws Exception {
    var refresh = MainActivity.class.getDeclaredMethod("refreshIndex", boolean.class);
    refresh.setAccessible(true);
    TagDetailChecks.ui(
        test,
        () -> {
          try {
            refresh.invoke(activity, true);
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        });
    GalleryIndex.WORKER.submit(() -> {}).get(30, TimeUnit.SECONDS);
    test.waitForIdleSync();
    GalleryScreenChecks.settle(test, activity);
  }

  private static void deletedTile(
      Instrumentation test,
      MainActivity activity,
      Card card,
      String folder,
      String stage,
      long started) {
    try {
      tile(test, activity, folder, 0, false);
      require(mediaIds(activity, card.volume(), folder).isEmpty(), "owned rows deleted");
    } catch (AssertionError failure) {
      StringBuilder detail = new StringBuilder("last deletion ").append(stage);
      try (GalleryIndex index = new GalleryIndex(activity);
          var summary =
              index
                  .getReadableDatabase()
                  .rawQuery(
                      "SELECT (SELECT count(*) FROM photos WHERE album_folder=?1), (SELECT"
                          + " expires_at FROM removable_albums WHERE folder=?1 AND volume=?2)",
                      new String[] {folder, card.volume()})) {
        detail.append(", provider rows=");
        try {
          detail.append(mediaIds(activity, card.volume(), folder).size());
        } catch (RuntimeException | AssertionError diagnosticFailure) {
          failure.addSuppressed(diagnosticFailure);
          detail.append("unavailable");
        }
        if (summary.moveToFirst()) {
          detail.append(", indexed photos=").append(summary.getInt(0));
          detail.append(", summary remaining ms=");
          detail.append(
              summary.isNull(1) ? "none" : summary.getLong(1) - System.currentTimeMillis());
        }
        detail.append(", remount pending=").append(GalleryRemount.state.pending());
        byte[] observations = StorageDiagnostics.snapshot(activity);
        if (observations != null) {
          detail.append(", removable scans=");
          for (String line : new String(observations, StandardCharsets.UTF_8).split("\n")) {
            JSONObject row = new JSONObject(line);
            if (row.optLong("ns") < started
                || !"storage.media_query".equals(row.optString("event"))
                || row.optBoolean("primary")) continue;
            detail
                .append(StorageDiagnostics.Outcome.valueOf(row.getString("query")))
                .append('/')
                .append(StorageDiagnostics.Outcome.valueOf(row.getString("validation")))
                .append('/')
                .append(row.getInt("gallery_media_entries"))
                .append(' ');
          }
        }
      } catch (Exception | AssertionError diagnosticFailure) {
        failure.addSuppressed(diagnosticFailure);
      }
      throw new DeletionFailure(detail.toString(), failure);
    }
  }

  private static void tapAlbum(Instrumentation test, MainActivity activity, String folder)
      throws Exception {
    Rect bounds = new Rect();
    TagDetailChecks.ui(
        test,
        () -> {
          View cell =
              ExpressiveUiChecks.description(
                  activity.getWindow().getDecorView(), "アルバム、" + folder + "、" + DISCONNECTED);
          require(cell != null && cell.getGlobalVisibleRect(bounds), "visible album tap target");
        });
    shell(test, "input tap " + bounds.centerX() + " " + bounds.centerY());
  }

  private static void awaitAlbum(
      Instrumentation test, MainActivity activity, String folder, Set<Long> expected)
      throws Exception {
    AlbumTagEntryChecks.waitFor(
        test,
        "remount automatically opens the tapped CameraSync album with both fixture photos",
        () -> {
          if ((boolean) RankingResultChecks.get(activity, "albumHome")
              || !folder.equals(RankingResultChecks.get(activity, "albumFolder"))) return false;
          List<?> photos = (List<?>) RankingResultChecks.get(activity, "photos");
          ThumbnailCell first =
              GalleryScreenChecks.firstPhoto((View) RankingResultChecks.get(activity, "grid"));
          if (first == null || !first.isShown() || photos.size() != expected.size()) return false;
          Set<Long> shown = new HashSet<>();
          for (Object photo : photos)
            shown.add(ContentUris.parseId(((PhotoRepository.Photo) photo).uri));
          return shown.equals(expected);
        });
  }

  private static Point tile(
      Instrumentation test, MainActivity activity, String folder, int count, boolean unavailable) {
    return tile(test, activity, folder, count, unavailable ? DISCONNECTED : count + "枚");
  }

  private static Point tile(
      Instrumentation test, MainActivity activity, String folder, int count, String status) {
    String label = "アルバム、" + folder + "、" + status;
    if (count == 0) {
      await(
          () -> {
            var absent = new AtomicBoolean();
            TagDetailChecks.ui(
                test,
                () -> {
                  List<?> albums = (List<?>) RankingResultChecks.get(activity, "shownAlbums");
                  absent.set(
                      albums != null
                          && albums.stream()
                              .map(GalleryIndex.Album.class::cast)
                              .noneMatch(album -> folder.equals(album.folder)));
                });
            return absent.get();
          },
          "deleted or legacy-unmounted album absent from Album list: " + folder);
      return null;
    }
    var position = new AtomicReference<Point>();
    await(
        () -> {
          TagDetailChecks.ui(
              test,
              () -> {
                View root = activity.getWindow().getDecorView();
                View cell = ExpressiveUiChecks.description(root, label);
                List<?> albums = (List<?>) RankingResultChecks.get(activity, "shownAlbums");
                long rows =
                    albums == null
                        ? 0
                        : albums.stream()
                            .map(GalleryIndex.Album.class::cast)
                            .filter(album -> folder.equals(album.folder))
                            .count();
                Rect visible = new Rect();
                if (rows == 1
                    && cell != null
                    && cell.isShown()
                    && cell.getGlobalVisibleRect(visible)
                    && cell.isEnabled()
                    && cell.isClickable()
                    && ExpressiveUiChecks.hasText(cell, status)) {
                  position.set(new Point(visible.left, visible.top));
                }
              });
          return position.get() != null;
        },
        "visible tappable album tile: " + label);
    return position.get();
  }

  private static void await(BooleanSupplier check, String phase) {
    long deadline = SystemClock.elapsedRealtime() + 15_000;
    while (!check.getAsBoolean()) {
      require(SystemClock.elapsedRealtime() < deadline, "timeout: " + phase);
      SystemClock.sleep(50);
    }
  }

  private static void capture(Instrumentation test, MainActivity activity, String stage)
      throws Exception {
    GalleryScreenChecks.settle(test, activity);
    Bitmap image = test.getUiAutomation().takeScreenshot();
    require(image != null, "album regression capture");
    try (var output =
        new FileOutputStream(
            new File(activity.getCacheDir(), "album-regression-" + stage + ".png"))) {
      require(
          image.compress(Bitmap.CompressFormat.PNG, 100, output), "album regression capture saved");
    } finally {
      image.recycle();
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }
}
