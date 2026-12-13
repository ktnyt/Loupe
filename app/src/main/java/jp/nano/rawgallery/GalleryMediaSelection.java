package jp.nano.rawgallery;

import android.content.ContentResolver;
import android.database.Cursor;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.provider.MediaStore;
import java.util.Arrays;
import java.util.Collections;
import java.util.stream.Stream;

/** Selects the same formats for the gallery scan and its explicit export-time count. */
final class GalleryMediaSelection {
  private GalleryMediaSelection() {}

  private static final String[] PATTERNS =
      Stream.concat(Arrays.stream(RawFormats.patterns()), Arrays.stream(VideoFormats.patterns()))
          .toArray(String[]::new);
  private static final String FILTER =
      "("
          + String.join(
              " OR ",
              Collections.nCopies(
                  PATTERNS.length, MediaStore.Files.FileColumns.DISPLAY_NAME + " LIKE ?"))
          + ")";

  static Cursor scan(ContentResolver resolver, String volume, String[] projection) {
    return resolver.query(
        MediaStore.Files.getContentUri(volume),
        projection,
        FILTER,
        PATTERNS,
        MediaStore.Files.FileColumns.DATE_MODIFIED + " DESC");
  }

  static Cursor count(
      ContentResolver resolver,
      String volume,
      String[] projection,
      int limit,
      CancellationSignal cancellation) {
    var query = new Bundle();
    query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, FILTER);
    query.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, PATTERNS);
    query.putInt(ContentResolver.QUERY_ARG_LIMIT, limit);
    return resolver.query(MediaStore.Files.getContentUri(volume), projection, query, cancellation);
  }
}
