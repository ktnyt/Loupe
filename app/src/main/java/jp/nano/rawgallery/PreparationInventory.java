package jp.nano.rawgallery;

import android.content.Context;
import android.util.AtomicFile;
import java.io.*;
import java.util.*;

/** Only revision digests are retained. A prior observation never authorizes a cache hit. */
final class PreparationInventory {
  private final AtomicFile checkpoint;
  private final Set<String> previous = new HashSet<>();
  private final Set<String> ready = new HashSet<>();
  private final String[] keys;
  private boolean comparable;
  int missing, unreadable, reused, absent, added;
  private static final int LIMIT = 100000;

  PreparationInventory(Context context, int size) {
    keys = new String[size];
    checkpoint = new AtomicFile(new File(context.getCacheDir(), "prepared-keys-v1"));
    try (var in = new DataInputStream(new BufferedInputStream(checkpoint.openRead()))) {
      int count = in.readInt();
      if (count < 0 || count > LIMIT) return;
      for (int i = 0; i < count; i++) {
        String key = in.readUTF();
        if (key.length() != 64) throw new IOException("Invalid preview digest");
        previous.add(key);
      }
      comparable = previous.size() == count && in.read() == -1;
    } catch (IOException ignored) {
      // Cache eviction and a first run have no comparison baseline.
    }
    if (!comparable) previous.clear();
  }

  void observe(int i, String key, boolean hit, boolean error) {
    keys[i] = key;
    if (previous.remove(key)) {
      if (hit) reused++;
      else if (error) unreadable++;
      else missing++;
    } else if (hit && comparable && !ready.contains(key)) added++;
    if (hit) ready.add(key);
  }

  int left() {
    return comparable ? previous.size() : -1;
  }

  int count(int n) {
    return comparable ? n : -1;
  }

  void generated(int i) {
    ready.add(keys[i]);
  }

  void persist() {
    if (ready.size() > LIMIT) {
      checkpoint.delete();
      return;
    }
    FileOutputStream stream = null;
    try {
      stream = checkpoint.startWrite();
      var out = new DataOutputStream(new BufferedOutputStream(stream));
      out.writeInt(ready.size());
      for (String key : ready) out.writeUTF(key);
      out.flush();
      checkpoint.finishWrite(stream);
    } catch (IOException e) {
      if (stream != null) checkpoint.failWrite(stream);
      DiagnosticLog.exception("preparation.run", "checkpoint", e);
    }
  }
}
