package jp.nano.rawgallery.camera;

import java.io.IOException;

@FunctionalInterface
interface CameraCommitCheck {
  CameraCommitCheck NONE = () -> {};

  void check() throws IOException;
}
