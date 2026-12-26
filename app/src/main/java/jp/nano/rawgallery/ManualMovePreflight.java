package jp.nano.rawgallery;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import jp.nano.rawgallery.PhotoMove.PreflightProgress;
import jp.nano.rawgallery.PhotoMoveStore.Item;

/**
 * Filters one immutable proposal in order. The caller owns the locks and the start authorization.
 */
final class ManualMovePreflight {
  @FunctionalInterface
  interface VerifyOriginal {
    void verify(Item item) throws IOException;
  }

  private final List<Item> candidates;
  private final Consumer<PreflightProgress> observer;
  private final int total;
  private final long totalBytes;
  private long readBytes, verifiedBytes;
  private int successful, rejected;

  ManualMovePreflight(List<Item> items, Consumer<PreflightProgress> observer) {
    this.observer = observer;
    this.candidates = List.copyOf(items);
    int count = 0;
    long bytes = 0;
    for (var item : candidates) {
      if (item.hasHistoricalProof()) {
        count++;
        bytes += item.bytes();
      }
    }
    total = count;
    totalBytes = bytes;
  }

  void read(int bytes) {
    readBytes += bytes;
    publish(false);
  }

  void publish(boolean finished) {
    if (observer == null) return;
    try {
      observer.accept(
          new PreflightProgress(total, successful, rejected, totalBytes, readBytes, finished));
    } catch (RuntimeException ignored) {
      // A display observer must not change which originals pass verification.
    }
  }

  List<Item> verify(BooleanSupplier stopped, VerifyOriginal original)
      throws InterruptedIOException {
    List<Item> verified = new ArrayList<>();
    for (var item : candidates) {
      PhotoMove.check(stopped);
      if (!item.hasHistoricalProof()) {
        verified.add(item);
        continue;
      }
      try {
        original.verify(item);
        PhotoMove.check(stopped);
        verified.add(item);
        successful++;
        verifiedBytes += item.bytes();
      } catch (InterruptedIOException cancelled) {
        throw cancelled;
      } catch (IOException | RuntimeException unavailable) {
        rejected++;
      }
      publish(false);
    }
    PhotoMove.check(stopped);
    return List.copyOf(verified);
  }

  int total() {
    return total;
  }

  long totalBytes() {
    return totalBytes;
  }

  int rejected() {
    return rejected;
  }

  long readBytes() {
    return readBytes;
  }

  int successful() {
    return successful;
  }

  long verifiedBytes() {
    return verifiedBytes;
  }
}
