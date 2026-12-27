package haier.v4;

import android.content.Context;
import android.media.MediaPlayer;
import android.net.Uri;
import android.util.Log;
import haier.routes.Router;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.io.StringReader;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Local media adapter for the Android 4.0 MStar system player. Recovered from the Haier V4.3 relay
 * with the V4.51 TLS client. Each player owns one loopback listener and per-session caches. Detach
 * on source replacement or stop.
 */
public final class Relay implements Runnable {
  private static final int AUX = 3;
  private static final int CAP = BufferBudget.MAX;
  private static final int FILE = 4;
  private static final int HLS_KEY = 5;
  private static final int PLAYLIST = 1;
  private static final int SEG = 2;
  private static final String TAG = "HaierV4";
  private final BufferBudget memory;
  private boolean filterAds, savedFiltered;
  private String previousCuts;
  private volatile String currentCuts = "";

  static String cuts(MediaPlayer mp) {
    Relay relay = active(mp);
    return relay == null ? "" : relay.currentCuts;
  }

  private volatile long mappedResume;
  private volatile boolean filtered;

  static long mappedResume(MediaPlayer mp, long fallback) {
    Relay r = active(mp);
    return r == null ? fallback : r.mappedResume;
  }

  static boolean filtered(MediaPlayer mp) {
    Relay r = active(mp);
    return r != null && r.filtered;
  }

  // All in-flight reservations and retained buffers share one limit per session.
  private final Set<Item> wanted = new HashSet<>();
  // Old MStar players seek back to the first TS after probing the next one.
  // Only real GETs enter this list. The frames still belong to window.
  private final ArrayList<Item> recent = new ArrayList<>(3);
  private Item lastDemand;
  private volatile int budget;
  private Item startup;
  private volatile Item focus;
  private volatile Item timeline;
  private volatile boolean seekPending;
  private final Set<Item> previousTail = new HashSet<>();
  private Item predicted;
  private volatile long jumpAt;
  private volatile int jumpId;

  private boolean jumping() {
    return jumpId != 0 && ms() - jumpAt < 12000;
  }

  // Bound the scan even if the player probes an already cached sequence.
  // While the target is cold only one missing neighbour may use the second permit.
  // Called with sessionLock. Cache hits still count against the byte limits.
  private void setWindow(Item first, boolean jump) {
    wanted.clear();
    if (first == null || budget == 0) return;
    wanted.add(first);
    int ahead = BufferBudget.ahead(budget);
    boolean cold = jump && seekPending && !window.containsKey(first);
    int missing = cold ? 1 : ahead;
    Item next = first.next;
    for (int i = 0;
        next != null && missing > 0 && i < ahead + (jump ? 3 : 0);
        i++, next = next.next) {
      if (!wanted.add(next)) break;
      if (!jump || !window.containsKey(next)) missing--;
    }
    // Avoid evicting a ready neighbour just because a hole precedes it.
    for (int n = 0; cold && n < 3 && next != null && window.containsKey(next); n++) {
      if (!wanted.add(next)) break;
      next = next.next;
    }
  }

  private void warmAfter(Item first) {
    Item next = first.next;
    for (int n = wanted.size() - 1;
        n > 0 && next != null && wanted.contains(next);
        n--, next = next.next) schedule(next);
  }

  private final Set<Download> jobs = new HashSet<>();
  // Also covers nested key requests and redirects made for a single segment.
  private final ThreadLocal<Download> download = new ThreadLocal<>();
  private volatile long sampledAt = -1000;
  private final SegmentStore store;
  private volatile boolean closed;
  private Track current;
  private int id;
  private byte[] material;
  private String path;
  private volatile String prefix;
  private final HttpUrl root;
  private volatile Opening opening;
  private volatile ServerSocket server;
  private volatile String source;
  private volatile int working;
  private long resumeMs;
  private volatile long offsetMs, durationMs;
  private volatile long requested = -1, served = -1;
  private volatile boolean tailDelivered;
  private volatile long lastResponseNs;

  static Relay active(MediaPlayer player) {
    synchronized (live) {
      return live.get(player);
    }
  }

  public static long duration(MediaPlayer mp) {
    Relay r = active(mp);
    return r == null ? 0 : r.durationMs;
  }

  public static long offset(MediaPlayer mp) {
    Relay r = active(mp);
    return r == null ? 0 : r.offsetMs;
  }

  static String stats(MediaPlayer mp) {
    Relay r = active(mp);
    if (r == null) return "no-relay";
    return "req="
        + r.requested
        + " served="
        + r.served
        + " tail="
        + r.tailDelivered
        + " idleMs="
        + (r.lastResponseNs == 0 ? -1 : (System.nanoTime() - r.lastResponseNs) / 1000000);
  }

  private static final Pattern ATTR = Pattern.compile("(\\bURI=\")([^\"]+)(\")");
  private static final Pattern RANGE = Pattern.compile("bytes=([0-9]{0,16})-([0-9]{0,16})");
  private static final Map<MediaPlayer, Relay> live = new WeakHashMap<>();
  private static final Pattern PARAM =
      Pattern.compile("(?:^|,)([A-Z0-9-]+)=(?:\"([^\"]*)\"|([^,]*))");
  private final long epoch = System.nanoTime();
  private final Map<String, String> headers = new HashMap<>();
  private final Set<Call> calls = Collections.synchronizedSet(new HashSet<>());
  private final Set<Socket> sockets = Collections.synchronizedSet(new HashSet<>());
  private final Map<String, Item> routes = new HashMap<>();
  private final Map<String, String> names = new HashMap<>();
  private final ThreadPoolExecutor workers =
      new ThreadPoolExecutor(3, 3, 15, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(6));
  private final CountDownLatch ready = new CountDownLatch(1);
  private final Object sessionLock = new Object();
  private final Object materialLock = new Object();
  private final LinkedHashMap<Item, Frames> window = new LinkedHashMap<>(4, 0.75f, true);
  private final Semaphore slots = new Semaphore(2, true);
  private final ThreadPoolExecutor preload =
      new ThreadPoolExecutor(2, 2, 10, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(3));

  private class Fetch {
    volatile Call call;
    Response res;
    long deadline;

    private Fetch() {}

    void close() {
      if (this.call != null) {
        Relay.this.calls.remove(this.call);
      }
      if (this.res != null) {
        try {
          this.res.close();
        } catch (Exception e) {
        }
      }
    }

    Response open(HttpUrl url, String range) throws IOException {
      return open(url, range, false);
    }

    // Direct streams can retry the request only before committing local headers.
    Response openSegment(Item item, String range) throws IOException {
      try {
        return open(item.resolve(), range);
      } catch (SocketTimeoutException | ConnectException timeout) {
        close();
        if (!item.vodSegment || !retryPause(item, true, timeout)) throw timeout;
        deadline = ms() + 6000;
        return open(item.resolve(), range);
      }
    }

    Response open(HttpUrl url, String range, boolean requireHttps) throws IOException {
      int redirects = 0;
      while (redirects <= 6) {
        if (Relay.this.closed) {
          throw new IOException("closed");
        }
        if (requireHttps && !"https".equals(url.scheme())) {
          throw new IOException("HTTPS required");
        }
        Request.Builder request =
            new Request.Builder().url(url).header("Accept-Encoding", "identity");
        if (range != null) {
          request.header("Range", range);
        }
        for (Map.Entry<String, String> entry : Relay.this.headers.entrySet()) {
          String name = entry.getKey();
          if ((Relay.this.root.host().equals(url.host())
                  && Relay.this.root.port() == url.port()
                  && Relay.this.root.scheme().equals(url.scheme()))
              || name.equalsIgnoreCase("User-Agent")
              || name.equalsIgnoreCase("Referer")
              || name.equalsIgnoreCase("Origin")
              || name.equalsIgnoreCase("Accept")) {
            try {
              request.header(name, entry.getValue());
            } catch (IllegalArgumentException e) {
            }
          }
        }
        this.call = Network.client.newCall(request.build());
        if (deadline != 0) {
          long remaining = deadline - ms();
          if (remaining <= 0) throw new SocketTimeoutException("retry deadline");
          call.timeout().timeout(remaining, TimeUnit.MILLISECONDS);
        }
        Relay.this.calls.add(this.call);
        Download job = download.get();
        if (job != null) {
          job.call = this.call;
          if (job.cancelled) throw new IOException("obsolete segment");
        }
        if (Relay.this.closed) {
          throw new IOException("stopped");
        }
        this.res = this.call.execute();
        int status = this.res.code();
        if (status != 301 && status != 302 && status != 303 && status != 307 && status != 308) {
          return this.res;
        }
        String location = this.res.header("Location");
        close();
        this.res = null;
        HttpUrl redirect = location == null ? null : url.resolve(location);
        if (redirect == null) {
          throw new IOException("bad redirect");
        }
        redirects++;
        url = redirect;
      }
      throw new IOException("redirect limit");
    }
  }

  private final class Frames {
    final Item item;
    final boolean required;
    int reserved;
    SegmentStore.Entry disk;
    int expected;
    boolean diskTried;
    final byte[] prefix = new byte[377];
    final ArrayList<byte[]> pieces;
    int refs;
    boolean requestedBefore;
    boolean retired;
    int size;

    final SegmentProbe probe;

    private Frames(Item item, boolean required) {
      probe = item.join == null ? null : new SegmentProbe();
      this.item = item;
      this.required = required;
      this.pieces = new ArrayList<>();
    }

    // Charge rounded allocations before reading the response. Unknown-length bodies
    // grow one block at a time. Never let a speculative load evict the current frame.
    // Only the download worker switches backing. A failed spill leaves the
    // original blocks intact so a small segment can still use the RAM path.
    boolean spill() throws IOException {
      if (diskTried || disk != null) return disk != null;
      diskTried = true;
      SegmentStore.Entry target;
      try {
        target = store.open(expected, required);
      } catch (IOException e) {
        log("disk unavailable " + brief(e));
        return false;
      }
      if (target == null) return false;
      try {
        int left = size;
        for (byte[] part : pieces) {
          int n = Math.min(left, part.length);
          target.append(part, n);
          left -= n;
        }
        disk = target;
        releaseMemory();
        return true;
      } catch (IOException failure) {
        return false;
      } finally {
        if (disk == null) target.discard();
      }
    }

    void reserve(long bytes) throws IOException {
      if (bytes > SegmentStore.MAX_FILE) throw new NoRoom();
      if (disk != null || bytes <= reserved) return;
      if (bytes <= CAP && working + bytes - reserved > budget) {
        // Repeated short seeks often hit the previous three segments. Put new
        // speculative data on disk first, subject to the existing quota.
        if (!required && jumping() && canWarm(item) && spill()) return;
        synchronized (sessionLock) {
          reclaimRecent(budget - (((int) bytes + 16383) & ~16383) + reserved);
        }
      }
      if (bytes > CAP
          || (!required
              && (bytes > 2L * BufferBudget.MIB || bytes - reserved + working > budget))) {
        if (spill()) return;
        if (bytes > CAP) throw new NoRoom();
      }
      try {
        reserveMemory(bytes);
      } catch (NoRoom e) {
        if (!canWarm(item) && !required) throw e;
        if (!spill()) throw e;
      }
    }

    void reserveMemory(long bytes) throws IOException {
      if (bytes <= reserved) return;
      if (bytes > CAP) throw new IOException("segment size");
      int rounded = ((int) bytes + 16383) & ~16383;
      int extra = rounded - reserved;
      synchronized (sessionLock) {
        if (closed) throw new IOException("closed");
        if (!required && (!wanted.contains(item) || working + extra > budget)) throw new NoRoom();
        if (required && working + extra > CAP) {
          // A large foreground request takes priority over speculative I/O.
          wanted.clear();
          trim(CAP - extra, true);
          long until = ms() + 1200;
          while (!closed && working + extra > CAP) {
            long remaining = until - ms();
            if (remaining <= 0) break;
            try {
              sessionLock.wait(remaining);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new IOException("stopped");
            }
          }
          if (closed) throw new IOException("closed");
        }
        if (working + extra > CAP || BufferBudget.heapRoom() < extra + 3L * BufferBudget.MIB)
          throw new NoRoom();
        working += extra;
        reserved = rounded;
      }
    }

    void append(byte[] bytes, int count) throws IOException {
      if (count == 0) return;
      if (!required && !canWarm(item)) {
        synchronized (sessionLock) {
          if (closed || item.streaming != this || (focus != item && refs == 0)) throw new NoRoom();
        }
      }
      reserve(this.size + count);
      if (probe != null) probe.feed(bytes, count);
      if (size < prefix.length)
        System.arraycopy(bytes, 0, prefix, size, Math.min(count, prefix.length - size));
      if (disk != null) {
        try {
          disk.append(bytes, count);
        } catch (IOException failure) {
          throw new NoRoom();
        }
        size += count;
        if (item.track == null && expected > 0 && item.streaming == null) item.streaming = this;
        return;
      }
      int copied = 0;
      while (copied < count) {
        int offset = this.size % 16384;
        if (offset == 0) {
          if (!required && !canWarm(item)) throw new NoRoom();
          if (BufferBudget.heapRoom() < 3L * BufferBudget.MIB) throw new NoRoom();
          this.pieces.add(new byte[16384]);
        }
        int n = Math.min(count - copied, 16384 - offset);
        System.arraycopy(bytes, copied, this.pieces.get(this.pieces.size() - 1), offset, n);
        copied += n;
        this.size += n;
      }
    }

    void clear() {
      if (disk != null) disk.discard();
      wipe(prefix);
      releaseMemory();
    }

    void releaseMemory() {
      Iterator<byte[]> it = this.pieces.iterator();
      while (it.hasNext()) {
        Relay.wipe(it.next());
      }
      this.pieces.clear();
      synchronized (sessionLock) {
        working -= reserved;
        reserved = 0;
        sessionLock.notifyAll();
      }
    }

    boolean isTS() {
      if (this.size < 564 || this.size % 188 != 0) {
        return false;
      }
      byte[] bytes = prefix;
      return bytes[0] == 71 && bytes[188] == 71 && bytes[376] == 71;
    }

    void play(OutputStream out, boolean head, String range) throws IOException {
      if (disk != null) {
        // Do not commit a status line until we have opened the file. Android
        // may purge the app cache independently under storage pressure.
        RandomAccessFile handle;
        try {
          handle = disk.reader();
        } catch (IOException missing) {
          throw new NoRoom();
        }
        try (RandomAccessFile file = handle) {
          int length = item.track == null && expected > 0 ? expected : size;
          Slice part = beginLocal(out, length, range, "video/mp2t");
          if (part == null) return;
          if (!head) {
            file.seek(part.start);
            byte[] buffer = new byte[16384];
            long pos = part.start;
            while (pos <= part.end) {
              int n = disk.available(pos, (int) Math.min(buffer.length, part.end - pos + 1));
              file.readFully(buffer, 0, n);
              out.write(buffer, 0, n);
              pos += n;
            }
          }
          out.flush();
          log("disk served seq=" + item.number + " bytes=" + part.length());
        }
        return;
      }
      Slice slice = beginLocal(out, size, range, "video/mp2t");
      if (slice == null) return;
      if (!head) {
        for (long pos = slice.start; pos <= slice.end; ) {
          int offset = (int) (pos % 16384);
          int count = (int) Math.min(slice.end - pos + 1, 16384 - offset);
          out.write(pieces.get((int) (pos / 16384)), offset, count);
          pos += count;
        }
      }
      out.flush();
    }
  }

  private static class Item {
    volatile Frames streaming;
    SegmentProbe.Join join;
    int index;

    void report(SegmentProbe probe) {
      if (probe == null) return;
      String result = join.accept(index, probe.sample);
      if (result != null) log(result);
    }

    long cachedAt;
    volatile boolean encrypted;
    boolean front;
    final int kind;
    volatile Item next;
    long number;
    String relative;
    boolean scheduled;
    volatile long failedUntil;
    boolean vodSegment;
    int duration;
    Track track;
    final HttpUrl url;
    byte[] vod;

    Item(HttpUrl httpUrl, int kind) {
      this.url = httpUrl;
      this.kind = kind;
    }

    HttpUrl resolve() throws IOException {
      if (this.relative == null) {
        return this.url;
      }
      HttpUrl httpUrlResolve = this.url.resolve(this.relative);
      if (httpUrlResolve == null) {
        throw new IOException("bad segment URL");
      }
      return httpUrlResolve;
    }
  }

  private static final class Network {
    static final OkHttpClient client;

    static {
      OkHttpClient.Builder timeout =
          new OkHttpClient.Builder()
              .followRedirects(false)
              .connectTimeout(6L, TimeUnit.SECONDS)
              .readTimeout(8L, TimeUnit.SECONDS);
      Router.tune(timeout);
      client = timeout.build();
    }

    private Network() {}
  }

  static Call listCall(HttpUrl url) {
    return Network.client.newCall(
        new Request.Builder().url(url).header("Accept-Encoding", "identity").build());
  }

  private static final class Track {
    boolean denied;
    final HttpUrl endpoint;
    final byte[] iv;

    Track(HttpUrl httpUrl, byte[] iv) {
      this.endpoint = httpUrl;
      this.iv = iv;
    }
  }

  private Relay(HttpUrl httpUrl, Map<String, String> map, Context context) {
    store = new SegmentStore(context.getCacheDir());
    memory = new BufferBudget(context);
    preload.allowCoreThreadTimeOut(true);
    this.root = httpUrl;
    if (map != null) {
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        if (!(entry.getKey() instanceof String) || !(entry.getValue() instanceof String)) continue;
        String name = ((String) entry.getKey()).trim();
        String value = ((String) entry.getValue()).trim();
        if (name.toLowerCase(Locale.US)
                .matches(
                    "user-agent|referer|origin|cookie|authorization|accept|accept-language|x-requested-with|x-[a-z0-9-]+")
            && value.indexOf('\r') < 0
            && value.indexOf('\n') < 0) {
          headers.put(name, value);
        }
      }
    }
    this.workers.allowCoreThreadTimeOut(true);
  }

  private static final class NoRoom extends IOException {}

  private boolean canWarm(Item item) {
    synchronized (sessionLock) {
      Download job = download.get();
      return !closed
          && (job == null || !job.cancelled)
          && wanted.contains(item)
          && (working <= budget || item == focus);
    }
  }

  // Lock order: item, then sessionLock. Never wait for network I/O while
  // holding sessionLock. A requested segment can reuse an in-progress warmup.
  private Frames acquire(Item item, boolean retain) throws Exception {
    if (retain && item.track == null) {
      synchronized (sessionLock) {
        Frames filling = item.streaming;
        if (filling != null && !filling.retired && !closed) {
          filling.refs++;
          log("disk streaming seq=" + item.number);
          return filling;
        }
      }
    }
    synchronized (item) {
      synchronized (sessionLock) {
        if (closed) throw new IOException("closed");
        Frames cached = window.get(item);
        if (cached != null) {
          if (retain) {
            if (jumping())
              log(
                  "jump "
                      + jumpId
                      + " hit seq="
                      + item.number
                      + " "
                      + (cached.disk == null ? "ram" : "disk")
                      + " elapsed="
                      + (ms() - jumpAt));
            cached.refs++;
            if (cached.requestedBefore)
              log("replay hit seq=" + item.number + (cached.disk == null ? " ram" : " disk"));
            cached.requestedBefore = true;
          }
          return cached;
        }
        if (!retain && !wanted.contains(item)) return null;
        if (ms() < item.failedUntil) throw new SocketTimeoutException("retry exhausted");
        if (retain && item.track == null) return null; // stream a plain miss
      }
      Download job = download.get();
      if (job.cancelled) throw new IOException("obsolete segment");
      slots.acquire();
      synchronized (sessionLock) {
        job.hasSlot = true;
      }
      try {
        if (closed || job.cancelled) throw new IOException("stopped");
        if (!retain && !canWarm(item)) return null;
        Frames loaded = loadFrames(item, retain);
        synchronized (sessionLock) {
          item.streaming = null;
          if (closed || job.cancelled || (!retain && !wanted.contains(item))) {
            retire(loaded);
            if (closed || job.cancelled) throw new IOException("stopped");
            return null;
          }
          if (retain) {
            loaded.refs++;
            loaded.requestedBefore = true;
          }
          if (wanted.contains(item) && (loaded.disk != null || working <= budget))
            window.put(item, loaded);
          else retire(loaded);
          if (!retain && seekPending && startup == item) resumeAhead(item);
          return loaded;
        }
      } finally {
        job.releaseSlot();
      }
    }
  }

  // Called with sessionLock. No extra RAM pool. Leave at least two full file
  // slots of the 48 MiB quota for the active window and new downloads.
  private void reclaimRecent(int limit) {
    int diskBytes = 0;
    for (Map.Entry<Item, Frames> e : window.entrySet()) {
      if (!wanted.contains(e.getKey()) && e.getValue().disk != null) diskBytes += e.getValue().size;
    }
    for (Item old : recent) {
      if (wanted.contains(old)) continue;
      Frames f = window.get(old);
      if (f == null) continue;
      if (f.disk != null) {
        if (diskBytes <= SegmentStore.MAX_FILE) continue;
        diskBytes -= f.size;
      } else if (working <= limit) continue;
      window.remove(old);
      retire(f);
    }
  }

  private void trim(int limit, boolean force) {
    reclaimRecent(limit);
    Iterator<Map.Entry<Item, Frames>> it = window.entrySet().iterator();
    while (it.hasNext()) {
      Map.Entry<Item, Frames> e = it.next();
      if ((!wanted.contains(e.getKey()) && (force || budget == 0 || !recent.contains(e.getKey())))
          || (e.getValue().disk == null && working > limit && (force || e.getKey() != focus))) {
        it.remove();
        retire(e.getValue());
      }
    }
  }

  // Re-evaluate pressure during playback, including after a seek. Only finite
  // playlists have a stable next-segment chain.
  private void plan(Item first, boolean opening) {
    if (closed || !first.vodSegment) return;
    long now = ms();
    int sample = now - sampledAt >= 900 ? memory.sample() : -1;
    boolean lowDisk = sample >= 0 && store.low();
    synchronized (sessionLock) {
      if (closed) return;
      Download job = download.get();
      if (job != null && job.cancelled) return;
      // A probe of a recently served TS must not rewind the prefetch window.
      // Otherwise, 0 -> 1 -> 0 discards the already downloaded fourth lookahead.
      if (!opening
          && !seekPending
          && !lowDisk
          && budget > 0
          && (sample < 0 || sample == budget)
          && recent.contains(first)
          && window.containsKey(first)) return;
      if (sample >= 0) {
        sampledAt = now;
        if (sample != budget || opening)
          log("buffer KiB=" + sample / 1024 + " ahead=" + BufferBudget.ahead(sample));
        budget = sample;
      }
      if (!opening && first != lastDemand) {
        recent.remove(first);
        if (lastDemand != null && window.containsKey(lastDemand)) {
          if (recent.size() == 3) recent.remove(0);
          recent.add(lastDemand);
        }
        lastDemand = first;
      }
      if (budget == 0) recent.clear();
      focus = first;
      if (seekPending) sessionLock.notifyAll();
      boolean jump = !opening && jumping();
      setWindow(first, jump);
      // Keep a ready disk hit for the current request even after RAM prefetch stops.
      if (budget == 0
          && (first.streaming != null
              || (window.containsKey(first) && window.get(first).disk != null))) wanted.add(first);
      if (lowDisk) {
        Iterator<Frames> files = window.values().iterator();
        while (files.hasNext()) {
          Frames old = files.next();
          if (old.disk != null) {
            files.remove();
            retire(old);
          }
        }
      }
      trim(budget, false);
      if (opening) {
        startup = budget > 0 ? first : null;
        if (resumeMs > 0) seekPending = true;
        schedule(first);
        if (!seekPending) warmAfter(first);
      } else if (jump || (!seekPending && first.track == null)) {
        warmAfter(first);
      }
    }
  }

  // Wait only on the relay worker, never on the UI thread. Stop waiting
  // immediately on cancellation, pressure or failed prefetch.
  private void awaitStartup() throws InterruptedException {
    long start = ms();
    synchronized (sessionLock) {
      Item first = startup;
      if (first == null) return;
      long until = ms() + 2500;
      int millis = 0;
      while (!closed && budget > 0 && first == startup) {
        millis = 0;
        Item t = first;
        while (t != null && wanted.contains(t) && window.containsKey(t)) {
          millis += t.duration;
          t = t.next;
        }
        long remaining = until - ms();
        if (millis >= 6000 || t == null || !t.scheduled || remaining <= 0) break;
        sessionLock.wait(remaining);
      }
      if (first == startup) {
        startup = null;
        log(
            "startup readyMs="
                + millis
                + " reservedKiB="
                + working / 1024
                + " waitMs="
                + (ms() - start));
        sessionLock.notifyAll();
      }
    }
  }

  private final class Download implements Runnable {
    final Item item;
    volatile boolean cancelled;
    volatile Call call;

    final boolean speculative;
    volatile boolean sending;
    boolean hasSlot;

    Download(Item item, boolean speculative) {
      this.item = item;
      this.speculative = speculative;
    }

    void releaseSlot() {
      synchronized (sessionLock) {
        if (hasSlot) {
          hasSlot = false;
          slots.release();
        }
      }
    }

    void finish() {
      jobs.remove(this);
      if (speculative) item.scheduled = false;
      sessionLock.notifyAll();
    }

    @Override
    public void run() {
      download.set(this);
      try {
        if (canWarm(item)) acquire(item, false);
      } catch (NoRoom ignored) {
        // A foreground request may still use the streaming path.
      } catch (Exception e) {
        if (!closed && !cancelled) log("preload " + brief(e));
      } finally {
        download.remove();
        synchronized (sessionLock) {
          finish();
        }
      }
    }
  }

  // Called under sessionLock. setWindow reserves capacity for the seek target.
  private void schedule(Item item) {
    if (closed
        || item.scheduled
        || item.streaming != null
        || budget <= 0
        || window.containsKey(item)) return;
    Download job = new Download(item, true);
    jobs.add(job);
    item.scheduled = true;
    try {
      preload.execute(job);
    } catch (RejectedExecutionException e) {
      job.finish();
    }
  }

  static void beforeSeek(MediaPlayer player, long pos, boolean restart) {
    Relay relay = active(player);
    if (relay == null || relay.closed) return;
    Item target = restart ? null : relay.timeline;
    long base = relay.offsetMs;
    while (target != null && target.next != null && base + target.duration <= pos) {
      base += target.duration;
      target = target.next;
    }
    relay.prioritize(target);
  }

  private void prioritize(Item target) {
    ArrayList<Download> stop = new ArrayList<>();
    int removed = 0;
    synchronized (sessionLock) {
      if (closed) return;
      previousTail.clear();
      previousTail.addAll(wanted);
      if (lastDemand != null) {
        previousTail.add(lastDemand);
        if (lastDemand.next != null) previousTail.add(lastDemand.next);
      }
      predicted = target;
      jumpAt = ms();
      jumpId++;
      seekPending = true;
      // The native player's GET is authoritative, even for a buffered seek
      // or a rounded position near the boundary between two segments.
      focus = startup = null;
      setWindow(target, true);
      StringBuilder retained = new StringBuilder(), removedSeq = new StringBuilder();
      for (Download job : new ArrayList<Download>(jobs)) {
        if (job.cancelled || job.sending) continue;
        if (job.item == target || wanted.contains(job.item)) {
          retained.append(job.item.number).append(',');
          continue;
        }
        Frames current = job.item.streaming;
        if (current != null && current.refs > 0) continue;
        job.cancelled = true;
        removedSeq.append(job.item.number).append(',');
        if (job.speculative && preload.remove(job)) {
          job.finish();
          removed++;
        } else {
          stop.add(job);
        }
      }
      log("jump " + jumpId + " keep=" + retained + " drop=" + removedSeq);
      sessionLock.notifyAll();
    }
    // Do not hold the cache lock while OkHttp closes sockets.
    for (Download job : stop) {
      Call call = job.call;
      if (call != null) call.cancel();
      // DNS and socket teardown may outlive cancel(). Return the reservation
      // once, so a new demand need not wait for a cancelled worker to unwind.
      job.releaseSlot();
    }
    log(
        "seek priority seq="
            + (target == null ? -1 : target.number)
            + " dropped="
            + removed
            + " cancelled="
            + stop.size());
  }

  private void resumeAhead(Item first) {
    synchronized (sessionLock) {
      if (closed || first != focus) return;
      if (seekPending) {
        log("seek ready seq=" + first.number);
        seekPending = false;
        if (jumping()) setWindow(first, true);
      }
      warmAfter(first);
    }
  }

  public static void attach(
      MediaPlayer mediaPlayer, Context context, Uri uri, Map<String, String> map)
      throws IOException {
    attach(mediaPlayer, context, uri, map, 0);
  }

  public static void attach(
      MediaPlayer mediaPlayer, Context context, Uri uri, Map<String, String> map, long resume)
      throws IOException {
    attach(mediaPlayer, context, uri, map, resume, true, true);
  }

  public static void attach(
      MediaPlayer mediaPlayer,
      Context context,
      Uri uri,
      Map<String, String> map,
      long resume,
      boolean filterAds,
      boolean savedFiltered)
      throws IOException {
    attach(mediaPlayer, context, uri, map, resume, filterAds, savedFiltered, null);
  }

  static void attach(
      MediaPlayer mediaPlayer,
      Context context,
      Uri uri,
      Map<String, String> map,
      long resume,
      boolean filterAds,
      boolean savedFiltered,
      String previousCuts)
      throws IOException {
    detach(mediaPlayer);
    String address = uri.toString();
    HttpUrl httpUrl =
        (address.startsWith("https://") || address.startsWith("http://"))
            ? HttpUrl.parse(address)
            : null;
    if (httpUrl == null
        || httpUrl.host().equals("localhost")
        || httpUrl.host().equals("127.0.0.1")
        || httpUrl.host().equals("::1")) {
      mediaPlayer.setDataSource(context, uri, map);
      return;
    }
    String lowerCase = httpUrl.encodedPath().toLowerCase(Locale.US);
    if (!lowerCase.contains(".m3u8")
        && !lowerCase.endsWith(".m3u")
        && !lowerCase.endsWith(".mp4")
        && !address.toLowerCase(Locale.US).contains(".m3u8")) {
      mediaPlayer.setDataSource(context, uri, map);
      return;
    }
    Relay relay = new Relay(httpUrl, map, context);
    Opening candidate = Router.takeOpening();
    if (candidate != null) {
      if (candidate.matches(httpUrl, relay.headers)) relay.opening = candidate;
      else {
        candidate.cancel();
        log("list probe mismatch customHeaders=" + !relay.headers.isEmpty());
      }
    }
    relay.resumeMs = resume;
    relay.filterAds = filterAds;
    relay.savedFiltered = savedFiltered;
    relay.previousCuts = previousCuts;
    relay.mappedResume = resume;
    synchronized (live) {
      live.put(mediaPlayer, relay);
    }
    try {
      new Thread(relay, "V4-listen").start();
      try {
        relay.ready.await(3L, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      if (relay.source == null) {
        throw new IOException("V4 listener unavailable");
      }
      log("V4.3 system -> loopback " + (relay.source.endsWith("m3u8") ? "HLS" : "MP4"));
      mediaPlayer.setDataSource(context, Uri.parse(relay.source), null);
    } catch (Throwable th) {
      detach(mediaPlayer);
      throw th;
    }
  }

  private static String brief(Throwable th) {
    return th.getClass().getSimpleName();
  }

  private void closeWindow() {
    synchronized (this.sessionLock) {
      wipe(this.material);
      this.current = null;
      this.material = null;
      Iterator<Frames> it = this.window.values().iterator();
      while (it.hasNext()) {
        retire(it.next());
      }
      this.window.clear();
      wanted.clear();
      recent.clear();
      lastDemand = null;
      startup = focus = null;
      sessionLock.notifyAll();
    }
  }

  public static void detach(MediaPlayer mediaPlayer) {
    Relay relayRemove;
    synchronized (live) {
      relayRemove = live.remove(mediaPlayer);
    }
    if (relayRemove != null) {
      relayRemove.shutdown();
    }
  }

  private static void fail(OutputStream outputStream, int code) throws IOException {
    header(outputStream, code, "text/plain", 0L, null);
    outputStream.flush();
  }

  private synchronized Item find(String str) {
    return this.routes.get(str);
  }

  // We only serve loopback routes created from the upstream media playlist.
  // The client cannot supply an arbitrary upstream destination.
  private void handle(Socket socket) throws Exception {
    socket.setSoTimeout(6000);
    BufferedInputStream request = new BufferedInputStream(socket.getInputStream(), 2048);
    OutputStream out = socket.getOutputStream();
    String[] requestLine = readLine(request).split(" ", 3);
    boolean head = requestLine[0].equals("HEAD");
    if (requestLine.length != 3 || (!head && !requestLine[0].equals("GET"))) {
      fail(out, 400);
      return;
    }
    String target = requestLine[1];
    if (target.startsWith(this.prefix)) {
      target = target.substring(this.prefix.length());
    }
    int query = target.indexOf(63);
    String route = query >= 0 ? target.substring(0, query) : target;
    Item item = find(route);
    if (item == null) {
      fail(out, 404);
      return;
    }
    Download job = item.kind == SEG ? new Download(item, false) : null;
    if (job != null) {
      synchronized (sessionLock) {
        jobs.add(job);
      }
      download.set(job);
    }
    try {
      handleRequest(request, out, head, item, route);
    } finally {
      if (job != null) {
        download.remove();
        synchronized (sessionLock) {
          job.finish();
        }
      }
    }
  }

  // Some MStar downloads reach the local socket just after seekTo(). Give
  // the predicted GET a brief chance to supersede the old tail. If it never
  // arrives, honour the actual GET (native rounding or a buffered seek).
  private boolean obsoleteTail(Item item, Download job) throws InterruptedException {
    synchronized (sessionLock) {
      if (predicted == null
          || !previousTail.contains(item)
          || item == predicted
          || item.next == predicted
          || predicted.next == item
          || wanted.contains(item)) return false;
      long left;
      while (!closed && !job.cancelled && focus == null && (left = jumpAt + 250 - ms()) > 0)
        sessionLock.wait(left);
      if (closed || job.cancelled) return true;
      if (focus == predicted && ms() - jumpAt < 450 && !wanted.contains(item)) {
        log("jump " + jumpId + " stale seq=" + item.number);
        return true;
      }
      return false;
    }
  }

  private void handleRequest(
      BufferedInputStream request, OutputStream out, boolean head, Item item, String route)
      throws Exception {
    String range = null;
    int lineNumber = 0;
    while (lineNumber < 60) {
      String line = readLine(request);
      if (line.length() == 0) {
        if (range != null && (!RANGE.matcher(range).matches() || "bytes=-".equals(range))) {
          fail(out, 416);
          return;
        }
        Download job = download.get();
        if (job != null && job.cancelled) return;
        boolean startOfSegment =
            item.kind == SEG && !head && (range == null || range.equals("bytes=0-"));
        String name = route.substring(this.path.length());
        if (!head && job != null && item.vodSegment && obsoleteTail(item, job)) return;
        if (startOfSegment || (!head && item.vodSegment && seekPending)) plan(item, false);
        if (item.track != null || item.vodSegment) {
          if (servePrepared(item, head, range, out)) return;
        }
        if (item.kind == HLS_KEY) {
          keyReply(item, out, head, range);
          return;
        }
        if (item.kind == PLAYLIST) {
          byte[] data;
          try {
            data = loadList(item);
          } catch (Exception e) {
            log("list failure " + brief(e));
            fail(out, 502);
            return;
          }
          try {
            if (!head) awaitStartup();
            localReply(data, out, head, range, "application/vnd.apple.mpegurl");
            out.flush();
          } catch (IOException e) {
            if (!closed) log("player closed playlist request");
          }
          return;
        }
        Fetch fetch = new Fetch();
        boolean replied = false;
        try {
          Response upstream = fetch.openSegment(item, range);
          int status = upstream.code();
          if (status != 200 && status != 206) {
            log("upstream " + status + " " + name);
            if (status < 400) {
              status = 502;
            }
            fail(out, status);
            return;
          }
          String mime =
              item.kind == SEG
                  ? "video/mp2t"
                  : item.kind == FILE ? "video/mp4" : "application/octet-stream";
          if (item.kind == SEG) {
            log("segment " + name + " http=" + status);
          }
          if (job != null) {
            job.sending = true;
            if (jumping())
              log(
                  "jump "
                      + jumpId
                      + " direct headers seq="
                      + item.number
                      + " elapsed="
                      + (ms() - jumpAt));
          }
          replied = true;
          header(
              out, status, mime, upstream.body().contentLength(), upstream.header("Content-Range"));
          if (!head) {
            if (startOfSegment && item.vodSegment && status == 200)
              pipeSegment(item, upstream, out);
            else pipe(upstream.body().byteStream(), out);
            if (item.vodSegment && seekPending) resumeAhead(item);
          }
          out.flush();
          return;
        } catch (Exception e5) {
          if (!this.closed) {
            log(
                (replied ? "transfer " : "upstream ")
                    + name
                    + " "
                    + brief(e5)
                    + (e5.getCause() == null ? "" : " cause=" + brief(e5.getCause())));
          }
          if (!replied) {
            fail(out, 502);
          }
          return;
        } finally {
          fetch.close();
        }
      }
      String parsedRange =
          line.regionMatches(true, 0, "Range:", 0, 6) ? line.substring(6).trim() : range;
      lineNumber++;
      range = parsedRange;
    }
    fail(out, 400);
  }

  private static void header(OutputStream out, int status, String type, long length, String range)
      throws IOException {
    String reason =
        status == 200
            ? "OK"
            : status == 206
                ? "Partial Content"
                : status == 416 ? "Range Not Satisfiable" : status == 404 ? "Not Found" : "Error";
    String text =
        "HTTP/1.1 "
            + status
            + " "
            + reason
            + "\r\nConnection: close\r\nContent-Type: "
            + type
            + "\r\nAccept-Ranges: bytes\r\nCache-Control: no-store\r\n";
    if (length >= 0) {
      text = text + "Content-Length: " + length + "\r\n";
    }
    if (range != null) {
      text = text + "Content-Range: " + range + "\r\n";
    }
    out.write((text + "\r\n").getBytes("US-ASCII"));
  }

  private void keyReply(Item item, OutputStream out, boolean head, String range)
      throws IOException {
    long start = ms();
    Fetch fetch = new Fetch();
    byte[] bytes = new byte[16];
    boolean replied = false;
    log("key request " + (head ? "HEAD" : "GET") + " range=" + (range != null));
    try {
      Response response = fetch.open(item.resolve(), null);
      int status = response.code();
      if (status != 200 && status != 206) {
        log("key upstream http=" + status);
        fail(out, status >= 400 ? status : 502);
        return;
      }
      long expected = response.body().contentLength();
      if (expected >= 0 && expected != bytes.length) {
        log("key invalid length=" + expected);
        fail(out, 502);
        return;
      }
      InputStream input = response.body().byteStream();
      int length = 0;
      while (length < bytes.length) {
        int n = input.read(bytes, length, bytes.length - length);
        if (n < 0) break;
        length += n;
      }
      if (length != bytes.length || (expected < 0 && input.read() != -1)) {
        log("key invalid response");
        fail(out, 502);
      } else {
        replied = true;
        localReply(bytes, out, head, range, "application/octet-stream");
        out.flush();
        log(
            "key response "
                + (head ? "HEAD" : "GET")
                + " upstream="
                + status
                + " bytes="
                + length
                + " ms="
                + (ms() - start));
      }
    } catch (IOException e) {
      if (!this.closed) {
        log("key " + (replied ? "player disconnected " : "upstream ") + brief(e));
      }
      if (!replied) {
        fail(out, 502);
      }
    } finally {
      Arrays.fill(bytes, (byte) 0);
      fetch.close();
    }
  }

  private synchronized Item lazySegment(
      HttpUrl base, String relative, StringBuilder output, boolean front) throws IOException {
    Item item;
    if (this.routes.size() >= 12000) {
      throw new IOException("playlist too large");
    }
    String name = id++ + ".ts";
    item = new Item(base, SEG);
    item.relative = relative;
    item.front = front;
    this.routes.put(this.path + name, item);
    output.append(name).append('\n');
    return item;
  }

  private boolean retryPause(Item item, boolean required, IOException reason) {
    Download job = download.get();
    if (closed || (job != null && job.cancelled) || (!required && item != focus)) return false;
    try {
      Thread.sleep(180);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
    if (closed
        || (job != null && job.cancelled)
        || (!required && (item != focus || !canWarm(item)))) return false;
    log((reason instanceof ConnectException ? "connect" : "timeout") + " retry seq=" + item.number);
    return true;
  }

  // At most one retry under the per-item lock. A waiting GET joins the same
  // attempt. A failed retry must not turn into an immediate third direct GET.
  private Frames loadFrames(Item item, boolean retain) throws Exception {
    try {
      return loadOnce(item, retain, 0);
    } catch (SocketTimeoutException | ConnectException failure) {
      if (!retryPause(item, retain, failure)) throw failure;
      try {
        Frames value = loadOnce(item, retain, ms() + 6000);
        log("retry ready seq=" + item.number);
        return value;
      } catch (IOException e) {
        Download job = download.get();
        if (!(e instanceof NoRoom) && (job == null || !job.cancelled))
          item.failedUntil = ms() + 1500;
        throw e;
      }
    }
  }

  private Frames loadOnce(Item item, boolean retain, long deadline) throws Exception {
    int n;
    long start = ms();
    int id = jumpId;
    if (jumping())
      log(
          "jump "
              + id
              + " fetch seq="
              + item.number
              + " foreground="
              + retain
              + " elapsed="
              + (start - jumpAt));
    Cipher cipher = item.track == null ? null : mediaCipher(item, deadline);
    Fetch fetch = new Fetch();
    fetch.deadline = deadline;
    Frames frames = new Frames(item, retain);
    byte[] inputBytes = new byte[16384];
    byte[] outputBytes = cipher == null ? null : new byte[16448];
    try {
      Response response = fetch.open(item.resolve(), null);
      if (response.code() != 200) {
        log("HLS segment http=" + response.code());
        throw new IOException();
      }
      long expected = response.body().contentLength();
      int limit = SegmentStore.MAX_FILE + (cipher == null ? 0 : 16);
      if (expected > limit) throw new NoRoom();
      InputStream input = response.body().byteStream();
      if (expected > 0) {
        frames.expected = (int) Math.min(expected, SegmentStore.MAX_FILE);
        frames.reserve(frames.expected);
      }
      int total = 0;
      while (!this.closed && (n = input.read(inputBytes)) != -1) {
        int next = total + n;
        if (next > limit) {
          throw new NoRoom();
        }
        if (cipher == null) frames.append(inputBytes, n);
        else frames.append(outputBytes, cipher.update(inputBytes, 0, n, outputBytes, 0));
        total = next;
      }
      if (this.closed || total == 0 || (expected >= 0 && expected != total)) {
        throw new EOFException();
      }
      if (cipher != null) frames.append(outputBytes, cipher.doFinal(outputBytes, 0));
      if (cipher != null && !frames.isTS()) {
        log("HLS expected MPEG-TS");
        throw new IOException();
      }
      item.report(frames.probe);
      if (frames.disk != null) {
        try {
          frames.disk.finish();
        } catch (IOException failed) {
          throw new NoRoom();
        }
        log("disk ready seq=" + item.number + " bytes=" + frames.size + " ms=" + (ms() - start));
      }
      if (jumping())
        log(
            "jump "
                + jumpId
                + " loaded seq="
                + item.number
                + " ms="
                + (ms() - start)
                + " elapsed="
                + (ms() - jumpAt));
      if (item.front || item.number % 30 == 0) {
        log("TS ready seq=" + item.number + " bytes=" + frames.size + " ms=" + (ms() - start));
      }
      wipe(inputBytes);
      wipe(outputBytes);
      fetch.close();
      return frames;
    } catch (Throwable th) {
      synchronized (sessionLock) {
        item.streaming = null;
      }
      frames.clear();
      wipe(inputBytes);
      wipe(outputBytes);
      fetch.close();
      throw th;
    }
  }

  private byte[] loadList(Item item) throws IOException {
    byte[] playlistBytes;
    synchronized (item) {
      if (item.vod == null || (item.cachedAt != 0 && ms() - item.cachedAt >= 1200)) {
        Fetch fetch = new Fetch();
        long start = ms();
        try {
          Opening.ListData data = null;
          Opening candidate = opening;
          if (candidate != null && item.url.equals(root)) {
            try {
              data = candidate.consume();
            } finally {
              opening = null;
            }
          }
          if (closed) throw new IOException("closed");
          if (data == null) {
            long sent = Opening.now();
            Response response = fetch.open(item.url, null);
            if (response.code() != 200 && response.code() != 206) {
              log("upstream list " + response.code());
              throw new IOException("playlist status");
            }
            data = Opening.read(response, 0, sent, Opening.now());
          }
          playlistBytes = playlist(data, 0);
          boolean vod = data.vod;
          if (playlistBytes.length <= Opening.LIMIT) {
            item.vod = playlistBytes;
            item.cachedAt = vod ? 0L : ms();
          }
          log("list ready bytes=" + playlistBytes.length + " ms=" + (ms() - start) + " vod=" + vod);
        } finally {
          fetch.close();
        }
      } else {
        log("list hit bytes=" + item.vod.length);
        playlistBytes = item.vod;
      }
    }
    return playlistBytes;
  }

  private static final class Slice {
    final long start;
    final long end;

    Slice(long start, long end) {
      this.start = start;
      this.end = end;
    }

    long length() {
      return end - start + 1;
    }
  }

  // The native player requests both ordinary and suffix byte ranges, often
  // probing the same item multiple times. Keep disk and memory replies identical.
  private static Slice beginLocal(OutputStream out, long length, String range, String type)
      throws IOException {
    long first = 0;
    long last = length - 1;
    if (range != null) {
      Matcher matcher = RANGE.matcher(range);
      if (!matcher.matches() || range.equals("bytes=-")) {
        fail(out, 416);
        return null;
      }
      if (matcher.group(1).isEmpty()) {
        first = Math.max(0L, length - Long.parseLong(matcher.group(2)));
      } else {
        first = Long.parseLong(matcher.group(1));
        if (!matcher.group(2).isEmpty()) last = Math.min(last, Long.parseLong(matcher.group(2)));
      }
    }
    if (first > last) {
      header(out, 416, "text/plain", 0L, "bytes */" + length);
      return null;
    }
    Slice slice = new Slice(first, last);
    header(
        out,
        range == null ? 200 : 206,
        type,
        slice.length(),
        range == null ? null : "bytes " + first + "-" + last + "/" + length);
    return slice;
  }

  private static void localReply(
      byte[] bytes, OutputStream out, boolean head, String range, String type) throws IOException {
    Slice slice = beginLocal(out, bytes.length, range, type);
    if (slice != null && !head) out.write(bytes, (int) slice.start, (int) slice.length());
  }

  private static void log(String str) {
    Log.i(TAG, str);
  }

  private Cipher mediaCipher(Item item, long deadline) throws Exception {
    byte[] materialBytes = sessionMaterial(item.track, deadline);
    try {
      byte[] iv = item.track.iv;
      if (iv == null) {
        iv = new byte[16];
        long sequence = item.number;
        for (int i = 15; i >= 8; i--) {
          iv[i] = (byte) sequence;
          sequence >>>= 8;
        }
      }
      Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
      cipher.init(
          Cipher.DECRYPT_MODE, new SecretKeySpec(materialBytes, "AES"), new IvParameterSpec(iv));
      return cipher;
    } finally {
      wipe(materialBytes);
    }
  }

  private long ms() {
    return (System.nanoTime() - this.epoch) / 1000000;
  }

  private static void pipe(InputStream inputStream, OutputStream outputStream) throws IOException {
    byte[] bArr = new byte[16384];
    while (true) {
      int i = inputStream.read(bArr);
      if (i == -1) {
        return;
      } else {
        outputStream.write(bArr, 0, i);
      }
    }
  }

  // A plain cold miss still streams immediately. Keep a complete small reply
  // only if it fits the current budget, without opening another disk writer.
  private void pipeSegment(Item item, Response response, OutputStream out) throws IOException {
    long length = response.body().contentLength();
    InputStream in = response.body().byteStream();
    if (length <= 0 || length > Math.min(budget, 2 * BufferBudget.MIB) || !canWarm(item)) {
      if (item.join == null) pipe(in, out);
      else {
        SegmentProbe probe = new SegmentProbe();
        byte[] bytes = new byte[16384];
        long received = 0;
        for (int n; (n = in.read(bytes)) != -1; ) {
          out.write(bytes, 0, n);
          probe.feed(bytes, n);
          received += n;
        }
        if (length < 0 || received == length) item.report(probe);
      }
      return;
    }
    Frames copy = new Frames(item, false);
    copy.diskTried = true;
    try {
      copy.reserve(length);
      byte[] bytes = new byte[16384];
      for (int n; (n = in.read(bytes)) != -1; ) {
        out.write(bytes, 0, n);
        if (seekPending) resumeAhead(item);
        copy.append(bytes, n);
      }
      if (copy.size == length) item.report(copy.probe);
      synchronized (sessionLock) {
        if (!closed && copy.size == length && canWarm(item) && !window.containsKey(item)) {
          copy.requestedBefore = true;
          window.put(item, copy);
          copy = null;
        }
      }
    } catch (NoRoom ignored) {
      // The current block was already forwarded. Resume at the next byte.
      pipe(in, out);
    } finally {
      if (copy != null) copy.clear();
    }
  }

  // Rebase playlist references against the final response URL (after redirects).
  // One-variant masters can be flattened once; multi-variant choice stays with the player.
  private byte[] playlist(Opening.ListData data, int depth) throws IOException {
    long started = ms();
    HttpUrl base = data.url;
    String text = data.text;
    boolean byteRanges = text.contains("#EXT-X-BYTERANGE");
    data.vod = text.contains("#EXT-X-ENDLIST");
    boolean compact = data.vod && !byteRanges;
    boolean hasKey = text.contains("#EXT-X-KEY:");
    boolean hasVariants = text.contains("#EXT-X-STREAM-INF:");
    boolean playerHls =
        compact
            && "https".equals(root.scheme())
            && "https".equals(base.scheme())
            && hasKey
            && !text.contains("#EXT-X-MAP:")
            && !text.contains("#EXT-X-SESSION-KEY:")
            && !hasVariants
            && !text.contains("SAMPLE-AES")
            && !text.contains("#EXT-X-I-FRAMES-ONLY")
            && !text.contains("#EXT-X-DEFINE:")
            && (!text.contains("KEYFORMAT=")
                || !text.replace("KEYFORMAT=\"identity\"", "").contains("KEYFORMAT="));
    BufferedReader lines = new BufferedReader(new StringReader(text));
    StringBuilder out = new StringBuilder(text.length() + 128);
    Item variant = null, first = null, previous = null;
    int segments = 0, variants = 0, keyCount = 0;
    Track track = null;
    long sequence = 0;
    boolean nextVariant = false, encrypted = false;
    // Trim only simple, finite TS playlists. Keep original upstream sequence numbers
    // on Item; only the local player's rewritten view starts at zero.
    long scanStart = ms();
    AdBreaks.Durations durations = new AdBreaks.Durations();
    durations.origin = SegmentProbe.identity(base.toString()) + "/";
    AdBreaks plan =
        compact && (filterAds || (resumeMs > 0 && savedFiltered)) && (playerHls || !hasKey)
            ? AdBreaks.scan(text, durations)
            : null;
    long scanned = ms();
    BitSet ads = filterAds && plan != null ? plan.skipped : null;
    long startMs = resumeMs;
    if (compact && !hasVariants && (playerHls || !hasKey)) {
      // Keep the shared movie position across editions. Undo a previous cut list
      // only when it belongs to this media playlist, never to a backup site.
      String scope = SegmentProbe.identity(base.host() + base.encodedPath()) + "|";
      if (previousCuts == null || previousCuts.startsWith(scope))
        startMs =
            AdBreaks.remap(
                resumeMs,
                savedFiltered,
                previousCuts == null ? null : previousCuts.substring(scope.length()),
                filterAds,
                plan);
      currentCuts = scope + (ads == null ? "" : plan.timeline());
      if (startMs != resumeMs) log("timeline " + resumeMs + " -> " + startMs);
      if (ads != null) for (String cut : plan.decisions) log("ad cut " + cut);
    }
    if (compact && !text.contains("#EXT-X-STREAM-INF")) {
      mappedResume = startMs;
      filtered = filterAds;
    }
    boolean windowed =
        startMs >= 10000
            && compact
            && !text.contains("#EXT-X-STREAM-INF")
            && !text.contains("#EXT-X-MAP")
            && !text.contains("#EXT-X-START")
            && !text.contains("#EXT-X-DISCONTINUITY-SEQUENCE")
            && (playerHls || !text.contains("#EXT-X-KEY"));
    int upstreamIndex = 0, segmentMs = 0, savedDurations = 0;
    boolean skipSegment = false, boundary = false;
    if (ads != null) log("ad filter segments=" + ads.cardinality());
    double elapsed = 0;
    int firstInf = -1, cut = -1, infCount = 0, startIndex = 0;
    long offset = 0;
    String line;
    while ((line = lines.readLine()) != null) {
      line = line.trim();
      if (line.isEmpty()) continue;
      if (line.startsWith("#")) {
        if (ads != null) {
          if (line.startsWith("#EXT-X-CUE-")) continue;
          if (line.equals("#EXT-X-DISCONTINUITY")) {
            if (boundary || segments == 0) continue;
            boundary = true;
            continue;
          }
        }
        if (line.startsWith("#EXTINF:")) {
          int index = upstreamIndex++;
          skipSegment = ads != null && ads.get(index);
          if (skipSegment) continue;
          if (boundary) out.append("#EXT-X-DISCONTINUITY\n");
          segmentMs = 0;
          if (firstInf < 0) firstInf = out.length();
          if (windowed && elapsed * 1000 <= startMs) {
            cut = out.length();
            startIndex = segments;
            offset = Math.round(elapsed * 1000);
          }
          try {
            double secs = durations.get(index);
            if (secs > 0) savedDurations++;
            else {
              int comma = line.indexOf(',');
              secs = Double.parseDouble(line.substring(8, comma < 0 ? line.length() : comma));
            }
            if (secs > 0 && secs < 86400) {
              segmentMs = (int) Math.round(secs * 1000);
              elapsed += secs;
              infCount++;
            }
          } catch (NumberFormatException ignored) {
          }
        }
        if (line.startsWith("#EXT-X-STREAM-INF:")) nextVariant = true;
        if (playerHls && line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
          try {
            sequence = Long.parseLong(line.substring(line.indexOf(':') + 1).trim());
            if (sequence < 0) throw new IOException("sequence");
          } catch (NumberFormatException e) {
            throw new IOException("sequence");
          }
        }
        boolean keyTag = line.startsWith("#EXT-X-KEY:");
        if (playerHls && keyTag) {
          track = track(base, line);
          if (track != null) keyCount++;
          continue;
        }
        if (keyTag) {
          encrypted =
              (line.contains(":METHOD=AES-128,")
                      || line.contains(",METHOD=AES-128,")
                      || line.endsWith(",METHOD=AES-128"))
                  && (!line.contains("KEYFORMAT=") || line.contains("KEYFORMAT=\"identity\""));
          if (encrypted) keyCount++;
        }
        if (line.contains("URI=\"")) {
          Matcher attr = ATTR.matcher(line);
          StringBuffer rewritten = new StringBuffer();
          while (attr.find()) {
            HttpUrl resolved = base.resolve(attr.group(2));
            if (resolved == null) continue;
            boolean playlist =
                line.startsWith("#EXT-X-MEDIA:")
                    || line.startsWith("#EXT-X-I-FRAME-STREAM-INF:")
                    || resolved.encodedPath().toLowerCase(Locale.US).endsWith(".m3u8");
            int kind = keyTag && encrypted ? HLS_KEY : playlist ? PLAYLIST : AUX;
            String route = register(resolved, kind);
            if (kind == HLS_KEY) route = route.substring(route.lastIndexOf('/') + 1);
            attr.appendReplacement(
                rewritten, Matcher.quoteReplacement(attr.group(1) + route + attr.group(3)));
          }
          attr.appendTail(rewritten);
          line = rewritten.toString();
        }
        out.append(line).append('\n');
      } else if (compact
          && !nextVariant
          && (playerHls || (!line.contains(".m3u8") && !line.contains(".M3U8")))) {
        // Omit only from the local list. Upstream numbering must survive filtering.
        if (skipSegment) {
          sequence++;
          skipSegment = false;
          continue;
        }
        boundary = false;
        Item segment = lazySegment(base, line, out, !windowed && segments < 2);
        segment.vodSegment = true;
        if (filterAds && durations.observers != null) {
          segment.index = upstreamIndex - 1;
          segment.join = durations.observe(segment.index);
        }
        segment.duration = segmentMs;
        segment.encrypted = encrypted || track != null;
        segment.track = track;
        segment.number = sequence++;
        if (previous != null) previous.next = segment;
        if (segments == 0) first = segment;
        segments++;
        previous = segment;
      } else {
        HttpUrl resolved = base.resolve(line);
        if (resolved == null) throw new IOException("invalid reference");
        boolean nested =
            nextVariant || resolved.encodedPath().toLowerCase(Locale.US).endsWith(".m3u8");
        String route = register(resolved, nested ? PLAYLIST : SEG);
        Item entry = find(route.substring(prefix.length()));
        if (nested) {
          variant = entry;
          nextVariant = false;
          variants++;
          previous = null;
        } else {
          segments++;
          if (previous != null && previous != entry && !byteRanges) previous.next = entry;
          previous = entry;
        }
        out.append(route).append('\n');
      }
    }
    if (compact && variants == 0 && segments > 0 && infCount == segments) {
      durationMs = Math.round(elapsed * 1000);
      if (cut > firstInf
          && firstInf >= 0
          && startMs < durationMs - 1000
          && startMs - offset <= 10000) {
        out.delete(firstInf, cut);
        int seq = out.indexOf("#EXT-X-MEDIA-SEQUENCE:");
        if (seq >= 0 && seq < firstInf)
          out.replace(seq, out.indexOf("\n", seq), "#EXT-X-MEDIA-SEQUENCE:0");
        for (int i = 0; i < startIndex && first != null; i++) first = first.next;
        offsetMs = offset;
        log("resume offset=" + offset + " total=" + durationMs);
      }
    }
    if (first != null) {
      if (windowed) {
        first.front = true;
        if (first.next != null) first.next.front = true;
      }
      if (first.vodSegment) timeline = first;
      plan(first, true);
    }
    log(
        "playlist variants="
            + variants
            + " segments="
            + segments
            + " playerHLS="
            + playerHls
            + " AES128="
            + keyCount
            + " compact="
            + compact
            + " key="
            + hasKey);
    log(
        "list work depth="
            + depth
            + " classifyMs="
            + (scanStart - started)
            + " adScanMs="
            + (scanned - scanStart)
            + " rewriteMs="
            + (ms() - scanned)
            + " durationsReused="
            + savedDurations);
    if (depth == 0
        && variants == 1
        && segments == 0
        && variant != null
        && hasVariants
        && !text.contains("#EXT-X-MEDIA:")
        && !text.contains("#EXT-X-SESSION-")) {
      Fetch fetch = new Fetch();
      try {
        Opening.ListData child = data.child;
        if (child == null || !variant.url.equals(child.url)) {
          long sent = Opening.now();
          Response res = fetch.open(variant.url, null);
          child = res.code() == 200 ? Opening.read(res, 1, sent, Opening.now()) : null;
        }
        if (child != null) {
          byte[] result = playlist(child, 1);
          data.vod = child.vod;
          return result;
        }
      } catch (IOException e) {
        log("variant " + brief(e));
      } finally {
        fetch.close();
      }
    }
    return out.toString().getBytes("UTF-8");
  }

  private static String readLine(InputStream inputStream) throws IOException {
    StringBuilder sb = new StringBuilder();
    while (sb.length() < 4096) {
      int i = inputStream.read();
      if (i < 0) {
        throw new EOFException();
      }
      if (i == 10) {
        return sb.toString();
      }
      if (i != 13) {
        sb.append((char) i);
      }
    }
    throw new IOException("header too long");
  }

  private synchronized String register(HttpUrl url, int kind) throws IOException {
    if (url == null || !("http".equals(url.scheme()) || "https".equals(url.scheme()))) {
      throw new IOException("scheme");
    }
    String key = kind + "|" + url;
    String route = names.get(key);
    if (route != null) return prefix + route;
    if (routes.size() >= 12000) throw new IOException("playlist too large");
    String ext =
        kind == PLAYLIST
            ? ".m3u8"
            : kind == FILE ? ".mp4" : kind == SEG ? ".ts" : kind == HLS_KEY ? ".key" : ".bin";
    route = path + id++ + ext;
    names.put(key, route);
    routes.put(route, new Item(url, kind));
    return prefix + route;
  }

  private void retire(Frames frames) {
    frames.retired = true;
    if (frames.refs == 0) {
      frames.clear();
    }
  }

  private boolean servePrepared(Item item, boolean head, String range, OutputStream out)
      throws IOException {
    Frames frames;
    if (!head) requested = item.number;
    try {
      frames = acquire(item, true);
      if (frames == null) return false;
    } catch (Exception e) {
      if (download.get() != null && download.get().cancelled) return true;
      if (!closed) log("HLS input failed seq=" + item.number + " " + brief(e));
      if (item.track == null && ms() >= item.failedUntil) return false;
      if (e instanceof NoRoom && !closed) {
        // A cache limit is not a playback limit. Send a full response when a range
        // cannot be resolved without storing the complete decoded segment.
        streamUncached(item, out, head);
        return true;
      }
      fail(out, 502);
      return true;
    }
    try {
      if (!head
          && (seekPending || (item.track != null && (range == null || range.equals("bytes=0-")))))
        resumeAhead(item);
      frames.play(out, head, range);
      if (!head && jumping())
        log("jump " + jumpId + " delivered seq=" + item.number + " elapsed=" + (ms() - jumpAt));
      if (!head && (range == null || range.equals("bytes=0-"))) {
        lastResponseNs = System.nanoTime();
        served = item.number;
        tailDelivered = item.next == null;
      }
    } catch (NoRoom missing) {
      synchronized (sessionLock) {
        if (window.get(item) == frames) {
          window.remove(item);
          retire(frames);
        }
      }
      if (item.track == null) return false;
      if (!closed) streamUncached(item, out, head);
    } catch (IOException e) {
      if (!closed) log("player closed TS seq=" + item.number);
    } finally {
      synchronized (sessionLock) {
        if (--frames.refs == 0 && frames.retired) frames.clear();
      }
    }
    return true;
  }

  private void streamUncached(Item item, OutputStream out, boolean head) throws IOException {
    Fetch fetch = new Fetch();
    boolean replied = false;
    byte[] input = new byte[16384], output = new byte[16448];
    try {
      Cipher cipher = mediaCipher(item, 0);
      Response res = fetch.openSegment(item, null);
      if (res.code() != 200) throw new IOException("upstream");
      InputStream src = res.body().byteStream();
      if (download.get() != null) download.get().sending = true;
      header(out, 200, "video/mp2t", -1, null);
      replied = true;
      if (!head) {
        int n;
        while (!closed && (n = src.read(input)) != -1)
          out.write(output, 0, cipher.update(input, 0, n, output, 0));
        if (!closed) {
          out.write(output, 0, cipher.doFinal(output, 0));
          if (seekPending) resumeAhead(item);
          served = item.number;
          tailDelivered = item.next == null;
          lastResponseNs = System.nanoTime();
        }
      }
      out.flush();
    } catch (Exception failure) {
      if (!closed) log("direct stream " + brief(failure));
      if (!replied) fail(out, 502);
    } finally {
      wipe(input);
      wipe(output);
      fetch.close();
    }
  }

  private byte[] sessionMaterial(Track track, long deadline) throws IOException {
    byte[] value;
    synchronized (this.materialLock) {
      synchronized (this.sessionLock) {
        if (this.closed) {
          throw new IOException();
        }
        if (track.denied) {
          throw new IOException("access denied");
        }
        if (track == this.current && this.material != null) return this.material.clone();
      }
      Fetch fetch = new Fetch();
      fetch.deadline = deadline;
      byte[] bytes = new byte[16];
      try {
        Response response = fetch.open(track.endpoint, null, true);
        if (response.code() != 200) {
          if (response.code() == 401 || response.code() == 403) {
            track.denied = true;
          }
          log("HLS access http=" + response.code());
          throw new IOException();
        }
        InputStream input = response.body().byteStream();
        new DataInputStream(input).readFully(bytes);
        if (input.read() != -1) {
          throw new IOException("invalid HLS response");
        }
        synchronized (this.sessionLock) {
          if (this.closed) {
            throw new IOException();
          }
          wipe(this.material);
          this.current = track;
          this.material = (byte[]) bytes.clone();
        }
        log("HLS session ready");
        value = (byte[]) bytes.clone();
      } finally {
        wipe(bytes);
        fetch.close();
      }
      return value;
    }
  }

  private void shutdown() {
    this.closed = true;
    Opening pendingList = opening;
    if (pendingList != null) pendingList.cancel();
    this.ready.countDown();
    this.preload.shutdownNow();
    closeWindow();
    store.close();
    try {
      if (this.server != null) {
        this.server.close();
      }
    } catch (Exception e) {
    }
    synchronized (this.sockets) {
      Iterator<Socket> it2 = this.sockets.iterator();
      while (it2.hasNext()) {
        try {
          it2.next().close();
        } catch (Exception e2) {
        }
      }
    }
    this.workers.shutdownNow();
    synchronized (this.calls) {
      Iterator<Call> it3 = this.calls.iterator();
      while (it3.hasNext()) {
        try {
          it3.next().cancel();
        } catch (Exception e3) {
        }
      }
    }
  }

  public static void stop(MediaPlayer mediaPlayer) {
    detach(mediaPlayer);
    mediaPlayer.stop();
  }

  private static Track track(HttpUrl base, String line) throws IOException {
    byte[] ivBytes = null;
    Matcher matcher = PARAM.matcher(line.substring(line.indexOf(':') + 1));
    String format = "identity", iv = null, uri = null, method = null;
    while (matcher.find()) {
      String key = matcher.group(1);
      String value = matcher.group(2) == null ? matcher.group(3) : matcher.group(2);
      if ("METHOD".equals(key)) method = value;
      else if ("URI".equals(key)) uri = value;
      else if ("IV".equals(key)) iv = value;
      else if ("KEYFORMAT".equals(key)) format = value;
    }
    if ("NONE".equals(method)) {
      return null;
    }
    if (!"AES-128".equals(method) || !"identity".equals(format) || uri == null) {
      throw new IOException("unsupported HLS format");
    }
    HttpUrl resolved = base.resolve(uri);
    if (resolved == null || !"https".equals(resolved.scheme())) {
      throw new IOException("secure key delivery required");
    }
    if (iv != null) {
      if (!iv.matches("0[xX][0-9a-fA-F]{1,32}")) {
        throw new IOException("invalid IV");
      }
      ivBytes = new byte[16];
      for (int i = 0; i < iv.length() - 2; i++) {
        int digit = Character.digit(iv.charAt((iv.length() - 1) - i), 16);
        int offset = 15 - (i / 2);
        ivBytes[offset] = (byte) (((byte) (digit << ((i % 2) * 4))) | ivBytes[offset]);
      }
    }
    return new Track(resolved, ivBytes);
  }

  private static void wipe(byte[] bArr) {
    if (bArr != null) {
      Arrays.fill(bArr, (byte) 0);
    }
  }

  @Override
  public void run() {
    try {
      this.server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
      this.path = "/" + UUID.randomUUID().toString().replace("-", "") + "/";
      this.prefix = "http://127.0.0.1:" + this.server.getLocalPort();
      this.source =
          register(
              this.root,
              this.root.encodedPath().toLowerCase(Locale.US).endsWith(".mp4") ? FILE : PLAYLIST);
      this.ready.countDown();
      if (this.source.endsWith(".m3u8")) {
        final Item itemFind = find(this.source.substring(this.prefix.length()));
        this.workers.execute(
            new Runnable() {
              @Override
              public void run() {
                try {
                  Relay.this.loadList(itemFind);
                } catch (Exception e) {
                  if (Relay.this.closed) {
                    return;
                  }
                  Relay.log("warm list " + Relay.brief(e));
                }
              }
            });
      }
      while (true) {
        if (this.closed) {
          break;
        }
        final Socket socketAccept = this.server.accept();
        if (this.closed) {
          socketAccept.close();
          break;
        }
        this.sockets.add(socketAccept);
        try {
          this.workers.execute(
              new Runnable() {
                @Override
                public void run() {
                  try {
                    Relay.this.handle(socketAccept);
                  } catch (Exception e) {
                    if (!closed) log("socket " + brief(e));
                  } finally {
                    Relay.this.sockets.remove(socketAccept);
                    try {
                      socketAccept.close();
                    } catch (Exception e3) {
                    }
                  }
                }
              });
        } catch (RejectedExecutionException e) {
          this.sockets.remove(socketAccept);
          socketAccept.close();
        }
      }
    } catch (Exception e2) {
      if (!this.closed) {
        log("listener " + brief(e2));
      }
    } finally {
      shutdown();
    }
  }
}
