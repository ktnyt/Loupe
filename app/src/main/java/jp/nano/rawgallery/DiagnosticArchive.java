package jp.nano.rawgallery;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Packages sanitized entries after the caller rechecks consent at save time. */
final class DiagnosticArchive {
  private DiagnosticArchive() {}

  record Entry(String name, String text) {}

  static byte[] zip(List<Entry> entries, boolean includeSd) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    boolean hasEntries = false;
    try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
      for (Entry entry : entries) {
        if (!includeSd && SdImportLatency.FILE.equals(entry.name())) continue;
        add(zip, entry.name(), entry.text());
        hasEntries = true;
      }
    }
    return hasEntries ? bytes.toByteArray() : new byte[0];
  }

  private static void add(ZipOutputStream zip, String name, String value) throws IOException {
    zip.putNextEntry(new ZipEntry(name));
    zip.write(value.getBytes(StandardCharsets.UTF_8));
    zip.closeEntry();
  }
}
