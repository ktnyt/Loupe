package jp.nano.rawgallery;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;

/** Read-only test APK observation. The recipient runs outside the instrumented app's process. */
public final class ShareReceiptProvider extends ContentProvider {
  enum Result {
    NONE,
    STARTED,
    ENVELOPE,
    STREAM,
    GRANT,
    JPEG,
    OK
  }

  record Receipt(long started, int count, Result result) {
    String label() {
      return "Loupe test receipt " + count + " " + result + " " + started;
    }
  }

  private static volatile Receipt latest = new Receipt(0, 0, Result.NONE);

  static void recordReceipt(Receipt receipt) {
    latest = receipt;
  }

  static Receipt read(Context context) {
    Bundle b =
        context
            .getContentResolver()
            .call(Uri.parse("content://jp.nano.rawgallery.test.receipt"), "latest", null, null);
    if (b == null) throw new IllegalStateException();
    return new Receipt(
        b.getLong("started"), b.getInt("count"), Result.valueOf(b.getString("result")));
  }

  @Override
  public Bundle call(String method, String arg, Bundle extras) {
    if (!"latest".equals(method)
        || !"jp.nano.rawgallery".equals(getCallingPackage())
        || getContext().getPackageManager().checkSignatures(Binder.getCallingUid(), Process.myUid())
            != PackageManager.SIGNATURE_MATCH) throw new SecurityException();
    Receipt receipt = latest;
    Bundle b = new Bundle();
    b.putLong("started", receipt.started());
    b.putInt("count", receipt.count());
    b.putString("result", receipt.result().name());
    return b;
  }

  @Override
  public boolean onCreate() {
    return true;
  }

  @Override
  public String getType(Uri uri) {
    return null;
  }

  @Override
  public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
    throw new UnsupportedOperationException();
  }

  @Override
  public Uri insert(Uri uri, ContentValues values) {
    throw new UnsupportedOperationException();
  }

  @Override
  public int delete(Uri uri, String where, String[] args) {
    throw new UnsupportedOperationException();
  }

  @Override
  public int update(Uri uri, ContentValues values, String where, String[] args) {
    throw new UnsupportedOperationException();
  }
}
