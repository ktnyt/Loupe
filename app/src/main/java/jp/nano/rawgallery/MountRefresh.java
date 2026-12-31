package jp.nano.rawgallery;

import java.util.function.BooleanSupplier;

/** Checked on the serial index worker, after earlier publications have completed. */
final class MountRefresh {
  private MountRefresh() {}

  interface Rebuild {
    boolean run(boolean force, BooleanSupplier cancelled) throws Exception;
  }

  static boolean needsRetry(
      RemountState state, BooleanSupplier stopped, BooleanSupplier busy, Rebuild rebuild)
      throws Exception {
    long stable = state.stableGeneration();
    if (stable > 0 || stopped.getAsBoolean()) return false;
    if (busy.getAsBoolean()) return true;
    // A surviving one-shot job in a new process has lost the in-memory dirty flag.
    // In a live process pending() already invalidates the normal signature shortcut.
    boolean published =
        rebuild.run(stable == 0, () -> stopped.getAsBoolean() || busy.getAsBoolean());
    return !published || state.pending();
  }
}
