package jp.nano.rawgallery;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import jp.nano.rawgallery.camera.CameraImportLedger.StagedTransfer;
import jp.nano.rawgallery.camera.SdSourceRegistrations;

/** Selects from a single ledger snapshot in insertion order. No journal writes or scheduling. */
final class StagedTransferQueue {
  private StagedTransferQueue() {}

  // A mount notification can wake the worker but does not authorize a write.
  static boolean matchesMount(
      List<StagedTransfer> pending, String mounted, Predicate<String> writable) {
    return pending.stream()
        .anyMatch(
            item ->
                mounted == null
                    ? writable.test(item.volume())
                    : mounted.equalsIgnoreCase(item.volume()));
  }

  // A finished journal may outlive its acknowledgement. A live one must still have a receipt.
  static Optional<StagedTransfer> receipt(List<StagedTransfer> pending, String current) {
    return pending.stream().filter(item -> current.equals(item.id())).findFirst();
  }

  static Optional<StagedTransfer> next(
      List<StagedTransfer> pending,
      String current,
      Predicate<String> writable,
      Supplier<Set<String>> visible)
      throws IOException {
    if (current != null) {
      var active = receipt(pending, current);
      if (!active.isPresent()) throw new IOException("Missing active staged receipt");
      return active;
    }
    if (pending.isEmpty()) return Optional.empty();
    return Optional.of(selectPending(pending, writable, visible));
  }

  private static StagedTransfer selectPending(
      List<StagedTransfer> pending, Predicate<String> writable, Supplier<Set<String>> visible) {
    var firstByVolume = new LinkedHashMap<String, StagedTransfer>();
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
}
