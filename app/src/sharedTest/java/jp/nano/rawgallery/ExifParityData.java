package jp.nano.rawgallery;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** Authored metadata bytes shared by the Android comparison and host fixture checks. */
final class ExifParityData {
  static final String MODEL = "Loupe EXIF fixture";
  static final String DATE = "2020:01:02 03:04:05";

  private ExifParityData() {}

  static byte[] jpeg(byte[] pixels, int orientation, String date, String offset, boolean fill) {
    return app1(pixels, tiff(orientation, date, offset), fill);
  }

  static byte[] malformed(byte[] pixels) {
    // Valid JPEG framing and Exif signature, but an IFD offset beyond the APP1 payload.
    return app1(pixels, new byte[] {'I', 'I', 42, 0, -1, -1, -1, 127}, false);
  }

  static byte[] embedded(int orientation, byte[] jpeg) {
    // A synthetic TIFF-shaped RAW preview fixture, not a camera RAW or a DNG mosaic.
    byte[] metadata = tiff(orientation, DATE, "+09:00");
    ByteBuffer out = ByteBuffer.allocate(metadata.length + 19 + jpeg.length);
    out.put(metadata);
    out.position(metadata.length + 19);
    return out.put(jpeg).array();
  }

  private static byte[] tiff(int orientation, String date, String offset) {
    ByteBuffer tiff = ByteBuffer.allocate(192).order(ByteOrder.LITTLE_ENDIAN);
    tiff.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8);
    tiff.putShort((short) 3);
    item(tiff, 0x0110, 2, MODEL.length() + 1, 96);
    item(tiff, 0x0112, 3, 1, orientation);
    item(tiff, 0x8769, 4, 1, 52);
    tiff.putInt(0);
    tiff.position(52);
    tiff.putShort((short) ((date == null ? 0 : 1) + (offset == null ? 0 : 1)));
    if (date != null) item(tiff, 0x9003, 2, date.length() + 1, 128);
    if (offset != null) item(tiff, 0x9011, 2, offset.length() + 1, 160);
    tiff.putInt(0);
    ascii(tiff, 96, MODEL);
    ascii(tiff, 128, date);
    ascii(tiff, 160, offset);
    return tiff.array();
  }

  private static void item(ByteBuffer out, int tag, int type, int count, int value) {
    out.putShort((short) tag).putShort((short) type).putInt(count).putInt(value);
  }

  private static void ascii(ByteBuffer out, int at, String text) {
    if (text != null) {
      out.position(at);
      out.put(text.getBytes(StandardCharsets.US_ASCII)).put((byte) 0);
    }
  }

  private static byte[] app1(byte[] jpeg, byte[] tiff, boolean fill) {
    ByteBuffer out = ByteBuffer.allocate(jpeg.length + 10 + tiff.length + (fill ? 1 : 0));
    out.put(jpeg, 0, 2);
    if (fill) out.put((byte) 255);
    return out.putShort((short) 0xffe1)
        .putShort((short) (8 + tiff.length))
        .put(new byte[] {'E', 'x', 'i', 'f', 0, 0})
        .put(tiff)
        .put(jpeg, 2, jpeg.length - 2)
        .array();
  }
}
