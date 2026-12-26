package jp.nano.rawgallery;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** MediaStore values in the existing move journal format. Only field names enter diagnostics. */
record PhotoMoveRevision(
    String name,
    String path,
    String mime,
    long bytes,
    long modified,
    long added,
    long taken,
    long generationAdded,
    long generationModified) {
  String encode() {
    return name
        + "\n"
        + path
        + "\n"
        + mime
        + "\n"
        + bytes
        + "\n"
        + modified
        + "\n"
        + added
        + "\n"
        + taken
        + "\n"
        + generationAdded
        + "\n"
        + generationModified;
  }

  /** Reject legacy revisions with ambiguous text fields or noncanonical numeric values. */
  static PhotoMoveRevision decodePublished(String version) {
    if (version == null) return null;
    String[] parts = version.split("\n", -1);
    if (parts.length != 9
        || parts[0].isEmpty()
        || parts[0].contains("/")
        || parts[0].contains("\\")
        || !parts[1].endsWith("/")
        || parts[1].startsWith("/")
        || parts[1].contains("\\")
        || parts[2].isEmpty()) return null;
    for (String segment : parts[1].split("/"))
      if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) return null;
    try {
      var row =
          new PhotoMoveRevision(
              parts[0],
              parts[1],
              parts[2],
              Long.parseLong(parts[3]),
              Long.parseLong(parts[4]),
              Long.parseLong(parts[5]),
              Long.parseLong(parts[6]),
              Long.parseLong(parts[7]),
              Long.parseLong(parts[8]));
      return version.equals(row.encode()) ? row : null;
    } catch (NumberFormatException malformed) {
      return null;
    }
  }

  // Append new fields so previously retained timeline rows keep the same bit assignments.
  private enum Field {
    PIN_GENERATION_MODIFIED,
    DISPLAY_NAME,
    RELATIVE_PATH,
    MIME_TYPE,
    VERSION_TEXT_AMBIGUOUS,
    SIZE,
    DATE_MODIFIED,
    DATE_ADDED,
    DATE_TAKEN,
    GENERATION_ADDED,
    GENERATION_MODIFIED,
    VERSION_UNAVAILABLE,
    IS_PENDING;

    int bit() {
      return 1 << ordinal();
    }
  }

  static List<String> fieldNames(int fields) {
    var names = new ArrayList<String>();
    for (var field : Field.values())
      if ((fields & field.bit()) != 0) names.add(field.name().toLowerCase(Locale.ROOT));
    return names;
  }

  int differences(Long savedGeneration, String savedVersion) {
    int fields =
        Objects.equals(savedGeneration, generationModified)
            ? 0
            : Field.PIN_GENERATION_MODIFIED.bit();
    return fields | versionDifferences(savedVersion);
  }

  /** A rescan may advance the row generation. Never infer identity from a diagnostic bit mask. */
  boolean onlyGenerationAdvanced(Long savedGeneration, String savedVersion) {
    if (savedGeneration == null
        || savedGeneration < generationAdded
        || generationModified <= savedGeneration
        || name == null
        || path == null
        || mime == null
        || name.contains("\n")
        || path.contains("\n")
        || mime.contains("\n")) return false;
    return new PhotoMoveRevision(
            name, path, mime, bytes, modified, added, taken, generationAdded, savedGeneration)
        .encode()
        .equals(savedVersion);
  }

  int readbackDifferences(PhotoMoveRevision before, boolean pendingChanged) {
    return versionDifferences(before.encode()) | (pendingChanged ? Field.IS_PENDING.bit() : 0);
  }

  private int versionDifferences(String savedVersion) {
    if (savedVersion == null) return Field.VERSION_UNAVAILABLE.bit();
    String[] saved = savedVersion.split("\n", -1);
    long[] currentNumbers = {bytes, modified, added, taken, generationAdded, generationModified};
    Field[] numberFields = {
      Field.SIZE,
      Field.DATE_MODIFIED,
      Field.DATE_ADDED,
      Field.DATE_TAKEN,
      Field.GENERATION_ADDED,
      Field.GENERATION_MODIFIED
    };
    // The last six fields are decimal numbers. The text prefix has no escaping for newlines.
    int prefixLength = saved.length - currentNumbers.length;
    if (prefixLength < 3) return Field.VERSION_UNAVAILABLE.bit();
    int fields = 0;
    for (int i = 0; i < currentNumbers.length; i++) {
      String previous = saved[prefixLength + i];
      long previousNumber;
      try {
        previousNumber = Long.parseLong(previous);
      } catch (NumberFormatException malformed) {
        return Field.VERSION_UNAVAILABLE.bit();
      }
      if (!Long.toString(previousNumber).equals(previous)) return Field.VERSION_UNAVAILABLE.bit();
      if (previousNumber != currentNumbers[i]) fields |= numberFields[i].bit();
    }
    if (prefixLength == 3) {
      if (!saved[0].equals(String.valueOf(name))) fields |= Field.DISPLAY_NAME.bit();
      if (!saved[1].equals(String.valueOf(path))) fields |= Field.RELATIVE_PATH.bit();
      if (!saved[2].equals(String.valueOf(mime))) fields |= Field.MIME_TYPE.bit();
    } else {
      String currentText = name + "\n" + path + "\n" + mime;
      String savedText = String.join("\n", Arrays.copyOf(saved, prefixLength));
      if (!savedText.equals(currentText)) fields |= Field.VERSION_TEXT_AMBIGUOUS.bit();
    }
    return fields;
  }
}
