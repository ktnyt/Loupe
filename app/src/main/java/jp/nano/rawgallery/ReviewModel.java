package jp.nano.rawgallery;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;

/** The app process shares one verified model. Only ensure() can use the network. */
final class ReviewModel {
  private static final String URL_PIN =
      "https://raw.githubusercontent.com/ktnyt/Loupe/29e1db91c60451756a20c1a8ed474d3575100252/"
          + "app/src/main/assets/efficientdet_lite0.tflite";
  private static final String SHA256 =
      "2e04c53bfeac0ac2a30c057c7e2a777594ce39baaac35a92f74fb1e8c4fc4e0b";
  private static final int LENGTH = 4_563_519;
  private static final ReviewModel shared = new ReviewModel();

  private volatile ByteBuffer verified;

  // UI reads only the published state. A worker revalidates private storage after restart.
  static boolean ready(Context context) {
    return shared.verified != null;
  }

  static File file(Context context) {
    return new File(context.getNoBackupFilesDir(), "efficientdet-lite0-" + SHA256 + ".tflite");
  }

  static boolean verifyLocal(Context context) {
    return ready(context) || shared.load(file(context));
  }

  static ByteBuffer open(Context context) {
    return verifyLocal(context)
        ? shared.verified.asReadOnlyBuffer().order(ByteOrder.nativeOrder())
        : null;
  }

  static boolean ensure(Context context) {
    return ready(context) || shared.install(file(context), ReviewModel::download);
  }

  boolean load(File target) {
    if (verified != null) return true;
    try {
      if (!target.isFile()) return false;
      verified = verify(target);
      return true;
    } catch (IOException | SecurityException invalid) {
      return false;
    }
  }

  private static ByteBuffer verify(File file) throws IOException {
    try (var input = new FileInputStream(file)) {
      FileChannel channel = input.getChannel();
      if (channel.size() != LENGTH) throw new IOException("Wrong model length");
      var model = channel.map(FileChannel.MapMode.READ_ONLY, 0, LENGTH);
      MessageDigest sha = MessageDigest.getInstance("SHA-256");
      sha.update(model.duplicate());
      if (!SHA256.equals(String.format("%064x", new BigInteger(1, sha.digest()))))
        throw new IOException("Wrong model digest");
      return model;
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  interface Source {
    void fetch(File staging) throws IOException;
  }

  // Only writers acquire this monitor. Readers never wait for network access.
  synchronized boolean install(File target, Source source) {
    if (load(target)) return true;
    var staging = new File(target.getParentFile(), target.getName() + ".part");
    try {
      Files.deleteIfExists(staging.toPath());
      source.fetch(staging);
      ByteBuffer model = verify(staging);
      Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
      verified = model;
      return true;
    } catch (IOException | SecurityException unavailable) {
      return false;
    } finally {
      staging.delete();
    }
  }

  private static void download(File staging) throws IOException {
    var connection = (HttpsURLConnection) new URL(URL_PIN).openConnection();
    try {
      connection.setInstanceFollowRedirects(false);
      connection.setUseCaches(false);
      connection.setConnectTimeout(10_000);
      connection.setReadTimeout(15_000);
      connection.setRequestProperty("Accept-Encoding", "identity");
      if (connection.getResponseCode() != HttpsURLConnection.HTTP_OK)
        throw new IOException("Model unavailable");
      long length = connection.getContentLengthLong();
      if (length != -1 && length != LENGTH) throw new IOException("Wrong model length");
      try (var input = connection.getInputStream()) {
        copy(input, staging);
      }
    } finally {
      connection.disconnect();
    }
  }

  static void copy(InputStream input, File staging) throws IOException {
    long start = System.nanoTime();
    try (var output = Files.newOutputStream(staging.toPath())) {
      int remaining = LENGTH;
      byte[] block = new byte[32 * 1024];
      while (true) {
        if (Thread.currentThread().isInterrupted()
            || System.nanoTime() - start > TimeUnit.SECONDS.toNanos(60))
          throw new IOException("Model transfer interrupted or timed out");
        int n = input.read(block, 0, Math.min(block.length, remaining + 1));
        if (n < 0) break;
        if (n == 0 || n > remaining) throw new IOException("Invalid model transfer");
        output.write(block, 0, n);
        remaining -= n;
      }
      if (remaining != 0) throw new IOException("Incomplete model");
    }
  }
}
