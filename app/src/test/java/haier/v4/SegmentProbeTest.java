package haier.v4;

import static org.junit.Assert.*;

import java.util.Arrays;
import org.junit.Test;

public class SegmentProbeTest {
  private static byte[] pes(int stream, long time) {
    byte[] b = new byte[188];
    b[0] = 0x47;
    b[1] = 0x40;
    b[3] = 0x10;
    b[6] = 1;
    b[7] = (byte) stream;
    b[10] = (byte) 128;
    b[11] = (byte) 128;
    b[12] = 5;
    b[13] = (byte) (33 | ((time >> 29) & 14));
    b[14] = (byte) (time >> 22);
    b[15] = (byte) (1 | (time >> 14));
    b[16] = (byte) (time >> 7);
    b[17] = (byte) (1 | (time << 1));
    return b;
  }

  @Test
  public void fragmentedAvcAndAudio() {
    SegmentProbe probe = new SegmentProbe();
    long t = 4320000000L;
    byte[] first = pes(224, t);
    byte[] sps = {0, 0, 1, 103, 66, 0, 30, (byte) 0xf4, 5, 1, 108, (byte) 0x80};
    System.arraycopy(sps, 0, first, 18, sps.length);
    probe.feed(first, 7);
    probe.feed(Arrays.copyOfRange(first, 7, 188), 181);
    byte[] next = pes(224, t + 3750);
    probe.feed(next, 188);
    byte[] audio = pes(192, t);
    audio[18] = -1;
    audio[19] = (byte) 241;
    audio[20] = 80;
    audio[21] = (byte) 128;
    probe.feed(audio, 188);
    assertEquals(t / 90, probe.sample.pts);
    assertEquals(24, probe.sample.rate);
    assertTrue(probe.sample.audio > 0);
    assertEquals(640, probe.sample.width);
    assertEquals(352, probe.sample.height);
  }

  @Test
  public void tolerateTruncatedOrUnknownTransport() {
    for (int i = 0; i < 256; i++) {
      byte[] b = pes(224, 123);
      b[3] = 0x30;
      b[4] = (byte) i;
      SegmentProbe probe = new SegmentProbe();
      probe.feed(b, 188);
      assertEquals(-1, probe.sample.pts);
    }
  }
}
