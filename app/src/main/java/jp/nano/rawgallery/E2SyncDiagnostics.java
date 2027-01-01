package jp.nano.rawgallery;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import java.io.IOException;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

/** Report only fixed failure categories and local code positions. Never report provider text. */
final class E2SyncDiagnostics {
  private E2SyncDiagnostics() {}

  private static final Pattern HTTP = Pattern.compile("IDrive e2の転送失敗 \\(HTTP ([0-9]{3})\\)");
  private static final Pattern SAFE =
      Pattern.compile(
          "(HTTP_[0-9]{3}|SPACE|TIMEOUT|PERMISSION|IO|MISSING|OTHER)(_(E2Archive|E2Photos|E2RecoveryCatalog|E2AutoSync|ArchiveStore|E2CatalogSync|E2Settings|PhotoRepository)_[0-9]{1,6}){0,3}");

  static String reason(Exception e) {
    var http = HTTP.matcher(e.getMessage() == null ? "" : e.getMessage());
    String category =
        http.matches()
            ? "HTTP_" + http.group(1)
            : E2Archive.isLowSpace(e)
                ? "SPACE"
                : e instanceof java.net.SocketTimeoutException
                    ? "TIMEOUT"
                    : e instanceof java.io.FileNotFoundException
                        ? "MISSING"
                        : e instanceof IOException
                            ? "IO"
                            : e instanceof SecurityException ? "PERMISSION" : "OTHER";
    StringBuilder code = new StringBuilder(category);
    int count = 0;
    for (StackTraceElement frame : e.getStackTrace()) {
      String name = frame.getClassName();
      if (!name.startsWith("jp.nano.rawgallery.") || frame.getLineNumber() <= 0) continue;
      String owner = name.substring(name.lastIndexOf('.') + 1).split("\\$", 2)[0];
      String next = code + "_" + owner + "_" + frame.getLineNumber();
      if (!SAFE.matcher(next).matches()) continue;
      code.append('_').append(owner).append('_').append(frame.getLineNumber());
      if (++count == 3) break;
    }
    return code.toString();
  }

  static void itemFailure(Context context, Exception e, PhotoRepository.Photo photo) {
    String code = reason(e);
    Log.w(
        "LoupeE2Flow",
        "original error="
            + code
            + " type="
            + (photo.isVideo() ? "video" : photo.isJpeg() ? "jpeg" : "raw")
            + " sizeKnown="
            + (photo.size > 0));
    E2AutoSync.state(context)
        .edit()
        .putString("itemError", code)
        .putLong("itemErrorAt", System.currentTimeMillis())
        .apply();
  }

  static void append(SharedPreferences prefs, JSONObject summary) throws JSONException {
    for (String key : new String[] {"itemError", "catalogError"}) {
      String code = prefs.getString(key, "");
      if (SAFE.matcher(code).matches()) summary.put(key, code);
    }
    for (String key : new String[] {"itemErrorAt", "catalogAt", "catalogMs"})
      if (prefs.contains(key)) summary.put(key, prefs.getLong(key, 0));
    if (prefs.contains("catalogRows")) summary.put("catalogRows", prefs.getInt("catalogRows", 0));
  }
}
