package jp.nano.rawgallery;

import android.content.Context;
import java.util.*;

final class PhotoContentsChecks {
  static void run(Context app) throws Exception {
    String db = "test-content-" + UUID.randomUUID() + ".db";
    String sha = "a".repeat(64), old = "b".repeat(64), current = "c".repeat(64);
    var id = new PhotoContents.Identity(sha, 50, old, old, current);
    var file = new PhotoContents.FileKey(sha, "token");
    try {
      try (var catalog = new PhotoContents(app, db)) {
        catalog.save(List.of(id), Map.of("old", file));
        catalog.remember(Map.of(old, sha));
        catalog.remember(Map.of(old, "b".repeat(64)));
      }
      try (var catalog = new PhotoContents(app, db)) {
        if (!catalog.aliases().equals(Map.of(old, sha)))
          throw new AssertionError("persist verified alias");
        if (!catalog.records().equals(Map.of(sha, id)) || !file.equals(catalog.files().get("old")))
          throw new AssertionError("content identity durable");
        catalog.save(
            List.of(new PhotoContents.Identity(sha, 50, current, current, current)),
            Map.of("new", file));
        if (!catalog.records().equals(Map.of(sha, id)) || catalog.files().containsKey("new"))
          throw new AssertionError("conflicting binding");
        catalog.save(List.of(id), Map.of("new", file));
        if (!file.equals(catalog.files().get("new")))
          throw new AssertionError("move preserves selection");
        var another = "d".repeat(64);
        catalog.remember(Map.of(another, sha));
        if (!sha.equals(catalog.aliases().get(another)) || !sha.equals(catalog.aliases().get(old)))
          throw new AssertionError("retain both verified references");
        try {
          catalog.save(List.of(new PhotoContents.Identity("bad", 0, old, old, old)), Map.of());
          throw new AssertionError("invalid hash");
        } catch (java.io.IOException expected) {
        }
        if (!catalog.records().equals(Map.of(sha, id)))
          throw new AssertionError("invalid hash rollback");
      }
    } finally {
      app.deleteDatabase(db);
    }
  }
}
