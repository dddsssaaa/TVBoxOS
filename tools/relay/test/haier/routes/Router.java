package haier.routes;

import java.io.IOException;
import okhttp3.*;

public final class Router {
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

  private static byte[] segment() throws IOException {
    try {
      javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
      byte[] iv = new byte[16];
      iv[15] = 42;
      c.init(
          javax.crypto.Cipher.ENCRYPT_MODE,
          new javax.crypto.spec.SecretKeySpec(key, "AES"),
          new javax.crypto.spec.IvParameterSpec(iv));
      return c.doFinal(fixture());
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
            return response.body(ResponseBody.create(null, segment())).build();
          if (path.equals("/reject.m3u8")) response.code(404);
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
