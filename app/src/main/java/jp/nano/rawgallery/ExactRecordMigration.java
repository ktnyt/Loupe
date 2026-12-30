package jp.nano.rawgallery;

import android.content.*;
import android.database.sqlite.SQLiteDatabase;
import java.io.IOException;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Explicit, process-local migration. The caller supplies no keys, filenames or hashes. */
public final class ExactRecordMigration extends BroadcastReceiver {
  @Override
  public void onReceive(Context context, Intent intent) {
    if ("jp.nano.rawgallery.MIGRATE_EXACT_RECORDS".equals(intent.getAction())) {
      setResultCode(PhotoContentIndex.requestMigration(context) ? 1 : 0);
    }
  }

  static SharedPreferences state(Context context) {
    return context.getSharedPreferences("exact-record-migration", Context.MODE_PRIVATE);
  }

  // A selection conflict must not hide handoffs. Keep the source and the latest
  // handoff per app, without linking the conflicting selection to this content.
  static void copyHistory(ShareHistoryStore history, String from, String to) {
    history
        .getWritableDatabase()
        .execSQL(
            "INSERT OR REPLACE INTO history(photo,package,label,handed_off) "
                + "SELECT ?,h.package,h.label,h.handed_off FROM history h WHERE h.photo=? "
                + "AND NOT EXISTS (SELECT 1 FROM history t WHERE t.photo=? AND t.package=h.package AND t.handed_off>=h.handed_off)",
            new Object[] {to, from, to});
  }

  static final class Matches {
    final Map<String, Set<String>> byLocation = new HashMap<>();
    final Set<String> visible = new HashSet<>();
    final Map<String, String> targets = new HashMap<>();
    final Set<String> ambiguous = new HashSet<>();
    final Set<String> selected = new HashSet<>(), shared = new HashSet<>();

    void source(String location, String key, boolean selection, boolean history) {
      if (!selection && !history) return;
      if (selection) selected.add(key);
      if (history) shared.add(key);
      byLocation.computeIfAbsent(location, k -> new HashSet<>()).add(key);
    }

    boolean observe(String location, String key, String snapshot) {
      visible.add(key);
      var keys = byLocation.get(location);
      if (keys == null) return false;
      for (var old : keys) {
        if (targets.putIfAbsent(old, snapshot) != null) ambiguous.add(old);
      }
      return true;
    }

    Map<String, String> additions(
        Map<String, PhotoContents.Identity> links, Map<String, String> owners) {
      var add = new HashMap<String, String>();
      for (var entry : targets.entrySet()) {
        String key = entry.getKey();
        var id = links.get(entry.getValue());
        if (id == null
            || visible.contains(key)
            || ambiguous.contains(key)
            || owners.containsKey(key)) continue;
        add.put(key, id.sha());
      }
      return add;
    }

    void persist(
        PhotoContents catalog,
        ShareHistoryStore history,
        Map<String, PhotoContents.Identity> links,
        Map<String, String> owners,
        RankingStore.Snapshot ranks)
        throws IOException {
      var add = additions(links, owners);
      var grouped = new HashMap<String, Set<String>>();
      owners.forEach((key, sha) -> grouped.computeIfAbsent(sha, k -> new HashSet<>()).add(key));
      var records = catalog.records();
      var blocked = new HashSet<String>();
      for (var entry : add.entrySet()) {
        String sha = entry.getValue();
        var id = records.get(sha);
        if (id == null) {
          blocked.add(entry.getKey());
          continue;
        }
        var keys = grouped.getOrDefault(sha, Set.of());
        var current = id.resolved(keys, ranks);
        if (ranks.hasFlag(current.selection())
            && ranks.hasFlag(entry.getKey())
            && ranks.selected(current.selection()) != ranks.selected(entry.getKey())) {
          var combined = new HashSet<>(keys);
          combined.add(entry.getKey());
          if (id.resolved(combined, ranks).selection().equals(entry.getKey()))
            blocked.add(entry.getKey());
        }
      }
      for (String key : blocked) {
        var id = records.get(add.remove(key));
        if (id != null && shared.contains(key)) copyHistory(history, key, id.history());
      }
      catalog.remember(add);
      var stored = catalog.aliases();
      if (!stored.entrySet().containsAll(add.entrySet()))
        throw new IOException("Incomplete record migration");
      owners.putAll(add);
      DiagnosticLog.event(
          "records.exact",
          DiagnosticLog.parent(),
          "matched",
          targets.size(),
          "ambiguous",
          ambiguous.size(),
          "blocked",
          blocked.size(),
          "added",
          add.size(),
          "selected",
          add.keySet().stream().filter(selected::contains).count(),
          "shared",
          add.keySet().stream().filter(shared::contains).count());
    }
  }

  static Matches load(
      SQLiteDatabase db, RankingStore.Snapshot ranks, Set<String> history, BooleanSupplier stopped)
      throws IOException {
    var result = new Matches();
    var selected = ranks.selectionDigests();
    try (var rows = db.rawQuery("SELECT location,archive_key FROM local_photos", null)) {
      while (rows.moveToNext()) {
        PhotoMove.check(stopped);
        String key = rows.getString(1);
        result.source(
            rows.getString(0),
            key,
            selected.contains(PhotoKeyDigest.sha256(key)),
            history.contains(key));
      }
    }
    return result;
  }
}
