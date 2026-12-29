package jp.nano.rawgallery;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import jp.nano.rawgallery.camera.CameraImportGate;

/**
 * A failed staged read may produce pixels only after verifying the complete selected file. No
 * persistent preview, move proof or original is returned to other operations.
 */
final class DisplayRecovery {
  private DisplayRecovery() {}

  static PhotoRepository.ViewerImage read(
      Context context,
      Supplier<PhotoMove> reader,
      PhotoRepository.Photo photo,
      int edge,
      BooleanSupplier cancelled,
      PhotoMove.Failure failure)
      throws IOException {
    if (!failure.reason.equals(PhotoMoveState.FailureReason.SOURCE_IDENTITY.code())
        && !failure.reason.equals(PhotoMoveState.FailureReason.TARGET_PIN.code())) throw failure;
    long mount = GalleryRemount.state.stableGeneration();
    BooleanSupplier stopped =
        () ->
            cancelled.getAsBoolean()
                || CameraImportGate.busyForDisplayRecovery()
                || mount < 0
                || mount != GalleryRemount.state.stableGeneration();
    String phase = "display.receipt";
    String result = "failed";
    Bitmap bitmap = null;
    try {
      PhotoMove.check(stopped);
      try (var mover = reader.get()) {
        var target = mover.displayTarget(photo);
        PhotoMove.check(stopped);
        phase = "display.open";
        var resolver = context.getContentResolver();
        try (var fd = resolver.openFileDescriptor(target.uri(), "r")) {
          var witness = StagedFileWitness.read(fd, target.bytes());
          try (var source = new PhotoRepository.DescriptorSource(fd.dup(), target.bytes())) {
            phase = "display.digest";
            try (var stream = source.rewindStream()) {
              PhotoMove.verifyStagedBytes(stream, target.bytes(), target.sha(), stopped);
            }
            witness.requireSame(fd);
            PhotoMove.check(stopped);
            phase = "display.decode";
            File tmp = File.createTempFile("verified-display-", ".jpg", context.getCacheDir());
            try {
              PhotoRepository.Preview preview;
              if (photo.isJpeg()) {
                try (var input = source.rewindStream();
                    var output = new FileOutputStream(tmp)) {
                  byte[] buf = new byte[65536];
                  for (int n; (n = input.read(buf)) != -1; ) {
                    PhotoMove.check(stopped);
                    output.write(buf, 0, n);
                  }
                }
                preview = PreviewDecoder.originalJpeg(tmp);
              } else {
                var raw = RawPreview.inspect(source);
                PhotoMove.check(stopped);
                try (var output = new FileOutputStream(tmp)) {
                  output.write(raw.jpeg(source));
                }
                preview =
                    new PhotoRepository.Preview(
                        tmp, raw.model, raw.width, raw.height, raw.orientation);
              }
              PhotoMove.check(stopped);
              bitmap = PhotoRepository.bitmapBounded(preview, edge);
              phase = "display.recheck";
              if (!target.equals(mover.displayTarget(photo))) throw failure;
              try (ParcelFileDescriptor linked = resolver.openFileDescriptor(target.uri(), "r")) {
                witness.requireSame(linked);
                witness.requireSame(fd);
              }
              PhotoMove.check(stopped);
              result = "success";
              return new PhotoRepository.ViewerImage(preview, bitmap);
            } finally {
              tmp.delete();
            }
          }
        }
      }
    } catch (InterruptedIOException stop) {
      result = "cancelled";
      throw stop;
    } finally {
      if (bitmap != null && !"success".equals(result)) bitmap.recycle();
      DiagnosticLog.event(
          "image.recovery", DiagnosticLog.parent(), "phase", phase, "result", result);
    }
  }
}
