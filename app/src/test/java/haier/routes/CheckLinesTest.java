package haier.routes;

import com.github.tvbox.osc.bean.VodInfo;
import java.util.*;
import org.json.*;

public class CheckLinesTest {
  static int count;

  static void check(boolean b) {
    count++;
    if (!b) throw new AssertionError("test " + count);
  }

  static VodInfo.VodSeries ep(String n, String path) {
    return new VodInfo.VodSeries(n, "https://example.invalid/" + path);
  }

  @org.junit.Test
  public void runChecks() throws Exception {
    main(new String[0]);
  }

  public static void main(String[] args) throws Exception {
    VodInfo v = new VodInfo();
    v.seriesMap = new LinkedHashMap<>();
    v.seriesMap.put("web", Arrays.asList(ep("第02集", "share/2"), ep("第01集", "share/1")));
    v.seriesMap.put("hls", Arrays.asList(ep("1", "one.M3U8?t=7"), ep("2", "two.m3u8")));
    v.seriesMap.put("onlyFirst", Arrays.asList(ep("第01集", "one.mp4")));
    v.seriesMap.put("ambiguous", Arrays.asList(ep("02", "aa.mp4"), ep("第2集", "bb.mp4")));
    v.playFlag = "web";
    v.playIndex = 0;
    Lines.Line first = Lines.at(v);
    List<Lines.Line> best = Lines.options(v, first, "");
    check(best.size() == 2);
    check(best.get(0).index == 1);
    check(best.get(0).flag.equals("hls"));
    check(Lines.options(v, first, "web").get(0).flag.equals("web"));
    check(Lines.kind("https://example.invalid/stream.MP4?auth=1") == 0);
    check(Lines.kind("https://example.invalid/share/a?url=foo.m3u8") == 1);
    check(Lines.kind("file:///etc/file.m3u8") == -1);
    check(Lines.episode("HD国语", 1).equals(Lines.episode("正片", 1)));
    check(!Lines.episode("预告片", 1).equals("film"));
    check(Lines.episode("播放", 1).equals("film"));
    check(!Lines.episode("播放", 2).equals("film"));
    check(!Lines.episode("片花", 1).equals("film"));
    check(Lines.episode("第03集", 16).equals(Lines.episode("3", 12)));
    check(!Lines.episode("第03集", 16).equals(Lines.episode("第02集", 16)));
    JSONObject m =
        new JSONObject()
            .put("vod_name", "Test")
            .put("vod_year", 2026)
            .put("vod_director", "Example");
    check(Lines.same("Test", 2026, "Example", "", m));
    check(!Lines.same("Test", 2025, "Example", "", m));
    check(!Lines.same("Other", 2026, "Example", "", m));
    check(!Lines.same("Test", 2026, "Other", "", m));
    m.put("vod_play_from", "web$$$native")
        .put(
            "vod_play_url",
            "正片$https://example.invalid/page$$$HD国语$https://example.invalid/ok.m3u8");
    check(Lines.parse(m, "film").size() == 1);
    check(Lines.parse(m, "ep2").isEmpty());
    m.put("vod_actor", "甲甲、乙乙、丁丁");
    check(Lines.same("Test", 2026, "", "甲甲, 乙乙", m));
    check(!Lines.same("Test", 2026, "", "甲甲", m));
    m.put("vod_play_url", "正片$https://example.invalid/page$$$播放$https://example.invalid/film.m3u8");
    check(Lines.parse(m, "film").size() == 1);
    System.out.println(count + " offline checks passed");
  }
}
