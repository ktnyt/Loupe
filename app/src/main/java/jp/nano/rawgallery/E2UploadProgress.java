package jp.nano.rawgallery;

import android.os.SystemClock;

/** One automatic upload. No file identifier or filename crosses into the dashboard. */
final class E2UploadProgress implements E2Archive.ByteProgress {
  enum Stage {
    FINGERPRINT,
    LOOKUP,
    READING,
    PREPARING,
    SENDING,
    WAITING,
    VERIFYING,
    CHECKING_BYTES
  }

  record Snapshot(Stage stage, long bytes, long total, long idleSeconds) {}

  private final long started, total;
  private long bytes, updated;
  private Stage stage = Stage.READING;

  E2UploadProgress(long total, long now) {
    this.total = total;
    started = updated = now;
  }

  synchronized void reading(long now) {
    stage = Stage.READING;
    bytes = 0;
    updated = now;
  }

  synchronized void fingerprint() {
    stage = Stage.FINGERPRINT;
  }

  @Override
  public synchronized void startBytes(long size) {
    stage = stage == Stage.VERIFYING ? Stage.CHECKING_BYTES : Stage.SENDING;
    bytes = 0;
    updated = SystemClock.elapsedRealtime();
  }

  @Override
  public synchronized void bytesRead(long value) {
    bytes = value;
    updated = SystemClock.elapsedRealtime();
    if (bytes == total) {
      stage =
          switch (stage) {
            case FINGERPRINT -> Stage.LOOKUP;
            case READING -> Stage.PREPARING;
            case SENDING -> Stage.WAITING;
            default -> Stage.VERIFYING;
          };
    }
  }

  @Override
  public synchronized E2Archive.ByteProgress verifying() {
    stage = Stage.VERIFYING;
    bytes = 0;
    updated = SystemClock.elapsedRealtime();
    return this;
  }

  synchronized Snapshot snapshot(long now) {
    // Fast photos should not add and remove a line at each completion.
    if (now - started < 5000) return null;
    return new Snapshot(stage, bytes, total, Math.max(0, now - updated) / 1000);
  }
}
