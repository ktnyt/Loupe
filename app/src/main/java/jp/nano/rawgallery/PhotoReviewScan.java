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

  record Member(Photo photo, String reason, float eyeX, float eyeY) {}

  record Candidate(List<Member> members, int highlight) {
    Candidate {
      if (BurstReview.SIMILAR.equals(members.get(highlight).reason())) {
        for (int i = 0; i < members.size(); i++) {
          if (!BurstReview.SIMILAR.equals(members.get(i).reason())) {
            highlight = i;
            break;
          }
        }
      }
    }

    Member featured() {
      return members.get(highlight);
    }

    Photo photo() {
      return featured().photo();
    }
  }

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

    public boolean adjacent(Photo before, Photo after) {
      return photos.adjacent(before, after);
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

  // No bitmap survives a scan step. Cache only model output, keyed by the prepared
  // preview revision. A match still has to pass history, availability and source checks.
  private static final LruCache<String, Boolean> clearSingles = new LruCache<>(40000);
  private static final LruCache<String, float[]> boxes = new LruCache<>(30000);
  private final PhotoReviewActivity.Source source;
  private final int[] pixels = new int[EDGE * EDGE];
  private final short[] luma = new short[EDGE * EDGE];
  private final List<Member> members = new ArrayList<>();
  private final List<BurstReview.Frame> frames = new ArrayList<>();
  private ReviewBirdDetector detector;

  PhotoReviewScan(PhotoReviewActivity.Source source) {
    this.source = source;
  }

  boolean run(BooleanSupplier stopped, Consumer<Progress> publish) throws IOException {
    try {
      return scan(stopped, publish);
    } finally {
      if (detector != null) detector.close();
    }
  }

  private boolean scan(BooleanSupplier stopped, Consumer<Progress> publish) throws IOException {
    var photos = source.eligible(stopped);
    var batch = new ArrayList<Candidate>();
    int visited = 0, unavailable = 0;
    long last = 0;
    for (Photo photo : photos) {
      if (stopped.getAsBoolean() || !source.unchanged()) return false;
      boolean continues =
          visited + 1 < photos.size() && source.adjacent(photo, photos.get(visited + 1));
      boolean readable;
      try {
        readable = inspect(photo, continues || !members.isEmpty());
      } catch (IOException | RuntimeException unreadable) {
        readable = false;
      }
      if (!readable) unavailable++;
      if (!continues || !readable) {
        if (stopped.getAsBoolean() || !source.unchanged()) return false;
        collect(batch);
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

  private void collect(List<Candidate> batch) {
    var grouped = new BitSet();
    if (frames.size() >= 2) {
      for (var group : BurstReview.groups(frames)) {
        List<Member> sequence = new ArrayList<>();
        for (int index : group.indices()) {
          Member item = members.get(index);
          String comparison = group.reasons().get(sequence.size());
          String reason = item.reason().isEmpty() ? comparison : item.reason() + "・" + comparison;
          sequence.add(new Member(item.photo(), reason, item.eyeX(), item.eyeY()));
          grouped.set(index);
        }
        batch.add(new Candidate(List.copyOf(sequence), group.highlight()));
      }
    }
    for (int i = 0; i < members.size(); i++) {
      var item = members.get(i);
      if (!grouped.get(i) && !item.reason().isEmpty()) batch.add(new Candidate(List.of(item), 0));
    }
    members.clear();
    frames.clear();
  }

  private boolean inspect(Photo photo, boolean compare) throws IOException {
    String key = null;
    Bitmap image;
    if (source instanceof Local local) {
      var preview = local.repository.reviewPreview(photo);
      if (preview == null) return false;
      key =
          preview.file.getName() + ":" + preview.file.length() + ":" + preview.file.lastModified();
      if (!compare && clearSingles.get(key) != null) return true;
      image = PreviewDecoder.bitmapBounded(preview, EDGE);
    } else image = source.read(photo, EDGE);
    if (image == null) return false;
    try {
      int w = image.getWidth(), h = image.getHeight();
      image.getPixels(pixels, 0, w, 0, 0, w, h);
      var quality = PhotoQuality.detect(pixels, w, h, luma);
      String reason =
          quality == null
              ? ""
              : switch (quality) {
                case BRIGHT -> "明るすぎる";
                case DARK -> "暗すぎる";
                case BLUR -> "ブレ・ピンボケの疑い";
              };
      if (!compare && quality == null) {
        if (key != null) clearSingles.put(key, true);
        return true;
      }
      if (!source.current(photo)) return false;
      float x = -1, y = -1;
      if (compare) {
        float[] bird;
        if (source instanceof Local local) {
          bird = boxes.get(key);
          if (bird == null) {
            if (detector == null) detector = new ReviewBirdDetector(local.context);
            bird = detector.detect(pixels, w, h);
            if (bird != null) boxes.put(key, bird);
          }
        } else bird = source.bird(pixels, w, h);
        var frame = BurstReview.analyze(pixels, w, h, bird);
        x = frame.eyeX();
        y = frame.eyeY();
        frames.add(frame);
      }
      members.add(new Member(photo, reason, x, y));
      return true;
    } finally {
      image.recycle();
    }
  }
}
