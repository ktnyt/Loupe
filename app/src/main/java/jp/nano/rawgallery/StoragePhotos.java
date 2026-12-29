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

  record Group(String month, int count, long bytes) {}

  record Summary(
      int count,
      long bytes,
      int selectedCount,
      long selectedBytes,
      List<Group> months,
      long backedUpUnselectedBytes) {
    Summary(int count, long bytes, int selectedCount, long selectedBytes, List<Group> months) {
      this(count, bytes, selectedCount, selectedBytes, months, -1);
    }

    Summary {
      months = List.copyOf(months);
    }
  }

  private static final Summary UNKNOWN = new Summary(-1, -1, -1, -1, List.of());

  static Summary read(Context context, String volume, BooleanSupplier stopped) throws IOException {
    check(stopped);
    var file = context.getDatabasePath(GalleryIndex.FILE_NAME);
    if (!file.isFile()) return UNKNOWN;
    // Opening through SQLiteOpenHelper can create or upgrade the index. A corruption handler
    // must not delete it either. The publisher already merges SAF and MediaStore by physical path.
    try (var db =
        SQLiteDatabase.openDatabase(
            file.getPath(), null, SQLiteDatabase.OPEN_READONLY, ignored -> {})) {
      var backup = StorageBackup.load(context, volume, stopped);
      var ranks = new RankingStore(context).awaitReady();
      var totals =
          new Totals(ZoneId.systemDefault(), ranks, backup == null ? null : backup::matches);
      check(stopped);
      // Keep the entire burst for legacy rankings, even when members span storage volumes.
      int after = -1;
      long published = -1;
      while (true) {
        check(stopped);
        try (var rows = GalleryIndex.storageRows(db, after)) {
          if (!rows.moveToFirst() || rows.isNull(0)) return UNKNOWN;
          if (after < 0) published = rows.getLong(0);
          if (published != rows.getLong(0)) return UNKNOWN;
          if (rows.isNull(1)) break;
          do {
            check(stopped);
            if (rows.isNull(2) || rows.getInt(1) <= after || rows.getLong(0) != published)
              return UNKNOWN;
            after = rows.getInt(1);
            var photo = GalleryIndex.photo(rows, 3);
            totals.add(rows.getInt(2), photo, volume.equals(volumeOf(photo.uri)));
          } while (rows.moveToNext());
        }
      }
      check(stopped);
      var summary = totals.summary(stopped);
      check(stopped);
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

    void add(long size) {
      count++;
      if (size <= 0 || bytes < 0 || Long.MAX_VALUE - bytes < size) bytes = -1;
      else bytes += size;
    }
  }

  interface BackupMatch {
    boolean matches(PhotoRepository.Photo photo) throws IOException;
  }

  static final class Totals {
    private final ZoneId zone;
    private final RankingStore.Snapshot ranks;
    private final BackupMatch backup;
    private final Count all = new Count();
    private final Map<YearMonth, Count> months =
        new TreeMap<>(Comparator.nullsLast(Comparator.reverseOrder()));

    private record Member(String key, long size, boolean local, boolean receipt) {}

    private final Map<Integer, List<Member>> groups = new HashMap<>();

    Totals(ZoneId zone, RankingStore.Snapshot ranks, BackupMatch backup) {
      this.zone = zone;
      this.ranks = ranks;
      this.backup = backup;
    }

    void add(int group, PhotoRepository.Photo photo, boolean onVolume) throws IOException {
      if (!RawFormats.accepts(photo.name)) return;
      groups
          .computeIfAbsent(group, ignored -> new ArrayList<>(1))
          .add(
              new Member(
                  photo.archiveKey(),
                  photo.size,
                  onVolume,
                  onVolume && backup != null && backup.matches(photo)));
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
      Count selected = new Count(), backedUpUnselected = new Count();
      for (var group : groups.values()) {
        check(stopped);
        List<String> ids = new ArrayList<>(group.size());
        boolean local = false;
        for (var member : group) {
          ids.add(member.key);
          local |= member.local;
        }
        if (!local) continue;
        Set<String> chosen = ranks.selected(ids);
        for (var member : group) {
          if (!member.local) continue;
          if (chosen.contains(member.key)) selected.add(member.size);
          else if (member.receipt) backedUpUnselected.add(member.size);
        }
      }
      List<Group> result = new ArrayList<>();
      months.forEach(
          (date, count) -> {
            String label =
                date == null ? "日付不明" : date.getYear() + "年" + date.getMonthValue() + "月";
            result.add(new Group(label, count.count, count.bytes));
          });
      return new Summary(
          all.count,
          all.bytes,
          selected.count,
          selected.bytes,
          result,
          backup == null ? -1 : backedUpUnselected.bytes);
    }
  }
}
