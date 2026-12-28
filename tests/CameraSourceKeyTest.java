import jp.nano.rawgallery.camera.CameraSourceKey;

public final class CameraSourceKeyTest {
  public static void main(String[] args) {
    if (CameraSourceKey.sd("0000-0000", 100) != null
        || CameraSourceKey.sd("primary", 100) != null
        || CameraSourceKey.sd("1234-ABCD", 0) != null)
      throw new AssertionError("Unstable source accepted");
    String card = CameraSourceKey.sd("1234-ABCD", 100);
    if (card == null
        || !card.equals(CameraSourceKey.sd("1234abcd", 100))
        || card.equals(CameraSourceKey.sd("1234-ABCD", 200))
        || card.equals(CameraSourceKey.sd("5678-ABCD", 100)))
      throw new AssertionError("Card serial/geometry separation");
    if (card.contains("1234")) throw new AssertionError("Source metadata leaked into key");
    System.out.println("PASS source keys: card serial/geometry, and non-plaintext IDs");
  }
}
