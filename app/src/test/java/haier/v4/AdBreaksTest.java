package haier.v4;

import static org.junit.Assert.*;

import org.junit.Test;

public class AdBreaksTest {
  private static final String D = "#EXT-X-DISCONTINUITY\n";
  private static final String END = "#EXT-X-ENDLIST\n";

  private static String block(String dir, int count, String length) {
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < count; i++)
      b.append("#EXTINF:")
          .append(length)
          .append(",\n")
          .append(dir)
          .append('/')
          .append(i)
          .append(".ts\n");
    return b.toString();
  }

  private static String movie(String a, String b) {
    return "#EXTM3U\n"
        + block("video", 80, "3")
        + D
        + a
        + D
        + block("video", 90, "2")
        + D
        + b
        + END;
  }

  @Test
  public void repeatedBreaksOfDifferentLengths() throws Exception {
    String shortAd = block("spot", 3, "4.25");
    String longAd = block("other", 7, "5.5");
    String list = movie(shortAd + D + longAd, longAd + D + shortAd);
    AdBreaks p = AdBreaks.scan(list);
    assertEquals(20, p.skipped.cardinality());
    assertFalse(p.skipped.get(79));
    assertTrue(p.skipped.get(80));
    assertFalse(p.skipped.get(90));
    assertTrue(p.skipped.get(189));
    assertEquals(240000, p.translate(249000, true));
    assertEquals(248750, p.translate(300000, true));
    assertEquals(300000, p.translate(248750, false));
  }

  @Test
  public void cachedDurationsPreservePrecisionAndUpstreamIndexes() throws Exception {
    String ad = block("ads", 3, "4.2316");
    String list = movie(ad, ad).replace("3,", "3.0004,");
    AdBreaks.Durations times = new AdBreaks.Durations();
    AdBreaks p = AdBreaks.scan(list, times);
    assertEquals(6, p.skipped.cardinality());
    assertEquals(3.0004, times.get(79), 0);
    assertEquals(4.2316, times.get(82), 0);
    assertEquals(2, times.get(83), 0);
    assertEquals(0, times.get(12000), 0);
  }

  @Test
  public void distinctAdsWithDedicatedDirectory() throws Exception {
    AdBreaks p = AdBreaks.scan(movie(block("ads/campaign", 3, "5"), block("commercials", 6, "4")));
    assertEquals(9, p.skipped.cardinality());
  }

  @Test
  public void pairedCueAndIncompleteCue() throws Exception {
    String main = block("movie", 40, "3");
    String spot = block("movie", 5, "4");
    String s = "#EXTM3U\n" + main + "#EXT-X-CUE-OUT:20\n" + spot + "#EXT-X-CUE-IN\n" + END;
    assertEquals(5, AdBreaks.scan(s).skipped.cardinality());
    assertNull(AdBreaks.scan(s.replace("#EXT-X-CUE-IN\n", "")));
  }

  @Test
  public void durationAndDiscontinuityAloneCannotCutChapters() throws Exception {
    assertNull(AdBreaks.scan(movie(block("video", 4, "5"), block("video", 4, "5"))));
    assertNull(AdBreaks.scan(movie(block("first", 4, "5"), block("second", 4, "5"))));
    assertNull(AdBreaks.scan(movie(block("first", 4, "5"), block("first", 4, "4.9"))));
  }

  @Test
  public void doNotTouchComplexOrMalformedPlaylists() throws Exception {
    String a = block("ads", 3, "6");
    String s = movie(a, a);
    assertNull(AdBreaks.scan(s.replace(END, "")));
    assertNull(AdBreaks.scan(s.replace(END, "#EXT-X-BYTERANGE:1@0\n" + END)));
    assertNull(AdBreaks.scan(s.replace(END, "#EXT-X-MAP:URI=\"init.mp4\"\n" + END)));
    assertNull(AdBreaks.scan(s.replace("EXTINF:6", "EXTINF:NaN")));
    assertNull(AdBreaks.scan(movie(block("ads", 11, "10"), block("ads", 11, "10"))));
    assertNull(AdBreaks.scan(movie(block("ads", 20, "10"), block("ads", 20, "10"))));
  }

  @Test
  public void queryTokensAreIgnoredButWholePathMatters() throws Exception {
    String a = block("creative", 4, "3.777");
    AdBreaks p = AdBreaks.scan(movie(a.replace(".ts", ".ts?t=1"), a.replace(".ts", ".ts?t=2")));
    assertEquals(8, p.skipped.cardinality());
    assertNull(AdBreaks.scan(movie(a, a.replace("2.ts", "x.ts"))));
  }
}
