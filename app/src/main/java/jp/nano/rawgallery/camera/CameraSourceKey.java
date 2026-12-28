package jp.nano.rawgallery.camera;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.Locale;

/** Stable source metadata keys, separate from original content hashes. */
public final class CameraSourceKey {
  private CameraSourceKey() {}

  public static String sd(String uuid, long totalBytes) {
    if (uuid == null || !uuid.matches("(?i)[0-9a-f]{4}-?[0-9a-f]{4}") || totalBytes <= 0)
      return null;
    String serial = uuid.replace("-", "").toUpperCase(Locale.ROOT);
    if (serial.equals("00000000")) return null;
    return "sd-saf:" + hash("camera-sd-v1", serial, Long.toString(totalBytes));
  }

  private static String hash(String... fields) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      for (String field : fields) {
        byte[] b = field.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(b.length).array());
        digest.update(b);
      }
      StringBuilder result = new StringBuilder();
      for (byte b : digest.digest()) result.append(String.format(Locale.ROOT, "%02x", b & 255));
      return result.toString();
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }
}
