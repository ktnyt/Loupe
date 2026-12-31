package jp.nano.rawgallery;

import android.app.Instrumentation;
import java.io.IOException;
import java.nio.file.Files;

/** Exercise the production verification and detector entirely offline, using the test APK. */
final class ReviewModelFixture {
  static AutoCloseable install(Instrumentation test) throws IOException {
    var context = test.getTargetContext();
    if (ReviewModel.verifyLocal(context)) return () -> {};
    var target = ReviewModel.file(context);
    if (target.exists()) throw new AssertionError("Unexpected invalid model in test app");
    var installer = new ReviewModel();
    boolean installed =
        installer.install(
            target,
            staging -> {
              try (var input = test.getContext().getAssets().open("efficientdet_lite0.tflite")) {
                ReviewModel.copy(input, staging);
              }
            });
    if (!installed) throw new AssertionError("Offline fixture install failed");
    if (!ReviewModel.verifyLocal(context)) {
      Files.deleteIfExists(target.toPath());
      throw new AssertionError("Published model did not pass local verification");
    }
    return () -> Files.deleteIfExists(target.toPath());
  }
}
