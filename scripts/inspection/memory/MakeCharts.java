import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import javax.imageio.ImageIO;

/** Build-time RGB fixture. Both test images contain the same compressed pixels. */
class MakeCharts {
  public static void main(String[] args) throws Exception {
    var chart = new BufferedImage(5200, 3600, BufferedImage.TYPE_INT_RGB);
    Graphics2D g = chart.createGraphics();
    int[] colors = {0xee2211, 0x22cc33, 0x284cdf, 0xf5d32a};
    for (int i = 0; i < colors.length; i++) {
      g.setColor(new Color(colors[i]));
      g.fillRect((i % 2) * 2600, (i / 2) * 1800, 2600, 1800);
    }
    g.setColor(Color.BLACK);
    for (int x = 2000; x < 3200; x += 8) g.fillRect(x, 1400, 3, 800);
    g.dispose();
    var jpeg = new ByteArrayOutputStream();
    if (!ImageIO.write(chart, "JPEG", jpeg)) throw new IOException("missing JPEG encoder");
    byte[] pixels = jpeg.toByteArray();
    for (int orientation : new int[] {1, 6}) {
      Path file = Path.of(args[0], "chart-" + orientation + ".jpg");
      try (var out =
          new DataOutputStream(Files.newOutputStream(file, StandardOpenOption.CREATE_NEW))) {
        out.writeShort(0xffd8);
        out.writeShort(0xffe1);
        out.writeShort(34);
        out.writeBytes("Exif");
        out.writeShort(0);
        out.writeShort(0x4d4d);
        out.writeShort(42);
        out.writeInt(8);
        out.writeShort(1);
        out.writeShort(0x112);
        out.writeShort(3);
        out.writeInt(1);
        out.writeShort(orientation);
        out.writeShort(0);
        out.writeInt(0);
        out.write(pixels, 2, pixels.length - 2);
      }
    }
  }
}
