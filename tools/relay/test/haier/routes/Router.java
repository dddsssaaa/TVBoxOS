package haier.routes;

import java.io.IOException;
import okhttp3.*;

public final class Router {
  public static final class Jump {
    public final java.util.concurrent.CountDownLatch target =
        new java.util.concurrent.CountDownLatch(1);
    public final java.util.concurrent.CountDownLatch blocked =
        new java.util.concurrent.CountDownLatch(2);
    public final java.util.concurrent.CountDownLatch cancelled =
        new java.util.concurrent.CountDownLatch(2);
    public final java.util.concurrent.CountDownLatch ahead =
        new java.util.concurrent.CountDownLatch(1);
    public final java.util.concurrent.atomic.AtomicInteger requests =
        new java.util.concurrent.atomic.AtomicInteger();
    public volatile boolean stale, early, ready, blockedTarget;
  }

  public static Jump jump;

  public static final java.util.concurrent.CountDownLatch
      fourth = new java.util.concurrent.CountDownLatch(1),
      releaseFourth = new java.util.concurrent.CountDownLatch(1),
      fifth = new java.util.concurrent.CountDownLatch(1);
  public static final java.util.concurrent.atomic.AtomicIntegerArray hits =
      new java.util.concurrent.atomic.AtomicIntegerArray(7);
  public static volatile boolean lostFourth;

  private static void waitFor(java.util.concurrent.CountDownLatch latch) throws IOException {
    try {
      if (!latch.await(2, java.util.concurrent.TimeUnit.SECONDS))
        throw new IOException("fixture timed out");
    } catch (InterruptedException e) {
      throw new IOException(e);
    }
  }

  public static final java.util.concurrent.atomic.AtomicIntegerArray loads =
      new java.util.concurrent.atomic.AtomicIntegerArray(12);
  public static final java.util.concurrent.CountDownLatch parallel =
      new java.util.concurrent.CountDownLatch(2);
  public static final java.util.concurrent.atomic.AtomicInteger pressureLoads =
      new java.util.concurrent.atomic.AtomicInteger();
  public static final java.util.concurrent.atomic.AtomicInteger adLoads =
      new java.util.concurrent.atomic.AtomicInteger();
  public static volatile boolean concurrent;
  public static final java.util.concurrent.atomic.AtomicInteger masters =
      new java.util.concurrent.atomic.AtomicInteger();
  public static final java.util.concurrent.atomic.AtomicInteger children =
      new java.util.concurrent.atomic.AtomicInteger();
  public static volatile boolean rejectChild;
  public static volatile haier.v4.Opening opening;

  public static haier.v4.Opening takeOpening() {
    haier.v4.Opening candidate = opening;
    opening = null;
    return candidate;
  }

  private static final byte[] key = new byte[16];

  static {
    new java.security.SecureRandom().nextBytes(key);
  }

  public static byte[] fixture() {
    byte[] ts = new byte[188 * 120];
    java.util.Arrays.fill(ts, (byte) '!');
    for (int i = 0; i < ts.length; i += 188) ts[i] = 0x47;
    return ts;
  }

  private static byte[] segment(byte[] plain) throws IOException {
    try {
      javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
      byte[] iv = new byte[16];
      iv[15] = 42;
      c.init(
          javax.crypto.Cipher.ENCRYPT_MODE,
          new javax.crypto.spec.SecretKeySpec(key, "AES"),
          new javax.crypto.spec.IvParameterSpec(iv));
      return c.doFinal(plain);
    } catch (Exception e) {
      throw new IOException(e);
    }
  }

  public static okhttp3.OkHttpClient.Builder tune(okhttp3.OkHttpClient.Builder b) {
    return b.addInterceptor(
        chain -> {
          Request req = chain.request();
          String path = req.url().encodedPath();
          if (!"origin.invalid".equals(req.url().host())) throw new IOException("unexpected host");
          Response.Builder response =
              new Response.Builder()
                  .request(req)
                  .protocol(Protocol.HTTP_1_1)
                  .code(200)
                  .message("OK");
          if (path.startsWith("/keep")) {
            if (path.endsWith(".m3u8")) {
              String text = "#EXTM3U\n#EXT-X-TARGETDURATION:5\n";
              for (int i = 0; i < 7; i++) text += "#EXTINF:5,\nkeep" + i + ".ts\n";
              return response.body(ResponseBody.create(null, text + "#EXT-X-ENDLIST\n")).build();
            }
            int n = path.charAt(5) - '0';
            hits.incrementAndGet(n);
            if (n == 3) {
              fourth.countDown();
              waitFor(releaseFourth);
              if (chain.call().isCanceled()) lostFourth = true;
            }
            if (n == 4) fifth.countDown();
            return response.body(ResponseBody.create(null, fixture())).build();
          }
          if (path.startsWith("/jump")) {
            Jump j = jump;
            boolean secure = path.startsWith("/jumpS");
            if (path.endsWith(".m3u8")) {
              String text = "#EXTM3U\n#EXT-X-TARGETDURATION:5\n";
              if (secure)
                text +=
                    "#EXT-X-KEY:METHOD=AES-128,URI=\"asset.key\",IV=0x0000000000000000000000000000002a\n";
              for (int i = 0; i < 7; i++)
                text += "#EXTINF:5,\n" + (secure ? "jumpS" : "jumpP") + i + ".ts\n";
              return response.body(ResponseBody.create(null, text + "#EXT-X-ENDLIST\n")).build();
            }
            int n = path.charAt(6) - '0';
            if (n < 2) {
              j.blocked.countDown();
              for (int i = 0; i < 800 && !chain.call().isCanceled(); i++) {
                try {
                  Thread.sleep(5);
                } catch (InterruptedException e) {
                  throw new IOException(e);
                }
              }
              if (chain.call().isCanceled()) {
                j.cancelled.countDown();
                // Simulate a cancelled transport which is slow to unwind. The
                // demand must get a permit before these two workers return.
                try {
                  if (!j.target.await(2, java.util.concurrent.TimeUnit.SECONDS))
                    j.blockedTarget = true;
                } catch (InterruptedException e) {
                  throw new IOException(e);
                }
              }
              throw new IOException("stale");
            }
            if (n < 5) j.stale = true;
            if (n == 5) {
              j.target.countDown();
              if (j.requests.incrementAndGet() == 1)
                throw new java.net.ConnectException("temporary");
              waitFor(j.ahead);
              j.ready = true;
            }
            if (n == 6) {
              if (!j.ready) j.early = true;
              j.ahead.countDown();
            }
            return response
                .body(ResponseBody.create(null, secure ? segment(fixture()) : fixture()))
                .build();
          }
          if (path.equals("/replay.m3u8")) {
            StringBuilder list =
                new StringBuilder(
                    "#EXTM3U\n"
                        + "#EXT-X-TARGETDURATION:6\n"
                        + "#EXT-X-MEDIA-SEQUENCE:153\n"
                        + "#EXT-X-KEY:METHOD=AES-128,URI=\"asset.key\",IV=0x0000000000000000000000000000002a\n");
            for (int i = 0; i < 6; i++) list.append("#EXTINF:6,\nreplay").append(i).append(".ts\n");
            return response
                .body(ResponseBody.create(null, list.append("#EXT-X-ENDLIST\n").toString()))
                .build();
          }
          if (path.startsWith("/replay") && path.endsWith(".ts")) {
            int index = path.charAt(7) - '0';
            loads.incrementAndGet(index);
            return response.body(ResponseBody.create(null, segment(fixture()))).build();
          }
          if (path.startsWith("/fault")) {
            int i = Integer.parseInt(path.substring(6, path.indexOf('.')));
            if (path.endsWith(".m3u8"))
              return response
                  .body(
                      ResponseBody.create(
                          null,
                          "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nfault"
                              + i
                              + ".ts\n#EXT-X-ENDLIST\n"))
                  .build();
            int count = loads.incrementAndGet(i);
            if (i >= 10) throw new java.net.ConnectException("offline");
            if (i == 7 || (i == 6 || i == 9) && count == 1)
              throw new java.net.SocketTimeoutException();
            if (i == 8) response.code(403);
          }
          if (path.equals("/large.m3u8") || path.equals("/unknown.m3u8")) {
            String first = path.equals("/large.m3u8") ? "large.ts" : "unknown.ts";
            return response
                .body(
                    ResponseBody.create(
                        null,
                        "#EXTM3U\n#EXT-X-TARGETDURATION:7\n#EXTINF:7,\n"
                            + first
                            + "\n#EXTINF:7,\nsmall.ts\n#EXT-X-ENDLIST\n"))
                .build();
          }
          if (path.equals("/large.ts") || path.equals("/unknown.ts")) {
            byte[] bytes = new byte[5 * 1024 * 1024];
            java.util.Arrays.fill(bytes, (byte) 'z');
            if (path.equals("/unknown.ts"))
              return response
                  .body(ResponseBody.create(null, -1, new okio.Buffer().write(bytes)))
                  .build();
            return response.body(ResponseBody.create(null, bytes)).build();
          }
          if (path.equals("/budget.m3u8")
              || path.equals("/parallel.m3u8")
              || path.equals("/pressure.m3u8")) {
            StringBuilder list = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:2\n");
            for (int i = 0; i < 10; i++)
              list.append("#EXTINF:2,\n")
                  .append(path.substring(1, path.indexOf('.')))
                  .append(i)
                  .append(".ts\n");
            return response
                .body(ResponseBody.create(null, list.append("#EXT-X-ENDLIST\n").toString()))
                .build();
          }
          if (path.startsWith("/budget") && path.endsWith(".ts"))
            return response.body(ResponseBody.create(null, new byte[1440 * 1024])).build();
          if (path.startsWith("/pressure")) pressureLoads.incrementAndGet();
          if (path.equals("/parallel0.ts") || path.equals("/parallel1.ts")) {
            parallel.countDown();
            try {
              concurrent = parallel.await(1800, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
              throw new IOException(e);
            }
          }
          if (path.startsWith("/ads/")) adLoads.incrementAndGet();
          if (path.equals("/cue.m3u8")) {
            String list =
                "#EXTM3U\n"
                    + "#EXT-X-TARGETDURATION:10\n"
                    + "#EXT-X-MEDIA-SEQUENCE:40\n"
                    + "#EXT-X-KEY:METHOD=AES-128,URI=\"asset.key\"\n"
                    + "#EXT-X-CUE-OUT:2\n"
                    + "#EXTINF:1,\n"
                    + "ads/a.ts\n"
                    + "#EXTINF:1,\n"
                    + "ads/b.ts\n"
                    + "#EXT-X-CUE-IN\n"
                    + "#EXTINF:10,\n"
                    + "fixture.ts\n"
                    + "#EXT-X-ENDLIST\n";
            return response.body(ResponseBody.create(null, list)).build();
          }
          if (path.equals("/cuts.m3u8")) {
            StringBuilder list = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:5\n");
            for (int i = 0; i < 60; i++) {
              if (i == 32 || i == 55)
                list.append(
                    "#EXT-X-DISCONTINUITY\n"
                        + "#EXTINF:5,\n"
                        + "ads/x.ts\n"
                        + "#EXTINF:3.7,\n"
                        + "ads/y.ts\n"
                        + "#EXT-X-DISCONTINUITY\n");
              list.append("#EXTINF:4,\nfilm/").append(i).append(".ts\n");
            }
            return response
                .body(ResponseBody.create(null, list.append("#EXT-X-ENDLIST\n").toString()))
                .build();
          }
          if (path.equals("/bigsecure.m3u8"))
            return response
                .body(
                    ResponseBody.create(
                        null,
                        "#EXTM3U\n"
                            + "#EXT-X-TARGETDURATION:7\n"
                            + "#EXT-X-MEDIA-SEQUENCE:42\n"
                            + "#EXT-X-KEY:METHOD=AES-128,URI=\"asset.key\"\n"
                            + "#EXTINF:7,\n"
                            + "bigsecure.ts\n"
                            + "#EXT-X-ENDLIST\n"))
                .build();
          if (path.equals("/bigsecure.ts")) {
            byte[] large = new byte[188 * 26000];
            java.util.Arrays.fill(large, (byte) '!');
            for (int i = 0; i < large.length; i += 188) large[i] = 71;
            return response.body(ResponseBody.create(null, segment(large))).build();
          }
          if (path.equals("/protected.m3u8"))
            return response
                .body(
                    ResponseBody.create(
                        null,
                        "#EXTM3U\n"
                            + "#EXT-X-TARGETDURATION:5\n"
                            + "#EXT-X-MEDIA-SEQUENCE:42\n"
                            + "#EXT-X-KEY:METHOD=AES-128,URI=\"asset.key\"\n"
                            + "#EXTINF:4,\n"
                            + "fixture.ts\n"
                            + "#EXT-X-ENDLIST\n"))
                .build();
          if (path.equals("/asset.key"))
            return response.body(ResponseBody.create(null, key)).build();
          if (path.equals("/fixture.ts"))
            return response.body(ResponseBody.create(null, segment(fixture()))).build();
          if (path.equals("/reject.m3u8")) response.code(404);
          if (path.equals("/index.m3u8")) {
            children.incrementAndGet();
            if (rejectChild) {
              rejectChild = false;
              throw new IOException("first request failed");
            }
          }
          if (path.equals("/master.m3u8")) masters.incrementAndGet();
          if (path.equals("/master.m3u8"))
            return response
                .body(
                    ResponseBody.create(
                        null, "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=100000\nindex.m3u8\n"))
                .build();
          if (path.equals("/index.m3u8") || path.equals("/many.m3u8")) {
            int size = path.equals("/many.m3u8") ? 4232 : 5;
            StringBuilder list =
                new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:5\n#EXT-X-MEDIA-SEQUENCE:0\n");
            for (int i = 0; i < size; i++) list.append("#EXTINF:4,\n").append(i).append(".ts\n");
            return response
                .body(ResponseBody.create(null, list.append("#EXT-X-ENDLIST\n").toString()))
                .build();
          }
          if ("bytes=2-4".equals(req.header("Range"))) {
            response.code(206).header("Content-Range", "bytes 2-4/10");
            return response.body(ResponseBody.create(null, "234")).build();
          }
          return response.body(ResponseBody.create(null, "0123456789")).build();
        });
  }
}
