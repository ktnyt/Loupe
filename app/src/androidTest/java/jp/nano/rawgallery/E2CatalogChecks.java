package jp.nano.rawgallery;

import android.content.ContentValues;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.os.SystemClock;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercises catalog generations and SQLite migration without an account or network. */
final class E2CatalogChecks {
  private static final String BUCKET = "synthetic-bucket";
  private static final String LEGACY = E2RecoveryCatalog.LEGACY;
  private static final String INDEX = E2RecoveryCatalog.INDEX;

  private static class Bucket implements E2RecoveryCatalog.Storage {
    final Map<String, LinkedHashMap<String, E2Archive.CatalogObject>> objects = new HashMap<>();
    final List<String> originals = new ArrayList<>();
    int writes;
    String hidden = "", corrupt = "", denied = "";
    boolean failPart;

    E2Archive.CatalogObject seed(String key, byte[] body) {
      LinkedHashMap<String, E2Archive.CatalogObject> history =
          objects.computeIfAbsent(key, unused -> new LinkedHashMap<>());
      String id = "version-" + (history.size() + 1);
      E2Archive.CatalogObject value = new E2Archive.CatalogObject(body, id, "\"" + id + "\"");
      history.put(id, value);
      return value;
    }

    @Override
    public List<String> previousCatalogVersions(String key) {
      List<String> versions =
          new ArrayList<>(objects.getOrDefault(key, new LinkedHashMap<>()).keySet());
      java.util.Collections.reverse(versions);
      return versions;
    }

    @Override
    public E2Archive.CatalogObject readCatalog(String key, String version) throws Exception {
      if (key.equals(denied)) throw new IOException("Synthetic permission failure");
      if (key.equals(hidden) || !objects.containsKey(key)) return null;
      if (version.isEmpty()) version = previousCatalogVersions(key).get(0);
      E2Archive.CatalogObject value = objects.get(key).get(version);
      if (value != null && key.equals(corrupt))
        return new E2Archive.CatalogObject(new byte[] {'?'}, value.version(), value.etag());
      return value;
    }

    @Override
    public E2Archive.CatalogObject writeCatalog(
        String key, byte[] body, E2Archive.CatalogObject expected) throws Exception {
      if (!key.equals(INDEX) && (failPart || body.length > E2RecoveryCatalog.PART_BYTES))
        throw new IOException("Synthetic rejected part");
      E2Archive.CatalogObject current = readCatalog(key, "");
      if (expected == null
          ? current != null
          : current == null || !current.etag().equals(expected.etag()))
        throw new IOException("Synthetic precondition failure");
      writes++;
      return seed(key, body);
    }

    @Override
    public void verifyVersion(JSONObject row) throws Exception {
      originals.add(row.getString("version"));
    }
  }

  static JSONObject row(int i, String name, String version) throws Exception {
    return new JSONObject()
        .put("key", String.format(Locale.ROOT, "%032x", i))
        .put("sha", String.format(Locale.ROOT, "%064x", i))
        .put("name", name)
        .put("size", i + 1)
        .put("bucket", BUCKET)
        .put("provider", "idrive-e2")
        .put("state", "verified")
        .put("version", version);
  }

  private static byte[] legacy(JSONObject... rows) throws Exception {
    return envelope(
        new JSONObject()
            .put("schema", 1)
            .put("created", 1234)
            .put("bucket", BUCKET)
            .put("count", rows.length)
            .put("photos", new JSONArray(Arrays.asList(rows))));
  }

  private static byte[] envelope(JSONObject doc) throws Exception {
    String payload = doc.toString();
    return new JSONObject()
        .put("payload", payload)
        .put("sha256", E2Archive.sha256(payload.getBytes(StandardCharsets.UTF_8)))
        .toString()
        .getBytes(StandardCharsets.UTF_8);
  }

  private static String partKey(E2RecoveryCatalog.Snapshot snapshot, int index) throws Exception {
    JSONObject indexDoc =
        new JSONObject(new String(snapshot.index().body(), StandardCharsets.UTF_8));
    JSONArray parts = new JSONObject(indexDoc.getString("payload")).getJSONArray("parts");
    return "loupe/catalog/parts/" + parts.getJSONObject(index).getString("sha256") + ".json";
  }

  private static void check(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }

  private interface Action {
    void run() throws Exception;
  }

  private static void rejected(Action action) throws Exception {
    try {
      action.run();
    } catch (IOException expected) {
      return;
    }
    throw new AssertionError("Expected operation to fail closed");
  }

  static String run() throws Exception {
    return exercise(null);
  }

  static String run(Context context) throws Exception {
    return exercise(context);
  }

  /** Only the small versioned roots and the part locations stay on the Java heap. */
  private static final class ScaleBucket extends Bucket implements AutoCloseable {
    private final Map<String, Path> parts = new HashMap<>();
    private final Path directory;
    long bytes;

    ScaleBucket(Context context) throws IOException {
      directory = Files.createTempDirectory(context.getCacheDir().toPath(), "catalog-scale-");
    }

    @Override
    public E2Archive.CatalogObject readCatalog(String key, String version) throws Exception {
      Path file = parts.get(key);
      if (file == null) return super.readCatalog(key, version);
      if (!version.isEmpty() && !"version-1".equals(version)) return null;
      byte[] body = key.equals(corrupt) ? new byte[] {'?'} : Files.readAllBytes(file);
      return new E2Archive.CatalogObject(body, "version-1", "\"version-1\"");
    }

    @Override
    public E2Archive.CatalogObject writeCatalog(
        String key, byte[] body, E2Archive.CatalogObject expected) throws Exception {
      if (key.equals(INDEX)) {
        var root = super.writeCatalog(key, body, expected);
        bytes += body.length;
        return root;
      }
      if (expected != null || parts.containsKey(key) || body.length > E2RecoveryCatalog.PART_BYTES)
        throw new IOException("Unexpected scale part replacement or oversize body");
      Path file = directory.resolve(Integer.toString(parts.size()));
      parts.put(key, file);
      Files.write(file, body);
      bytes += body.length;
      writes++;
      return readCatalog(key, "version-1");
    }

    @Override
    public void close() throws IOException {
      for (Path file : parts.values()) Files.deleteIfExists(file);
      Files.delete(directory);
    }
  }

  private static List<JSONObject> scaleRows(int start, int count) {
    List<JSONObject> rows =
        new AbstractList<>() {
          @Override
          public JSONObject get(int offset) {
            int index = start + offset;
            try {
              return row(
                  index,
                  "scale-" + index + (index % 2 == 0 ? ".ORF" : ".MP4"),
                  "scale-version-" + index);
            } catch (Exception failure) {
              throw new IllegalStateException(failure);
            }
          }

          @Override
          public int size() {
            return count;
          }
        };
    return rows;
  }

  private static List<?> publishScalePrefix(ScaleBucket bucket, int count) throws Exception {
    var prefix = E2RecoveryCatalog.publish(bucket, BUCKET, scaleRows(0, count));
    check(
        prefix.records().size() == count && prefix.parts().size() == 512,
        "Scale fixture must fill the former catalog limit exactly");
    return prefix.parts();
  }

  private static String extendScale(ScaleBucket bucket, List<?> prefix, int start, int count)
      throws Exception {
    int before = bucket.writes;
    var extended = E2RecoveryCatalog.publish(bucket, BUCKET, scaleRows(start, count - start));
    check(extended.records().size() == count, "Scale append count mismatch");
    check(
        extended.parts().subList(0, prefix.size()).equals(prefix)
            && bucket.writes - before == extended.parts().size() - prefix.size() + 1,
        "Scale append must preserve every pinned prefix part and write only new parts and one root");
    return partKey(extended, extended.parts().size() - 1);
  }

  private static void checkScaleNoOp(ScaleBucket bucket, int count) throws Exception {
    int before = bucket.writes;
    var unchanged = E2RecoveryCatalog.publish(bucket, BUCKET, scaleRows(count - 1, 1));
    check(
        unchanged.records().size() == count && bucket.writes == before,
        "Replaying the last receipt must not create another generation");
  }

  private static void checkScaleLoad(E2RecoveryCatalog receiver, ScaleBucket bucket, int count)
      throws Exception {
    var loaded = receiver.load(bucket, BUCKET, List.of());
    check(
        loaded != null && !loaded.previous() && loaded.records().size() == count,
        "Scale load did not return the complete latest generation");
  }

  /** Opt-in Android test, separate from the fast host and regular instrumentation suite. */
  static String runScale(Context context) throws Exception {
    if (context == null) throw new IllegalArgumentException("Scale check requires Android context");
    final int formerLimit = 131_072;
    final int count = 161_001;
    Runtime runtime = Runtime.getRuntime();
    long start = SystemClock.elapsedRealtime();
    long beforeMemory = usedMemory(runtime);
    String database = "e2-catalog-scale-" + UUID.randomUUID() + ".db";
    long afterFreshLoad;
    long loadMemory;
    long afterCorruptTailCheck;
    long afterReopen;
    long filenameSearchMs;
    try (ScaleBucket bucket = new ScaleBucket(context)) {
      List<?> prefix = publishScalePrefix(bucket, formerLimit);
      long afterPrefix = SystemClock.elapsedRealtime();
      String tail = extendScale(bucket, prefix, formerLimit, count);
      long afterPublish = SystemClock.elapsedRealtime();
      long publishMemory = usedMemory(runtime);
      checkScaleNoOp(bucket, count);
      long afterNoOp = SystemClock.elapsedRealtime();
      long afterWarmLoad;
      try (E2RecoveryCatalog receiver = new E2RecoveryCatalog(context, database)) {
        checkScaleLoad(receiver, bucket, count);
        afterFreshLoad = SystemClock.elapsedRealtime();
        loadMemory = usedMemory(runtime);
        checkScaleLoad(receiver, bucket, count);
        afterWarmLoad = SystemClock.elapsedRealtime();
        bucket.corrupt = tail;
        rejected(() -> receiver.load(bucket, BUCKET, List.of()));
        E2RecoveryCatalog.Snapshot preserved = receiver.cached(BUCKET);
        check(
            preserved != null && preserved.records().size() == count,
            "Corrupt catalog tail replaced the complete cached generation");
        afterCorruptTailCheck = SystemClock.elapsedRealtime();
      }
      long reopenStart = SystemClock.elapsedRealtime();
      try (E2RecoveryCatalog reopened = new E2RecoveryCatalog(context, database)) {
        E2RecoveryCatalog.Snapshot cached = reopened.cached(BUCKET);
        check(
            cached != null && cached.records().size() == count,
            "Scale cache reopen count mismatch");
        JSONObject first = cached.records().get(String.format(Locale.ROOT, "%032x", 0));
        String lastKey = String.format(Locale.ROOT, "%032x", count - 1);
        JSONObject last = cached.records().get(lastKey);
        JSONObject lastVideo = cached.records().get(String.format(Locale.ROOT, "%032x", count - 2));
        check(
            first != null
                && "scale-0.ORF".equals(first.getString("name"))
                && "image/x-olympus-orf".equals(first.getString("mime")),
            "Scale reopen lost first RAW row");
        check(
            last != null
                && "scale-161000.ORF".equals(last.getString("name"))
                && "image/x-olympus-orf".equals(last.getString("mime")),
            "Scale reopen lost last RAW row");
        check(
            lastVideo != null && "video/mp4".equals(lastVideo.getString("mime")),
            "Scale reopen lost video row");
        afterReopen = SystemClock.elapsedRealtime();

        E2RecoveryCatalog.SavedRows order = cached.records().sorted();
        long searchStart = SystemClock.elapsedRealtime();
        E2RecoveryCatalog.SavedRows matches = order.matchingFilename("ＳＣＡＬＥ-１６１０００.orf");
        filenameSearchMs = SystemClock.elapsedRealtime() - searchStart;
        check(matches.size() == 1, "Scale filename search did not return exactly one row");
        JSONObject match = matches.get(0);
        check(
            lastKey.equals(match.getString("key"))
                && "scale-version-161000".equals(match.getString("version"))
                && "image/x-olympus-orf".equals(match.getString("mime")),
            "Scale filename search did not preserve the last RAW row's restore identity");
      }
      long finishedMemory = usedMemory(runtime);
      return "PASS e2 catalog scale: "
          + count
          + " RAW/video rows, publish="
          + (afterPublish - start)
          + "ms, prefix="
          + (afterPrefix - start)
          + "ms, append="
          + (afterPublish - afterPrefix)
          + "ms, noOp="
          + (afterNoOp - afterPublish)
          + "ms, freshLoad="
          + (afterFreshLoad - afterNoOp)
          + "ms, warmLoad="
          + (afterWarmLoad - afterFreshLoad)
          + "ms, corrupt-tail-check="
          + (afterCorruptTailCheck - afterWarmLoad)
          + "ms, reopen="
          + (afterReopen - reopenStart)
          + "ms, filenameSearch="
          + filenameSearchMs
          + "ms; written bytes="
          + bucket.bytes
          + "; used-heap samples before/publish/load/finish="
          + beforeMemory
          + "/"
          + publishMemory
          + "/"
          + loadMemory
          + "/"
          + finishedMemory
          + " bytes";
    } finally {
      context.deleteDatabase(database);
    }
  }

  private static long usedMemory(Runtime runtime) {
    return runtime.totalMemory() - runtime.freeMemory();
  }

  private static void checkFilenameSearch() throws Exception {
    E2RecoveryCatalog.Rows rows = new E2RecoveryCatalog.Rows(BUCKET);
    JSONObject first = row(11, "Cafe\u0301-Ａ１２.ORF", "raw-version");
    JSONObject second = row(12, "Cafe\u0301-Ａ１２.ORF", "second-raw-version");
    rows.add(row(10, "another.JPG", "jpeg-version"));
    rows.add(first);
    rows.add(second);
    E2RecoveryCatalog.SavedRows order = rows.sorted();
    E2RecoveryCatalog.SavedRows found = order.matchingFilename("  CAFÉ-a12.orf  ");
    check(found.size() == 2, "Filename search missed case, canonical or width equivalents");
    check(
        found.get(0).getString("key").equals(first.getString("key"))
            && found.get(1).getString("key").equals(second.getString("key"))
            && found.get(1).getString("version").equals(second.getString("version"))
            && found.get(1).getString("name").equals(second.getString("name")),
        "Search changed the order or restore identity of rows with the same name");
    check(order.matchingFilename("A12").size() == 2, "Search did not match a filename substring");
    check(order.matchingFilename("　 ").size() == 3, "A blank query omitted saved rows");
    check(order.matchingFilename("raw-version").isEmpty(), "Search matched non-filename metadata");
  }

  private static void checkFragmentedIndex() throws Exception {
    Bucket bucket = new Bucket();
    JSONArray refs = new JSONArray();
    var prefix = new ArrayList<JSONObject>();
    for (int i = 1; i <= 256; i++) prefix.add(row(i, "prefix.jpg", "a"));
    var current = E2RecoveryCatalog.publish(bucket, BUCKET, prefix);
    String pinnedKey = partKey(current, 0);
    var first = bucket.readCatalog(pinnedKey, "");
    refs.put(
        new JSONObject()
            .put("sha256", E2Archive.sha256(first.body()))
            .put("version", first.version())
            .put("count", 256));
    bucket.seed(pinnedKey, new byte[] {'?'});
    int initialCount = 256 + E2RecoveryCatalog.MAX_PARTS - 1;
    for (int i = 257; i <= initialCount; i++) {
      byte[] body =
          new JSONArray().put(row(i, "short.jpg", "a")).toString().getBytes(StandardCharsets.UTF_8);
      String sha = E2Archive.sha256(body);
      String version = bucket.seed("loupe/catalog/parts/" + sha + ".json", body).version();
      refs.put(new JSONObject().put("sha256", sha).put("version", version).put("count", 1));
    }
    bucket.seed(
        INDEX,
        envelope(
            new JSONObject()
                .put("schema", 2)
                .put("created", 1234)
                .put("bucket", BUCKET)
                .put("count", initialCount)
                .put("parts", refs)));
    var added = new ArrayList<JSONObject>();
    for (int i = initialCount + 1; i <= initialCount + 255; i++)
      added.add(row(i, "写".repeat(250) + ".jpg", "v".repeat(512)));
    E2RecoveryCatalog.Snapshot published = E2RecoveryCatalog.publish(bucket, BUCKET, added);
    E2RecoveryCatalog.confirmLatest(bucket, published);
    var loaded = E2RecoveryCatalog.latest(bucket, BUCKET);
    check(
        loaded.records().size() == initialCount + added.size()
            && pinnedKey.equals(partKey(loaded, 0))
            && loaded.records().containsKey(added.get(254).getString("key"))
            && loaded.parts().size() < 10,
        "Long names prevented a compact lossless repack");
  }

  private static void checkMigrationParts() throws Exception {
    Bucket bucket = new Bucket();
    JSONObject first = row(1, "first.ORF", "original-1");
    JSONObject second = row(2, "second.jpg", "original-2");
    JSONObject third = row(3, "third.MOV", "original-3");
    // Migration writes independent boundaries and omits derived fields such as MIME.
    JSONArray refs = new JSONArray();
    for (JSONArray rows :
        List.of(new JSONArray().put(first).put(second), new JSONArray().put(third))) {
      byte[] body = rows.toString(2).getBytes(StandardCharsets.UTF_8);
      String sha = E2Archive.sha256(body);
      String key = "loupe/catalog/parts/" + sha + ".json";
      String version = bucket.seed(key, body).version();
      bucket.seed(key, new byte[] {'?'});
      refs.put(
          new JSONObject().put("sha256", sha).put("version", version).put("count", rows.length()));
    }
    bucket.seed(
        INDEX,
        envelope(
            new JSONObject()
                .put("schema", 2)
                .put("created", 1234)
                .put("bucket", BUCKET)
                .put("count", 3)
                .put("parts", refs)));
    E2RecoveryCatalog.Snapshot original =
        E2RecoveryCatalog.publish(bucket, BUCKET, List.of(first, second, third));
    check(bucket.writes == 0, "Identical migration rows were rewritten");
    JSONObject extra = row(4, "fourth.dng", "original-4");
    E2RecoveryCatalog.Snapshot appended = E2RecoveryCatalog.publish(bucket, BUCKET, List.of(extra));
    check(
        bucket.writes == 2
            && partKey(original, 0).equals(partKey(appended, 0))
            && appended.parts().size() == 2,
        "Appending did not reuse the migration prefix and pack the short tail");
    E2RecoveryCatalog.confirmLatest(bucket, appended);
    first.put("taken", 12345);
    E2RecoveryCatalog.Snapshot changed = E2RecoveryCatalog.publish(bucket, BUCKET, List.of(first));
    check(
        bucket.writes == 4 && partKey(appended, 1).equals(partKey(changed, 1)),
        "A metadata change rewrote an unrelated part");
    E2RecoveryCatalog.Snapshot loaded = E2RecoveryCatalog.latest(bucket, BUCKET);
    check(
        loaded.records().get(first.getString("key")).getLong("taken") == 12345
            && loaded.records().size() == 4
            && loaded.records().containsKey(extra.getString("key")),
        "Changed or appended migration rows were lost");
  }

  private static String exercise(Context context) throws Exception {
    checkFilenameSearch();
    checkMigrationParts();
    checkFragmentedIndex();
    E2RecoveryCatalog.Rows wrongBucket = new E2RecoveryCatalog.Rows(BUCKET);
    wrongBucket.add(row(998, "bucket.jpg", "version-a"));
    Bucket isolated = new Bucket();
    rejected(() -> E2RecoveryCatalog.publish(isolated, "different-bucket", wrongBucket));
    check(isolated.writes == 0, "A mismatched bucket was written");
    if (context != null) checkLocalReceipts(context);
    long largeSize = E2Archive.LIMIT + 1024L * 1024;
    JSONObject large = row(1, "large.MP4", "large-version").put("size", largeSize);
    Bucket largeLegacy = new Bucket();
    largeLegacy.seed(LEGACY, legacy(large));
    rejected(() -> E2RecoveryCatalog.remote(largeLegacy, BUCKET));
    Bucket largeModern = new Bucket();
    E2RecoveryCatalog.publish(largeModern, BUCKET, List.of(large));
    JSONObject restoredLarge =
        E2RecoveryCatalog.remote(largeModern, BUCKET).records().get(large.getString("key"));
    check(
        largeSize == restoredLarge.getLong("size")
            && "video/mp4".equals(restoredLarge.getString("mime")),
        "New catalog omitted the large video");
    Bucket bucket = new Bucket();
    JSONObject original = row(0, "original.ORF", "original-v1");
    byte[] v1 = legacy(original);
    bucket.seed(LEGACY, v1);
    check(
        E2RecoveryCatalog.remote(bucket, BUCKET).records().size() == 1,
        "Unreadable legacy catalog");
    List<JSONObject> rows = new ArrayList<>();
    rows.add(row(0, "original.ORF", "replayed-v2"));
    for (int i = 1; i <= 2500; i++)
      rows.add(row(i, "sample-" + i + (i % 2 == 0 ? ".MOV" : ".jpg"), "media-version"));
    E2RecoveryCatalog.Snapshot first = E2RecoveryCatalog.publish(bucket, BUCKET, rows);
    check(first.records().size() == 2501 && first.parts().size() > 1, "Not all rows migrated");
    check(
        bucket.originals.contains("original-v1")
            && first
                .records()
                .get(original.getString("key"))
                .getString("version")
                .equals("original-v1"),
        "Legacy replay lost the published version");
    check(
        "video/quicktime"
            .equals(first.records().get(rows.get(2).getString("key")).getString("mime")),
        "Video MIME lost");
    check(Arrays.equals(v1, bucket.readCatalog(LEGACY, "").body()), "Overwrote v1");
    int writes = bucket.writes;
    E2RecoveryCatalog.publish(bucket, BUCKET, rows);
    check(bucket.writes == writes, "Identical catalog issued PUTs");
    JSONObject late = row(3000, "late.dng", "after-migration");
    bucket.seed(LEGACY, legacy(row(0, "original.ORF", "legacy-replay"), late));
    E2RecoveryCatalog.Snapshot beforePublish;
    if (context == null) {
      beforePublish = E2RecoveryCatalog.remote(bucket, BUCKET);
    } else {
      String database = "e2-readonly-receiver-" + UUID.randomUUID() + ".db";
      try {
        try (E2RecoveryCatalog receiver = new E2RecoveryCatalog(context, database)) {
          receiver.load(bucket, BUCKET, List.of());
        }
        try (E2RecoveryCatalog receiver = new E2RecoveryCatalog(context, database)) {
          beforePublish = receiver.cached(BUCKET);
        }
      } finally {
        context.deleteDatabase(database);
      }
    }
    check(
        beforePublish.records().size() == 2502
            && "after-migration"
                .equals(beforePublish.records().get(late.getString("key")).getString("version"))
            && "original-v1"
                .equals(beforePublish.records().get(original.getString("key")).getString("version"))
            && !beforePublish.previous()
            && bucket.writes == writes,
        "Read-only import lost a late v1 update");
    bucket.seed(LEGACY, legacy(row(0, "other-content.jpg", "legacy-replay"), late));
    rejected(() -> E2RecoveryCatalog.remote(bucket, BUCKET));
    check(bucket.writes == writes, "Conflicting read-only import issued PUTs");
    bucket.seed(LEGACY, legacy(original, late));
    rows.add(row(3100, "v2-only.jpg", "v2-only-version"));
    E2RecoveryCatalog.Snapshot second = E2RecoveryCatalog.publish(bucket, BUCKET, rows);
    check(
        second.records().size() == 2503 && second.records().containsKey(late.getString("key")),
        "Lost a late v1 update");
    check(bucket.writes == writes + 2, "Unmodified parts were rewritten");
    E2RecoveryCatalog.confirmLatest(bucket, second);
    rejected(() -> E2RecoveryCatalog.confirmLatest(bucket, first));
    writes = bucket.writes;
    check(
        E2RecoveryCatalog.latest(bucket, BUCKET).records().size() == 2503,
        "Strict roundtrip failed");
    var manual = E2RecoveryCatalog.latestForSpace(bucket, BUCKET, () -> false);
    check(manual.records().size() == 2503, "Manual review dropped records");
    E2RecoveryCatalog.confirmLatestForSpace(bucket, manual, () -> false);
    rejected(() -> E2RecoveryCatalog.confirmLatestForSpace(bucket, first, () -> false));
    rejected(() -> E2RecoveryCatalog.latestForSpace(bucket, BUCKET, () -> true));
    String tail = partKey(second, second.parts().size() - 1);
    bucket.corrupt = tail;
    rejected(() -> E2RecoveryCatalog.latestForSpace(bucket, BUCKET, () -> false));
    rejected(() -> E2RecoveryCatalog.confirmLatestForSpace(bucket, manual, () -> false));
    rejected(() -> E2RecoveryCatalog.confirmLatest(bucket, second));
    check(E2RecoveryCatalog.remote(bucket, BUCKET).previous(), "Corrupt latest part accepted");
    rejected(() -> E2RecoveryCatalog.latest(bucket, BUCKET));
    bucket.corrupt = "";
    bucket.hidden = tail;
    rejected(() -> E2RecoveryCatalog.confirmLatestForSpace(bucket, manual, () -> false));
    rejected(() -> E2RecoveryCatalog.confirmLatest(bucket, second));
    E2RecoveryCatalog.Snapshot fallback = E2RecoveryCatalog.remote(bucket, BUCKET);
    check(fallback.previous() && fallback.records().size() == 2502, "Wrong previous generation");
    rejected(() -> E2RecoveryCatalog.publish(bucket, BUCKET, rows));
    bucket.hidden = "";
    bucket.denied = tail;
    rejected(() -> E2RecoveryCatalog.remote(bucket, BUCKET));
    bucket.denied = "";
    check(bucket.writes == writes, "Recovery or unverifiable publication issued PUTs");
    rows.add(row(0, "different.jpg", "version-x"));
    rejected(() -> E2RecoveryCatalog.publish(bucket, BUCKET, rows));
    rows.remove(rows.size() - 1);
    rows.add(row(3200, "new.webm", "new-original"));
    bucket.failPart = true;
    rejected(() -> E2RecoveryCatalog.publish(bucket, BUCKET, rows));
    check(
        bucket.readCatalog(INDEX, "").version().equals(second.index().version()),
        "Published partial generation");
    if (context != null) cache(context, bucket, original, v1, tail);
    String cache = context == null ? "" : ", SQLite v1 migration and atomic preservation";
    return "PASS e2 catalog: v1 replay, 2503 rows, multipart publish/read, prior generation, fail-closed writes"
        + cache;
  }

  private static void checkLocalReceipts(Context context) throws Exception {
    String database = "e2-receipts-scale-" + UUID.randomUUID() + ".db";
    try (ArchiveStore store = new ArchiveStore(context, database)) {
      SQLiteDatabase db = store.getWritableDatabase();
      // A state-filtered read must never parse the unrelated payloads.
      db.execSQL(
          "WITH RECURSIVE ids(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM ids WHERE n<70000)"
              + " INSERT INTO photos SELECT 'unrelated-' || n, 'verified', 'invalid-json' FROM ids");
      JSONObject old = row(0, "historical.jpg", "version-old").put("taken", -1);
      store.put(old, "released");
      List<JSONObject> selected = store.inStates("released", "releasing");
      check(
          selected.size() == 1 && "historical.jpg".equals(selected.get(0).getString("name")),
          "State query opened unrelated receipts");
      check(
          store.inStates("releasing").isEmpty(), "Picked archive rows without a pending deletion");
      db.delete("photos", "state=?", new String[] {"verified"});
      E2RecoveryCatalog.Rows local = E2Photos.localSaved(store, BUCKET);
      check(
          local.size() == 1 && local.sorted().get(0).getLong("taken") == 0,
          "A verified historical local original was omitted");
    } finally {
      context.deleteDatabase(database);
    }
  }

  private static void cache(
      Context context, Bucket bucket, JSONObject original, byte[] v1, String tail)
      throws Exception {
    String name = "e2-catalog-test-" + UUID.randomUUID() + ".db";
    try {
      try (SQLiteDatabase db = context.openOrCreateDatabase(name, 0, null)) {
        db.execSQL("CREATE TABLE snapshots (bucket TEXT PRIMARY KEY, body BLOB NOT NULL)");
        ContentValues values = new ContentValues();
        values.put("bucket", BUCKET);
        values.put("body", v1);
        db.insertOrThrow("snapshots", null, values);
        db.setVersion(1);
      }
      try (E2RecoveryCatalog db = new E2RecoveryCatalog(context, name)) {
        check(
            db.cached(BUCKET).records().containsKey(original.getString("key")),
            "Lost v1 cache during schema migration");
        db.load(bucket, BUCKET, List.of());
      }
      try (E2RecoveryCatalog db = new E2RecoveryCatalog(context, name)) {
        check(db.cached(BUCKET).records().size() == 2503, "Large cache roundtrip failed");
        bucket.hidden = tail;
        rejected(() -> db.load(bucket, BUCKET, List.of()));
        check(db.cached(BUCKET).records().size() == 2503, "Partial import replaced complete cache");
        bucket.hidden = "";
        db.getWritableDatabase()
            .execSQL(
                "CREATE TRIGGER fail_mid_import BEFORE INSERT ON catalog_rows"
                    + " WHEN NEW.ordinal=100 BEGIN SELECT RAISE(ABORT, 'synthetic storage failure'); END");
        try {
          db.load(bucket, BUCKET, List.of());
          throw new AssertionError("Expected synthetic SQLite failure");
        } catch (android.database.sqlite.SQLiteException expected) {
          check(
              db.cached(BUCKET).records().size() == 2503,
              "SQLite rollback lost the previous cache");
        }
      }
    } finally {
      context.deleteDatabase(name);
    }
  }
}
