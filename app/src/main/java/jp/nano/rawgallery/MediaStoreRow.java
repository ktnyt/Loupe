package jp.nano.rawgallery;

import android.database.Cursor;
import android.os.Bundle;
import android.provider.DocumentsContract;
import java.io.IOException;

/** Validates MediaStore query results before callers trust their contents or absence. */
public final class MediaStoreRow {
  private MediaStoreRow() {}

  public static void requireComplete(Cursor cursor) throws IOException {
    if (cursor == null) throw new IOException("Photo status could not be read");
    Bundle extras = cursor.getExtras();
    if (extras == null
        || extras.getBoolean(DocumentsContract.EXTRA_LOADING)
        || extras.containsKey(DocumentsContract.EXTRA_ERROR))
      throw new IOException("Photo status is incomplete");
  }

  /** The only authoritative absence is a complete, consistent zero-row result. */
  public static boolean moveToOnlyRow(Cursor cursor) throws IOException {
    requireComplete(cursor);
    int count = cursor.getCount();
    if (count != 0 && count != 1) throw new IOException("Photo status is ambiguous");
    boolean hasRow = cursor.moveToFirst();
    if (count != cursor.getCount() || hasRow != (count == 1))
      throw new IOException("Photo status changed during lookup");
    requireComplete(cursor);
    return hasRow;
  }
}
