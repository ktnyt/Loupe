package jp.nano.rawgallery;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.provider.DocumentsContract;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.*;
import java.util.function.BooleanSupplier;

/** A worker-side summary of the last published gallery, without opening any originals. */
final class StoragePhotos {
  private StoragePhotos() {}

  record Amount(int count, long bytes, int unknown) {}

  record Group(String month, Amount amount) {}

  record Receipts(Amount matched, Amount unselected, int noMatch, int insufficient) {}

  record Summary(
      Amount all,
      Amount selected,
      Amount unselected,
      List<Group> months,
      Receipts receipts,
      int elsewhere,
      int unmatched) {
    Summary {
      months = List.copyOf(months);
    }
  }

  static Summary read(Context context, String volume, BooleanSupplier stopped) throws IOException {
    check(stopped);
    var file = context.getDatabasePath(GalleryIndex.FILE_NAME);
    if (!file.isFile()) return null;
    // Opening through SQLiteOpenHelper can create or upgrade the index. A corruption handler
    // must not delete it either. The publisher already merges SAF and MediaStore by physical path.
    try (var db =
        SQLiteDatabase.openDatabase(
            file.getPath(), null, SQLiteDatabase.OPEN_READONLY, ignored -> {})) {
      var backup = StorageBackup.load(context, volume, stopped);
      RankingStore.Snapshot ranks;
      try {
        ranks = new RankingStore(context).awaitReady();
      } catch (IOException unavailable) {
        check(stopped);
        ranks = null;
      }
      var totals =
          new Totals(ZoneId.systemDefault(), ranks, backup == null ? null : backup::classify);
      check(stopped);
      // Keep the entire burst for legacy rankings, even when members span storage volumes.
      int after = -1;
      long published = -1;
      while (true) {
        check(stopped);
        try (var rows = GalleryIndex.storageRows(db, after)) {
          if (!rows.moveToFirst() || rows.isNull(0)) return null;
          if (after < 0) published = rows.getLong(0);
          if (published != rows.getLong(0)) return null;
          if (rows.isNull(1)) break;
          do {
            check(stopped);
            if (rows.isNull(2) || rows.getInt(1) <= after || rows.getLong(0) != published)
              return null;
            after = rows.getInt(1);
            var photo = GalleryIndex.photo(rows, 3);
            totals.add(rows.getInt(2), photo, volume.equals(volumeOf(photo.uri)));
          } while (rows.moveToNext());
        }
      }
      check(stopped);
      var summary = totals.summary(stopped);
      check(stopped);
      if (DiagnosticLog.currentRecorder() != null) {
        var r = summary.receipts();
        DiagnosticLog.event(
            "storage.breakdown",
            DiagnosticLog.parent(),
            "photos",
            summary.all.count,
            "size_unknown",
            summary.all.unknown,
            "selected_here",
            summary.selected == null ? -1 : summary.selected.count,
            "selected_other",
            summary.elsewhere,
            "selection_unmatched",
            summary.unmatched,
            "receipt_matches",
            r == null ? -1 : r.matched.count,
            "receipt_missing",
            r == null ? -1 : r.noMatch,
            "receipt_unknown",
            r == null ? -1 : r.insufficient);
      }
      return summary;
    }
  }

  private static String volumeOf(Uri uri) {
    if (!"content".equals(uri.getScheme())) return null;
    if ("media".equals(uri.getAuthority())) {
      // The index uses the historical "external" alias only for the primary volume.
      return PhotoStorage.volumeOf(uri);
    }
    if (!"com.android.externalstorage.documents".equals(uri.getAuthority())) return null;
    return documentVolume(DocumentsContract.getDocumentId(uri));
  }

  static String documentVolume(String id) {
    int colon = id.indexOf(':');
    if (colon <= 0) return null;
    String prefix = id.substring(0, colon);
    return "primary".equalsIgnoreCase(prefix) ? PhotoStorage.PRIMARY : VolumeUuid.normalize(prefix);
  }

  private static void check(BooleanSupplier stopped) throws InterruptedIOException {
    if (stopped.getAsBoolean() || Thread.currentThread().isInterrupted())
      throw new InterruptedIOException("写真の集計を中断しました。");
  }

  private static final class Count {
    int count;
    long bytes;
    int unknown;

    void add(long size) {
      count++;
      if (size <= 0) unknown++;
      else if (bytes < 0 || Long.MAX_VALUE - bytes < size) bytes = -1;
      else bytes += size;
    }

    Amount result() {
      return new Amount(count, bytes, unknown);
    }
  }

  interface BackupMatch {
    StorageBackup.Result classify(PhotoRepository.Photo photo) throws IOException;
  }

  static final class Totals {
    private final ZoneId zone;
    private final RankingStore.Snapshot ranks;
    private final BackupMatch backup;
    private final Count all = new Count();
    private final Map<YearMonth, Count> months =
        new TreeMap<>(Comparator.nullsLast(Comparator.reverseOrder()));

    private record Member(String key, long size, boolean local, StorageBackup.Result receipt) {}

    private final Set<String> aliases = new HashSet<>();
    private final Map<Integer, List<Member>> groups = new HashMap<>();

    Totals(ZoneId zone, RankingStore.Snapshot ranks, BackupMatch backup) {
      this.zone = zone;
      this.ranks = ranks;
      this.backup = backup;
    }

    void add(int group, PhotoRepository.Photo photo, boolean onVolume) throws IOException {
      if (!RawFormats.accepts(photo.name)) return;
      if (photo.records != null && photo.recordsCurrent()) aliases.addAll(photo.records.aliases());
      groups
          .computeIfAbsent(group, ignored -> new ArrayList<>(1))
          .add(
              new Member(
                  photo.selectionId(),
                  photo.size,
                  onVolume,
                  onVolume && backup != null ? backup.classify(photo) : null));
      if (!onVolume) return;
      all.add(photo.size);
      long time = photo.sortTime();
      YearMonth month = time > 0 ? YearMonth.from(Instant.ofEpochMilli(time).atZone(zone)) : null;
      months.computeIfAbsent(month, ignored -> new Count()).add(photo.size);
    }

    Summary summary() throws IOException {
      return summary(() -> false);
    }

    Summary summary(BooleanSupplier stopped) throws IOException {
      Count selected = new Count(),
          unselected = new Count(),
          matched = new Count(),
          backedUpUnselected = new Count();
      int noMatch = 0, insufficient = 0, elsewhere = 0;
      Set<String> remaining = null;
      try {
        if (ranks != null) {
          remaining = ranks.selectionDigests();
          for (String key : aliases) remaining.remove(PhotoKeyDigest.sha256(key));
        }
      } catch (IOException unavailable) {
        check(stopped);
      }
      for (var group : groups.values()) {
        check(stopped);
        List<String> ids = new ArrayList<>(group.size());

        for (var member : group) {
          ids.add(member.key);
        }

        Set<String> chosen = Set.of();
        if (remaining != null) {
          try {
            chosen = ranks.selected(ids);
            for (String key : chosen) remaining.remove(PhotoKeyDigest.sha256(key));
          } catch (IOException unavailable) {
            check(stopped);
            remaining = null;
          }
        }
        for (var member : group) {
          boolean picked = chosen.contains(member.key);
          if (!member.local) {
            if (picked) elsewhere++;
            continue;
          }
          (picked ? selected : unselected).add(member.size);
          if (member.receipt != null)
            switch (member.receipt) {
              case MATCH -> {
                matched.add(member.size);
                if (!picked) backedUpUnselected.add(member.size);
              }
              case NO_MATCH -> noMatch++;
              case UNKNOWN -> insufficient++;
            }
        }
      }
      List<Group> result = new ArrayList<>();
      months.forEach(
          (date, count) -> {
            String label =
                date == null ? "日付不明" : date.getYear() + "年" + date.getMonthValue() + "月";
            result.add(new Group(label, count.result()));
          });
      return new Summary(
          all.result(),
          remaining == null ? null : selected.result(),
          remaining == null ? null : unselected.result(),
          result,
          backup == null
              ? null
              : new Receipts(
                  matched.result(),
                  remaining == null ? null : backedUpUnselected.result(),
                  noMatch,
                  insufficient),
          remaining == null ? -1 : elsewhere,
          remaining == null ? -1 : remaining.size());
    }
  }
}
