package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.assertEquals;

import androidx.exifinterface.media.ExifInterface;
import java.util.List;
import java.util.Map;
import jp.nano.rawgallery.PhotoExif.Field;
import org.junit.jupiter.api.Test;

final class PhotoExifTest {
  @Test
  void displaysOnlyShootingMetadataAndKeepsTheCameraClockTime() {
    var text =
        Map.of(
            ExifInterface.TAG_MAKE, "Canon",
            ExifInterface.TAG_MODEL, "CANON EOS R5",
            ExifInterface.TAG_LENS_MODEL, " RF50mm F1.8 STM ",
            ExifInterface.TAG_DATETIME_ORIGINAL, "2024:02:29 23:58:03",
            ExifInterface.TAG_GPS_LATITUDE, "35/1,0/1,0/1",
            ExifInterface.TAG_BODY_SERIAL_NUMBER, "12345");
    var numbers =
        Map.of(
            ExifInterface.TAG_FOCAL_LENGTH, 50d,
            ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 75d,
            ExifInterface.TAG_F_NUMBER, 2.8,
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 400d,
            ExifInterface.TAG_EXPOSURE_TIME, 1d / 250,
            ExifInterface.TAG_EXPOSURE_BIAS_VALUE, 1d / 3);
    assertEquals(
        List.of(
            new Field("カメラ", "CANON EOS R5"),
            new Field("レンズ", "RF50mm F1.8 STM"),
            new Field("焦点距離", "50 mm（35mm換算 75 mm）"),
            new Field("F値", "F2.8"),
            new Field("ISO", "400"),
            new Field("シャッター速度", "1/250 秒"),
            new Field("露出補正", "+0.33 EV"),
            new Field("撮影日時", "2024/02/29 23:58:03")),
        fields(text, numbers));
  }

  @Test
  void missingAndInvalidValuesDoNotProduceDefaults() {
    assertEquals(List.of(), fields(Map.of(), Map.of()));
    assertEquals(
        List.of(),
        fields(
            Map.of(
                ExifInterface.TAG_DATETIME_ORIGINAL, "2025:02:29 15:23:00",
                ExifInterface.TAG_LENS_MODEL, " \t\n"),
            Map.of(
                ExifInterface.TAG_FOCAL_LENGTH, 0d,
                ExifInterface.TAG_F_NUMBER, Double.POSITIVE_INFINITY,
                ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 65535d,
                ExifInterface.TAG_EXPOSURE_TIME, -1d,
                ExifInterface.TAG_EXPOSURE_BIAS_VALUE, Double.NaN)));
  }

  @Test
  void keepsLongAndFractionalSecondsAndExplicitZeroBias() {
    assertEquals(
        List.of(new Field("シャッター速度", "0.4 秒"), new Field("露出補正", "0 EV")),
        fields(
            Map.of(),
            Map.of(
                ExifInterface.TAG_EXPOSURE_TIME, .4, ExifInterface.TAG_EXPOSURE_BIAS_VALUE, 0d)));
    assertEquals(
        List.of(new Field("シャッター速度", "2.5 秒"), new Field("露出補正", "-0.67 EV")),
        fields(
            Map.of(),
            Map.of(
                ExifInterface.TAG_EXPOSURE_TIME,
                2.5,
                ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
                -2d / 3)));
  }

  @Test
  void combinesCameraNamesAndLimitsUntrustedText() {
    assertEquals(
        List.of(
            new Field("カメラ", "Sony ILCE-7M4"),
            new Field("レンズ", "L".repeat(128)),
            new Field("ISO", "102400")),
        fields(
            Map.of(
                ExifInterface.TAG_MAKE, " Sony ",
                ExifInterface.TAG_MODEL, "\n\u202eILCE-7M4",
                ExifInterface.TAG_LENS_MODEL, "L".repeat(500)),
            Map.of(
                ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 65535d,
                ExifInterface.TAG_ISO_SPEED, 102400d)));
  }

  private static List<Field> fields(Map<String, String> text, Map<String, Double> numbers) {
    return PhotoExif.fields(text::get, tag -> numbers.getOrDefault(tag, Double.NaN));
  }
}
