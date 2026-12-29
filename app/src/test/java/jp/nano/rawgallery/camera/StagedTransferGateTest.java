package jp.nano.rawgallery.camera;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

class StagedTransferGateTest {
  @Test
  void passiveOpenCannotInterruptBackgroundIo() {
    try (var transfer = CameraImportGate.tryAcquireBackgroundTransfer()) {
      assertNotNull(transfer);
      assertNull(CameraImportGate.tryReservePreparation(false));
      assertFalse(transfer.shouldYield());
    }
    try (var probe = CameraImportGate.tryReserveBackgroundPreparation()) {
      assertNotNull(probe);
      assertNull(CameraImportGate.tryReservePreparation(false));
      assertFalse(probe.shouldYield());
    }
    try (var idle = CameraImportGate.tryReservePreparation(false)) {
      assertNotNull(idle);
    }
  }

  @Test
  void acceptedIntakeWaitsForCopyDescriptorsToClose() throws Exception {
    var worker = Executors.newSingleThreadExecutor();
    try (var transfer = CameraImportGate.tryAcquireBackgroundTransfer()) {
      assertNotNull(transfer);
      try (var importAdmission = CameraImportGate.tryAdmit()) {
        assertNotNull(importAdmission);
        assertTrue(transfer.shouldYield());
        assertNull(CameraImportGate.tryReserveBackgroundPreparation());
        var started = new CountDownLatch(1);
        var intake =
            worker.submit(
                () -> {
                  started.countDown();
                  boolean ownsGate = CameraImportGate.tryLockAfterBackground(() -> false);
                  if (ownsGate) CameraImportGate.lock.unlock();
                  return ownsGate;
                });
        assertTrue(started.await(2, TimeUnit.SECONDS));
        assertThrows(TimeoutException.class, () -> intake.get(50, TimeUnit.MILLISECONDS));
        transfer.close();
        assertTrue(intake.get(2, TimeUnit.SECONDS));
        assertNull(CameraImportGate.tryAcquireBackgroundTransfer());
      }
    } finally {
      worker.shutdownNow();
    }
  }

  @Test
  void manualPreparationWaitsUntilRevokedUsbReservationCloses() throws Exception {
    var worker = Executors.newSingleThreadExecutor();
    try (var probe = CameraImportGate.tryReserveBackgroundPreparation()) {
      assertNotNull(probe);
      try (var manual = CameraImportGate.tryReservePreparation()) {
        assertNotNull(manual);
        assertTrue(probe.shouldYield());
        assertTrue(probe.isOpen(), "The USB worker still owns reservation until cleanup");
        assertNull(CameraImportGate.tryAcquireBackgroundTransfer());
        var started = new CountDownLatch(1);
        var preparation =
            worker.submit(
                () -> {
                  started.countDown();
                  boolean ownsGate = CameraImportGate.tryLockAfterBackground(() -> false);
                  if (ownsGate) CameraImportGate.lock.unlock();
                  return ownsGate;
                });
        assertTrue(started.await(2, TimeUnit.SECONDS));
        assertThrows(TimeoutException.class, () -> preparation.get(50, TimeUnit.MILLISECONDS));
        probe.close();
        assertTrue(preparation.get(2, TimeUnit.SECONDS));
        assertNull(CameraImportGate.tryReserveBackgroundPreparation());
      }
    } finally {
      worker.shutdownNow();
    }
  }
}
