package jp.nano.rawgallery;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import org.junit.jupiter.api.Test;

final class PreviewDecoderTest {
  @Test
  void samplesBeforeRotatingWithoutRoundingDownTheDecodedEdge() throws IOException {
    assertEquals(1, PreviewDecoder.boundedSample(1600, 1600));
    assertEquals(2, PreviewDecoder.boundedSample(1601, 1600));
    assertEquals(2, PreviewDecoder.boundedSample(8000, 4000));
    assertEquals(4, PreviewDecoder.boundedSample(8001, 4000));
    assertThrows(IOException.class, () -> PreviewDecoder.boundedSample(Integer.MAX_VALUE, 1));
  }
}
