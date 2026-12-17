package jp.nano.rawgallery.camera;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import jp.nano.rawgallery.VolumeUuid;
import jp.nano.rawgallery.camera.SdUsbReprobe.MountCycle;
import jp.nano.rawgallery.camera.SdUsbReprobe.Snapshot;

/** Tracks automatic mount suppression for the current USB re-detection. */
final class SdMountAttribution {
  private static final AtomicReference<OwnMounts> ownMounts = new AtomicReference<>();

  private record OwnMounts(Supplier<Snapshot> snapshot, MountCycle cycle, boolean pinned) {}

  private SdMountAttribution() {}

  static void track(Supplier<Snapshot> snapshot, MountCycle cycle, boolean pinned) {
    ownMounts.set(new OwnMounts(snapshot, cycle, pinned));
  }

  static boolean suppressAutomaticMount(String uuid, String target) {
    var mounts = ownMounts.get();
    if (mounts == null) return false;
    if (!mounts.pinned() && !mounts.cycle().matchesDestination(VolumeUuid.normalize(target))) {
      ownMounts.compareAndSet(mounts, null);
      return false;
    }
    var current = mounts.snapshot().get();
    if (mounts.cycle().expired(current, false, null)) {
      ownMounts.compareAndSet(mounts, null);
      return false;
    }
    return mounts.cycle().suppresses(uuid, current);
  }

  static void observeMountCycle(boolean detached, String volumeUuid) {
    var mounts = ownMounts.get();
    if (mounts == null) return;
    if (mounts.cycle().expired(mounts.snapshot().get(), detached, volumeUuid))
      ownMounts.compareAndSet(mounts, null);
  }
}
