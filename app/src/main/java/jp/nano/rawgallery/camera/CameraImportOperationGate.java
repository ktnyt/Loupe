package jp.nano.rawgallery.camera;

import java.util.concurrent.locks.Lock;
import java.util.function.BooleanSupplier;

/** Runs progress and import work only while this operation owns the shared USB/camera gate. */
final class CameraImportOperationGate {
  private CameraImportOperationGate() {}

  static boolean runIfAvailable(Lock lock, Runnable operation) {
    return runIfAvailable(lock, lock::tryLock, operation);
  }

  static boolean runIfAvailable(Lock lock, BooleanSupplier acquire, Runnable operation) {
    if (!acquire.getAsBoolean()) return false;
    try {
      operation.run();
      return true;
    } finally {
      lock.unlock();
    }
  }
}
