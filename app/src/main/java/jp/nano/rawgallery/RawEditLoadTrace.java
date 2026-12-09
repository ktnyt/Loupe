package jp.nano.rawgallery;

/** The editor reports an accepted load and its first UI outcome through the host application. */
interface RawEditLoadTrace {
  String START = "raw_edit.load.start";
  String END = "raw_edit.load.end";

  enum Outcome {
    PREVIEW_APPLIED,
    IO,
    NATIVE,
    MEMORY,
    RUNTIME,
    CANCELLED
  }

  interface Host {
    RawEditLoadTrace beginRawEditLoad();
  }

  void finish(Outcome outcome);
}
