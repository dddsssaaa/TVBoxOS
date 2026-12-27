package haier.routes;

import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.bean.SourceBean;
import haier.diag.Trace;
import haier.v4.Opening;
import java.io.*;
import java.security.*;
import java.security.cert.CertificateFactory;
import java.util.*;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.*;
import okhttp3.*;
import org.conscrypt.Conscrypt;
import org.json.*;

final class Net {
  static String reason(Throwable e) {
    StringBuilder s = new StringBuilder();
    for (int i = 0; i < 5 && e != null; i++, e = e.getCause()) {
      if (i > 0) s.append('.');
      s.append(e.getClass().getSimpleName());
      String m = String.valueOf(e.getMessage()).toLowerCase(Locale.US);
      for (String k :
          new String[] {
            "trust anchor",
            "expired",
            "validity",
            "protocol",
            "handshake failure",
            "hostname",
            "closed",
            "timeout",
            "reset",
            "cipher",
            "certificate verify"
          }) {
        if (m.contains(k)) s.append('_').append(k.replace(' ', '_'));
      }
    }
    return s.toString();
  }

  private static final class Roots {
    X509TrustManager trust;
    SSLSocketFactory factory;

    Roots() {
      try {
        Provider provider = Conscrypt.newProvider();
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        CertificateFactory cf = CertificateFactory.getInstance("X.509", provider);
        BufferedReader in =
            new BufferedReader(
                new InputStreamReader(
                    App.getInstance().getAssets().open("haier-roots.pem"), "US-ASCII"));
        int count = 0;
        try {
          String line;
          StringBuilder cert = null;
          while ((line = in.readLine()) != null) {
            if (line.startsWith("-----BEGIN CERTIFICATE")) cert = new StringBuilder();
            else if (cert != null && line.startsWith("-----END CERTIFICATE")) {
              byte[] der = android.util.Base64.decode(cert.toString(), 0);
              store.setCertificateEntry(
                  "root" + count++, cf.generateCertificate(new ByteArrayInputStream(der)));
              cert = null;
            } else if (cert != null) cert.append(line);
          }
        } finally {
          in.close();
        }
        if (count == 0) throw new IOException();
        // Android 4.0 lacks X509ExtendedTrustManager. Use its standard PKIX
        // implementation with these CA roots, and Conscrypt for TLS sockets.
        TrustManagerFactory tm =
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tm.init(store);
        trust = (X509TrustManager) tm.getTrustManagers()[0];
        SSLContext context = SSLContext.getInstance("TLS", provider);
        context.init(null, new TrustManager[] {trust}, null);
        factory = context.getSocketFactory();
        Trace.route("roots " + count);
      } catch (Exception e) {
        Trace.route("roots.system " + reason(e));
      } catch (LinkageError e) {
        Trace.route("roots.system " + reason(e));
      }
    }
  }

  private static final Roots roots = new Roots();

  private static final ConnectionPool pool = new ConnectionPool();

  static OkHttpClient.Builder tune(OkHttpClient.Builder b) {
    ConnectionSpec modern =
        new ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
            .tlsVersions("TLSv1.3", "TLSv1.2")
            .supportsTlsExtensions(true)
            .build();
    ConnectionSpec compat =
        new ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
            .tlsVersions("TLSv1.2")
            .supportsTlsExtensions(true)
            .build();
    // Only use verified CA chains and the default OkHttp hostname verifier.
    if (roots.factory != null) b.sslSocketFactory(roots.factory, roots.trust);
    return b.connectionPool(pool)
        .eventListenerFactory(
            call -> {
              if (!call.request().url().encodedPath().toLowerCase(Locale.US).endsWith(".m3u8"))
                return okhttp3.EventListener.NONE;
              return new okhttp3.EventListener() {
                private boolean connecting;

                @Override
                public void connectStart(
                    Call call, java.net.InetSocketAddress address, java.net.Proxy proxy) {
                  connecting = true;
                }

                @Override
                public void connectionAcquired(Call call, Connection connection) {
                  Trace.route("list connection reused=" + !connecting);
                  connecting = false;
                }
              };
            })
        .connectionSpecs(Arrays.asList(modern, compat, ConnectionSpec.CLEARTEXT))
        .followSslRedirects(false);
  }

  static final OkHttpClient CLIENT =
      tune(new OkHttpClient.Builder())
          .connectTimeout(4, TimeUnit.SECONDS)
          .readTimeout(5, TimeUnit.SECONDS)
          .callTimeout(8, TimeUnit.SECONDS)
          .build();
  volatile Call pending;
  volatile boolean cancelled;

  private Opening opening;

  synchronized Opening takeOpening() {
    Opening current = opening;
    opening = null;
    return current;
  }

  synchronized void discardOpening() {
    if (opening != null) opening.cancel();
    opening = null;
  }

  synchronized void stop() {
    cancelled = true;
    discardOpening();
    Call c = pending;
    if (c != null) c.cancel();
  }

  Response request(HttpUrl url) throws IOException {
    return request(url, false);
  }

  private Response request(HttpUrl url, boolean retry) throws IOException {
    if (url == null || cancelled) throw new IOException("cancelled");
    Call c = CLIENT.newCall(new Request.Builder().url(url).header("Accept", "*/*").build());
    if (retry) c.timeout().timeout(4, TimeUnit.SECONDS);
    pending = c;
    if (cancelled) c.cancel();
    return c.execute();
  }

  static byte[] read(Response r, int max) throws IOException {
    InputStream in = r.body().byteStream();
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    byte[] chunk = new byte[Math.min(4096, max)];
    while (b.size() < max) {
      int n = in.read(chunk, 0, Math.min(chunk.length, max - b.size()));
      if (n <= 0) break;
      b.write(chunk, 0, n);
    }
    return b.toByteArray();
  }

  String resolvePage(String address) {
    HttpUrl page = HttpUrl.parse(address);
    if (page == null || !page.isHttps()) return null;
    Response r = null;
    try {
      r = request(page);
      if (!r.isSuccessful()) {
        Trace.route("page.http " + r.code());
        return null;
      }
      String type = r.header("Content-Type", "");
      if (!type.toLowerCase(Locale.US).contains("html")) return null;
      byte[] body = read(r, Share.LIMIT + 1);
      if (body.length > Share.LIMIT) return null;
      HttpUrl link = Share.extract(r.request().url(), new String(body, "UTF-8"));
      return link == null ? null : link.toString();
    } catch (Exception e) {
      Trace.route("page.error " + reason(e));
      return null;
    } finally {
      if (r != null) r.close();
      pending = null;
    }
  }

  String check(String url, Executor worker) {
    long start = System.nanoTime() / 1000000L;
    try {
      String result = probe(url, worker, false);
      if (!("timeout".equals(result) || "connect".equals(result))
          || cancelled
          || Thread.currentThread().isInterrupted()) return result;
      Trace.route("probe " + result + " retry");
      return probe(url, worker, true);
    } finally {
      Trace.route("probe ms=" + (System.nanoTime() / 1000000L - start));
    }
  }

  private String probe(String url, Executor worker, boolean retry) {
    long start = System.nanoTime() / 1000000L;
    Response r = null;
    try {
      HttpUrl original = HttpUrl.parse(url);
      r = request(original, retry);
      long headers = System.nanoTime() / 1000000L;
      int code = r.code();
      if (!r.isSuccessful()) return "http" + code;
      String prefix = new String(r.peekBody(256).bytes(), "ISO-8859-1");
      if (prefix.contains("#EXTM3U")) {
        if (code == 200
            && original.isHttps()
            && r.priorResponse() == null
            && original.equals(r.request().url())
            && r.header("Content-Range") == null
            && original.encodedPath().toLowerCase(Locale.US).endsWith(".m3u8")
            && original.username().isEmpty()
            && original.password().isEmpty()) {
          synchronized (this) {
            if (!cancelled) {
              discardOpening();
              opening = new Opening(worker, pending, r, start, headers);
              r = null;
            }
          }
        }
        return "media";
      }
      if (prefix.length() > 8 && "ftyp".equals(prefix.substring(4, 8))) return "media";
      if (prefix.length() == 0) return "empty";
      // Unknown containers or header-dependent replies need the normal player path.
      return "unknown";
    } catch (SSLException e) {
      Trace.route("tls " + reason(e));
      return "tls";
    } catch (java.net.ConnectException e) {
      return "connect";
    } catch (InterruptedIOException e) {
      return e instanceof java.net.SocketTimeoutException || "timeout".equals(e.getMessage())
          ? "timeout"
          : "network";
    } catch (Exception e) {
      return "network";
    } finally {
      if (r != null) r.close();
      pending = null;
    }
  }

  JSONArray query(SourceBean site, String key, String value) throws Exception {
    HttpUrl base = HttpUrl.parse(site.getApi());
    if (base == null || !base.isHttps()) throw new IOException();
    HttpUrl url =
        base.newBuilder().setQueryParameter("ac", "detail").setQueryParameter(key, value).build();
    Response r = request(url);
    try {
      if (!r.isSuccessful()) throw new IOException();
      byte[] bytes = read(r, 524289);
      if (bytes.length > 524288) throw new IOException();
      return new JSONObject(new String(bytes, "UTF-8").trim()).getJSONArray("list");
    } finally {
      r.close();
      pending = null;
    }
  }

  List<Lines.Line> find(
      SourceBean site, String title, int year, String director, String actor, String ep)
      throws Exception {
    JSONArray list = query(site, "wd", title);
    for (int i = 0; i < Math.min(list.length(), 20); i++) {
      JSONObject row = list.optJSONObject(i);
      if (row == null || !Lines.norm(title).equals(Lines.norm(row.optString("vod_name")))) continue;
      if (row.optInt("vod_year") > 0 && row.optInt("vod_year") != year) continue;
      if (row.optString("vod_play_url").isEmpty() && row.optString("vod_id").matches("[0-9]+")) {
        row = query(site, "ids", row.optString("vod_id")).optJSONObject(0);
      }
      if (row != null && Lines.same(title, year, director, actor, row)) {
        List<Lines.Line> found = Lines.parse(row, ep);
        if (!found.isEmpty()) return found;
      }
    }
    return Collections.emptyList();
  }
}
