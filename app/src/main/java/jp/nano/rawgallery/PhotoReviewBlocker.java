package jp.nano.rawgallery;

import android.content.Context;
import android.os.SystemClock;
import jp.nano.rawgallery.camera.CameraImportGate;
import jp.nano.rawgallery.camera.ImportProgress;

/** The scan checks busy per photo. Only the waiting worker samples progress and formats text. */
final class PhotoReviewBlocker {
  private final Context context;
  private final Estimate estimate = new Estimate();

  PhotoReviewBlocker(Context context) {
    this.context = context;
  }

  static boolean busy(Context context) {
    return CameraImportGate.busyForDisplayRecovery()
        || PhotoMoveStatus.current().running()
        || StagedPhotoTransfer.state(context).transferring()
        || E2Cleanup.progress() != null
        || E2TransferStatus.restoringLocally();
  }

  void reset() {
    estimate.stage = null;
  }

  String describe() {
    long now = SystemClock.elapsedRealtime();
    var move = PhotoMoveStatus.current();
    if (move.running()) {
      var batch = move.batch();
      return batch == null
          ? estimate.sample("写真の移動を準備中", -1, -1, now)
          : estimate.sample("写真を移動中", batch.done(), batch.total(), now);
    }
    var staged = StagedPhotoTransfer.state(context);
    if (staged.transferring())
      return estimate.sample("外部ストレージに転送中", staged.moved(), staged.total(), now);
    if (CameraImportGate.busyForDisplayRecovery()) {
      var progress = ImportProgress.INSTANCE;
      if (progress.getActive()) {
        var stage = ImportProgressPresentation.current();
        if (progress.getWaiting() || progress.getStopRequested())
          return estimate.sample(stage.primary, -1, -1, now);
        return estimate.sample(stage.primary, stage.done, stage.total, now);
      }
      String label =
          CameraImportGate.isPreparationReserved()
              ? "カメラからの取り込みを準備中"
              : CameraImportGate.hasAcceptedTransfer() || CameraImportGate.isForegroundIoLocked()
                  ? "カメラからの取り込み中"
                  : "外部ストレージへの転送を準備中";
      return estimate.sample(label, -1, -1, now);
    }
    var cleanup = E2Cleanup.progress();
    if (cleanup != null)
      return estimate.sample("クラウド保管済みの写真を端末で整理中", cleanup.processed(), cleanup.total(), now);
    if (E2TransferStatus.restoringLocally()) return estimate.sample("クラウドの写真を端末に復元中", -1, -1, now);
    estimate.stage = null;
    return "";
  }

  /** Measure only work observed within a single stage, even when review starts mid-batch. */
  static final class Estimate {
    private String stage;
    private int first, previous, total;
    private long started, changed;

    String sample(String label, int done, int count, long now) {
      if (!label.equals(stage) || total != count || done < previous) {
        stage = label;
        total = count;
        first = done;
        started = changed = now;
      }
      if (done != previous) changed = now;
      previous = done;
      String progress = done < 0 ? "" : " " + done + (count > 0 ? " / " + count : "") + "件";
      String time;
      if (now - changed >= 10_000) {
        time = "残り時間は不明（" + (now - changed) / 1000 + "秒間、進捗の更新なし）";
      } else if (done < 0 || count <= 0) {
        time = "残り時間は不明（" + (done < 0 ? "進捗を取得できません" : "総数を確認中") + "）";
      } else if (done >= count) {
        time = "残り時間は不明（終了処理中）";
      } else if (first < 0 || done == first || now == started) {
        time = "残り時間を計算するため、処理速度を測定中";
      } else {
        time = "この工程はあと約" + PhotoReviewTime.duration(count - done, now - started, done - first);
      }
      return label + progress + "\n" + time;
    }
  }
}
