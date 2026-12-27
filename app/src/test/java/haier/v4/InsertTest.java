package haier.v4;

import static org.junit.Assert.*;

import java.util.Locale;
import org.junit.Test;

public class InsertTest {
  private static final String D = "#EXT-X-DISCONTINUITY\n";

  private static String run(int n, int fps, int salt) {
    StringBuilder s = new StringBuilder();
    for (int i = 0; i < n; i++) {
      int frames = 90 + (i * 13 + salt) % 50;
      s.append(String.format(Locale.US, "#EXTINF:%.6f,\n", frames / (double) fps))
          .append(salt)
          .append('_')
          .append(i)
          .append(".ts\n");
    }
    return s.toString();
  }

  private static String movie(int fps, int other, int count) {
    String s = "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:0\n" + D + run(65, fps, 1);
    for (int i = 0; i < count; i++) s += D + run(5 + i, other, i + 2) + D + run(65, fps, i + 20);
    return s + "#EXT-X-ENDLIST\n";
  }

  @Test
  public void fourDifferentDurationsSameFolder() throws Exception {
    AdBreaks a = AdBreaks.scan(movie(24, 30, 4));
    assertNotNull(a);
    int n = 65;
    for (int i = 0; i < 4; i++) {
      assertEquals(n, a.skipped.nextSetBit(n));
      assertEquals(n + i + 5, a.skipped.nextClearBit(n));
      n += i + 5 + 65;
    }
    assertEquals(26, a.skipped.cardinality());
    assertNotNull(AdBreaks.scan(movie(25, 24, 3)));
  }

  @Test
  public void keepChaptersAndUncorroboratedChanges() throws Exception {
    assertNull(AdBreaks.scan(movie(24, 24, 4)));
    assertNull(AdBreaks.scan(movie(24, 30, 1)));
    assertNull(AdBreaks.scan(movie(24, 30, 4).replace(D, "")));
    assertNull(AdBreaks.scan(movie(24, 30, 4).replace("#EXT-X-ENDLIST", "")));
    assertNull(AdBreaks.scan(movie(24, 30, 4).replaceAll("EXTINF:[0-9.]+,", "EXTINF:4.0,")));
    assertNull(
        AdBreaks.scan(movie(24, 30, 4).replace("#EXTM3U", "#EXTM3U\n#EXT-X-MAP:URI=\"test\"")));
  }

  @Test
  public void movedInsertsKeepMovieTimeWhileNewDetectionsStillMap() throws Exception {
    AdBreaks a = AdBreaks.scan(movie(24, 30, 4));
    String current = a.timeline();
    String moved = "77480:17567," + current.substring(current.indexOf(',') + 1);
    assertEquals(165560, AdBreaks.remap(165560, true, moved, true, a));
    assertEquals(183127, AdBreaks.remap(165560, true, moved, false, a));
    String fewer = current.substring(current.indexOf(',') + 1);
    assertEquals(a.translate(450000, true), AdBreaks.remap(450000, true, fewer, true, a));
    assertEquals(183127, AdBreaks.remap(165560, true, "77480:17567," + current, true, a));
  }

  @Test
  public void checkpointUpgradeReopenAndToggle() throws Exception {
    AdBreaks a = AdBreaks.scan(movie(24, 30, 4));
    long converted = AdBreaks.remap(930000, true, null, true, a);
    assertTrue(converted < 930000);
    assertEquals(converted, AdBreaks.remap(converted, true, a.timeline(), true, a));
    assertEquals(930000, AdBreaks.remap(converted, true, a.timeline(), false, a));
    assertEquals(converted, AdBreaks.remap(930000, false, null, true, a));
    assertEquals(930000, AdBreaks.remap(converted, true, a.timeline(), true, null));
  }

  private SegmentProbe.Sample frame(long pts, int width) {
    SegmentProbe.Sample s = new SegmentProbe.Sample();
    s.pts = pts;
    s.width = width;
    s.height = 720;
    return s;
  }

  @Test
  public void weakEvidenceMustWaitForAnotherLoad() throws Exception {
    String s = movie(24, 30, 1);
    AdBreaks.Durations d = new AdBreaks.Durations();
    d.origin = "probe-test/";
    assertNull(AdBreaks.scan(s, d));
    SegmentProbe.Join j = d.observe(65);
    j.accept(65, frame(1000, 720));
    j.accept(64, frame(100000, 1280));
    assertNull(AdBreaks.scan(s, d));
    j.accept(70, frame(100000 + j.leftMs, 1280));
    assertEquals(5, AdBreaks.scan(s, d).skipped.cardinality());
    assertNull(AdBreaks.scan(s));
  }

  @Test
  public void brokenJoinVetoesNextCut() throws Exception {
    String s = movie(24, 30, 3);
    AdBreaks.Durations d = new AdBreaks.Durations();
    d.origin = "veto-test/";
    AdBreaks p = AdBreaks.scan(s, d);
    assertTrue(p.skipped.get(65));
    d.observe(64).accept(64, frame(100000, 1280));
    d.observe(70).accept(70, frame(120000, 1280));
    assertFalse(AdBreaks.scan(s, d).skipped.get(65));
    assertTrue(p.skipped.get(65));
  }
}
