package jp.nano.rawgallery;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteOpenHelper;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.zip.CRC32;

/** Disposable per-preview measurements. Eligibility and burst membership never enter this cache. */
final class ReviewCache extends SQLiteOpenHelper {
  // Bump when changing the quality rules, decoder, detector/model, frame analysis or encoding.
  private static final int VERSION = 1;

  ReviewCache(Context context) {
    super(context, new File(context.getCacheDir(), "review.db").getPath(), null, VERSION);
    setWriteAheadLoggingEnabled(true);
  }

  @Override
  public void onCreate(SQLiteDatabase db) {
    db.execSQL("CREATE TABLE measurements (revision TEXT PRIMARY KEY, result BLOB NOT NULL)");
  }

  // Never evict a current measurement merely because its photo was prepared first.
  // An interrupted pass leaves cache entries intact; only a complete inventory can trim.
  boolean needsTrim(int total) {
    return android.database.DatabaseUtils.queryNumEntries(getReadableDatabase(), "measurements")
        > Math.max(100000L, total) + 512;
  }

  void trim(java.util.Set<String> keep, java.util.function.BooleanSupplier stopped) {
    var db = getWritableDatabase();
    long last = 0;
    while (!stopped.getAsBoolean()) {
      var obsolete = new java.util.ArrayList<String>();
      try (var cursor =
          db.rawQuery(
              "SELECT rowid,revision FROM measurements WHERE rowid>? ORDER BY rowid LIMIT 256",
              new String[] {Long.toString(last)})) {
        if (!cursor.moveToFirst()) return;
        do {
          last = cursor.getLong(0);
          if (!keep.contains(cursor.getString(1))) obsolete.add(Long.toString(last));
        } while (cursor.moveToNext());
      }
      if (!obsolete.isEmpty() && !stopped.getAsBoolean())
        db.delete("measurements", "rowid IN (" + String.join(",", obsolete) + ")", null);
    }
  }

  @Override
  public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    db.execSQL("DROP TABLE IF EXISTS measurements");
    onCreate(db);
  }

  @Override
  public void onDowngrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    onUpgrade(db, oldVersion, newVersion);
  }

  Result get(String revision) {
    if (revision == null) return null;
    try (var cursor =
        getReadableDatabase()
            .rawQuery(
                "SELECT result FROM measurements WHERE revision=?", new String[] {revision})) {
      if (!cursor.moveToFirst()) return null;
      Result result = decode(cursor.getBlob(0));
      if (result == null) remove(revision);
      return result;
    } catch (SQLiteException unavailable) {
      return null;
    }
  }

  boolean put(String revision, Result result) {
    try {
      // A parallel single-photo scan must never replace a more complete burst measurement.
      String mode = result.frame == null ? "IGNORE" : "REPLACE";
      getWritableDatabase()
          .execSQL(
              "INSERT OR " + mode + " INTO measurements VALUES (?,?)",
              new Object[] {revision, encode(result)});
      return true;
    } catch (SQLiteException unavailable) {
      return false;
    }
  }

  void remove(String revision) {
    if (revision != null)
      getWritableDatabase().delete("measurements", "revision=?", new String[] {revision});
  }

  record Result(PhotoQuality.Reason quality, BurstReview.Frame frame) {
    boolean covers(boolean burst) {
      return !burst || frame != null;
    }
  }

  // One quality byte, optional fixed-size scene/box/detail fields and a checksum.
  static byte[] encode(Result result) {
    var out = ByteBuffer.allocate(256);
    out.put((byte) (result.quality == null ? 0 : result.quality.ordinal() + 1));
    var frame = result.frame;
    if (frame != null) {
      if (frame.scene() != null) out.put(frame.scene());
      out.putFloat(frame.aspect());
      var box = frame.box();
      out.put((byte) (box != null ? 2 : frame.absent() ? 1 : 0));
      if (box != null) out.putFloat(box.x()).putFloat(box.y()).putFloat(box.w()).putFloat(box.h());
      out.putFloat(frame.body()).putFloat(frame.sides()).putFloat(frame.background());
      out.putFloat(frame.eyeX()).putFloat(frame.eyeY()).putFloat(frame.eyeDetail());
    }
    var crc = new CRC32();
    crc.update(out.array(), 0, out.position());
    out.putInt((int) crc.getValue());
    return java.util.Arrays.copyOf(out.array(), out.position());
  }

  static Result decode(byte[] bytes) {
    if (bytes == null || bytes.length < 5 || bytes.length > 256) return null;
    var in = ByteBuffer.wrap(bytes, 0, bytes.length - 4);
    var crc = new CRC32();
    crc.update(bytes, 0, in.limit());
    if ((int) crc.getValue() != ByteBuffer.wrap(bytes).getInt(in.limit())) return null;
    int value = in.get() & 255;
    var reasons = PhotoQuality.Reason.values();
    if (value > reasons.length) return null;
    var quality = value == 0 ? null : reasons[value - 1];
    if (!in.hasRemaining()) return new Result(quality, null);
    byte[] scene = null;
    if (in.remaining() >= BurstReview.SCENE_BYTES) {
      scene = new byte[BurstReview.SCENE_BYTES];
      in.get(scene);
    }
    if (in.remaining() < 5) return null;
    float aspect = in.getFloat();
    int state = in.get() & 255;
    if (state > 2 || in.remaining() != (state == 2 ? 40 : 24)) return null;
    var box =
        state == 2
            ? new BurstReview.Box(in.getFloat(), in.getFloat(), in.getFloat(), in.getFloat())
            : null;
    return new Result(
        quality,
        new BurstReview.Frame(
            scene,
            aspect,
            box,
            state == 1,
            in.getFloat(),
            in.getFloat(),
            in.getFloat(),
            in.getFloat(),
            in.getFloat(),
            in.getFloat()));
  }
}
