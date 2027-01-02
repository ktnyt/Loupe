package jp.nano.rawgallery;

import android.content.ContentUris;
import android.content.Context;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.MediaStore;
import java.io.InterruptedIOException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.E2Target.Phase;
import jp.nano.rawgallery.E2Target.Status;
import jp.nano.rawgallery.E2TargetPlan.Pin;
import jp.nano.rawgallery.E2TargetStore.Run;
import org.json.JSONObject;

/**
 * A single writer owns a resumable request. Each invocation rebuilds protection from current data.
 */
final class E2TargetRun implements E2Space.Boundary {
  private static final AtomicReference<E2TargetRun> current = new AtomicReference<>();
  private static final String CHANGED = "対象の写真、保護状態または保管記録が変わりました。対象を確認し直してください。";
  private final Context c;
  private final E2TargetStore store;
  private final String token;
  private final BooleanSupplier interrupted;
  private final long started = SystemClock.elapsedRealtime();
  private volatile boolean cancelled;
  private long nextCheck;
  private boolean goalReached, completed;
  private volatile Status status;
  private Run run;
  private List<Pin> pins;
  private int done, bound, end, checkedUntil;
  private long bytes, free, galleryTaken;

  private E2TargetRun(Context c, E2TargetStore store, String token, BooleanSupplier stopped) {
    this.c = c;
    this.store = store;
    this.token = token;
    this.interrupted = stopped;
  }

  static boolean active(String id) {
    var worker = current.get();
    return worker != null && worker.token.equals(id);
  }

  static Status progress(String id) {
    var worker = current.get();
    return worker != null && worker.token.equals(id) ? worker.status : null;
  }

  static void stop(String id) {
    var worker = current.get();
    if (worker != null && worker.token.equals(id)) worker.cancelled = true;
  }

  static boolean execute(Context c, String id, BooleanSupplier stopped, E2Space.Remote remote)
      throws Exception {
    try (var store = new E2TargetStore(c)) {
      var worker = new E2TargetRun(c, store, id, stopped);
      if (!current.compareAndSet(null, worker)) return true;
      try {
        return worker.work(remote);
      } finally {
        current.compareAndSet(worker, null);
      }
    }
  }

  private boolean stopped() {
    return cancelled || Thread.currentThread().isInterrupted() || interrupted.getAsBoolean();
  }

  // Keep the all-library walk cheap. Verification and each release check conditions directly.
  private boolean scanStopped() {
    if (cancelled || Thread.currentThread().isInterrupted()) return true;
    long now = SystemClock.elapsedRealtime();
    if (now < nextCheck) return false;
    nextCheck = now + 500;
    return interrupted.getAsBoolean();
  }

  private void check() throws InterruptedIOException {
    if (stopped()) throw new InterruptedIOException();
  }

  private boolean work(E2Space.Remote remote) throws Exception {
    if (!store.transition(token, Phase.RUNNING, "対象を確認中", null, E2TargetStore.ACTIVE)) return false;
    run = store.read();
    if (run == null || !token.equals(run.token()) || !run.runnable()) return false;
    done = run.done();
    bytes = run.bytes();
    checkedUntil = run.checkedUntil();
    try {
      check();
      free = available();
      status = E2Target.status(run, Phase.RUNNING, "前回の結果を確認中", 0);
      pins = store.pins(run);
      if (run.pending()) {
        if (released()) saved();
        else checkpoint(false);
      }
      if (finished()) return complete();
      show("セレクトと共有履歴を確認中");
      var space = new E2Space(c, true);
      var eligible = new HashMap<String, E2Space.Item>();
      for (var item : space.allDates(this::scanStopped)) {
        if (eligible.put(item.key(), item) != null) throw new E2Space.Problem(CHANGED);
      }
      while (!finished()) {
        check();
        free = available();
        if (finished()) break;
        // A partially released group never borrows a new member on resume.
        end = checkedUntil > done ? checkedUntil : E2TargetPlan.end(pins, done, space.zone);
        var selected = new ArrayList<E2Space.Item>();
        for (int i = done; i < end; i++) {
          Pin pin = pins.get(i);
          E2Space.Item item = eligible.get(pin.key());
          if (item == null
              || pin.taken() != item.date()
              || pin.bytes() != item.gallery().size
              || pin.generation() != item.candidate().generation()
              || pin.row() != ContentUris.parseId(item.candidate().photo().uri))
            throw new E2Space.Problem(CHANGED);
          selected.add(item);
        }
        bound = done;
        show("クラウドの復元一覧を確認中");
        space.verify(selected, this::stopped, this::show, remote, this);
        check();
        show("解放前に復元一覧を再確認中");
        space.release(this::stopped, this::show, remote, this);
      }
      return complete();
    } catch (Exception failure) {
      if (cancelled) return false;
      if (goalReached && failure instanceof E2Space.Problem) return complete();
      Thread.interrupted();
      boolean retry =
          interrupted.getAsBoolean()
              || failure instanceof InterruptedIOException
              || PhotoReviewSource.busy(c)
              || E2Cleanup.reconciling();
      String message =
          retry
              ? "再開待ち"
              : failure instanceof E2Space.Problem || failure instanceof PhotoReviewSource.Problem
                  ? failure.getMessage()
                  : "照合または解放を完了できませんでした。保存先とクラウドの状態を確認してください。";
      if (!retry) DiagnosticLog.exception("e2_target.run", "blocked", failure);
      boolean changed =
          store.transition(
              token, retry ? Phase.WAITING : Phase.BLOCKED, message, null, E2TargetStore.ACTIVE);
      return changed && retry;
    }
  }

  private long elapsed() {
    return run.elapsed() + SystemClock.elapsedRealtime() - started;
  }

  private void show(String message) {
    long estimate = E2TargetPlan.remaining(elapsed(), bytes, run.limit(), free, run.goal());
    status =
        new Status(
            token,
            Phase.RUNNING,
            message,
            run.percent(),
            free,
            run.goal(),
            done,
            run.count(),
            bytes,
            run.limit(),
            estimate,
            done < pins.size() ? pins.get(done).taken() : 0,
            false);
  }

  private long available() throws Exception {
    var a = E2Target.measure(c, run.volume(), run.epoch(), run.bucket(), run.zone(), run.days());
    if (a.total() != run.total()) throw new E2Space.Problem("外部ストレージの容量が変わりました。");
    return a.free();
  }

  private boolean finished() {
    return completed || free >= run.goal() || done == run.count() || bytes >= run.limit();
  }

  private boolean complete() throws Exception {
    if (!completed) checkpoint(false);
    return false;
  }

  private void checkpoint(boolean pending) throws Exception {
    completed = store.checkpoint(run, done, bytes, elapsed(), free, checkedUntil, pending);
  }

  private boolean matches(Pin pin, JSONObject receipt) throws Exception {
    return receipt != null
        && pin.key().equals(receipt.getString("key"))
        && pin.version().equals(receipt.getString("version"))
        && pin.sha().equals(receipt.getString("sha"))
        && pin.bytes() == receipt.getLong("size")
        && run.bucket().equals(receipt.getString("bucket"));
  }

  @Override
  public boolean accepts(E2Space.Item item, JSONObject receipt) throws Exception {
    if (bound >= end) return false;
    var pin = pins.get(bound++);
    return pin.key().equals(item.key()) && matches(pin, receipt);
  }

  @Override
  public void verified() throws Exception {
    check();
    if (bound != end) throw new E2Space.Problem(CHANGED);
    checkedUntil = end;
    checkpoint(false);
  }

  @Override
  public boolean before(E2Cleanup.Card card) throws Exception {
    if (completed) return false;
    check();
    free = available();
    if (finished()) return false;
    if (done >= checkedUntil
        || !matches(pins.get(done), card.receipt())
        || pins.get(done).bytes() > run.limit() - bytes) throw new E2Space.Problem(CHANGED);
    galleryTaken = card.gallery().taken;
    return true;
  }

  private boolean deleting;

  @Override
  public void deleting() throws Exception {
    checkpoint(true);
    deleting = true;
  }

  @Override
  public void retained() throws Exception {
    checkpoint(false);
    deleting = false;
  }

  @Override
  public boolean allowed() {
    if (stopped()) return false;
    try {
      var r = store.read();
      if (r == null
          || !token.equals(r.token())
          || !r.runnable()
          || r.pending() != deleting
          || r.done() != done
          || r.checkedUntil() != checkedUntil
          || r.bytes() != bytes) return false;
      // Also called under the same destination lock as the pause and cancel actions.
      free = available();
      if (free >= run.goal()) {
        goalReached = true;
        return false;
      }
      return E2Space.oldCapture(
          pins.get(done).taken(),
          galleryTaken,
          System.currentTimeMillis(),
          run.days(),
          ZoneId.of(run.zone()));
    } catch (Exception changed) {
      return false;
    }
  }

  @Override
  public void saved() throws Exception {
    deleting = false;
    bytes = Math.addExact(bytes, pins.get(done).bytes());
    done++;
    // The durable receipt is already committed. A failed remount check must not lose that count.
    try {
      free = available();
    } catch (Exception unavailable) {
      free = -1;
      checkpoint(false);
      throw unavailable;
    }
    checkpoint(false);
    show("解放した写真を確認中");
  }

  // A missing row is evidence only with a mounted card and full visibility.
  private void requireVisibleCard() throws Exception {
    check();
    if (!android.os.Environment.isExternalStorageManager()
        || !E2Settings.hasPhotoAccess(c)
        || !MediaStore.getExternalVolumeNames(c).contains(run.volume()))
      throw new E2Space.Problem("中断した写真を確認するには保存先の接続と写真・全ファイルへのアクセス権限が必要です。");
    free = available();
  }

  // Stopped tasks may account for one outstanding receipt but cannot schedule or remove anything.
  static void accountStopped(Context c, E2TargetStore store, Run r) throws Exception {
    if (!r.finished() || !r.pending()) throw new IllegalArgumentException();
    var check = new E2TargetRun(c, store, r.token(), () -> false);
    check.run = r;
    check.done = r.done();
    check.pins = store.pins(r);
    boolean removed = check.released();
    store.resolveStopped(r, removed ? check.pins.get(check.done).bytes() : 0, check.free);
  }

  private boolean released() throws Exception {
    requireVisibleCard();
    if (!E2SyncJob.ORIGINALS.tryLock()) throw new InterruptedIOException();
    try (var records = E2Settings.openRecords(c)) {
      Pin p = pins.get(done);
      var record = records.get(p.key());
      if (!matches(p, record)) throw new E2Space.Problem(CHANGED);
      Uri uri = ContentUris.withAppendedId(MediaStore.Files.getContentUri(run.volume()), p.row());
      var args = new android.os.Bundle();
      args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
      args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
      try (var row =
          c.getContentResolver()
              .query(
                  uri,
                  new String[] {"generation_modified", "_size", "is_pending", "is_trashed"},
                  args,
                  null)) {
        if (row == null) throw new E2Space.Problem(CHANGED);
        boolean exists = row.moveToFirst();
        requireVisibleCard();
        if (exists && (row.getInt(2) != 0 || row.getInt(3) != 0))
          throw new E2Space.Problem("写真が保留中またはゴミ箱にあります。元の場所に戻して確認してください。");
        boolean intent =
            E2Cleanup.RELEASING.equals(record.getString("state"))
                && run.volume().equals(record.getString("cleanupVolume"))
                && run.epoch().equals(record.getString("cleanupDb"))
                && p.generation() == record.getLong("cleanupGeneration")
                && p.row() == ContentUris.parseId(Uri.parse(record.getString("uri")));
        // A verified receipt has not crossed the deletion barrier. A changed row will fail
        // the next eligibility check, but cannot strand this request as an unknown removal.
        if (exists && "verified".equals(record.getString("state"))) return false;
        if (exists && row.getLong(0) == p.generation() && row.getLong(1) == p.bytes() && intent) {
          records.put(record, "verified");
          return false;
        }
        if (!exists
            && (intent || E2Cleanup.released(record))
            && p.row() == ContentUris.parseId(Uri.parse(record.getString("uri")))
            && run.volume().equals(record.getString("cleanupVolume"))
            && run.epoch().equals(record.getString("cleanupDb"))
            && p.generation() == record.getLong("cleanupGeneration")) {
          var preview = E2Cleanup.preview(c, E2Cleanup.galleryPhoto(record).uri);
          PhotoRepository.bitmap(preview, 256).recycle();
          if (intent) records.put(record, E2Cleanup.RELEASED);
          return true;
        }
        throw new E2Space.Problem("中断時の解放結果を確定できません。保存先を確認してください。");
      }
    } finally {
      E2SyncJob.ORIGINALS.unlock();
    }
  }
}
