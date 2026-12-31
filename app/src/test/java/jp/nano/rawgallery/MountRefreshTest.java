package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class MountRefreshTest {
  private final RemountState state = new RemountState();

  @Test
  void liveMountIsConsumedOnceByTheFirstPublisher() throws Exception {
    state.change("a", RemountState.Change.READABLE, 1);
    state.change("b", RemountState.Change.READABLE, 2);
    assertFalse(
        MountRefresh.needsRetry(
            state,
            () -> false,
            () -> false,
            (force, cancelled) -> {
              assertFalse(force);
              assertFalse(cancelled.getAsBoolean());
              state.published(state.generation());
              return true;
            }));
    assertFalse(
        MountRefresh.needsRetry(
            state, () -> false, () -> false, (force, cancelled) -> fail("already published")));
  }

  @Test
  void restoredJobBypassesTheSignatureShortcutAfterProcessDeath() throws Exception {
    assertFalse(
        MountRefresh.needsRetry(
            state,
            () -> false,
            () -> false,
            (force, cancelled) -> {
              assertTrue(force);
              return true;
            }));
  }

  @Test
  void busyImportAndChangesDuringPublicationKeepTheFallback() throws Exception {
    state.change("a", RemountState.Change.READABLE, 1);
    assertTrue(
        MountRefresh.needsRetry(
            state, () -> false, () -> true, (force, cancelled) -> fail("import active")));
    var busy = new AtomicBoolean();
    assertTrue(
        MountRefresh.needsRetry(
            state,
            () -> false,
            busy::get,
            (force, cancelled) -> {
              busy.set(true);
              assertTrue(cancelled.getAsBoolean());
              return false;
            }));
    assertTrue(
        MountRefresh.needsRetry(
            state,
            () -> false,
            () -> false,
            (force, cancelled) -> {
              long first = state.generation();
              state.change("b", RemountState.Change.READABLE, 2);
              state.published(first);
              return true;
            }));
  }
}
