import android.content.Context;
import android.media.MediaPlayer;
import android.net.Uri;
import haier.routes.Router;
import haier.v4.Opening;
import haier.v4.Relay;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;

public class Smoke {
  static int checks;

  static String get(URL u, String method, String range, int expect) throws Exception {
    HttpURLConnection c = (HttpURLConnection) u.openConnection(Proxy.NO_PROXY);
    c.setRequestMethod(method);
    c.setConnectTimeout(4000);
    c.setReadTimeout(4000);
    if (range != null) c.setRequestProperty("Range", range);
    int status = c.getResponseCode();
    check(status == expect);
    try {
      return status >= 400
          ? ""
          : new String(c.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
    } finally {
      c.disconnect();
    }
  }

  static void check(boolean value) {
    if (!value) throw new AssertionError("failed at " + checks);
    checks++;
  }

  static URL start(MediaPlayer player, String file) throws Exception {
    Relay.attach(player, new Context(), Uri.parse("https://origin.invalid/" + file), null);
    URL base = new URL(player.url);
    check(base.getHost().equals("127.0.0.1"));
    return base;
  }

  private static void probe(String file) throws Exception {
    okhttp3.OkHttpClient client = Router.tune(new okhttp3.OkHttpClient.Builder()).build();
    okhttp3.Call call =
        client.newCall(new okhttp3.Request.Builder().url("https://origin.invalid/" + file).build());
    long sent = System.nanoTime() / 1000000L;
    okhttp3.Response r = call.execute();
    check(r.peekBody(256).string().contains("#EXTM3U"));
    Router.opening = new Opening(Runnable::run, call, r, sent, System.nanoTime() / 1000000L);
  }

  private static void openingChecks(MediaPlayer player) throws Exception {
    probe("master.m3u8");
    check(Router.masters.get() == 1 && Router.children.get() == 1);
    URL ready = start(player, "master.m3u8");
    check(get(ready, "GET", null, 200).contains("#EXT-X-ENDLIST"));
    check(get(ready, "GET", null, 200).contains("#EXT-X-ENDLIST"));
    check(Router.masters.get() == 1 && Router.children.get() == 1);
    // A second playback of the same address must not reuse the first session.
    check(get(start(player, "master.m3u8"), "GET", null, 200).contains("#EXT-X-ENDLIST"));
    check(Router.masters.get() == 2 && Router.children.get() == 2);
    Router.rejectChild = true;
    probe("master.m3u8");
    check(get(start(player, "master.m3u8"), "GET", null, 200).contains("#EXT-X-ENDLIST"));
    check(Router.masters.get() == 3 && Router.children.get() == 4);
    probe("index.m3u8");
    Relay.attach(
        player,
        new Context(),
        Uri.parse("https://origin.invalid/index.m3u8"),
        java.util.Collections.singletonMap("Referer", "https://origin.invalid/"));
    check(get(new URL(player.url), "GET", null, 200).contains("#EXT-X-ENDLIST"));
    check(Router.children.get() == 6);
    probe("index.m3u8");
    check(get(start(player, "index.m3u8?id=2"), "GET", null, 200).contains("#EXT-X-ENDLIST"));
    check(Router.children.get() == 8);
    probe("index.m3u8");
    Router.opening.cancel();
    check(get(start(player, "index.m3u8"), "GET", null, 200).contains("#EXT-X-ENDLIST"));
    check(Router.children.get() == 10);
    probe("many.m3u8");
    check(get(start(player, "many.m3u8"), "GET", null, 200).split("\n").length == 8468);
  }

  private static void seekChecks(MediaPlayer player) throws Exception {
    for (boolean secure : new boolean[] {true, false}) {
      Router.Jump j = Router.jump = new Router.Jump();
      URL list = start(player, secure ? "jumpS.m3u8" : "jumpP.m3u8");
      get(list, "HEAD", null, 200);
      check(j.blocked.await(2, java.util.concurrent.TimeUnit.SECONDS));
      haier.v4.BudgetProbe.seek(player, 25000);
      check(j.cancelled.await(1, java.util.concurrent.TimeUnit.SECONDS));
      String[] rows = get(list, "GET", null, 200).split("\n");
      URL piece = new URL(list, rows[13]);
      // A late GET for the old queue must not re-open the old download.
      try (Socket late = new Socket(list.getHost(), list.getPort())) {
        late.setSoTimeout(1800);
        String path = new URL(list, rows[9]).getPath();
        late.getOutputStream()
            .write(("GET " + path + " HTTP/1.0\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        Thread.sleep(25);
        check(
            get(piece, "GET", null, 200)
                .equals(new String(Router.fixture(), StandardCharsets.US_ASCII)));
        check(late.getInputStream().read() == -1);
      }
      check(j.ahead.await(1, java.util.concurrent.TimeUnit.SECONDS));
      check(!j.stale && j.early && j.requests.get() == 2);
      check(!j.blockedTarget);
      check(get(piece, "GET", "bytes=0-2", 206).equals("G!!"));
      check(j.requests.get() == 2);
      Relay.detach(player);
    }
  }

  private static void replayChecks(MediaPlayer player) throws Exception {
    URL list = start(player, "replay.m3u8");
    String[] rows = get(list, "GET", null, 200).split("\n");
    String expected = new String(Router.fixture(), StandardCharsets.US_ASCII);
    for (int i : new int[] {0, 1, 0, 2, 3, 1, 0, 2, 3, 4, 5}) {
      check(get(new URL(list, rows[4 + 2 * i]), "GET", null, 200).equals(expected));
      check(Router.loads.get(i) == 1);
    }
    check(get(new URL(list, rows[4]), "GET", null, 200).equals(expected));
    check(Router.loads.get(0) == 2);
    for (int i = 6; i <= 11; i++) {
      Context ctx = new Context();
      ctx.memory.low = i == 8 || i == 9 || i == 11;
      Relay.attach(player, ctx, Uri.parse("https://origin.invalid/fault" + i + ".m3u8"), null);
      URL src = new URL(player.url);
      URL piece = new URL(src, get(src, "GET", null, 200).split("\n")[3]);
      int status = i == 7 || i >= 10 ? 502 : i == 8 ? 403 : 200;
      check(get(piece, "GET", null, status).equals(status == 200 ? "0123456789" : ""));
      check(Router.loads.get(i) == (i == 8 ? 1 : 2));
    }
  }

  private static void keepChecks(MediaPlayer player) throws Exception {
    URL list = start(player, "keep.m3u8");
    String[] rows = get(list, "GET", null, 200).split("\n");
    check(Router.fourth.await(1, java.util.concurrent.TimeUnit.SECONDS));
    // 0..2 cached, 3 still downloading. A seek to 0 must keep 3 and start 4.
    for (int i = 0; i < 80 && Router.hits.get(2) == 0; i++) Thread.sleep(10);
    check(Router.hits.get(2) == 1);
    haier.v4.BudgetProbe.seek(player, 1200);
    check(get(new URL(list, rows[3]), "GET", null, 200).length() == Router.fixture().length);
    check(Router.fifth.await(1, java.util.concurrent.TimeUnit.SECONDS));
    Router.releaseFourth.countDown();
    check(get(new URL(list, rows[9]), "GET", null, 200).length() == Router.fixture().length);
    check(!Router.lostFourth);
    for (int i = 0; i < 5; i++) check(Router.hits.get(i) == 1);
    Relay.detach(player);
  }

  public static void main(String[] args) throws Exception {
    MediaPlayer player = new MediaPlayer();
    File dir = new File("test-cache");
    dir.mkdirs();
    try {
      Relay.attach(player, new Context(), Uri.parse("file:///video.mp4"), null);
      check(player.url.equals("file:///video.mp4"));
      URL mp4 = start(player, "sample.mp4");
      check(get(mp4, "GET", null, 200).equals("0123456789"));
      check(get(mp4, "GET", "bytes=2-4", 206).equals("234"));
      haier.v4.DiskProbe.exercise(dir);
      replayChecks(player);
      seekChecks(player);
      keepChecks(player);
      for (String file : new String[] {"large.m3u8", "unknown.m3u8"}) {
        URL src = start(player, file);
        String[] items = get(src, "GET", null, 200).split("\n");
        check(dir.list().length == 1);
        URL firstItem = new URL(src, items[3]);
        check(get(firstItem, "GET", "bytes=4194304-4194307", 206).equals("zzzz"));
        check(get(firstItem, "GET", "bytes=-2", 206).equals("zz"));
        check(get(firstItem, "HEAD", null, 200).isEmpty());
        check(get(firstItem, "GET", null, 200).length() == 5242880);
        check(get(new URL(src, items[5]), "GET", null, 200).length() == 10);
        check(dir.list().length == 1);
        check(get(firstItem, "GET", "bytes=0-2", 206).equals("zzz"));
        Relay.detach(player);
        check(dir.list().length == 0);
      }
      Context fullDisk =
          new Context() {
            public File getCacheDir() {
              return new File("test-cache") {
                public long getUsableSpace() {
                  return 300L * 1024 * 1024;
                }
              };
            }
          };
      Relay.attach(player, fullDisk, Uri.parse("https://origin.invalid/large.m3u8"), null);
      URL fallback = new URL(player.url);
      String uri = get(fallback, "GET", null, 200).split("\n")[3];
      check(get(new URL(fallback, uri), "GET", null, 200).length() == 5242880);
      check(dir.list().length == 0);
      URL bigSecure = start(player, "bigsecure.m3u8");
      String bigPart = get(bigSecure, "GET", null, 200).split("\n")[4];
      check(get(new URL(bigSecure, bigPart), "GET", "bytes=187-189", 206).equals("!G!"));
      Relay.attach(player, fullDisk, Uri.parse("https://origin.invalid/bigsecure.m3u8"), null);
      URL raw = new URL(player.url);
      String rawPart = get(raw, "GET", null, 200).split("\n")[4];
      check(get(new URL(raw, rawPart), "GET", null, 200).length() == 188 * 26000);
      check(dir.list().length == 0);
      openingChecks(player);
      URL m = start(player, "master.m3u8");
      String list = get(m, "GET", null, 200);
      check(list.startsWith("#EXTM3U") && !list.contains("origin.invalid"));
      String[] lines = list.split("\n");
      check(lines.length == 14);
      check(get(m, "GET", "bytes=0-6", 206).equals("#EXTM3U"));
      check(get(m, "HEAD", null, 200).isEmpty());
      check(get(m, "GET", "bytes=8000-", 416).isEmpty());
      URL front = new URL(m, lines[4]);
      check(get(front, "GET", null, 200).equals("0123456789"));
      check(get(front, "GET", "bytes=-3", 206).equals("789"));
      check(get(front, "GET", "bytes=2-4", 206).equals("234"));
      check(get(front, "GET", "bytes=99-", 416).isEmpty());
      check(get(front, "HEAD", null, 200).isEmpty());
      for (int i = 1; i < 5; i++)
        check(get(new URL(m, lines[4 + 2 * i]), "GET", null, 200).equals("0123456789"));
      check(get(new URL(m, "unknown"), "GET", null, 404).isEmpty());
      URL many = start(player, "many.m3u8");
      String[] full = get(many, "GET", null, 200).split("\n");
      check(full.length == 8468);
      check(get(new URL(many, full[8466]), "GET", null, 200).equals("0123456789"));
      Relay.attach(
          player, new Context(), Uri.parse("https://origin.invalid/many.m3u8"), null, 4073400L);
      URL resumed = new URL(player.url);
      String[] partial = get(resumed, "GET", null, 200).split("\n");
      check(Relay.offset(player) == 4072000L);
      check(Relay.duration(player) == 16928000L);
      check(partial.length == full.length - 2 * 1018);
      check(get(new URL(resumed, partial[4]), "GET", null, 200).equals("0123456789"));
      URL secure = start(player, "protected.m3u8");
      String[] playlist = get(secure, "GET", null, 200).split("\n");
      check(playlist.length == 6);
      URL fixture = new URL(secure, playlist[4]);
      String original = new String(haier.routes.Router.fixture(), StandardCharsets.US_ASCII);
      check(get(fixture, "GET", null, 200).equals(original));
      check(get(fixture, "GET", "bytes=16300-16500", 206).equals(original.substring(16300, 16501)));
      check(
          get(fixture, "GET", "bytes=-613", 206)
              .equals(original.substring(original.length() - 613)));
      check(get(fixture, "GET", "bytes=40000-", 416).isEmpty());
      check(get(fixture, "HEAD", null, 200).isEmpty());
      URL cue = start(player, "cue.m3u8");
      String[] cleaned = get(cue, "GET", null, 200).split("\n");
      check(cleaned.length == 6 && Relay.duration(player) == 10000);
      check(get(new URL(cue, cleaned[4]), "GET", null, 200).equals(original));
      check(haier.routes.Router.adLoads.get() == 0);

      Uri cuts = Uri.parse("https://origin.invalid/cuts.m3u8");
      Relay.attach(player, new Context(), cuts, null, 148700, true, false);
      String cutList = get(new URL(player.url), "GET", null, 200);
      check(Relay.duration(player) == 240000 && Relay.offset(player) == 140000);
      check(cutList.split("#EXTINF:").length - 1 == 25);
      check(!cutList.contains("#EXT-X-DISCONTINUITY\n#EXT-X-DISCONTINUITY"));
      Relay.attach(player, new Context(), cuts, null, 140000, true, true);
      get(new URL(player.url), "GET", null, 200);
      check(Relay.offset(player) == 140000);
      Relay.attach(player, new Context(), cuts, null, 140000, false, true);
      get(new URL(player.url), "GET", null, 200);
      check(Relay.duration(player) == 257400 && Relay.offset(player) == 148700);
      Relay.attach(player, new Context(), cuts, null, 0, false, false);
      check(get(new URL(player.url), "GET", null, 200).split("#EXTINF:").length - 1 == 64);

      Context ctx = new Context();
      Relay.attach(player, ctx, Uri.parse("https://origin.invalid/parallel.m3u8"), null);
      URL concurrent = new URL(player.url);
      String[] concurrentList = get(concurrent, "GET", null, 200).split("\n");
      check(haier.routes.Router.concurrent);
      check(get(new URL(concurrent, concurrentList[7]), "GET", null, 200).equals("0123456789"));
      check(get(new URL(concurrent, concurrentList[7]), "GET", "bytes=2-4", 206).equals("234"));
      ctx.memory.low = true;
      Thread.sleep(1050);
      check(get(new URL(concurrent, concurrentList[9]), "GET", null, 200).equals("0123456789"));
      check(haier.v4.BudgetProbe.empty(player));
      Relay.attach(player, ctx, Uri.parse("https://origin.invalid/pressure.m3u8"), null);
      URL low = new URL(player.url);
      String[] lowList = get(low, "GET", null, 200).split("\n");
      check(haier.routes.Router.pressureLoads.get() == 0);
      check(get(new URL(low, lowList[3]), "GET", null, 200).equals("0123456789"));
      check(haier.routes.Router.pressureLoads.get() == 1);
      check(haier.v4.BudgetProbe.empty(player));
      Relay.attach(player, ctx, Uri.parse("https://origin.invalid/protected.m3u8"), null);
      URL lowProtected = new URL(player.url);
      String[] secureLow = get(lowProtected, "GET", null, 200).split("\n");
      check(get(new URL(lowProtected, secureLow[4]), "GET", null, 200).equals(original));
      check(haier.v4.BudgetProbe.empty(player));
      // Two 1.4 MiB segments cannot both fit into the 2.5 MiB speculative budget.
      Context limited = new Context();
      limited.memory.available = 22L << 20;
      Relay.attach(player, limited, Uri.parse("https://origin.invalid/budget.m3u8"), null);
      URL budget = new URL(player.url);
      String[] parts = get(budget, "GET", null, 200).split("\n");
      check(haier.v4.BudgetProbe.within(player, 2560 * 1024, 1440 * 1024));
      check(get(new URL(budget, parts[7]), "GET", null, 200).length() == 1440 * 1024);
      check(get(new URL(budget, parts[9]), "GET", null, 200).length() == 1440 * 1024);
      get(start(player, "reject.m3u8"), "GET", null, 502);
    } finally {
      Relay.stop(player);
    }
    // shutdownNow interrupts preload workers. Their finally blocks can finish after stop().
    long started = System.nanoTime();
    String[] remaining = dir.list();
    while (remaining != null
        && remaining.length > 0
        && System.nanoTime() - started < 2_000_000_000L) {
      Thread.sleep(20);
      remaining = dir.list();
    }
    if (remaining == null || remaining.length > 0)
      System.err.println("Relay cache after stop: " + java.util.Arrays.toString(remaining));
    check(remaining != null && remaining.length == 0);
    System.out.println("OK " + checks + " checks");
    System.exit(0);
  }
}
