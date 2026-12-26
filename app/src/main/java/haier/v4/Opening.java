package haier.v4;

import android.util.Log;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.*;
import okhttp3.*;
import okio.BufferedSource;

/**
 * One playback attempt only. Transfer the probe response to the relay, never cache across titles.
 */
public final class Opening {
  static final int LIMIT = 786432;
  private static final long MAX_AGE_MS = 10000;
  private final HttpUrl root;
  private final long created = now();
  private volatile boolean cancelled;
  private volatile Call active;
  private final FutureTask<ListData> task;

  static long now() {
    return System.nanoTime() / 1000000L;
  }

  static final class ListData {
    final HttpUrl url;
    final String text;
    ListData child;
    boolean vod;

    ListData(HttpUrl url, String text) {
      this.url = url;
      this.text = text;
    }

    // Match only the unambiguous, single-rendition case handled by Relay.playlist.
    HttpUrl singleVariant() {
      if (text.length() > 8192 || !text.contains("#EXT-X-STREAM-INF:")) return null;
      boolean variant = false;
      HttpUrl result = null;
      for (String raw : text.split("\n")) {
        String line = raw.trim();
        if (line.isEmpty()
            || line.equals("#EXTM3U")
            || line.equals("#EXT-X-INDEPENDENT-SEGMENTS")
            || line.startsWith("#EXT-X-VERSION:")) continue;
        if (line.startsWith("#EXT-X-STREAM-INF:") && !variant && result == null) {
          variant = true;
        } else if (variant && !line.startsWith("#")) {
          result = url.resolve(line);
          if (result == null
              || !result.isHttps()
              || !result.host().equals(url.host())
              || result.port() != url.port()
              || !result.username().isEmpty()
              || !result.password().isEmpty()
              || result.equals(url)) return null;
          variant = false;
        } else return null;
      }
      return result;
    }
  }

  static ListData read(Response response, int depth, long start, long headers) throws IOException {
    BufferedSource source = response.body().source();
    if (response.body().contentLength() > LIMIT || source.request(LIMIT + 1L))
      throw new IOException("list limit");
    long received = now();
    long bytes = source.buffer().size();
    String text = source.readUtf8().trim();
    if (text.startsWith("\ufeff")) text = text.substring(1).trim();
    if (!text.startsWith("#EXTM3U")) throw new IOException("not HLS");
    Log.i(
        "HaierV4",
        "list net depth="
            + depth
            + " bytes="
            + bytes
            + " headersMs="
            + (headers - start)
            + " bodyMs="
            + (received - headers)
            + " decodeMs="
            + (now() - received));
    return new ListData(response.request().url(), text);
  }

  // Caller transfers ownership of the open probe body only on successful submission.
  public Opening(
      Executor worker, Call probe, final Response response, final long start, final long headers) {
    root = response.request().url();
    active = probe;
    task =
        new FutureTask<>(
            new Callable<ListData>() {
              @Override
              public ListData call() throws Exception {
                ListData data;
                try {
                  if (cancelled) return null;
                  data = read(response, 0, start, headers);
                } finally {
                  response.close();
                  active = null;
                }
                HttpUrl next = data.singleVariant();
                if (next != null && !cancelled) {
                  long sent = now();
                  Call child = Relay.listCall(next);
                  active = child;
                  try {
                    if (cancelled) return null;
                    try (Response res = child.execute()) {
                      if (res.code() == 200) data.child = read(res, 1, sent, now());
                    }
                  } catch (IOException e) {
                    if (!cancelled)
                      Log.i("HaierV4", "list early child fallback " + e.getClass().getSimpleName());
                  } finally {
                    active = null;
                  }
                }
                return data;
              }
            });
    worker.execute(task);
  }

  boolean matches(HttpUrl url, Map<String, String> headers) {
    return !cancelled && root.equals(url) && headers.isEmpty() && now() - created <= MAX_AGE_MS;
  }

  ListData consume() throws IOException {
    long start = now();
    try {
      // The probe has its own call deadline. For the child use the same read timeout
      // and cancellation as a normal relay fetch. Do not restart an active download
      // just because the response header and body together took over 12 seconds.
      ListData data = task.get();
      if (data != null && !cancelled) {
        Log.i(
            "HaierV4",
            "list probe reused child=" + (data.child != null) + " waitMs=" + (now() - start));
        return data;
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      cancel();
      throw new IOException("list interrupted");
    } catch (ExecutionException | CancellationException e) {
      Log.i("HaierV4", "list early fallback " + e.getClass().getSimpleName());
      cancel();
    }
    return null;
  }

  public void cancel() {
    cancelled = true;
    Call call = active;
    if (call != null) call.cancel();
    // Let the worker close even a queued probe body.
  }
}
