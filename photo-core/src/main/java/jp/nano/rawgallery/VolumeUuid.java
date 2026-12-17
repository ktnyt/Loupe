package jp.nano.rawgallery;

import java.util.Locale;
import java.util.regex.Pattern;

/** Canonical filesystem key shared by storage discovery and diagnostic correlation. */
public final class VolumeUuid {
  private VolumeUuid() {}

  private static final Pattern FAT = Pattern.compile("[0-9a-f]{4}-?[0-9a-f]{4}");
  private static final Pattern UUID =
      Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");

  static String key(String volume) {
    String normalized = normalize(volume);
    return normalized == null ? volume.toLowerCase(Locale.ROOT) : normalized;
  }

  public static String normalize(String uuid) {
    if (uuid == null) return null;
    String lower = uuid.toLowerCase(Locale.ROOT);
    if (UUID.matcher(lower).matches()) return lower;
    if (!FAT.matcher(lower).matches()) return null;
    return lower.length() == 9 ? lower : lower.substring(0, 4) + "-" + lower.substring(4);
  }
}
