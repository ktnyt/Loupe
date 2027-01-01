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
      var ref=E2AutoSync.class.getDeclaredField("currentRate");
      ref.setAccessible(true);
      var requested=E2SyncJob.class.getDeclaredField("requestedTransfer");
      requested.setAccessible(true);
      long now=SystemClock.elapsedRealtime();
      var recent = new E2AutoSync.RecentTransfers(BUCKET,new java.util.HashSet<>(),357_000_000_000L,true,now-60_000);
      ref.set(null,recent);
      hold("measuring",3300);
      requested.setBoolean(null,true);
      prefs.edit().putBoolean("catalogWaiting",true).commit();
      for(int j=0;j<7;j++) {
        recent.verified(80_000_000,2300,SystemClock.elapsedRealtime()-1000*j);
      }
      hold("user transfer and partial ETA",4200);
      state(prefs,JobState.Kind.RUNNING,5859,true,"");
      hold("catalog update",3000);
      ref.set(null,null);
      state(prefs,JobState.Kind.RUNNING,5860,false,"");
      hold("next transfer",2300);
      ref.set(null,new E2AutoSync.RecentTransfers(BUCKET,new java.util.HashSet<>(),0,true,now));
      hold("no known transfer volume",3100);
      ref.set(null,new E2AutoSync.RecentTransfers(BUCKET,new java.util.HashSet<>(),0,false,now));
      hold("checking remaining receipts",3100);
      ref.set(null,null);
      var d = a;
      var manager=c.getSystemService(NotificationManager.class);
      String channel="e2_requested_backup";
      manager.createNotificationChannel(new NotificationChannel(channel,"クラウドへの転送",NotificationManager.IMPORTANCE_LOW));
      manager.notify(2061,E2TransferNotice.notification(c,E2SyncJob.snapshot(c),false));
      hold("allow notification to post",2500);
      note("notice permission="+manager.areNotificationsEnabled()+" count="+manager.getActiveNotifications().length);
      if(manager.getActiveNotifications().length<1) throw new AssertionError("No pending notification");
      t.getUiAutomation().executeShellCommand("cmd statusbar expand-notifications").close();
      hold("notification",5700);
      t.getUiAutomation().executeShellCommand("cmd statusbar collapse").close();
      hold("back to transfer",3100);
      manager.cancel(2061);
      requested.setBoolean(null,false);
      worker.set(false);
      prefs.edit().remove("catalogWaiting").commit();
      state(prefs,JobState.Kind.COMPLETE,30000,false,"");
      hold("previous result",2000);
      prefs.edit().putLong("scheduledAt", System.currentTimeMillis()).commit();
      hold("new request after completion",4200);
      prefs.edit().remove("scheduledAt").commit();
      note("request button");
      worker.set(false);
      field.set(screen.get(d),BUCKET);
      prefs.edit().putBoolean("quotaStopped",true).commit();
      state(prefs,JobState.Kind.WAITING,5961,false,"");
      hold("explicit action",2000);
      t.runOnMainSync(()->AlbumTagEntryChecks.button(d.getWindow().getDecorView(),"今すぐ同期").performClick());
      hold("job submission without credentials",6200);
      note("requested="+prefs.contains("explicitBackupRequest")+" scheduled="+prefs.contains("scheduledAt")+" state="+E2SyncJob.snapshot(c).kind);
      if(!prefs.contains("explicitBackupRequest"))throw new AssertionError("request token was not issued");
      note("end");
      if(E2Pending.starts.get()!=0) throw new AssertionError("unexpected scan");
      t.runOnMainSync(d::finish);
      return "PASS dashboard video, counts=" + E2Pending.starts.get();
    } finally {
      worker.set(false);
      prefs.edit().clear().commit();
      conn.edit().clear().commit();
    }
  }
}
