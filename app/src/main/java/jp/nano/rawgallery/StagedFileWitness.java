package jp.nano.rawgallery;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructTimespec;
import java.io.IOException;

/** Identity and change times for a linked regular file, independent of MediaStore indexing. */
record StagedFileWitness(
    long device, long inode, long size, StructTimespec changed, StructTimespec modified) {
  static StagedFileWitness read(ParcelFileDescriptor descriptor, long bytes) throws IOException {
    var witness = readLinked(descriptor);
    if (witness.size() != bytes) throw unavailable();
    return witness;
  }

  static StagedFileWitness readLinked(ParcelFileDescriptor descriptor) throws IOException {
    if (descriptor == null) throw unavailable();
    try {
      var stat = Os.fstat(descriptor.getFileDescriptor());
      if (!OsConstants.S_ISREG(stat.st_mode)
          || stat.st_ino <= 0
          || stat.st_nlink <= 0
          || stat.st_ctim == null
          || stat.st_mtim == null) throw unavailable();
      return new StagedFileWitness(
          stat.st_dev, stat.st_ino, stat.st_size, stat.st_ctim, stat.st_mtim);
    } catch (ErrnoException error) {
      throw new Changed(error);
    }
  }

  void requireSame(ParcelFileDescriptor descriptor) throws IOException {
    if (!equals(read(descriptor, size))) throw unavailable();
  }

  private static IOException unavailable() {
    return new Changed(null);
  }

  static final class Changed extends IOException {
    Changed(Throwable cause) {
      super("写真ファイルが変わったか、同じ写真であることを確認できません。", cause);
    }
  }
}
