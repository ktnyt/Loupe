package jp.nano.rawgallery.camera;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InterruptedIOException;
import jp.nano.rawgallery.camera.CameraDocumentSource.OriginalAccessException;
import jp.nano.rawgallery.camera.CameraDocumentSource.OriginalAccessException.Reason;
import org.junit.jupiter.api.Test;

class SdItemFailureTest {
  @Test
  void onlyIndividualInputFailuresWithSuccessfulCleanupCanContinue() {
    var read = CameraDocumentSource.originalReadFailure(new IOException("synthetic private path"));
    assertTrue(SdItemFailure.isolated(read));
    assertEquals("ORIGINAL_UNAVAILABLE", SdItemFailure.reason(read));
    read.addSuppressed(new IOException("synthetic cleanup"));
    assertFalse(SdItemFailure.isolated(read));
    assertEquals("CLEANUP_FAILED", SdItemFailure.reason(read));

    for (var reason : Reason.values()) {
      var failure = new OriginalAccessException(reason);
      assertEquals(reason == Reason.LENGTH, SdItemFailure.isolated(failure), reason.name());
    }
  }

  @Test
  void interruptionAndCompoundProviderFailuresStopIntake() {
    var stop = new InterruptedIOException("synthetic cancellation");
    assertSame(stop, CameraDocumentSource.originalReadFailure(stop));
    assertFalse(SdItemFailure.isolated(stop));
    assertEquals("INTERRUPTED", SdItemFailure.reason(stop));
    var revoked = new IOException(new SecurityException("synthetic permission loss"));
    assertFalse(SdItemFailure.isolated(CameraDocumentSource.originalReadFailure(revoked)));
    var closeFailed = new IOException();
    closeFailed.addSuppressed(new IOException());
    assertFalse(SdItemFailure.isolated(CameraDocumentSource.originalReadFailure(closeFailed)));
  }

  @Test
  void stalledAndUnavailableOriginalsShareOneLimitButOtherOutcomesBreakTheStreak()
      throws IOException {
    var streak = new SdItemFailure.ReadStreak();
    for (int i = 0; i < 7; i++) {
      streak.failed(CameraDocumentSource.originalReadFailure(new IOException()));
      streak.check();
    }
    streak.failed(new OriginalAccessException(Reason.LENGTH));
    for (int i = 0; i < 7; i++) {
      streak.failed(new CameraDocumentSource.ZeroRead());
      streak.check();
    }
    streak.reset();
    for (int i = 0; i < 7; i++) {
      streak.failed(CameraDocumentSource.originalReadFailure(new IOException()));
      streak.check();
    }
    streak.failed(new CameraDocumentSource.ZeroRead());
    var limit = assertThrows(SdItemFailure.ReadLimitReached.class, streak::check);
    assertEquals("SD_READ_FAILURE_LIMIT", SdItemFailure.reason(limit));
    assertFalse(SdItemFailure.isolated(limit));
    streak.reset();
    streak.check();
  }

  @Test
  void destinationIoAndGlobalFailuresHaveClosedReasonsAndStayFatal() {
    var privateName = new IOException("/DCIM/private");
    assertFalse(SdItemFailure.isolated(privateName));
    assertEquals("IO", SdItemFailure.reason(privateName));
    assertEquals("SECURITY", SdItemFailure.reason(new SecurityException("private")));
    var changed =
        new CameraDocumentSource.ListingException(
            CameraDocumentSource.ListingException.Reason.CHANGED);
    assertFalse(SdItemFailure.isolated(changed));
    assertEquals("LISTING_CHANGED", SdItemFailure.reason(changed));
    var conflict = SavedPhotoConflict.destinationChanged();
    assertFalse(SdItemFailure.isolated(conflict));
    assertEquals("SAVED_CONFLICT", SdItemFailure.reason(conflict));
  }
}
