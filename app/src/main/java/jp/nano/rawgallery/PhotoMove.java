package jp.nano.rawgallery;

import static android.provider.MediaStore.MediaColumns.*;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.os.storage.StorageVolume;
import android.provider.MediaStore;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import jp.nano.rawgallery.PhotoMoveState.FailureReason;
import jp.nano.rawgallery.PhotoMoveState.TargetDiagnostic;
import jp.nano.rawgallery.PhotoStorageInventory.Reason;
import jp.nano.rawgallery.RecordEvidence.Detail;
import jp.nano.rawgallery.camera.CameraImportGate;
import jp.nano.rawgallery.camera.CameraImportHistoryPlan;
import jp.nano.rawgallery.camera.CameraImportLedger;
import jp.nano.rawgallery.camera.HistoryDb;
import jp.nano.rawgallery.camera.MediaSaver;
import jp.nano.rawgallery.camera.MediaTypes;
import jp.nano.rawgallery.camera.OriMediaStore;

/**
 * Copies owned camera imports between volumes. The verified replacement always precedes deletion.
 */
final class PhotoMove implements AutoCloseable {
  static final class Failure extends IOException {
    final String reason;
    final int scanAttempts;

    Failure(String message) {
      this(message, FailureReason.MOVE_FAILED);
    }

    Failure(String message, FailureReason reason) {
      this(message, reason.code(), 0);
    }

    private Failure(String message, String reason, int scanAttempts) {
      super(message);
      this.reason = reason;
      this.scanAttempts = scanAttempts;
    }
  }

  enum Boundary {
    ALLOCATED,
    INSERTED,
    ATTACHED,
    COPIED_BEFORE_CHECKPOINT,
    COPIED,
    VERIFIED,
    PROVIDER_PUBLISHED,
    PUBLISHED,
    BEFORE_HISTORY_VERIFY,
    PAIRED_LEDGER_UPDATED,
    PAIRED_HISTORY_ROLLED_BACK,
    LOWER_BEFORE_PUBLISH,
    HISTORY_UPDATED,
    REMAPPED,
    BEFORE_SOURCE_DELETE,
    DELETED
  }

  interface Faults {
    void after(Boundary boundary);
  }

  interface Progress {
    void update(PhotoMoveStore.Batch batch);
  }

  interface OriginalOpen {
    InputStream open(Uri requiredOriginal) throws IOException;
  }

  interface TargetOpen {
    ParcelFileDescriptor open(Uri target, String mode) throws IOException;
  }

  interface MediaQuery {
    Cursor query(Uri uri, String[] columns, Bundle args);
  }

  /**
   * Display-only observations of historical candidates. Neither counts nor bytes authorize a move.
   */
  record PreflightProgress(
      int total, int successful, int rejected, long totalBytes, long readBytes, boolean finished) {
    int completed() {
      return successful + rejected;
    }
  }

  record Plan(
      String volume,
      List<PhotoMoveStore.Item> items,
      int skipped,
      int archiveRejected,
      ArchivePreflight archivePreflight) {
    Plan {
      items = List.copyOf(items);
    }

    Plan(String volume, List<PhotoMoveStore.Item> items, int skipped) {
      this(volume, items, skipped, 0, null);
    }
  }

  private record ArchivePreflight(
      String volume, List<PhotoMoveStore.Item> items, int skipped, int rejected) {
    boolean covers(Plan plan) {
      return volume.equals(plan.volume())
          && items.equals(plan.items())
          && skipped == plan.skipped()
          && rejected == plan.archiveRejected();
    }
  }

  private record Media(
      Uri uri,
      String name,
      String path,
      String mime,
      String volume,
      String owner,
      long bytes,
      long modified,
      long added,
      long taken,
      boolean takenKnown,
      long generationAdded,
      long generationModified,
      boolean generationsKnown,
      boolean pending,
      boolean trashed) {
    boolean hasGenerationIdentity() {
      return generationsKnown && generationAdded >= 0 && generationModified >= generationAdded;
    }

    PhotoMoveRevision revision() {
      return new PhotoMoveRevision(
          name, path, mime, bytes, modified, added, taken, generationAdded, generationModified);
    }

    String version() {
      return revision().encode();
    }

    PhotoRepository.Photo photo() {
      return photo(null);
    }

    PhotoRepository.Photo photo(MediaRevision revision) {
      Uri root =
          MediaStore.Files.getContentUri(PhotoStorage.PRIMARY.equals(volume) ? "external" : volume);
      return new PhotoRepository.Photo(
          ContentUris.withAppendedId(root, ContentUris.parseId(uri)),
          name,
          path,
          bytes,
          modified,
          taken,
          SyncPolicy.secondsToMillis(added),
          0,
          null,
          revision);
    }
  }

  private static final class RunMetrics {
    final long started = SystemClock.elapsedRealtimeNanos();
    int completed, targetVerifiedPasses;
    long copiedBytes, completedBytes, targetVerifiedBytes;
    long targetVerifyNs, sourceVerifyNs, copyNs, syncNs;
    long allocateNs, publishNs, historyNs, deleteNs;

    void log(String result, boolean staged) {
      // The copy span includes file sync. Write, completion, and verification counts differ
      // when a staged file is resumed or a verification needs another pass.
      long elapsed = SystemClock.elapsedRealtimeNanos() - started;
      if (staged && DiagnosticLog.currentRecorder() != null)
        Log.i(
            "PhotoMoveMetrics",
            "result="
                + result
                + " elapsed_ns="
                + elapsed
                + " completed="
                + completed
                + " copied_bytes="
                + copiedBytes
                + " completed_bytes="
                + completedBytes
                + " target_verified_passes="
                + targetVerifiedPasses
                + " target_verified_bytes="
                + targetVerifiedBytes
                + " target_verify_ns="
                + targetVerifyNs
                + " source_verify_ns="
                + sourceVerifyNs
                + " copy_ns="
                + copyNs
                + " sync_ns="
                + syncNs
                + " allocate_ns="
                + allocateNs
                + " publish_ns="
                + publishNs
                + " history_ns="
                + historyNs
                + " delete_ns="
                + deleteNs);
      DiagnosticLog.event(
          "photo_move.run",
          0,
          "result",
          result,
          "elapsed_ns",
          elapsed,
          "completed",
          completed,
          "copied_bytes",
          copiedBytes,
          "completed_bytes",
          completedBytes,
          "target_verified_passes",
          targetVerifiedPasses,
          "target_verified_bytes",
          targetVerifiedBytes,
          "target_verify_ns",
          targetVerifyNs,
          "source_verify_ns",
          sourceVerifyNs,
          "copy_ns",
          copyNs,
          "sync_ns",
          syncNs,
          "allocate_ns",
          allocateNs,
          "publish_ns",
          publishNs,
          "history_ns",
          historyNs,
          "delete_ns",
          deleteNs);
    }
  }

  private static final Uri ALL = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
  private static final String[] COLUMNS = {
    _ID,
    DISPLAY_NAME,
    RELATIVE_PATH,
    MIME_TYPE,
    VOLUME_NAME,
    OWNER_PACKAGE_NAME,
    SIZE,
    DATE_MODIFIED,
    DATE_ADDED,
    DATE_TAKEN,
    GENERATION_ADDED,
    GENERATION_MODIFIED,
    IS_PENDING,
    IS_TRASHED
  };
  private final Context context;
  private final ContentResolver resolver;
  private final CameraImportLedger ledger;
  private final HistoryDb history;
  private final PhotoMoveStore store;
  private final Faults faults;
  private final OriginalOpen originalOpen;
  private final TargetOpen targetOpen;
  private final LegacyArchiveMoveProof.ScanObserver archiveScanObserver;
  private final MediaQuery mediaQuery;
  private CameraImportLedger.StagedTransfer staged;
  private BooleanSupplier stagedTargetWritable;
  private TargetDiagnostic targetDiagnostic;
  private int targetRevisionChanges;

  String targetDiagnostic() {
    if (targetDiagnostic == null) return "none";
    if (targetRevisionChanges == 0) return targetDiagnostic.name();
    return targetDiagnostic.name()
        + ":"
        + String.join(",", PhotoMoveRevision.fieldNames(targetRevisionChanges));
  }

  void prepareStaged(CameraImportLedger.StagedTransfer transfer, BooleanSupplier targetWritable)
      throws IOException {
    staged = transfer;
    stagedTargetWritable = targetWritable;
    String active = store.stagedId();
    if (active != null) {
      if (!active.equals(transfer.id()) || !transfer.volume().equals(store.batch().volume()))
        throw new Failure("別の写真の移動記録が残っています。");
      return;
    }
    Uri uri = Uri.parse(transfer.sourceUri());
    Media source = find(uri, FailureReason.SOURCE_IDENTITY);
    requireStagedSource(source);
    if (!targetWritable.getAsBoolean()) throw targetChanged();
    if (!ledger.stagedReceiptAt(transfer, transfer.sourceUri()))
      throw new Failure("内部ストレージの取り込み記録が変わりました。", FailureReason.HISTORY_RELOCATION);
    store.beginStaged(
        transfer.id(),
        transfer.volume(),
        new PhotoMoveStore.Item(
            transfer.sourceUri(),
            null,
            source.version(),
            transfer.storedSha(),
            "",
            transfer.bytes(),
            null,
            null,
            null,
            PhotoMoveState.QUEUED,
            null));
  }

  static boolean protectsStaged(Context context, Uri photo) {
    if (!"media".equals(photo.getAuthority())) return false;
    String volume = PhotoStorage.volumeOf(photo);
    String exact =
        ContentUris.withAppendedId(
                MediaStore.Images.Media.getContentUri(volume), ContentUris.parseId(photo))
            .toString();
    try (PhotoMoveStore journal = new PhotoMoveStore(context)) {
      var ledger = CameraImportLedger.get(context);
      String files = OriMediaStore.uri(volume, ContentUris.parseId(photo)).toString();
      return ledger.protectsStagedPhoto(exact)
          || journal.stagedProtects(exact)
          || OriMediaStore.filesUri(files)
              && (ledger.protectsStagedPhoto(files) || journal.stagedProtects(files));
    }
  }

  private void requireStagedSource(Media source) throws IOException {
    if (!eligible(source)
        || !source.hasGenerationIdentity()
        || !PhotoStorage.PRIMARY.equals(source.volume())
        || !source.uri().toString().equals(staged.sourceUri())
        || source.bytes() != staged.bytes()
        || source.generationAdded() != staged.added()
        || source.generationModified() != staged.modified()
        || !staged.epoch().equals(MediaStore.getVersion(context, PhotoStorage.PRIMARY)))
      throw new Failure("内部ストレージの写真の情報が変わりました。", FailureReason.SOURCE_IDENTITY);
  }

  PhotoMove(Context context) {
    this(
        context,
        CameraImportLedger.get(context),
        HistoryDb.Companion.get(context),
        new PhotoMoveStore(context),
        b -> {});
  }

  PhotoMove(
      Context context,
      CameraImportLedger ledger,
      HistoryDb history,
      PhotoMoveStore store,
      Faults faults) {
    this(context, ledger, history, store, faults, context.getContentResolver()::openInputStream);
  }

  PhotoMove(
      Context context,
      CameraImportLedger ledger,
      HistoryDb history,
      PhotoMoveStore store,
      Faults faults,
      OriginalOpen originalOpen) {
    this(
        context,
        ledger,
        history,
        store,
        faults,
        originalOpen,
        context.getContentResolver()::openFileDescriptor);
  }

  PhotoMove(
      Context context,
      CameraImportLedger ledger,
      HistoryDb history,
      PhotoMoveStore store,
      Faults faults,
      OriginalOpen originalOpen,
      TargetOpen targetOpen) {
    this(context, ledger, history, store, faults, originalOpen, targetOpen, () -> {});
  }

  PhotoMove(
      Context context,
      CameraImportLedger ledger,
      HistoryDb history,
      PhotoMoveStore store,
      Faults faults,
      OriginalOpen originalOpen,
      TargetOpen targetOpen,
      LegacyArchiveMoveProof.ScanObserver archiveScanObserver) {
    this(
        context,
        ledger,
        history,
        store,
        faults,
        originalOpen,
        targetOpen,
        archiveScanObserver,
        (uri, columns, args) ->
            context.getApplicationContext().getContentResolver().query(uri, columns, args, null));
  }

  PhotoMove(
      Context context,
      CameraImportLedger ledger,
      HistoryDb history,
      PhotoMoveStore store,
      Faults faults,
      OriginalOpen originalOpen,
      TargetOpen targetOpen,
      LegacyArchiveMoveProof.ScanObserver archiveScanObserver,
      MediaQuery mediaQuery) {
    this.context = context.getApplicationContext();
    resolver = context.getContentResolver();
    this.ledger = ledger;
    this.history = history;
    this.store = store;
    this.faults = faults;
    this.originalOpen = originalOpen;
    this.targetOpen = targetOpen;
    this.archiveScanObserver = archiveScanObserver;
    this.mediaQuery = mediaQuery;
  }

  private record ImportEvidence(
      Map<String, String> checksums,
      Map<String, List<CameraImportLedger.MoveReceipt>> receipts,
      Map<String, List<HistoryDb.MoveEvidence>> legacy,
      Set<String> imported,
      Map<String, Media> found,
      Set<String> ambiguous,
      Set<String> writableSources) {}

  private ImportEvidence readImportEvidence(BooleanSupplier stopped) throws IOException {
    check(stopped);
    Map<String, String> checksums = ledger.importDestinations();
    Map<String, List<CameraImportLedger.MoveReceipt>> receipts = ledger.moveReceipts();
    Map<String, List<HistoryDb.MoveEvidence>> legacy =
        history.moveEvidence().stream()
            .collect(Collectors.groupingBy(HistoryDb.MoveEvidence::getUri));
    Set<String> imported = new LinkedHashSet<>(checksums.keySet());
    imported.addAll(legacy.keySet());
    Map<String, Media> found = new LinkedHashMap<>();
    Set<String> writableSources = new LinkedHashSet<>();
    for (StorageVolume candidate : PhotoStorage.volumes(context)) {
      String name = candidate.getMediaStoreVolumeName();
      if (PhotoStorage.directoryIfWritable(context, name) != null) writableSources.add(name);
    }
    boolean needsLegacyUris = imported.stream().anyMatch(uri -> uri.startsWith(ALL + "/"));
    // Aggregate URIs from older releases are usable only when exactly one row resolves to the ID.
    Set<String> ambiguous = new LinkedHashSet<>();
    try (Cursor rows = mediaQuery.query(ALL, COLUMNS, queryArgs(null, null))) {
      if (rows == null) throw new Failure("取り込み済み写真を確認できません。");
      while (rows.moveToNext()) {
        check(stopped);
        long id = rows.getLong(0);
        String rowVolume = rows.getString(4);
        if (rowVolume == null) continue;
        String exact =
            ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(rowVolume), id)
                .toString();
        String aggregate = needsLegacyUris ? ContentUris.withAppendedId(ALL, id).toString() : "";
        boolean exactEvidence = imported.contains(exact);
        boolean aggregateEvidence = imported.contains(aggregate);
        if (!exactEvidence && !aggregateEvidence) continue;
        Media media = media(rows);
        if (exactEvidence) found.put(exact, media);
        if (aggregateEvidence && found.put(aggregate, media) != null) ambiguous.add(aggregate);
      }
    }
    if (imported.stream().anyMatch(OriMediaStore::filesUri)) {
      try (Cursor rows =
          resolver.query(
              MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL),
              COLUMNS,
              queryArgs(
                  DISPLAY_NAME
                      + " LIKE ? AND "
                      + RELATIVE_PATH
                      + " LIKE ? AND "
                      + MIME_TYPE
                      + "=? AND "
                      + OWNER_PACKAGE_NAME
                      + "=?",
                  new String[] {
                    "%.ori",
                    "Pictures/CameraSync/%",
                    OriMediaStore.PUBLISHED_MIME,
                    context.getPackageName()
                  }),
              null)) {
        if (rows == null) throw new Failure("取り込み済み写真を確認できません。");
        while (rows.moveToNext()) {
          check(stopped);
          String volume = rows.getString(4);
          if (volume == null) continue;
          String exact = OriMediaStore.uri(volume, rows.getLong(0)).toString();
          if (imported.contains(exact)
              && OriMediaStore.published(rows.getString(1), rows.getString(2), rows.getString(3)))
            found.put(exact, media(rows, true));
        }
      }
    }
    return new ImportEvidence(
        checksums, receipts, legacy, imported, found, ambiguous, writableSources);
  }

  Plan plan(String volume) throws IOException {
    return plan(volume, () -> false);
  }

  Plan plan(String volume, BooleanSupplier stopped) throws IOException {
    PhotoStorage.requireWritable(context, volume);
    var evidence = readImportEvidence(stopped);
    var selection =
        new ManualSelection(volume, evidence, new HistoricalCandidates(evidence, stopped));
    for (String reference : evidence.imported()) {
      check(stopped);
      selection.consider(reference);
    }
    return selection.proposal();
  }

  /** One metadata snapshot. Selecting candidates never reads original bytes or starts a move. */
  private final class ManualSelection {
    private final String volume;
    private final ImportEvidence evidence;
    private final HistoricalCandidates historical;
    private final Map<String, PhotoMoveStore.Item> selected = new LinkedHashMap<>();
    private final Set<String> skipped = new LinkedHashSet<>();

    ManualSelection(String volume, ImportEvidence evidence, HistoricalCandidates historical) {
      this.volume = volume;
      this.evidence = evidence;
      this.historical = historical;
    }

    Plan proposal() {
      return new Plan(volume, List.copyOf(selected.values()), skipped.size());
    }

    void consider(String uri) throws IOException {
      Media row = evidence.found().get(uri);
      if (row == null) {
        if ((CameraImportHistoryPlan.validUri(uri) || OriMediaStore.filesUri(uri))
            || "existing".equals(uri)) skipped.add(uri);
        return;
      }
      if (volume.equals(row.volume())) return;
      if (evidence.ambiguous().contains(uri)
          || !eligible(row)
          || !evidence.writableSources().contains(row.volume())) {
        skipped.add(row.uri().toString());
        return;
      }
      String exact = row.uri().toString();
      if (selected.containsKey(exact)) return;
      if (ledger.protectsStagedPhoto(exact) || store.stagedProtects(exact)) return;
      var candidate = candidate(row, exact);
      if (candidate == null) skipped.add(exact);
      else selected.put(exact, candidate);
    }

    private PhotoMoveStore.Item candidate(Media row, String exact) throws IOException {
      MoveProof proof = moveProof(evidence, row);
      if (historical.needsPair(row)) {
        return historical.paired(row);
      }
      HistoricalProof historicalProof = historical.match(row, proof);
      if ((!proof.matches() || historical.hasCompletedIdentity(row, proof))
          && historicalProof == null) {
        return null;
      }
      String sourceAlias = proof.alias();
      String sourceEpoch = null;
      if (legacyFolder(row.path())) {
        sourceEpoch = LegacyArchiveMoveProof.epoch(context, row.volume());
        if (sourceEpoch == null
            || historicalProof != null
                && (historicalProof.archive() == null
                    || !sourceEpoch.equals(historicalProof.archive().epoch()))) {
          return null;
        }
        if (historicalProof == null) {
          String recorded = selectedLegacyUri(proof);
          if (recorded == null || !row.hasGenerationIdentity() || !historical.visibleAlias(row)) {
            return null;
          }
          sourceAlias = exact.equals(recorded) ? null : recorded;
        }
      }
      return new PhotoMoveStore.Item(
          exact,
          sourceAlias,
          row.version(),
          proof.expected(),
          historicalProof == null ? proof.legacyIds() : Long.toString(historicalProof.historyId()),
          row.bytes(),
          null,
          null,
          null,
          PhotoMoveState.QUEUED,
          null,
          historicalProof == null ? null : historicalProof.archive(),
          historicalProof == null ? null : historicalProof.completed(),
          null,
          null,
          null,
          sourceEpoch);
    }
  }

  private record HistoricalProof(
      PhotoMoveStore.ArchiveProof archive, PhotoMoveStore.CompletedProof completed) {
    long historyId() {
      return archive == null ? completed.historyId() : archive.historyId();
    }
  }

  private final class HistoricalCandidates {
    private final ImportEvidence evidence;
    private final BooleanSupplier stopped;
    private final LegacyArchiveMoveProof.Budget budget =
        new LegacyArchiveMoveProof.Budget(1_000_000);
    private final Map<Long, PhotoMoveStore.CompletedProof> completedById = new HashMap<>();
    private final Map<String, PhotoMoveStore.CompletedProof> completedByUri = new HashMap<>();
    private final boolean active;
    private Map<String, List<LegacyArchiveMoveProof.IndexedReceipt>> records;
    private String epoch;

    HistoricalCandidates(ImportEvidence evidence, BooleanSupplier stopped) throws IOException {
      this.evidence = evidence;
      this.stopped = stopped;
      active = store.batch() != null;
      for (var proof : store.completed()) {
        check(stopped);
        completedById.put(proof.historyId(), proof);
        completedByUri.put(proof.source(), proof);
      }
    }

    boolean hasCompletedIdentity(Media row, MoveProof proof) {
      return completedByUri.containsKey(row.uri().toString())
          || proof.candidates().stream()
              .anyMatch(candidate -> completedById.containsKey(candidate.getId()));
    }

    boolean needsPair(Media row) {
      String exact = row.uri().toString();
      String alias = aggregate(row.uri());
      var completed = completedByUri.get(exact);
      if (completed != null && completed.contents() != null) return true;
      if (pairedHistoryAt(exact) || pairedHistoryAt(alias)) return true;
      return legacyFolder(row.path())
          && (evidence.checksums().containsKey(exact) || evidence.checksums().containsKey(alias));
    }

    private boolean pairedHistoryAt(String uri) {
      for (var row : evidence.legacy().getOrDefault(uri, List.of())) {
        var proof = completedById.get(row.getId());
        if (proof != null && proof.contents() != null) return true;
      }
      return false;
    }

    PhotoMoveStore.Item paired(Media row) throws IOException {
      if (active
          || !isJpeg(row)
          || !row.hasGenerationIdentity()
          || evidence.ambiguous().contains(aggregate(row.uri()))
          || !visibleAlias(row)) return null;
      String source = row.uri().toString();
      String alias = aggregate(row.uri());
      String[] references = {source, alias, source, alias};
      var legacy = history.moveEvidenceFor(source, alias, null, null);
      var contents = ledger.moveContents(null, references);
      if (legacy.size() != 1 || contents.size() != 1) return null;
      var selected = legacy.get(0);
      var content = contents.get(0);
      if (!selected.getUri().equals(content.uri())
          || content.storedBytes() != row.bytes()
          || !content.storedSha().matches("[0-9a-f]{64}")
          || !content.sourceSha().matches("[0-9a-f]{64}")) return null;
      String sourceEpoch = LegacyArchiveMoveProof.epoch(context, row.volume());
      if (sourceEpoch == null) return null;
      String historyFingerprint = LegacyArchiveMoveProof.historyFingerprint(selected);
      var witness = new PhotoMoveStore.PairedContents(content.sourceSha(), content.fingerprint());
      var completed = completedById.get(selected.getId());
      var exactCompleted = completedByUri.get(source);
      PhotoMoveStore.ArchiveProof backup = null;
      if (completed != null || exactCompleted != null) {
        if (!Objects.equals(completed, exactCompleted)
            || !matchesCompleted(completed, row)
            || !source.equals(selected.getUri())
            || !witness.equals(completed.contents())
            || !historyFingerprint.equals(completed.historyFingerprint())
            || !content.storedSha().equals(completed.sha())
            || !sourceEpoch.equals(completed.epoch())) return null;
      } else {
        if (!legacyFolder(row.path())) return null;
        if (!matchesLegacy(row, selected)) {
          if (row.taken() <= 0 || row.taken() / 1000 != selected.getShot() + 1) return null;
          backup = archiveMatch(row, selected);
          if (backup == null
              || !content.storedSha().equals(backup.sha())
              || !sourceEpoch.equals(backup.epoch())) return null;
        }
      }
      return new PhotoMoveStore.Item(
          source,
          source.equals(content.uri()) ? null : alias,
          row.version(),
          content.storedSha(),
          Long.toString(selected.getId()),
          row.bytes(),
          null,
          null,
          null,
          PhotoMoveState.QUEUED,
          null,
          backup,
          completed,
          null,
          null,
          new PhotoMoveStore.DualProof(witness, historyFingerprint, sourceEpoch));
    }

    HistoricalProof match(Media row, MoveProof proof) throws IOException {
      if (active
          || proof.expected() != null
          || proof.candidates().size() != 1
          || !row.hasGenerationIdentity()
          || row.mime().startsWith("video/")) return null;
      String alias = aggregate(row.uri());
      if (evidence.ambiguous().contains(alias) || evidence.checksums().containsKey(alias))
        return null;
      var history = proof.candidates().get(0);
      if (hasCompletedIdentity(row, proof)) {
        var completed = completedById.get(history.getId());
        if (completed == null
            || !completed.source().equals(history.getUri())
            || !matchesCompleted(completed, row)
            || !visibleAlias(row)
            || !completed
                .historyFingerprint()
                .equals(LegacyArchiveMoveProof.historyFingerprint(history))) return null;
        return new HistoricalProof(null, completed);
      }
      if (proof.matches()
          || !PhotoStorage.PRIMARY.equals(row.volume())
          || (row.taken() > 0 && row.taken() / 1000 != history.getShot() + 1)
          || (row.taken() < 0 && row.taken() != -1)) return null;
      if (proof.alias() == null && !visibleAlias(row)) return null;
      var backup = archiveMatch(row, history);
      return backup == null ? null : new HistoricalProof(backup, null);
    }

    private PhotoMoveStore.ArchiveProof archiveMatch(Media row, HistoryDb.MoveEvidence selected)
        throws IOException {
      if (records == null) {
        epoch = LegacyArchiveMoveProof.epoch(context);
        records =
            epoch == null
                ? Map.of()
                : new LegacyArchiveMoveProof.Records(context).read(stopped).records();
      }
      var photo = row.photo();
      var record = records.get(photo.uri.toString());
      if (record == null) return null;
      return LegacyArchiveMoveProof.match(
          photo,
          epoch,
          row.generationAdded(),
          row.generationModified(),
          selected,
          record,
          budget,
          stopped);
    }

    private boolean visibleAlias(Media row) {
      try {
        return historicalAliasMatches(row, FailureReason.SOURCE_ALIAS);
      } catch (IOException | RuntimeException unavailable) {
        return false;
      }
    }
  }

  private boolean historicalAliasMatches(Media row, FailureReason reason) throws IOException {
    try (Cursor rows =
        mediaQuery.query(Uri.parse(aggregate(row.uri())), COLUMNS, queryArgs(null, null))) {
      return row.equals(moveToOnlyMediaRow(rows, reason) ? media(rows) : null);
    }
  }

  /**
   * Checks only proposed historical candidates. A rejected original is excluded, never replaced.
   */
  Plan preflight(Plan proposal, BooleanSupplier stopped) throws IOException {
    return preflight(proposal, stopped, null);
  }

  Plan preflight(Plan proposal, BooleanSupplier stopped, Consumer<PreflightProgress> observer)
      throws IOException {
    check(stopped);
    var preflight = new ManualMovePreflight(proposal.items(), observer);
    if (preflight.total() == 0) return proposal;
    if (!CameraImportGate.lock.isHeldByCurrentThread())
      throw new IllegalStateException("Move preflight needs the import gate");
    if (!E2SyncJob.ORIGINALS.tryLock()) throw new Failure("端末の容量整理が終わってから確認してください。");
    long started = SystemClock.elapsedRealtimeNanos();
    String result = "failed";
    try {
      preflight.publish(false);
      Map<String, String> cameraEvidence = ledger.importDestinations();
      var archive = new LegacyArchiveMoveProof.Records(context);
      var items =
          preflight.verify(
              stopped,
              item -> {
                Media source = requireHistoricalSource(item, cameraEvidence, archive, stopped);
                verify(
                    source.uri(),
                    item.bytes(),
                    item.proofSha(),
                    true,
                    stopped,
                    preflight,
                    FailureReason.SOURCE_IDENTITY);
                requireHistoricalSource(item, cameraEvidence, archive, stopped);
              });
      int skipped = proposal.skipped() + preflight.rejected();
      preflight.publish(true);
      result = "completed";
      return new Plan(
          proposal.volume(),
          items,
          skipped,
          preflight.rejected(),
          new ArchivePreflight(proposal.volume(), items, skipped, preflight.rejected()));
    } catch (InterruptedIOException cancelled) {
      result = "cancelled";
      throw cancelled;
    } finally {
      E2SyncJob.ORIGINALS.unlock();
      DiagnosticLog.event(
          "photo_move.preflight",
          0,
          "result",
          result,
          "elapsed_ns",
          SystemClock.elapsedRealtimeNanos() - started,
          "candidates",
          preflight.total(),
          "candidate_bytes",
          preflight.totalBytes(),
          "read_bytes",
          preflight.readBytes(),
          "verified",
          preflight.successful(),
          "excluded",
          preflight.rejected(),
          "verified_bytes",
          preflight.verifiedBytes());
    }
  }

  /**
   * Read import locations on a worker thread. The gate keeps both histories stable during the read.
   */
  PhotoStorageInventory inventory() throws IOException {
    return inventory(null);
  }

  PhotoStorageInventory inventory(String volume) throws IOException {
    String busy = "取り込みや移動が終わってから保存場所を確認してください。";
    try (var admission = CameraImportGate.tryAdmit()) {
      if (admission == null) throw new Failure(busy);
      var gate = CameraImportGate.lock;
      if (!gate.tryLock()) throw new Failure(busy);
      try {
        if (PhotoMoveStatus.current().running()) throw new Failure("移動が終わってから保存場所を確認してください。");
        if (store.batch() != null) throw new Failure("移動を再開または終了してから保存場所を確認してください。");
        String selected = volume == null ? PhotoStorage.selected(context) : volume;
        ImportEvidence evidence = readImportEvidence(() -> false);
        // An aggregate URI does not bind a historical receipt to a volume. Even the recent-volume
        // catalog cannot prove that every previously used card is present. Keep its current row as
        // a candidate; only independent exact evidence can confirm the historical association.
        return inventory(evidence, ledger.importStoredSizes(), selected, false);
      } finally {
        gate.unlock();
      }
    }
  }

  private PhotoStorageInventory inventory(
      ImportEvidence evidence,
      Map<String, Long> storedSizes,
      String targetVolume,
      boolean aggregateComplete)
      throws IOException {
    HistoricalCandidates historical = new HistoricalCandidates(evidence, () -> false);
    var volumes = new PhotoStorageLocation.Volumes(context);
    Map<Uri, PhotoStorageInventory.Photo> photos = new LinkedHashMap<>();
    Map<PhotoStorageInventory.History, Integer> unresolved = new LinkedHashMap<>();
    for (String reference : evidence.imported()) {
      boolean photoReference =
          CameraImportHistoryPlan.validUri(reference) || OriMediaStore.filesUri(reference);
      var legacy = evidence.legacy().getOrDefault(reference, List.of());
      if (!photoReference
          && !"existing".equals(reference)
          && legacy.stream().noneMatch(row -> RawFormats.accepts(row.getName()))) continue;
      if (!evidence.checksums().containsKey(reference)
          && !legacy.isEmpty()
          && legacy.stream().allMatch(row -> VideoFormats.accepts(row.getName()))) continue;
      Media row = photoReference ? evidence.found().get(reference) : null;
      boolean ambiguous = evidence.ambiguous().contains(reference);
      if (row == null || ambiguous) {
        addUnresolved(evidence, reference, ambiguous, null, null, volumes, unresolved);
        continue;
      }
      if (VideoFormats.accepts(row.name()) || row.mime() != null && row.mime().startsWith("video/"))
        continue;
      if (!aggregateComplete && reference.startsWith(ALL + "/")) {
        var location =
            volumes.location(PhotoStorageLocation.Kind.CURRENT, row.volume(), row.path());
        addUnresolved(evidence, reference, true, inventoryName(row), location, volumes, unresolved);
      }
      if (!photos.containsKey(row.uri()))
        photos.put(
            row.uri(),
            inventoryPhoto(
                evidence,
                storedSizes,
                row,
                targetVolume,
                aggregateComplete,
                volumes,
                unresolved,
                historical));
    }
    List<PhotoStorageInventory.History> historyRows = new ArrayList<>();
    unresolved.forEach((row, count) -> historyRows.add(row.withCount(count)));
    return new PhotoStorageInventory(new ArrayList<>(photos.values()), historyRows);
  }

  private static void addUnresolved(
      ImportEvidence evidence,
      String reference,
      boolean ambiguous,
      String candidateName,
      PhotoStorageLocation candidateLocation,
      PhotoStorageLocation.Volumes volumes,
      Map<PhotoStorageInventory.History, Integer> unresolved) {
    Reason reason =
        ambiguous
            ? Reason.AMBIGUOUS_REFERENCE
            : (CameraImportHistoryPlan.validUri(reference) || OriMediaStore.filesUri(reference))
                ? Reason.MISSING_REFERENCE
                : Reason.NO_FILE_REFERENCE;
    boolean conflict = "".equals(evidence.checksums().get(reference));
    var location = recordedLocation(volumes, reference);
    List<Reason> reasons = conflict ? List.of(reason, Reason.CONFLICTING_HISTORY) : List.of(reason);
    List<HistoryDb.MoveEvidence> legacy = evidence.legacy().getOrDefault(reference, List.of());
    for (var record : legacy) {
      if (!VideoFormats.accepts(record.getName()))
        addUnresolvedName(
            record.getName(), location, reasons, candidateName, candidateLocation, unresolved);
    }
    addUnresolvedReceipts(
        evidence,
        reference,
        location,
        reasons,
        candidateName,
        candidateLocation,
        conflict,
        unresolved);
  }

  private static String addUnresolvedReceipts(
      ImportEvidence evidence,
      String reference,
      PhotoStorageLocation location,
      List<Reason> reasons,
      String candidateName,
      PhotoStorageLocation candidateLocation,
      boolean conflict,
      Map<PhotoStorageInventory.History, Integer> unresolved) {
    List<HistoryDb.MoveEvidence> legacy = evidence.legacy().getOrDefault(reference, List.of());
    List<CameraImportLedger.MoveReceipt> receipts =
        evidence.receipts().getOrDefault(reference, List.of());
    if (legacy.isEmpty() && receipts.isEmpty())
      addUnresolvedName(null, location, reasons, candidateName, candidateLocation, unresolved);
    String firstName = null;
    for (var receipt : receipts) {
      if (VideoFormats.accepts(receipt.name())) continue;
      if (firstName == null) firstName = receipt.name();
      // One history can be represented in both stores. A shared URI or filename alone is not
      // enough.
      if (!conflict && legacy.stream().anyMatch(record -> matchesReceipt(receipt, record)))
        continue;
      addUnresolvedName(
          receipt.name(), location, reasons, candidateName, candidateLocation, unresolved);
    }
    return firstName;
  }

  private static PhotoStorageLocation recordedLocation(
      PhotoStorageLocation.Volumes volumes, String reference) {
    return volumes.location(
        PhotoStorageLocation.Kind.RECORDED, PhotoStorageLocation.recordedVolume(reference), null);
  }

  private static void addUnresolvedName(
      String name,
      PhotoStorageLocation location,
      List<Reason> reasons,
      String candidateName,
      PhotoStorageLocation candidateLocation,
      Map<PhotoStorageInventory.History, Integer> unresolved) {
    String displayName = name == null || name.isBlank() ? "名前の記録がない写真" : name;
    unresolved.merge(
        new PhotoStorageInventory.History(
            displayName, location, reasons, candidateName, candidateLocation, 1),
        1,
        Integer::sum);
  }

  private static String inventoryName(Media row) {
    return row.name() == null || row.name().isBlank() ? "写真名を確認できません" : row.name();
  }

  private PhotoStorageInventory.Photo inventoryPhoto(
      ImportEvidence evidence,
      Map<String, Long> storedSizes,
      Media row,
      String targetVolume,
      boolean aggregateComplete,
      PhotoStorageLocation.Volumes volumes,
      Map<PhotoStorageInventory.History, Integer> unresolved,
      HistoricalCandidates historical)
      throws IOException {
    var location = volumes.location(PhotoStorageLocation.Kind.CURRENT, row.volume(), row.path());
    String displayName = inventoryName(row);
    MoveProof planProof = moveProof(evidence, row);
    boolean unresolvedAggregate = !aggregateComplete && planProof.alias() != null;
    MoveProof proof = unresolvedAggregate ? moveProof(evidence, row, false) : planProof;
    boolean conflict = "".equals(proof.expected());
    String exact = row.uri().toString();
    List<String> references =
        proof.alias() == null ? List.of(exact) : List.of(exact, proof.alias());
    boolean sizeContradiction =
        references.stream().anyMatch(ref -> sizeContradicts(storedSizes.get(ref), row.bytes()));
    boolean completedIdentity = historical.hasCompletedIdentity(row, planProof);
    Reason sourceIssue = sourceIssue(row);
    boolean alreadyThere = targetVolume.equals(row.volume());
    boolean sourceWritable = evidence.writableSources().contains(row.volume());
    boolean targetWritable = evidence.writableSources().contains(targetVolume);
    boolean needsPair = historical.needsPair(row);
    PhotoMoveStore.Item pair = sourceIssue == null && needsPair ? historical.paired(row) : null;
    boolean checkHistorical =
        sourceIssue == null
            && !needsPair
            && (completedIdentity
                || !alreadyThere && sourceWritable && targetWritable && !planProof.matches());
    HistoricalProof historicalProof = checkHistorical ? historical.match(row, planProof) : null;
    boolean completedMatch =
        pair != null && pair.sourceProof() != null
            || historicalProof != null && historicalProof.completed() != null;
    boolean ordinaryPairMatch =
        pair != null && pair.archiveProof() == null && pair.sourceProof() == null;
    var mismatch =
        completedMatch || ordinaryPairMatch
            ? new HistoryMismatch(null, List.of())
            : unresolvedHistory(
                proof,
                row,
                sizeContradiction,
                unresolvedAggregate,
                volumes,
                displayName,
                location,
                unresolved);

    String recordedName = mismatch.name();
    for (String reference : references) {
      List<Reason> receiptReasons = new ArrayList<>(2);
      if (conflict && evidence.checksums().containsKey(reference))
        receiptReasons.add(Reason.CONFLICTING_HISTORY);
      if (sizeContradicts(storedSizes.get(reference), row.bytes()))
        receiptReasons.add(Reason.HISTORY_SIZE);
      if (receiptReasons.isEmpty()) continue;
      String name =
          addUnresolvedReceipts(
              evidence,
              reference,
              recordedLocation(volumes, reference),
              receiptReasons,
              displayName,
              location,
              conflict,
              unresolved);
      if (recordedName == null) recordedName = name;
    }

    boolean historyMatches =
        completedMatch
            || ordinaryPairMatch
            || (!needsPair && !completedIdentity && proof.matches() && !sizeContradiction);
    List<Reason> reasons = new ArrayList<>();
    if (sourceIssue != null) reasons.add(sourceIssue);
    if (!alreadyThere && !sourceWritable) reasons.add(Reason.VOLUME_UNAVAILABLE);
    if (!historyMatches) reasons.addAll(mismatch.reasons());
    if ("".equals(planProof.expected()) && !reasons.contains(Reason.CONFLICTING_HISTORY))
      reasons.add(Reason.CONFLICTING_HISTORY);
    if (!alreadyThere && !targetWritable) reasons.add(Reason.DESTINATION_UNAVAILABLE);
    // Plan checks the SHA while moving. Display disagreements must not silently change its
    // membership.
    boolean sharedLegacyUri =
        !legacyFolder(row.path())
            || selectedLegacyUri(planProof) != null
                && LegacyArchiveMoveProof.epoch(context, row.volume()) != null
                && row.hasGenerationIdentity()
                && historical.visibleAlias(row);
    boolean planned =
        !needsPair
            && sharedLegacyUri
            && planProof.matches()
            && !completedIdentity
            && sourceIssue == null
            && sourceWritable
            && targetWritable;
    boolean pendingCheck =
        (historicalProof != null || pair != null) && sourceWritable && targetWritable;
    if (!alreadyThere
        && (needsPair && pair == null || !needsPair && planProof.matches() && !sharedLegacyUri)
        && !reasons.contains(Reason.CONFLICTING_HISTORY)) reasons.add(Reason.CONFLICTING_HISTORY);
    if (!alreadyThere && pendingCheck) reasons.add(0, Reason.ARCHIVE_CHECK_REQUIRED);
    else if (completedIdentity && !completedMatch) reasons.add(0, Reason.HISTORICAL_PROOF_CHANGED);
    var status =
        alreadyThere
            ? PhotoStorageInventory.Status.ALREADY_THERE
            : planned || pendingCheck
                ? PhotoStorageInventory.Status.ELIGIBLE
                : PhotoStorageInventory.Status.EXCLUDED;
    return new PhotoStorageInventory.Photo(
        row.uri(),
        displayName,
        location,
        status,
        reasons,
        historyMatches ? null : recordedName,
        historyMatches);
  }

  private static boolean sizeContradicts(Long storedSize, long liveSize) {
    return storedSize != null && (storedSize <= 0 || storedSize != liveSize);
  }

  private record HistoryMismatch(String name, List<Reason> reasons) {}

  private static HistoryMismatch unresolvedHistory(
      MoveProof proof,
      Media row,
      boolean sizeContradiction,
      boolean unresolvedAggregate,
      PhotoStorageLocation.Volumes volumes,
      String candidateName,
      PhotoStorageLocation candidateLocation,
      Map<PhotoStorageInventory.History, Integer> unresolved) {
    boolean conflict = "".equals(proof.expected());
    List<Reason> contradictions = new ArrayList<>(2);
    if (conflict) contradictions.add(Reason.CONFLICTING_HISTORY);
    if (sizeContradiction) contradictions.add(Reason.HISTORY_SIZE);
    List<Reason> fallback =
        contradictions.isEmpty()
            ? List.of(unresolvedAggregate ? Reason.AMBIGUOUS_REFERENCE : Reason.CONFLICTING_HISTORY)
            : contradictions;
    HistoryMismatch closest = new HistoryMismatch(null, fallback);
    for (HistoryDb.MoveEvidence record : proof.candidates()) {
      if (VideoFormats.accepts(record.getName())) continue;
      boolean matched = proof.matched().contains(record);
      if (contradictions.isEmpty() && matched) continue;
      List<Reason> reasons =
          matched ? contradictions : historyMismatchReasons(row, record, sizeContradiction);
      if (!matched && conflict) reasons.add(Reason.CONFLICTING_HISTORY);
      if (reasons.isEmpty()) reasons = fallback;
      addUnresolvedName(
          record.getName(),
          recordedLocation(volumes, record.getUri()),
          reasons,
          candidateName,
          candidateLocation,
          unresolved);
      if (closest.name() == null || reasons.size() < closest.reasons().size())
        closest = new HistoryMismatch(record.getName(), reasons);
    }
    return closest;
  }

  private static List<Reason> historyMismatchReasons(
      Media row, HistoryDb.MoveEvidence record, boolean sizeContradiction) {
    List<Reason> reasons = new ArrayList<>();
    if (!matchesLegacyName(row, record)) reasons.add(Reason.HISTORY_NAME);
    if (sizeContradiction || row.bytes() != record.getBytes()) reasons.add(Reason.HISTORY_SIZE);
    if (record.getShot() > 0 && row.taken() <= 0) reasons.add(Reason.HISTORY_CAPTURE_MISSING);
    else if (record.getShot() > 0 && row.taken() / 1000 != record.getShot())
      reasons.add(Reason.HISTORY_CAPTURE_DIFFERS);
    return reasons;
  }

  private record MoveProof(
      String alias,
      String expected,
      List<HistoryDb.MoveEvidence> matched,
      List<HistoryDb.MoveEvidence> candidates) {
    boolean matches() {
      return !"".equals(expected) && (expected != null || !matched.isEmpty());
    }

    String legacyIds() {
      return matched.stream()
          .map(candidate -> Long.toString(candidate.getId()))
          .collect(Collectors.joining(","));
    }
  }

  private static String selectedLegacyUri(MoveProof proof) {
    String chosen = null;
    for (var row : proof.matched()) {
      if (chosen != null && !chosen.equals(row.getUri())) return null;
      chosen = row.getUri();
    }
    return chosen;
  }

  private static MoveProof moveProof(ImportEvidence evidence, Media row) {
    return moveProof(evidence, row, true);
  }

  private static MoveProof moveProof(ImportEvidence evidence, Media row, boolean includeAggregate) {
    String exact = row.uri().toString();
    String aggregate = aggregate(row.uri());
    String oldAlias =
        includeAggregate
                && row.equals(evidence.found().get(aggregate))
                && !evidence.ambiguous().contains(aggregate)
            ? aggregate
            : null;
    String expected = evidence.checksums().get(exact);
    String legacySha = oldAlias == null ? null : evidence.checksums().get(oldAlias);
    if (expected == null) expected = legacySha;
    else if (legacySha != null && !expected.equals(legacySha)) expected = "";
    List<HistoryDb.MoveEvidence> candidates =
        new ArrayList<>(evidence.legacy().getOrDefault(exact, List.of()));
    if (oldAlias != null) candidates.addAll(evidence.legacy().getOrDefault(oldAlias, List.of()));
    var link = new ArrayList<>(evidence.receipts().getOrDefault(exact, List.of()));
    if (oldAlias != null) link.addAll(evidence.receipts().getOrDefault(oldAlias, List.of()));
    List<HistoryDb.MoveEvidence> matched =
        candidates.stream()
            .filter(
                candidate ->
                    matchesLegacy(row, candidate)
                        || link.stream().anyMatch(receipt -> matchesReceipt(receipt, candidate)))
            .collect(Collectors.toList());
    return new MoveProof(oldAlias, expected, matched, candidates);
  }

  private static boolean matchesReceipt(
      CameraImportLedger.MoveReceipt receipt, HistoryDb.MoveEvidence evidence) {
    return receipt.bytes() == evidence.getBytes()
        && receipt.name().equalsIgnoreCase(evidence.getName())
        && evidence.getShot() > 0
        && (receipt.capture() == evidence.getShot()
            || receipt.sourceModified() == evidence.getShot());
  }

  private static boolean matchesLegacy(Media media, HistoryDb.MoveEvidence evidence) {
    if (media.bytes() != evidence.getBytes()) return false;
    if (evidence.getShot() > 0
        && (media.taken() <= 0 || media.taken() / 1000 != evidence.getShot())) return false;
    return matchesLegacyName(media, evidence);
  }

  private static boolean matchesLegacyName(Media media, HistoryDb.MoveEvidence evidence) {
    return matchesLegacyName(media.name(), evidence);
  }

  private static boolean matchesLegacyName(String saved, HistoryDb.MoveEvidence evidence) {
    String original = evidence.getName();
    if (original == null || saved == null) return false;
    int dot = original.lastIndexOf('.');
    if (dot <= 0) return false;
    if (saved.equalsIgnoreCase(original)) return true;
    if (evidence.getShot() > 0
        && saved.equalsIgnoreCase(MediaSaver.INSTANCE.collisionName(original, evidence.getShot())))
      return true;
    return Pattern.compile(
            Pattern.quote(original.substring(0, dot))
                + " \\([1-9][0-9]*\\)"
                + Pattern.quote(original.substring(dot)),
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
        .matcher(saved)
        .matches();
  }

  PhotoMoveStore.Batch batch() {
    return store.batch();
  }

  void begin(Plan plan) throws IOException {
    if (plan.items().stream().anyMatch(PhotoMoveStore.Item::hasHistoricalProof)
        && (plan.archivePreflight() == null || !plan.archivePreflight().covers(plan)))
      throw new Failure("移動の前に写真の照合を完了してください。");
    if (!plan.volume().equals(PhotoStorage.selected(context)))
      throw new Failure("保存先が変わりました。対象を確認し直してください。");
    long bytes = 0;
    for (PhotoMoveStore.Item item : plan.items()) {
      bytes = Math.addExact(bytes, item.bytes());
    }
    PhotoStorage.requireSpace(context, plan.volume(), bytes);
    store.begin(plan.volume(), plan.items(), plan.skipped());
  }

  PhotoMoveStore.Batch run(BooleanSupplier stopped, Progress progress) throws IOException {
    return run(stopped, progress, 0);
  }

  PhotoMoveStore.Batch run(BooleanSupplier stopped, Progress progress, long trace)
      throws IOException {
    targetDiagnostic = null;
    targetRevisionChanges = 0;
    RunMetrics metrics = new RunMetrics();
    String result = "failed";
    int stage = -1;
    try {
      PhotoMoveStore.Batch batch = store.batch();
      if (batch == null) throw new Failure("再開できる移動がありません。");
      PhotoStorage.requireSpace(context, batch.volume(), store.remainingBytes());
      progress.update(batch);
      Map<String, String> cameraEvidence = null;
      var archive = new LegacyArchiveMoveProof.Records(context, archiveScanObserver);
      for (PhotoMoveStore.Item item; (item = store.next()) != null; ) {
        stage = item.stage();
        check(stopped);
        // Auto-cleanup can remove a verified photo. Serialize the two local deletion paths.
        if (!E2SyncJob.ORIGINALS.tryLock()) throw new Failure("端末の容量整理が終わってから移動を再開してください。");
        try {
          if (item.hasHistoricalProof() && cameraEvidence == null)
            cameraEvidence = ledger.importDestinations();
          new ItemMove(item, batch.volume(), stopped, metrics, cameraEvidence, archive).advance();
          if (item.dualProof() != null) cameraEvidence = null;
          metrics.completed++;
          metrics.completedBytes += item.bytes();
        } finally {
          E2SyncJob.ORIGINALS.unlock();
        }
        batch = store.batch();
        progress.update(batch);
      }
      if (staged == null) store.finish();
      result = "completed";
      return batch;
    } catch (InterruptedIOException cancelled) {
      result = "cancelled";
      throw cancelled;
    } catch (IOException | RuntimeException failure) {
      if (stage >= 0) {
        try {
          var pending = store.next();
          if (pending != null) stage = pending.stage();
        } catch (RuntimeException unreadable) {
          // Keep the last known stage if the journal itself is unavailable.
        }
      }
      String reason =
          failure instanceof Failure detail ? detail.reason : FailureReason.MOVE_FAILED.code();
      int scans = failure instanceof Failure detail ? detail.scanAttempts : 0;
      if (staged != null) {
        FailureReason safe = FailureReason.MOVE_FAILED;
        for (var candidate : FailureReason.values())
          if (candidate.code().equals(reason)) safe = candidate;
        if (targetDiagnostic != null)
          OperationTimeline.mark(
              trace,
              OperationTimeline.Point.MOVE_TARGET_DIAGNOSTIC,
              targetDiagnostic,
              stage,
              targetRevisionChanges);
        OperationTimeline.mark(trace, OperationTimeline.Point.MOVE_FAILURE, safe, stage, scans);
      }
      Log.w("LoupePhotoMove", "reason=" + reason + " stage=" + stage + " scan_attempts=" + scans);
      throw failure;
    } finally {
      metrics.log(result, staged != null);
    }
  }

  /** One move, with the same policy and evidence across all durable journal stages. */
  private final class ItemMove {
    private final String volume;
    private final BooleanSupplier stopped;
    private final RunMetrics metrics;
    private final Map<String, String> cameraEvidence;
    private final LegacyArchiveMoveProof.Records archive;
    private final boolean scoped;
    private final boolean pinned;
    private final boolean manualOri;
    private final boolean retainFiles;
    private final PhotoMoveStore.Item initial;

    ItemMove(
        PhotoMoveStore.Item item,
        String volume,
        BooleanSupplier stopped,
        RunMetrics metrics,
        Map<String, String> cameraEvidence,
        LegacyArchiveMoveProof.Records archive) {
      initial = item;
      this.volume = volume;
      this.stopped = stopped;
      this.metrics = metrics;
      this.cameraEvidence = cameraEvidence;
      this.archive = archive;
      boolean ori = OriMediaStore.filesUri(item.source());
      scoped = item.scopedLegacyMove();
      pinned = staged != null || item.hasHistoricalProof() || ori || scoped;
      manualOri = ori && staged == null && !item.hasHistoricalProof();
      retainFiles = staged != null || manualOri || scoped;
    }

    void advance() throws IOException {
      var item = initial;
      if (validateAndRecoverCompletion(item)) return;
      item = prepareCopy(item);
      if (item.stage() == PhotoMoveState.COPYING) item = copyAndVerify(item);
      Uri target = Uri.parse(item.target());
      if (item.stage() == PhotoMoveState.VERIFIED) item = publishTarget(item, target);
      if (item.stage() == PhotoMoveState.UPDATING_HISTORY) item = updateHistory(item, target);
      verifyAndFinish(item, target);
    }

    // A historical move may have finished deleting its source before the process stopped.
    private boolean validateAndRecoverCompletion(PhotoMoveStore.Item item) throws IOException {
      requireUnpairedLegacyFolder(item);
      if (scoped) requireScopedSourceEpoch(item);
      if (staged != null) {
        if (!staged.sourceUri().equals(item.source())
            || !staged.storedSha().equals(item.expectedSha())
            || staged.bytes() != item.bytes())
          throw new Failure("内部ストレージの移動記録が変わりました。", FailureReason.SOURCE_IDENTITY);
        if (item.stage() > PhotoMoveState.QUEUED) requireTargetAllocation(item, volume);
        if (item.stage() <= PhotoMoveState.VERIFIED
            && !ledger.stagedReceiptAt(staged, item.source()))
          throw new Failure("内部ストレージの取り込み記録が変わりました。", FailureReason.HISTORY_RELOCATION);
      } else if (item.hasHistoricalProof()) {
        if (item.stage() > PhotoMoveState.QUEUED && item.targetPin() == null) {
          // A completed deletion can still recover from the independently durable destination
          // proof.
          if (!scoped
              && item.stage() == PhotoMoveState.REMAPPED
              && item.pendingCompletion() != null
              && find(Uri.parse(item.source()), FailureReason.SOURCE_IDENTITY) == null) {
            Media verified =
                verifyTarget(
                    Uri.parse(item.target()),
                    item.bytes(),
                    item.proofSha(),
                    true,
                    stopped,
                    metrics);
            finishHistoricalMove(item, verified, cameraEvidence);
            return true;
          }
          throw targetChanged();
        }
        requireHistoricalHistory(item, cameraEvidence);
        requireHistoricalEpoch(item);
        if (item.stage() <= PhotoMoveState.VERIFIED)
          requireHistoricalSource(item, cameraEvidence, archive, stopped);
        if (item.stage() >= PhotoMoveState.VERIFIED && !item.proofSha().equals(item.sha()))
          throw archiveMismatch(FailureReason.SHA_MISMATCH);
      } else if (item.ordinaryLegacyFolder() && item.stage() <= PhotoMoveState.VERIFIED) {
        requireOrdinaryHistory(item, ordinaryOriginalHistoryUri(item));
      } else if (item.stage() <= PhotoMoveState.VERIFIED) {
        if (!ledger.hasMoveEvidence(item.source(), item.sourceAlias(), item.expectedSha())
            && !history.hasMoveEvidence(item.source(), item.sourceAlias(), item.legacyIds()))
          throw new Failure("取り込みの記録を確認できません。元の写真を保持しました。", FailureReason.HISTORY_RELOCATION);
      }
      return false;
    }

    private PhotoMoveStore.Item prepareCopy(PhotoMoveStore.Item item) throws IOException {
      if (item.stage() == PhotoMoveState.QUEUED) {
        Media original = requireSource(item);
        String token = moveToken(original);
        PhotoMoveStore.TargetPin allocation = null;
        if (pinned) {
          if (staged != null && !stagedTargetWritable.getAsBoolean()) throw targetChanged();
          String epoch = LegacyArchiveMoveProof.epoch(context, volume);
          if (epoch == null) throw targetChanged();
          allocation = new PhotoMoveStore.TargetPin(volume, epoch, null, null, null);
        }
        store.writing(item, token, allocation);
        faults.after(Boundary.ALLOCATED);
        item = store.next();
      }
      // Only resumed items enter here. A target that disappears mid-run waits for a fresh attempt.
      if (staged != null
          && item.stage() == PhotoMoveState.UPDATING_HISTORY
          && publishedTargetAbsent(item)) {
        item = restartMissingPublication(item, requireSource(item), volume, stopped, metrics);
      }
      if (staged != null
          && item.stage() == PhotoMoveState.VERIFIED
          && find(Uri.parse(item.target()), FailureReason.TARGET_PIN) == null) {
        item = restartAbsentStagedTarget(item, requireSource(item), volume, stopped);
      }
      return item;
    }

    private PhotoMoveStore.Item copyAndVerify(PhotoMoveStore.Item item) throws IOException {
      Media original = requireSource(item);
      long started = SystemClock.elapsedRealtimeNanos();
      Uri target;
      try {
        target = pendingTarget(item, original, volume, stopped);
      } finally {
        metrics.allocateNs += SystemClock.elapsedRealtimeNanos() - started;
      }
      if (pinned) item = store.next();
      if (item.dualProof() != null) requirePairedTargetAlias(item, requireOwned(target));
      String sha = item.sha();
      if (scoped && sha != null) {
        verify(original.uri(), item.bytes(), sha, true, stopped, FailureReason.SOURCE_IDENTITY);
      } else {
        var pending =
            scoped ? inspectPendingCopy(item, original, target, volume, stopped, true) : null;
        sha = pending == null ? null : pending.sha();
        if (sha == null) {
          sha =
              copy(
                  original,
                  target,
                  item,
                  volume,
                  stopped,
                  metrics,
                  pending == null ? null : pending.bytes());
          if (scoped) faults.after(Boundary.COPIED_BEFORE_CHECKPOINT);
        }
        if (scoped) {
          store.checkpointCopy(item, sha);
          item = store.next();
        }
        faults.after(Boundary.COPIED);
      }
      if (item.expectedSha() != null && !item.expectedSha().equals(sha))
        throw new Failure("取り込み時の記録とオリジナルが一致しません。", FailureReason.SHA_MISMATCH);
      if (item.hasHistoricalProof()) {
        if (!item.proofSha().equals(sha)) throw archiveMismatch(FailureReason.SHA_MISMATCH);
      }
      if (pinned) requirePinnedPending(item, requireOwned(target), original, volume);
      Media checked;
      try {
        checked = verifyTarget(target, original.bytes(), sha, false, stopped, metrics);
      } catch (Failure mismatch) {
        if (staged != null && FailureReason.SHA_MISMATCH.code().equals(mismatch.reason)) {
          // Copying may resume a partially written pending file. Only that same pending fd may
          // be reset if its final contents fail the full saved SHA comparison.
          try (var fd = targetOpen.open(target, "rw")) {
            if (fd == null) throw targetChanged();
            preparePinnedWrite(item, original, target, volume, fd, stopped, false, null);
            fd.getFileDescriptor().sync();
          } catch (IOException resetFailure) {
            mismatch.addSuppressed(resetFailure);
          }
        }
        throw mismatch;
      }
      var pin = item.targetPin();
      if (pinned) {
        requirePinnedPending(item, checked, original, volume);
        pin = pin.verified(checked.generationModified(), checked.version());
      }
      requireSource(item);
      store.verified(item, sha, pin);
      faults.after(Boundary.VERIFIED);
      return store.next();
    }

    private PhotoMoveStore.Item publishTarget(PhotoMoveStore.Item item, Uri target)
        throws IOException {
      Media source = requireSource(item);
      Media replacement = requireOwned(target);
      if (scoped && !replacement.pending()) {
        // A crash between provider publication and the journal commit leaves no durable published
        // pin.
        throw targetChanged();
      }
      if (pinned) {
        requireTargetBirth(item, replacement, volume);
        if (replacement.pending()) requireTargetRevision(item, replacement, volume);
        else requirePinnedMetadata(source, replacement, volume);
      }
      Media checked =
          staged != null && !replacement.pending()
              ? replacement
              : verifyTarget(
                  target, item.bytes(), item.sha(), !replacement.pending(), stopped, metrics);
      if (replacement.pending()) {
        if (item.ordinaryLegacyFolder()) {
          faults.after(Boundary.LOWER_BEFORE_PUBLISH);
          requirePinnedPending(item, requireOwned(target), source, volume);
          requireSource(item);
        }
        check(stopped);
        ContentValues values = new ContentValues();
        values.put(DISPLAY_NAME, source.name());
        putCaptureDate(
            values, source.taken(), source.takenKnown(), OriMediaStore.filesUri(item.source()));
        values.put(IS_PENDING, 0);
        if (OriMediaStore.filesUri(item.source()))
          values.put(MIME_TYPE, OriMediaStore.PUBLISHED_MIME);
        long started = SystemClock.elapsedRealtimeNanos();
        try {
          int changed;
          if (pinned) {
            requireTargetRevision(item, checked, volume);
            var pin = item.targetPin();
            Bundle expected =
                queryArgs(
                    GENERATION_ADDED
                        + "=? AND "
                        + GENERATION_MODIFIED
                        + "=? AND "
                        + OWNER_PACKAGE_NAME
                        + "=? AND "
                        + IS_PENDING
                        + "=1 AND "
                        + IS_TRASHED
                        + "=0",
                    new String[] {
                      pin.generationAdded().toString(),
                      pin.generationModified().toString(),
                      context.getPackageName()
                    });
            var observation =
                staged == null
                    ? null
                    : SdImportLatency.destination(
                        staged, target, volume, true, pin.epoch(), checked.generationAdded());
            try {
              changed = resolver.update(target, values, expected);
            } catch (SecurityException refused) {
              if (staged != null) targetDiagnostic = TargetDiagnostic.PUBLISH_SECURITY_EXCEPTION;
              throw refused;
            }
            if (staged != null && changed == 0)
              targetDiagnostic = TargetDiagnostic.PUBLISH_ZERO_ROWS;
            if (changed == 1) SdImportLatency.published(observation);
          } else {
            changed = resolver.update(target, values, null, null);
          }
          if (changed != 1) throw new Failure("移動先の写真を公開できません。");
        } finally {
          metrics.publishNs += SystemClock.elapsedRealtimeNanos() - started;
        }
      }
      faults.after(scoped ? Boundary.PROVIDER_PUBLISHED : Boundary.PUBLISHED);
      source = requireSource(item);
      var pin = item.targetPin();
      if (pinned) {
        // For a staged item the exact published revision is durable before its next full read.
        // UPDATING_HISTORY verifies those bytes before any receipt or alias changes.
        Media published =
            staged == null
                ? verifyTarget(target, item.bytes(), item.sha(), true, stopped, metrics)
                : requireOwned(target);
        if (published.pending()) throw targetChanged();
        requireTargetBirth(item, published, volume);
        requirePinnedMetadata(source, published, volume);
        requirePairedTargetAlias(item, published);
        pin = pin.verified(published.generationModified(), published.version());
      }
      var identity = logicalIdentity(source);
      if (OriMediaStore.filesUri(item.source()) && !source.takenKnown()) {
        var capture = ledger.oriCaptures(List.of(item.source())).get(item.source());
        long sortTime = source.modified() * 1000;
        if (capture != null
            && capture.bytes() == item.bytes()
            && capture.sha256().equals(item.sha())) {
          requireSource(item);
          sortTime = capture.seconds() * 1000;
        }
        identity = new PhotoIdentity(identity.archiveKey(), identity.tagSource(), sortTime);
      }
      store.updatingHistory(item, identity, pin);
      if (scoped) faults.after(Boundary.PUBLISHED);
      return store.next();
    }

    private PhotoMoveStore.Item updateHistory(PhotoMoveStore.Item item, Uri target)
        throws IOException {
      Media pinnedSource =
          item.hasHistoricalProof()
              ? requireHistoricalSource(item, cameraEvidence, archive, stopped)
              : pinned ? requireSource(item) : null;
      // Prepare the journal first, then read back the published bytes before either history is
      // changed.
      faults.after(Boundary.BEFORE_HISTORY_VERIFY);
      Media published = verifyTarget(target, item.bytes(), item.sha(), true, stopped, metrics);
      if (staged != null)
        item = recheckPublishedGeneration(item, published, pinnedSource, volume, stopped, metrics);
      if (pinnedSource != null) {
        requireTargetRevision(item, published, volume);
        requirePinnedMetadata(pinnedSource, published, volume);
      }
      List<PhotoRepository.Photo> oldReferences =
          staged == null
              ? List.of()
              : PhotoRepository.stagedSourceReferences(context, pinnedSource.photo());
      long fileModified = 0;
      if (staged != null) {
        try (var fd = resolver.openFileDescriptor(MediaStore.setRequireOriginal(target), "r")) {
          fileModified = StagedFileWitness.read(fd, item.bytes()).modified().tv_sec;
          Media current = requireOwned(target);
          if (current.pending()) throw publishedTargetFailure(TargetDiagnostic.TARGET_PENDING);
          requireTargetRevision(item, current, volume);
        }
      }
      if (scoped) {
        Media source = requireSource(item);
        verify(
            source.uri(), item.bytes(), item.sha(), true, stopped, FailureReason.SOURCE_IDENTITY);
        if (item.hasHistoricalProof())
          requireHistoricalSource(item, cameraEvidence, archive, stopped);
        else requireSource(item);
        requireTargetRevision(item, requireOwned(target), volume);
      }
      requireUnpairedLegacyFolder(item);
      requirePairedTargetAlias(item, published);
      if (item.ordinaryLegacyFolder())
        requireOrdinaryHistory(item, ordinaryOriginalHistoryUri(item), item.target());
      if (scoped) store.requireUnusedMoveBinding(published.photo());
      check(stopped);
      relocateForMove(item, volume, stopped, metrics, cameraEvidence, archive);
      faults.after(Boundary.HISTORY_UPDATED);
      if (scoped) {
        if (item.ordinaryLegacyFolder()) requireOrdinaryHistory(item, item.target());
        else requireRelocatedHistory(item, cameraEvidence);
        Media current = requireOwned(target);
        requireTargetRevision(item, current, volume);
        requirePairedTargetAlias(item, current);
      }
      store.remapped(item, published.photo(), item.identity(), oldReferences, staged, fileModified);
      if (staged != null) {
        ImportedPhotoPreviews.relocate(
            context,
            target,
            item.bytes(),
            item.sha(),
            item.targetPin().epoch(),
            published.generationAdded(),
            published.generationModified());
        SdImportLatency.verified(
            SdImportLatency.destination(
                staged,
                target,
                volume,
                false,
                item.targetPin().epoch(),
                published.generationAdded()));
      }
      faults.after(Boundary.REMAPPED);
      return store.next();
    }

    private void verifyAndFinish(PhotoMoveStore.Item item, Uri target) throws IOException {
      // A process can die after deletion. The mounted source query must distinguish absence from
      // failure.
      String targetEpoch = pinned ? LegacyArchiveMoveProof.epoch(context, volume) : null;
      Media verified =
          staged == null
              ? verifyTarget(target, item.bytes(), item.sha(), true, stopped, metrics)
              : requireOwned(target);
      if (verified.pending()) throw targetChanged();
      if (scoped) {
        requireMoveTargetFolder(item, verified);
        requireMoveBinding(item, verified);
        requirePairedTargetAlias(item, verified);
        if (item.ordinaryLegacyFolder()) requireOrdinaryHistory(item, item.target());
        else requireRelocatedHistory(item, cameraEvidence);
      }
      if (pinned) {
        requireTargetRevision(item, verified, volume);
        if (!item.targetPin().epoch().equals(targetEpoch)) throw targetChanged();
      }
      if (staged != null
          && (!ledger.stagedReceiptAt(staged, item.target()) || !store.stagedBindingCurrent(item)))
        throw new Failure("移動後の取り込み記録が変わりました。元の写真を保持しました。", FailureReason.HISTORY_RELOCATION);
      Uri sourceUri = Uri.parse(item.source());
      Media source = find(sourceUri, FailureReason.SOURCE_IDENTITY);
      if (source != null) {
        Media exactSource = requireSource(item);
        if (pinned) requirePinnedMetadata(exactSource, verified, volume);
        String sourceEpoch =
            manualOri ? LegacyArchiveMoveProof.epoch(context, exactSource.volume()) : null;
        if (manualOri && (sourceEpoch == null || !exactSource.hasGenerationIdentity()))
          throw new Failure("移動元の写真を確認できません。", FailureReason.SOURCE_IDENTITY);
        long started = SystemClock.elapsedRealtimeNanos();
        VerifiedStagedFile stagedSource = null;
        try {
          if (retainFiles) stagedSource = openVerifiedStagedFile(exactSource.uri(), item, stopped);
          else
            verify(
                sourceUri, item.bytes(), item.sha(), true, stopped, FailureReason.SOURCE_IDENTITY);
        } finally {
          metrics.sourceVerifyNs += SystemClock.elapsedRealtimeNanos() - started;
        }
        try (VerifiedStagedFile retained = stagedSource) {
          if (!scoped) relocateForMove(item, volume, stopped, metrics, cameraEvidence, archive);
          check(stopped);
          requireSource(item);
          PhotoStorage.requireWritable(context, source.volume());
          PhotoStorage.requireWritable(context, volume);
          if (item.hasHistoricalProof()) {
            requireRelocatedHistory(item, cameraEvidence);
            store.prepareCompletion(item, historicalDestination(item, verified, targetEpoch));
            item = store.next();
          }
          faults.after(Boundary.BEFORE_SOURCE_DELETE);
          if (item.hasHistoricalProof())
            source = requireHistoricalSource(item, cameraEvidence, archive, stopped);
          else if (retainFiles) source = requireSource(item);
          // A raw write can precede a MediaStore revision notification. Hash the
          // target again after remapping, with its descriptor held until deletion.
          try (VerifiedStagedFile retainedTarget =
              retainFiles ? verifyStagedTargetForDeletion(target, item, stopped, metrics) : null) {
            Media current = requireOwned(target);
            if (pinned) {
              requireTargetRevision(item, current, volume);
              requirePinnedMetadata(source, current, volume);
            }
            if (staged != null
                && (!ledger.stagedReceiptAt(staged, item.target())
                    || !store.stagedBindingCurrent(item)))
              throw new Failure("移動後の取り込み記録が変わりました。元の写真を保持しました。", FailureReason.HISTORY_RELOCATION);
            if (current.pending()
                || !verified.version().equals(current.version())
                || item.hasHistoricalProof()
                    && !matchesCompleted(item.pendingCompletion(), current))
              throw new Failure("移動先の写真が変更されました。元の写真を保持しました。", FailureReason.TARGET_PIN);
            if (retainFiles) source = requireSource(item);
            if (scoped) {
              requireUnpairedLegacyFolder(item);
              requireScopedSourceEpoch(item);
              requireMoveBinding(item, current);
              requirePairedTargetAlias(item, current);
              if (item.ordinaryLegacyFolder()) requireOrdinaryHistory(item, item.target());
              else requireRelocatedHistory(item, cameraEvidence);
            }
            String exactVersion =
                GENERATION_MODIFIED
                    + "=? AND "
                    + OWNER_PACKAGE_NAME
                    + "=? AND "
                    + IS_PENDING
                    + "=0 AND "
                    + IS_TRASHED
                    + "=0";
            var args =
                new ArrayList<>(
                    List.of(Long.toString(source.generationModified()), context.getPackageName()));
            if (retainFiles) {
              exactVersion += " AND " + GENERATION_ADDED + "=?";
              args.add(Long.toString(source.generationAdded()));
            }
            check(stopped);
            started = SystemClock.elapsedRealtimeNanos();
            try {
              if (retained != null) {
                requireSource(item);
                retainedTarget.requireLinked(resolver);
                retained.requireLinked(resolver);
                if (manualOri
                    && !sourceEpoch.equals(LegacyArchiveMoveProof.epoch(context, source.volume())))
                  throw new Failure("移動元の保存先が変更されました。", FailureReason.SOURCE_IDENTITY);
                if (scoped) requireScopedSourceEpoch(item);
                check(stopped);
                retainedTarget.requireUnchanged();
                retained.requireUnchanged();
              }
              if (resolver.delete(sourceUri, queryArgs(exactVersion, args.toArray(new String[0])))
                      != 1
                  || find(sourceUri, FailureReason.SOURCE_IDENTITY) != null)
                throw new Failure("移動元の写真を削除できません。");
            } finally {
              metrics.deleteNs += SystemClock.elapsedRealtimeNanos() - started;
            }
          }
          faults.after(Boundary.DELETED);
        }
      } else if (staged != null) {
        // A crash after deletion must prove the same replacement before acknowledging the item.
        var recovered = verifyTarget(target, item.bytes(), item.sha(), true, stopped, metrics);
        requireTargetRevision(item, recovered, volume);
      }
      if (item.hasHistoricalProof()) finishHistoricalMove(item, verified, cameraEvidence);
      else store.done(item);
      if (staged != null && verified.bytes() == item.bytes()) {
        PhotoIdentity identity = item.identity();
        EarlyPublication.moved(
            new MediaRevision(sourceUri, staged.epoch(), staged.added(), staged.modified()),
            identity,
            () ->
                verified
                    .photo(
                        new MediaRevision(
                            verified.uri(),
                            targetEpoch,
                            verified.generationAdded(),
                            verified.generationModified()))
                    .withIdentity(identity));
      }
    }
  }

  private record VerifiedStagedFile(
      Uri uri, ParcelFileDescriptor descriptor, StagedFileWitness witness)
      implements AutoCloseable {
    void requireLinked(ContentResolver resolver) throws IOException {
      try (var current = resolver.openFileDescriptor(MediaStore.setRequireOriginal(uri), "r")) {
        witness.requireSame(current);
        requireUnchanged();
      }
    }

    void requireUnchanged() throws IOException {
      witness.requireSame(descriptor);
    }

    @Override
    public void close() throws IOException {
      descriptor.close();
    }
  }

  private VerifiedStagedFile openVerifiedStagedFile(
      Uri uri, PhotoMoveStore.Item item, BooleanSupplier stopped) throws IOException {
    return openVerifiedMoveFile(uri, item.bytes(), item.sha(), stopped);
  }

  private VerifiedStagedFile openVerifiedMoveFile(
      Uri uri, long bytes, String sha, BooleanSupplier stopped) throws IOException {
    ParcelFileDescriptor descriptor =
        resolver.openFileDescriptor(MediaStore.setRequireOriginal(uri), "r");
    boolean accepted = false;
    try {
      var witness = StagedFileWitness.read(descriptor, bytes);
      try (InputStream view = new ParcelFileDescriptor.AutoCloseInputStream(descriptor.dup())) {
        if (sha == null) hash(view, null, bytes, stopped);
        else verifyStagedBytes(view, bytes, sha, stopped);
      }
      var retained = new VerifiedStagedFile(uri, descriptor, witness);
      retained.requireUnchanged();
      accepted = true;
      return retained;
    } finally {
      if (!accepted && descriptor != null) descriptor.close();
    }
  }

  private VerifiedStagedFile verifyStagedTargetForDeletion(
      Uri uri, PhotoMoveStore.Item item, BooleanSupplier stopped, RunMetrics metrics)
      throws IOException {
    long started = SystemClock.elapsedRealtimeNanos();
    try {
      var retained = openVerifiedStagedFile(uri, item, stopped);
      metrics.targetVerifiedPasses++;
      metrics.targetVerifiedBytes += item.bytes();
      return retained;
    } finally {
      metrics.targetVerifyNs += SystemClock.elapsedRealtimeNanos() - started;
    }
  }

  static void verifyStagedBytes(
      InputStream in, long bytes, String expectedSha, BooleanSupplier stopped) throws IOException {
    verifyStagedBytes(in, null, bytes, expectedSha, stopped);
  }

  static void verifyStagedBytes(
      InputStream in, OutputStream output, long bytes, String expectedSha, BooleanSupplier stopped)
      throws IOException {
    if (!expectedSha.equals(hash(in, output, bytes, stopped)))
      throw new Failure("写真の読み戻しがオリジナルと一致しません。", FailureReason.SHA_MISMATCH);
  }

  private PhotoIdentity logicalIdentity(Media media) throws IOException {
    MediaRevision revision = null;
    if (!PhotoStorage.PRIMARY.equals(media.volume()) && media.hasGenerationIdentity()) {
      String epoch = LegacyArchiveMoveProof.epoch(context, media.volume());
      revision =
          new MediaRevision(
              media.uri(), epoch, media.generationAdded(), media.generationModified());
    }
    return PhotoRepository.moveIdentity(context, store, media.photo(revision));
  }

  private void relocateForMove(
      PhotoMoveStore.Item item,
      String volume,
      BooleanSupplier stopped,
      RunMetrics metrics,
      Map<String, String> cameraEvidence,
      LegacyArchiveMoveProof.Records archive)
      throws IOException {
    long started = SystemClock.elapsedRealtimeNanos();
    try {
      if (item.dualProof() != null) {
        var pair = readPair(item, false);
        if (!pair.ledgerMoved()) {
          if (!ledger.relocateSelected(pair.contents(), pair.target(), pair.references()))
            throw archiveMismatch(FailureReason.HISTORY_RELOCATION);
          faults.after(Boundary.PAIRED_LEDGER_UPDATED);
          pair = readPair(item, false);
          if (!pair.ledgerMoved()) throw archiveMismatch(FailureReason.HISTORY_RELOCATION);
        }
        if (!pair.historyMoved()) {
          Media source = requireHistoricalSource(item, cameraEvidence, archive, stopped);
          verify(
              source.uri(),
              item.bytes(),
              item.proofSha(),
              true,
              stopped,
              FailureReason.SOURCE_IDENTITY);
          Media target =
              verifyTarget(
                  Uri.parse(item.target()), item.bytes(), item.proofSha(), true, stopped, metrics);
          requirePinnedMetadata(requireSource(item), target, volume);
          requireHistoricalEpoch(item);
          pair = readPair(item, false);
          if (!pair.ledgerMoved()) throw archiveMismatch(FailureReason.HISTORY_RELOCATION);
          Media current = requireOwned(target.uri());
          if (current.pending()) throw targetChanged();
          requireTargetRevision(item, current, volume);
          requirePairedTargetAlias(item, current);
          if (!pair.historyMoved()
              && !history.relocateSelected(pair.history(), pair.target(), pair.references()))
            throw archiveMismatch(FailureReason.HISTORY_RELOCATION);
        }
        if (!readPair(item, false).bothMoved())
          throw archiveMismatch(FailureReason.HISTORY_RELOCATION);
      } else if (!relocate(item, false)) {
        throw new Failure("取り込みの記録を確認できません。元の写真を保持しました。", FailureReason.HISTORY_RELOCATION);
      }
    } finally {
      metrics.historyNs += SystemClock.elapsedRealtimeNanos() - started;
    }
  }

  private boolean relocate(PhotoMoveStore.Item item, boolean reset) {
    if (staged != null) return !reset && ledger.relocateStaged(staged, item.target());
    if (item.ordinaryLegacyFolder()) {
      String original = ordinaryOriginalHistoryUri(item);
      return history.relocate(
          reset ? item.target() : original,
          null,
          reset ? original : item.target(),
          item.legacyIds());
    }
    String from = reset ? item.target() : item.source();
    String alias = reset ? null : item.sourceAlias();
    String to = reset ? item.source() : item.target();
    if (item.hasHistoricalProof()) {
      if (item.dualProof() != null
          || item.expectedSha() != null
          || !Long.toString(item.historyId()).equals(item.legacyIds())) return false;
      if (reset && item.sourceAlias() != null) to = item.sourceAlias();
      return history.relocate(from, alias, to, item.legacyIds());
    }
    boolean ledgerSaved = ledger.relocate(from, alias, to, item.expectedSha());
    boolean legacySaved = history.relocate(from, alias, to, item.legacyIds());
    return ledgerSaved || legacySaved;
  }

  /** Stops the batch without deleting an original or a verified replacement. */
  PhotoMoveStore.Batch abandon() throws IOException {
    PhotoMoveStore.Batch batch = store.batch();
    if (batch == null) throw new Failure("終了できる移動がありません。");
    PhotoMoveStore.Item item = store.next();
    String identity = null;
    if (item != null) {
      requireDualWitness(item);
      if (item.scopedLegacyMove()) {
        if (!E2SyncJob.ORIGINALS.tryLock()) throw new Failure("端末の容量整理が終わってから移動を終了してください。");
        try {
          requireScopedSourceEpoch(item);
          if (item.stage() < PhotoMoveState.UPDATING_HISTORY)
            return abandonBeforeHistory(item, batch.volume());
          if (item.dualProof() != null) return abandonPair(item, batch.volume());
          if (item.ordinaryLegacyFolder()) return abandonOrdinaryLegacyFolder(item, batch);
          boolean rollback = abandonHistorical(item);
          return store.abandonHistorical(rollback ? item : null);
        } finally {
          E2SyncJob.ORIGINALS.unlock();
        }
      }
      if (item.stage() == PhotoMoveState.COPYING) {
        discardIncomplete(item, batch.volume());
      } else if (item.hasHistoricalProof() && item.stage() >= PhotoMoveState.UPDATING_HISTORY) {
        if (!E2SyncJob.ORIGINALS.tryLock()) throw new Failure("端末の容量整理が終わってから移動を終了してください。");
        try {
          boolean rollback = abandonHistorical(item);
          return store.abandonHistorical(rollback ? item : null);
        } finally {
          E2SyncJob.ORIGINALS.unlock();
        }
      } else if (item.stage() == PhotoMoveState.UPDATING_HISTORY) {
        if (intactSource(item)) {
          relocate(item, true);
        } else {
          // Complete the reference swap if the only verifiable copy is already at the destination.
          Media replacement =
              verify(
                  Uri.parse(item.target()),
                  item.bytes(),
                  item.sha(),
                  true,
                  () -> false,
                  FailureReason.TARGET_PIN);
          if (!relocate(item, false)) throw new Failure("取り込みの記録を確認できません。");
          store.remapped(item, replacement.photo(), item.identity());
        }
      } else if (item.stage() == PhotoMoveState.REMAPPED && !publishedReplacement(item)) {
        if (!intactSource(item)) throw new Failure("元の写真と移動先を確認できません。保存先を接続してから再試行してください。");
        relocate(item, true);
        identity = galleryUri(Uri.parse(item.target())).toString();
      }
    }
    store.abandon(identity);
    return batch;
  }

  private PhotoMoveStore.Batch abandonBeforeHistory(PhotoMoveStore.Item item, String volume)
      throws IOException {
    requireUnpairedLegacyFolder(item);
    checkUnmovedHistoryForEnd(item);
    Media source = requireIntactSourceForEnd(item);
    if (item.stage() == PhotoMoveState.COPYING) {
      discardScopedPending(item, source, volume);
    } else if (item.target() != null) {
      Uri targetUri = Uri.parse(item.target());
      Media target = find(targetUri, FailureReason.TARGET_PIN);
      if (target != null) {
        Media verified =
            verify(
                targetUri,
                item.bytes(),
                item.sha(),
                !target.pending(),
                () -> false,
                FailureReason.TARGET_PIN);
        // VERIFIED has a pending revision only. Publication without a durable new revision is
        // ambiguous.
        requirePinnedPending(item, verified, source, volume);
        requireTargetRevision(item, verified, volume);
      }
    }
    requireSource(item);
    if (item.hasHistoricalProof()) requireHistoricalEpoch(item);
    checkUnmovedHistoryForEnd(item);
    return store.abandonHistorical(item);
  }

  private void checkUnmovedHistoryForEnd(PhotoMoveStore.Item item) throws IOException {
    if (item.dualProof() != null) readPair(item, true);
    else if (item.ordinaryLegacyFolder())
      requireOrdinaryHistory(item, ordinaryOriginalHistoryUri(item));
    else if (history.containsMoveEvidence(item.historyId()))
      requireHistoricalHistory(item, ledger.importDestinations());
  }

  private Media requireIntactSourceForEnd(PhotoMoveStore.Item item) throws IOException {
    Media source = requireSource(item);
    if (item.hasHistoricalProof()) {
      requireHistoricalEpoch(item);
      if (!historicalAliasMatches(source, FailureReason.SOURCE_ALIAS))
        throw archiveMismatch(FailureReason.SOURCE_ALIAS);
      if (!Objects.equals(store.completed(item.historyId()), item.sourceProof())
          || item.sourceProof() != null && !matchesCompleted(item.sourceProof(), source))
        throw archiveMismatch(FailureReason.COMPLETED_PROOF);
      if (item.sha() != null && !item.proofSha().equals(item.sha()))
        throw archiveMismatch(FailureReason.SHA_MISMATCH);
    }
    String sha = item.hasHistoricalProof() ? item.proofSha() : item.sha();
    if (sha == null) {
      // A not-yet-copied item has no SHA. Confirm complete readability of the exact original.
      try (InputStream input = original(source.uri())) {
        hash(input, null, item.bytes(), () -> false);
      }
    } else {
      verify(source.uri(), item.bytes(), sha, true, () -> false, FailureReason.SOURCE_IDENTITY);
    }
    return requireSource(item);
  }

  private PhotoMoveStore.Batch abandonOrdinaryLegacyFolder(
      PhotoMoveStore.Item item, PhotoMoveStore.Batch batch) throws IOException {
    requireUnpairedLegacyFolder(item);
    Uri sourceUri = Uri.parse(item.source());
    Uri targetUri = Uri.parse(item.target());
    Media source = find(sourceUri, FailureReason.SOURCE_IDENTITY);
    boolean updatingHistory = item.stage() == PhotoMoveState.UPDATING_HISTORY;
    if (updatingHistory && source == null) throw archiveMismatch(FailureReason.SOURCE_IDENTITY);
    Media target = find(targetUri, FailureReason.TARGET_PIN);
    requireTargetAllocation(item, batch.volume());
    if (target != null) requireTargetRevision(item, target, batch.volume());
    if (updatingHistory || target == null) {
      if (source == null) throw archiveMismatch(FailureReason.SOURCE_IDENTITY);
      requireSource(item);
      verify(sourceUri, item.bytes(), item.sha(), true, () -> false, FailureReason.SOURCE_IDENTITY);
      requireSource(item);
      if (target == null && find(targetUri, FailureReason.TARGET_PIN) != null)
        throw targetChanged();
      if (!updatingHistory) store.requireRollbackBinding(item);
      requireUnpairedLegacyFolder(item);
      String original = ordinaryOriginalHistoryUri(item);
      requireOrdinaryHistory(item, original, item.target());
      history.relocate(item.target(), null, original, item.legacyIds());
      requireOrdinaryHistory(item, original);
      return store.abandonHistorical(item);
    }
    Media verified =
        verify(targetUri, item.bytes(), item.sha(), true, () -> false, FailureReason.TARGET_PIN);
    requireMoveTargetFolder(item, verified);
    requireTargetRevision(item, verified, batch.volume());
    requireMoveBinding(item, verified);
    PhotoRepository.Photo retainedSource = null;
    if (source != null) {
      requireSource(item);
      verify(sourceUri, item.bytes(), item.sha(), true, () -> false, FailureReason.SOURCE_IDENTITY);
      retainedSource = requireSource(item).photo();
    }
    requireOrdinaryHistory(item, item.target());
    return store.abandonKeepingOrdinaryTarget(item, retainedSource);
  }

  private PhotoMoveStore.Batch abandonPair(PhotoMoveStore.Item item, String volume)
      throws IOException {
    Uri sourceUri = Uri.parse(item.source());
    Media source = find(sourceUri, FailureReason.SOURCE_IDENTITY);
    requireHistoricalEpoch(item);
    if (!Objects.equals(store.completed(item.historyId()), item.sourceProof()))
      throw archiveMismatch(FailureReason.COMPLETED_PROOF);
    var pair = readPair(item, true);
    if (source == null) {
      if (item.stage() != PhotoMoveState.REMAPPED)
        throw archiveMismatch(FailureReason.SOURCE_IDENTITY);
      var target =
          verify(
              Uri.parse(item.target()),
              item.bytes(),
              item.proofSha(),
              true,
              () -> false,
              FailureReason.TARGET_PIN);
      requireTargetRevision(item, target, volume);
      requireMoveTargetFolder(item, target);
      requireHistoricalDestination(item, target);
      pair = readPair(item, true);
      if (pair.contents() != null && !pair.ledgerMoved()
          || pair.history() != null && !pair.historyMoved())
        throw archiveMismatch(FailureReason.HISTORY_RELOCATION);
      if (pair.bothMoved()) store.completeHistorical(item);
      else store.finishWithoutHistory(item);
      return store.abandonHistorical(null);
    }

    requirePairedRollbackSource(item, sourceUri);

    // A missing destination is safe for rollback if both its exact and aggregate checks agree.
    requireTargetAllocation(item, volume);
    Media target = find(Uri.parse(item.target()), FailureReason.TARGET_PIN);
    Media alias =
        queryOne(Uri.parse(pair.references()[3]), queryArgs(null, null), FailureReason.TARGET_PIN);
    if (!Objects.equals(target, alias)) throw targetChanged();
    if (target != null) requireTargetRevision(item, target, volume);
    if (item.stage() == PhotoMoveState.REMAPPED) store.requireRollbackBinding(item);
    pair = readPair(item, true);
    if (pair.historyMoved()) {
      if (!history.relocateSelected(pair.history(), pair.original(), pair.references()))
        throw archiveMismatch(FailureReason.HISTORY_RELOCATION);
      faults.after(Boundary.PAIRED_HISTORY_ROLLED_BACK);
      requirePairedRollbackSource(item, sourceUri);
      if (item.stage() == PhotoMoveState.REMAPPED) store.requireRollbackBinding(item);
      pair = readPair(item, true);
      if (pair.historyMoved()) throw archiveMismatch(FailureReason.HISTORY_RELOCATION);
    }
    if (pair.ledgerMoved()
        && !ledger.relocateSelected(pair.contents(), pair.original(), pair.references()))
      throw archiveMismatch(FailureReason.HISTORY_RELOCATION);
    pair = readPair(item, true);
    if (pair.historyMoved() || pair.ledgerMoved())
      throw archiveMismatch(FailureReason.HISTORY_RELOCATION);
    requirePairedRollbackSource(item, sourceUri);
    return store.abandonHistorical(item);
  }

  private void requirePairedRollbackSource(PhotoMoveStore.Item item, Uri sourceUri)
      throws IOException {
    Media source = requireSource(item);
    if (!source.hasGenerationIdentity()
        || !historicalAliasMatches(source, FailureReason.SOURCE_ALIAS)
        || item.sourceProof() != null && !matchesCompleted(item.sourceProof(), source))
      throw archiveMismatch(FailureReason.SOURCE_IDENTITY);
    verify(
        sourceUri, item.bytes(), item.proofSha(), true, () -> false, FailureReason.SOURCE_IDENTITY);
    source = requireSource(item);
    requireHistoricalEpoch(item);
    if (!historicalAliasMatches(source, FailureReason.SOURCE_ALIAS))
      throw archiveMismatch(FailureReason.SOURCE_ALIAS);
  }

  private void discardScopedPending(PhotoMoveStore.Item item, Media source, String volume)
      throws IOException {
    if (item.target() == null) {
      var pending =
          queryOne(
              MediaStore.Images.Media.getContentUri(volume),
              queryArgs(
                  DISPLAY_NAME
                      + "=? AND "
                      + RELATIVE_PATH
                      + "=? AND "
                      + OWNER_PACKAGE_NAME
                      + "=? AND "
                      + IS_PENDING
                      + "=1",
                  new String[] {item.token(), targetFolder(source), context.getPackageName()}),
              FailureReason.TARGET_PIN);
      if (pending != null)
        throw targetChanged(); // Resume can attach it after rechecking its birth.
      return;
    }
    Uri uri = Uri.parse(item.target());
    Media pending = find(uri, FailureReason.TARGET_PIN);
    if (pending == null) return;
    String sourceSha = item.hasHistoricalProof() ? item.proofSha() : item.sha();
    try (var retained = openVerifiedMoveFile(source.uri(), item.bytes(), sourceSha, () -> false)) {
      requirePinnedPending(item, pending, source, volume);
      if (item.sha() == null) {
        inspectPendingCopy(item, source, uri, volume, () -> false, false);
      } else {
        pending =
            verify(uri, item.bytes(), item.sha(), false, () -> false, FailureReason.TARGET_PIN);
        requirePinnedPending(item, pending, source, volume);
      }
      requireSource(item);
      checkUnmovedHistoryForEnd(item);
      Bundle expected =
          queryArgs(
              GENERATION_ADDED
                  + "=? AND "
                  + GENERATION_MODIFIED
                  + "=? AND "
                  + OWNER_PACKAGE_NAME
                  + "=? AND "
                  + DISPLAY_NAME
                  + "=? AND "
                  + RELATIVE_PATH
                  + "=? AND "
                  + IS_PENDING
                  + "=1 AND "
                  + IS_TRASHED
                  + "=0",
              new String[] {
                Long.toString(pending.generationAdded()),
                Long.toString(pending.generationModified()),
                context.getPackageName(),
                item.token(),
                targetFolder(source)
              });
      retained.requireLinked(resolver);
      retained.requireUnchanged();
      if (resolver.delete(uri, expected) != 1 || find(uri, FailureReason.TARGET_PIN) != null)
        throw targetChanged();
    }
  }

  private boolean abandonHistorical(PhotoMoveStore.Item item) throws IOException {
    boolean sourcePresent = find(Uri.parse(item.source()), FailureReason.SOURCE_IDENTITY) != null;
    boolean historyPresent = history.containsMoveEvidence(item.historyId());
    if (!sourcePresent) {
      if (item.scopedLegacyMove() && item.stage() != PhotoMoveState.REMAPPED)
        throw archiveMismatch(FailureReason.SOURCE_IDENTITY);
      Media verified =
          verify(
              Uri.parse(item.target()),
              item.bytes(),
              item.proofSha(),
              true,
              () -> false,
              FailureReason.TARGET_PIN);
      if (historyPresent) {
        finishHistoricalMove(item, verified, ledger.importDestinations());
      } else {
        // The surviving target keeps its logical identity. An erased history grants no completed
        // proof.
        requireHistoricalDestination(item, verified);
        store.finishWithoutHistory(item);
      }
      return false;
    }
    if (historyPresent) requireHistoricalHistory(item, ledger.importDestinations());
    if (item.scopedLegacyMove()) {
      String volume = item.targetPin() == null ? null : item.targetPin().volume();
      requireTargetAllocation(item, volume);
      Media target = find(Uri.parse(item.target()), FailureReason.TARGET_PIN);
      if (target != null) requireTargetRevision(item, target, volume);
      if (item.stage() == PhotoMoveState.REMAPPED) store.requireRollbackBinding(item);
    }
    requireHistoricalEpoch(item);
    // A row at the old URI might have been allocated to another file after deletion.
    if (!Objects.equals(store.completed(item.historyId()), item.sourceProof()))
      throw archiveMismatch(FailureReason.COMPLETED_PROOF);
    if (!item.proofSha().equals(item.sha())) throw archiveMismatch(FailureReason.SHA_MISMATCH);
    if (!intactSource(item)) throw archiveMismatch(FailureReason.SOURCE_IDENTITY);
    requireHistoricalEpoch(item);
    if (historyPresent && !relocate(item, true))
      throw archiveMismatch(FailureReason.HISTORY_RELOCATION);
    return true;
  }

  private void discardIncomplete(PhotoMoveStore.Item item, String volume) throws IOException {
    boolean ori = OriMediaStore.filesUri(item.source());
    if ((item.hasHistoricalProof() || ori)
        && (item.target() == null
            || item.targetPin() == null
            || item.targetPin().generationAdded() == null)) return;
    Uri collection =
        ori
            ? MediaStore.Files.getContentUri(volume)
            : MediaStore.Images.Media.getContentUri(volume);
    if (!MediaStore.getExternalVolumeNames(context).contains(volume)) return;
    Media pending =
        queryOne(
            collection,
            queryArgs(
                DISPLAY_NAME + "=? AND " + IS_PENDING + "=1 AND " + OWNER_PACKAGE_NAME + "=?",
                new String[] {item.token(), context.getPackageName()}),
            FailureReason.TARGET_PIN);
    if (pending == null
        || !owned(pending)
        || !pending.pending()
        || !volume.equals(pending.volume())) return;
    if (item.target() != null && !item.target().equals(pending.uri().toString())) return;
    String selection =
        DISPLAY_NAME + "=? AND " + IS_PENDING + "=1 AND " + OWNER_PACKAGE_NAME + "=?";
    String[] args = {item.token(), context.getPackageName()};
    if (item.hasHistoricalProof() || ori) {
      try {
        requireTargetBirth(item, pending, volume);
      } catch (Failure unproven) {
        return;
      }
      selection += " AND " + GENERATION_ADDED + "=? AND " + IS_TRASHED + "=0";
      args =
          new String[] {
            item.token(), context.getPackageName(), item.targetPin().generationAdded().toString()
          };
    }
    if (resolver.delete(pending.uri(), queryArgs(selection, args)) != 1)
      throw new Failure("未完了のコピーを片付けられません。保存先を確認してください。");
  }

  private boolean intactSource(PhotoMoveStore.Item item) {
    try {
      Media source = requireSource(item);
      Media verified =
          verify(
              source.uri(),
              item.bytes(),
              item.sha(),
              true,
              () -> false,
              FailureReason.SOURCE_IDENTITY);
      return !item.hasHistoricalProof()
          || source.version().equals(verified.version())
              && source.hasGenerationIdentity()
              && verified.hasGenerationIdentity()
              && historicalAliasMatches(verified, FailureReason.SOURCE_ALIAS);
    } catch (IOException | RuntimeException unavailable) {
      return false;
    }
  }

  private boolean publishedReplacement(PhotoMoveStore.Item item) {
    try {
      verify(
          Uri.parse(item.target()),
          item.bytes(),
          item.sha(),
          true,
          () -> false,
          FailureReason.TARGET_PIN);
      return true;
    } catch (IOException | RuntimeException unavailable) {
      return false;
    }
  }

  static Uri galleryUri(Uri image) {
    String volume = PhotoStorage.volumeOf(image);
    return ContentUris.withAppendedId(
        MediaStore.Files.getContentUri(PhotoStorage.PRIMARY.equals(volume) ? "external" : volume),
        ContentUris.parseId(image));
  }

  private boolean publishedTargetAbsent(PhotoMoveStore.Item item) throws IOException {
    try {
      return find(Uri.parse(item.target()), FailureReason.TARGET_PIN) == null;
    } catch (Failure | RuntimeException unavailable) {
      targetDiagnostic = TargetDiagnostic.TARGET_LOOKUP_FAILED;
      throw unavailable;
    }
  }

  private PhotoMoveStore.Item restartMissingPublication(
      PhotoMoveStore.Item item,
      Media source,
      String volume,
      BooleanSupplier stopped,
      RunMetrics metrics)
      throws IOException {
    var pin = item.targetPin();
    var previous = PhotoMoveRevision.decodePublished(pin.version());
    Uri target = Uri.parse(item.target());
    if (previous == null
        || pin.binding() != null
        || item.identity() == null
        || !staged.storedSha().equals(item.sha())
        || !volume.equals(MediaStore.getVolumeName(target))
        || !Objects.equals(pin.generationAdded(), previous.generationAdded())
        || !Objects.equals(pin.generationModified(), previous.generationModified())
        || previous.bytes() != item.bytes()
        || !previous.path().equals(targetFolder(source))
        || !previous.mime().equals(source.mime())
        || !OriMediaStore.publishedNameMatches(source.name(), previous.name()))
      throw publishedTargetFailure(TargetDiagnostic.TARGET_RECORD_CONFLICT);
    if (!ledger.stagedReceiptAt(staged, item.source()))
      throw publishedTargetFailure(TargetDiagnostic.TARGET_RECEIPT_CHANGED);
    check(stopped);
    long started = SystemClock.elapsedRealtimeNanos();
    VerifiedStagedFile original;
    try {
      original = openVerifiedStagedFile(source.uri(), item, stopped);
    } finally {
      metrics.sourceVerifyNs += SystemClock.elapsedRealtimeNanos() - started;
    }
    try (original) {
      requireTargetAllocation(item, volume);
      // The Images URI may vanish while the file is reclassified or indexed under another ID.
      // Any conflicting row or visible file vetoes a new allocation. Never adopt it by name.
      Bundle args =
          queryArgs(
              _ID + "=? OR (" + RELATIVE_PATH + "=? AND " + DISPLAY_NAME + "=?)",
              new String[] {
                Long.toString(ContentUris.parseId(target)), previous.path(), previous.name()
              });
      boolean conflict;
      try (Cursor rows = mediaQuery.query(MediaStore.Files.getContentUri(volume), COLUMNS, args)) {
        conflict = moveToOnlyMediaRow(rows, FailureReason.TARGET_PIN);
      } catch (Failure | RuntimeException unavailable) {
        targetDiagnostic = TargetDiagnostic.TARGET_LOOKUP_FAILED;
        throw unavailable;
      }
      if (conflict) throw publishedTargetFailure(TargetDiagnostic.TARGET_RECORD_CONFLICT);
      var root = PhotoStorage.requireWritable(context, volume);
      var file = new java.io.File(new java.io.File(root, previous.path()), previous.name());
      try {
        Os.lstat(file.getAbsolutePath());
        throw publishedTargetFailure(TargetDiagnostic.TARGET_FILE_PRESENT);
      } catch (ErrnoException error) {
        if (error.errno != OsConstants.ENOENT)
          throw publishedTargetFailure(TargetDiagnostic.TARGET_PATH_UNAVAILABLE);
      }
      requireSource(item);
      original.requireLinked(resolver);
      if (!publishedTargetAbsent(item))
        throw publishedTargetFailure(TargetDiagnostic.TARGET_RECORD_CONFLICT);
      requireTargetAllocation(item, volume);
      if (!ledger.stagedReceiptAt(staged, item.source()))
        throw publishedTargetFailure(TargetDiagnostic.TARGET_RECEIPT_CHANGED);
      check(stopped);
      store.restartStagedCopy(
          item,
          staged.id(),
          moveToken(source),
          new PhotoMoveStore.TargetPin(volume, pin.epoch(), null, null, null));
      return store.next();
    }
  }

  private PhotoMoveStore.Item restartAbsentStagedTarget(
      PhotoMoveStore.Item item, Media source, String volume, BooleanSupplier stopped)
      throws IOException {
    // Before history changes, a missing allocation can be replaced on the same authorized
    // volume. Recheck absence after proving the exact original and never touch a recycled row.
    requireTargetAllocation(item, volume);
    verify(
        source.uri(),
        item.bytes(),
        staged.storedSha(),
        true,
        stopped,
        FailureReason.SOURCE_IDENTITY);
    requireSource(item);
    requireTargetAllocation(item, volume);
    if (find(Uri.parse(item.target()), FailureReason.TARGET_PIN) != null) throw targetChanged();
    if (!ledger.stagedReceiptAt(staged, item.source()))
      throw new Failure("内部ストレージの取り込み記録が変わりました。", FailureReason.HISTORY_RELOCATION);
    check(stopped);
    store.restartStagedCopy(
        item,
        staged.id(),
        moveToken(source),
        new PhotoMoveStore.TargetPin(volume, item.targetPin().epoch(), null, null, null));
    return store.next();
  }

  private static String moveToken(Media original) {
    return "__loupe_move_"
        + UUID.randomUUID()
        + (OriMediaStore.filesUri(original.uri().toString())
            ? ".orf"
            : original.name().substring(original.name().lastIndexOf('.')));
  }

  private Uri pendingTarget(
      PhotoMoveStore.Item item, Media source, String volume, BooleanSupplier stopped)
      throws IOException {
    var pin = item.targetPin();
    boolean pinned =
        staged != null
            || item.hasHistoricalProof()
            || OriMediaStore.filesUri(item.source())
            || item.scopedLegacyMove();
    if (pinned) requireTargetAllocation(item, volume);
    if (item.target() != null) {
      Uri target = Uri.parse(item.target());
      Media previous = find(target, FailureReason.TARGET_PIN);
      if (previous != null) {
        requirePending(previous, item, source, volume);
        if (pinned) requireTargetBirth(item, previous, volume);
        return target;
      }
      if (staged != null) {
        item = restartAbsentStagedTarget(item, source, volume, stopped);
        pin = item.targetPin();
      } else if (pinned) {
        throw targetChanged();
      }
    }
    if (pin != null && pin.generationAdded() != null) throw targetChanged();
    PhotoStorage.requireSpace(context, volume, source.bytes());
    boolean ori = OriMediaStore.filesUri(item.source());
    Uri images = MediaStore.Images.Media.getContentUri(volume);
    Uri collection = ori ? MediaStore.Files.getContentUri(volume) : images;
    String selection =
        DISPLAY_NAME + "=? AND " + RELATIVE_PATH + "=? AND " + OWNER_PACKAGE_NAME + "=?";
    if (pinned) selection += " AND " + IS_PENDING + "=1 AND " + IS_TRASHED + "=0";
    Media previous =
        queryOne(
            collection,
            queryArgs(
                selection,
                new String[] {item.token(), targetFolder(source), context.getPackageName()}),
            FailureReason.TARGET_PIN);
    Uri target;
    if (previous == null) {
      ContentValues values = new ContentValues();
      values.put(DISPLAY_NAME, item.token());
      values.put(RELATIVE_PATH, targetFolder(source));
      values.put(MIME_TYPE, ori ? OriMediaStore.PENDING_MIME : source.mime());
      putCaptureDate(
          values, source.taken(), source.takenKnown(), OriMediaStore.filesUri(item.source()));
      values.put(IS_PENDING, 1);
      if (pinned) requireTargetAllocation(item, volume);
      target = resolver.insert(images, values);
      if (target == null) throw new Failure("移動先に写真を作れません。");
      if (ori) target = OriMediaStore.uri(target);
      faults.after(Boundary.INSERTED);
      previous = requireOwned(target);
    } else {
      target = previous.uri();
    }
    requirePending(previous, item, source, volume);
    if (pinned) {
      requireTargetAllocation(item, volume);
      if (!previous.hasGenerationIdentity()) throw targetChanged();
      pin = pin.attach(previous.generationAdded());
    }
    store.attach(item, target.toString(), pin);
    faults.after(Boundary.ATTACHED);
    return target;
  }

  static void putCaptureDate(ContentValues values, long taken, boolean known, boolean ori) {
    if (!ori || known) values.put(DATE_TAKEN, taken);
  }

  private void requirePending(Media target, PhotoMoveStore.Item item, Media source, String volume)
      throws IOException {
    if (!owned(target)
        || !target.pending()
        || target.trashed()
        || !volume.equals(target.volume())
        || !item.token().equals(target.name())
        || !Objects.equals(targetFolder(source), target.path()))
      throw new Failure("移動先のファイルを確認できません。", FailureReason.TARGET_PIN);
  }

  private boolean owned(Media media) {
    return media != null && context.getPackageName().equals(media.owner());
  }

  private boolean eligible(Media media) {
    return media != null && sourceIssue(media) == null;
  }

  private Reason sourceIssue(Media media) {
    if (media.owner() == null) return Reason.OWNER_UNKNOWN;
    if (!owned(media)) return Reason.OTHER_OWNER;
    if (media.pending()) return Reason.PENDING;
    if (media.trashed()) return Reason.TRASHED;
    if (media.bytes() <= 0) return Reason.SIZE_UNKNOWN;
    boolean legacy = legacyFolder(media.path());
    if (media.path() == null
        || legacy
            && (!PhotoStorage.PRIMARY.equals(media.volume()) || moveFolder(media.path()) == null)
        || !legacy && !media.path().startsWith("Pictures/CameraSync/"))
      return Reason.UNSUPPORTED_FOLDER;
    if (media.name() == null
        || !RawFormats.accepts(media.name())
        || media.mime() == null
        || legacy && !isJpeg(media)) return Reason.UNSUPPORTED_FORMAT;
    return null;
  }

  private static boolean isJpeg(Media media) {
    return "image/jpeg".equals(media.mime())
        && media.name() != null
        && "image/jpeg".equals(RawFormats.mime(media.name()))
        && !OriMediaStore.filesUri(media.uri().toString());
  }

  private static String targetFolder(Media source) {
    return legacyFolder(source.path()) ? moveFolder(source.path()) : source.path();
  }

  private static boolean legacyFolder(String path) {
    return path != null && path.startsWith("pictures/CameraSync/");
  }

  static String moveFolder(String path) {
    if (path == null || !legacyFolder(path) && !path.startsWith("Pictures/CameraSync/"))
      return null;
    if (path.indexOf('\\') >= 0 || path.chars().anyMatch(Character::isISOControl)) return null;
    String[] parts = path.split("/", -1);
    for (int i = 0; i < parts.length; i++) {
      String part = parts[i];
      if (part.equals(".") || part.equals("..") || part.isEmpty() && i + 1 < parts.length)
        return null;
    }
    return legacyFolder(path) ? "P" + path.substring(1) : path;
  }

  static boolean legacyFolderVersion(String version) {
    return version != null && legacyFolder(originalFolder(version));
  }

  static boolean validLegacyFolderSource(String uri, String version, long bytes) {
    if (!legacyFolderVersion(version)
        || uri == null
        || !CameraImportHistoryPlan.validUri(uri)
        || !PhotoStorage.PRIMARY.equals(PhotoStorage.volumeOf(Uri.parse(uri)))) return false;
    String[] fields = version.split("\n", -1);
    int path = fields.length - 8;
    String name = String.join("\n", Arrays.asList(fields).subList(0, path));
    if (moveFolder(fields[path]) == null
        || !"image/jpeg".equals(fields[path + 1])
        || !"image/jpeg".equals(RawFormats.mime(name))) return false;
    try {
      long added = Long.parseLong(fields[path + 6]);
      long modified = Long.parseLong(fields[path + 7]);
      Long.parseLong(fields[path + 3]);
      Long.parseLong(fields[path + 4]);
      Long.parseLong(fields[path + 5]);
      return bytes > 0
          && Long.parseLong(fields[path + 2]) == bytes
          && added >= 0
          && modified >= added;
    } catch (NumberFormatException malformed) {
      return false;
    }
  }

  private static String originalFolder(PhotoMoveStore.Item item) {
    return originalFolder(item.version());
  }

  private static String originalFolder(String version) {
    // Version stores seven fields after the folder; a name itself can contain a newline.
    String[] fields = version.split("\n", -1);
    return fields.length >= 9 ? fields[fields.length - 8] : null;
  }

  private static void requireMoveTargetFolder(PhotoMoveStore.Item item, Media target)
      throws Failure {
    String folder = originalFolder(item);
    if (legacyFolder(folder) && !Objects.equals(moveFolder(folder), target.path()))
      throw targetChanged();
  }

  private static final String ARCHIVE_MISMATCH = "取り込みの記録とバックアップを照合できません。元の写真を保持しました。";

  static Failure archiveMismatch(FailureReason reason) {
    return new Failure(ARCHIVE_MISMATCH, reason);
  }

  private static Failure archiveMismatch(LegacyArchiveMoveProof.Rejection reason, int scans) {
    return new Failure(ARCHIVE_MISMATCH, reason.code(), scans);
  }

  private static String[] moveReferences(PhotoMoveStore.Item item) throws Failure {
    String exact = item.source();
    String alias = aggregate(Uri.parse(exact));
    String target = item.target();
    String targetAlias = target == null ? alias : aggregate(Uri.parse(target));
    if (item.sourceAlias() != null && !alias.equals(item.sourceAlias())
        || target != null && (exact.equals(target) || alias.equals(targetAlias)))
      throw archiveMismatch(FailureReason.SOURCE_ALIAS);
    return new String[] {exact, alias, target == null ? exact : target, targetAlias};
  }

  private PairedMoveHistory readPair(PhotoMoveStore.Item item, boolean allowErased)
      throws IOException {
    String[] references = moveReferences(item);
    var ledgerRows = ledger.moveContents(item.dualProof().contents().sourceSha(), references);
    var historyRows = history.moveEvidenceForSelected(item.historyId(), references);
    return PairedMoveHistory.match(item, allowErased, references, ledgerRows, historyRows);
  }

  private static void requireDualWitness(PhotoMoveStore.Item item) throws Failure {
    if (item.dualProof() == null
        && item.expectedSha() != null
        && legacyFolder(originalFolder(item)))
      throw archiveMismatch(FailureReason.HISTORY_IDENTITY);
  }

  private void requireUnpairedLegacyFolder(PhotoMoveStore.Item item) throws Failure {
    requireDualWitness(item);
    if (item.dualProof() == null
        && legacyFolder(originalFolder(item))
        && !ledger.moveContents(null, moveReferences(item)).isEmpty())
      throw archiveMismatch(FailureReason.LEDGER_OR_HISTORY_CONFLICT);
  }

  private void requirePairedTargetAlias(PhotoMoveStore.Item item, Media target) throws IOException {
    if (item.dualProof() == null) return;
    moveReferences(item);
    if (!historicalAliasMatches(target, FailureReason.TARGET_PIN)) throw targetChanged();
  }

  private void requireScopedSourceEpoch(PhotoMoveStore.Item item) throws IOException {
    if (item.hasHistoricalProof()) {
      requireHistoricalEpoch(item);
      return;
    }
    String volume = PhotoStorage.volumeOf(Uri.parse(item.source()));
    if (item.sourceEpoch() == null
        || !item.sourceEpoch().equals(LegacyArchiveMoveProof.epoch(context, volume)))
      throw archiveMismatch(FailureReason.SOURCE_IDENTITY);
  }

  private void requireHistoricalEpoch(PhotoMoveStore.Item item) throws IOException {
    var sourceProof = item.sourceProof();
    String volume = PhotoStorage.volumeOf(Uri.parse(item.source()));
    String epoch =
        item.dualProof() != null
            ? item.dualProof().epoch()
            : sourceProof == null ? item.archiveProof().epoch() : sourceProof.epoch();
    boolean current = epoch.equals(LegacyArchiveMoveProof.epoch(context, volume));
    if (!current) throw archiveMismatch(LegacyArchiveMoveProof.Rejection.EPOCH, 0);
  }

  private HistoryDb.MoveEvidence requireHistoricalHistory(
      PhotoMoveStore.Item item, Map<String, String> cameraEvidence) throws IOException {
    if (item.dualProof() != null) return readPair(item, false).history();
    String aggregate = aggregate(Uri.parse(item.source()));
    String target = item.stage() >= PhotoMoveState.UPDATING_HISTORY ? item.target() : null;
    String targetAlias = target == null ? null : aggregate(Uri.parse(target));
    if (item.expectedSha() != null
        || !Long.toString(item.historyId()).equals(item.legacyIds())
        || item.sourceAlias() != null && !aggregate.equals(item.sourceAlias()))
      throw archiveMismatch(FailureReason.HISTORY_IDENTITY);
    if (cameraEvidence.containsKey(item.source())
        || cameraEvidence.containsKey(aggregate)
        || target != null
            && (cameraEvidence.containsKey(target) || cameraEvidence.containsKey(targetAlias)))
      throw archiveMismatch(FailureReason.LEDGER_OR_HISTORY_CONFLICT);
    var records = history.moveEvidenceFor(item.source(), aggregate, target, targetAlias);
    if (records.size() != 1) throw archiveMismatch(FailureReason.HISTORY_MISSING_OR_DUPLICATE);
    var record = records.get(0);
    if (record.getId() != item.historyId()
        || !record.getUri().equals(item.source())
            && !record.getUri().equals(item.sourceAlias())
            && !record.getUri().equals(target))
      throw archiveMismatch(FailureReason.HISTORY_IDENTITY);
    if (!item.historyFingerprint().equals(LegacyArchiveMoveProof.historyFingerprint(record)))
      throw archiveMismatch(FailureReason.HISTORY_FINGERPRINT);
    return record;
  }

  private boolean matchesCompleted(PhotoMoveStore.CompletedProof proof, Media source) {
    return proof != null
        && source.hasGenerationIdentity()
        && proof.source().equals(source.uri().toString())
        && proof.volume().equals(source.volume())
        && proof.version().equals(source.version())
        && proof.generationAdded() == source.generationAdded()
        && proof.generationModified() == source.generationModified()
        && proof.bytes() == source.bytes()
        && proof.epoch().equals(LegacyArchiveMoveProof.epoch(context, source.volume()));
  }

  private Media requireHistoricalSource(
      PhotoMoveStore.Item item,
      Map<String, String> cameraEvidence,
      LegacyArchiveMoveProof.Records archive,
      BooleanSupplier stopped)
      throws IOException {
    Media source = requireSource(item);
    var record = requireHistoricalHistory(item, cameraEvidence);
    if (item.dualProof() != null) {
      if (!isJpeg(source)) throw archiveMismatch(FailureReason.SOURCE_IDENTITY);
      requireHistoricalEpoch(item);
    }
    if (!source.hasGenerationIdentity()) throw archiveMismatch(FailureReason.SOURCE_IDENTITY);
    if (!historicalAliasMatches(source, FailureReason.SOURCE_ALIAS))
      throw archiveMismatch(FailureReason.SOURCE_ALIAS);
    if (!Objects.equals(store.completed(item.historyId()), item.sourceProof()))
      throw archiveMismatch(FailureReason.COMPLETED_PROOF);
    if (item.sourceProof() != null) {
      if (!matchesCompleted(item.sourceProof(), source))
        throw archiveMismatch(FailureReason.COMPLETED_PROOF);
    } else if (item.archiveProof() != null) {
      if (!PhotoStorage.PRIMARY.equals(source.volume())
          || item.dualProof() != null
              && (source.taken() <= 0 || source.taken() / 1000 != record.getShot() + 1))
        throw archiveMismatch(FailureReason.SOURCE_IDENTITY);
      var result =
          LegacyArchiveMoveProof.revalidate(
              context,
              archive,
              item.archiveProof(),
              source.photo(),
              source.generationAdded(),
              source.generationModified(),
              record,
              stopped);
      if (result.rejection() != null)
        throw archiveMismatch(result.rejection(), result.scanAttempts());
    } else if (!legacyFolder(source.path()) || !matchesLegacy(source, record)) {
      throw archiveMismatch(FailureReason.HISTORY_IDENTITY);
    }
    return source;
  }

  private static Failure targetChanged() {
    return new Failure("移動先の写真を確認できません。元の写真を保持しました。", FailureReason.TARGET_PIN);
  }

  private Failure publishedTargetFailure(TargetDiagnostic diagnostic) {
    if (staged != null) {
      targetDiagnostic = diagnostic;
      targetRevisionChanges = 0;
    }
    return targetChanged();
  }

  // Called only before staged history relocation, after a stable full readback of the published
  // target. A provider rescan can advance GENERATION_MODIFIED after publication.
  private PhotoMoveStore.Item recheckPublishedGeneration(
      PhotoMoveStore.Item item,
      Media published,
      Media source,
      String volume,
      BooleanSupplier stopped,
      RunMetrics metrics)
      throws IOException {
    var pin = item.targetPin();
    if (!published.revision().onlyGenerationAdvanced(pin.generationModified(), pin.version()))
      return item;
    requireTargetBirth(item, published, volume);
    requirePinnedMetadata(source, published, volume);
    if (pin.binding() != null || !staged.storedSha().equals(item.sha())) throw targetChanged();
    long started = SystemClock.elapsedRealtimeNanos();
    VerifiedStagedFile original;
    try {
      original = openVerifiedStagedFile(source.uri(), item, stopped);
    } finally {
      metrics.sourceVerifyNs += SystemClock.elapsedRealtimeNanos() - started;
    }
    try (original) {
      requireSource(item);
      original.requireLinked(resolver);
      Media current = requireOwned(published.uri());
      requireTargetBirth(item, current, volume);
      if (current.pending() || !published.version().equals(current.version())) {
        recordReadbackChange(published, current);
        throw targetChanged();
      }
      if (!ledger.stagedReceiptAt(staged, item.source()))
        throw new Failure("内部ストレージの取り込み記録が変わりました。", FailureReason.HISTORY_RELOCATION);
      check(stopped);
      return store.refreshStagedRevision(
          item, pin.verified(current.generationModified(), current.version()));
    }
  }

  private void requireTargetAllocation(PhotoMoveStore.Item item, String volume) throws Failure {
    var pin = item.targetPin();
    if (pin == null
        || staged != null && !stagedTargetWritable.getAsBoolean()
        || !volume.equals(pin.volume())
        || !pin.epoch().equals(LegacyArchiveMoveProof.epoch(context, volume))) {
      if (item.stage() == PhotoMoveState.UPDATING_HISTORY)
        throw publishedTargetFailure(TargetDiagnostic.TARGET_ALLOCATION_CHANGED);
      throw targetChanged();
    }
  }

  private void requireTargetBirth(PhotoMoveStore.Item item, Media target, String volume)
      throws Failure {
    requireTargetAllocation(item, volume);
    var pin = item.targetPin();
    if (pin.generationAdded() == null
        || !target.hasGenerationIdentity()
        || !volume.equals(target.volume())
        || !target.uri().toString().equals(item.target())
        || pin.generationAdded() != target.generationAdded()) {
      if (item.stage() == PhotoMoveState.UPDATING_HISTORY)
        throw publishedTargetFailure(TargetDiagnostic.TARGET_BIRTH_CHANGED);
      throw targetChanged();
    }
  }

  private void requireTargetRevision(PhotoMoveStore.Item item, Media target, String volume)
      throws Failure {
    requireTargetBirth(item, target, volume);
    var pin = item.targetPin();
    if (pin.generationModified() == null
        || pin.generationModified() != target.generationModified()
        || !target.version().equals(pin.version())) {
      if (staged != null
          && (item.stage() == PhotoMoveState.VERIFIED && target.pending()
              || item.stage() == PhotoMoveState.UPDATING_HISTORY)) {
        targetDiagnostic = TargetDiagnostic.REVISION_MISMATCH;
        targetRevisionChanges =
            target.revision().differences(pin.generationModified(), pin.version());
      }
      throw targetChanged();
    }
  }

  private void requirePinnedPending(
      PhotoMoveStore.Item item, Media target, Media source, String volume) throws IOException {
    requirePending(target, item, source, volume);
    requireTargetBirth(item, target, volume);
  }

  private static void requirePinnedMetadata(Media source, Media target, String volume)
      throws IOException {
    long taken = source.taken();
    boolean capturePreserved =
        OriMediaStore.filesUri(target.uri().toString())
            ? !target.takenKnown() || source.takenKnown() && source.taken() == target.taken()
            : taken > 0
                ? taken == target.taken()
                : (taken == 0 || taken == -1) && (target.taken() == 0 || target.taken() == -1);
    if (!volume.equals(target.volume())
        || !Objects.equals(targetFolder(source), target.path())
        || !capturePreserved
        || !source.mime().equals(target.mime())
        || !OriMediaStore.publishedNameMatches(source.name(), target.name()))
      throw new Failure("移動先の保存場所または撮影日時が一致しません。元の写真を保持しました。", FailureReason.TARGET_METADATA);
  }

  private PhotoMoveStore.CompletedProof historicalDestination(
      PhotoMoveStore.Item item, Media verified, String epoch) throws IOException {
    if (!eligible(verified)
        || !verified.hasGenerationIdentity()
        || verified.bytes() != item.bytes()
        || !historicalAliasMatches(verified, FailureReason.TARGET_PIN)
        || !epoch.equals(LegacyArchiveMoveProof.epoch(context, verified.volume())))
      throw archiveMismatch(FailureReason.TARGET_PIN);
    return new PhotoMoveStore.CompletedProof(
        item.historyId(),
        verified.uri().toString(),
        verified.volume(),
        epoch,
        verified.generationAdded(),
        verified.generationModified(),
        verified.version(),
        verified.bytes(),
        item.proofSha(),
        item.historyFingerprint(),
        item.dualProof() == null ? null : item.dualProof().contents());
  }

  private static String ordinaryOriginalHistoryUri(PhotoMoveStore.Item item) {
    return item.sourceAlias() == null ? item.source() : item.sourceAlias();
  }

  private void requireOrdinaryHistory(PhotoMoveStore.Item item, String... allowedUris)
      throws IOException {
    var rows = history.moveEvidenceByIds(item.legacyIds());
    if (rows.isEmpty() || rows.size() != item.legacyIds().split(",", -1).length)
      throw archiveMismatch(FailureReason.HISTORY_MISSING_OR_DUPLICATE);
    var locations = Arrays.asList(allowedUris);
    String[] sourceVersion = item.version().split("\n", -1);
    String sourceName =
        String.join("\n", Arrays.asList(sourceVersion).subList(0, sourceVersion.length - 8));
    long taken = Long.parseLong(sourceVersion[sourceVersion.length - 3]);
    for (var row : rows) {
      if (!locations.contains(row.getUri()))
        throw archiveMismatch(FailureReason.HISTORY_RELOCATION);
      if (!matchesOrdinaryHistory(item, sourceName, taken, row))
        throw archiveMismatch(FailureReason.HISTORY_IDENTITY);
    }
    String aggregateSource = aggregate(Uri.parse(item.source()));
    String aggregateTarget = item.target() == null ? null : aggregate(Uri.parse(item.target()));
    for (var row :
        history.moveEvidenceFor(item.source(), aggregateSource, item.target(), aggregateTarget)) {
      if (rows.contains(row)) continue;
      String reference = row.getUri();
      if (Objects.equals(item.target(), reference)
          || Objects.equals(aggregateTarget, reference)
          || matchesOrdinaryHistory(item, sourceName, taken, row))
        throw archiveMismatch(FailureReason.LEDGER_OR_HISTORY_CONFLICT);
    }
  }

  private static boolean matchesOrdinaryHistory(
      PhotoMoveStore.Item item, String name, long taken, HistoryDb.MoveEvidence row) {
    return item.bytes() == row.getBytes()
        && matchesLegacyName(name, row)
        && (row.getShot() <= 0 || taken > 0 && taken / 1000 == row.getShot());
  }

  private void requireRelocatedHistory(PhotoMoveStore.Item item, Map<String, String> cameraEvidence)
      throws IOException {
    if (item.dualProof() != null
        ? !readPair(item, false).bothMoved()
        : !item.target().equals(requireHistoricalHistory(item, cameraEvidence).getUri()))
      throw archiveMismatch(FailureReason.HISTORY_RELOCATION);
  }

  private void finishHistoricalMove(
      PhotoMoveStore.Item item, Media verified, Map<String, String> cameraEvidence)
      throws IOException {
    requireRelocatedHistory(item, cameraEvidence);
    requireHistoricalDestination(item, verified);
    store.completeHistorical(item);
  }

  static Failure bindingChanged() {
    return new Failure("移動先の写真を確認できません。元の写真を保持しました。", FailureReason.TARGET_PIN);
  }

  private void requireMoveBinding(PhotoMoveStore.Item item, Media verified) throws Failure {
    if ((item.dualProof() != null || legacyFolder(originalFolder(item)))
        && !store.hasMoveBinding(item, verified.photo())) throw bindingChanged();
  }

  private void requireHistoricalDestination(PhotoMoveStore.Item item, Media verified)
      throws IOException {
    var destination = item.pendingCompletion();
    if (destination == null
        || !matchesCompleted(destination, verified)
        || !matchesCompleted(destination, requireOwned(verified.uri()))
        || !historicalAliasMatches(verified, FailureReason.TARGET_PIN))
      throw archiveMismatch(FailureReason.TARGET_PIN);
    requireMoveBinding(item, verified);
  }

  private Media requireSource(PhotoMoveStore.Item item) throws IOException {
    Media media = find(Uri.parse(item.source()), FailureReason.SOURCE_IDENTITY);
    if (!eligible(media) || !item.version().equals(media.version()))
      throw new Failure("移動元の写真が変更されたか、読み取れません。", FailureReason.SOURCE_IDENTITY);
    if (staged != null) requireStagedSource(media);
    else if (ledger.protectsStagedPhoto(item.source()) || store.stagedProtects(item.source()))
      throw new Failure("SDカードから取り込んだ写真は、先に外部ストレージへの転送を完了してください。");
    if (item.scopedLegacyMove()) {
      if (!isJpeg(media) || !media.hasGenerationIdentity())
        throw archiveMismatch(FailureReason.SOURCE_IDENTITY);
      if (!historicalAliasMatches(media, FailureReason.SOURCE_ALIAS))
        throw archiveMismatch(FailureReason.SOURCE_ALIAS);
      requireScopedSourceEpoch(item);
    }
    return media;
  }

  boolean currentStagedPair(PhotoMoveStore.Item item) {
    try {
      Media source = requireOwned(Uri.parse(item.source()), FailureReason.SOURCE_IDENTITY);
      Media target = requireOwned(Uri.parse(item.target()));
      if (!item.version().equals(source.version()) || target.pending()) return false;
      requireTargetBirth(item, target, item.targetPin().volume());
      if (item.stage() > PhotoMoveState.VERIFIED)
        requireTargetRevision(item, target, item.targetPin().volume());
      requirePinnedMetadata(source, target, item.targetPin().volume());
      return true;
    } catch (IOException | RuntimeException unavailable) {
      return false;
    }
  }

  record StagedRead(
      Uri canonical,
      Uri document,
      String epoch,
      long added,
      long modified,
      String version,
      long bytes,
      String sha,
      FailureReason reason) {
    Uri uri() {
      return document == null ? canonical : document;
    }
  }

  StagedRead stagedRead(PhotoRepository.Photo photo) throws IOException {
    boolean document = PhotoRepository.cameraSyncDocumentPath(photo.uri) != null;
    String volume;
    String canonical = null;
    String path = null;
    if (document) {
      String id = android.provider.DocumentsContract.getDocumentId(photo.uri);
      volume = id.substring(0, id.indexOf(':')).toLowerCase(Locale.ROOT);
      path = PhotoRepository.cameraSyncDocumentPath(photo.uri);
    } else {
      if (!"media".equals(photo.uri.getAuthority())
          || !photo.folder.startsWith("Pictures/CameraSync/")) return null;
      volume = PhotoStorage.volumeOf(photo.uri);
      canonical =
          (MediaTypes.INSTANCE.isOri(photo.name)
                  ? OriMediaStore.uri(volume, ContentUris.parseId(photo.uri))
                  : ContentUris.withAppendedId(
                      MediaStore.Images.Media.getContentUri(volume),
                      ContentUris.parseId(photo.uri)))
              .toString();
    }
    if ("primary".equals(volume) || PhotoStorage.PRIMARY.equals(volume)) {
      var alias = store.stagedAlias(photo);
      if (alias != null) return retainedSourceRead(photo, document, canonical, alias);
      var read = ledger.stagedReadSource(canonical, path);
      if (read == null) {
        // A completed move writes the permanent alias before acknowledging the queue row.
        alias = store.stagedAlias(photo);
        return alias == null ? null : retainedSourceRead(photo, document, canonical, alias);
      }
      var committed = read.committed();
      if (committed == null) {
        if (!document
            || read.publishing().isEmpty()
            || isPublishingDocument(photo, path, read.publishing())) throw stagedReadChanged();
        alias = store.stagedAlias(photo);
        return alias == null ? null : retainedSourceRead(photo, true, null, alias);
      }
      Media source = requireOwned(Uri.parse(committed.sourceUri()), FailureReason.SOURCE_IDENTITY);
      return sourceRead(
          photo,
          document,
          source,
          committed.epoch(),
          committed.added(),
          committed.modified(),
          committed.bytes(),
          committed.storedSha());
    }
    PhotoMoveStore.StagedAlias retained = null;
    for (var alias : store.stagedDestinations(canonical, volume + ":" + path)) {
      if (isFreshDestination(photo, document, alias)) continue;
      if (retained != null) throw targetChanged();
      retained = alias;
    }
    return retained == null ? null : targetRead(photo, document, retained);
  }

  // Recovery is display-only. Never re-pin a journal row or use this evidence to move,
  // edit, share or delete an original.
  record DisplayTarget(Uri uri, long bytes, String sha, String revision) {}

  DisplayTarget displayTarget(PhotoRepository.Photo photo) throws IOException {
    return displayTarget(photo, null, new RecordEvidence.Trace());
  }

  static Uri reindexedUri(String volume, long id, String name) {
    return name.toLowerCase(Locale.ROOT).endsWith(".ori")
        ? OriMediaStore.uri(volume, id)
        : ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(volume), id);
  }

  DisplayTarget reindexedTarget(
      PhotoMoveStore evidence,
      PhotoRepository.Photo photo,
      ReindexedRecords.Source old,
      RecordEvidence.Trace trace)
      throws IOException {
    PhotoRepository.requireReadableLibraryUri(photo.uri);
    String sha = ReindexedRecords.digest(old, photo, evidence, ledger, trace);
    if (PhotoRepository.cameraSyncDocumentPath(photo.uri) != null) {
      trace.require(
          android.provider.DocumentsContract.isTreeUri(photo.uri)
              && PhotoRepository.currentDocumentMatches(context, photo),
          RecordEvidence.Stage.DOCUMENT);
      return new DisplayTarget(photo.uri, photo.size, sha, photo.snapshotCacheKey());
    }
    trace.require(
        "media".equals(photo.uri.getAuthority())
            && ContentUris.parseId(photo.uri) != ContentUris.parseId(old.uri()),
        RecordEvidence.Stage.MEDIA_CONFLICT);
    String volume = PhotoStorage.volumeOf(photo.uri);
    Uri canonical = reindexedUri(volume, ContentUris.parseId(photo.uri), photo.name);
    trace.require(!ledger.protectsStagedPhoto(canonical.toString()), RecordEvidence.Stage.BUSY);
    Media row = find(canonical, FailureReason.TARGET_PIN);
    trace.require(
        row != null
            && !row.pending()
            && !row.trashed()
            && row.hasGenerationIdentity()
            && volume.equals(row.volume())
            && photo.folder.equals(row.path())
            && photo.name.equals(row.name())
            && row.bytes() == photo.size
            && row.modified() == photo.modified,
        RecordEvidence.Stage.MEDIA_CONFLICT);
    var revision = photo.mediaRevision;
    if (revision != null)
      trace.require(
          revision.canonical().equals(canonical)
              && revision.added() == row.generationAdded()
              && revision.modified() == row.generationModified()
              && revision.epoch().equals(LegacyArchiveMoveProof.epoch(context, volume)),
          RecordEvidence.Stage.PIN);
    return new DisplayTarget(
        MediaStore.setRequireOriginal(canonical), photo.size, sha, row.version());
  }

  DisplayTarget recordTarget(
      PhotoMoveStore evidenceStore,
      PhotoRepository.Photo photo,
      PhotoRecordRecovery.Candidate old,
      RecordEvidence.Trace trace)
      throws IOException {
    var proof = RecordEvidence.resolve(evidenceStore, ledger, old, photo, trace);
    return displayTarget(photo, proof, trace);
  }

  private DisplayTarget displayTarget(
      PhotoRepository.Photo photo, RecordEvidence.Proof proof, RecordEvidence.Trace trace)
      throws IOException {
    trace.stage = RecordEvidence.Stage.SCOPE;
    PhotoRepository.requireReadableLibraryUri(photo.uri);
    String path = PhotoRepository.cameraSyncDocumentPath(photo.uri);
    boolean document = path != null;
    if (photo.isArchived()
        || photo.isVideo()
        || photo.size <= 0
        || (!document && !"media".equals(photo.uri.getAuthority()))) throw targetChanged();
    String volume =
        document
            ? android.provider.DocumentsContract.getDocumentId(photo.uri)
                .split(":", 2)[0]
                .toLowerCase(Locale.ROOT)
            : PhotoStorage.volumeOf(photo.uri);
    if (PhotoStorage.PRIMARY.equals(volume) || "primary".equals(volume)) throw targetChanged();
    if (!document) path = photo.folder + photo.name;
    if (!path.startsWith("Pictures/CameraSync/") || !path.endsWith("/" + photo.name))
      throw targetChanged();
    var matches =
        proof == null
            ? store.stagedDestinations(null, volume + ":" + path)
            : List.of(proof.receipt());
    if (matches.size() != 1) throw targetChanged();
    var receipt = matches.get(0);
    long expectedBytes = proof == null ? receipt.bytes() : proof.bytes();
    String expectedSha = proof == null ? receipt.sha() : proof.sha();
    Uri canonical = Uri.parse(receipt.target());
    trace.stage = RecordEvidence.Stage.BUSY;
    if (ledger.protectsStagedPhoto(receipt.target())) throw new InterruptedIOException("転送待ち");
    trace.stage = RecordEvidence.Stage.RECEIPT;
    if (!volume.equals(receipt.pin().volume())
        || !volume.equals(PhotoStorage.volumeOf(canonical))
        || expectedBytes != photo.size
        || expectedSha == null
        || !expectedSha.matches("[0-9a-f]{64}")) throw targetChanged();
    trace.stage = document ? RecordEvidence.Stage.DOCUMENT : RecordEvidence.Stage.MEDIA_CONFLICT;
    if (document) {
      if (!android.provider.DocumentsContract.isTreeUri(photo.uri)
          || !PhotoRepository.currentDocumentMatches(context, photo)) throw targetChanged();
    } else if (ContentUris.parseId(photo.uri) != ContentUris.parseId(canonical))
      throw mediaConflict(trace, Detail.MEDIA_ID);
    trace.stage = RecordEvidence.Stage.MEDIA_QUERY;
    Media row = find(canonical, FailureReason.TARGET_PIN);
    trace.stage = RecordEvidence.Stage.MEDIA_CONFLICT;
    if (proof != null && receipt.sha() == null) {
      // The ledger may be rebound to a reused URI. Require the original live publication.
      var pin = receipt.pin();
      trace.require(
          row != null
              && row.hasGenerationIdentity()
              && pin.epoch() != null
              && pin.epoch().equals(LegacyArchiveMoveProof.epoch(context, volume))
              && pin.generationAdded() == row.generationAdded()
              && pin.generationModified() == row.generationModified()
              && row.version().equals(pin.version()),
          RecordEvidence.Stage.PIN);
    }
    // A granted tree can still expose a RAW that is no longer indexed by MediaStore.
    if (row == null && !document) throw mediaConflict(trace, Detail.MEDIA_MISSING);
    if (row != null) {
      var issue = sourceIssue(row);
      if (issue != null) {
        var detail =
            switch (issue) {
              case OWNER_UNKNOWN -> Detail.MEDIA_OWNER_UNKNOWN;
              case OTHER_OWNER -> Detail.MEDIA_OTHER_OWNER;
              case PENDING -> Detail.MEDIA_PENDING;
              case TRASHED -> Detail.MEDIA_TRASHED;
              case SIZE_UNKNOWN -> Detail.MEDIA_SIZE_UNKNOWN;
              case UNSUPPORTED_FOLDER -> Detail.MEDIA_FOLDER;
              case UNSUPPORTED_FORMAT -> Detail.MEDIA_FORMAT;
              default -> throw targetChanged();
            };
        throw mediaConflict(trace, detail);
      }
      if (!volume.equals(row.volume())) throw mediaConflict(trace, Detail.MEDIA_VOLUME);
      if (!(row.path() + row.name()).equals(path)) throw mediaConflict(trace, Detail.MEDIA_PATH);
      if (row.bytes() != photo.size) throw mediaConflict(trace, Detail.MEDIA_SIZE);
    }
    return new DisplayTarget(
        document ? photo.uri : MediaStore.setRequireOriginal(canonical),
        expectedBytes,
        expectedSha,
        row == null ? null : row.version());
  }

  private static Failure mediaConflict(RecordEvidence.Trace trace, Detail reason) {
    trace.detail(reason);
    return targetChanged();
  }

  private boolean isPublishingDocument(
      PhotoRepository.Photo photo,
      String path,
      List<CameraImportLedger.StagedPublication> candidates)
      throws IOException {
    for (var pending : candidates) {
      Uri canonical = Uri.parse(pending.uri());
      Media row = requireOwned(canonical, FailureReason.SOURCE_IDENTITY);
      if (!PhotoStorage.PRIMARY.equals(row.volume())
          || !row.hasGenerationIdentity()
          || pending.added() != row.generationAdded()
          || !pending.epoch().equals(MediaStore.getVersion(context, row.volume())))
        throw stagedReadChanged();
      if (path.equals(row.path() + row.name())) return true;
      if (!row.pending()) continue;
      // The file rename can become visible through SAF before the MediaStore status commits.
      // Compare the document to the durable pending row's linked file across that interval.
      try (var pendingFile =
              resolver.openFileDescriptor(MediaStore.setRequireOriginal(canonical), "r");
          var selectedFile = resolver.openFileDescriptor(photo.uri, "r")) {
        var pendingWitness = StagedFileWitness.readLinked(pendingFile);
        var selectedWitness = StagedFileWitness.read(selectedFile, photo.size);
        if (pendingWitness.device() == selectedWitness.device()
            && pendingWitness.inode() == selectedWitness.inode()) {
          if (pendingWitness.size() != pending.bytes()) throw stagedReadChanged();
          return true;
        }
        var current = requireOwned(canonical, FailureReason.SOURCE_IDENTITY);
        if (path.equals(current.path() + current.name())) return true;
        if (!row.version().equals(current.version())
            || row.pending() != current.pending()
            || !pending.epoch().equals(MediaStore.getVersion(context, current.volume())))
          throw stagedReadChanged();
        pendingWitness.requireSame(pendingFile);
        selectedWitness.requireSame(selectedFile);
      }
    }
    return false;
  }

  private boolean isFreshDestination(
      PhotoRepository.Photo photo, boolean document, PhotoMoveStore.StagedAlias alias)
      throws IOException {
    var revision = photo.mediaRevision;
    var pin = alias.pin();
    if (revision != null
        && revision.canonical().toString().equals(alias.target())
        && revision.epoch().equals(pin.epoch())
        && Objects.equals(revision.added(), pin.generationAdded())
        && Objects.equals(revision.modified(), pin.generationModified())) return false;

    // SAF can enumerate a replacement without a visible MediaStore row. Compare the
    // selected document to the original filesystem timestamp, not MediaStore's index time.
    boolean differentDocument =
        (alias.bytes() > 0 && photo.size != alias.bytes())
            || (alias.fileModified() > 0 && photo.modified != alias.fileModified());
    if (document && differentDocument)
      return PhotoRepository.currentDocumentMatches(context, photo);
    if (revision == null) return false;
    Media current = find(revision.canonical(), FailureReason.TARGET_PIN);
    return current != null
        && !current.pending()
        && !current.trashed()
        && current.hasGenerationIdentity()
        && current.generationAdded() == revision.added()
        && current.generationModified() == revision.modified()
        && revision.epoch().equals(MediaStore.getVersion(context, current.volume()))
        && matchesReadPhoto(photo, document, current)
        && (!document || PhotoRepository.currentDocumentMatches(context, photo));
  }

  private StagedRead retainedSourceRead(
      PhotoRepository.Photo photo,
      boolean document,
      String canonical,
      PhotoMoveStore.StagedAlias alias)
      throws IOException {
    if (!document && !alias.source().equals(canonical)) throw stagedReadChanged();
    Media source = find(Uri.parse(alias.source()), FailureReason.SOURCE_IDENTITY);
    if (source != null) {
      return sourceRead(
          photo,
          document,
          source,
          alias.sourceEpoch(),
          alias.sourceAdded(),
          alias.sourceModified(),
          alias.bytes(),
          alias.sha());
    }
    if (document && PhotoRepository.stagedDocumentExists(resolver, photo.uri))
      throw stagedReadChanged();
    return targetRead(null, false, alias);
  }

  private StagedRead sourceRead(
      PhotoRepository.Photo photo,
      boolean document,
      Media source,
      String epoch,
      long added,
      long modified,
      long bytes,
      String sha)
      throws IOException {
    if (!matchesReadPhoto(photo, document, source)) throw stagedReadChanged();
    return checkedRead(
        new StagedRead(
            source.uri(),
            document ? photo.uri : null,
            epoch,
            added,
            modified,
            source.version(),
            bytes,
            sha,
            FailureReason.SOURCE_IDENTITY),
        source);
  }

  private StagedRead targetRead(
      PhotoRepository.Photo photo, boolean document, PhotoMoveStore.StagedAlias alias)
      throws IOException {
    Uri target = Uri.parse(alias.target());
    var pin = alias.pin();
    Media row = requireOwned(target);
    if (!pin.volume().equals(row.volume())
        || pin.generationAdded() == null
        || pin.generationModified() == null
        || photo != null && !matchesReadPhoto(photo, document, row)) throw targetChanged();
    return checkedRead(
        new StagedRead(
            target,
            document ? photo.uri : null,
            pin.epoch(),
            pin.generationAdded(),
            pin.generationModified(),
            pin.version(),
            alias.bytes(),
            alias.sha(),
            FailureReason.TARGET_PIN),
        row);
  }

  private static boolean matchesReadPhoto(
      PhotoRepository.Photo photo, boolean document, Media row) {
    if (photo.size != row.bytes()) return false;
    if (document) {
      return (row.path() + row.name()).equals(PhotoRepository.cameraSyncDocumentPath(photo.uri));
    }
    if (photo.uri.equals(row.uri()))
      return photo.name.equals(row.name())
          && photo.folder.equals(row.path())
          && photo.modified == row.modified();
    return PhotoIdentityIndex.mediaVersion(row.photo())
        .equals(PhotoIdentityIndex.mediaVersion(photo));
  }

  private StagedRead checkedRead(StagedRead proof, Media row) throws IOException {
    if (!eligible(row)
        || !row.hasGenerationIdentity()
        || proof.added() != row.generationAdded()
        || proof.modified() != row.generationModified()
        || proof.bytes() != row.bytes()
        || proof.sha() == null
        || !proof.sha().matches("[0-9a-f]{64}")
        || !proof.version().equals(row.version())
        || !proof.epoch().equals(MediaStore.getVersion(context, row.volume())))
      throw stagedReadChanged();
    return proof;
  }

  record OpenedStagedRead(ParcelFileDescriptor descriptor, StagedFileWitness witness) {}

  void requireStagedReadCurrent(StagedRead proof) throws IOException {
    checkedRead(proof, requireOwned(proof.canonical(), proof.reason()));
  }

  OpenedStagedRead openStagedRead(StagedRead proof) throws IOException {
    Uri canonical = MediaStore.setRequireOriginal(proof.canonical());
    requireStagedReadCurrent(proof);
    ParcelFileDescriptor actual = null;
    boolean accepted = false;
    try {
      StagedFileWitness expected;
      try (ParcelFileDescriptor witness = resolver.openFileDescriptor(canonical, "r")) {
        expected = StagedFileWitness.read(witness, proof.bytes());
        actual = targetOpen.open(proof.document() == null ? canonical : proof.document(), "r");
        expected.requireSame(actual);
        requireStagedReadCurrent(proof);
        expected.requireSame(witness);
        expected.requireSame(actual);
      }
      accepted = true;
      return new OpenedStagedRead(actual, expected);
    } finally {
      if (!accepted && actual != null) actual.close();
    }
  }

  private static Failure stagedReadChanged() {
    return new Failure("移動前の写真の参照が変わりました。", FailureReason.SOURCE_IDENTITY);
  }

  private Media requireOwned(Uri uri) throws IOException {
    return requireOwned(uri, FailureReason.TARGET_PIN);
  }

  private Media requireOwned(Uri uri, FailureReason reason) throws IOException {
    Media media;
    try {
      media = find(uri, reason);
    } catch (Failure failure) {
      if (staged != null && reason == FailureReason.TARGET_PIN)
        targetDiagnostic = TargetDiagnostic.TARGET_ROW_UNAVAILABLE;
      throw failure;
    }
    if (staged != null && reason == FailureReason.TARGET_PIN) {
      if (media == null) throw publishedTargetFailure(TargetDiagnostic.TARGET_ROW_UNAVAILABLE);
      if (!owned(media)) throw publishedTargetFailure(TargetDiagnostic.TARGET_NOT_OWNED);
      if (media.trashed()) throw publishedTargetFailure(TargetDiagnostic.TARGET_TRASHED);
    }
    if (!owned(media) || media.trashed()) throw new Failure("写真の所有者を確認できません。", reason);
    return media;
  }

  private Media find(Uri uri, FailureReason reason) throws IOException {
    boolean ori = OriMediaStore.filesUri(uri.toString());
    if (!CameraImportHistoryPlan.validUri(uri.toString()) && !ori)
      throw new Failure("写真の保存先を確認できません。", reason);
    PhotoStorage.requireMounted(context, uri);
    Media result = queryOne(uri, queryArgs(null, null), reason);
    PhotoStorage.requireMounted(context, uri);
    if (result != null && !uri.equals(result.uri())) throw new Failure("別のボリュームの写真です。", reason);
    if (ori
        && result != null
        && (!owned(result)
            || !(result.pending()
                ? OriMediaStore.pending(result.name(), result.path(), result.mime())
                : OriMediaStore.published(result.name(), result.path(), result.mime()))))
      throw new Failure("ORI の保存先を確認できません。", reason);
    return result;
  }

  private Media queryOne(Uri uri, Bundle args, FailureReason reason) throws IOException {
    try (Cursor rows = mediaQuery.query(uri, COLUMNS, args)) {
      boolean files =
          uri.getPathSegments().size() >= 2 && "file".equals(uri.getPathSegments().get(1));
      return moveToOnlyMediaRow(rows, reason) ? media(rows, files) : null;
    }
  }

  static boolean moveToOnlyMediaRow(Cursor rows, FailureReason reason) throws Failure {
    try {
      boolean found = MediaStoreRow.moveToOnlyRow(rows);
      for (String column : COLUMNS)
        if (rows.getColumnIndex(column) < 0) throw new IOException("Photo row lacks metadata");
      return found;
    } catch (IOException unavailable) {
      throw new Failure("写真があるかどうか確認できません。", reason);
    }
  }

  private static Media media(Cursor c) {
    return media(c, false);
  }

  private static Media media(Cursor c, boolean files) {
    String volume = Objects.requireNonNull(c.getString(4));
    return new Media(
        files
            ? OriMediaStore.uri(volume, c.getLong(0))
            : ContentUris.withAppendedId(
                MediaStore.Images.Media.getContentUri(volume), c.getLong(0)),
        c.getString(1),
        c.getString(2),
        c.getString(3),
        volume,
        c.getString(5),
        c.getLong(6),
        c.getLong(7),
        c.getLong(8),
        c.getLong(9),
        !c.isNull(9),
        c.getLong(10),
        c.getLong(11),
        !c.isNull(10) && !c.isNull(11),
        c.getInt(12) != 0,
        c.getInt(13) != 0);
  }

  private static Bundle queryArgs(String selection, String[] arguments) {
    Bundle args = new Bundle();
    args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
    args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
    if (selection != null) {
      args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection);
      args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arguments);
    }
    return args;
  }

  static String aggregate(Uri uri) {
    return ContentUris.withAppendedId(ALL, ContentUris.parseId(uri)).toString();
  }

  private record PendingCopy(long bytes, String sha) {}

  /** A synced copy can survive an interruption just before the SQLite digest write. */
  private PendingCopy inspectPendingCopy(
      PhotoMoveStore.Item item,
      Media source,
      Uri target,
      String volume,
      BooleanSupplier stopped,
      boolean prepareWrite)
      throws IOException {
    Media pending = requireOwned(target);
    requirePinnedPending(item, pending, source, volume);
    long size;
    try (var descriptor = targetOpen.open(MediaStore.setRequireOriginal(target), "r")) {
      if (descriptor == null) throw targetChanged();
      size = descriptor.getStatSize();
    } catch (FileNotFoundException unmaterialized) {
      if (!prepareWrite) throw unmaterialized;
      // A new pending MediaStore row may have no backing file until the first write.
      Media current = requireOwned(target);
      requirePinnedPending(item, current, source, volume);
      if (pending.bytes() == 0
          && current.bytes() == 0
          && pending.version().equals(current.version())) return new PendingCopy(0, null);
      throw unmaterialized;
    }
    if (size < 0 || size > item.bytes()) throw targetChanged();
    if (size != item.bytes()) return new PendingCopy(size, null);
    String sha;
    try (InputStream input = original(source.uri())) {
      sha = hash(input, null, item.bytes(), stopped);
    }
    requireSource(item);
    Media checked = verify(target, item.bytes(), sha, false, stopped, FailureReason.TARGET_PIN);
    requirePinnedPending(item, checked, source, volume);
    return new PendingCopy(size, sha);
  }

  private String copy(
      Media source,
      Uri target,
      PhotoMoveStore.Item item,
      String volume,
      BooleanSupplier stopped,
      RunMetrics metrics,
      Long inspectedPendingSize)
      throws IOException {
    long started = SystemClock.elapsedRealtimeNanos();
    try (InputStream in = original(source.uri())) {
      boolean pinned =
          staged != null
              || item.hasHistoricalProof()
              || OriMediaStore.filesUri(item.source())
              || item.scopedLegacyMove();
      if (pinned) requirePinnedPending(item, requireOwned(target), source, volume);
      ParcelFileDescriptor fd =
          pinned ? targetOpen.open(target, "rw") : resolver.openFileDescriptor(target, "rwt");
      if (fd == null) throw new Failure("移動先に書き込めません。");
      try (ParcelFileDescriptor.AutoCloseOutputStream out =
          new ParcelFileDescriptor.AutoCloseOutputStream(fd)) {
        long copied =
            pinned
                ? preparePinnedWrite(
                    item, source, target, volume, fd, stopped, staged != null, inspectedPendingSize)
                : 0;
        skipSourcePrefix(in, copied, stopped);
        String digest = hash(in, out, source.bytes() - copied, stopped, null, metrics);
        // A resumed prefix is available only from the exactly pinned target. Its contents are
        // independently hashed in full against the durable receipt after this write is synced.
        String sha = copied > 0 ? staged.storedSha() : digest;
        long syncing = SystemClock.elapsedRealtimeNanos();
        try {
          out.getFD().sync();
        } finally {
          metrics.syncNs += SystemClock.elapsedRealtimeNanos() - syncing;
        }
        return sha;
      }
    } finally {
      metrics.copyNs += SystemClock.elapsedRealtimeNanos() - started;
    }
  }

  private static void skipSourcePrefix(InputStream source, long bytes, BooleanSupplier stopped)
      throws IOException {
    for (long remaining = bytes; remaining > 0; ) {
      check(stopped);
      long skipped = source.skip(remaining);
      if (skipped > 0) remaining -= skipped;
      else if (source.read() >= 0) remaining--;
      else throw new Failure("移動元の写真のサイズが変わりました。", FailureReason.SOURCE_IDENTITY);
    }
  }

  private long preparePinnedWrite(
      PhotoMoveStore.Item item,
      Media source,
      Uri target,
      String volume,
      ParcelFileDescriptor write,
      BooleanSupplier stopped,
      boolean resume,
      Long inspectedPendingSize)
      throws IOException {
    requirePinnedPending(item, requireOwned(target), source, volume);
    try (ParcelFileDescriptor read =
        resolver.openFileDescriptor(MediaStore.setRequireOriginal(target), "r")) {
      if (read == null) throw targetChanged();
      var current = Os.fstat(read.getFileDescriptor());
      var fd = write.getFileDescriptor();
      var opened = Os.fstat(fd);
      if (!OsConstants.S_ISREG(opened.st_mode)
          || !OsConstants.S_ISREG(current.st_mode)
          || current.st_ino <= 0
          || opened.st_nlink <= 0
          || current.st_nlink <= 0
          || opened.st_dev != current.st_dev
          || opened.st_ino != current.st_ino) throw targetChanged();
      requirePinnedPending(item, requireOwned(target), source, volume);
      check(stopped);
      // A complete scoped copy can predate the digest checkpoint. Never truncate it.
      if (inspectedPendingSize != null
          && (opened.st_size != inspectedPendingSize || opened.st_size >= source.bytes()))
        throw targetChanged();
      // From here on, change only the already checked descriptor. Never reopen the writable URI.
      long prefix = resume ? opened.st_size : 0;
      if (prefix < 0 || prefix > source.bytes() || opened.st_size != current.st_size)
        throw targetChanged();
      Os.lseek(fd, prefix, OsConstants.SEEK_SET);
      if (!resume) Os.ftruncate(fd, 0);
      return prefix;
    } catch (ErrnoException unavailable) {
      throw targetChanged();
    }
  }

  private Media verifyTarget(
      Uri uri,
      long bytes,
      String sha,
      boolean published,
      BooleanSupplier stopped,
      RunMetrics metrics)
      throws IOException {
    long started = SystemClock.elapsedRealtimeNanos();
    try {
      Media verified = verify(uri, bytes, sha, published, stopped, null, FailureReason.TARGET_PIN);
      metrics.targetVerifiedPasses++;
      metrics.targetVerifiedBytes += bytes;
      return verified;
    } finally {
      metrics.targetVerifyNs += SystemClock.elapsedRealtimeNanos() - started;
    }
  }

  private Media verify(
      Uri uri,
      long bytes,
      String sha,
      boolean published,
      BooleanSupplier stopped,
      FailureReason reason)
      throws IOException {
    return verify(uri, bytes, sha, published, stopped, null, reason);
  }

  private Media verify(
      Uri uri,
      long bytes,
      String sha,
      boolean published,
      BooleanSupplier stopped,
      ManualMovePreflight meter,
      FailureReason reason)
      throws IOException {
    Media media = requireOwned(uri, reason);
    if (published == media.pending()) {
      if (staged != null && published && reason == FailureReason.TARGET_PIN)
        throw publishedTargetFailure(TargetDiagnostic.TARGET_PENDING);
      throw new Failure("写真の公開状態を確認できません。", reason);
    }
    try (InputStream in = original(uri)) {
      if (!sha.equals(hash(in, null, bytes, stopped, meter, null)))
        throw new Failure("写真の読み戻しがオリジナルと一致しません。", FailureReason.SHA_MISMATCH);
    }
    Media current = requireOwned(uri, reason);
    if (published == current.pending() || !media.version().equals(current.version())) {
      if (staged != null && reason == FailureReason.TARGET_PIN)
        recordReadbackChange(media, current);
      throw new Failure("照合中に写真が変更されました。", reason);
    }
    return current;
  }

  private void recordReadbackChange(Media before, Media current) {
    targetDiagnostic = TargetDiagnostic.READBACK_CHANGED;
    targetRevisionChanges =
        current
            .revision()
            .readbackDifferences(before.revision(), before.pending() != current.pending());
  }

  private InputStream original(Uri uri) throws IOException {
    InputStream in = originalOpen.open(MediaStore.setRequireOriginal(uri));
    if (in == null) throw new Failure("写真のオリジナルを開けません。");
    return in;
  }

  private static String hash(InputStream in, OutputStream out, long bytes, BooleanSupplier stopped)
      throws IOException {
    return hash(in, out, bytes, stopped, null, null);
  }

  private static String hash(
      InputStream in,
      OutputStream out,
      long bytes,
      BooleanSupplier stopped,
      ManualMovePreflight meter,
      RunMetrics copyMetrics)
      throws IOException {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] buffer = new byte[64 * 1024];
      long count = 0;
      for (int size; (size = in.read(buffer)) != -1; ) {
        if (meter != null && size > 0) meter.read(size);
        check(stopped);
        count += size;
        if (count > bytes) throw new Failure("写真のサイズが変わりました。");
        digest.update(buffer, 0, size);
        if (out != null) {
          out.write(buffer, 0, size);
          if (copyMetrics != null) copyMetrics.copiedBytes += size;
        }
      }
      if (count != bytes) throw new Failure("写真を最後まで読み取れません。");
      StringBuilder sha = new StringBuilder(64);
      for (byte value : digest.digest())
        sha.append(String.format(Locale.ROOT, "%02x", value & 255));
      return sha.toString();
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  static void check(BooleanSupplier stopped) throws InterruptedIOException {
    if (stopped.getAsBoolean() || Thread.currentThread().isInterrupted())
      throw new InterruptedIOException("写真の移動を中断しました。");
  }

  @Override
  public void close() {
    store.close();
  }
}
