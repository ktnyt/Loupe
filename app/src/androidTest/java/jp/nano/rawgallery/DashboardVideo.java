package jp.nano.rawgallery;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.os.*;
import android.view.View;
import java.io.*;
import java.nio.file.Files;

final class DashboardVideo {
  static String run(Instrumentation t) throws Exception {
    Context c = t.getTargetContext();
    if (!"ranchu".equals(Build.HARDWARE)) throw new AssertionError("AVD only");
    c.getSystemService(android.app.job.JobScheduler.class).cancel(7013);
    File base = new File(c.getFilesDir(), "synthetic");
    if (!base.mkdir()) throw new AssertionError("Fresh AVD only");
    File original = new File(base, "blue.jpg");
    Bitmap b = Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888);
    b.eraseColor(Color.BLUE);
    try (var out = new FileOutputStream(original)) {
      b.compress(Bitmap.CompressFormat.JPEG, 90, out);
    }
    b.recycle();
    File cache = new File(c.getFilesDir(), "prepared-previews");
    var repo = new PhotoRepository(c, true);
    var sample = photo(original);
    repo.prepare(sample, () -> false);
    String seed = PhotoRepository.previewKey(sample);
    try (var index = new GalleryIndex(c)) {
      var db = index.getWritableDatabase();
      var hashes = PreviewPlaceholders.get(c).getWritableDatabase();
      db.beginTransaction();
      hashes.beginTransaction();
      try {
        for (int i = 0; i < 37484; i++) {
          File file = new File(base, "item" + i + (i < 37390 ? ".jpg" : ".mp4"));
          if (i < 37390) link(original, file);
          var p = photo(file);
          db.execSQL(
              "INSERT INTO photos(uri,name,folder,bundle) VALUES(?,?,?,?)",
              new Object[] {p.uri.toString(), p.name, p.folder, i});
          if (i >= 21164 && i < 37390) {
            String k = PhotoRepository.previewKey(p);
            for (String ext : new String[] {".webp", ".webp.json"})
              link(new File(cache, seed + ext), new File(cache, k + ext));
            hashes.execSQL(
                "INSERT OR REPLACE INTO hashes(photo,hash) VALUES(?,?)",
                new Object[] {
                  PreviewPlaceholders.key(p),
                  com.madebyevan.thumbhash.ThumbHash.rgbaToThumbHash(
                      1, 1, new byte[] {0, 0, -1, -1})
                });
          }
        }
        db.setTransactionSuccessful();
        hashes.setTransactionSuccessful();
      } finally {
        hashes.endTransaction();
        db.endTransaction();
      }
    }
    new File(c.getFilesDir(), "record-ready").createNewFile();
    SystemClock.sleep(3500);
    DashboardActivity a =
        (DashboardActivity)
            t.startActivitySync(
                new Intent(c, DashboardActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    SystemClock.sleep(2000);
    PreviewPreparationJob.schedule(c);
    boolean back = false, returned = false, detail = false;
    long start = SystemClock.elapsedRealtime(), ready = -1;
    for (int i = 0; i < 110; i++) {
      SystemClock.sleep(500);
      var run = GalleryProgress.preview;
      if (run == null) continue;
      var s = run.snapshot();
      if (i % 2 == 0)
        android.util.Log.i("LoupeVideo", "ms=" + (SystemClock.elapsedRealtime() - start) + " " + s);
      if (ready < 0 && s.stage() == GalleryProgress.Stage.PREPARING) ready = i;
      if (ready < 0) continue;
      if (!back && i - ready >= 26) {
        back = true;
        t.runOnMainSync(() -> a.moveTaskToBack(true));
      }
      if (!returned && i - ready >= 34) {
        returned = true;
        c.getSystemService(ActivityManager.class).getAppTasks().get(0).moveToFront();
      }
      if (!detail && i - ready >= 52) {
        detail = true;
        t.runOnMainSync(
            () -> {
              View v = a.getWindow().getDecorView().findViewWithTag("stage-1");
              if (v != null) v.performClick();
            });
      }
      if (i - ready == 62) t.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
      if (i - ready >= 76) break;
    }
    return "PASS dashboard video preparing=" + ready + " returned=" + returned;
  }

  static PhotoRepository.Photo photo(File f) {
    return new PhotoRepository.Photo(android.net.Uri.fromFile(f), f.getName(), "", 0, 0, 0);
  }

  static void link(File a, File b) throws IOException {
    try {
      Files.createLink(b.toPath(), a.toPath());
    } catch (IOException unavailable) {
      Files.copy(a.toPath(), b.toPath());
    }
  }
}
