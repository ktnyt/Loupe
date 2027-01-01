package jp.nano.rawgallery;

import android.content.Context;
import android.graphics.Bitmap;
import java.io.IOException;
import jp.nano.rawgallery.PhotoRepository.Photo;
import jp.nano.rawgallery.ReviewCache.Result;

/** One worker's scratch space. Only a published preview with matching proof can feed analysis. */
final class ReviewPreparation implements AutoCloseable {
  private final Context context;
  private final PhotoReviewActivity.Source source;
  private final PhotoRepository repository;
  private final ReviewCache cache;
  private final int[] pixels = new int[PhotoReviewScan.EDGE * PhotoReviewScan.EDGE];
  private final short[] luma = new short[pixels.length];
  private ReviewBirdDetector detector;
  private int decoded;
  private boolean requested;

  ReviewPreparation(Context context) {
    this(context, null);
  }

  ReviewPreparation(PhotoReviewActivity.Source source) {
    this(source instanceof PhotoReviewScan.Local local ? local.context : null, source);
  }

  private ReviewPreparation(Context context, PhotoReviewActivity.Source source) {
    this.source = source;
    this.context = context == null ? null : context.getApplicationContext();
    repository = this.context == null ? null : new PhotoRepository(this.context, true);
    cache = this.context == null ? null : new ReviewCache(this.context);
  }

  private java.util.Set<String> retained;

  void beginInventory(int total) {
    try {
      if (cache.needsTrim(total)) retained = new java.util.HashSet<>();
    } catch (android.database.sqlite.SQLiteException unavailable) {
      DiagnosticLog.exception("preparation.analysis", "inventory", unavailable);
    }
  }

  void finishInventory(java.util.function.BooleanSupplier stopped) {
    try {
      if (retained != null) cache.trim(retained, stopped);
    } catch (android.database.sqlite.SQLiteException unavailable) {
      DiagnosticLog.exception("preparation.analysis", "trim", unavailable);
    } finally {
      retained = null;
    }
  }

  boolean ready(Photo photo, boolean burst) throws IOException {
    String revision = repository.reviewRevision(photo);
    if (revision != null && retained != null) retained.add(revision);
    Result result = cache.get(revision);
    return result != null && result.covers(burst);
  }

  boolean prepare(Photo photo, boolean burst) throws IOException {
    return inspect(photo, burst) != null;
  }

  // Foreground review may use freshly computed hints even if storage or inference failed.
  Result inspect(Photo photo, boolean burst) throws IOException {
    if (cache == null) {
      Bitmap image = source.read(photo, PhotoReviewScan.EDGE);
      return image == null ? null : analyze(image, burst);
    }
    String revision = repository.reviewRevision(photo);
    if (revision == null) return null;
    var preview = repository.reviewPreview(photo);
    if (preview == null) return null;
    Result hit = cache.get(revision);
    if (hit != null && hit.covers(burst)) return hit;
    if (source != null && burst && !requested && !ReviewModel.verifyLocal(context)) {
      requested = true;
      ReviewModelJob.request(context);
    }
    Bitmap image = PreviewDecoder.bitmapBounded(preview, PhotoReviewScan.EDGE);
    decoded++;
    Result result = analyze(image, burst);
    if (!revision.equals(repository.reviewRevision(photo))) return null;
    boolean complete = !burst || (detector != null && detector.completed());
    boolean saved = cache.put(revision, complete ? result : new Result(result.quality(), null));
    if (source == null && (!complete || !saved)) return null;
    return result;
  }

  private Result analyze(Bitmap image, boolean burst) {
    try {
      int w = image.getWidth(), h = image.getHeight();
      image.getPixels(pixels, 0, w, 0, 0, w, h);
      var quality = PhotoQuality.detect(pixels, w, h, luma);
      if (!burst) return new Result(quality, null);
      float[] bird;
      if (cache == null) bird = source.bird(pixels, w, h);
      else if (requested && !ReviewModel.ready(context)) bird = null;
      else {
        if (detector == null) detector = new ReviewBirdDetector(context);
        bird = detector.detect(pixels, w, h);
      }
      return new Result(quality, BurstReview.analyze(pixels, w, h, bird));
    } finally {
      image.recycle();
    }
  }

  int decoded() {
    return decoded;
  }

  void forget(Photo photo) throws IOException {
    cache.remove(repository.reviewRevision(photo));
  }

  @Override
  public void close() {
    if (detector != null) detector.close();
    if (cache != null) cache.close();
  }
}
