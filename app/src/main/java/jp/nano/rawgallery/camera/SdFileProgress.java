package jp.nano.rawgallery.camera;

import android.os.SystemClock;
import java.util.concurrent.atomic.AtomicReference;

/** One pass over one file. Only the serialized SD importer writes progress. */
public final class SdFileProgress implements AutoCloseable {
  public enum Phase {
    PHOTO("写真を読み込み中"),
    VIDEO("動画を転送中"),
    SYNC("動画の書き込み完了待ち"),
    ORIGINAL("元の動画を確認中"),
    EXISTING("保存済みの動画を照合中"),
    VERIFY("転送した動画を照合中");
    public final String label;

    Phase(String label) {
      this.label = label;
    }
  }

  // Suppress short photo passes across two one-second notification ticks.
  private static final long PHOTO_DETAIL_DELAY_MS = 2000;
  private static final AtomicReference<SdFileProgress> active = new AtomicReference<>();
  private final Phase phase;
  private final int ordinal;
  private final long total, start;
  private long done, updated;

  public record Snapshot(Phase phase, long done, long total, long secondsSinceUpdate, int ordinal) {
    public int percent() {
      if (total <= 0) return -1;
      return done >= total ? 100 : Math.min(99, (int) (100d * done / total));
    }
  }

  public SdFileProgress(Phase phase, long total, int ordinal) {
    this.ordinal = ordinal;
    this.phase = phase;
    this.total = total;
    start = updated = SystemClock.elapsedRealtime();
    active.set(this);
  }

  public synchronized void advance(long count) {
    if (count <= 0) return;
    done += count;
    updated = SystemClock.elapsedRealtime();
  }

  public static Snapshot current() {
    var item = active.get();
    if (item == null) return null;
    synchronized (item) {
      long now = SystemClock.elapsedRealtime();
      // Avoid changing the layout for every photo in a fast burst.
      if (item.phase == Phase.PHOTO && now - item.start < PHOTO_DETAIL_DELAY_MS) return null;
      return new Snapshot(
          item.phase, item.done, item.total, (now - item.updated) / 1000, item.ordinal);
    }
  }

  @Override
  public void close() {
    active.compareAndSet(this, null);
  }
}
