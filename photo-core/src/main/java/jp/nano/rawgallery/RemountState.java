package jp.nano.rawgallery;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Monotonic times in milliseconds. Repeated callbacks must not extend a pending deadline. */
final class RemountState {
  enum Change {
    READABLE,
    EJECTING,
    UNAVAILABLE
  }

  record Inventory(Set<String> mounted, Set<String> listed, boolean known) {}

  static boolean recovered(
      Set<String> expected,
      Map<String, Integer> previous,
      Map<String, Integer> found,
      Map<String, String> readableTrees,
      Set<String> completeTrees) {
    for (var tree : readableTrees.entrySet())
      if (expected.contains(tree.getValue()) && !completeTrees.contains(tree.getKey()))
        return false;
    for (String volume : expected)
      if (found.getOrDefault(volume, 0) < previous.getOrDefault(volume, 0)) return false;
    return true;
  }

  // A reader reset can leave both slots offline beyond a normal eject interval.
  static final long REPROBE_LIMIT_MS = 30_000;
  private static final long EJECT_LIMIT_MS = 12_000;
  private long generation;
  private long deadline;
  private boolean sawLoss;
  private final Set<String> expected = new HashSet<>();
  private boolean dirty;
  private long attachBy;
  private boolean returned, probing;
  private final Set<String> lost = new HashSet<>();

  synchronized void begin(Set<String> volumes, long now) {
    expected.clear();
    expected.addAll(volumes);
    probing = true;
    lost.clear();
    attachBy = 0;
    returned = false;
    deadline = now + REPROBE_LIMIT_MS;
    sawLoss = false;
    dirty = true;
    generation++;
  }

  synchronized void change(String volume, Change change, long now) {
    generation++;
    dirty = true;
    if (change == Change.READABLE && volume != null) {
      lost.remove(volume);
      // A fresh mount can precede MediaStore registration. No eject is required in this case.
      if (deadline == 0) {
        deadline = now + EJECT_LIMIT_MS;
        sawLoss = true;
      }
      expected.add(volume);
    } else if (change != Change.READABLE) {
      if (volume != null && change == Change.EJECTING) lost.add(volume);
      if (deadline == 0 && change == Change.EJECTING) deadline = now + EJECT_LIMIT_MS;
      if (deadline != 0) {
        sawLoss = true;
        if (volume != null) expected.add(volume);
      }
    }
  }

  // Android reports all USB devices. Unknown event type or inventory is represented by -1.
  synchronized void detached(int eventMassStorage, int remaining, long now) {
    if (eventMassStorage == 0) return;
    generation++;
    dirty = true;
    if (eventMassStorage == 1 && remaining == 0) {
      if (probing) {
        deadline = 0;
        expected.clear();
      } else if (attachBy == 0) {
        attachBy = now + 3000;
        deadline = attachBy;
        returned = false;
      }
    }
  }

  synchronized void attached(long now) {
    if (attachBy == 0 || now >= attachBy || returned) return;
    generation++;
    returned = true;
    deadline = attachBy + 17000;
  }

  synchronized boolean shortReturn(Inventory current, long now, Set<String> readableTrees) {
    return readableTrees.isEmpty()
        && returned
        && now < deadline
        && sawLoss
        && !expected.isEmpty()
        && lost.isEmpty()
        && !waiting(current, now);
  }

  synchronized long generation() {
    return generation;
  }

  // A list read while dirty cannot be reused just because publication finished before UI delivery.
  synchronized long stableGeneration() {
    return dirty ? -1 : generation;
  }

  synchronized boolean pending() {
    return dirty;
  }

  synchronized boolean waiting(Inventory current, long now) {
    if (deadline == 0 || now >= deadline) return false;
    if (current.known && !current.mounted.containsAll(expected)) sawLoss = true;
    return (attachBy != 0 && (!returned || !lost.isEmpty()))
        || !sawLoss
        || expected.isEmpty()
        || !current.known
        || !current.mounted.containsAll(expected)
        || !current.listed.containsAll(expected);
  }

  synchronized Set<String> recovering(long started) {
    return started < deadline ? Set.copyOf(expected) : Set.of();
  }

  synchronized boolean withinDeadline(long now) {
    return now < deadline;
  }

  synchronized boolean valid(
      long start, Inventory before, Inventory after, Set<String> completed, long now) {
    if (generation != start || !before.equals(after) || waiting(after, now)) return false;
    return now >= deadline || completed.containsAll(expected);
  }

  synchronized void published(long start) {
    if (start != generation) return;
    dirty = false;
    lost.clear();
    attachBy = 0;
    probing = returned = false;
    expected.clear();
    deadline = 0;
  }
}
