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

  static String run(Instrumentation t, String card) throws Exception {
    Context c = t.getTargetContext();
    var conn = c.getSharedPreferences("e2_connection", 0);
    var prefs = E2AutoSync.state(c);
    if (!"ranchu".equals(Build.HARDWARE) || !conn.getAll().isEmpty() || !prefs.getAll().isEmpty())
      throw new AssertionError("fresh AVD only");
    note(E2BatchChecks.run(c));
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
      requested.setBoolean(null,true);
      var before=data.subList(0,29900);
      String old=E2AutoSync.batchIdentity(BUCKET,before);
      var cursor=new E2AutoSync.Batch(prefs,old,before.size());
      cursor.ready=cursor.reportedReady=27000;
      cursor.failed=cursor.reportedFailed=2;
      var save=prefs.edit();
      cursor.save(save);
      save.putInt("ready",27000).putInt("total",29900).putInt("failed",2)
          .putString("lastCountBucket",BUCKET).putInt("lastReady",27000)
          .putInt("lastTotal",29900).putInt("lastFailed",2).commit();
      long first=SystemClock.elapsedRealtime();
      var rates=new E2AutoSync.RecentTransfers(BUCKET,new HashSet<>(),43_470_000_000L,0,first-60000);
      for(int j=6;j>=0;j--) rates.verified(80_000_000,3100,first-j*9000);
      E2CatalogSync.saved(prefs,BUCKET,146000,61000,true);
      ref.set(null,rates);
      hold("old inventory, verified prefix",3800);
      rates.remember(old,0);
      JobState.write(prefs.edit(),"",JobState.Kind.RUNNING,System.currentTimeMillis()).putBoolean("CountsKnown",false).commit();
      ref.set(null,null);
      hold("inventory refreshing",1900);
      String enlarged=E2AutoSync.batchIdentity(BUCKET,data);
      var plus=E2AutoSync.Batch.restore(prefs,BUCKET,data,enlarged);
      if(plus.ready!=27000||plus.failed!=2) throw new AssertionError("lost prefix");
      var following=E2AutoSync.remainingTransfers(Set.of(),data,plus.processed(),BUCKET,()->false);
      following.resume(plus.resumeIdentity,plus.processed());
      following.checkPrevious(prefs,plus.processed());
      ref.set(null,following);
      prefs.edit().putBoolean("CountsKnown",true).putInt("ready",plus.ready).putInt("failed",plus.failed).putInt("total",data.size()).commit();
      hold("new media at end; same saved prefix; refreshed amount",3800);
      prefs.edit().putInt("ready",27001).commit();
      hold("upload carries on",2100);
      Collections.swap(data,12,13);
      var changed=E2AutoSync.Batch.restore(prefs,BUCKET,data,E2AutoSync.batchIdentity(BUCKET,data));
      if(changed.processed()!=0)throw new AssertionError("stale checkpoint");
      var review=new E2AutoSync.RecentTransfers(BUCKET,new HashSet<>(),44_970_000_000L,0,SystemClock.elapsedRealtime()-35000);
      prefs.edit().putInt("lastTotal",30000).putInt("lastReady",27001).putInt("lastFailed",0).commit();
      review.checkPrevious(prefs,0);
      ref.set(null,review);
      for(int i=0;i<=4;i++) {
        E2AutoSync.publish(prefs, JobState.Kind.RUNNING,i*6500,30000,i==0?0:2,true);
        hold("different inventory; review step "+i, 1740);
        if (i==2) {
          ref.set(null,null);
          E2AutoSync.publish(prefs, JobState.Kind.WAITING,13000,30000,2,true);
          hold("waiting to resume receipt review",2750);
          review=new E2AutoSync.RecentTransfers(BUCKET,new HashSet<>(),44_970_000_000L,0,SystemClock.elapsedRealtime()-35000);
          review.checkPrevious(prefs,13002);
          ref.set(null,review);
          if(E2AutoSync.rechecking(prefs,BUCKET)==null||prefs.getInt("lastReady",0)!=27001)throw new AssertionError("lost review");
        }
      }
      long upload=SystemClock.elapsedRealtime();
      prefs.edit().putInt("ready",27001).commit();
      review.beginUpload(upload);
      E2AutoSync.publish(prefs,JobState.Kind.RUNNING,27001,30000,2,true);
      review.verified(18_000_000,1200,upload+700);
      review.verified(18_000_000,1300,upload+2300);
      hold("new uploads; no multi-hour ETA from inventory time",3700);
      worker.set(false);
      requested.setBoolean(null,false);
      ref.set(null,null);
      JobState.write(prefs.edit(),"",JobState.Kind.WAITING,System.currentTimeMillis())
          .putLong("scheduledAt",System.currentTimeMillis()+1600).commit();
      hold("automatic scheduling before and after time",5600);
      var reset=prefs.edit().remove("lastCountBucket").remove("lastReady").remove("lastTotal").remove("lastFailed")
          .remove("scheduledAt").remove("catalogAt").remove("catalogRows").remove("catalogMs").remove("catalogDestination");
      E2AutoSync.clearBatch(reset);
      reset.commit();
      Collections.swap(data,12,13);
      worker.set(true);
      state(prefs,JobState.Kind.RUNNING,5850,false,"");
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
      ref.set(null,null);
      if (card==null||!card.matches("[0-9a-f]{4}-[0-9a-f]{4}"))throw new AssertionError("Invalid emulator disk");
      var guard=new E2SourceVolumes(c);
      ContentValues values = new ContentValues();
      values.put("_display_name","test-sync.jpg");
      values.put("mime_type","image/jpeg");
      values.put("relative_path","Pictures/LoupeFixture/");
      values.put("is_pending",1);
      var resolver = c.getContentResolver();
      android.net.Uri dummy = resolver.insert(android.provider.MediaStore.Images.Media.getContentUri(card),values);
      try(var stream = resolver.openOutputStream(dummy)) {
        var image=android.graphics.Bitmap.createBitmap(32,20,android.graphics.Bitmap.Config.ARGB_8888);
        if (!image.compress(android.graphics.Bitmap.CompressFormat.JPEG,85,stream)) throw new AssertionError();
      }
      values.clear();
      values.put("is_pending",0);
      resolver.update(dummy,values,null,null);
      byte[] initial;
      try(var in=resolver.openInputStream(dummy)) { initial=in.readAllBytes(); }
      if (initial.length<100)throw new AssertionError("Could not read the original fixture");
      if (!E2AutoSync.hasIndexedSource(c,card)) throw new AssertionError("No sample media in emulator index");
      var cardRows=new ArrayList<E2AutoSync.Candidate>();
      for(int n=0;n<30000;n++)cardRows.add(new E2AutoSync.Candidate(data.get(n).photo(),card,"demo",1));
      var ready=guard.inventory(prefs,cardRows);
      if (!ready.active().contains(card))throw new AssertionError("Virtual storage not mounted before test");
      prefs.edit().putStringSet(E2SourceVolumes.BATCH,Set.of(card)).commit();
      var batch = new E2AutoSync.Batch(prefs,"synthetic",30000);
      batch.ready=batch.reportedReady=5850;
      batch.failed=batch.reportedFailed=2;
      if(!new java.io.File(c.getFilesDir(),"eject-ready").createNewFile())throw new AssertionError();
      long requestedDrop=SystemClock.elapsedRealtime();
      while(guard.inventory(prefs,cardRows).missing().isEmpty()){
        if(SystemClock.elapsedRealtime()-requestedDrop>14000)throw new AssertionError("Virtual unmount was not detected");
        SystemClock.sleep(200);
      }
      var attempts=new java.util.concurrent.atomic.AtomicInteger();
      E2AutoSync.transferBatch(prefs,cardRows,batch,()->false,()->true,()->Long.MAX_VALUE,
         row->{attempts.incrementAndGet();return new E2AutoSync.Transfer(false,null);},
         2,null,null,null,guard);
      if(!card.equals(batch.interruptedVolume)||batch.failed!=2||attempts.get()>2)throw new AssertionError("Second device slot escaped source hold");
      note("owned emulator volume detached; admissions="+attempts.get());
      var manager=c.getSystemService(NotificationManager.class);
      String channel="e2_requested_backup";
      manager.createNotificationChannel(new NotificationChannel(channel,"クラウドへの転送",NotificationManager.IMPORTANCE_LOW));
      var notifier=new Handler(Looper.getMainLooper());
      notifier.postDelayed(()->manager.notify(2061,E2TransferNotice.notification(c,E2SyncJob.snapshot(c),false)),1750);
      var result=E2AutoSync.waitForSource(c,prefs,BUCKET,()->false,guard,Set.of(card),Set.of(card),batch,30000,continuingSweep -> {
        if (!continuingSweep) throw new AssertionError("Did not recover card and media index in time");
        prefs.edit().putBoolean("publishingCatalog",true).putLong("publicationStarted",SystemClock.elapsedRealtime()).apply();
        manager.notify(2061,E2TransferNotice.notification(c,E2SyncJob.snapshot(c),true));
        hold("finalizing receipts before continuation",3300);
        prefs.edit().putBoolean("publishingCatalog",false).remove("publicationStarted").apply();
      });
      note("wait ended; elapsed since detach requested "+(SystemClock.elapsedRealtime()-requestedDrop));
      if (!BUCKET.equals(result.destination())||batch.ready!=5850||batch.failed!=2)throw new AssertionError("Volume retry lost confirmed prefix");
      var restored=guard.inventory(prefs,cardRows);
      if(!restored.missing().isEmpty())throw new AssertionError("Expected same volume after reattach");
      manager.cancel(2061);
      if(!prefs.getStringSet(E2SourceVolumes.DEFERRED,Set.of()).isEmpty()) throw new AssertionError("Stale reconnect reminder");
      c.getSystemService(android.app.job.JobScheduler.class).cancel(80);
      worker.set(false);
      hold("waiting for the next job after a successful remount",3000);
      worker.set(true);
      prefs.edit().remove("syncStep").commit();
      state(prefs,JobState.Kind.RUNNING,5850,false,"");
      prefs.edit().putInt("failed",2).commit();
      var continuing=new E2AutoSync.RecentTransfers(BUCKET,new HashSet<>(),357_000_000_000L,0,SystemClock.elapsedRealtime());
      ref.set(null,continuing);
      hold("same volume; resuming with same prefix",3300);
      var resumed=new E2AutoSync.Batch(prefs,"synthetic",30000);
      var budget=new java.util.concurrent.atomic.AtomicInteger(7);
      if (resumed.ready!=5850||resumed.failed!=2)throw new AssertionError("Progress not saved");
      var images = android.provider.MediaStore.Images.Media.getContentUri(card);
      android.net.Uri returned;
      try(var rows=resolver.query(images,new String[]{"_id"},"_display_name=?",new String[]{"test-sync.jpg"},null)){
        if(!rows.moveToFirst())throw new AssertionError("Fixture absent after remount");
        returned=android.content.ContentUris.withAppendedId(images,rows.getLong(0));
      }
      E2AutoSync.transferBatch(prefs,cardRows,resumed,()->false,()->budget.getAndDecrement()>0,()->Long.MAX_VALUE,row->{
        try(var in=resolver.openInputStream(returned)) {
          if (!java.util.Arrays.equals(initial,in.readAllBytes())) throw new AssertionError("Fixture changed during remount");
        } catch(java.io.IOException e) { throw new AssertionError(e); }
        return new E2AutoSync.Transfer(true,null);
      },2,null,null,null,guard);
      if(resumed.ready!=5858||resumed.failed!=2)throw new AssertionError("Unexpected progress after remount");
      note("JPEG bytes match after re-query and remount");
      hold("upload advancing",3100);
      worker.set(false);
      requested.setBoolean(null,false);
      var disconnect=prefs.edit().putString("syncStep","SOURCE_WAIT").putStringSet(E2SourceVolumes.DEFERRED,Set.of(card)).putLong("scheduledAt",System.currentTimeMillis()+900000);
      E2SourceVolumes.rememberDisconnect(prefs,disconnect,true,5858,30000,2);
      disconnect.commit();
      state(prefs,JobState.Kind.PAUSED,5858,false,"");
      prefs.edit().putInt("failed",2).commit();
      hold("longer interruption after timeout",4500);
      worker.set(true);
      prefs.edit().remove("syncStep").remove("scheduledAt").commit();
      state(prefs,JobState.Kind.RUNNING,240,false,"");
      prefs.edit().putInt("total",660).commit();
      manager.notify(2061,E2TransferNotice.notification(c,E2SyncJob.snapshot(c),false));
      hold("connected subset only",2600);
      try (var shade=t.getUiAutomation().executeShellCommand("cmd statusbar expand-notifications")) {
        hold("connected subset notification",3500);
      }
      try (var hide=t.getUiAutomation().executeShellCommand("cmd statusbar collapse")) {
        hold("return from subset notification",1300);
      }
      manager.cancel(2061);
      worker.set(false);
      state(prefs,JobState.Kind.PAUSED,660,false,"");
      prefs.edit().putInt("total",660).putString("syncStep","SOURCE_DEFERRED").putLong("scheduledAt",System.currentTimeMillis()+900000).commit();
      hold("connected subset finished, missing source remains",4300);
      t.runOnMainSync(a::finish);
      note("end");
      return "PASS dashboard video, actual emulator remount, counts="+E2Pending.starts.get();
    } finally {
      worker.set(false);
      prefs.edit().clear().commit();
      conn.edit().clear().commit();
    }
  }
}
