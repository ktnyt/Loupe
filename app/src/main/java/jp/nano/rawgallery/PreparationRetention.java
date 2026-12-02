package jp.nano.rawgallery;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import org.json.JSONException;
import org.json.JSONObject;

/** Two retained preparation attempts, independent of the rotating event files. */
final class PreparationRetention {
  static final String FILE = "preparation-attempts.json";
  static final int LIMIT = 16 * 1024;

  enum Kind {
    ACCEPTED("preparation.accepted"),
    PHASE("preparation.phase"),
    SAMPLE("preparation.sample"),
    STOP("preparation.stop"),
    EXIT("preparation.exit");

    final String event;

    Kind(String event) {
      this.event = event;
    }
  }

  record Metrics(
      int indexRows,
      int inventoryChecked,
      int pruneChecked,
      int visited,
      int previews,
      int placeholders,
      int total,
      int ready,
      int failed,
      long previewNs,
      long placeholderNs) {
    void write(JSONObject row) throws JSONException {
      row.put("index_rows", indexRows)
          .put("inventory_checked", inventoryChecked)
          .put("prune_checked", pruneChecked)
          .put("preparation_visited", visited)
          .put("previews_returned", previews)
          .put("placeholders_returned", placeholders)
          .put("total", total)
          .put("ready", ready)
          .put("failed", failed)
          .put("preview_ns", previewNs)
          .put("placeholder_ns", placeholderNs);
    }
  }

  // Owned by the recorder producer lock. The writer receives immutable copies of the rows.
  static final class Attempt {
    final long request, queuedNs;
    private Rows rows;

    Attempt(long request, long queuedNs, String accepted) {
      this.request = request;
      this.queuedNs = queuedNs;
      rows = new Rows(accepted, null, null, null);
    }

    void update(Kind kind, String row) {
      Rows previous = rows;
      rows =
          switch (kind) {
            case PHASE, SAMPLE -> new Rows(previous.accepted, row, previous.stop, previous.exit);
            case STOP -> new Rows(previous.accepted, previous.observation, row, previous.exit);
            case EXIT -> new Rows(previous.accepted, previous.observation, previous.stop, row);
            case ACCEPTED -> throw new IllegalArgumentException("duplicate preparation acceptance");
          };
    }
  }

  private record Rows(String accepted, String observation, String stop, String exit) {
    JSONObject json() throws JSONException {
      return new JSONObject()
          .put("accepted", new JSONObject(accepted))
          .put("observation", observation == null ? null : new JSONObject(observation))
          .put("stop", stop == null ? null : new JSONObject(stop))
          .put("exit", exit == null ? null : new JSONObject(exit));
    }
  }

  record Snapshot(Rows latest, Rows stopped) {}

  private Attempt latest, stopped;
  private boolean dirty;

  void accept(Attempt attempt) {
    latest = attempt;
    dirty = true;
  }

  boolean update(Attempt attempt, Kind kind, String row) {
    attempt.update(kind, row);
    if (kind == Kind.STOP) stopped = attempt;
    if (attempt != latest && attempt != stopped) return false;
    dirty = true;
    return true;
  }

  Snapshot take() {
    if (!dirty) return null;
    dirty = false;
    return new Snapshot(latest.rows, stopped == null ? null : stopped.rows);
  }

  // Writer-thread only, under DiagnosticLog.FILES. Read the prior stopped slot on first write
  // so another process or recorder can report it until the next OS stop.
  private JSONObject previousStopped;
  private boolean loaded;

  void write(File folder, Snapshot snapshot) throws IOException, JSONException {
    var directory = folder.toPath();
    if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
      throw new IOException("preparation retention directory");
    if (!loaded) {
      previousStopped =
          DiagnosticExport.retainedPreparation(DiagnosticExport.read(folder, FILE, LIMIT), null)
              .optJSONObject("stopped");
      loaded = true;
    }
    JSONObject latest = snapshot.latest.json();
    JSONObject stopped = snapshot.stopped == null ? previousStopped : snapshot.stopped.json();
    byte[] bytes =
        new JSONObject()
            .put("latest", latest)
            .put("stopped", stopped)
            .toString()
            .getBytes(StandardCharsets.UTF_8);
    if (bytes.length > LIMIT) throw new IOException("preparation retention size");
    var temporary = directory.resolve(FILE + ".tmp");
    Files.deleteIfExists(temporary);
    Files.createFile(temporary);
    try {
      Files.write(temporary, bytes, LinkOption.NOFOLLOW_LINKS);
      Files.move(
          temporary,
          directory.resolve(FILE),
          StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }
}
