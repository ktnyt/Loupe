package jp.nano.rawgallery;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.SystemClock;
import android.util.LruCache;
import java.io.IOException;
import java.util.*;
import java.util.function.*;
import jp.nano.rawgallery.PhotoRepository.Photo;

/** Low-priority, user-initiated analysis. No fallback to an original or a generated image. */
final class PhotoReviewScan {
  static final int EDGE = 384;

  record Candidate(Photo photo, PhotoQuality.Reason reason) {}

  record Progress(
      int visited, int total, int unavailable, List<Candidate> additions, boolean done) {}

  static final class Local implements PhotoReviewActivity.Source {
    private final Context context;
    private final PhotoRepository repository;
    private final PhotoReviewSource photos;
    private final PhotoReviewBlocker blocker;

    public String blocker() {
      return blocker.describe();
    }

    public String stage() {
      return photos.stage;
    }

    Local(Context context) {
      this.context = context.getApplicationContext();
      repository = new PhotoRepository(this.context, true);
      blocker = new PhotoReviewBlocker(this.context);
      photos = new PhotoReviewSource(this.context);
    }

    public boolean unchanged() {
      return photos.unchanged();
    }

    public boolean busy() {
      return PhotoReviewSource.busy(context);
    }

    public List<Photo> eligible(BooleanSupplier stopped) throws IOException {
      blocker.reset();
      return photos.eligible(stopped);
    }

    public boolean current(Photo photo) throws IOException {
      return photos.current(photo);
    }

    public Bitmap read(Photo photo, int edge) throws IOException {
      var preview = repository.reviewPreview(photo);
      return preview == null ? null : PreviewDecoder.bitmapBounded(preview, edge);
    }
  }

  // Only memoize negative results. A candidate always requires a fresh, readable preview.
  private static final LruCache<String, Boolean> clear = new LruCache<>(40000);
  private final PhotoReviewActivity.Source source;
  private final int[] pixels = new int[EDGE * EDGE];
  private final short[] luma = new short[EDGE * EDGE];

  PhotoReviewScan(PhotoReviewActivity.Source source) {
    this.source = source;
  }

  boolean run(BooleanSupplier stopped, Consumer<Progress> publish) throws IOException {
    var photos = source.eligible(stopped);
    var batch = new ArrayList<Candidate>();
    int visited = 0, unavailable = 0;
    long last = 0;
    for (Photo photo : photos) {
      if (stopped.getAsBoolean() || !source.unchanged()) return false;
      try {
        if (!inspect(photo, batch)) unavailable++;
      } catch (IOException | RuntimeException unreadable) {
        unavailable++;
      }
      visited++;
      long now = SystemClock.elapsedRealtime();
      if (now - last >= 350 && visited < photos.size()) {
        publish.accept(
            new Progress(visited, photos.size(), unavailable, List.copyOf(batch), false));
        batch.clear();
        last = now;
      }
    }
    if (stopped.getAsBoolean() || !source.unchanged()) return false;
    publish.accept(new Progress(visited, photos.size(), unavailable, List.copyOf(batch), true));
    return true;
  }

  private boolean inspect(Photo photo, List<Candidate> batch) throws IOException {
    String key = null;
    Bitmap image;
    if (source instanceof Local local) {
      var preview = local.repository.reviewPreview(photo);
      if (preview == null) return false;
      key =
          preview.file.getName() + ":" + preview.file.length() + ":" + preview.file.lastModified();
      if (clear.get(key) != null) return true;
      image = PreviewDecoder.bitmapBounded(preview, EDGE);
    } else image = source.read(photo, EDGE);
    if (image == null) return false;
    try {
      int w = image.getWidth(), h = image.getHeight();
      image.getPixels(pixels, 0, w, 0, 0, w, h);
      var reason = PhotoQuality.detect(pixels, w, h, luma);
      if (reason != null) {
        if (!source.current(photo)) return false;
        batch.add(new Candidate(photo, reason));
      } else if (key != null) clear.put(key, true);
      return true;
    } finally {
      image.recycle();
    }
  }
}
