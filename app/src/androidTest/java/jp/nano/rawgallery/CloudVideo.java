package jp.nano.rawgallery;

import android.app.*;
import android.content.*;
import android.os.*;
import android.util.Log;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

final class CloudVideo {
  static final String BUCKET = "sample-photos";

  static void note(String text) {
    Log.i("LoupeVideo", text + " · inventory calls " + E2Pending.starts.get());
  }

  static void hold(String text, int ms) {
    note(text);
    SystemClock.sleep(ms);
  }

  static void state(
      SharedPreferences prefs, JobState.Kind kind, int ready, boolean publish, String problem) {
    JobState.write(prefs.edit(), "", kind, System.currentTimeMillis())
        .putBoolean("CountsKnown", true)
        .putInt("ready", ready)
        .putInt("total", 30000)
        .putInt("failed", 0)
        .putBoolean("publishingCatalog", publish)
        .putString("failureReason", problem)
        .commit();
  }

  static E2SyncActivity open(Instrumentation t) {
    return (E2SyncActivity)
        t.startActivitySync(
            new Intent(t.getTargetContext(), E2SyncActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
  }

  static String run(Instrumentation t) throws Exception {
    Context c = t.getTargetContext();
    var conn = c.getSharedPreferences("e2_connection", 0);
    var prefs = E2AutoSync.state(c);
    if (!"ranchu".equals(Build.HARDWARE) || !conn.getAll().isEmpty() || !prefs.getAll().isEmpty())
      throw new AssertionError("fresh AVD only");
    var data = new ArrayList<E2AutoSync.Candidate>();
    var receipts = new HashSet<String>();
    for (int i = 1; i <= 30000; i++) {
      var p =
          new PhotoRepository.Photo(
              android.net.Uri.parse("content://media/external/file/" + i),
              "photo" + i + (i % 2 == 0 ? ".ORF" : ".JPG"),
              "DCIM/",
              i <= 2 ? 0 : i % 2 == 0 ? 20000000 : 10000000,
              100,
              0);
      var row = new E2AutoSync.Candidate(p, i < 1100 ? "external_primary" : "abcd-1234", "demo", i);
      data.add(row);
      if (i > 24000) receipts.add(E2AutoSync.key(row, BUCKET, Integer.toString(i)));
    }
    E2Pending.receipts = receipts;
    E2Pending.sample = data;
    var running = E2SyncJob.class.getDeclaredField("RUNNING");
    running.setAccessible(true);
    AtomicBoolean worker = (AtomicBoolean) running.get(null);
    conn.edit().putString("bucket", BUCKET).commit();
    prefs
        .edit()
        .putString("observationBucket", BUCKET)
        .putBoolean("enabled", true)
        .putString("destination", BUCKET)
        .putInt("fullMediaConsent", 2)
        .commit();
    try {
      worker.set(true);
      state(prefs, JobState.Kind.RUNNING, 5850, false, "");
      var a = open(t);
      var screen = E2SyncActivity.class.getDeclaredField("panel");
      screen.setAccessible(true);
      var field=E2Panel.class.getDeclaredField("activeBucket");
      field.setAccessible(true);
      field.set(screen.get(a), BUCKET);
      var start = new java.io.File(c.getFilesDir(), "record-ready");
      if (!start.createNewFile()) throw new AssertionError();
      hold("upload", 2800);
      if(E2Pending.starts.get()!=0)throw new AssertionError("unexpected scan");
      t.runOnMainSync(()->AlbumTagEntryChecks.button(a.getWindow().getDecorView(),"端末とSDカードの内訳").performClick());
      hold("expand",1700);
      state(prefs, JobState.Kind.RUNNING, 5930, false, "");
      hold("progress", 2800);
      state(prefs, JobState.Kind.RUNNING, 5930, true, "");
      hold("publishing", 3000);
      state(prefs,JobState.Kind.WAITING,5930,false,"");
      prefs.edit().putString("syncStep","CATALOG_FAILED").putString("catalogDestination",BUCKET)
          .putString("catalogError","IO").putLong("catalogAt", System.currentTimeMillis())
          .putLong("scheduledAt",System.currentTimeMillis()+15000).commit();
      worker.set(false);
      hold("catalog failure", 3700);
      prefs.edit().putBoolean("quotaStopped",true).commit();
      hold("android pause",3200);
      prefs.edit().remove("quotaStopped").commit();
      int first = E2Pending.starts.get();
      var task =
          c.getSystemService(ActivityManager.class).getAppTasks().stream()
              .filter(x -> x.getTaskInfo().taskId == a.getTaskId())
              .findFirst()
              .orElseThrow();
      t.runOnMainSync(() -> a.moveTaskToBack(true));
      hold("home", 2700);
      t.getUiAutomation()
          .adoptShellPermissionIdentity("android.permission.START_ACTIVITIES_FROM_BACKGROUND");
      try {
        task.moveToFront();
      } finally {
        t.getUiAutomation().dropShellPermissionIdentity();
      }
      hold("return", 2400);
      worker.set(true);
      state(prefs, JobState.Kind.RUNNING, 5947, false, "");
      hold("resumed", 3000);
      prefs.edit().remove("catalogError").remove("syncStep").putInt("catalogRows",75000)
          .putLong("catalogAt",System.currentTimeMillis()).commit();
      state(prefs, JobState.Kind.RUNNING, 5958, false, "");
      hold("published", 2300);
      var manager=c.getSystemService(NotificationManager.class);
      String channel="e2_requested_backup";
      manager.createNotificationChannel(new NotificationChannel(channel,"クラウドへの転送",NotificationManager.IMPORTANCE_LOW));
      manager.notify(2061,E2TransferNotice.notification(c,E2SyncJob.snapshot(c),false));
      t.getUiAutomation().executeShellCommand("cmd statusbar expand-notifications").close();
      hold("notification",2600);
      t.getUiAutomation().executeShellCommand("cmd statusbar collapse").close();
      hold("back to transfer",1100);
      manager.cancel(2061);
      prefs.edit().putBoolean("catalogWaiting",true).commit();
      state(prefs, JobState.Kind.RUNNING, 5961, false, "");
      hold("additional originals", 2700);
      note("leave catalogWaiting true across recreate");
      note(
          "same activity focused="
              + a.hasWindowFocus()
              + " recount delta="
              + (E2Pending.starts.get() - first));
      var monitor = t.addMonitor(E2SyncActivity.class.getName(), null, false);
      t.runOnMainSync(a::recreate);
      var b = (E2SyncActivity) t.waitForMonitorWithTimeout(monitor, 6500);
      t.removeMonitor(monitor);
      hold("recreated", 4500);
      if (b == null) throw new AssertionError("missing recreated Activity");
      t.runOnMainSync(b::finish);
      hold("back", 1500);
      var d = open(t);
      hold("re-enter", 1800);
      t.runOnMainSync(()->AlbumTagEntryChecks.button(d.getWindow().getDecorView(),"端末とSDカードの内訳").performClick());
      hold("expand again",2700);
      if(E2Pending.starts.get()!=1)throw new AssertionError("unexpected recount "+E2Pending.starts.get());
      t.runOnMainSync(
          () -> {
            var button = AlbumTagEntryChecks.button(d.getWindow().getDecorView(), "内訳だけを再集計");
            if (button != null) button.performClick();
          });
      hold("manual recount", 4800);
      note("request button");
      worker.set(false);
      field.set(screen.get(d),BUCKET);
      prefs.edit().putBoolean("quotaStopped",true).commit();
      state(prefs,JobState.Kind.WAITING,5961,false,"");
      hold("explicit action",2000);
      t.runOnMainSync(()->AlbumTagEntryChecks.button(d.getWindow().getDecorView(),"今すぐ同期").performClick());
      hold("job submission without credentials",2900);
      note("requested="+prefs.contains("explicitBackupRequest")+" scheduled="+prefs.contains("scheduledAt")+" state="+E2SyncJob.snapshot(c).kind);
      if(!prefs.contains("explicitBackupRequest"))throw new AssertionError("request token was not issued");
      note("end");
      if(E2Pending.starts.get()!=2) throw new AssertionError("manual recount missing");
      t.runOnMainSync(d::finish);
      return "PASS dashboard video, counts=" + E2Pending.starts.get();
    } finally {
      worker.set(false);
      prefs.edit().clear().commit();
      conn.edit().clear().commit();
    }
  }
}
