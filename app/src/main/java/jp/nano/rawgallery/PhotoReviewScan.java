package jp.nano.rawgallery;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.SystemClock;
import java.io.IOException;
import java.util.*;
import java.util.function.*;
import jp.nano.rawgallery.PhotoRepository.Photo;

/** Low-priority, user-initiated analysis. No fallback to an original or a generated image. */
final class PhotoReviewScan {
  static final int EDGE = 384;

  record Member(Photo photo, List<String> reasons, float eyeX, float eyeY) {
    Member(Photo photo, String reason, float eyeX, float eyeY) {
      this(photo, reason.isEmpty() ? List.of() : List.of(reason), eyeX, eyeY);
    }

    String reason() {
      return String.join("・", reasons);
    }

    Member withReason(String reason) {
      var result = new ArrayList<>(reasons);
      result.add(reason);
      return new Member(photo, List.copyOf(result), eyeX, eyeY);
    }
  }

  record Candidate(List<Member> members, int highlight, String filter) {
    Candidate(List<Member> members, int highlight) {
      this(members, preferred(members, highlight), "");
    }

    private static int preferred(List<Member> members, int highlight) {
      if (BurstReview.SIMILAR.equals(members.get(highlight).reason())) {
        for (int i = 0; i < members.size(); i++)
          if (!BurstReview.SIMILAR.equals(members.get(i).reason())) return i;
      }
      return highlight;
    }

    List<Candidate> matching(String reason) {
      var matches = new ArrayList<Candidate>();
      for (int i = 0; i < members.size(); i++)
        if (members.get(i).reasons().contains(reason))
          matches.add(new Candidate(members, i, reason));
      return matches;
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
    final Context context;
    private final PhotoRepository repository;
    private final PhotoReviewSource photos;
    private final PhotoReviewBlocker blocker;

    public Object stamp() {
      return photos.stamp();
    }

    public boolean resume(Object key) {
      return key instanceof PhotoReviewSource.Stamp stamp && photos.resume(stamp);
    }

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

  private final PhotoReviewActivity.Source source;
  private final ReviewPreparation preparation;
  private final List<Member> members = new ArrayList<>();
  private final List<BurstReview.Frame> frames = new ArrayList<>();

  PhotoReviewScan(PhotoReviewActivity.Source source) {
    this.source = source;
    preparation = new ReviewPreparation(source);
  }

  boolean run(BooleanSupplier stopped, Consumer<Progress> publish) throws IOException {
    try {
      return scan(stopped, publish);
    } finally {
      preparation.close();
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

  static final String MISSING_BIRD = "鳥が見当たらない";

  // The caller splits sequences at protected, unreadable or unrelated frames. Only a
  // successful negative detection counts. Ambiguous detections are not negatives.
  static BitSet missingBirds(List<BurstReview.Frame> sequence) {
    var missing = new BitSet();
    boolean seen = false;
    for (int i = 0; i < sequence.size(); i++) {
      var frame = sequence.get(i);
      if (frame == null || frame.scene() == null) continue;
      if (frame.box() != null) seen = true;
      else if (frame.absent()) missing.set(i);
    }
    if (!seen) missing.clear();
    return missing;
  }

  private void collect(List<Candidate> batch) {
    var grouped = new BitSet();
    if (frames.size() >= 2) {
      var missing = missingBirds(frames);
      for (int i = missing.nextSetBit(0); i >= 0; i = missing.nextSetBit(i + 1))
        members.set(i, members.get(i).withReason(MISSING_BIRD));
      for (var group : BurstReview.groups(frames)) {
        List<Member> sequence = new ArrayList<>();
        for (int index : group.indices()) {
          Member item = members.get(index);
          String comparison = group.reasons().get(sequence.size());
          sequence.add(item.withReason(comparison));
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
    var result = preparation.inspect(photo, compare);
    if (result == null) return false;
    if (!compare && result.quality() == null) return true;
    // Every suggested photo still needs fresh source and protection checks, including cache hits.
    if (!source.current(photo)) return false;
    String reason =
        result.quality() == null
            ? ""
            : switch (result.quality()) {
              case BRIGHT -> "明るすぎる";
              case DARK -> "暗すぎる";
              case BLUR -> "ブレ・ピンボケの疑い";
            };
    var frame = result.frame();
    if (compare) frames.add(frame);
    members.add(
        new Member(
            photo, reason, frame == null ? -1 : frame.eyeX(), frame == null ? -1 : frame.eyeY()));
    return true;
  }
}
