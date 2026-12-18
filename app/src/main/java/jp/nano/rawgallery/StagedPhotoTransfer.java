package jp.nano.rawgallery;

import static jp.nano.rawgallery.OperationTimeline.Point;
import static jp.nano.rawgallery.OperationTimeline.Skip;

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
import jp.nano.rawgallery.StagedTransferState.Phase;
import jp.nano.rawgallery.camera.CameraImportGate;
import jp.nano.rawgallery.camera.CameraImportLedger;
import jp.nano.rawgallery.camera.CameraPhotoPublisher;
import jp.nano.rawgallery.camera.HistoryDb;
import jp.nano.rawgallery.camera.MountedCameraCard;
import jp.nano.rawgallery.camera.SdSourceRegistrations;
import jp.nano.rawgallery.camera.StagedDestinationProbe;

/** Durable queue for verified SD photos that have been saved to internal storage. */
public final class StagedPhotoTransfer {
  enum Step {
    EMPTY,
    CONTINUE,
    PRIORITY_WAIT,
    HANDOFF_WAIT,
    RETRY,
    PAUSED
  }

  private static final int JOB = 84;
  private static final Handler MAIN = new Handler(Looper.getMainLooper());
  private static final CopyOnWriteArrayList<Runnable> OBSERVERS = new CopyOnWriteArrayList<>();
  private static final ExecutorService STATUS = Executors.newSingleThreadExecutor();
  private static final AtomicBoolean REFRESHING = new AtomicBoolean();
  private static final ReentrantLock EXECUTION = new ReentrantLock();
  private static volatile StagedTransferState state = StagedTransferState.of(0, 0, Phase.IDLE);
  // State publication and ownership changes use the same monitor across job/service handoffs.
  private static Attempt activeAttempt;

  record Presentation(StagedTransferState state, long trace, long revision) {}

  private static volatile Presentation presentation = new Presentation(state, 0, 0);

  static Presentation presentation() {
    return presentation;
  }

  private static final AtomicLong PAUSE_REVISION = new AtomicLong();

  private StagedPhotoTransfer() {}

  static final class Attempt {
    final long trace;
    private Step lastStep;
    private boolean probed;

    Attempt() {
      this(OperationTimeline.id());
    }

    Attempt(long trace) {
      this.trace = trace;
    }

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
      Step result = StagedPhotoTransfer.step(context, this, cancelled, keepAwake);
      if (lastStep != result) OperationTimeline.mark(trace, Point.STEP, result, 0, 0);
      lastStep = result;
      return result;
    }

    void finish(Context context) {
      OperationTimeline.mark(trace, Point.FINISH);
      synchronized (StagedPhotoTransfer.class) {
        if (activeAttempt == this) leaveActivePhase(context);
      }
    }
  }

  public static StagedTransferState state(Context context) {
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
            StagedTransferState previous = state;
            var counts = ledger.stagedCounts();
            boolean paused;
            synchronized (StagedPhotoTransfer.class) {
              paused = paused(app);
              if (state == previous) publish(counts, previous.phaseAfterRefresh(paused));
            }
            if (ledger.hasStagedPublication() || !paused && counts.pending() != 0)
              schedule(app, Wake.ENSURE);
          } catch (RuntimeException unavailable) {
            Log.w("LoupeStagedTransfer", "Could not refresh transfer state", unavailable);
          } finally {
            REFRESHING.set(false);
          }
        });
  }

  public static void intakeFinished(Context context) {
    intakeFinished(context, 0, 0);
  }

  public static void intakeFinished(Context context, int saved, int pendingIndex) {
    long trace = OperationTimeline.id();
    OperationTimeline.mark(trace, Point.INTAKE_END, null, saved, pendingIndex);
    Context app = context.getApplicationContext();
    STATUS.execute(
        () -> {
          try {
            Skip skip =
                paused(app)
                    ? Skip.PAUSED
                    : CameraImportLedger.get(app).stagedCounts().pending() == 0
                        ? Skip.EMPTY
                        : StagedPhotoTransferService.isForeground() ? Skip.FOREGROUND : null;
            if (skip == null) schedule(app, Wake.INTAKE_FINISHED, trace);
            else OperationTimeline.mark(trace, Point.SKIPPED, skip, 0, 0);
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
      long trace = OperationTimeline.id();
      OperationTimeline.mark(trace, Point.MOUNT);
      var pendingResult = goAsync();
      Context app = context.getApplicationContext();
      STATUS.execute(
          () -> {
            try {
              Skip skip =
                  EXECUTION.isLocked()
                      ? Skip.ACTIVE
                      : paused(app)
                          ? Skip.PAUSED
                          : StagedPhotoTransferService.isForeground() ? Skip.FOREGROUND : null;
              if (skip != null) {
                OperationTimeline.mark(trace, Point.SKIPPED, skip, 0, 0);
                return;
              }
              // The OS can announce a mounted card before MediaStore publishes its volume.
              // This event only wakes a worker; the worker verifies the destination before writing.
              String mounted = MountedCameraCard.notifiedVolumeUuid(intent);
              if (CameraImportLedger.get(app).stagedTransfers().stream()
                  .anyMatch(
                      item ->
                          mounted == null
                              ? PhotoStorage.directoryIfWritable(app, item.volume()) != null
                              : mounted.equalsIgnoreCase(item.volume())))
                schedule(app, Wake.REPLACE, trace);
              else OperationTimeline.mark(trace, Point.SKIPPED, Skip.NO_MATCH, 0, 0);
            } catch (RuntimeException unavailable) {
              OperationTimeline.mark(trace, Point.SKIPPED, Skip.UNAVAILABLE, 0, 0);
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
    if (!schedule(context, Wake.REPLACE))
      throw new IOException("Could not schedule recovery for staged SD import");
  }

  enum Wake {
    ENSURE,
    REPLACE,
    INTAKE_FINISHED
  }

  private static boolean schedule(Context context, Wake wake) {
    return schedule(context, wake, OperationTimeline.id());
  }

  private static boolean schedule(Context context, Wake wake, long trace) {
    OperationTimeline.mark(trace, Point.SCHEDULE, wake, 0, 0);
    try {
      JobScheduler scheduler = context.getSystemService(JobScheduler.class);
      if (wake == Wake.ENSURE && scheduler.getPendingJob(JOB) != null) {
        OperationTimeline.mark(trace, Point.EXISTING, wake, 0, 0);
        return true;
      }
      var extras = new android.os.PersistableBundle();
      extras.putLong(OperationTimeline.EXTRA, trace);
      var job =
          new JobInfo.Builder(JOB, new ComponentName(context, StagedPhotoTransferJob.class))
              .setExtras(extras)
              .setPersisted(true)
              .setMinimumLatency(wake == Wake.ENSURE ? 0 : 3_000)
              .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL);
      // Ask for prompt feedback on the destination after intake. A minimum latency alone
      // permits prolonged batching. Leave publication recovery and mount wakes unconstrained.
      if (wake == Wake.INTAKE_FINISHED) job.setOverrideDeadline(10_000);
      boolean accepted = scheduler.schedule(job.build()) == JobScheduler.RESULT_SUCCESS;
      OperationTimeline.mark(trace, accepted ? Point.ACCEPTED : Point.REJECTED, wake, 0, 0);
      return accepted;
    } catch (IllegalArgumentException | IllegalStateException | SecurityException unavailable) {
      OperationTimeline.mark(trace, Point.REJECTED, wake, 0, 0);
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

  private static CameraImportLedger.StagedCounts currentCounts() {
    StagedTransferState current = state;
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

  private static synchronized void publish(
      Context context, CameraImportLedger.StagedCounts counts, Phase phase, Attempt attempt) {
    publish(counts, paused(context) ? Phase.PAUSED : phase, attempt.trace);
  }

  private static synchronized void publish(CameraImportLedger.StagedCounts counts, Phase phase) {
    publish(counts, phase, activeAttempt == null ? 0 : activeAttempt.trace);
  }

  private static synchronized void publish(
      CameraImportLedger.StagedCounts counts, Phase phase, long trace) {
    StagedTransferState updated = StagedTransferState.of(counts.pending(), counts.moved(), phase);
    if (updated.phase() != Phase.TRANSFERRING) activeAttempt = null;
    boolean samePhase = state.phase() == updated.phase();
    if (samePhase && trace == 0) trace = presentation.trace();
    boolean transition = !samePhase || trace != presentation.trace();
    if (updated.equals(state)) {
      if (transition)
        OperationTimeline.mark(
            trace, Point.UNCHANGED, updated.phase(), updated.pending(), updated.moved());
      return;
    }
    if (transition) {
      OperationTimeline.mark(
          trace, Point.STATE, updated.phase(), updated.pending(), updated.moved());
    }
    presentation = new Presentation(updated, trace, presentation.revision() + (transition ? 1 : 0));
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
        publish(context, ledger.stagedCounts(), Phase.QUEUED, attempt);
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
        publish(ledger.stagedCounts(), Phase.PAUSED, attempt.trace);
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
          publish(ledger.stagedCounts(), Phase.IDLE, attempt.trace);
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
      publish(context, currentCounts(), Phase.RETRY_WAIT, attempt);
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
        if (!attempt.probed) OperationTimeline.mark(attempt.trace, Point.PROBE_START);
        long started = android.os.SystemClock.elapsedRealtime();
        result = probe.find(item.volume(), item.sourceVolume(), reservation, cancelled);
        if (!attempt.probed || result.state() != StagedDestinationProbe.State.READY)
          OperationTimeline.mark(
              attempt.trace,
              Point.PROBE_END,
              result.state(),
              (int) Math.min(Integer.MAX_VALUE, android.os.SystemClock.elapsedRealtime() - started),
              0);
        attempt.probed =
            result.state() == StagedDestinationProbe.State.READY && !reservation.shouldYield();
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
          publish(context, ledger.stagedCounts(), wait, attempt);
          return Step.RETRY;
        }
      }
      try (var lease = CameraImportGate.tryAcquireBackgroundTransfer()) {
        if (lease == null) return Step.PRIORITY_WAIT;
        if (!probe.stillWritable(result)) {
          publish(context, ledger.stagedCounts(), Phase.WAITING_DESTINATION, attempt);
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
          mover.run(stopped, batch -> {}, attempt.trace);
        }
        ledger.acknowledgeStaged(item);
        journal.finish();
      }
      // The drain is still active after the acknowledgement, including between photo moves.
      publishActive(context, ledger.stagedCounts(), attempt);
      return Step.CONTINUE;
    }
  }
}
