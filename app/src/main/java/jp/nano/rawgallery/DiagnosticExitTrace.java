package jp.nano.rawgallery;

import android.app.ApplicationExitInfo;
import android.os.Build;
import com.google.protobuf.CodedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Extracts code locations from Android traces without retaining or exporting the raw trace. */
final class DiagnosticExitTrace {
  static final int MAX_REPORT_TRACES = 4;
  static final int MAX_TRACE_BYTES = 512 * 1024;
  private static final int MAX_FRAMES = 12;
  private static final Pattern PID = Pattern.compile("^----- pid ([0-9]{1,10}) at ");
  private static final Pattern JAVA_FRAME =
      Pattern.compile(
          "^\\s*at ([A-Za-z0-9_.$]{1,240})\\.([A-Za-z0-9_$<>-]{1,240})\\("
              + "(?:[A-Za-z0-9_.$-]{1,240}:([0-9]{1,8})|Native method|Unknown Source)\\)$");
  private static final Set<String> NATIVE_LIBRARIES =
      Set.of(
          "libloupe_raw.so",
          "libmediapipe_tasks_vision_jni.so",
          "libc.so",
          "libart.so",
          "libandroid_runtime.so",
          "libc++_shared.so",
          "liblog.so");
  private static final Pattern BUILD_ID = Pattern.compile("(?:[0-9a-fA-F]{2}){4,32}");

  private DiagnosticExitTrace() {}

  static void addTo(JSONObject row, ApplicationExitInfo exit) throws JSONException {
    boolean nativeCrash = exit.getReason() == ApplicationExitInfo.REASON_CRASH_NATIVE;
    if (nativeCrash && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
      row.put("trace_status", "unsupported");
      return;
    }
    byte[] bytes;
    try (InputStream trace = exit.getTraceInputStream()) {
      if (trace == null) {
        row.put("trace_status", "unavailable");
        return;
      }
      bytes = readPrefix(trace);
    } catch (IOException | RuntimeException ignored) {
      row.put("trace_status", "unavailable");
      return;
    }
    JSONArray frames;
    try {
      frames = nativeCrash ? nativeFrames(bytes, exit.getPid()) : anrFrames(bytes, exit.getPid());
    } catch (IOException | LinkageError | RuntimeException ignored) {
      frames = new JSONArray();
    }
    if (frames.length() > 0) {
      row.put("trace_status", "available");
      row.put(nativeCrash ? "native_frames" : "main_thread_frames", frames);
    } else {
      row.put("trace_status", bytes.length >= MAX_TRACE_BYTES ? "scan_limit" : "unrecognized");
    }
  }

  private static byte[] readPrefix(InputStream input) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    byte[] buffer = new byte[8192];
    while (bytes.size() < MAX_TRACE_BYTES) {
      int count = input.read(buffer, 0, Math.min(buffer.length, MAX_TRACE_BYTES - bytes.size()));
      if (count <= 0) break;
      bytes.write(buffer, 0, count);
    }
    return bytes.toByteArray();
  }

  static JSONArray anrFrames(byte[] bytes, int expectedPid) throws IOException, JSONException {
    JSONArray frames = new JSONArray();
    if (expectedPid <= 0) return frames;
    var reader = new BufferedReader(new StringReader(new String(bytes, StandardCharsets.UTF_8)));
    boolean matchingProcess = false;
    boolean mainThread = false;
    for (String line; (line = reader.readLine()) != null; ) {
      if (line.startsWith("----- ")) {
        if (mainThread) break;
        var header = PID.matcher(line);
        matchingProcess = header.find() && Integer.toString(expectedPid).equals(header.group(1));
      } else if (matchingProcess && line.startsWith("\"")) {
        if (mainThread) break;
        mainThread = line.startsWith("\"main\" ");
      } else if (mainThread && line.length() <= 800) {
        var match = JAVA_FRAME.matcher(line);
        if (!match.matches()) continue;
        int lineNumber = match.group(3) == null ? -1 : Integer.parseInt(match.group(3));
        if (line.endsWith("(Native method)")) lineNumber = -2;
        JSONObject raw =
            new JSONObject()
                .put("class", match.group(1))
                .put("method", match.group(2))
                .put("line", lineNumber);
        JSONObject safe = DiagnosticExport.knownFrame(raw);
        if (safe != null) frames.put(safe);
        if (frames.length() >= MAX_FRAMES) break;
      }
    }
    return frames;
  }

  // See AOSP debuggerd/proto/tombstone.proto. Match the crashing TID (field 6) to
  // the key in the threads map (field 16), then project only current_backtrace.
  static JSONArray nativeFrames(byte[] bytes, int expectedPid) throws IOException, JSONException {
    if (expectedPid <= 0) return new JSONArray();
    int pid = 0;
    int tid = 0;
    CodedInputStream input = CodedInputStream.newInstance(bytes);
    for (int tag; (tag = input.readTag()) != 0 && (pid == 0 || tid == 0); ) {
      if (tag == 40) pid = input.readUInt32();
      else if (tag == 48) tid = input.readUInt32();
      else if (!skip(input, tag)) break;
    }
    if (pid != expectedPid || tid <= 0) return new JSONArray();

    input = CodedInputStream.newInstance(bytes);
    for (int tag; (tag = input.readTag()) != 0; ) {
      if (tag == 130) {
        byte[] thread = matchingThread(input.readByteArray(), tid);
        if (thread != null) return nativeBacktrace(thread);
      } else if (!skip(input, tag)) break;
    }
    return new JSONArray();
  }

  private static byte[] matchingThread(byte[] entry, int tid) throws IOException {
    CodedInputStream input = CodedInputStream.newInstance(entry);
    int key = 0;
    byte[] thread = null;
    for (int tag; (tag = input.readTag()) != 0; ) {
      if (tag == 8) key = input.readUInt32();
      else if (tag == 18) thread = input.readByteArray();
      else if (!skip(input, tag)) return null;
      if (key != 0 && thread != null) return key == tid ? thread : null;
    }
    return null;
  }

  private static JSONArray nativeBacktrace(byte[] thread) throws IOException, JSONException {
    JSONArray frames = new JSONArray();
    CodedInputStream input = CodedInputStream.newInstance(thread);
    for (int tag; (tag = input.readTag()) != 0; ) {
      if (tag == 34) {
        JSONObject frame = nativeFrame(input.readByteArray());
        if (frame != null) frames.put(frame);
        if (frames.length() >= MAX_FRAMES) break;
      } else if (!skip(input, tag)) break;
    }
    return frames;
  }

  private static JSONObject nativeFrame(byte[] bytes) throws IOException, JSONException {
    CodedInputStream input = CodedInputStream.newInstance(bytes);
    long relativePc = 0;
    String library = "";
    String buildId = "";
    for (int tag; (tag = input.readTag()) != 0; ) {
      if (tag == 8) relativePc = input.readUInt64();
      else if (tag == 50) {
        String path = input.readString();
        library = path.substring(Math.max(path.lastIndexOf('/'), path.lastIndexOf('!')) + 1);
      } else if (tag == 66) buildId = input.readString();
      else if (!skip(input, tag)) return null;
    }
    if (!NATIVE_LIBRARIES.contains(library) || relativePc < 0 || relativePc > 0xFFFFFFFFL)
      return null;
    JSONObject frame = new JSONObject().put("library", library).put("relative_pc", relativePc);
    if (BUILD_ID.matcher(buildId).matches()) frame.put("build_id", buildId);
    return frame;
  }

  private static boolean skip(CodedInputStream input, int tag) throws IOException {
    // The tombstone schema uses no groups, so skipField never has to recurse.
    return (tag & 7) != 3 && input.skipField(tag);
  }
}
