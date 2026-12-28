package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.io.*;
import java.util.List;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Test;

class DiagnosticArchiveTest {
  @Test
  void revokedConsentExcludesOnlySdTiming() throws IOException {
    var sd = new DiagnosticArchive.Entry(SdImportLatency.FILE, "{}");
    var general = new DiagnosticArchive.Entry("events.jsonl", "{}");
    assertEquals(0, DiagnosticArchive.zip(List.of(sd), false).length);
    for (boolean allowed : new boolean[] {true, false}) {
      try (var zip =
          new ZipInputStream(
              new ByteArrayInputStream(DiagnosticArchive.zip(List.of(sd, general), allowed)))) {
        if (allowed) assertEquals(sd.name(), zip.getNextEntry().getName());
        assertEquals(general.name(), zip.getNextEntry().getName());
        assertNull(zip.getNextEntry());
      }
    }
  }
}
