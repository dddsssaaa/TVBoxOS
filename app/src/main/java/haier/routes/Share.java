package haier.routes;

import java.util.regex.*;
import okhttp3.HttpUrl;

// Read explicit static declarations only. Never execute a script or invent parameters.
final class Share {
  static final int LIMIT = 128 * 1024;
  private static final Pattern DECL =
      Pattern.compile(
          "(?im)(?:^[ \\t]*|[;>][ \\t]*)(?:const|let|var)\\s+(?:url|file|src|videoUrl|playUrl|hlsUrl)\\s*=\\s*"
              + "([\"'])([^\"'\\r\\n<>]{1,4096})\\1(?=\\s*(?:;|$|</script))");
  private static final Pattern MEDIA =
      Pattern.compile(
          "(?i)<(?:video|source)\\b[^<>]{0,1024}?\\ssrc\\s*=\\s*([\"'])([^\"'\\r\\n<>]{1,4096})\\1");

  static HttpUrl extract(HttpUrl base, String html) {
    if (base == null || !base.isHttps() || html == null || html.length() > LIMIT) return null;
    HttpUrl only = null;
    for (Pattern p : new Pattern[] {DECL, MEDIA}) {
      Matcher m = p.matcher(html);
      while (m.find()) {
        String s = m.group(2).trim().replace("\\/", "/");
        if (p == MEDIA) s = s.replace("&amp;", "&");
        if (s.indexOf('\\') >= 0 || s.indexOf('#') >= 0) continue;
        HttpUrl url = base.resolve(s);
        if (url == null
            || !url.isHttps()
            || !base.host().equals(url.host())
            || base.port() != url.port()
            || !url.username().isEmpty()
            || !url.password().isEmpty()
            || Lines.kind(url.toString()) != 0) continue;
        if (only != null && !only.equals(url)) return null;
        only = url;
      }
    }
    return only;
  }
}
