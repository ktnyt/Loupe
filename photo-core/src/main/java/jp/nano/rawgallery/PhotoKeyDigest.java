package jp.nano.rawgallery;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** UTF-8 and lowercase hex are part of the persisted key format. */
public final class PhotoKeyDigest {
  private PhotoKeyDigest() {}

  public static String sha256(String text) throws IOException {
    try {
      byte[] b = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      char[] hex = "0123456789abcdef".toCharArray();
      char[] result = new char[b.length * 2];
      for (int i = 0; i < b.length; i++) {
        result[i * 2] = hex[(b[i] & 255) >>> 4];
        result[i * 2 + 1] = hex[b[i] & 15];
      }
      return new String(result);
    } catch (Exception e) {
      throw new IOException(e);
    }
  }
}
