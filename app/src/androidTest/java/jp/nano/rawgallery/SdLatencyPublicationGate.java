package jp.nano.rawgallery;

import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import java.io.FileNotFoundException;
import java.util.function.Consumer;

/** Holds the importer's update return after a real MediaStore publication. */
final class SdLatencyPublicationGate extends ContentProvider {
  private final ContentResolver media;
  private final Consumer<Uri> afterPublish;

  private SdLatencyPublicationGate(ContentResolver media, Consumer<Uri> afterPublish) {
    this.media = media;
    this.afterPublish = afterPublish;
  }

  static ContentResolver wrap(Context context, Consumer<Uri> afterPublish) {
    var provider = new SdLatencyPublicationGate(context.getContentResolver(), afterPublish);
    var info = new ProviderInfo();
    info.authority = "media";
    provider.attachInfo(context, info);
    return ContentResolver.wrap(provider);
  }

  @Override
  public boolean onCreate() {
    return true;
  }

  @Override
  public String getType(Uri uri) {
    return media.getType(uri);
  }

  @Override
  public Cursor query(Uri uri, String[] columns, String where, String[] args, String order) {
    return media.query(uri, columns, where, args, order);
  }

  @Override
  public Cursor query(Uri uri, String[] columns, Bundle args, CancellationSignal stop) {
    return media.query(uri, columns, args, stop);
  }

  @Override
  public Uri insert(Uri uri, ContentValues values) {
    return media.insert(uri, values);
  }

  @Override
  public Uri insert(Uri uri, ContentValues values, Bundle args) {
    return media.insert(uri, values, args);
  }

  @Override
  public int update(Uri uri, ContentValues values, String where, String[] args) {
    return afterUpdate(uri, values, media.update(uri, values, where, args));
  }

  @Override
  public int update(Uri uri, ContentValues values, Bundle args) {
    return afterUpdate(uri, values, media.update(uri, values, args));
  }

  private int afterUpdate(Uri uri, ContentValues values, int changed) {
    Integer pending = values.getAsInteger(MediaStore.MediaColumns.IS_PENDING);
    if (changed == 1 && pending != null && pending == 0) afterPublish.accept(uri);
    return changed;
  }

  @Override
  public int delete(Uri uri, String where, String[] args) {
    return media.delete(uri, where, args);
  }

  @Override
  public int delete(Uri uri, Bundle args) {
    return media.delete(uri, args);
  }

  @Override
  public Bundle call(String method, String arg, Bundle extras) {
    return media.call("media", method, arg, extras);
  }

  @Override
  public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
    return media.openFileDescriptor(uri, mode);
  }
}
