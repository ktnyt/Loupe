package jp.nano.rawgallery;

import jp.nano.rawgallery.camera.ImportProgress;
import jp.nano.rawgallery.camera.SdFileProgress;

/** One stage vocabulary for the import screen, library band and navigation accessibility. */
public final class ImportProgressPresentation {
  public final String primary, secondary;
  public final int done, total, filePercent;
  public final boolean rich, reserveFileBar;

  private ImportProgressPresentation(
      String primary, String secondary, int done, int total, boolean rich) {
    this(primary, secondary, done, total, rich, -1, false);
  }

  private ImportProgressPresentation(
      String primary,
      String secondary,
      int done,
      int total,
      boolean rich,
      int filePercent,
      boolean reserveFileBar) {
    this.reserveFileBar = reserveFileBar;
    this.filePercent = filePercent;
    this.primary = primary;
    this.secondary = secondary;
    this.done = done;
    this.total = total;
    this.rich = rich;
  }

  public String text() {
    return secondary.isEmpty() ? primary : primary + "\n" + secondary;
  }

  public String accessibility() {
    return text().replace('\n', '、');
  }

  public static ImportProgressPresentation current() {
    ImportProgress state = ImportProgress.INSTANCE;
    var p = state.getPhoto();
    if (p == null) {
      String label =
          state.getActive()
              ? state.getWaiting()
                  ? value(state.getStatus(), "カメラ接続待ち")
                  : state.getTotal() > 0 ? "カメラから取り込み中" : "カメラを確認しています"
              : value(state.getLastMessage(), "まだ取り込んでいません");
      String count =
          state.getActive() && !state.getWaiting() && state.getTotal() > 0
              ? count(state.getDone(), state.getTotal())
              : "";
      return new ImportProgressPresentation(label, count, state.getDone(), state.getTotal(), false);
    }
    if (state.getActive() && state.getWaiting()) {
      String primary =
          state.getStopRequested() ? "取り込みを中止しています" : value(state.getStatus(), "カメラ接続待ち");
      return new ImportProgressPresentation(primary, summary(p), 0, -1, true);
    }
    String primary;
    String secondary;
    switch (p.getStage()) {
      case LISTING:
        primary = "ファイルの一覧を確認中";
        secondary =
            p.getTotal() < 0
                ? (p.getProcessed() < 0 ? "総数を確認中" : p.getProcessed() + "件を検出 · 総数を確認中")
                : count(p.getProcessed(), p.getTotal());
        break;
      case HISTORY:
        primary = "取り込み履歴を確認中";
        secondary = count(p.getProcessed(), p.getTotal());
        if (p.getKnown() >= 0) secondary += " · " + known(p);
        break;
      case CONTENT:
      case SAVING:
        primary = "ファイルを確認・取り込み中";
        secondary = "要確認 " + count(p.getProcessed(), p.getTotal());
        if (p.getIndexPending() > 0) secondary += " · 登録待ち " + p.getIndexPending() + "件";
        if (p.getKnown() >= 0) secondary += " · " + known(p);
        if (p.getSaved() >= 0) secondary += " · 新規保存 " + p.getSaved() + "件";
        String detail = p.getSourceBytes() >= 0 ? "読取 " + bytes(p.getSourceBytes()) : "";
        if (!state.getActive() || state.getStopRequested()) {
          if (!detail.isEmpty()) secondary += " · " + detail;
          break;
        }
        // Keep the heading, byte row and bar space stable between consecutive photos.
        var file = SdFileProgress.current();
        if (file != null) {
          String ordinal = file.ordinal() > 0 ? file.ordinal() + "件目 · " : "";
          String percent = file.percent() < 0 ? "" : file.percent() + "%";
          if (file.phase() == SdFileProgress.Phase.PHOTO) {
            detail = ordinal + (percent.isEmpty() ? "" : percent + " · ") + fileDetail(file);
          } else {
            primary =
                file.phase().label
                    + (file.phase() == SdFileProgress.Phase.SYNC || percent.isEmpty()
                        ? ""
                        : "　" + percent);
            detail = ordinal + fileDetail(file);
          }
        }
        return new ImportProgressPresentation(
            primary,
            (detail.isEmpty() ? "転送量は不明" : detail) + "\n" + secondary,
            p.getProcessed(),
            p.getTotal(),
            true,
            file == null ? -1 : file.percent(),
            true);
      case INDEX_PENDING:
        primary = "Androidへの登録待ち";
        secondary = summary(p) + "\n" + state.getLastMessage();
        break;
      case NO_CANDIDATES:
        primary = value(state.getLastMessage(), "取り込める写真がありません。");
        secondary = "";
        break;
      default:
        primary =
            switch (p.getStage()) {
              case COMPLETE -> "取り込み完了";
              case CANCELLED -> "取り込みを中止しました";
              case FAILED -> "取り込みに失敗しました";
              default -> "取り込み終了";
            };
        secondary = summary(p);
        if (p.getStage() == ImportProgress.PhotoStage.FAILED && state.getLastMessage() != null)
          primary += " · " + state.getLastMessage();
        break;
    }
    if (state.getActive() && state.getStopRequested()) primary = "取り込みを中止しています";
    return new ImportProgressPresentation(primary, secondary, p.getProcessed(), p.getTotal(), true);
  }

  private static String summary(ImportProgress.PhotoState p) {
    String text = p.getSaved() >= 0 ? "新規保存 " + p.getSaved() + "件" : "";
    if (p.getHistoryReceipts()) {
      if (p.getKnown() > 0) text += (text.isEmpty() ? "" : " · ") + known(p);
      if (p.getContentMatches() > 0)
        text += (text.isEmpty() ? "" : " · ") + "内容一致 " + p.getContentMatches() + "件";
    } else {
      int existing =
          p.getKnown() < 0
              ? p.getContentMatches()
              : p.getKnown() + Math.max(0, p.getContentMatches());
      if (existing >= 0) text += (text.isEmpty() ? "" : " · ") + "保存済み " + existing + "件";
    }
    if (p.getIndexPending() > 0) text += " · 登録待ち " + p.getIndexPending() + "件";
    if (p.getSourceBytes() >= 0)
      text += (text.isEmpty() ? "" : " · ") + "読取 " + bytes(p.getSourceBytes());
    return text;
  }

  private static String known(ImportProgress.PhotoState p) {
    return (p.getHistoryReceipts() ? "取り込み履歴あり " : "保存済み ") + p.getKnown() + "件";
  }

  private static String value(String text, String fallback) {
    return text == null ? fallback : text;
  }

  private static String count(int done, int total) {
    return done < 0 ? "件数を確認中" : total < 0 ? done + "件を確認" : done + " / " + total + "件";
  }

  static String fileDetail(SdFileProgress.Snapshot file) {
    String detail = bytes(file.done());
    if (file.total() > 0) detail += " / " + bytes(file.total());
    if (file.secondsSinceUpdate() >= 5) detail += " · " + file.secondsSinceUpdate() + "秒間進捗なし";
    return detail;
  }

  private static String bytes(long bytes) {
    if (bytes < 1024) return bytes + " B";
    if (bytes < 1024 * 1024)
      return String.format(java.util.Locale.JAPAN, "%.1f KiB", bytes / 1024d);
    return String.format(java.util.Locale.JAPAN, "%.1f MiB", bytes / (1024d * 1024));
  }
}
