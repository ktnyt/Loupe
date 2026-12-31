package jp.nano.rawgallery;

import android.os.SystemClock;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Process-local progress. A late producer can only update its own run. */
final class GalleryProgress {
  private GalleryProgress() {}

  enum Stage {
    MEDIA("端末の写真と動画を確認中"),
    FOLDERS("フォルダをスキャン中"),
    RECONCILE("一覧と保存記録を照合中"),
    METADATA("撮影情報を確認中"),
    PUBLISH("一覧に反映中"),
    RECOVERY("写真の内容を確認中"),
    INVENTORY("プレビューの有無を確認中"),
    PREPARING("表示用の画像を準備中");
    final String label;

    Stage(String label) {
      this.label = label;
    }
  }

  enum State {
    RUNNING,
    COMPLETE,
    INCOMPLETE,
    INTERRUPTED,
    FAILED
  }

  static volatile Run scan, recovery, preview;

  static boolean scanIncomplete() {
    Run last = scan;
    return last != null && last.snapshot().state() == State.INCOMPLETE;
  }

  static Run startScan() {
    return scan = new Run(Stage.MEDIA);
  }

  static Run startRecovery() {
    return recovery = new Run(Stage.RECOVERY);
  }

  static Run startPreview() {
    return preview = new Run(Stage.INVENTORY);
  }

  static final class Run implements AutoCloseable {
    private final long started = SystemClock.elapsedRealtime();
    private long changed = started, ended, wall;
    private Stage stage;
    private int done = -1, total = -1, rejected;
    private State state = State.RUNNING;

    Run(Stage stage) {
      this.stage = stage;
    }

    synchronized void update(Stage next, int count, int target) {
      if (state != State.RUNNING || (stage == next && done == count && total == target)) return;
      stage = next;
      done = count;
      total = target;
      changed = SystemClock.elapsedRealtime();
    }

    synchronized void complete(int count) {
      if (state != State.RUNNING) return;
      done = count;
      finish(State.COMPLETE);
    }

    synchronized void recovered(int verified, int rejected) {
      if (state != State.RUNNING) return;
      this.rejected = rejected;
      complete(verified);
    }

    synchronized void incomplete() {
      finish(State.INCOMPLETE);
    }

    synchronized void fail() {
      finish(State.FAILED);
    }

    @Override
    public synchronized void close() {
      finish(State.INTERRUPTED);
    }

    private void finish(State result) {
      if (state != State.RUNNING) return;
      state = result;
      ended = SystemClock.elapsedRealtime();
      wall = System.currentTimeMillis();
    }

    synchronized Snapshot snapshot() {
      long now = state == State.RUNNING ? SystemClock.elapsedRealtime() : ended;
      return new Snapshot(
          stage,
          state,
          done,
          total,
          rejected,
          (now - started) / 1000,
          (now - changed) / 1000,
          wall);
    }
  }

  record Snapshot(
      Stage stage,
      State state,
      int done,
      int total,
      int rejected,
      long seconds,
      long unchanged,
      long wall) {
    boolean active() {
      return state == State.RUNNING;
    }

    String title() {
      if (active()) return stage.label;
      if (state == State.INCOMPLETE) return "写真一覧の更新を保留中";
      if (state == State.COMPLETE && stage == Stage.RECOVERY) return "写真の内容確認（直近の結果）";
      String name = stage == Stage.RECOVERY ? "写真の内容確認" : "写真一覧の更新";
      return name
          + switch (state) {
            case INTERRUPTED -> "を中断";
            case FAILED -> "に失敗";
            default -> "が完了";
          };
    }

    String detail() {
      if (state == State.INCOMPLETE) return "一部のフォルダを読み取れませんでした。保存先の接続を確認してください。";
      if (state == State.COMPLETE && stage == Stage.RECOVERY)
        return "確認済み " + number(done) + "枚\n確認できず " + number(rejected) + "枚";
      if (state == State.COMPLETE) return number(done) + "件を一覧に反映";
      if (done < 0) return "";
      if (stage == Stage.RECOVERY) return number(done) + "枚を確認";
      String count = number(done) + (total > 0 ? " / " + number(total) : "") + "件";
      if (stage == Stage.PUBLISH) return count + "を処理";
      return count + "を確認";
    }

    String time() {
      if (!active())
        return new SimpleDateFormat("HH:mm:ss", Locale.JAPAN).format(new Date(wall))
            + "　所要 "
            + (seconds == 0 ? "1秒未満" : duration(seconds));
      return "経過 " + duration(seconds) + (unchanged >= 10 ? "　進捗更新から " + duration(unchanged) : "");
    }

    private static String number(int value) {
      return String.format(Locale.JAPAN, "%,d", value);
    }

    private static String duration(long value) {
      return (value >= 60 ? value / 60 + "分" : "") + value % 60 + "秒";
    }
  }
}
