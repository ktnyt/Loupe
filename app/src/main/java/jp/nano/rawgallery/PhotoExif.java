package jp.nano.rawgallery;

import androidx.exifinterface.media.ExifInterface;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;

final class PhotoExif {
  record Field(String label, String value) {}

  private static final DateTimeFormatter ORIGINAL =
      DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT)
          .withResolverStyle(ResolverStyle.STRICT);
  private static final DateTimeFormatter DISPLAY =
      DateTimeFormatter.ofPattern("uuuu/MM/dd HH:mm:ss", Locale.ROOT);

  private PhotoExif() {}

  static List<Field> read(InputStream input) throws IOException {
    ExifInterface exif = new ExifInterface(input);
    return fields(exif::getAttribute, tag -> exif.getAttributeDouble(tag, Double.NaN));
  }

  static List<Field> fields(Function<String, String> text, ToDoubleFunction<String> number) {
    List<Field> fields = new ArrayList<>();
    String make = clean(text.apply(ExifInterface.TAG_MAKE));
    String model = clean(text.apply(ExifInterface.TAG_MODEL));
    String camera =
        model.regionMatches(true, 0, make, 0, make.length()) ? model : (make + " " + model).trim();
    if (!camera.isEmpty()) fields.add(new Field("カメラ", camera));
    String lens = clean(text.apply(ExifInterface.TAG_LENS_MODEL));
    if (!lens.isEmpty()) fields.add(new Field("レンズ", lens));

    double focal = number.applyAsDouble(ExifInterface.TAG_FOCAL_LENGTH);
    double equivalent = number.applyAsDouble(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM);
    String length = focal >= .01 && focal <= 65535 ? decimal(focal) + " mm" : "";
    if (equivalent >= 1 && equivalent <= 65535 && equivalent == Math.rint(equivalent)) {
      String converted = "35mm換算 " + (int) equivalent + " mm";
      length = length.isEmpty() ? converted : length + "（" + converted + "）";
    }
    if (!length.isEmpty()) fields.add(new Field("焦点距離", length));

    double aperture = number.applyAsDouble(ExifInterface.TAG_F_NUMBER);
    if (aperture >= .01 && aperture <= 1000) fields.add(new Field("F値", "F" + decimal(aperture)));
    double iso = number.applyAsDouble(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY);
    if (Double.isNaN(iso) || iso == 65535) iso = number.applyAsDouble(ExifInterface.TAG_ISO_SPEED);
    if (iso >= 1 && iso <= Integer.MAX_VALUE && iso == Math.rint(iso))
      fields.add(new Field("ISO", Integer.toString((int) iso)));
    double seconds = number.applyAsDouble(ExifInterface.TAG_EXPOSURE_TIME);
    if (seconds >= .000000001 && seconds <= 86400)
      fields.add(new Field("シャッター速度", shutter(seconds) + " 秒"));
    double bias = number.applyAsDouble(ExifInterface.TAG_EXPOSURE_BIAS_VALUE);
    if (Math.abs(bias) <= 100 && (bias == 0 || Math.abs(bias) >= .005))
      fields.add(new Field("露出補正", (bias > 0 ? "+" : "") + decimal(bias) + " EV"));

    String date = text.apply(ExifInterface.TAG_DATETIME_ORIGINAL);
    if (date != null && date.length() == 19 && !date.startsWith("0000")) {
      try {
        fields.add(new Field("撮影日時", LocalDateTime.parse(date, ORIGINAL).format(DISPLAY)));
      } catch (DateTimeParseException ignored) {
        // Incomplete camera timestamps are common when the clock has never been set.
      }
    }
    return List.copyOf(fields);
  }

  private static String clean(String text) {
    if (text == null) return "";
    return text.substring(0, Math.min(text.length(), 128))
        .replaceAll("[\\p{Cc}\\p{Cf}\\p{Z}]+", " ")
        .trim();
  }

  private static String shutter(double seconds) {
    double reciprocal = 1 / seconds;
    if (reciprocal >= 2 && Math.abs(reciprocal - Math.round(reciprocal)) < .05)
      return "1/" + Math.round(reciprocal);
    return BigDecimal.valueOf(seconds)
        .round(new MathContext(4, RoundingMode.HALF_UP))
        .stripTrailingZeros()
        .toPlainString();
  }

  private static String decimal(double value) {
    return BigDecimal.valueOf(value)
        .setScale(2, RoundingMode.HALF_UP)
        .stripTrailingZeros()
        .toPlainString();
  }
}
