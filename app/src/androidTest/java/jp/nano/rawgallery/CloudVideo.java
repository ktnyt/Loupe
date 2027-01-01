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
      var recent = new E2AutoSync.RecentTransfers(BUCKET,new java.util.HashSet<>(),357_000_000_000L,1,now-60_000);
      ref.set(null,recent);
      hold("measuring",3300);
      requested.setBoolean(null,true);
      prefs.edit().putBoolean("catalogWaiting",true).commit();
      for(int j=6;j>=0;j--) {
        recent.verified(80_000_000,2300,SystemClock.elapsedRealtime()-1000*j);
      }
      prefs.edit().putInt("failed",2).commit();
      hold("user transfer and partial ETA",3100);
      E2CatalogSync.saved(prefs,BUCKET,137000,90500,true);
      hold("estimate with publication time",3200);
      state(prefs,JobState.Kind.RUNNING,5859,true,"");
      prefs.edit().putInt("failed",2).putLong("publicationStarted",SystemClock.elapsedRealtime()-32000L).commit();
      hold("catalog update",3000);
      ref.set(null,null);
      state(prefs,JobState.Kind.RUNNING,5860,false,"");
      hold("next transfer",2300);
      ref.set(null,new E2AutoSync.RecentTransfers(BUCKET,new java.util.HashSet<>(),0,1,now));
      hold("no known transfer volume",3100);
      ref.set(null,new E2AutoSync.RecentTransfers(BUCKET,new java.util.HashSet<>(),0,0,now));
      hold("checking remaining receipts",3100);
      long stamp=SystemClock.elapsedRealtime();
      var slow=new E2AutoSync.RecentTransfers(BUCKET,new java.util.HashSet<>(),300_000_000_000L,0,stamp-80000);
      slow.verified(300_000_000,4000,stamp-50000);
      slow.verified(300_000_000,4000,stamp-20000);
      var one=new E2AutoSync.Candidate(new PhotoRepository.Photo(android.net.Uri.parse("content://media/external/file/30101"),"example1.MP4","DCIM/",534_000_000,100,0),"external_primary","demo",30101);
      var two=new E2AutoSync.Candidate(new PhotoRepository.Photo(android.net.Uri.parse("content://media/external/file/30102"),"example2.MP4","DCIM/",895_000_000,100,0),"external_primary","demo",30102);
      var left=slow.observe(one,stamp-19000);
      var right=slow.observe(two,stamp-17000);
      state(prefs,JobState.Kind.RUNNING,8900,false,"");
      prefs.edit().putInt("failed",2).commit();
      ref.set(null,slow);
      hold("two outstanding transfers, no recent bytes",2500);
      left.fingerprint();
      left.bytesRead(28_000_000);
      hold("fallback content read",2300);
      left.bytesRead(one.photo().size);
      if (slow.observe(one,SystemClock.elapsedRealtime())!=left) throw new AssertionError("Progress timer restarted after content check");
      left.bytesRead(42_000_000);
      hold("reading the same original without hiding the row",2200);
      left.startBytes(one.photo().size);
      right.startBytes(two.photo().size);
      for(int i=1;i<=6;i++){
        left.bytesRead(250_000_000+i*8_000_000);
        right.bytesRead(100_000_000+i*6_000_000);
        hold("upload progress with stable item count "+i,1100);
      }
      left.bytesRead(one.photo().size);
      right.bytesRead(154_000_000);
      hold("transmitted, not confirmed",1900);
      left.verifying();
      right.bytesRead(170_000_000);
      hold("waiting for verification",1900);
      slow.finished(one);
      slow.finished(two);
      long done=SystemClock.elapsedRealtime();
      var tail=new E2AutoSync.RecentTransfers(BUCKET,new java.util.HashSet<>(),100_000_000L,0,done-4000);
      tail.startBatch(done-130000,2);
      tail.verified(20000000,1500,done-2000);
      tail.verified(20000000,1500,done);
      var admitted=E2AutoSync.RecentTransfers.class.getDeclaredField("allAdmitted");
      admitted.setAccessible(true);
      admitted.setBoolean(tail,true);
      state(prefs,JobState.Kind.RUNNING,29997,false,"");
      E2CatalogSync.saved(prefs,BUCKET,150000,90000,true);
      prefs.edit().putLong("catalogAt",System.currentTimeMillis()-950000).putInt("failed",2).commit();
      ref.set(null,tail);
      hold("last items admitted, original ETA 10 seconds, 90 seconds finalization",3500);
      TextView counts=(TextView)AlbumTagEntryChecks.field(screen.get(a),"uploadCounts");
      t.runOnMainSync(()->{if(!counts.getText().toString().contains("同期の残り 約2分")) throw new AssertionError("Expected one publication including the last group");});
      state(prefs,JobState.Kind.RUNNING,29998,true,"");
      prefs.edit().putInt("failed",2).putLong("publicationStarted",SystemClock.elapsedRealtime()-26000).commit();
      hold("final catalog update",2500);
      E2CatalogSync.saved(prefs,BUCKET,150001,90000,false);
      state(prefs,JobState.Kind.RUNNING,29998,false,"");
      prefs.edit().putInt("failed",2).commit();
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
      state(prefs,JobState.Kind.PARTIAL,29998,false,"");
      prefs.edit().putString("syncStep","EMPTY_SOURCE").putInt("failed",2).commit();
      hold("only empty originals left",4200);
      prefs.edit().remove("syncStep").commit();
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
      var panel=(E2Panel)screen.get(a);
      var load=(View)AlbumTagEntryChecks.field(panel,"catalogLoad");
      var scroll=(ScrollView)AlbumTagEntryChecks.field(panel,"scroll");
      try (E2TransferStatus catalog=E2TransferStatus.begin(E2TransferStatus.Kind.CATALOG_DOWNLOAD,BUCKET,-1)){
        t.runOnMainSync(()->{android.graphics.Rect rect=new android.graphics.Rect(); load.getDrawingRect(rect);scroll.offsetDescendantRectToMyCoords(load,rect);scroll.scrollTo(0,rect.top-390);});
        hold("download control and elapsed",5400);
        catalog.complete(141000);
      }
      var rows=new E2RecoveryCatalog.Rows(BUCKET);
      for(int i=1;i<=44;i++)rows.add(E2CatalogChecks.row(i,"Photo-"+i+".JPG","sample").put("bucket",BUCKET).put("size",8300000).put("verifiedAt",System.currentTimeMillis()));
      var show=E2Panel.class.getDeclaredMethod("showSaved",String.class,E2RecoveryCatalog.SavedRows.class);show.setAccessible(true);
      var reveal=E2Panel.class.getDeclaredMethod("revealRecoveryList");reveal.setAccessible(true);
      var search=(EditText)AlbumTagEntryChecks.field(panel,"searchInput");
      t.runOnMainSync(()->{
        try{show.invoke(panel,BUCKET,rows.sorted());reveal.invoke(panel);}
        catch(Exception e){throw new AssertionError(e);}
      });
      hold("loaded rows",2200);
      t.runOnMainSync(()->{search.requestFocusFromTouch();
        c.getSystemService(android.view.inputmethod.InputMethodManager.class).showSoftInput(search,0);});
      hold("start search",1750);
      for(String query:new String[]{"p","photo-","photo-2","photo-27","photo-27.jpg","photo-27.jpgX"}) {
        t.runOnMainSync(()->search.setText(query));
        hold("filter length "+query.length(),query.length()>6?2200:600);
      }
      t.runOnMainSync(()->search.setText("photo-27.jpg"));
      hold("matching after miss",1800);
      ViewGroup list=(ViewGroup)AlbumTagEntryChecks.field(panel,"list");
      t.runOnMainSync(()->{ if(list.getChildCount()!=1 || !list.getChildAt(0).getGlobalVisibleRect(new android.graphics.Rect()))throw new AssertionError("row not visible");});
      t.runOnMainSync(()->{
        int ime=search.getRootWindowInsets().getInsets(WindowInsets.Type.ime()).bottom;
        android.graphics.Rect rect=new android.graphics.Rect();
        if(ime==0 || !list.getChildAt(0).getGlobalVisibleRect(rect) || rect.bottom > search.getRootView().getHeight()-ime)throw new AssertionError("Expected match above keyboard");
        note("search visibility checked");
      });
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
