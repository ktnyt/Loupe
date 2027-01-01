package jp.nano.rawgallery;

import android.content.Context;
import android.database.sqlite.SQLiteFullException;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.OsConstants;
import android.util.Xml;
import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

/** Stores and restores checked originals in the Tokyo archive. The caller owns the archive DB. */
final class E2Archive implements E2RecoveryCatalog.Storage {
  private static final String SCOPE_SUFFIX = "/" + E2Endpoint.REGION + "/s3/aws4_request";
  private static final String EMPTY_SHA =
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

  /** Display only. A byte count never marks an original as backed up. */
  interface ByteProgress {
    void startBytes(long total);

    void bytesRead(long value);

    // Manual uploads already report the confirmation phase separately.
    default ByteProgress verifying() {
      return null;
    }
  }

  static final long LIMIT = 512L * 1024 * 1024;
  // IDrive e2 publishes a 50 TB size limit for a single PUT.
  static final long ORIGINAL_LIMIT = 50_000_000_000_000L;
  static final String LOW_SPACE_MESSAGE = "端末の空き容量が不足しています。空き容量を増やしてからもう一度お試しください";
  static final long STORAGE_RESERVE = 64L * 1024 * 1024;
  private static final Object TEMPORARY_WRITE_LOCK = new Object();
  private static final String PHOTO_PREFIX = "loupe/originals";
  private static final ScheduledExecutorService TRANSFER_WATCHER =
      Executors.newSingleThreadScheduledExecutor(
          task -> {
            Thread thread = new Thread(task, "E2Archive.transfer-watch");
            thread.setDaemon(true);
            return thread;
          });
  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
  private final String bucket, keyId, secret;
  private final ArchiveStore store;
  private final String prefix;
  private final Context context;
  private final Network network;

  E2Archive(ArchiveStore store, String bucket, String keyId, String secret) {
    this(store, bucket, keyId, secret, "loupe-transfer-pilot/android", null, null);
  }

  static E2Archive forPhotos(ArchiveStore store, String bucket, String keyId, String secret) {
    return forPhotos(store, bucket, keyId, secret, null, null);
  }

  static E2Archive forPhotos(
      ArchiveStore store,
      String bucket,
      String keyId,
      String secret,
      Context context,
      Network network) {
    return new E2Archive(store, bucket, keyId, secret, PHOTO_PREFIX, context, network);
  }

  private E2Archive(
      ArchiveStore store,
      String bucket,
      String keyId,
      String secret,
      String prefix,
      Context context,
      Network network) {
    if (!bucket.matches("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")
        || !keyId.matches("[A-Za-z0-9]{20}")
        || !secret.matches("[A-Za-z0-9+/=_-]{40}"))
      throw new IllegalArgumentException("IDrive e2の設定が不正です");
    this.store = store;
    this.prefix = prefix;
    this.context = context;
    this.network = network;
    this.bucket = bucket;
    this.keyId = keyId;
    this.secret = secret;
  }

  void checkConnection() throws Exception {
    HttpsURLConnection connection = open("GET", "/" + bucket, "versioning=", EMPTY_SHA);
    try {
      requireOk(connection.getResponseCode());
      try (InputStream in = connection.getInputStream()) {
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        for (int n; (n = in.read(buffer)) != -1; ) {
          if (response.size() + n > 8192) throw new IOException("保存先の応答が不正です");
          response.write(buffer, 0, n);
        }
        XmlPullParser xml = Xml.newPullParser();
        xml.setInput(new ByteArrayInputStream(response.toByteArray()), "UTF-8");
        for (int event = xml.next(); event != XmlPullParser.END_DOCUMENT; event = xml.next()) {
          if (event == XmlPullParser.START_TAG
              && xml.getDepth() == 2
              && "Status".equals(xml.getName())
              && "Enabled".equals(xml.nextText())) return;
        }
      }
      throw new IOException("バケットのバージョニングを有効にしてください");
    } finally {
      connection.disconnect();
    }
  }

  /** A retry may find an existing object. Only a confirmed absence permits another PUT. */
  synchronized long save(String id, File source) throws Exception {
    return save(id, source, null, null);
  }

  synchronized long savePhoto(File source, String name, String mime, E2TransferStatus observation)
      throws Exception {
    return save(null, source, new JSONObject().put("name", name).put("mime", mime), observation);
  }

  synchronized long saveIndexed(
      String id, E2Photos.IndexedStage staged, JSONObject metadata, ByteProgress progress)
      throws Exception {
    if (Thread.currentThread().isInterrupted() || staged.file().length() != staged.size())
      throw new IOException("オリジナルの転送を中止しました");
    checkSize(staged.size());
    return save(id, staged.file(), metadata, progress, staged.size(), staged.sha());
  }

  private long save(String id, File source, JSONObject metadata, E2TransferStatus observation)
      throws Exception {
    long size = source.length();
    checkSize(size);
    String sha;
    try (InputStream in = new FileInputStream(source)) {
      sha = readHash(in, null, size);
    }
    return save(id, source, metadata, observation, size, sha);
  }

  private long save(
      String id, File source, JSONObject metadata, ByteProgress observation, long size, String sha)
      throws Exception {
    if (id == null) {
      id =
          hex(MessageDigest.getInstance("SHA-256")
                  .digest(bytes(bucket + "\n" + sha + "\n" + metadata.getString("name"))))
              .substring(0, 32);
    }
    String path = path(id, sha);
    JSONObject record = store.get(id);
    if (record == null) {
      record =
          (metadata == null ? new JSONObject() : metadata)
              .put("key", id)
              .put("provider", "idrive-e2")
              .put("bucket", bucket)
              .put("size", size)
              .put("sha", sha);
      store.put(record, "pending");
    } else {
      requireRecord(record);
      if (record.getLong("size") != size || !sha.equals(record.getString("sha")))
        throw new IOException("同じ写真IDの内容が変わりました");
      if ("verified".equals(record.getString("state"))) return 0;
      if (!"pending".equals(record.getString("state"))) throw new IOException("保管状態が不正です");
    }
    String checksum = base64Hash(sha);
    String version = currentVersion(path);
    long putMillis = 0;
    if (version == null) {
      long start = SystemClock.elapsedRealtimeNanos();
      HttpsURLConnection put = open("PUT", path, "", sha, "x-amz-checksum-sha256", checksum);
      try (TransferWatch progress = new TransferWatch(put, size)) {
        put.setDoOutput(true);
        put.setFixedLengthStreamingMode(size);
        if (observation != null) observation.startBytes(size);
        try (InputStream in = new FileInputStream(source);
            OutputStream out = put.getOutputStream()) {
          if (!sha.equals(readHash(in, out, size, progress, observation)))
            throw new IOException("送信中にオリジナルが変わりました");
        }
        requireOk(put.getResponseCode());
        version = version(put);
      } finally {
        put.disconnect();
      }
      putMillis = millis(start);
    }

    verifySavedVersion(
        path, version, size, sha, checksum, observation == null ? null : observation.verifying());
    store.put(
        record.put("version", version).put("verifiedAt", System.currentTimeMillis()), "verified");
    return putMillis;
  }

  /** Reads the confirmed version into a temporary file and only publishes checked bytes. */
  long restore(String id, File destination) throws Exception {
    return restoreRecord(store.get(id), destination);
  }

  long restoreRecord(JSONObject record, File destination) throws Exception {
    return restoreRecord(record, destination, null);
  }

  long restoreRecord(JSONObject record, File destination, E2TransferStatus observation)
      throws Exception {
    requireRecord(record);
    if (!"verified".equals(record.getString("state")) || destination.exists())
      throw new IOException("復元の前提を満たしていません");
    String sha = record.getString("sha");
    long size = record.getLong("size");
    String version = checkedVersion(record.getString("version"));
    checkSize(size);
    requireTemporarySpace(destination.getParentFile(), size);
    String path = path(record.getString("key"), sha);
    File temp = File.createTempFile("e2-restore-", ".part", destination.getParentFile());
    long start = SystemClock.elapsedRealtimeNanos();
    try {
      try (FileOutputStream out = new TemporaryOutput(temp)) {
        get(path, version, size, sha, out, observation);
        out.getFD().sync();
      }
      Files.move(temp.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE);
      return millis(start);
    } finally {
      temp.delete();
    }
  }

  @Override
  public void verifyVersion(JSONObject record) throws Exception {
    requireRecord(record);
    String sha = record.getString("sha");
    long size = record.getLong("size");
    checkSize(size);
    get(
        path(record.getString("key"), sha),
        checkedVersion(record.getString("version")),
        size,
        sha,
        null);
  }

  record CatalogObject(byte[] body, String version, String etag) {}

  @Override
  public CatalogObject readCatalog(String key, String requested) throws Exception {
    String query = requested.isEmpty() ? "" : "versionId=" + checkedVersion(requested);
    HttpsURLConnection connection = open("GET", "/" + bucket + "/" + key, query, EMPTY_SHA);
    try {
      int code = connection.getResponseCode();
      if (code == 404) return null;
      requireOk(code);
      String actual = version(connection);
      if (!requested.isEmpty() && !requested.equals(actual))
        throw new IOException("取得したカタログの版が一致しません");
      byte[] body;
      try (InputStream in = connection.getInputStream()) {
        int limit =
            key.equals(E2RecoveryCatalog.INDEX) || key.equals(E2RecoveryCatalog.LEGACY)
                ? E2RecoveryCatalog.MAX_BYTES
                : E2RecoveryCatalog.PART_BYTES;
        body = readBounded(in, limit + 1);
      }
      return new CatalogObject(body, actual, connection.getHeaderField("ETag"));
    } finally {
      connection.disconnect();
    }
  }

  @Override
  public List<String> previousCatalogVersions(String root) throws Exception {
    HttpsURLConnection connection =
        open(
            "GET",
            "/" + bucket,
            "max-keys=16&prefix=" + root.replace("/", "%2F") + "&versions=",
            EMPTY_SHA);
    try {
      requireOk(connection.getResponseCode());
      byte[] response;
      try (InputStream in = connection.getInputStream()) {
        response = readBounded(in, 65537);
      }
      if (response.length > 65536) throw new IOException("カタログの世代一覧が大きすぎます");
      XmlPullParser xml = Xml.newPullParser();
      xml.setInput(new ByteArrayInputStream(response), "UTF-8");
      List<String> result = new ArrayList<>();
      boolean insideVersion = false;
      Boolean truncated = null;
      boolean versionsRoot = false;
      String key = null, versionId = null;
      for (int event = xml.next(); event != XmlPullParser.END_DOCUMENT; event = xml.next()) {
        if (event == XmlPullParser.START_TAG && xml.getDepth() == 1) {
          if (!"ListVersionsResult".equals(xml.getName()))
            throw new IOException("カタログの世代一覧の応答形式が不正です");
          versionsRoot = true;
        } else if (event == XmlPullParser.START_TAG && xml.getDepth() == 2) {
          insideVersion = "Version".equals(xml.getName());
          if ("IsTruncated".equals(xml.getName())) {
            String value = xml.nextText();
            if (truncated != null || !("true".equals(value) || "false".equals(value)))
              throw new IOException("カタログの世代一覧の続きが不明です");
            truncated = "true".equals(value);
          }
          key = null;
          versionId = null;
        } else if (insideVersion && event == XmlPullParser.START_TAG && xml.getDepth() == 3) {
          if ("Key".equals(xml.getName())) {
            if (key != null) throw new IOException("カタログの世代情報が重複しています");
            key = xml.nextText();
          } else if ("VersionId".equals(xml.getName())) {
            if (versionId != null) throw new IOException("カタログの世代情報が重複しています");
            versionId = xml.nextText();
          }
        } else if (insideVersion && event == XmlPullParser.END_TAG && xml.getDepth() == 2) {
          if (key == null || key.isEmpty() || versionId == null || versionId.isEmpty())
            throw new IOException("カタログの世代情報が不完全です");
          if (root.equals(key)) result.add(checkedVersion(versionId));
          insideVersion = false;
        }
      }
      if (!versionsRoot || truncated == null || result.size() > 16)
        throw new IOException("カタログの世代一覧が不正です");
      if (truncated && result.isEmpty()) throw new IOException("カタログの前世代を確認できません");
      return result;
    } finally {
      connection.disconnect();
    }
  }

  @Override
  public CatalogObject writeCatalog(String key, byte[] body, CatalogObject expected)
      throws Exception {
    if (expected != null
        && (expected.etag() == null || !expected.etag().matches("\"[A-Za-z0-9_-]{1,128}\"")))
      throw new IOException("復元一覧の更新前の状態を確認できません");
    HttpsURLConnection connection = open("PUT", "/" + bucket + "/" + key, "", sha256(body));
    String saved;
    try {
      if (expected == null) connection.setRequestProperty("If-None-Match", "*");
      else connection.setRequestProperty("If-Match", expected.etag());
      connection.setDoOutput(true);
      connection.setFixedLengthStreamingMode(body.length);
      try (OutputStream out = connection.getOutputStream()) {
        out.write(body);
      }
      requireOk(connection.getResponseCode());
      saved = version(connection);
    } finally {
      connection.disconnect();
    }
    CatalogObject verified = readCatalog(key, saved);
    if (verified == null || !java.util.Arrays.equals(body, verified.body()))
      throw new IOException("保存したカタログの読み戻しが一致しません");
    return verified;
  }

  private static byte[] readBounded(InputStream input, int limit) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buffer = new byte[8192];
    long deadline = SystemClock.elapsedRealtime() + 60000;
    while (out.size() < limit) {
      if (Thread.currentThread().isInterrupted() || SystemClock.elapsedRealtime() > deadline)
        throw new IOException("カタログの受信を中止しました");
      int count = input.read(buffer, 0, Math.min(buffer.length, limit - out.size()));
      if (count < 0) break;
      out.write(buffer, 0, count);
    }
    return out.toByteArray();
  }

  private void requireRecord(JSONObject record) throws Exception {
    if (record == null
        || !"idrive-e2".equals(record.optString("provider"))
        || !bucket.equals(record.optString("bucket"))) throw new IOException("保存先と保管記録が一致しません");
  }

  private String path(String id, String sha) {
    if (!id.matches("[0-9a-f]{32}") || !sha.matches("[0-9a-f]{64}"))
      throw new IllegalArgumentException("オリジナルの識別子が不正です");
    return "/" + bucket + "/" + prefix + "/" + id + "/" + sha;
  }

  private String currentVersion(String path) throws Exception {
    HttpsURLConnection conn = open("HEAD", path, "", EMPTY_SHA);
    try {
      int code = conn.getResponseCode();
      if (code == 404) return null;
      requireOk(code);
      return version(conn);
    } finally {
      conn.disconnect();
    }
  }

  private void get(String path, String version, long size, String sha, OutputStream out)
      throws Exception {
    get(path, version, size, sha, out, null);
  }

  private void get(
      String path,
      String version,
      long size,
      String sha,
      OutputStream out,
      ByteProgress observation)
      throws Exception {
    HttpsURLConnection conn = open("GET", path, "versionId=" + checkedVersion(version), EMPTY_SHA);
    try (TransferWatch progress = new TransferWatch(conn, size)) {
      requireOk(conn.getResponseCode());
      if (!version.equals(version(conn))) throw new IOException("取得した版が一致しません");
      long length = conn.getContentLengthLong();
      if (length >= 0 && length != size) throw new IOException("取得したサイズが一致しません");
      if (observation != null) observation.startBytes(size);
      try (InputStream in = conn.getInputStream()) {
        if (!sha.equals(readHash(in, out, size, progress, observation)))
          throw new IOException("取得したSHA-256が一致しません");
      }
    } finally {
      conn.disconnect();
    }
  }

  void confirmOriginal(JSONObject record) throws Exception {
    requireRecord(record);
    String sha = record.getString("sha");
    long size = record.getLong("size");
    checkSize(size);
    verifySavedVersion(
        path(record.getString("key"), sha),
        record.getString("version"),
        size,
        sha,
        base64Hash(sha),
        null);
  }

  private void verifySavedVersion(
      String path,
      String savedVersion,
      long size,
      String sha,
      String checksum,
      ByteProgress progress)
      throws Exception {
    HttpsURLConnection head =
        open(
            "HEAD",
            path,
            "versionId=" + checkedVersion(savedVersion),
            EMPTY_SHA,
            "x-amz-checksum-mode",
            "ENABLED");
    try {
      requireOk(head.getResponseCode());
      if (!savedVersion.equals(version(head))) throw new IOException("取得した版が一致しません");
      long length = head.getContentLengthLong();
      if (length >= 0 && length != size) throw new IOException("取得したサイズが一致しません");
      String returned = head.getHeaderField("x-amz-checksum-sha256");
      if (returned != null && !checksum.equals(returned))
        throw new IOException("取得したSHA-256が一致しません");
      if (returned != null && length == size) return;
    } finally {
      head.disconnect();
    }
    // Originals stored before checksum uploads may have no SHA-256 header.
    get(path, savedVersion, size, sha, null, progress);
  }

  private static String base64Hash(String hex) {
    byte[] hash = new byte[hex.length() / 2];
    for (int i = 0; i < hash.length; i++)
      hash[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
    return Base64.getEncoder().encodeToString(hash);
  }

  private HttpsURLConnection open(String method, String path, String query, String sha)
      throws Exception {
    return open(method, path, query, sha, "", "");
  }

  private HttpsURLConnection open(
      String method,
      String path,
      String query,
      String sha,
      String checksumHeader,
      String checksumValue)
      throws Exception {
    String stamp = TIME.format(Instant.now());
    String day = stamp.substring(0, 8);
    String scope = day + SCOPE_SUFFIX;
    String headers =
        "host;"
            + (checksumHeader.isEmpty() ? "" : checksumHeader + ";")
            + "x-amz-content-sha256;x-amz-date";
    String checksumLine =
        checksumHeader.isEmpty() ? "" : checksumHeader + ":" + checksumValue + "\n";
    String canonical =
        method
            + "\n"
            + path
            + "\n"
            + query
            + "\nhost:"
            + E2Endpoint.HOST
            + "\n"
            + checksumLine
            + "x-amz-content-sha256:"
            + sha
            + "\nx-amz-date:"
            + stamp
            + "\n\n"
            + headers
            + "\n"
            + sha;
    String toSign =
        "AWS4-HMAC-SHA256\n"
            + stamp
            + "\n"
            + scope
            + "\n"
            + hex(MessageDigest.getInstance("SHA-256").digest(bytes(canonical)));
    byte[] dateKey = hmac(bytes("AWS4" + secret), day);
    byte[] regionKey = hmac(dateKey, E2Endpoint.REGION);
    byte[] serviceKey = hmac(regionKey, "s3");
    String signature = hex(hmac(hmac(serviceKey, "aws4_request"), toSign));
    if (Thread.currentThread().isInterrupted()) throw new IOException("通信を中断しました");
    URL url = new URL("https://" + E2Endpoint.HOST + path + (query.isEmpty() ? "" : "?" + query));
    HttpsURLConnection conn;
    if (context == null) {
      conn = (HttpsURLConnection) url.openConnection();
    } else {
      if (!unmetered(context, network)) throw new IOException("従量制でない回線を待っています");
      conn = (HttpsURLConnection) network.openConnection(url);
    }
    conn.setInstanceFollowRedirects(false);
    conn.setUseCaches(false);
    conn.setConnectTimeout(15000);
    conn.setReadTimeout(30000);
    conn.setRequestMethod(method);
    conn.setRequestProperty("Accept-Encoding", "identity");
    if (!checksumHeader.isEmpty()) conn.setRequestProperty(checksumHeader, checksumValue);
    conn.setRequestProperty("x-amz-content-sha256", sha);
    conn.setRequestProperty("x-amz-date", stamp);
    conn.setRequestProperty(
        "Authorization",
        "AWS4-HMAC-SHA256 Credential="
            + keyId
            + "/"
            + scope
            + ", SignedHeaders="
            + headers
            + ", Signature="
            + signature);
    return conn;
  }

  static boolean unmetered(Context context, Network network) {
    if (network == null) return false;
    NetworkCapabilities capabilities =
        context.getSystemService(ConnectivityManager.class).getNetworkCapabilities(network);
    return capabilities != null
        && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
  }

  /**
   * Closing an active large transfer helps a cancelled worker leave blocked socket reads and
   * writes. An idle transfer has a fixed deadline even when the original has no small size cap.
   */
  private static final class TransferWatch implements AutoCloseable {
    private final AtomicLong lastProgress = new AtomicLong(SystemClock.elapsedRealtime());
    private final ScheduledFuture<?> check;

    TransferWatch(HttpsURLConnection connection, long size) {
      Thread owner = Thread.currentThread();
      check =
          size <= LIMIT
              ? null
              : TRANSFER_WATCHER.scheduleWithFixedDelay(
                  () -> {
                    if (owner.isInterrupted()
                        || SystemClock.elapsedRealtime() - lastProgress.get() > 30_000)
                      connection.disconnect();
                  },
                  1,
                  1,
                  TimeUnit.SECONDS);
    }

    void progress() {
      if (check != null) lastProgress.set(SystemClock.elapsedRealtime());
    }

    @Override
    public void close() {
      if (check != null) check.cancel(false);
    }
  }

  static String readHash(InputStream in, OutputStream out, long size) throws Exception {
    return readHash(in, out, size, null, null);
  }

  static String readHash(InputStream in, OutputStream out, long size, ByteProgress observation)
      throws Exception {
    return readHash(in, out, size, null, observation);
  }

  private static String readHash(
      InputStream in, OutputStream out, long size, TransferWatch watch, ByteProgress observation)
      throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    byte[] buffer = new byte[65536];
    long count = 0;
    long deadline = SystemClock.elapsedRealtime() + 300000;
    for (int n; (n = in.read(buffer)) != -1; ) {
      count += n;
      if (count > size
          || Thread.currentThread().isInterrupted()
          || (size <= LIMIT && SystemClock.elapsedRealtime() > deadline))
        throw new IOException("オリジナルの転送を中止しました");
      digest.update(buffer, 0, n);
      if (out != null) out.write(buffer, 0, n);
      if (watch != null) watch.progress();
      if (observation != null) observation.bytesRead(count);
    }
    if (Thread.currentThread().isInterrupted()) throw new IOException("オリジナルの転送を中止しました");
    if (count != size) throw new IOException("オリジナルのサイズが一致しません");
    return hex(digest.digest());
  }

  private static byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] hmac(byte[] key, String data) throws Exception {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(key, "HmacSHA256"));
    return mac.doFinal(bytes(data));
  }

  private static String hex(byte[] bytes) {
    char[] digits = "0123456789abcdef".toCharArray();
    char[] result = new char[bytes.length * 2];
    for (int i = 0; i < bytes.length; i++) {
      result[i * 2] = digits[(bytes[i] & 255) >>> 4];
      result[i * 2 + 1] = digits[bytes[i] & 15];
    }
    return new String(result);
  }

  private static String version(HttpsURLConnection conn) throws IOException {
    return checkedVersion(conn.getHeaderField("x-amz-version-id"));
  }

  private static final java.util.regex.Pattern VERSION_ID =
      java.util.regex.Pattern.compile("[A-Za-z0-9_-]{1,512}");

  static String checkedVersion(String v) throws IOException {
    if (v == null || "null".equals(v) || !VERSION_ID.matcher(v).matches())
      throw new IOException("IDrive e2の版を確認できません");
    return v;
  }

  static String sha256(byte[] value) throws java.security.NoSuchAlgorithmException {
    return hex(MessageDigest.getInstance("SHA-256").digest(value));
  }

  private static void requireOk(int code) throws IOException {
    if (code != 200) throw new IOException("IDrive e2の転送失敗 (HTTP " + code + ")");
  }

  private void checkSize(long size) throws IOException {
    if (size <= 0 || size > (PHOTO_PREFIX.equals(prefix) ? ORIGINAL_LIMIT : LIMIT))
      throw new IOException("オリジナルのサイズが対応範囲外です");
  }

  static void requireTemporarySpace(File directory, long bytes) throws IOException {
    requireTemporarySpace(directory == null ? 0 : directory.getUsableSpace(), Math.max(0, bytes));
  }

  private static void requireTemporarySpace(long usable, long bytes) throws IOException {
    if (!hasTemporarySpace(usable, bytes)) throw new LowSpaceException();
  }

  static final class LowSpaceException extends IOException {
    LowSpaceException() {
      super(LOW_SPACE_MESSAGE);
    }
  }

  static boolean isLowSpace(Throwable failure) {
    for (int depth = 0; failure != null && depth < 16; depth++, failure = failure.getCause()) {
      if (failure instanceof LowSpaceException
          || failure instanceof SQLiteFullException
          || (failure instanceof ErrnoException system && system.errno == OsConstants.ENOSPC))
        return true;
    }
    return false;
  }

  static boolean hasTemporarySpace(long usable, long bytes) {
    return bytes <= usable - STORAGE_RESERVE;
  }

  static final class TemporaryOutput extends FileOutputStream {
    private final LongSupplier usable;

    TemporaryOutput(File file) throws IOException {
      this(file, file.getParentFile()::getUsableSpace);
    }

    TemporaryOutput(File file, LongSupplier usable) throws IOException {
      super(file);
      this.usable = usable;
    }

    @Override
    public void write(int value) throws IOException {
      synchronized (TEMPORARY_WRITE_LOCK) {
        requireTemporarySpace(usable.getAsLong(), 1);
        super.write(value);
      }
    }

    @Override
    public void write(byte[] bytes) throws IOException {
      write(bytes, 0, bytes.length);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
      synchronized (TEMPORARY_WRITE_LOCK) {
        requireTemporarySpace(usable.getAsLong(), length);
        super.write(bytes, offset, length);
      }
    }
  }

  private static long millis(long start) {
    return (SystemClock.elapsedRealtimeNanos() - start) / 1000000;
  }
}
