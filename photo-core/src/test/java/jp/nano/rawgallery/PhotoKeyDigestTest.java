package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class PhotoKeyDigestTest {
  @Test
  void preservesUtf8LineBreaksAndLowercaseHex() throws Exception {
    assertEquals(
        "3d93f996eb3f323b53e2a7a1184efb80184cbfa81d453619939a29e9655bc497",
        PhotoKeyDigest.sha256("写真\nDCIM:0123"));
    assertEquals(
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        PhotoKeyDigest.sha256(""));
  }
}
