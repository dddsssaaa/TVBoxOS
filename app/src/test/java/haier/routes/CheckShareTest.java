package haier.routes;

import java.nio.file.*;
import okhttp3.HttpUrl;
import org.json.*;

public class CheckShareTest {
  static HttpUrl base = HttpUrl.parse("https://video.example/share/id");
  static int checks;

  static void test(String s, String expected) {
    HttpUrl u = Share.extract(base, s);
    checks++;
    if (expected == null ? u != null : u == null || !expected.equals(u.toString()))
      throw new AssertionError("page test " + checks);
  }

  static String load(String path) throws Exception {
    return new String(Files.readAllBytes(Paths.get(path)), "UTF-8");
  }

  @org.junit.Test
  public void runChecks() throws Exception {
    main(new String[0]);
  }

  public static void main(String[] args) throws Exception {
    test(
        "<script>const url = '/h/index.m3u8?token=a%2Bb&k=1';</script>",
        "https://video.example/h/index.m3u8?token=a%2Bb&k=1");
    test("<video src='clip.mp4?a=1&amp;b=2'>", "https://video.example/share/clip.mp4?a=1&b=2");
    test("<source src='../v.m3u8'>", "https://video.example/v.m3u8");
    test("var file = 'https://other.example/v.m3u8';", null);
    test("var url = 'http://video.example/clip.mp4';", null);
    test("let src = '//other.example/v.m3u8';", null);
    test("const url='/a.m3u8' + sign;", null);
    test("const url='/a.m3u8';const file='/b.mp4';", null);
    test("const url='/share/123';", null);
    test("const url='/v.m3u8';const url='/v.m3u8';", "https://video.example/v.m3u8");
    test("const url='https://name@video.example/clip.mp4';", null);
    test("const url='https://video.example:8443/clip.mp4';", null);
    test("const url='/v.m3u8';" + new String(new char[Share.LIMIT]), null);
    System.out.println(checks + " page tests passed");
    if (args.length == 2) {
      JSONObject item = new JSONObject(load(args[1])).getJSONArray("list").getJSONObject(0);
      String[] lines = item.getString("vod_play_url").split("[$][$][$]");
      HttpUrl page = HttpUrl.parse(lines[0].split("[$]", 2)[1]),
          direct = HttpUrl.parse(lines[1].split("[$]", 2)[1]);
      HttpUrl target = Share.extract(page, load(args[0]));
      if (target == null
          || !target.host().equals(direct.host())
          || !target.encodedPath().equals(direct.encodedPath())
          || target.query() == null
          || !load(args[0]).contains(target.encodedQuery())) throw new AssertionError("real page");
      System.out.println("Actual HTML matched direct path and preserved webpage query");
    }
  }
}
