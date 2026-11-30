package jp.nano.rawgallery;

import android.annotation.SuppressLint;
import android.content.*;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import androidx.exifinterface.media.ExifInterface;
import java.io.*;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import jp.nano.rawgallery.camera.CameraImportLegacy;

/** Isolated, same-input EXIF comparison. All image and metadata bytes are synthetic. */
@SuppressLint("ExifInterface") // The platform parser is the comparison oracle, never production.
final class ExifParityChecks {
  private static final int WIDTH = 96, HEIGHT = 64;
  private static final int LEGACY_FALLBACK = 731;
  private static final LocalDateTime CAPTURE = LocalDateTime.of(2020, 1, 2, 3, 4, 5);
  private static final String AUTHORITY = "jp.nano.rawgallery.exif-parity-fixture";
  private static final String MODEL = ExifParityData.MODEL;
  private static final String DATE = ExifParityData.DATE;

  private record Tags(String model, String date, String offset, int orientation) {}

  private static void require(boolean value, String where) {
    if (!value) throw new AssertionError(where);
  }

  static String run(Context target) throws Exception {
    verifyJpegNames();
    File root = Files.createTempDirectory(target.getCacheDir().toPath(), "exif-parity-").toFile();
    try (AutoCloseable cleanup =
        () -> {
          try (var paths = Files.walk(root.toPath())) {
            for (var path :
                paths.sorted(Comparator.reverseOrder()).toArray(java.nio.file.Path[]::new))
              Files.delete(path);
          }
        }) {
      File databaseRoot = root.getCanonicalFile();
      var provider = new Sources();
      var info = new ProviderInfo();
      info.authority = AUTHORITY;
      provider.attachInfo(target, info);
      var resolver = ContentResolver.wrap(provider);
      Context context =
          new ContextWrapper(target) {
            @Override
            public Context getApplicationContext() {
              return this;
            }

            @Override
            public ContentResolver getContentResolver() {
              return resolver;
            }

            @Override
            public File getCacheDir() {
              return root;
            }

            @Override
            public File getFilesDir() {
              return root;
            }

            @Override
            public File getDatabasePath(String name) {
              if (name.isEmpty()
                  || name.indexOf(File.separatorChar) >= 0
                  || name.equals(".")
                  || name.equals("..")) {
                throw new IllegalArgumentException("Expected a fixture database filename");
              }
              File path = new File(databaseRoot, name);
              try {
                if (Files.isSymbolicLink(path.toPath()) || !path.equals(path.getCanonicalFile())) {
                  throw new IllegalArgumentException("Fixture database must stay in its temp root");
                }
              } catch (IOException e) {
                throw new UncheckedIOException(e);
              }
              return path;
            }

            @Override
            public SQLiteDatabase openOrCreateDatabase(
                String name, int mode, SQLiteDatabase.CursorFactory factory) {
              return target.openOrCreateDatabase(getDatabasePath(name).getPath(), mode, factory);
            }

            @Override
            public SQLiteDatabase openOrCreateDatabase(
                String name,
                int mode,
                SQLiteDatabase.CursorFactory factory,
                DatabaseErrorHandler handler) {
              return target.openOrCreateDatabase(
                  getDatabasePath(name).getPath(), mode, factory, handler);
            }

            @Override
            public boolean deleteDatabase(String name) {
              return SQLiteDatabase.deleteDatabase(getDatabasePath(name));
            }
          };
      var repository = new PhotoRepository(context);
      byte[] pixels = image();
      long zoneMillis = CAPTURE.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
      long offsetMillis = CAPTURE.toInstant(ZoneOffset.ofHours(9)).toEpochMilli();

      try (ArchiveStore store = new ArchiveStore(context)) {
        require(
            new File(store.getWritableDatabase().getPath())
                .getCanonicalFile()
                .equals(new File(databaseRoot, "archive.db")),
            "archive database is under the fixture temp root");
        for (int orientation = 1; orientation <= 8; orientation++) {
          verifyJpeg(
              provider,
              root,
              repository,
              store,
              "orientation-" + orientation,
              ExifParityData.jpeg(pixels, orientation, DATE, "+09:00", false),
              new Tags(MODEL, DATE, "+09:00", orientation),
              true,
              offsetMillis,
              zoneMillis / 1000);
        }
        byte[] missing = pixels;
        byte[] malformed = ExifParityData.malformed(pixels);
        for (String name : List.of("missing", "malformed")) {
          byte[] bytes = name.equals("missing") ? missing : malformed;
          Tags expected = platform(new ByteArrayInputStream(bytes));
          require(
              expected.model() == null && expected.date() == null && expected.offset() == null,
              name + " fixture contains no readable metadata");
          verifyJpeg(
              provider, root, repository, store, name, bytes, expected, true, 0, LEGACY_FALLBACK);
        }
        verifyJpeg(
            provider,
            root,
            repository,
            store,
            "invalid-orientation",
            ExifParityData.jpeg(pixels, 9, DATE, "+09:00", false),
            new Tags(MODEL, DATE, "+09:00", 9),
            true,
            offsetMillis,
            zoneMillis / 1000);
        for (String offset : new String[] {null, "not-utc", "+99:99"}) {
          verifyJpeg(
              provider,
              root,
              repository,
              store,
              "offset-" + String.valueOf(offset),
              ExifParityData.jpeg(pixels, 1, DATE, offset, false),
              new Tags(MODEL, DATE, offset, 1),
              true,
              "+99:99".equals(offset) ? 0 : zoneMillis,
              zoneMillis / 1000);
        }
        String invalidDate = "2020:13:02 03:04:05";
        verifyJpeg(
            provider,
            root,
            repository,
            store,
            "invalid-date",
            ExifParityData.jpeg(pixels, 1, invalidDate, "+09:00", false),
            new Tags(MODEL, invalidDate, "+09:00", 1),
            true,
            0,
            LEGACY_FALLBACK);

        byte[] filled = ExifParityData.jpeg(pixels, 6, DATE, "+09:00", true);
        Tags expected = new Tags(MODEL, DATE, "+09:00", 6);
        verifyJpeg(
            provider,
            root,
            repository,
            store,
            "ff-fill",
            filled,
            expected,
            false,
            offsetMillis,
            zoneMillis / 1000);
        String platformFile =
            observePlatformFill(() -> platform(new File(root, "ff-fill.jpg")), expected);
        String platformStream =
            observePlatformFill(() -> platform(new ByteArrayInputStream(filled)), expected);
        verifyShare(
            context, repository, store, provider, root, pixels, offsetMillis, zoneMillis / 1000);
        verifySourceReadScope(context, provider, root, pixels);
        return "PASS EXIF same-input orientation 1-8, fallback, editor, dates, FF fill and owned"
            + " JPEG sharing; source read survives compaction/trim, repair and reclaim after release, handle failure/cancel\n"
            + "api="
            + Build.VERSION.SDK_INT
            + " platform_ff_file="
            + platformFile
            + " platform_ff_stream="
            + platformStream
            + " androidx_ff=complete";
      }
    }
  }

  @FunctionalInterface
  private interface PlatformRead {
    Tags read() throws IOException;
  }

  private static String observePlatformFill(PlatformRead source, Tags expected) {
    try {
      Tags actual = source.read();
      if (actual.equals(expected)) return "complete";
      return actual.model() == null && actual.date() == null && actual.offset() == null
          ? "missing"
          : "different";
    } catch (IOException unreadable) {
      return "read_failed";
    }
  }

  private static void verifyJpeg(
      Sources provider,
      File root,
      PhotoRepository repository,
      ArchiveStore store,
      String name,
      byte[] bytes,
      Tags expected,
      boolean comparePlatform,
      long archiveMillis,
      long legacySeconds)
      throws Exception {
    File file = new File(root, name + ".jpg");
    Files.write(file.toPath(), bytes);
    if (comparePlatform) {
      require(expected.equals(platform(file)), name + " framework File tags");
      require(
          expected.equals(platform(new ByteArrayInputStream(bytes))),
          name + " framework stream tags");
    }
    require(expected.equals(androidx(new ExifInterface(file))), name + " AndroidX File tags");
    require(
        expected.equals(androidx(new ExifInterface(new ByteArrayInputStream(bytes)))),
        name + " AndroidX stream tags");

    var filePhoto = photo(Uri.fromFile(file), file);
    var contentPhoto = photo(provider.add(file), file);
    int orientation = effective(expected.orientation());
    String model = expected.model() == null ? "JPEG" : expected.model();
    var full = repository.fullPreview(filePhoto);
    require(
        full.file.equals(file)
            && full.width == WIDTH
            && full.height == HEIGHT
            && full.model.equals(model)
            && full.orientation == expected.orientation(),
        name + " production File preview");
    verifyBitmap(full, file, orientation, name);
    var stream = repository.sourcePreview(contentPhoto);
    require(
        stream.width == WIDTH
            && stream.height == HEIGHT
            && stream.model.equals(model)
            && stream.orientation == orientation
            && !stream.file.equals(file),
        name + " production content stream preview");

    var archive = store.inspectMetadata(contentPhoto);
    require(
        archive.model.equals(model) && archive.taken == archiveMillis,
        name + " archive model/date");
    var legacy = CameraImportLegacy.metadata(file, LEGACY_FALLBACK);
    String legacyModel =
        expected.model() == null || name.equals("invalid-date") ? "" : expected.model();
    require(
        legacy.getModel().equals(legacyModel) && legacy.getCaptureSeconds() == legacySeconds,
        name + " legacy local-zone seconds and model");
    provider.checkClosed(3);
    verifyEditor(root, bytes, orientation);
    require(Arrays.equals(bytes, Files.readAllBytes(file.toPath())), name + " original unchanged");
  }

  private static Tags platform(File file) throws IOException {
    return platform(new android.media.ExifInterface(file));
  }

  private static Tags platform(InputStream input) throws IOException {
    try (input) {
      return platform(new android.media.ExifInterface(input));
    }
  }

  private static Tags platform(android.media.ExifInterface exif) {
    return new Tags(
        exif.getAttribute(ExifInterface.TAG_MODEL),
        exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
        exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL),
        exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1));
  }

  private static Tags androidx(ExifInterface exif) {
    return new Tags(
        exif.getAttribute(ExifInterface.TAG_MODEL),
        exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
        exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL),
        exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1));
  }

  private static int effective(int orientation) {
    return orientation >= 1 && orientation <= 8 ? orientation : 1;
  }

  private static void verifyEditor(File root, byte[] jpeg, int orientation) throws Exception {
    for (boolean full : new boolean[] {false, true}) {
      File copy = File.createTempFile("editor-", ".jpg", root);
      Files.write(copy.toPath(), jpeg);
      try (var source =
          full ? RawEditSource.forFullResolution(copy) : RawEditSource.fromPrivateCopy(copy)) {
        require(
            source.originalWidth() == (orientation >= 5 ? HEIGHT : WIDTH)
                && source.originalHeight() == (orientation >= 5 ? WIDTH : HEIGHT)
                && (source.pixels == null) == full
                && Arrays.equals(jpeg, Files.readAllBytes(copy.toPath())),
            "main editor orientation metadata and owned bytes");
      }
      require(!copy.exists(), "main editor removes its own copy");
    }
  }

  private static void verifyShare(
      Context context,
      PhotoRepository repository,
      ArchiveStore store,
      Sources provider,
      File root,
      byte[] pixels,
      long archiveMillis,
      long localSeconds)
      throws Exception {
    File raw = new File(root, "embedded-preview.tiff");
    byte[] bytes = ExifParityData.embedded(6, pixels);
    Files.write(raw.toPath(), bytes);
    var photo = photo(provider.add(raw), raw);
    var preview = repository.sourcePreview(photo);
    require(
        preview.orientation == 6
            && Arrays.equals(pixels, Files.readAllBytes(preview.file.toPath())),
        "custom RAW reader extracts the unmodified embedded JPEG");
    var metadata = store.inspectMetadata(photo);
    require(
        metadata.taken == archiveMillis && MODEL.equals(metadata.model),
        "custom RAW archive metadata");
    Tags legacyReference = platform(raw);
    var legacy = CameraImportLegacy.metadata(raw, LEGACY_FALLBACK);
    require(
        legacy.getCaptureSeconds()
                == (DATE.equals(legacyReference.date()) ? localSeconds : LEGACY_FALLBACK)
            && legacy.getModel().equals(Objects.toString(legacyReference.model(), "")),
        "legacy parser parity for synthetic TIFF container");
    long expected = SharePreparation.measureJpeg(context, repository, photo);
    provider.bindPrivateCopy(
        new File(new File(root, "originals"), ArchiveStore.key(photo) + ".tiff"));
    var shared = new SharePreparation(context, repository).prepare(List.of(photo), false);
    require(shared.files.size() == 1 && shared.mimeType.equals("image/jpeg"), "derived JPEG MIME");
    File output = shared.files.get(0);
    require(
        expected == output.length() && shared.jpegSizes.get(ShareCapacity.key(photo)) == expected,
        "derived JPEG capacity and actual size agree");
    require(
        platform(output).orientation() == 6, "independent framework reads the written orientation");
    File plain = new File(root, "pixel-oracle.jpg");
    Files.write(plain.toPath(), pixels);
    verifyBitmap(
        new PhotoRepository.Preview(output, MODEL, WIDTH, HEIGHT, 6), plain, 6, "derived share");
    require(
        Arrays.equals(bytes, Files.readAllBytes(raw.toPath()))
            && Arrays.equals(pixels, Files.readAllBytes(preview.file.toPath())),
        "share writer leaves original and extracted preview untouched");
    provider.checkClosed(4);
  }

  private static void verifySourceReadScope(
      Context context, Sources provider, File root, byte[] pixels) throws Exception {
    var reader = new PhotoRepository(context);
    var generator = new PhotoRepository(context);
    File raw = new File(root, "scope-fixture.tiff");
    byte[] original = ExifParityData.embedded(6, pixels);
    Files.write(raw.toPath(), original);
    var protectedPhoto = photo(provider.add(raw), raw);
    File sources = new File(root, "previews");
    String key = PhotoRepository.previewKey(protectedPhoto);
    File jpeg = new File(sources, key + ".jpg");
    File meta = new File(sources, key + ".json");
    File pressureRaw = new File(root, "scope-pressure.tiff");
    Files.write(pressureRaw.toPath(), original);
    Uri pressureUri = provider.add(pressureRaw);

    var opened = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try {
      Future<?> scoped =
          worker.submit(
              () ->
                  reader.withSourcePreview(
                      protectedPhoto,
                      preview -> {
                        require(
                            preview.file.equals(jpeg) && preview.orientation == 6,
                            "RAW source identity");
                        try (var stream = new FileInputStream(preview.file)) {
                          require(
                              stream.read() == Byte.toUnsignedInt(pixels[0]),
                              "source read started");
                          opened.countDown();
                          try {
                            require(
                                release.await(10, TimeUnit.SECONDS), "source read was released");
                          } catch (InterruptedException cancelled) {
                            Thread.currentThread().interrupt();
                            throw new InterruptedIOException();
                          }
                          require(
                              Arrays.equals(
                                  Arrays.copyOfRange(pixels, 1, pixels.length),
                                  stream.readAllBytes()),
                              "active RAW source remains readable");
                        }
                        require(
                            Arrays.equals(pixels, Files.readAllBytes(preview.file.toPath())),
                            "the held RAW source can be reopened by path");
                        return null;
                      }));
      try {
        require(opened.await(10, TimeUnit.SECONDS), "RAW reader entered its scope");
        generator.withSourcePreview(
            protectedPhoto,
            second -> {
              require(second.file.equals(jpeg), "a second reader shares the same source");
              return null;
            });
        generator.preview(protectedPhoto);
        require(jpeg.isFile() && meta.isFile(), "compaction preserves a source pair being read");
        triggerSourceTrim(generator, pressureRaw, pressureUri, jpeg, 2);
        require(jpeg.isFile() && meta.isFile(), "trim preserves a source pair being read");
        Files.write(meta.toPath(), new byte[] {0});
        try {
          generator.sourcePreview(protectedPhoto);
          throw new AssertionError("cannot regenerate a broken pair while its source is held");
        } catch (IOException expected) {
          require(jpeg.isFile() && meta.length() == 1, "repair leaves the held source pair alone");
        }
      } finally {
        release.countDown();
      }
      scoped.get(10, TimeUnit.SECONDS);
    } finally {
      release.countDown();
      worker.shutdownNow();
      require(worker.awaitTermination(10, TimeUnit.SECONDS), "RAW source test worker stopped");
    }

    var repaired = generator.sourcePreview(protectedPhoto);
    require(
        repaired.orientation == 6 && Arrays.equals(pixels, Files.readAllBytes(jpeg.toPath())),
        "the broken pair can be repaired after the reader exits");
    triggerSourceTrim(generator, pressureRaw, pressureUri, jpeg, 3);
    require(!jpeg.exists() && !meta.exists(), "trim reclaims the released source pair");

    for (boolean cancel : new boolean[] {false, true}) {
      IOException expected =
          cancel ? new InterruptedIOException() : new IOException("fixture failure");
      try {
        reader.withSourcePreview(
            protectedPhoto,
            preview -> {
              require(
                  Arrays.equals(pixels, Files.readAllBytes(preview.file.toPath())),
                  "source read before failure or cancellation");
              if (cancel) Thread.currentThread().interrupt();
              throw expected;
            });
        throw new AssertionError("source reader failure was swallowed");
      } catch (IOException actual) {
        require(actual == expected, "source reader failure is preserved");
        require(
            !cancel || Thread.currentThread().isInterrupted(), "cancellation status is preserved");
      } finally {
        if (cancel) Thread.interrupted();
      }
      triggerSourceTrim(generator, pressureRaw, pressureUri, jpeg, cancel ? 5 : 4);
      require(!jpeg.exists() && !meta.exists(), "trim reclaims source after callback failure");
    }
    require(
        Arrays.equals(original, Files.readAllBytes(raw.toPath())), "source original was untouched");
    provider.checkClosed(8);
  }

  private static void triggerSourceTrim(
      PhotoRepository repository, File raw, Uri uri, File older, long version) throws IOException {
    File padding = new File(older.getParentFile(), "sparse-trim-fixture.jpg");
    try (var file = new RandomAccessFile(padding, "rw")) {
      file.setLength(256L * 1024 * 1024);
    }
    require(older.setLastModified(1L), "source is older than the pressure fixture");
    try {
      repository.sourcePreview(
          new PhotoRepository.Photo(uri, raw.getName(), "fixture/", raw.length(), version, 0));
      require(!padding.exists(), "the separate source write performed an actual trim");
    } finally {
      Files.deleteIfExists(padding.toPath());
    }
  }

  private static void verifyJpegNames() {
    for (String name :
        List.of(
            "a.jpg",
            "a.JPEG",
            "a.JpEg",
            "",
            ".jpg",
            "a.raw.jpg",
            "a.jpg.raw",
            "a.jpg ",
            "a\n.jpg",
            "a.jpg\n",
            "a\r.jpeg",
            "a.jpeg\r",
            "a\u2028.jpg",
            "a.jpg\u2028",
            "a\u2029.jpeg",
            "a.jpeg\u2029")) {
      boolean old = name.toLowerCase(Locale.ROOT).matches(".*\\.(jpg|jpeg)$");
      var photo = new PhotoRepository.Photo(null, name, "", 0, 0, 0);
      require(photo.isJpeg() == old, "JPEG name classification matches the previous expression");
    }
  }

  private static PhotoRepository.Photo photo(Uri uri, File file) {
    return new PhotoRepository.Photo(uri, file.getName(), "fixture/", file.length(), 1, 0);
  }

  private static void verifyBitmap(
      PhotoRepository.Preview preview, File original, int orientation, String name)
      throws IOException {
    Bitmap actual = PhotoRepository.bitmap(preview, WIDTH);
    Bitmap bounded = PhotoRepository.bitmapBounded(preview, Math.max(WIDTH, HEIGHT));
    Bitmap expected = BitmapFactory.decodeFile(original.getPath());
    try {
      require(
          expected != null
              && actual.getWidth() == (orientation >= 5 ? HEIGHT : WIDTH)
              && actual.getHeight() == (orientation >= 5 ? WIDTH : HEIGHT),
          name + " oriented geometry");
      require(bounded.sameAs(actual), name + " bounded decode preserves EXIF parity");
      for (int x : new int[] {12, WIDTH - 13})
        for (int y : new int[] {12, HEIGHT - 13}) {
          int[] mapped =
              switch (orientation) {
                case 2 -> new int[] {WIDTH - 1 - x, y};
                case 3 -> new int[] {WIDTH - 1 - x, HEIGHT - 1 - y};
                case 4 -> new int[] {x, HEIGHT - 1 - y};
                case 5 -> new int[] {y, x};
                case 6 -> new int[] {HEIGHT - 1 - y, x};
                case 7 -> new int[] {HEIGHT - 1 - y, WIDTH - 1 - x};
                case 8 -> new int[] {y, WIDTH - 1 - x};
                default -> new int[] {x, y};
              };
          require(
              actual.getPixel(mapped[0], mapped[1]) == expected.getPixel(x, y),
              name + " asymmetric pixel orientation");
        }
    } finally {
      actual.recycle();
      bounded.recycle();
      if (expected != null) expected.recycle();
    }
  }

  private static byte[] image() throws IOException {
    Bitmap bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
    try (var out = new ByteArrayOutputStream()) {
      for (int x = 0; x < WIDTH; x++)
        for (int y = 0; y < HEIGHT; y++)
          bitmap.setPixel(
              x, y, Color.rgb(x < WIDTH / 2 ? 40 : 200, y < HEIGHT / 2 ? 20 : 170, 120));
      require(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out), "encode fixture JPEG");
      return out.toByteArray();
    } finally {
      bitmap.recycle();
    }
  }

  private static final class Sources extends ContentProvider {
    final Map<Uri, File> files = new HashMap<>();
    final List<FileDescriptor> descriptors = new ArrayList<>();

    void bindPrivateCopy(File file) {
      files.put(Uri.fromFile(file), file);
    }

    Uri add(File file) {
      Uri uri = Uri.parse("content://" + AUTHORITY + "/" + files.size());
      files.put(uri, file);
      return uri;
    }

    void checkClosed(int expected) {
      require(
          descriptors.size() == expected && descriptors.stream().noneMatch(FileDescriptor::valid),
          "all owned provider descriptors closed");
      descriptors.clear();
    }

    @Override
    public boolean onCreate() {
      return true;
    }

    @Override
    public String getType(Uri uri) {
      return "image/jpeg";
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
      File file = files.get(uri);
      require(file != null && "r".equals(mode), "only owned fixture source may open");
      var result = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
      descriptors.add(result.getFileDescriptor());
      return result;
    }

    @Override
    public Cursor query(
        Uri uri, String[] projection, String selection, String[] args, String order) {
      throw new AssertionError("unexpected source query");
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
      throw new AssertionError();
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
      throw new AssertionError();
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
      throw new AssertionError();
    }
  }
}
