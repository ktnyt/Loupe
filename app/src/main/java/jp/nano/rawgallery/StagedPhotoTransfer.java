package jp.nano.rawgallery;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.storage.StorageManager;
import android.util.Log;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import jp.nano.rawgallery.camera.CameraImportGate;
import jp.nano.rawgallery.camera.CameraImportLedger;
import jp.nano.rawgallery.camera.CameraPhotoPublisher;
import jp.nano.rawgallery.camera.HistoryDb;
import jp.nano.rawgallery.camera.MountedCameraCard;
import jp.nano.rawgallery.camera.SdSourceRegistrations;
import jp.nano.rawgallery.camera.StagedDestinationProbe;

/** Durable queue for verified SD photos that have been saved to internal storage. */
public final class StagedPhotoTransfer {
  public enum Phase {
    IDLE,
    QUEUED,
    TRANSFERRING,
    WAITING_DESTINATION,
    PERMISSION_NEEDED,
    RETRY_WAIT,
    PAUSED,
    COMPLETE
  }

  public record State(int pending, int moved, Phase phase, String message) {}

  enum Step {
    EMPTY,
    CONTINUE,
    PRIORITY_WAIT,
    HANDOFF_WAIT,
    RETRY,
    PAUSED
  }

  private static final int JOB = 84;
  private static final int WAITING_NOTICE = 2046;
  private static final String CHANNEL = "staged_sd_transfer";
  private static final Handler MAIN = new Handler(Looper.getMainLooper());
  private static final CopyOnWriteArrayList<Runnable> OBSERVERS = new CopyOnWriteArrayList<>();
  private static final ExecutorService STATUS = Executors.newSingleThreadExecutor();
  private static final AtomicBoolean REFRESHING = new AtomicBoolean();
  private static final ReentrantLock EXECUTION = new ReentrantLock();
  private static volatile State state = new State(0, 0, Phase.IDLE, "");
  // State publication and ownership changes use the same monitor across job/service handoffs.
  private static Attempt activeAttempt;
  private static final AtomicLong PAUSE_REVISION = new AtomicLong();

  private StagedPhotoTransfer() {}

  static final class Attempt {
    static CameraImportLedger.StagedTransfer selectPending(
        List<CameraImportLedger.StagedTransfer> pending,
        Predicate<String> writable,
        Supplier<Set<String>> visible) {
      var firstByVolume = new LinkedHashMap<String, CameraImportLedger.StagedTransfer>();
      for (var item : pending) {
        if (firstByVolume.putIfAbsent(item.volume(), item) == null && writable.test(item.volume()))
          return item;
      }
      if (firstByVolume.size() == 1) return pending.get(0);

      Set<String> visibleVolumes = visible.get();
      for (var item : firstByVolume.values()) {
        String uuid = SdSourceRegistrations.normalizeVolumeUuid(item.volume());
        if (uuid != null && visibleVolumes.contains(uuid)) return item;
      }
      return pending.get(0);
    }

    Step step(Context context, BooleanSupplier cancelled, Runnable keepAwake) {
      return StagedPhotoTransfer.step(context, this, cancelled, keepAwake);
    }

    void finish(Context context) {
      synchronized (StagedPhotoTransfer.class) {
        if (activeAttempt == this) leaveActivePhase(context);
      }
    }
  }

  public static State state(Context context) {
    return state;
  }

  public static Runnable observe(Context context, Runnable changed) {
    OBSERVERS.add(changed);
    return () -> OBSERVERS.remove(changed);
  }

  public static void kick(Context context) {
    Context app = context.getApplicationContext();
    if (!REFRESHING.compareAndSet(false, true)) return;
    STATUS.execute(
        () -> {
          try {
            var ledger = CameraImportLedger.get(app);
            State previous = state;
            var counts = ledger.stagedCounts();
            boolean paused;
            synchronized (StagedPhotoTransfer.class) {
              paused = paused(app);
              if (state == previous) {
                Phase phase = previous.phase();
                if (paused) phase = Phase.PAUSED;
                else if (phase == Phase.IDLE || phase == Phase.PAUSED || phase == Phase.COMPLETE)
                  phase = Phase.QUEUED;
                publish(counts, phase);
              }
            }
            if (ledger.hasStagedPublication() || !paused && counts.pending() != 0)
              schedule(app, false);
          } catch (RuntimeException unavailable) {
            Log.w("LoupeStagedTransfer", "Could not refresh transfer state", unavailable);
          } finally {
            REFRESHING.set(false);
          }
        });
  }

  public static void intakeFinished(Context context) {
    Context app = context.getApplicationContext();
    STATUS.execute(
        () -> {
          try {
            if (!paused(app)
                && CameraImportLedger.get(app).stagedCounts().pending() != 0
                && !StagedPhotoTransferService.isForeground()) schedule(app, true);
          } finally {
            kick(app);
          }
        });
  }

  /** A real platform mount can wake the exact destination before its retry delay expires. */
  public static final class DestinationMounted extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
      if (!Intent.ACTION_MEDIA_MOUNTED.equals(intent.getAction())) return;
      var pendingResult = goAsync();
      Context app = context.getApplicationContext();
      STATUS.execute(
          () -> {
            try {
              if (EXECUTION.isLocked() || paused(app) || StagedPhotoTransferService.isForeground())
                return;
              // The OS can announce a mounted card before MediaStore publishes its volume.
              // This event only wakes a worker; the worker verifies the destination before writing.
              String mounted = MountedCameraCard.notifiedVolumeUuid(intent);
              if (CameraImportLedger.get(app).stagedTransfers().stream()
                  .anyMatch(
                      item ->
                          mounted == null
                              ? PhotoStorage.directoryIfWritable(app, item.volume()) != null
                              : mounted.equalsIgnoreCase(item.volume()))) schedule(app, true);
            } catch (RuntimeException unavailable) {
              Log.w("LoupeStagedTransfer", "Could not refresh storage after mount", unavailable);
            } finally {
              pendingResult.finish();
            }
          });
    }
  }

  public static void retry(Context context) {
    preferences(context).edit().putBoolean("paused", false).apply();
    promote(context);
    kick(context);
  }

  public static void pause(Context context) {
    if (!preferences(context).edit().putBoolean("paused", true).commit()) return;
    PAUSE_REVISION.incrementAndGet();
    synchronized (StagedPhotoTransfer.class) {
      publish(currentCounts(), Phase.PAUSED);
    }
    kick(context);
  }

  public static void promote(Context context) {
    if (paused(context)) return;
    try {
      context.startForegroundService(new Intent(context, StagedPhotoTransferService.class));
    } catch (IllegalStateException | SecurityException unavailable) {
      // Persisted recovery also serves starts for which Android withholds foreground eligibility.
      kick(context);
    }
  }

  /** Commit the durable wake before MediaStore may expose the first staged original. */
  public static void prepareIntake(Context context) throws IOException {
    if (!schedule(context, true))
      throw new IOException("Could not schedule recovery for staged SD import");
  }

  private static boolean schedule(Context context, boolean replace) {
    try {
      JobScheduler scheduler = context.getSystemService(JobScheduler.class);
      if (!replace && scheduler.getPendingJob(JOB) != null) return true;
      return scheduler.schedule(
              new JobInfo.Builder(JOB, new ComponentName(context, StagedPhotoTransferJob.class))
                  .setPersisted(true)
                  .setMinimumLatency(replace ? 3_000 : 0)
                  .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                  .build())
          == JobScheduler.RESULT_SUCCESS;
    } catch (IllegalArgumentException | IllegalStateException | SecurityException unavailable) {
      Log.w("LoupeStagedTransfer", "Could not schedule transfer recovery", unavailable);
      return false;
    }
  }

  private static android.content.SharedPreferences preferences(Context context) {
    return context.getSharedPreferences("staged_sd_transfer", Context.MODE_PRIVATE);
  }

  static boolean paused(Context context) {
    return preferences(context).getBoolean("paused", false);
  }

  static long pauseRevision() {
    return PAUSE_REVISION.get();
  }

  static State presentation(CameraImportLedger.StagedCounts counts, Phase phase) {
    if (counts.pending() == 0) phase = counts.moved() == 0 ? Phase.IDLE : Phase.COMPLETE;
    String message =
        switch (phase) {
          case IDLE -> "";
          case QUEUED -> "内部に保存した写真の転送を待っています。";
          case TRANSFERRING -> "取り込んだ写真を外部ストレージに転送しています。";
          case WAITING_DESTINATION -> "転送先のmicroSDカードを接続してください。";
          case PERMISSION_NEEDED -> "カードリーダーへのアクセスを許可してください。";
          case RETRY_WAIT -> "内部ストレージの写真を保持しています。後でもう一度転送します。";
          case PAUSED -> "外部ストレージへの転送を一時停止しました。";
          case COMPLETE -> "外部ストレージへの転送が完了しました。";
        };
    return new State(counts.pending(), counts.moved(), phase, message);
  }

  private static CameraImportLedger.StagedCounts currentCounts() {
    State current = state;
    return new CameraImportLedger.StagedCounts(current.pending(), current.moved());
  }

  private static synchronized void leaveActivePhase(Context context) {
    if (activeAttempt != null) publish(context, currentCounts(), Phase.QUEUED);
  }

  private static synchronized void publishActive(
      Context context, CameraImportLedger.StagedCounts counts, Attempt attempt) {
    activeAttempt = attempt;
    publish(context, counts, Phase.TRANSFERRING);
  }

  private static synchronized void publish(
      Context context, CameraImportLedger.StagedCounts counts, Phase phase) {
    publish(counts, paused(context) ? Phase.PAUSED : phase);
  }

  private static synchronized void publish(CameraImportLedger.StagedCounts counts, Phase phase) {
    State updated = presentation(counts, phase);
    if (updated.phase() != Phase.TRANSFERRING) activeAttempt = null;
    if (updated.equals(state)) return;
    state = updated;
    MAIN.post(
        () -> {
          for (Runnable changed : OBSERVERS) changed.run();
        });
  }

  private static Step step(
      Context context, Attempt attempt, BooleanSupplier cancelled, Runnable keepAwake) {
    if (cancelled.getAsBoolean()) return Step.PRIORITY_WAIT;
    if (!EXECUTION.tryLock()) return Step.HANDOFF_WAIT;
    try {
      CameraImportLedger ledger = CameraImportLedger.get(context);
      if (CameraImportGate.hasAcceptedTransfer()) {
        publish(context, ledger.stagedCounts(), Phase.QUEUED);
        return Step.PRIORITY_WAIT;
      }
      if (ledger.hasStagedPublication()) {
        try (var lease = CameraImportGate.tryAcquireBackgroundTransfer()) {
          if (lease == null) {
            leaveActivePhase(context);
            return Step.PRIORITY_WAIT;
          }
          keepAwake.run();
          CameraPhotoPublisher.recoverStaged(
              context, ledger, () -> cancelled.getAsBoolean() || lease.shouldYield());
        }
      }
      if (paused(context)) {
        publish(ledger.stagedCounts(), Phase.PAUSED);
        return Step.PAUSED;
      }

      try (var journal = new PhotoMoveStore(context, true)) {
        String current = journal.stagedId();
        var pending = ledger.stagedTransfers();
        if (current != null && journal.next() == null) {
          // DONE survives both deletion and acknowledgement; either order of restart is safe.
          pending.stream()
              .filter(item -> current.equals(item.id()))
              .findFirst()
              .ifPresent(ledger::acknowledgeStaged);
          journal.finish();
          publishActive(context, ledger.stagedCounts(), attempt);
          return Step.CONTINUE;
        }
        if (pending.isEmpty()) {
          if (current != null) throw new IOException("Missing active staged receipt");
          publish(ledger.stagedCounts(), Phase.IDLE);
          return Step.EMPTY;
        }
        CameraImportLedger.StagedTransfer next;
        if (current != null) {
          next =
              pending.stream()
                  .filter(item -> current.equals(item.id()))
                  .findFirst()
                  .orElseThrow(() -> new IOException("Missing active staged receipt"));
        } else {
          next =
              Attempt.selectPending(
                  pending,
                  volume -> PhotoStorage.directoryIfWritable(context, volume) != null,
                  () -> visiblePendingDestinations(context));
        }
        Step result = transfer(context, ledger, journal, next, attempt, cancelled, keepAwake);
        if (result == Step.PRIORITY_WAIT) leaveActivePhase(context);
        return result;
      }
    } catch (InterruptedIOException yielded) {
      leaveActivePhase(context);
      return Step.PRIORITY_WAIT;
    } catch (IOException | RuntimeException failed) {
      Log.w("LoupeStagedTransfer", "Transfer retained: " + failed.getClass().getSimpleName());
      publish(context, currentCounts(), Phase.RETRY_WAIT);
      return Step.RETRY;
    } finally {
      EXECUTION.unlock();
    }
  }

  private static Set<String> visiblePendingDestinations(Context context) {
    try {
      var storage = context.getSystemService(StorageManager.class);
      if (storage == null) return Set.of();
      Set<String> seen = new HashSet<>();
      Set<String> visible = new HashSet<>();
      for (var volume : storage.getStorageVolumes()) {
        String uuid = SdSourceRegistrations.normalizeVolumeUuid(volume.getUuid());
        if (uuid == null) continue;
        if (!seen.add(uuid)) {
          visible.remove(uuid);
        } else if (volume.isRemovable() && !volume.isPrimary() && !volume.isEmulated()) {
          String state = volume.getState();
          if (Environment.MEDIA_CHECKING.equals(state) || Environment.MEDIA_MOUNTED.equals(state))
            visible.add(uuid);
        }
      }
      // This hint only orders pending items; transfer() still needs a fresh destination proof.
      return visible;
    } catch (RuntimeException unavailable) {
      return Set.of();
    }
  }

  private static Step transfer(
      Context context,
      CameraImportLedger ledger,
      PhotoMoveStore journal,
      CameraImportLedger.StagedTransfer item,
      Attempt attempt,
      BooleanSupplier cancelled,
      Runnable keepAwake)
      throws IOException {
    try (var probe = new StagedDestinationProbe(context)) {
      StagedDestinationProbe.Result result;
      var reservation = CameraImportGate.tryReserveBackgroundPreparation();
      if (reservation == null) return Step.PRIORITY_WAIT;
      try (reservation) {
        keepAwake.run();
        result = probe.find(item.volume(), item.sourceVolume(), reservation, cancelled);
        if (result.state() != StagedDestinationProbe.State.READY || reservation.shouldYield()) {
          probe.close();
          if (reservation.shouldYield() || result.state() == StagedDestinationProbe.State.CANCELLED)
            return Step.PRIORITY_WAIT;
          Phase wait =
              switch (result.state()) {
                case PERMISSION_NEEDED -> Phase.PERMISSION_NEEDED;
                case WAITING, WRONG_DEVICE -> Phase.WAITING_DESTINATION;
                default -> Phase.RETRY_WAIT;
              };
          publish(context, ledger.stagedCounts(), wait);
          return Step.RETRY;
        }
      }
      try (var lease = CameraImportGate.tryAcquireBackgroundTransfer()) {
        if (lease == null) return Step.PRIORITY_WAIT;
        if (!probe.stillWritable(result)) {
          publish(context, ledger.stagedCounts(), Phase.WAITING_DESTINATION);
          return Step.RETRY;
        }
        BooleanSupplier stopped =
            () -> cancelled.getAsBoolean() || lease.shouldYield() || !probe.proofCurrent(result);
        publishActive(context, ledger.stagedCounts(), attempt);
        // The caller owns the journal across the move and acknowledgement.
        try (var mover =
            new PhotoMove(
                context,
                ledger,
                HistoryDb.Companion.get(context),
                new PhotoMoveStore(context, true),
                boundary -> {})) {
          mover.prepareStaged(item, () -> probe.stillWritable(result));
          mover.run(stopped, batch -> {});
        }
        ledger.acknowledgeStaged(item);
        journal.finish();
      }
      // The drain is still active after the acknowledgement, including between photo moves.
      publishActive(context, ledger.stagedCounts(), attempt);
      return Step.CONTINUE;
    }
  }

  static Notification notification(Context context, boolean foreground) {
    NotificationManager manager = context.getSystemService(NotificationManager.class);
    manager.createNotificationChannel(
        new NotificationChannel(CHANNEL, "外部ストレージへの写真転送", NotificationManager.IMPORTANCE_LOW));
    State current = state;
    Intent intent = new Intent(context, PhotoStorageActivity.class);
    PendingIntent open =
        PendingIntent.getActivity(
            context,
            WAITING_NOTICE,
            intent,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    Notification.Builder notice =
        new Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("外部ストレージへの写真転送")
            .setContentText(current.message().isEmpty() ? "転送を準備しています。" : current.message())
            .setContentIntent(open)
            .setOngoing(foreground)
            .setOnlyAlertOnce(true);
    if (foreground || current.phase() == Phase.TRANSFERRING)
      notice.setProgress(
          current.pending() + current.moved(), current.moved(), current.pending() == 0);
    return notice.build();
  }

  static void notice(Context context) {
    NotificationManager manager = context.getSystemService(NotificationManager.class);
    if (state.pending() == 0) manager.cancel(WAITING_NOTICE);
    else manager.notify(WAITING_NOTICE, notification(context, false));
  }

  static void clearNotice(Context context) {
    context.getSystemService(NotificationManager.class).cancel(WAITING_NOTICE);
  }
}
