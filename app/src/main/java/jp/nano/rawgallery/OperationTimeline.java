package jp.nano.rawgallery;

import android.content.Context;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Bounded summary history, independent of detailed recording and storage inventories. */
final class OperationTimeline {
  static final String FILE = "operations.jsonl";
  static final String EXTRA = "loupe_trace";
  private static volatile StorageDiagnosticRetention history;

  private OperationTimeline() {}

  static void init(Context context) {
    history = new StorageDiagnosticRetention(context, FILE);
  }

  static byte[] snapshot(Context context) {
    var target = history;
    return target != null && target.belongsTo(context) ? target.snapshot() : null;
  }

  static long id() {
    return ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
  }

  static void operation(OperationBreadcrumbs.Phase phase, OperationBreadcrumbs.Result result) {
    add("operation", 0, "phase", phase, "result", result);
  }

  enum Skip {
    PAUSED,
    EMPTY,
    FOREGROUND,
    ACTIVE,
    NO_MATCH,
    UNAVAILABLE
  }

  enum Point {
    INTAKE_END,
    MOUNT,
    SCHEDULE,
    ACCEPTED,
    REJECTED,
    EXISTING,
    SKIPPED,
    JOB_START,
    JOB_STOP,
    SERVICE_START,
    PROBE_START,
    PROBE_END,
    STEP,
    STATE,
    UNCHANGED,
    BANNER_DRAW,
    DETAILS_DRAW,
    MOVE_FAILURE,
    MOVE_TARGET_DIAGNOSTIC,
    FINISH
  }

  static void mark(long id, Point point) {
    mark(id, point, null, 0, 0);
  }

  static void mark(long id, Point point, Enum<?> label, int first, int second) {
    add("transfer", id, "point", point, "label", label, "a", first, "b", second);
  }

  static void add(String event, long id, Object... fields) {
    var target = history;
    if (target == null) return;
    String row = DiagnosticLog.summaryRow(event, id, fields);
    if (row != null) target.add(List.of(row));
  }

  static boolean copyFields(String event, JSONObject data, JSONObject out) throws JSONException {
    try {
      if ("sd.import".equals(event)) return SdImportTrace.copyFields(data, out);
      if ("operation".equals(event)) {
        var phase = OperationBreadcrumbs.Phase.valueOf(data.getString("phase"));
        if (!OperationBreadcrumbs.checkpoint(phase)) return false;
        out.put("phase", phase.name())
            .put("result", OperationBreadcrumbs.Result.valueOf(data.getString("result")).name());
        return true;
      }
      if (!"transfer".equals(event)) return false;
      Point point = Point.valueOf(data.getString("point"));
      String value = data.optString("label", "");
      Enum<?> label =
          switch (point) {
            case SCHEDULE, ACCEPTED, REJECTED, EXISTING -> StagedTransferState.Wake.valueOf(value);
            case SKIPPED -> Skip.valueOf(value);
            case PROBE_END -> StagedTransferState.DestinationState.valueOf(value);
            case STEP -> StagedTransferState.Step.valueOf(value);
            case STATE, UNCHANGED, BANNER_DRAW, DETAILS_DRAW ->
                StagedTransferState.Phase.valueOf(value);
            case MOVE_FAILURE -> PhotoMoveState.FailureReason.valueOf(value);
            case MOVE_TARGET_DIAGNOSTIC -> PhotoMoveState.TargetDiagnostic.valueOf(value);
            default -> null;
          };
      if (!(data.opt("a") instanceof Integer a) || !(data.opt("b") instanceof Integer b))
        return false;
      out.put("point", point.name());
      switch (point) {
        case PROBE_END -> out.put("elapsed_ms", a);
        case INTAKE_END -> out.put("saved", a).put("index_pending", b);
        case STATE, UNCHANGED, BANNER_DRAW, DETAILS_DRAW -> out.put("pending", a).put("moved", b);
        case MOVE_FAILURE -> out.put("stage", a).put("scan_attempts", b);
        case MOVE_TARGET_DIAGNOSTIC -> {
          var fields = PhotoMoveRevision.fieldNames(b);
          boolean revision = label == PhotoMoveState.TargetDiagnostic.REVISION_MISMATCH;
          boolean readback = label == PhotoMoveState.TargetDiagnostic.READBACK_CHANGED;
          boolean allowed =
              switch ((PhotoMoveState.TargetDiagnostic) label) {
                case READBACK_CHANGED, REVISION_MISMATCH ->
                    a == PhotoMoveState.VERIFIED
                        || a == PhotoMoveState.UPDATING_HISTORY
                        || (readback && a == PhotoMoveState.COPYING);
                case PUBLISH_SECURITY_EXCEPTION, PUBLISH_ZERO_ROWS -> a == PhotoMoveState.VERIFIED;
                default -> a == PhotoMoveState.UPDATING_HISTORY;
              };
          if (!allowed) return false;
          if (Integer.bitCount(b) != fields.size() || (revision || readback) != !fields.isEmpty())
            return false;
          out.put("stage", a).put("fields", new JSONArray(fields));
        }
        default -> {}
      }
      if (label != null) out.put("label", label.name());
      return true;
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }
}
