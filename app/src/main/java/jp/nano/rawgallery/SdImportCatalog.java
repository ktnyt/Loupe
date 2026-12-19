package jp.nano.rawgallery;

import static jp.nano.rawgallery.SdImportLatency.integer;
import static jp.nano.rawgallery.SdImportLatency.time;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Bounded catalog observations and their allowlisted retained format. */
final class SdImportCatalog {
  static final int ROW_LIMIT = 8;

  final List<Rebuild> rebuilds = new ArrayList<>();
  final List<Apply> applies = new ArrayList<>();
  boolean rebuildOverflow, applyOverflow, carryInOverflow;

  private enum Outcome {
    RUNNING,
    PUBLISHED,
    UNCHANGED,
    UNPUBLISHED
  }

  enum Coverage {
    UNKNOWN,
    PARTIAL,
    COMPLETE
  }

  static final class Rebuild {
    final long start;
    long scanStart, scanEnd, commit, finish;
    long metadataStart, metadataEnd;
    MetadataWork metadataWork;
    int scanCount, commitCount;
    boolean unchanged;

    Rebuild(long start) {
      this.start = start;
    }

    JSONObject encode(long input) throws JSONException {
      Outcome outcome = Outcome.RUNNING;
      if (commit != 0) outcome = Outcome.PUBLISHED;
      else if (finish != 0) outcome = unchanged ? Outcome.UNCHANGED : Outcome.UNPUBLISHED;
      JSONObject result =
          rebuild(
              afterInput(start, input),
              afterInput(scanStart, input),
              afterInput(scanEnd, input),
              scanCount,
              afterInput(commit, input),
              commitCount,
              finish,
              start < input,
              beforeInput(scanStart, input),
              beforeInput(scanEnd, input),
              beforeInput(commit, input),
              outcome);
      if (metadataStart != 0)
        putMetadata(
            result,
            afterInput(metadataStart, input),
            afterInput(metadataEnd, input),
            beforeInput(metadataStart, input),
            beforeInput(metadataEnd, input),
            metadataWork);
      return result;
    }
  }

  record MetadataWork(
      long inspectNs,
      int inspectCount,
      long burstNs,
      int burstCount,
      long writeNs,
      int writeCount) {
    void encode(JSONObject row) throws JSONException {
      row.put("inspect_metadata", new JSONArray().put(inspectNs).put(inspectCount))
          .put("burst_probe", new JSONArray().put(burstNs).put(burstCount))
          .put("batch_write", new JSONArray().put(writeNs).put(writeCount));
    }
  }

  record Apply(
      long read,
      long applied,
      int rows,
      boolean albumFiltered,
      boolean cameraFiltered,
      Coverage destinationCoverage,
      int destinationRows,
      int unknownLocalRows,
      boolean matchCoverage,
      int exactIntake,
      int exactDestination,
      int weakUnmatched) {
    JSONObject encode() throws JSONException {
      return new JSONObject()
          .put("read_ns", read)
          .put("applied_ns", applied)
          .put("rows", rows)
          .put("album_filtered", albumFiltered)
          .put("camera_filtered", cameraFiltered)
          .put("destination_coverage", destinationCoverage.name())
          .put("destination_rows", destinationRows)
          .put("unknown_local_rows", unknownLocalRows)
          .put("match_coverage", matchCoverage)
          .put("exact_intake", exactIntake)
          .put("exact_destination", exactDestination)
          .put("weak_unmatched", weakUnmatched);
    }
  }

  void clear() {
    rebuilds.clear();
    applies.clear();
  }

  JSONObject encode(long input) throws JSONException {
    var builds = new JSONArray();
    var lists = new JSONArray();
    for (Rebuild row : rebuilds) builds.put(row.encode(input));
    for (Apply row : applies) lists.put(row.encode());
    return catalog(builds, lists, rebuildOverflow, applyOverflow, carryInOverflow);
  }

  // A retained destination may have replaced an earlier binding in the same slot. Its stable
  // lower bound is the parent's intake verification, with zero denoting no destination slot.
  record SlotTimes(long intakeBegin, long destinationEarliest) {}

  static JSONObject sanitize(JSONObject raw, long input, long observed, List<SlotTimes> slots)
      throws JSONException {
    integer(raw, "version", 1, 1);
    boolean rebuildOverflow = flag(raw, "rebuild_overflow");
    boolean applyOverflow = flag(raw, "apply_overflow");
    boolean carryInOverflow = flag(raw, "carry_in_overflow");
    JSONArray builds = rows(raw, "rebuilds", rebuildOverflow);
    JSONArray lists = rows(raw, "applies", applyOverflow);
    var rebuilds = new JSONArray();
    var applies = new JSONArray();
    long previousStart = 0, previousApply = 0;
    for (int i = 0; i < builds.length(); i++) {
      JSONObject row = sanitizeRebuild(builds.getJSONObject(i), input, observed);
      long start = row.getLong("start_ns");
      if (start < previousStart) throw invalid();
      previousStart = start;
      rebuilds.put(row);
    }
    for (int i = 0; i < lists.length(); i++) {
      Apply row = sanitizeApply(lists.getJSONObject(i), input, observed, slots);
      if (row.applied < previousApply) throw invalid();
      previousApply = row.applied;
      applies.put(row.encode());
    }
    return catalog(rebuilds, applies, rebuildOverflow, applyOverflow, carryInOverflow);
  }

  private static JSONObject sanitizeRebuild(JSONObject raw, long input, long observed)
      throws JSONException {
    long start = time(raw, "start_ns", input, observed);
    long scanStart = time(raw, "scan_start_ns", input, observed);
    long scanEnd = time(raw, "scan_end_ns", input, observed);
    long commit = time(raw, "commit_ns", input, observed);
    long finish = time(raw, "finish_ns", input, observed);
    int scanCount = count(raw, "scan_count", Integer.MAX_VALUE);
    int commitCount = count(raw, "commit_count", Integer.MAX_VALUE);
    boolean carryIn = flag(raw, "carry_in");
    boolean earlyScan = flag(raw, "scan_started_before_input");
    boolean earlyReturn = flag(raw, "scan_ended_before_input");
    boolean earlyCommit = flag(raw, "commit_before_input");
    Outcome outcome = Outcome.valueOf(string(raw, "outcome"));

    if (carryIn != (start == 0)
        || earlyScan && (!carryIn || scanStart != 0)
        || earlyReturn && (!earlyScan || scanEnd != 0)
        || earlyCommit && (!earlyReturn || commit != 0)) throw invalid();
    boolean scanned = earlyScan || scanStart != 0;
    boolean returned = earlyReturn || scanEnd != 0;
    boolean published = earlyCommit || commit != 0;
    if (returned && !scanned
        || published && !returned
        || !returned && scanCount != 0
        || !published && commitCount != 0
        || scanStart != 0 && scanStart < start
        || scanEnd != 0 && scanEnd < scanStart
        || commit != 0 && commit < scanEnd
        || finish != 0 && finish < Math.max(start, Math.max(scanStart, Math.max(scanEnd, commit))))
      throw invalid();
    switch (outcome) {
      case RUNNING -> {
        if (published || finish != 0) throw invalid();
      }
      case PUBLISHED -> {
        if (!published) throw invalid();
      }
      case UNCHANGED -> {
        if (scanned || finish == 0) throw invalid();
      }
      case UNPUBLISHED -> {
        if (published || finish == 0) throw invalid();
      }
    }
    JSONObject result =
        rebuild(
            start,
            scanStart,
            scanEnd,
            scanCount,
            commit,
            commitCount,
            finish,
            carryIn,
            earlyScan,
            earlyReturn,
            earlyCommit,
            outcome);
    sanitizeMetadata(raw, result, input, observed);
    return result;
  }

  private static void sanitizeMetadata(JSONObject raw, JSONObject result, long input, long observed)
      throws JSONException {
    if (!raw.has("metadata_start_ns")) return;
    long scanEnd = result.getLong("scan_end_ns");
    long commit = result.getLong("commit_ns");
    long finish = result.getLong("finish_ns");
    boolean earlyReturn = result.getBoolean("scan_ended_before_input");
    boolean earlyCommit = result.getBoolean("commit_before_input");
    long start = time(raw, "metadata_start_ns", input, observed);
    long end = time(raw, "metadata_end_ns", input, observed);
    boolean earlyStart =
        raw.has("metadata_started_before_input") && flag(raw, "metadata_started_before_input");
    boolean earlyEnd =
        raw.has("metadata_ended_before_input") && flag(raw, "metadata_ended_before_input");
    boolean ended = earlyEnd || end != 0;
    if (scanEnd == 0 && !earlyReturn
        || earlyStart != (start == 0)
        || earlyStart && !earlyReturn
        || earlyEnd && (!earlyStart || end != 0)
        || earlyCommit && !earlyEnd
        || start != 0 && start < scanEnd
        || end != 0 && end < start
        || (commit != 0 || earlyCommit) && !ended
        || commit != 0 && end > commit
        || finish != 0 && Math.max(start, end) > finish) throw invalid();
    MetadataWork work = null;
    if (ended) {
      // The part before input contributes to the totals even if its timestamps were omitted.
      long duration = (earlyEnd ? input - 1 : end) - start;
      int scanCount = result.getInt("scan_count");
      Measurement inspect = measurement(raw, "inspect_metadata", duration, scanCount);
      Measurement burst = measurement(raw, "burst_probe", duration - inspect.elapsed, scanCount);
      Measurement write =
          measurement(raw, "batch_write", duration - inspect.elapsed - burst.elapsed, scanCount);
      work =
          new MetadataWork(
              inspect.elapsed,
              inspect.count,
              burst.elapsed,
              burst.count,
              write.elapsed,
              write.count);
    }
    putMetadata(result, start, end, earlyStart, earlyEnd, work);
  }

  private record Measurement(long elapsed, int count) {}

  private static Measurement measurement(JSONObject raw, String key, long maxTime, int maxCount)
      throws JSONException {
    JSONArray pair = raw.getJSONArray(key);
    if (pair.length() != 2) throw invalid();
    long duration = integer(pair.get(0), 0, maxTime);
    int count = (int) integer(pair.get(1), 0, maxCount);
    if (duration != 0 && count == 0) throw invalid();
    return new Measurement(duration, count);
  }

  private static void putMetadata(
      JSONObject row, long start, long end, boolean earlyStart, boolean earlyEnd, MetadataWork work)
      throws JSONException {
    row.put("metadata_start_ns", start).put("metadata_end_ns", end);
    if (earlyStart) row.put("metadata_started_before_input", true);
    if (earlyEnd) row.put("metadata_ended_before_input", true);
    if (work != null) work.encode(row);
  }

  private static Apply sanitizeApply(
      JSONObject raw, long input, long observed, List<SlotTimes> slots) throws JSONException {
    long read = time(raw, "read_ns", input, observed);
    long applied = integer(raw, "applied_ns", input, observed);
    int rows = count(raw, "rows", Integer.MAX_VALUE);
    boolean album = flag(raw, "album_filtered"), camera = flag(raw, "camera_filtered");
    Coverage coverage = Coverage.valueOf(string(raw, "destination_coverage"));
    int destination = count(raw, "destination_rows", rows);
    int unknown = count(raw, "unknown_local_rows", rows - destination);
    boolean matchCoverage = flag(raw, "match_coverage");
    int intakeSlots = 0, destinationSlots = 0;
    for (SlotTimes slot : slots) {
      if (slot.intakeBegin <= applied) intakeSlots++;
      if (slot.destinationEarliest != 0 && slot.destinationEarliest <= applied) destinationSlots++;
    }
    int exactIntake = count(raw, "exact_intake", intakeSlots);
    int exactDestination = count(raw, "exact_destination", destinationSlots);
    int weak =
        count(
            raw, "weak_unmatched", intakeSlots + destinationSlots - exactIntake - exactDestination);
    int matched = exactIntake + exactDestination + weak;
    if (read > applied
        || matched > rows
        || (matchCoverage && read == 0)
        || (!matchCoverage && (matched != 0 || coverage != Coverage.UNKNOWN))
        || (coverage == Coverage.UNKNOWN && destination != 0)
        || (coverage == Coverage.PARTIAL) != (unknown > 0)) throw invalid();
    return new Apply(
        read,
        applied,
        rows,
        album,
        camera,
        coverage,
        destination,
        unknown,
        matchCoverage,
        exactIntake,
        exactDestination,
        weak);
  }

  private static JSONObject catalog(
      JSONArray builds,
      JSONArray lists,
      boolean buildOverflow,
      boolean applyOverflow,
      boolean carryInOverflow)
      throws JSONException {
    return new JSONObject()
        .put("version", 1)
        .put("rebuilds", builds)
        .put("rebuild_overflow", buildOverflow)
        .put("applies", lists)
        .put("apply_overflow", applyOverflow)
        .put("carry_in_overflow", carryInOverflow);
  }

  private static JSONObject rebuild(
      long start,
      long scanStart,
      long scanEnd,
      int scanCount,
      long commit,
      int commitCount,
      long finish,
      boolean carryIn,
      boolean earlyScan,
      boolean earlyReturn,
      boolean earlyCommit,
      Outcome outcome)
      throws JSONException {
    return new JSONObject()
        .put("start_ns", start)
        .put("scan_start_ns", scanStart)
        .put("scan_end_ns", scanEnd)
        .put("scan_count", scanCount)
        .put("commit_ns", commit)
        .put("commit_count", commitCount)
        .put("finish_ns", finish)
        .put("carry_in", carryIn)
        .put("scan_started_before_input", earlyScan)
        .put("scan_ended_before_input", earlyReturn)
        .put("commit_before_input", earlyCommit)
        .put("outcome", outcome.name());
  }

  private static JSONArray rows(JSONObject raw, String key, boolean overflow) throws JSONException {
    JSONArray rows = raw.getJSONArray(key);
    if (rows.length() > ROW_LIMIT || overflow && rows.length() != ROW_LIMIT) throw invalid();
    return rows;
  }

  private static boolean flag(JSONObject raw, String key) throws JSONException {
    if (raw.get(key) instanceof Boolean flag) return flag;
    throw invalid();
  }

  private static String string(JSONObject raw, String key) throws JSONException {
    if (raw.get(key) instanceof String name) return name;
    throw invalid();
  }

  private static int count(JSONObject raw, String key, int max) throws JSONException {
    return (int) integer(raw, key, 0, max);
  }

  private static long afterInput(long ns, long input) {
    return ns >= input ? ns : 0;
  }

  private static boolean beforeInput(long ns, long input) {
    return ns != 0 && ns < input;
  }

  private static JSONException invalid() {
    return new JSONException("SD catalog evidence");
  }
}
