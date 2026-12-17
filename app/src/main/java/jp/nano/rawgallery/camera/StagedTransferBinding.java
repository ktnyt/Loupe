package jp.nano.rawgallery.camera;

/** In-memory binding required to correlate the intake and publication of a staged item. */
public interface StagedTransferBinding {
  String id();

  String sourceUri();

  String sourceVolume();

  String volume();

  String epoch();

  long added();
}
