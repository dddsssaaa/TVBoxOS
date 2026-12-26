package haier.routes;

import com.github.tvbox.osc.bean.VodInfo;
import java.net.URI;
import java.util.*;
import java.util.regex.*;
import org.json.*;

final class Lines {
  static String norm(String s) {
    return s == null ? "" : s.trim().toLowerCase(Locale.US).replaceAll("[\\s　]+", "");
  }

  static final Pattern NUMBER = Pattern.compile("^(?:第|ep|e)?0*([0-9]{1,5})(?:集|话|期)?$");

  static String episode(String name, int count) {
    String s = norm(name);
    Matcher m = NUMBER.matcher(s);
    if (m.matches()) return "ep" + m.group(1);
    if (count == 1
        && s.matches("^(?:播放|正片|国语|中字|高清|超清|蓝光|(?:hd|bd|1080p|720p|4k)(?:高清|中字|国语|国语中字|版)?)$"))
      return "film";
    return s.isEmpty() ? "" : "label:" + s;
  }

  static int kind(String u) {
    if (u == null) return -1;
    try {
      URI uri = new URI(u.trim());
      if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
          || uri.getHost() == null
          || uri.getRawUserInfo() != null) return -1;
      String path = uri.getPath().toLowerCase(Locale.US);
      return path.endsWith(".m3u8") || path.endsWith(".m3u") || path.endsWith(".mp4") ? 0 : 1;
    } catch (Exception ignored) {
      return -1;
    }
  }

  static final class Line {
    final String flag, url, episode;
    final int index, kind;

    Line(String flag, String url, String ep, int i) {
      this.flag = flag;
      this.url = url;
      this.index = i;
      this.episode = ep;
      kind = kind(url);
    }
  }

  static Line at(VodInfo v) {
    List<VodInfo.VodSeries> list = v.seriesMap.get(v.playFlag);
    if (list == null || v.playIndex < 0 || v.playIndex >= list.size()) return null;
    VodInfo.VodSeries a = list.get(v.playIndex);
    return new Line(v.playFlag, a.url, episode(a.name, list.size()), v.playIndex);
  }

  static int match(List<VodInfo.VodSeries> items, String ep) {
    if (items == null || ep.isEmpty()) return -1;
    int found = -1;
    for (int i = 0; i < items.size(); i++) {
      if (ep.equals(episode(items.get(i).name, items.size()))) {
        if (found >= 0) return -1;
        found = i;
      }
    }
    return found;
  }

  static List<Line> options(VodInfo v, Line first, final String good) {
    ArrayList<Line> out = new ArrayList<Line>();
    if (first == null || first.kind < 0) return out;
    out.add(first);
    for (Map.Entry<String, List<VodInfo.VodSeries>> e : v.seriesMap.entrySet()) {
      if (first.flag.equals(e.getKey())) continue;
      List<VodInfo.VodSeries> list = e.getValue();
      int i = match(list, first.episode);
      if (i < 0) continue;
      Line x = new Line(e.getKey(), list.get(i).url, first.episode, i);
      if (x.kind >= 0) out.add(x);
    }
    Collections.sort(
        out,
        new Comparator<Line>() {
          int rank(Line a) {
            return a.flag.equals(good) ? -1 : a.kind;
          }

          public int compare(Line a, Line b) {
            return rank(a) - rank(b);
          }
        });
    return out;
  }

  static boolean same(String title, int year, String director, String actor, JSONObject o) {
    if (year <= 0
        || year != o.optInt("vod_year")
        || norm(title).isEmpty()
        || !norm(title).equals(norm(o.optString("vod_name")))) return false;
    String d = norm(director);
    if (d.length() >= 2
        && !d.matches("未知|不详|null|暂无")
        && d.equals(norm(o.optString("vod_director")))) return true;
    Set<String> people = new HashSet<String>(Arrays.asList(norm(actor).split("[,，、/|]")));
    people.retainAll(Arrays.asList(norm(o.optString("vod_actor")).split("[,，、/|]")));
    int hits = 0;
    for (String p : people) if (p.length() > 1 && !p.matches("未知|不详|null|暂无")) hits++;
    return hits >= 2;
  }

  static List<Line> parse(JSONObject item, String ep) {
    String[] tags = item.optString("vod_play_from").split("\\$\\$\\$", -1);
    String[] blocks = item.optString("vod_play_url").split("\\$\\$\\$", -1);
    ArrayList<Line> lines = new ArrayList<Line>();
    for (int i = 0; i < Math.min(12, Math.min(tags.length, blocks.length)); i++) {
      String[] fields = blocks[i].split("#");
      List<VodInfo.VodSeries> list = new ArrayList<VodInfo.VodSeries>();
      for (String field : fields) {
        int sep = field.indexOf('$');
        if (sep > 0)
          list.add(new VodInfo.VodSeries(field.substring(0, sep), field.substring(sep + 1).trim()));
      }
      int n = match(list, ep);
      if (n >= 0 && kind(list.get(n).url) == 0)
        lines.add(new Line(tags[i], list.get(n).url, ep, n));
    }
    return lines;
  }
}
