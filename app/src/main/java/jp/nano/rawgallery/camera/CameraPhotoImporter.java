package jp.nano.rawgallery.camera;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.*;
import java.util.Map;
import java.util.function.BooleanSupplier;
import jp.nano.rawgallery.PhotoStorage;

/** The photo import contract shared by SAF/SD and USB readers. Call under CameraImportGate. */
public final class CameraPhotoImporter {
  /** One file's initial absent destination, retained across in-operation read retries. */
  static final class Attempt {
    private CameraImportLedger.Content firstMissing;
  }

  public static final class Result {
    public final Uri uri;
    public final boolean imported, contentChecked, savedOffline;
    public final long sourceBytesRead;

    Result(Uri uri, boolean imported, boolean checked, long bytes) {
      this(uri, imported, checked, bytes, false);
    }

    private Result(Uri uri, boolean imported, boolean checked, long bytes, boolean savedOffline) {
      this.uri = uri;
      this.imported = imported;
      this.contentChecked = checked;
      this.savedOffline = savedOffline;
      this.sourceBytesRead = bytes;
    }
  }

  private final Context context;
  private final CameraImportLedger ledger;
  private final CameraPhotoPublisher publisher;
  private final String defaultFolder;
  private final boolean staged;
  private final IntakeSpace intakeSpace;

  @FunctionalInterface
  interface IntakeSpace {
    void require(long bytes) throws IOException;
  }

  private final java.util.function.LongConsumer savedReadObserver;
  private CameraImportMetrics metrics;

  public void setMetrics(CameraImportMetrics metrics) {
    this.metrics = metrics;
    publisher.setLatency(metrics == null ? null : metrics.latency);
    if (staged && metrics != null) metrics.stagedPhases = true;
    publisher.setReadCounter(
        n -> {
          if (this.metrics != null) this.metrics.readDestination(n);
        });
  }

  public CameraPhotoImporter(Context context) {
    this(context, CameraImportLedger.get(context));
  }

  public CameraPhotoImporter(Context context, CameraImportLedger ledger) {
    this(context, ledger, PhotoStorage.selected(context));
  }

  public CameraPhotoImporter(Context context, CameraImportLedger ledger, String volume) {
    this(context, ledger, volume, count -> {});
  }

  CameraPhotoImporter(
      Context context,
      CameraImportLedger ledger,
      String volume,
      java.util.function.LongConsumer savedReadObserver) {
    this(context, ledger, volume, savedReadObserver, null, null);
  }

  CameraPhotoImporter(
      Context context, CameraImportLedger ledger, CameraImportLedger.StagingTarget target) {
    this(
        context,
        ledger,
        target,
        bytes -> PhotoStorage.requireSpace(context, PhotoStorage.PRIMARY, bytes));
  }

  CameraPhotoImporter(
      Context context,
      CameraImportLedger ledger,
      CameraImportLedger.StagingTarget target,
      IntakeSpace intakeSpace) {
    this(context, ledger, PhotoStorage.PRIMARY, count -> {}, target, intakeSpace);
  }

  private CameraPhotoImporter(
      Context context,
      CameraImportLedger ledger,
      String volume,
      java.util.function.LongConsumer savedReadObserver,
      CameraImportLedger.StagingTarget target,
      IntakeSpace intakeSpace) {
    this.context = context.getApplicationContext();
    this.ledger = ledger;
    this.staged = target != null;
    this.intakeSpace = intakeSpace;
    this.publisher =
        staged
            ? new CameraPhotoPublisher(this.context, ledger, target, b -> {})
            : new CameraPhotoPublisher(this.context, ledger, volume, b -> {});
    this.defaultFolder = HistoryDb.Companion.get(this.context).defaultPhotoFolder();
    this.savedReadObserver = savedReadObserver;
  }

  public void recover(BooleanSupplier cancelled) throws IOException {
    publisher.recover(cancelled);
  }

  Map<String, CameraImportLedger.Content> sourceSnapshot(String sourceId) {
    return ledger.sourceSnapshot(sourceId);
  }

  boolean knownSdRevision(
      CameraImportFile source,
      BooleanSupplier stopped,
      CameraCommitCheck requireMappedSource,
      CameraCommitCheck requireFreshSource)
      throws IOException {
    if (!SdSavedPhotoRevision.eligibleSource(source)) return false;
    requireLibraryPermission();
    CameraImportLedger.Content content = ledger.known(source);
    if (content == null) return false;
    if (savedOffline(content)) return false;
    SdSavedPhotoRevision proof = ledger.sdRevision(content.sourceSha);
    if (proof == null || !proof.matchesContent(content)) return false;
    requireMappedSource.check();
    if (!proof.equals(SdSavedPhotoRevision.capture(context, content, stopped))) return false;
    requireFreshSource.check();
    requireLibraryPermission();
    return content.sameRow(ledger.known(source))
        && proof.equals(ledger.sdRevision(content.sourceSha));
  }

  private boolean available(CameraImportLedger.Content content, BooleanSupplier cancelled)
      throws IOException {
    return available(content, cancelled, false, false, CameraCommitCheck.NONE);
  }

  private boolean available(
      CameraImportLedger.Content content,
      BooleanSupplier cancelled,
      boolean seedSd,
      boolean clearSdOnMismatch,
      CameraCommitCheck beforeCommit)
      throws IOException {
    Uri uri = Uri.parse(content.uri);
    CameraPhotoPublisher.SavedRevision before =
        CameraPhotoPublisher.savedRevision(context, uri, cancelled);
    if (before == null) return false;
    var resolver = context.getContentResolver();
    Uri original =
        OriMediaStore.filesUri(content.uri)
            ? android.provider.MediaStore.setRequireOriginal(uri)
            : uri;
    try (ParcelFileDescriptor file = resolver.openFileDescriptor(original, "r")) {
      if (file == null) throw new IOException("Saved photo unavailable");
      StructStat opened = Os.fstat(file.getFileDescriptor());
      if (!OsConstants.S_ISREG(opened.st_mode) || opened.st_size != content.storedBytes)
        throw savedPhotoChanged(content, clearSdOnMismatch);
      java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
      byte[] buf = new byte[65536];
      int n;
      long size = 0;
      try (InputStream in =
          new ParcelFileDescriptor.AutoCloseInputStream(
              ParcelFileDescriptor.dup(file.getFileDescriptor()))) {
        while ((n = in.read(buf)) != -1) {
          CameraImportStorage.checkCancellation(cancelled);
          size += n;
          if (metrics != null) metrics.readDestination(n);
          savedReadObserver.accept(n);
          if (size > content.storedBytes) break;
          digest.update(buf, 0, n);
        }
      }
      StringBuilder sha = new StringBuilder();
      for (byte b : digest.digest())
        sha.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
      if (!CameraImportStorage.sameContent(
          content.storedBytes, content.storedSha, size, sha.toString()))
        throw savedPhotoChanged(content, clearSdOnMismatch);
      try (ParcelFileDescriptor current = resolver.openFileDescriptor(original, "r")) {
        if (current == null) throw savedPhotoChanged(content, clearSdOnMismatch);
        requireSameSavedFile(
            opened, Os.fstat(current.getFileDescriptor()), content, clearSdOnMismatch);
        requireSameSavedFile(
            opened, Os.fstat(file.getFileDescriptor()), content, clearSdOnMismatch);
      }
      if (!before.equals(CameraPhotoPublisher.savedRevision(context, uri, cancelled)))
        throw savedPhotoChanged(content, clearSdOnMismatch);
    } catch (ErrnoException statFailure) {
      throw new IOException("Saved photo identity could not be verified", statFailure);
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
    SdSavedPhotoRevision proof = seedSd ? before.sdProof(content, context.getPackageName()) : null;
    if (proof != null) {
      beforeCommit.check();
      requireLibraryPermission();
      ledger.rememberSdRevision(content, proof);
    }
    return true;
  }

  private IOException savedPhotoChanged(
      CameraImportLedger.Content content, boolean clearSdOnMismatch) {
    if (clearSdOnMismatch) ledger.forgetSdRevision(content);
    return new IOException("Saved photo changed");
  }

  enum ReceiptStorage {
    HISTORY,
    ABSENT,
    VERIFY
  }

  boolean staged() {
    return staged;
  }

  private boolean savedOffline(CameraImportLedger.Content content) {
    return staged && content != null && receiptStorage().apply(content) == ReceiptStorage.ABSENT;
  }

  java.util.function.Function<CameraImportLedger.Content, ReceiptStorage> receiptStorage() {
    if (!staged) return content -> ReceiptStorage.HISTORY;
    var storage = context.getSystemService(android.os.storage.StorageManager.class);
    if (storage == null) return content -> ReceiptStorage.VERIFY;
    try {
      var visible =
          storage.getStorageVolumes().stream()
              .map(SdUsbReprobeController::visible)
              .collect(java.util.stream.Collectors.toList());
      var indexed = android.provider.MediaStore.getExternalVolumeNames(context);
      var classify = receiptStorage(visible, indexed);
      return content -> classify.apply(content.uri);
    } catch (RuntimeException unavailable) {
      return content -> ReceiptStorage.VERIFY;
    }
  }

  static java.util.function.Function<String, ReceiptStorage> receiptStorage(
      java.util.List<SdUsbReprobe.VisibleVolume> visible, java.util.Set<String> indexed) {
    var portable = SdUsbReprobe.portableLayout(visible);
    var observed = new java.util.HashMap<String, String>();
    if (portable != null) for (var volume : portable) observed.put(volume.uuid(), volume.state());
    boolean complete =
        portable != null
            && indexed.contains(PhotoStorage.PRIMARY)
            && indexed.stream()
                .allMatch(name -> PhotoStorage.PRIMARY.equals(name) || observed.containsKey(name));
    return text -> {
      if (!CameraImportHistoryPlan.validUri(text)
          && !OriMediaStore.filesUri(text)
          && (text == null
              || !text.matches(
                  "content://media/(external_primary|[0-9a-f]+(?:-[0-9a-f]+)*)/video/media/[0-9]+")))
        return ReceiptStorage.VERIFY;
      String volume = android.provider.MediaStore.getVolumeName(Uri.parse(text));
      if (PhotoStorage.PRIMARY.equals(volume)
          || android.provider.MediaStore.VOLUME_EXTERNAL.equals(volume)
          || android.provider.MediaStore.VOLUME_INTERNAL.equals(volume))
        return ReceiptStorage.HISTORY;
      if (!complete) return ReceiptStorage.VERIFY;
      if (!observed.containsKey(volume)) return ReceiptStorage.ABSENT;
      String state = observed.get(volume);
      return indexed.contains(volume) && ("mounted".equals(state) || "mounted_ro".equals(state))
          ? ReceiptStorage.HISTORY
          : ReceiptStorage.VERIFY;
    };
  }

  private void requireSameSavedFile(
      StructStat before,
      StructStat after,
      CameraImportLedger.Content content,
      boolean clearSdOnMismatch)
      throws IOException {
    if (!OsConstants.S_ISREG(after.st_mode)) throw savedPhotoChanged(content, clearSdOnMismatch);
    if (before.st_dev != after.st_dev) throw savedPhotoChanged(content, clearSdOnMismatch);
    if (before.st_ino != after.st_ino) throw savedPhotoChanged(content, clearSdOnMismatch);
    if (before.st_size != after.st_size) throw savedPhotoChanged(content, clearSdOnMismatch);
    if (before.st_mtime != after.st_mtime) throw savedPhotoChanged(content, clearSdOnMismatch);
    if (before.st_ctime != after.st_ctime) throw savedPhotoChanged(content, clearSdOnMismatch);
  }

  public Result importPhoto(
      CameraImportFile source,
      CameraImportCopy.Copy copy,
      String folderHint,
      boolean stableSource,
      boolean verifyAll,
      BooleanSupplier cancelled)
      throws IOException {
    return importPhoto(
        source, copy, folderHint, stableSource, verifyAll, cancelled, CameraCommitCheck.NONE);
  }

  Result importPhoto(
      CameraImportFile source,
      CameraImportCopy.Copy copy,
      String folderHint,
      boolean stableSource,
      boolean verifyAll,
      BooleanSupplier cancelled,
      CameraCommitCheck beforeCommit)
      throws IOException {
    return importPhoto(
        source, copy, folderHint, stableSource, verifyAll, cancelled, beforeCommit, new Attempt());
  }

  Result importPhoto(
      CameraImportFile source,
      CameraImportCopy.Copy copy,
      String folderHint,
      boolean stableSource,
      boolean verifyAll,
      BooleanSupplier cancelled,
      CameraCommitCheck beforeCommit,
      Attempt attempt)
      throws IOException {
    return importPhoto(
        source, copy, folderHint, stableSource, verifyAll, cancelled, beforeCommit, attempt, false);
  }

  private static void requireExactOriMatch(
      CameraImportFile source, CameraImportLedger.Content content) throws SavedPhotoConflict {
    if (content != null && !content.preservesRequiredOriginal(source))
      throw SavedPhotoConflict.originalMismatch();
  }

  private void requireLibraryPermission() throws IOException {
    String read =
        android.os.Build.VERSION.SDK_INT >= 33
            ? android.Manifest.permission.READ_MEDIA_IMAGES
            : android.Manifest.permission.READ_EXTERNAL_STORAGE;
    if (context.checkSelfPermission(read) != android.content.pm.PackageManager.PERMISSION_GRANTED)
      throw new IOException("Full photo access required for duplicate verification");
  }

  Result importPhoto(
      CameraImportFile source,
      CameraImportCopy.Copy copy,
      String folderHint,
      boolean stableSource,
      boolean verifyAll,
      BooleanSupplier cancelled,
      CameraCommitCheck beforeCommit,
      Attempt attempt,
      boolean sdProofs)
      throws IOException {
    CameraImportStorage.checkCancellation(cancelled);
    requireLibraryPermission();
    if (metrics != null) metrics.itemPhase = SdItemFailure.Phase.SAVED_CHECK;
    boolean seedSd = sdProofs && SdSavedPhotoRevision.eligibleSource(source);
    if (stableSource && !verifyAll && attempt.firstMissing == null) {
      CameraImportLedger.Content known = ledger.known(source);
      requireExactOriMatch(source, known);
      if (savedOffline(known)) {
        beforeCommit.check();
        return new Result(Uri.parse(known.uri), false, false, 0, true);
      }
      if (known != null && available(known, cancelled, seedSd, sdProofs, beforeCommit)) {
        beforeCommit.check();
        return new Result(Uri.parse(known.uri), false, sdProofs, 0);
      }
      attempt.firstMissing = known;
    }
    if (metrics != null) metrics.itemPhase = SdItemFailure.Phase.PREPARE;
    if (staged) {
      // Intake needs its verified temporary copy and the durable MediaStore original together.
      intakeSpace.require(source.bytes * 2);
    }
    CameraImportMetrics phases = staged ? metrics : null;
    var countedCopy = metrics == null ? copy : metrics.countSource(copy);
    CameraImportCopy.Prepared prepared;
    long preparing = phases == null ? 0 : SystemClock.elapsedRealtimeNanos();
    try {
      prepared = CameraImportCopy.prepare(context.getCacheDir(), source, countedCopy, cancelled);
    } finally {
      if (phases != null) phases.sourcePrepareNs += SystemClock.elapsedRealtimeNanos() - preparing;
    }
    try (prepared) {
      if (metrics != null) metrics.itemPhase = SdItemFailure.Phase.SAVED_CHECK;
      CameraImportLedger.Content existing = ledger.find(prepared.sourceSha256, source.bytes);
      requireExactOriMatch(source, existing);
      if (savedOffline(existing)) {
        beforeCommit.check();
        return new Result(Uri.parse(existing.uri), false, false, source.bytes, true);
      }
      CameraImportLedger.Content missing = null;
      CameraImportLedger.Content firstMissing = attempt.firstMissing;
      if (firstMissing != null) {
        if (!firstMissing.sourceSha.equals(prepared.sourceSha256))
          throw SavedPhotoConflict.sourceChanged();
        if (!firstMissing.sameRow(existing) || available(firstMissing, cancelled))
          throw SavedPhotoConflict.destinationChanged();
        missing = firstMissing;
        existing = null;
      } else if (existing != null
          && !available(existing, cancelled, seedSd, sdProofs, beforeCommit)) {
        missing = existing;
        attempt.firstMissing = existing;
        existing = null;
      }
      if (missing != null) ledger.requireNoStagedTransfer(missing.sourceSha);
      CameraImportLegacy.Evidence adopted =
          existing == null
              ? CameraImportLegacy.existing(
                  context,
                  source,
                  prepared.file,
                  prepared.sourceSha256,
                  cancelled,
                  n -> {
                    if (metrics != null) metrics.legacyBytes += n;
                  })
              : null;
      // ORI originals retain every source byte, including any broken offset tags.
      boolean unchanged =
          MediaTypes.INSTANCE.isOri(source.name)
              || Integer.valueOf(0).equals(ExifOffsetFix.INSTANCE.patchForImport(prepared.file));
      if (metrics != null) metrics.itemPhase = SdItemFailure.Phase.PREPARE;
      CameraImportLegacy.Metadata metadata =
          CameraImportLegacy.metadata(prepared.file, source.captureSeconds);
      CameraImportFile eventSource =
          new CameraImportFile(
              source.sourceId,
              source.relativePath,
              source.bytes,
              source.sourceStamp,
              metadata.getCaptureSeconds());
      var photo =
          new VerifiedPhoto(eventSource, prepared, metadata, existing, missing, adopted, unchanged);
      return commitReceipt(photo, folderHint, cancelled, beforeCommit, phases);
    }
  }

  /** The prepared copy stays open through the receipt write and any publication. */
  private record VerifiedPhoto(
      CameraImportFile eventSource,
      CameraImportCopy.Prepared prepared,
      CameraImportLegacy.Metadata metadata,
      CameraImportLedger.Content existing,
      CameraImportLedger.Content missing,
      CameraImportLegacy.Evidence adopted,
      boolean unchanged) {}

  private Result commitReceipt(
      VerifiedPhoto photo,
      String folderHint,
      BooleanSupplier cancelled,
      CameraCommitCheck beforeCommit,
      CameraImportMetrics phases)
      throws IOException {
    CameraImportFile eventSource = photo.eventSource;
    CameraImportCopy.Prepared prepared = photo.prepared;
    String kind = MediaTypes.INSTANCE.isRaw(eventSource.name) ? "RAW" : "JPEG";
    if (photo.existing != null) {
      beforeCommit.check();
      ledger.bind(eventSource, photo.existing);
      return new Result(Uri.parse(photo.existing.uri), false, true, eventSource.bytes);
    }
    String group = ledger.captureGroup(eventSource, prepared.sourceSha256, kind);
    if (photo.adopted != null) {
      if (photo.missing != null
          && CameraPhotoPublisher.savedPhotoExists(context, Uri.parse(photo.missing.uri)))
        throw new IOException("Previous saved photo still exists");
      beforeCommit.check();
      CameraImportLedger.Content content =
          ledger.adopt(
              eventSource,
              prepared.sourceSha256,
              photo.adopted.getSha256(),
              photo.adopted.getBytes(),
              photo.adopted.getUri(),
              kind,
              group,
              photo.missing);
      return new Result(Uri.parse(content.uri), false, true, eventSource.bytes);
    }
    String folder =
        folderHint == null || folderHint.isEmpty()
            ? (defaultFolder == null ? photo.metadata.getModel() : defaultFolder)
            : folderHint;
    if (metrics != null) metrics.itemPhase = SdItemFailure.Phase.PUBLISH;
    if (metrics != null) metrics.saving();
    String destinationFolder = CameraPhotoPublisher.folder(folder, kind.equals("RAW"));
    long publishing = phases == null ? 0 : SystemClock.elapsedRealtimeNanos();
    Uri uri;
    try {
      uri =
          publisher.publishWithPreview(
              eventSource,
              prepared,
              photo.unchanged,
              kind,
              destinationFolder,
              group,
              cancelled,
              beforeCommit,
              photo.missing);
    } finally {
      if (phases != null)
        phases.internalPublishNs += SystemClock.elapsedRealtimeNanos() - publishing;
    }
    return new Result(uri, true, true, eventSource.bytes);
  }
}
