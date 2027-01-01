package jp.nano.rawgallery;

import android.content.Context;
import android.net.Uri;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import org.json.JSONObject;

/** Bounded, recoverable originals. Durable proxies are stored elsewhere. */
final class OriginalCache {
  static final class LegacyOriginalUnavailable extends IOException {
    static final String GUIDANCE =
        "Amazon Photosに保管した元のファイルは、Amazon Photosで確認してください。IDrive e2に移行済みの写真は、IDrive e2の復元一覧から戻せます。";

    LegacyOriginalUnavailable() {
      super(GUIDANCE);
    }
  }

  static final long LIMIT = 512L * 1024 * 1024;

  static boolean supportsSize(long bytes) {
    return bytes > 0 && bytes <= LIMIT;
  }

  static synchronized PhotoRepository.Photo obtain(Context c, PhotoRepository.Photo p)
      throws Exception {
    return obtain(c, p, null);
  }

  static String failureReason(Exception failure) {
    if (E2Archive.isLowSpace(failure)) return E2Archive.LOW_SPACE_MESSAGE;
    if (failure instanceof java.net.UnknownHostException
        || failure instanceof java.net.SocketException
        || failure instanceof java.net.SocketTimeoutException)
      return "元のファイルを取得できません。通信環境を確認して再試行してください";
    return "";
  }

  static PhotoRepository.Photo obtain(
      Context c, PhotoRepository.Photo p, PhotoRepository repository) throws Exception {
    return obtain(
        c,
        p,
        repository,
        (record, partial, transfer) -> {
          E2Settings settings = new E2Settings(c);
          try (ArchiveStore archive = settings.records) {
            settings.archive(transfer.bucket).restoreRecord(record, partial, transfer);
          }
        });
  }

  interface Restore {
    void restore(JSONObject record, File partial, E2TransferStatus transfer) throws Exception;
  }

  static synchronized PhotoRepository.Photo obtain(
      Context c, PhotoRepository.Photo p, PhotoRepository repository, Restore restore)
      throws Exception {
    File dir = new File(c.getCacheDir(), "originals");
    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("オリジナル用の空き領域を作れません");
    var staged = repository == null ? PhotoRepository.stagedRead(c, p) : repository.readProof(p);
    String key = ArchiveStore.key(p);
    if (staged != null) key += "-" + staged.sha();
    else if (p.mediaRevision != null || p.shareSourceRevision != null)
      key += "-" + PhotoKeyDigest.sha256(p.snapshotCacheKey());
    File target = new File(dir, key + "." + RawFormats.originalExtension(p.name));
    JSONObject record = null;
    if (E2Cleanup.archived(p.uri)) {
      record = E2Cleanup.localRecord(c, p.uri);
      String expected = E2GalleryMetadata.digest(p);
      if (record.getLong("size") != p.size
          || (expected != null && !expected.equals(record.getString("sha"))))
        throw new IOException("保管記録が変わりました。一覧を更新してください");
    }
    boolean legacy = "archive".equals(p.uri.getScheme());
    if (legacy) {
      try (ArchiveStore store = new ArchiveStore(c)) {
        record = store.get(p.uri.getHost());
      }
      if (record == null || !record.has("sha")) throw new IOException("オリジナルの保存記録がありません");
    }
    if (target.isFile()
        && target.length() == p.size
        && (staged == null || staged.sha().equals(hash(target)))
        && (record == null || record.getString("sha").equals(hash(target)))) {
      target.setLastModified(System.currentTimeMillis());
      trim(dir, target, 0);
      return local(p, target);
    }
    if (legacy) throw new LegacyOriginalUnavailable();
    target.delete();
    if (!supportsSize(p.size)) throw new IOException("オリジナルの一時保存上限は512 MiBです");
    trim(dir, null, p.size);
    File partial = new File(dir, key + ".part");
    E2TransferStatus transfer =
        E2Cleanup.archived(p.uri)
            ? E2TransferStatus.begin(
                E2TransferStatus.Kind.ORIGINAL_DOWNLOAD,
                record.getString("bucket"),
                record.getLong("size"))
            : null;
    try (transfer) {
      if (transfer != null) {
        String expected = record.getString("sha");
        restore.restore(record, partial, transfer);
        try (InputStream in = new FileInputStream(partial)) {
          if (!expected.equals(E2Archive.readHash(in, null, p.size)))
            throw new IOException("復元したファイルがオリジナルと一致しません");
        }
      } else {
        MessageDigest digest = staged == null ? null : MessageDigest.getInstance("SHA-256");
        try (InputStream in =
                repository == null
                    ? PhotoRepository.original(c, p, staged)
                    : repository.original(p, staged);
            FileOutputStream out = new FileOutputStream(partial)) {
          byte[] buffer = new byte[65536];
          long count = 0;
          int n;
          while ((n = in.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("オリジナルの取得を中断しました");
            count += n;
            if (count > p.size) throw new IOException("オリジナルのサイズが変わりました");
            if (digest != null) digest.update(buffer, 0, n);
            out.write(buffer, 0, n);
          }
          if (staged != null && (count != staged.bytes() || !staged.sha().equals(hex(digest))))
            throw new IOException("取り込み時のオリジナルと一致しません。");
          if (count != p.size) throw new IOException("オリジナルのサイズが変わりました");
          out.getFD().sync();
        }
      }
      Files.move(
          partial.toPath(),
          target.toPath(),
          StandardCopyOption.REPLACE_EXISTING,
          StandardCopyOption.ATOMIC_MOVE);
      if (transfer != null) transfer.complete(-1);
      return local(p, target);
    } finally {
      partial.delete();
    }
  }

  private static PhotoRepository.Photo local(PhotoRepository.Photo p, File f) {
    return new PhotoRepository.Photo(
        Uri.fromFile(f), p.name, p.folder, p.size, p.modified, p.taken, p.added, p.created);
  }

  private static String hash(File f) throws Exception {
    try (InputStream in = new FileInputStream(f)) {
      return E2Archive.readHash(in, null, f.length());
    }
  }

  private static String hex(MessageDigest digest) {
    StringBuilder value = new StringBuilder(64);
    for (byte b : digest.digest()) value.append(String.format(Locale.ROOT, "%02x", b));
    return value.toString();
  }

  private static void trim(File dir, File keep, long reserve) throws IOException {
    File[] files = dir.listFiles();
    if (files == null) throw new IOException("オリジナルの一時領域を読めません");
    Arrays.sort(files, Comparator.comparingLong(File::lastModified));
    long total = reserve;
    for (File f : files) total += f.length();
    for (File f : files)
      if (!f.equals(keep)
          && (total > LIMIT
              || f.lastModified() < System.currentTimeMillis() - 86400000L
              || f.getName().endsWith(".part"))) {
        long bytes = f.length();
        if (f.delete()) total -= bytes;
      }
    if (total > LIMIT) throw new IOException("オリジナルの一時保存容量が足りません");
  }
}
