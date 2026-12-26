package jp.nano.rawgallery.camera;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class SdImportWakeTest {
  @Test
  void progressRenewsATimedHoldAndTeardownPreventsReacquisition() {
    var timeouts = new ArrayList<Long>();
    var releases = new AtomicInteger();
    var wake = new SdImportWake(timeouts::add, releases::incrementAndGet);
    wake.progress(0);
    wake.progress(59_999);
    assertEquals(java.util.List.of(180_000L), timeouts);
    wake.progress(60_000);
    wake.progress(300_000);
    assertEquals(java.util.List.of(180_000L, 180_000L, 180_000L), timeouts);
    wake.close();
    wake.progress(600_000);
    wake.close();
    assertEquals(3, timeouts.size());
    assertEquals(1, releases.get());
  }

  @Test
  void protectionFailureDoesNotInterruptIntakeOrRetryPowerCalls() {
    var acquisitions = new AtomicInteger();
    var releases = new AtomicInteger();
    try (var wake =
        new SdImportWake(
            timeout -> {
              if (acquisitions.incrementAndGet() == 2) throw new SecurityException();
            },
            () -> {
              releases.incrementAndGet();
              throw new IllegalStateException();
            })) {
      wake.progress(0);
      wake.progress(60_000);
      wake.progress(120_000);
    }
    assertEquals(2, acquisitions.get());
    assertEquals(1, releases.get());
  }
}
