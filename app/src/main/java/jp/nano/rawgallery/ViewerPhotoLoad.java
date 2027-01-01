package jp.nano.rawgallery;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import jp.nano.rawgallery.OperationBreadcrumbs.Phase;
import jp.nano.rawgallery.OperationBreadcrumbs.Result;

/** Decodes the viewer's two image stages and transfers ownership only to the current view. */
final class ViewerPhotoLoad {
  private ViewerPhotoLoad() {}

  interface Display {
    void preview(PhotoRepository.Preview source, Bitmap bitmap);

    void previewUnavailable();

    void original(PhotoRepository.Preview source, Bitmap bitmap);

    void originalUnavailable(boolean legacy);

    default void originalUnavailable(boolean legacy, String reason) {
      originalUnavailable(legacy);
    }
  }

  static void read(
      Context context,
      PhotoRepository repository,
      PhotoRepository.Photo photo,
      Handler main,
      BooleanSupplier current,
      Display display) {
    read(context, repository, photo, main, current, display, null);
  }

  static void read(
      Context context,
      PhotoRepository repository,
      PhotoRepository.Photo photo,
      Handler main,
      BooleanSupplier current,
      Display display,
      ViewerTrace trace) {
    BooleanSupplier cancelled =
        () -> Thread.currentThread().isInterrupted() || !current.getAsBoolean();
    if (trace != null) trace.started(ViewerTrace.PREVIEW);
    try {
      var prepared = repository.viewerImage(photo, cancelled);
      PhotoRepository.Preview preview = prepared.preview();
      Bitmap bitmap = prepared.bitmap();
      if (trace != null) trace.decoded(ViewerTrace.PREVIEW, bitmap);
      postImage(
          main,
          current,
          bitmap,
          image -> display.preview(preview, image),
          trace,
          ViewerTrace.PREVIEW);

    } catch (Exception missingPreview) {
      boolean aborted = cancelled(missingPreview, cancelled);
      if (trace != null)
        trace.end(ViewerTrace.PREVIEW, aborted ? ViewerTrace.STALE : ViewerTrace.FAILED);
      if (!aborted)
        postFailure(
            main,
            current,
            () -> {
              OperationBreadcrumbs.record(Phase.VIEWER_PREVIEW, Result.FAILED);
              display.previewUnavailable();
            });
    }
    // A missing thumbnail is not consent to download a cloud original.
    if (E2GalleryMetadata.digest(photo) != null) return;
    readOriginal(context, repository, photo, main, current, display, trace);
  }

  static void readOriginal(
      Context context,
      PhotoRepository repository,
      PhotoRepository.Photo photo,
      Handler main,
      BooleanSupplier current,
      Display display,
      ViewerTrace trace) {
    BooleanSupplier cancelled =
        () -> Thread.currentThread().isInterrupted() || !current.getAsBoolean();
    if (cancelled.getAsBoolean()) {
      if (trace != null) trace.end(ViewerTrace.ORIGINAL, ViewerTrace.STALE);
      return;
    }
    if (trace != null) trace.started(ViewerTrace.ORIGINAL);
    try {
      PhotoRepository.Photo original;
      try {
        original = OriginalCache.obtain(context, photo, repository);
      } catch (PhotoMove.Failure stale) {
        var recovered = repository.recoverDisplay(photo, 4000, cancelled, stale);
        if (trace != null) trace.decoded(ViewerTrace.ORIGINAL, recovered.bitmap());
        postImage(
            main,
            current,
            recovered.bitmap(),
            image -> display.original(recovered.preview(), image),
            trace,
            ViewerTrace.ORIGINAL);
        return;
      }
      repository.withFullPreviewForViewer(
          original,
          cancelled,
          full -> {
            Bitmap high = PhotoRepository.bitmapBounded(full, 4000);
            if (trace != null) trace.decoded(ViewerTrace.ORIGINAL, high);
            postImage(
                main,
                current,
                high,
                image -> display.original(full, image),
                trace,
                ViewerTrace.ORIGINAL);
            return null;
          });
    } catch (Exception unavailable) {
      boolean aborted = cancelled(unavailable, cancelled);
      if (trace != null)
        trace.end(ViewerTrace.ORIGINAL, aborted ? ViewerTrace.STALE : ViewerTrace.FAILED);
      if (!aborted) {
        boolean legacy = unavailable instanceof OriginalCache.LegacyOriginalUnavailable;
        postFailure(
            main,
            current,
            () -> {
              OperationBreadcrumbs.record(
                  Phase.VIEWER_ORIGINAL, legacy ? Result.UNAVAILABLE : Result.FAILED);
              display.originalUnavailable(legacy, OriginalCache.failureReason(unavailable));
            });
      }
    }
  }

  private static boolean cancelled(Exception failure, BooleanSupplier cancelled) {
    if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
    return cancelled.getAsBoolean();
  }

  /** Until delivery succeeds, the load owns the decoded image. */
  static void postImage(
      Handler main, BooleanSupplier current, Bitmap bitmap, Consumer<Bitmap> show) {
    postImage(main, current, bitmap, show, null, ViewerTrace.PREVIEW);
  }

  private static void postImage(
      Handler main,
      BooleanSupplier current,
      Bitmap bitmap,
      Consumer<Bitmap> show,
      ViewerTrace trace,
      int stage) {
    if (!main.post(
        () -> {
          if (current.getAsBoolean()) show.accept(bitmap);
          else {
            bitmap.recycle();
            if (trace != null) trace.end(stage, ViewerTrace.STALE);
          }
        })) {
      bitmap.recycle();
      if (trace != null) trace.end(stage, ViewerTrace.REJECTED);
    }
  }

  private static void postFailure(Handler main, BooleanSupplier current, Runnable failed) {
    main.post(
        () -> {
          if (current.getAsBoolean()) failed.run();
        });
  }
}
