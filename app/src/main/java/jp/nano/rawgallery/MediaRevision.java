package jp.nano.rawgallery;

import android.net.Uri;

/** Identifies an observed revision of a MediaStore row. */
record MediaRevision(Uri canonical, String epoch, long added, long modified) {}
