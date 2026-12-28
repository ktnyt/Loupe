package jp.nano.rawgallery;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import androidx.exifinterface.media.ExifInterface;
import java.io.*;
import jp.nano.rawgallery.PhotoRepository.Preview;

/** Decodes a file chosen by the repository. Source lifetime stays with the caller. */
final class PreviewDecoder {
  private PreviewDecoder() {}

  static Preview originalJpeg(File f) throws IOException {
    ExifInterface exif = new ExifInterface(f);
    BitmapFactory.Options bounds = new BitmapFactory.Options();
    bounds.inJustDecodeBounds = true;
    BitmapFactory.decodeFile(f.getPath(), bounds);
    if (bounds.outWidth <= 0
        || bounds.outHeight <= 0
        || (long) bounds.outWidth * bounds.outHeight > 120_000_000L)
      throw new IOException("オリジナルの画素数を読み取れません");
    String model = exif.getAttribute(ExifInterface.TAG_MODEL);
    return new Preview(
        f,
        model == null ? "JPEG" : model,
        bounds.outWidth,
        bounds.outHeight,
        exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1));
  }

  /** Applies the RAW orientation once; BitmapFactory does not apply JPEG EXIF orientation. */
  static Bitmap bitmap(Preview p, int maxEdge) throws IOException {
    try (DiagnosticLog.Scope ignored = DiagnosticLog.span("bitmap.decode")) {
      return bitmapDecoded(p, maxEdge);
    }
  }

  private static Bitmap bitmapDecoded(Preview p, int maxEdge) throws IOException {
    BitmapFactory.Options o = new BitmapFactory.Options();
    o.inSampleSize = 1;
    while (Math.max(p.width, p.height) / o.inSampleSize > maxEdge * 2) o.inSampleSize *= 2;
    Bitmap b = BitmapFactory.decodeFile(p.file.getPath(), o);
    if (b == null) throw unreadableBitmap(p);
    return orientBitmap(b, p.orientation);
  }

  /** Bounds display allocations before EXIF may allocate a second bitmap of the same area. */
  static Bitmap bitmapBounded(Preview p, int maxEdge) throws IOException {
    if (maxEdge <= 0) throw new IllegalArgumentException("maxEdge must be positive");
    try (DiagnosticLog.Scope ignored = DiagnosticLog.span("bitmap.decode");
        FileInputStream in = new FileInputStream(p.file)) {
      BitmapFactory.Options options = new BitmapFactory.Options();
      options.inJustDecodeBounds = true;
      BitmapFactory.decodeFileDescriptor(in.getFD(), null, options);
      if (options.outWidth <= 0 || options.outHeight <= 0) throw unreadableBitmap(p);
      int edge = Math.max(options.outWidth, options.outHeight);
      options.inSampleSize = boundedSample(edge, maxEdge);
      options.inJustDecodeBounds = false;
      Bitmap decoded = BitmapFactory.decodeFileDescriptor(in.getFD(), null, options);
      if (decoded == null) throw unreadableBitmap(p);
      if (Math.max(decoded.getWidth(), decoded.getHeight()) > maxEdge) {
        decoded.recycle();
        throw new IOException("JPEGの表示サイズが上限を超えています");
      }
      return orientBitmap(decoded, p.orientation);
    } catch (FileNotFoundException missing) {
      throw unreadableBitmap(p);
    }
  }

  static int boundedSample(int edge, int maxEdge) throws IOException {
    int sample = 1;
    // The decoder rounds sample sizes down to a power of two. Round the sampled edge up.
    while (((long) edge + sample - 1) / sample > maxEdge) {
      if (sample > Integer.MAX_VALUE / 2) throw new IOException("JPEGの画素数を読み取れません");
      sample *= 2;
    }
    return sample;
  }

  private static IOException unreadableBitmap(Preview preview) {
    preview.invalidateFailedDecode();
    return new IOException("JPEGを表示できません");
  }

  static Bitmap orientBitmap(Bitmap b, int orientation) {
    Matrix m = new Matrix();
    switch (orientation) {
      case 2:
        m.setScale(-1, 1);
        break;
      case 3:
        m.setRotate(180);
        break;
      case 4:
        m.setScale(1, -1);
        break;
      case 5:
        m.setRotate(90);
        m.postScale(-1, 1);
        break;
      case 6:
        m.setRotate(90);
        break;
      case 7:
        m.setRotate(-90);
        m.postScale(-1, 1);
        break;
      case 8:
        m.setRotate(-90);
        break;
      default:
        return b;
    }
    Bitmap rotated = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
    if (rotated != b) b.recycle();
    return rotated;
  }
}
