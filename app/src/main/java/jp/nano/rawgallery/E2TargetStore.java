package jp.nano.rawgallery;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.util.ArrayList;
import java.util.List;
import jp.nano.rawgallery.E2Target.Phase;
import jp.nano.rawgallery.E2TargetPlan.Pin;

/**
 * One authorization, stored separately from both sync and recurring cleanup consent. A pending
 * ordinal is recorded immediately before deletion. A crash cannot advance past it.
 */
final class E2TargetStore extends SQLiteOpenHelper {
  static final String ACTIVE = " AND phase IN ('WAITING','RUNNING')";

  E2TargetStore(Context c) {
    super(c, "e2_space_once.db", null, 1);
  }

  @Override
  public void onCreate(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE task (single INTEGER PRIMARY KEY CHECK(single=1),token TEXT NOT NULL,phase TEXT NOT NULL, message TEXT NOT NULL,"
            + "volume TEXT NOT NULL,epoch TEXT NOT NULL,bucket TEXT NOT NULL,zone TEXT NOT NULL,days INTEGER NOT NULL,"
            + "percent INTEGER NOT NULL,total INTEGER NOT NULL,available INTEGER NOT NULL,amount INTEGER NOT NULL,cap INTEGER NOT NULL,"
            + "done INTEGER NOT NULL DEFAULT 0,bytes INTEGER NOT NULL DEFAULT 0,elapsed INTEGER NOT NULL DEFAULT 0,"
            + "checkedUntil INTEGER NOT NULL DEFAULT 0,pending INTEGER NOT NULL DEFAULT 0)");
    db.execSQL(
        "CREATE TABLE pins (pos INTEGER PRIMARY KEY, key TEXT NOT NULL UNIQUE, taken INTEGER NOT NULL,"
            + "size INTEGER NOT NULL,version TEXT NOT NULL,sha TEXT NOT NULL,mediaId INTEGER NOT NULL,generation INTEGER NOT NULL)");
  }

  @Override
  public void onUpgrade(SQLiteDatabase db, int from, int to) {
    throw new IllegalStateException();
  }

  record Run(
      String token,
      Phase phase,
      String message,
      String volume,
      String epoch,
      String bucket,
      String zone,
      int days,
      int percent,
      long total,
      long free,
      int count,
      long limit,
      int done,
      long bytes,
      long elapsed,
      int checkedUntil,
      boolean pending) {
    long goal() {
      return E2TargetPlan.goal(total, percent);
    }

    boolean runnable() {
      return phase == Phase.RUNNING || phase == Phase.WAITING;
    }

    boolean finished() {
      return phase == Phase.COMPLETE || phase == Phase.CANCELLED || phase == Phase.BLOCKED;
    }
  }

  Run read() {
    try (var r =
        getReadableDatabase()
            .rawQuery(
                "SELECT token,phase,message,volume,epoch,bucket,zone,days,percent,total,available,amount,cap,done,bytes,elapsed,checkedUntil,pending FROM task WHERE single=1",
                null)) {
      if (!r.moveToFirst()) return null;
      return new Run(
          r.getString(0),
          Phase.valueOf(r.getString(1)),
          r.getString(2),
          r.getString(3),
          r.getString(4),
          r.getString(5),
          r.getString(6),
          r.getInt(7),
          r.getInt(8),
          r.getLong(9),
          r.getLong(10),
          r.getInt(11),
          r.getLong(12),
          r.getInt(13),
          r.getLong(14),
          r.getLong(15),
          r.getInt(16),
          r.getInt(17) != 0);
    }
  }

  void create(String token, E2Target.Proposal proposal, int percent) throws Exception {
    var e = proposal.preview(percent);
    if (e.count() == 0) throw new E2Space.Problem("解放できる候補がないか、すでに目標に達しています。");
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      if (read() != null) throw new E2Space.Problem("前の解放結果を確認してください。");
      db.execSQL(
          "INSERT INTO task(single,token,phase,message,volume,epoch,bucket,zone,days,percent,total,available,amount,cap) VALUES (1,?,'WAITING','開始を待っています',?,?,?,?,?,?,?,?,?,?)",
          new Object[] {
            token,
            e.volume(),
            proposal.epoch,
            e.bucket(),
            proposal.zone.getId(),
            e.days(),
            percent,
            e.total(),
            e.free(),
            e.count(),
            e.bytes()
          });
      try (var statement = db.compileStatement("INSERT INTO pins VALUES(?,?,?,?,?,?,?,?)")) {
        for (int i = 0; i < e.count(); i++) {
          if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
          var p = proposal.pins.get(i);
          statement.bindLong(1, i);
          statement.bindString(2, p.key());
          statement.bindLong(3, p.taken());
          statement.bindLong(4, p.bytes());
          statement.bindString(5, p.version());
          statement.bindString(6, p.sha());
          statement.bindLong(7, p.row());
          statement.bindLong(8, p.generation());
          statement.executeInsert();
        }
      }
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  List<Pin> pins(Run run) throws Exception {
    var list = new ArrayList<Pin>(run.count());
    try (Cursor r =
        getReadableDatabase()
            .rawQuery(
                "SELECT pos,key,taken,size,version,sha,mediaId,generation FROM pins ORDER BY pos",
                null)) {
      while (r.moveToNext()) {
        if (r.getInt(0) != list.size()) throw new E2Space.Problem("対象の順序を確認できません。");
        list.add(
            new Pin(
                r.getString(1),
                r.getLong(2),
                r.getLong(3),
                r.getString(4),
                r.getString(5),
                r.getLong(6),
                r.getLong(7)));
      }
    }
    long[] prefix = E2TargetPlan.prefix(list);
    if (run.count() != list.size()
        || run.done() < 0
        || run.done() > run.count()
        || prefix[run.done()] != run.bytes()
        || run.checkedUntil() < run.done()
        || run.checkedUntil() > run.count()
        || run.pending() && run.done() >= run.checkedUntil()
        || prefix[run.count()] != run.limit()) throw new E2Space.Problem("承認した対象と進捗が一致しません。");
    return list;
  }

  void resolveStopped(Run r, long removed, long free) {
    ContentValues v = new ContentValues();
    v.put("done", r.done() + (removed > 0 ? 1 : 0));
    v.put("bytes", Math.addExact(r.bytes(), removed));
    v.put("available", free);
    v.put("pending", 0);
    update(r.token(), v, " AND pending=1 AND phase IN ('CANCELLED','BLOCKED')");
  }

  void dismiss(String id) {
    var db = getWritableDatabase();
    db.beginTransaction();
    try {
      if (db.delete(
              "task",
              "token=? AND pending=0 AND phase IN ('CANCELLED','BLOCKED','COMPLETE')",
              new String[] {id})
          != 1) throw new IllegalStateException();
      db.delete("pins", null, null);
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  boolean update(String id, ContentValues values, String condition) {
    return getWritableDatabase().update("task", values, "token=?" + condition, new String[] {id})
        == 1;
  }

  boolean transition(String id, Phase phase, String message, String newToken, String condition) {
    ContentValues v = new ContentValues();
    v.put("phase", phase.name());
    v.put("message", message);
    if (newToken != null) v.put("token", newToken);
    return update(id, v, condition);
  }

  boolean checkpoint(
      Run run, int done, long bytes, long elapsed, long free, int checkedUntil, boolean pending)
      throws java.io.IOException {
    ContentValues values = new ContentValues();
    values.put("done", done);
    values.put("bytes", bytes);
    values.put("elapsed", elapsed);
    values.put("available", free);
    values.put("checkedUntil", checkedUntil);
    values.put("pending", pending ? 1 : 0);
    // Goal and cursor are indivisible. A later loss of free space must never reopen the grant.
    boolean reached = free >= run.goal();
    boolean finished = !pending && (reached || done == run.count() || bytes >= run.limit());
    if (free < 0) {
      values.put("phase", Phase.BLOCKED.name());
      values.put("message", "解放後の空き容量を確認できませんでした。保存先を接続してストレージを確認してください。");
    } else if (finished) {
      values.put("phase", Phase.COMPLETE.name());
      values.put("message", reached ? "目標の空き容量に達しました" : "今回の対象をすべて解放しました。目標には届きませんでした。");
    }
    if (!update(run.token(), values, ACTIVE)) throw new java.io.InterruptedIOException();
    return free < 0 || finished;
  }
}
