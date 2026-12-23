package jp.nano.rawgallery.scrollmeasure.sentinel;

import static jp.nano.rawgallery.scrollmeasure.sentinel.ForeignSentinelTransitions.require;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.UserHandle;
import android.provider.MediaStore;
import android.system.Os;
import android.system.OsConstants;
import android.util.AtomicFile;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Set;
import java.util.zip.ZipFile;
import org.json.JSONObject;

/** The synthetic sentinel is written by the test package's own instrumented process. */
public final class ForeignMediaSentinel extends Instrumentation {
  private static final String APP = "jp.nano.rawgallery.scrollmeasure";
  private static final String TEST = APP + ".test";
  private static final String SOURCE = "7cc3868a14fe966469dcf1413b12d2046eabb8c0";
  private static final String TREE = "28064d50690f30d568d1879069657f8480485646";
  private static final String CERT =
      "fbd379f053574ef5f497e524b7828e4c388e88c14968acc11b8b39363167b678";
  private static final String ASSET = "assets/scroll-preflight-source.json";
  private static final String PRIMARY = MediaStore.VOLUME_EXTERNAL_PRIMARY;
  private static final Uri IMAGES = MediaStore.Images.Media.getContentUri(PRIMARY);
  private static final Uri FILES = MediaStore.Files.getContentUri(PRIMARY);
  private static final String[] ID = {MediaStore.MediaColumns._ID};
  private static final String[] ROW = {
    MediaStore.MediaColumns._ID,
    MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
    MediaStore.MediaColumns.RELATIVE_PATH,
    MediaStore.MediaColumns.DISPLAY_NAME,
    MediaStore.MediaColumns.SIZE,
    MediaStore.MediaColumns.VOLUME_NAME,
    MediaStore.MediaColumns.MIME_TYPE,
    MediaStore.MediaColumns.IS_PENDING,
    MediaStore.MediaColumns.IS_TRASHED
  };
  private static final String NAME = "Foreign-Sentinel.jpg";
  private static final int LEDGER_LIMIT = 4096;
  private String mode;
  private String session;
  private String profileTree;

  @Override
  public void onCreate(Bundle arguments) {
    super.onCreate(arguments);
    if (arguments != null && arguments.size() == 3) {
      mode = arguments.getString("mode");
      session = arguments.getString("session");
      profileTree = arguments.getString("profileTree");
    }
    start();
  }

  @Override
  public void onStart() {
    try {
      require(
          mode != null
              && session != null
              && session.matches("[a-f0-9]{16}")
              && profileTree != null
              && profileTree.matches("[a-f0-9]{40}"),
          "invalid-sentinel-arguments");
      Context context = getTargetContext();
      checkIsolation(context);
      switch (mode) {
        case "guard" -> respond(true, "PASS sentinel guard owner=test distinct_app_uid=verified");
        case "seed" -> {
          new Fixture(context, session).seed();
          respond(true, "PASS sentinel seed published=1");
        }
        case "verify" -> {
          new Fixture(context, session).verify();
          respond(true, "PASS sentinel verify published=1 bytes=equal");
        }
        case "cleanup" -> {
          new Fixture(context, session).cleanup();
          respond(true, "PASS sentinel cleanup files=absent ledger=retained");
        }
        default -> respond(false, "FAIL sentinel reason=unknown-mode");
      }
    } catch (Exception | AssertionError failure) {
      String reason =
          failure instanceof ForeignSentinelTransitions.Failure
              ? failure.getMessage()
              : "sentinel-operation-unavailable";
      respond(false, "FAIL sentinel reason=" + reason);
    }
  }

  private void checkIsolation(Context context) throws Exception {
    require(
        Build.VERSION.SDK_INT == 35
            && ("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE)),
        "dedicated-api35-emulator-required");
    require(
        TEST.equals(context.getPackageName()) && TEST.equals(getContext().getPackageName()),
        "sentinel-package-mismatch");
    var target = context.getApplicationInfo();
    var attribution = context.getAttributionSource();
    var data = context.getDataDir().getCanonicalFile();
    require(
        target.uid == Process.myUid()
            && getContext().getApplicationInfo().uid == target.uid
            && attribution.getUid() == target.uid
            && TEST.equals(attribution.getPackageName())
            && TEST.equals(data.getName())
            && data.equals(new File(target.dataDir).getCanonicalFile()),
        "sentinel-uid-or-attribution-mismatch");

    PackageManager manager = context.getPackageManager();
    var flags =
        PackageManager.PackageInfoFlags.of(
            PackageManager.GET_PERMISSIONS | PackageManager.GET_SIGNING_CERTIFICATES);
    PackageInfo own = manager.getPackageInfo(TEST, flags);
    PackageInfo app;
    try {
      app = manager.getPackageInfo(APP, flags);
    } catch (PackageManager.NameNotFoundException unavailable) {
      throw new ForeignSentinelTransitions.Failure("sentinel-peer-unavailable");
    }
    require(
        own.applicationInfo.uid == target.uid
            && app.applicationInfo.uid != target.uid
            && UserHandle.getUserHandleForUid(app.applicationInfo.uid)
                .equals(UserHandle.getUserHandleForUid(target.uid)),
        "sentinel-peer-uid-mismatch");
    require(
        (own.applicationInfo.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0
            && (app.applicationInfo.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0
            && manager.checkSignatures(TEST, APP) == PackageManager.SIGNATURE_MATCH
            && validSigner(own)
            && validSigner(app),
        "sentinel-signature-mismatch");
    require(
        requested(own).isEmpty()
            && requested(app)
                .equals(
                    Set.of(
                        "android.permission.RECEIVE_BOOT_COMPLETED",
                        APP + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")),
        "sentinel-permissions-mismatch");
    var resolver = context.getContentResolver();
    require(
        !Environment.isExternalStorageManager()
            && !MediaStore.canManageMedia(context)
            && resolver.getPersistedUriPermissions().isEmpty()
            && resolver.getOutgoingPersistedUriPermissions().isEmpty(),
        "sentinel-unexpected-grants");
    checkSource(app.applicationInfo, "app");
    checkSource(own.applicationInfo, "test");
  }

  private static Set<String> requested(PackageInfo app) {
    return app.requestedPermissions == null ? Set.of() : Set.of(app.requestedPermissions);
  }

  private static boolean validSigner(PackageInfo app) throws Exception {
    var signers = app.signingInfo == null ? null : app.signingInfo.getApkContentsSigners();
    return signers != null && signers.length == 1 && CERT.equals(hash(signers[0].toByteArray()));
  }

  private void checkSource(ApplicationInfo info, String role) throws Exception {
    try (var apk = new ZipFile(info.sourceDir)) {
      var matches = apk.stream().filter(entry -> ASSET.equals(entry.getName())).toList();
      require(matches.size() == 1, "sentinel-source-asset-count");
      try (var input = apk.getInputStream(matches.get(0))) {
        byte[] bytes = input.readNBytes(257);
        require(bytes.length > 0 && bytes.length <= 256, "sentinel-source-asset-size");
        var asset = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        require(
            asset.length() == 5
                && "owned-scroll-preflight".equals(asset.opt("profile"))
                && profileTree.equals(asset.opt("profile_tree"))
                && SOURCE.equals(asset.opt("source"))
                && TREE.equals(asset.opt("tree"))
                && role.equals(asset.opt("role")),
            "sentinel-source-mismatch");
      }
    }
  }

  private static final class Fixture {
    private final ContentResolver resolver;
    private final AtomicFile ledger;
    private final String nonce;
    private final String path;
    private final byte[] jpeg;
    private final String sha;
    private Uri uri;
    private long id;

    Fixture(Context context, String nonce) throws Exception {
      resolver = context.getContentResolver();
      ledger = new AtomicFile(new File(context.getFilesDir(), "foreign-scroll-sentinel.json"));
      this.nonce = nonce;
      path = "Pictures/Loupe319Foreign-" + nonce + "/";
      jpeg = jpeg();
      sha = hash(jpeg);
    }

    void seed() throws Exception {
      File base = ledger.getBaseFile();
      ForeignSentinelTransitions.allowSeed(
          !absent(base) || !writeArtifactsAbsent(), this::findName);
      save(ForeignSentinelTransitions.Phase.PLANNED);
      var values = new ContentValues();
      values.put(MediaStore.MediaColumns.RELATIVE_PATH, path);
      values.put(MediaStore.MediaColumns.DISPLAY_NAME, NAME);
      values.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
      values.put(MediaStore.MediaColumns.IS_PENDING, 1);
      Uri inserted = resolver.insert(IMAGES, values);
      require(inserted != null, "sentinel-insert-uri-unavailable");
      setUri(inserted);
      save(ForeignSentinelTransitions.Phase.PENDING);

      verifyMetadata(true, false);
      try (var descriptor = resolver.openFileDescriptor(uri, "rw")) {
        require(descriptor != null, "sentinel-output-unavailable");
        requireSize(descriptor, 0);
        try (var output = new ParcelFileDescriptor.AutoCloseOutputStream(descriptor)) {
          output.write(jpeg);
          output.flush();
          output.getFD().sync();
        }
      }
      verifyBytes(true);
      var published = new ContentValues();
      published.put(MediaStore.MediaColumns.IS_PENDING, 0);
      require(resolver.update(uri, published, null, null) == 1, "sentinel-publish-count");
      verifyBytes(false);
      save(ForeignSentinelTransitions.Phase.PUBLISHED);
    }

    void verify() throws Exception {
      ForeignSentinelTransitions.requirePublished(load());
      verifyBytes(false);
    }

    void cleanup() throws Exception {
      ForeignSentinelTransitions.remove(
          load(),
          () -> verifyBytes(false),
          () -> save(ForeignSentinelTransitions.Phase.DELETE_INTENT),
          () -> resolver.delete(uri, null, null),
          this::findId,
          () -> save(ForeignSentinelTransitions.Phase.REMOVED));
    }

    private ForeignSentinelTransitions.Presence findName() {
      Bundle arguments = includeHidden();
      arguments.putString(
          ContentResolver.QUERY_ARG_SQL_SELECTION,
          MediaStore.MediaColumns.RELATIVE_PATH
              + "=? AND "
              + MediaStore.MediaColumns.DISPLAY_NAME
              + "=?");
      arguments.putStringArray(
          ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[] {path, NAME});
      return find(FILES, arguments);
    }

    private ForeignSentinelTransitions.Presence findId() {
      return find(ContentUris.withAppendedId(FILES, id), includeHidden());
    }

    private ForeignSentinelTransitions.Presence find(Uri target, Bundle args) {
      try (Cursor cursor = resolver.query(target, ID, args, null)) {
        if (cursor == null) return ForeignSentinelTransitions.Presence.UNAVAILABLE;
        return cursor.moveToFirst()
            ? ForeignSentinelTransitions.Presence.PRESENT
            : ForeignSentinelTransitions.Presence.ABSENT;
      }
    }

    private void verifyMetadata(boolean pending, boolean checkSize) {
      try (Cursor cursor = resolver.query(uri, ROW, includeHidden(), null)) {
        require(cursor != null && cursor.moveToFirst(), "sentinel-row-unavailable");
        require(
            !cursor.isNull(0)
                && cursor.getLong(0) == id
                && TEST.equals(cursor.getString(1))
                && path.equals(cursor.getString(2))
                && NAME.equals(cursor.getString(3))
                && PRIMARY.equals(cursor.getString(5))
                && "image/jpeg".equals(cursor.getString(6))
                && !cursor.isNull(7)
                && cursor.getInt(7) == (pending ? 1 : 0)
                && !cursor.isNull(8)
                && cursor.getInt(8) == 0
                && (!checkSize || (!cursor.isNull(4) && cursor.getLong(4) == jpeg.length))
                && !cursor.moveToNext(),
            "sentinel-row-mismatch");
      }
    }

    private void verifyBytes(boolean pending) throws Exception {
      // While pending, the descriptor witness is authoritative for size.
      verifyMetadata(pending, !pending);
      try (var descriptor = resolver.openFileDescriptor(uri, "r")) {
        require(descriptor != null, "sentinel-content-unavailable");
        requireSize(descriptor, jpeg.length);
        try (var input = new ParcelFileDescriptor.AutoCloseInputStream(descriptor)) {
          require(
              Arrays.equals(jpeg, input.readNBytes(jpeg.length + 1)), "sentinel-content-mismatch");
        }
      }
      verifyMetadata(pending, !pending);
    }

    private void setUri(Uri candidate) {
      long candidateId = ContentUris.parseId(candidate);
      require(
          candidateId > 0 && ContentUris.withAppendedId(IMAGES, candidateId).equals(candidate),
          "sentinel-item-uri-mismatch");
      id = candidateId;
      uri = candidate;
    }

    private ForeignSentinelTransitions.Phase load() throws Exception {
      JSONObject record = new JSONObject(new String(readLedger(), StandardCharsets.UTF_8));
      require(
          record.getInt("version") == 1
              && TEST.equals(record.opt("owner"))
              && nonce.equals(record.opt("session"))
              && path.equals(record.opt("path"))
              && NAME.equals(record.opt("name"))
              && jpeg.length == record.getInt("size")
              && sha.equals(record.opt("sha256")),
          "sentinel-ledger-mismatch");
      var phase = ForeignSentinelTransitions.Phase.valueOf(record.getString("phase"));
      if (phase != ForeignSentinelTransitions.Phase.PLANNED) {
        setUri(Uri.parse(record.getString("uri")));
        require(id == record.getLong("id"), "sentinel-ledger-id-mismatch");
      }
      return phase;
    }

    private boolean writeArtifactsAbsent() {
      File base = ledger.getBaseFile();
      return absent(new File(base + ".new")) && absent(new File(base + ".bak"));
    }

    private byte[] readLedger() throws IOException {
      var file = ledger.getBaseFile().toPath();
      require(writeArtifactsAbsent(), "sentinel-ledger-update-unresolved");
      require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS), "sentinel-ledger-unavailable");
      try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
        byte[] bytes = input.readNBytes(LEDGER_LIMIT + 1);
        require(bytes.length > 0 && bytes.length <= LEDGER_LIMIT, "sentinel-ledger-size");
        return bytes;
      }
    }

    private void save(ForeignSentinelTransitions.Phase phase) throws Exception {
      var record =
          new JSONObject()
              .put("version", 1)
              .put("owner", TEST)
              .put("session", nonce)
              .put("path", path)
              .put("name", NAME)
              .put("size", jpeg.length)
              .put("sha256", sha)
              .put("phase", phase.name());
      if (uri != null) record.put("id", id).put("uri", uri.toString());
      byte[] bytes = record.toString().getBytes(StandardCharsets.UTF_8);
      require(bytes.length <= LEDGER_LIMIT, "sentinel-ledger-size");
      var output = ledger.startWrite();
      try {
        output.write(bytes);
        output.getFD().sync();
        ledger.finishWrite(output);
      } catch (IOException | RuntimeException failure) {
        ledger.failWrite(output);
        throw failure;
      }
      require(Arrays.equals(bytes, readLedger()), "sentinel-ledger-write-unverified");
    }
  }

  private static boolean absent(File file) {
    return Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS);
  }

  private static Bundle includeHidden() {
    var args = new Bundle();
    args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
    args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
    return args;
  }

  private static void requireSize(ParcelFileDescriptor fd, long expected) throws Exception {
    var metadata = Os.fstat(fd.getFileDescriptor());
    require(
        OsConstants.S_ISREG(metadata.st_mode) && metadata.st_size == expected,
        "sentinel-descriptor-size");
  }

  private static byte[] jpeg() {
    Bitmap bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888);
    try {
      bitmap.eraseColor(0xffb1396d);
      var output = new ByteArrayOutputStream();
      require(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output), "sentinel-encoding-failed");
      byte[] result = output.toByteArray();
      require(result.length > 0 && result.length <= 65536, "sentinel-jpeg-size");
      return result;
    } finally {
      bitmap.recycle();
    }
  }

  private static String hash(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private void respond(boolean ok, String message) {
    var result = new Bundle();
    result.putString("stream", message + "\n");
    finish(ok ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
  }
}
