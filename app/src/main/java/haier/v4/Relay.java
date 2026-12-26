package haier.v4;

import android.content.Context;
import android.media.MediaPlayer;
import android.net.Uri;
import android.util.Log;
import haier.routes.Router;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.io.StringReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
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
 * Local media adapter for the Android 4.0 MStar system player. Recovered from
 * the Haier V4.3 relay with the V4.51 TLS client. Each player owns one loopback
 * listener and per-session caches. Detach on source replacement or stop.
 */
public final class Relay implements Runnable {
    private static final int AUX = 3;
    private static final int CAP = 4194304;
    private static final int FILE = 4;
    private static final int HLS_KEY = 5;
    private static final int PLAYLIST = 1;
    private static final int SEG = 2;
    private static final String TAG = "HaierV4";
    private volatile Ahead ahead;
    private final Context app;
    private volatile boolean closed;
    private Track current;
    private int frontSlots;
    private int id;
    private byte[] material;
    private String path;
    private volatile String prefix;
    private final HttpUrl root;
    private volatile ServerSocket server;
    private volatile String source;
    private int working;
    private static final Pattern ATTR = Pattern.compile("(\\bURI=\")([^\"]+)(\")");
    private static final Pattern RANGE = Pattern.compile("bytes=([0-9]{0,16})-([0-9]{0,16})");
    private static final Map<MediaPlayer, Relay> live = new WeakHashMap<>();
    private static final Pattern PARAM = Pattern.compile("(?:^|,)([A-Z0-9-]+)=(?:\"([^\"]*)\"|([^,]*))");
    private final ArrayList<File> temps = new ArrayList<>();
    private final long epoch = System.nanoTime();
    private final Map<String, String> headers = new HashMap<>();
    private final Set<Call> calls = Collections.synchronizedSet(new HashSet<>());
    private final Set<Socket> sockets = Collections.synchronizedSet(new HashSet<>());
    private final Map<String, Item> routes = new HashMap<>();
    private final Map<String, String> names = new HashMap<>();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(3, 3, 15, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(6));
    private final CountDownLatch ready = new CountDownLatch(1);
    private final Object sessionLock = new Object();
    private final Object materialLock = new Object();
    private final LinkedHashMap<Item, Frames> window = new LinkedHashMap<>(4, 0.75f, true);
    private final Semaphore slots = new Semaphore(2, true);
    private final ThreadPoolExecutor preload = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(2));

    private class Ahead implements Runnable {
        volatile boolean abandoned;
        final ArrayList<byte[]> chunks = new ArrayList<>();
        final Item entry;
        final Fetch fetch;
        boolean finished;
        InputStream rest;
        long size;
        volatile boolean taken;
        int total;

        Ahead(Item item) {
            this.fetch = new Fetch();
            this.entry = item;
        }

        synchronized void abandon() {
            this.abandoned = true;
            if (this.finished && this.rest != null) {
                this.fetch.close();
            } else if (this.fetch.call != null) {
                this.fetch.call.cancel();
            }
        }

        void deliver(OutputStream out, String range) throws IOException {
            try {
                boolean partial = range != null && size > 0;
                Relay.header(out, partial ? 206 : 200, "video/mp2t", size,
                        partial ? "bytes 0-" + (size - 1) + "/" + size : null);
                int remaining = total;
                for (byte[] chunk : chunks) {
                    int used = Math.min(remaining, chunk.length);
                    out.write(chunk, 0, used);
                    remaining -= used;
                }
                if (rest != null) Relay.pipe(rest, out);
            } finally {
                if (rest != null) fetch.close();
            }
        }

        synchronized boolean obtain() throws InterruptedException {
            taken = true;
            if (!finished) wait(8500L);
            if (!finished) abandon();
            return finished && total > 0 && !abandoned;
        }

        @Override
        public void run() {
            boolean complete = false;
            try {
                if (closed || abandoned) return;
                Response response = fetch.open(entry.resolve(), null);
                if (response.code() != 200) return;
                size = response.body().contentLength();
                InputStream input = response.body().byteStream();
                while (total < 1572864 && !closed && !abandoned) {
                    byte[] chunk = new byte[16384];
                    int used = 0;
                    while (used < chunk.length) {
                        int n = input.read(chunk, used, chunk.length - used);
                        if (n < 0) break;
                        used += n;
                    }
                    if (used > 0) {
                        chunks.add(chunk);
                        total += used;
                    }
                    if (used < chunk.length || total == size) {
                        size = total;
                        break;
                    }
                    if (taken) break;
                }
                if (closed || abandoned || total == 0) return;
                if (size != total) rest = input;
                complete = true;
            } catch (Exception ignored) {
                // A failed prefetch leaves the normal request path available.
            } finally {
                synchronized (this) {
                    if (!complete || abandoned || closed) {
                        rest = null;
                        total = 0;
                    }
                    if (rest == null) fetch.close();
                    finished = true;
                    notifyAll();
                }
            }
        }
    }

    private class Fetch {
        volatile Call call;
        Response res;

        private Fetch() {
        }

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

        Response open(HttpUrl url, String range, boolean requireHttps) throws IOException {
            int redirects = 0;
            while (redirects <= 6) {
                if (Relay.this.closed) {
                    throw new IOException("closed");
                }
                if (requireHttps && !"https".equals(url.scheme())) {
                    throw new IOException("HTTPS required");
                }
                Request.Builder request = new Request.Builder().url(url).header("Accept-Encoding", "identity");
                if (range != null) {
                    request.header("Range", range);
                }
                for (Map.Entry<String, String> entry : Relay.this.headers.entrySet()) {
                    String name = entry.getKey();
                    if ((Relay.this.root.host().equals(url.host()) && Relay.this.root.port() == url.port() && Relay.this.root.scheme().equals(url.scheme())) || name.equalsIgnoreCase("User-Agent") || name.equalsIgnoreCase("Referer") || name.equalsIgnoreCase("Origin") || name.equalsIgnoreCase("Accept")) {
                        try {
                            request.header(name, entry.getValue());
                        } catch (IllegalArgumentException e) {
                        }
                    }
                }
                this.call = Network.client.newCall(request.build());
                Relay.this.calls.add(this.call);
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

    private static final class Frames {
        final ArrayList<byte[]> pieces;
        int refs;
        boolean retired;
        int size;

        private Frames() {
            this.pieces = new ArrayList<>();
        }

        void append(byte[] bytes, int count) throws IOException {
            if (this.size + count > Relay.CAP) {
                throw new IOException("segment size");
            }
            int copied = 0;
            while (copied < count) {
                int offset = this.size % 16384;
                if (offset == 0) {
                    this.pieces.add(new byte[16384]);
                }
                int n = Math.min(count - copied, 16384 - offset);
                System.arraycopy(bytes, copied, this.pieces.get(this.pieces.size() - 1), offset, n);
                copied += n;
                this.size += n;
            }
        }

        void clear() {
            Iterator<byte[]> it = this.pieces.iterator();
            while (it.hasNext()) {
                Relay.wipe(it.next());
            }
            this.pieces.clear();
        }

        boolean isTS() {
            if (this.size < 564 || this.size % 188 != 0) {
                return false;
            }
            byte[] bytes = this.pieces.get(0);
            return bytes[0] == 71 && bytes[188] == 71 && bytes[376] == 71;
        }

        void play(OutputStream out, boolean head, String range) throws IOException {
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
        File cached;
        long cachedAt;
        volatile boolean encrypted;
        boolean front;
        final int kind;
        volatile Item next;
        long number;
        String relative;
        boolean scheduled;
        boolean skip;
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
            OkHttpClient.Builder timeout = new OkHttpClient.Builder().followRedirects(false).connectTimeout(6L, TimeUnit.SECONDS).readTimeout(8L, TimeUnit.SECONDS);
            Router.tune(timeout);
            client = timeout.build();
        }

        private Network() {}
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
        this.app = context;
        this.root = httpUrl;
        if (map != null) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String) || !(entry.getValue() instanceof String)) continue;
                String name = ((String) entry.getKey()).trim();
                String value = ((String) entry.getValue()).trim();
                if (name.toLowerCase(Locale.US).matches("user-agent|referer|origin|cookie|authorization|accept|accept-language|x-requested-with|x-[a-z0-9-]+")
                        && value.indexOf('\r') < 0 && value.indexOf('\n') < 0) {
                    headers.put(name, value);
                }
            }
        }
        this.workers.allowCoreThreadTimeOut(true);
    }

    // Avoid holding the session lock across a network fetch or semaphore wait.
    private Frames acquire(Item item, boolean retain) throws Exception {
        synchronized (item) {
            synchronized (sessionLock) {
                if (closed) throw new IOException("closed");
                Frames cached = window.get(item);
                if (cached != null) {
                    if (retain) cached.refs++;
                    return cached;
                }
            }
            slots.acquire();
            try {
                if (closed) throw new IOException("closed");
                Frames loaded = loadFrames(item);
                synchronized (sessionLock) {
                    if (closed) {
                        loaded.clear();
                        throw new IOException("closed");
                    }
                    while (!window.isEmpty() && (working + loaded.size > CAP || window.size() >= 3)) {
                        Iterator<Frames> it = window.values().iterator();
                        retire(it.next());
                        it.remove();
                    }
                    working += loaded.size;
                    window.put(item, loaded);
                    if (retain) loaded.refs++;
                }
                return loaded;
            } finally {
                slots.release();
            }
        }
    }

    public static void attach(MediaPlayer mediaPlayer, Context context, Uri uri, Map<String, String> map) throws IOException {
        detach(mediaPlayer);
        String address = uri.toString();
        HttpUrl httpUrl = (address.startsWith("https://") || address.startsWith("http://")) ? HttpUrl.parse(address) : null;
        if (httpUrl == null || httpUrl.host().equals("localhost") || httpUrl.host().equals("127.0.0.1") || httpUrl.host().equals("::1")) {
            mediaPlayer.setDataSource(context, uri, map);
            return;
        }
        String lowerCase = httpUrl.encodedPath().toLowerCase(Locale.US);
        if (!lowerCase.contains(".m3u8") && !lowerCase.endsWith(".m3u") && !lowerCase.endsWith(".mp4") && !address.toLowerCase(Locale.US).contains(".m3u8")) {
            mediaPlayer.setDataSource(context, uri, map);
            return;
        }
        Relay relay = new Relay(httpUrl, map, context);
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
        Ahead pending;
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
        String range = null;
        int lineNumber = 0;
        while (lineNumber < 60) {
            String line = readLine(request);
            if (line.length() == 0) {
                if (range != null && (!RANGE.matcher(range).matches() || "bytes=-".equals(range))) {
                    fail(out, 416);
                    return;
                }
                boolean startOfSegment = item.kind == SEG && !head && (range == null || range.equals("bytes=0-"));
                String name = route.substring(this.path.length());
                if (item.track != null) {
                    serveTrack(item, head, range, out);
                    return;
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
                        localReply(data, out, head, range, "application/vnd.apple.mpegurl");
                        out.flush();
                    } catch (IOException e) {
                        if (!closed) log("player closed playlist request");
                    }
                    return;
                }
                if (item.front) {
                    File front = null;
                    try {
                        front = prime(item);
                    } catch (IOException e3) {
                        log("front retry " + brief(e3));
                    }
                    if (front != null) {
                        if (!head && item.next != null && !item.next.front) {
                            prefetch(item.next);
                        }
                        try {
                            serveFront(front, out, range, head, name);
                            return;
                        } catch (IOException e4) {
                            if (this.closed) {
                                return;
                            }
                            log("player closed " + name + " retained");
                            return;
                        }
                    }
                }
                if (startOfSegment && (pending = take(item)) != null && pending.obtain()) {
                    log("cache hit " + name + " buffered=" + pending.total + " size=" + pending.size);
                    try {
                        pending.deliver(out, range);
                        out.flush();
                        return;
                    } finally {
                        prefetch(item.next);
                    }
                }
                Fetch fetch = new Fetch();
                boolean replied = false;
                try {
                    Response upstream = fetch.open(item.resolve(), range);
                    int status = upstream.code();
                    if (status != 200 && status != 206) {
                        log("upstream " + status + " " + name);
                        if (status < 400) {
                            status = 502;
                        }
                        fail(out, status);
                        return;
                    }
                    String mime = item.kind == SEG ? "video/mp2t" : item.kind == FILE ? "video/mp4" : "application/octet-stream";
                    if (item.kind == SEG) {
                        log("segment " + name + " http=" + status);
                    }
                    replied = true;
                    header(out, status, mime, upstream.body().contentLength(), upstream.header("Content-Range"));
                    if (!head) {
                        pipe(upstream.body().byteStream(), out);
                    }
                    out.flush();
                    if (startOfSegment) prefetch(item.next);
                    return;
                } catch (Exception e5) {
                    if (!this.closed) {
                        log((replied ? "transfer " : "upstream ") + name + " " + brief(e5) + (e5.getCause() == null ? "" : " cause=" + brief(e5.getCause())));
                    }
                    if (!replied) {
                        fail(out, 502);
                    }
                    return;
                } finally {
                    fetch.close();
                }
            }
            String parsedRange = line.regionMatches(true, 0, "Range:", 0, 6) ? line.substring(6).trim() : range;
            lineNumber++;
            range = parsedRange;
        }
        fail(out, 400);
    }

    private static void header(OutputStream out, int status, String type, long length, String range) throws IOException {
        String reason = status == 200 ? "OK" : status == 206 ? "Partial Content" :
                status == 416 ? "Range Not Satisfiable" : status == 404 ? "Not Found" : "Error";
        String text = "HTTP/1.1 " + status + " " + reason + "\r\nConnection: close\r\nContent-Type: "
                + type + "\r\nAccept-Ranges: bytes\r\nCache-Control: no-store\r\n";
        if (length >= 0) {
            text = text + "Content-Length: " + length + "\r\n";
        }
        if (range != null) {
            text = text + "Content-Range: " + range + "\r\n";
        }
        out.write((text + "\r\n").getBytes("US-ASCII"));
    }

    private void keyReply(Item item, OutputStream out, boolean head, String range) throws IOException {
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
                log("key response " + (head ? "HEAD" : "GET") + " upstream=" + status + " bytes=" + length + " ms=" + (ms() - start));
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

    private synchronized Item lazySegment(HttpUrl base, String relative, StringBuilder output, boolean front) throws IOException {
        Item item;
        if (this.routes.size() >= 12000) {
            throw new IOException("playlist too large");
        }
        String name = id++ + ".ts";
        item = new Item(base, SEG);
        item.relative = relative;
        if (front && this.frontSlots < 2) {
            item.front = true;
            this.frontSlots++;
        }
        this.routes.put(this.path + name, item);
        output.append(name).append('\n');
        return item;
    }

    private Frames loadFrames(Item item) throws Exception {
        int n;
        long start = ms();
        Cipher cipher = mediaCipher(item);
        Fetch fetch = new Fetch();
        Frames frames = new Frames();
        byte[] inputBytes = new byte[16384];
        byte[] outputBytes = new byte[16448];
        try {
            Response response = fetch.open(item.resolve(), null);
            if (response.code() != 200) {
                log("HLS segment http=" + response.code());
                throw new IOException();
            }
            long expected = response.body().contentLength();
            if (expected > 4194320) {
                log("HLS segment exceeds 4 MiB");
                throw new IOException();
            }
            InputStream input = response.body().byteStream();
            int total = 0;
            while (!this.closed && (n = input.read(inputBytes)) != -1) {
                int next = total + n;
                if (next > 4194320) {
                    throw new IOException();
                }
                frames.append(outputBytes, cipher.update(inputBytes, 0, n, outputBytes, 0));
                total = next;
            }
            if (this.closed || total == 0 || (expected >= 0 && expected != total)) {
                throw new EOFException();
            }
            frames.append(outputBytes, cipher.doFinal(outputBytes, 0));
            if (!frames.isTS()) {
                log("HLS expected MPEG-TS");
                throw new IOException();
            }
            if (item.front || item.number % 30 == 0) {
                log("TS ready seq=" + item.number + " bytes=" + frames.size + " ms=" + (ms() - start));
            }
            wipe(inputBytes);
            wipe(outputBytes);
            fetch.close();
            return frames;
        } catch (Throwable th) {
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
                    Response response = fetch.open(item.url, null);
                    if (response.code() != 200 && response.code() != 206) {
                        log("upstream list " + response.code());
                        throw new IOException("playlist status");
                    }
                    playlistBytes = playlist(response, 0);
                    boolean vod = new String(playlistBytes, "UTF-8").contains("#EXT-X-ENDLIST");
                    if (playlistBytes.length <= 786432) {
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
        long length() { return end - start + 1; }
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
        header(out, range == null ? 200 : 206, type, slice.length(),
                range == null ? null : "bytes " + first + "-" + last + "/" + length);
        return slice;
    }

    private static void localReply(byte[] bytes, OutputStream out, boolean head,
                                   String range, String type) throws IOException {
        Slice slice = beginLocal(out, bytes.length, range, type);
        if (slice != null && !head) out.write(bytes, (int) slice.start, (int) slice.length());
    }

    private static void log(String str) {
        Log.i(TAG, str);
    }

    private Cipher mediaCipher(Item item) throws Exception {
        byte[] materialBytes = sessionMaterial(item.track);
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
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(materialBytes, "AES"), new IvParameterSpec(iv));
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

    // Rebase playlist references against the final response URL (after redirects).
    // One-variant masters can be flattened once; multi-variant choice stays with the player.
    private byte[] playlist(Response response, int depth) throws IOException {
        InputStream input = response.body().byteStream();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(4096);
        byte[] buf = new byte[4096];
        int count;
        while ((count = input.read(buf)) != -1) {
            if (bytes.size() + count > 786432) throw new IOException("list limit");
            bytes.write(buf, 0, count);
        }
        HttpUrl base = response.request().url();
        String text = bytes.toString("UTF-8").replace("\ufeff", "").trim();
        if (!text.startsWith("#EXTM3U")) throw new IOException("not HLS");
        boolean byteRanges = text.contains("#EXT-X-BYTERANGE");
        boolean compact = text.contains("#EXT-X-ENDLIST") && !byteRanges;
        boolean playerHls = compact && "https".equals(root.scheme()) && "https".equals(base.scheme())
                && text.contains("#EXT-X-KEY:") && !text.contains("#EXT-X-MAP:")
                && !text.contains("#EXT-X-SESSION-KEY:") && !text.contains("#EXT-X-STREAM-INF:")
                && !text.contains("SAMPLE-AES") && !text.contains("#EXT-X-I-FRAMES-ONLY")
                && !text.contains("#EXT-X-DEFINE:")
                && !text.replace("KEYFORMAT=\"identity\"", "").contains("KEYFORMAT=");
        BufferedReader lines = new BufferedReader(new StringReader(text));
        StringBuilder out = new StringBuilder(text.length() + 128);
        Item variant = null, first = null, previous = null;
        int segments = 0, variants = 0, keyCount = 0;
        Track track = null;
        long sequence = 0;
        boolean nextVariant = false, encrypted = false;
        String line;
        while ((line = lines.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#")) {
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
                    encrypted = (line.contains(":METHOD=AES-128,") || line.contains(",METHOD=AES-128,")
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
                        boolean playlist = line.startsWith("#EXT-X-MEDIA:")
                                || line.startsWith("#EXT-X-I-FRAME-STREAM-INF:")
                                || resolved.encodedPath().toLowerCase(Locale.US).endsWith(".m3u8");
                        int kind = keyTag && encrypted ? HLS_KEY : playlist ? PLAYLIST : AUX;
                        String route = register(resolved, kind);
                        if (kind == HLS_KEY) route = route.substring(route.lastIndexOf('/') + 1);
                        attr.appendReplacement(rewritten, Matcher.quoteReplacement(attr.group(1) + route + attr.group(3)));
                    }
                    attr.appendTail(rewritten);
                    line = rewritten.toString();
                }
                out.append(line).append('\n');
            } else if (compact && !nextVariant
                    && (playerHls || (!line.contains(".m3u8") && !line.contains(".M3U8")))) {
                Item segment = lazySegment(base, line, out, segments < 2);
                segment.encrypted = encrypted || track != null;
                segment.track = track;
                segment.number = sequence++;
                if (previous != null) previous.next = segment;
                if (segments == 0) first = segment;
                if (segments == 1) stage(first);
                segments++;
                previous = segment;
            } else {
                HttpUrl resolved = base.resolve(line);
                if (resolved == null) throw new IOException("invalid reference");
                boolean nested = nextVariant || resolved.encodedPath().toLowerCase(Locale.US).endsWith(".m3u8");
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
        if (first != null) {
            if (segments == 1) stage(first);
            else if (first.next != null) stage(first.next);
        }
        log("playlist variants=" + variants + " segments=" + segments + " playerHLS=" + playerHls
                + " AES128=" + keyCount + " compact=" + compact + " key=" + text.contains("#EXT-X-KEY:"));
        if (depth == 0 && variants == 1 && segments == 0 && variant != null
                && text.contains("#EXT-X-STREAM-INF:") && !text.contains("#EXT-X-MEDIA:")
                && !text.contains("#EXT-X-SESSION-")) {
            Fetch fetch = new Fetch();
            try {
                Response child = fetch.open(variant.url, null);
                if (child.code() == 200) return playlist(child, 1);
            } catch (IOException e) {
                log("variant " + brief(e));
            } finally {
                fetch.close();
            }
        }
        return out.toString().getBytes("UTF-8");
    }

    private synchronized void prefetch(Item item) {
        if (!this.closed && item != null && !item.front && this.ahead == null) {
            if (item.track != null) {
                warmTrack(item);
            } else {
                Ahead ahead = new Ahead(item);
                this.ahead = ahead;
                Thread thread = new Thread(ahead, "V4-prefetch");
                thread.setPriority(4);
                thread.start();
            }
        }
    }

    // Only the first two small segments of each session can occupy disk cache.
    private File prime(Item item) throws IOException {
        synchronized (item) {
            if (item.track != null || closed || item.skip) return null;
            if (item.cached != null && item.cached.isFile()) return item.cached;
            long started = ms();
            Fetch fetch = new Fetch();
            File candidate = null;
            try {
                Response response = fetch.open(item.resolve(), null);
                long expected = response.body().contentLength();
                File cacheDir = app.getCacheDir();
                if (response.code() != 200 || expected > CAP || cacheDir == null
                        || cacheDir.getUsableSpace() < 12582912L) {
                    item.skip = true;
                    return null;
                }
                candidate = File.createTempFile("tv43-", ".ts", cacheDir);
                FileOutputStream file = new FileOutputStream(candidate);
                int total = 0;
                try {
                    byte[] buf = new byte[16384];
                    InputStream input = response.body().byteStream();
                    int n;
                    while (!closed && (n = input.read(buf)) != -1) {
                        if (total + n > CAP) {
                            item.skip = true;
                            return null;
                        }
                        file.write(buf, 0, n);
                        total += n;
                    }
                } finally {
                    file.close();
                }
                if (closed || total == 0 || (expected >= 0 && expected != total)) {
                    throw new IOException("incomplete");
                }
                synchronized (temps) {
                    if (closed) return null;
                    temps.add(candidate);
                    item.cached = candidate;
                    log("front ready bytes=" + total + " ms=" + (ms() - started));
                    return candidate;
                }
            } finally {
                if (candidate != null && candidate != item.cached) candidate.delete();
                fetch.close();
            }
        }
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
        String ext = kind == PLAYLIST ? ".m3u8" : kind == FILE ? ".mp4" :
                kind == SEG ? ".ts" : kind == HLS_KEY ? ".key" : ".bin";
        route = path + id++ + ext;
        names.put(key, route);
        routes.put(route, new Item(url, kind));
        return prefix + route;
    }

    private void retire(Frames frames) {
        this.working -= frames.size;
        frames.retired = true;
        if (frames.refs == 0) {
            frames.clear();
        }
    }

    private void serveFront(File file, OutputStream out, String range, boolean head, String name)
            throws IOException {
        RandomAccessFile input = new RandomAccessFile(file, "r");
        try {
            long length = input.length();
            Slice slice = beginLocal(out, length, range, "video/mp2t");
            if (slice == null) return;
            log("local " + name + " " + slice.start + "-" + slice.end + "/" + length + (head ? " HEAD" : ""));
            if (!head) {
                input.seek(slice.start);
                long remaining = slice.length();
                byte[] buf = new byte[16384];
                while (remaining > 0) {
                    int n = input.read(buf, 0, (int) Math.min(remaining, buf.length));
                    if (n < 0) throw new EOFException();
                    out.write(buf, 0, n);
                    remaining -= n;
                }
            }
            out.flush();
        } finally {
            input.close();
        }
    }

    private void serveTrack(Item item, boolean head, String range, OutputStream out) throws IOException {
        Frames frames;
        try {
            frames = acquire(item, true);
        } catch (Exception e) {
            if (!closed) log("HLS input failed " + brief(e));
            fail(out, 502);
            return;
        }
        try {
            if (!head) warmTrack(item.next);
            frames.play(out, head, range);
        } catch (IOException e) {
            if (!closed && item.front) log("player probe ended, retaining TS");
        } finally {
            synchronized (sessionLock) {
                if (--frames.refs == 0 && frames.retired) frames.clear();
            }
        }
    }

    private byte[] sessionMaterial(Track track) throws IOException {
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
        this.ready.countDown();
        this.preload.shutdownNow();
        Ahead pending = this.ahead;
        if (pending != null) pending.abandon();
        closeWindow();
        synchronized (this.temps) {
            Iterator<File> it = this.temps.iterator();
            while (it.hasNext()) {
                it.next().delete();
            }
            this.temps.clear();
        }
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

    private void stage(final Item item) {
        if (this.closed || !item.front) {
            return;
        }
        if (item.track != null) {
            warmTrack(item);
        } else {
            try {
                this.workers.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Relay.this.prime(item);
                        } catch (Exception e) {
                            if (Relay.this.closed) {
                                return;
                            }
                            Relay.log("warm segment " + Relay.brief(e));
                        }
                    }
                });
            } catch (RejectedExecutionException e) {
            }
        }
    }

    public static void stop(MediaPlayer mediaPlayer) {
        detach(mediaPlayer);
        mediaPlayer.stop();
    }

    private synchronized Ahead take(Item item) {
        Ahead pending = ahead;
        ahead = null;
        if (pending == null || pending.entry == item) return pending;
        pending.abandon();
        return null;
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

    private void warmTrack(final Item item) {
        if (item == null || item.track == null || closed) return;
        synchronized (sessionLock) {
            if (item.scheduled || window.containsKey(item)) return;
            item.scheduled = true;
            try {
                preload.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            acquire(item, false);
                        } catch (Exception e) {
                            if (!closed) log("HLS preload " + brief(e));
                        } finally {
                            synchronized (sessionLock) {
                                item.scheduled = false;
                            }
                        }
                    }
                });
            } catch (RejectedExecutionException ignored) {
                item.scheduled = false;
            }
        }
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
            this.source = register(this.root, this.root.encodedPath().toLowerCase(Locale.US).endsWith(".mp4") ? FILE : PLAYLIST);
            this.ready.countDown();
            if (this.source.endsWith(".m3u8")) {
                final Item itemFind = find(this.source.substring(this.prefix.length()));
                this.workers.execute(new Runnable() {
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
                    this.workers.execute(new Runnable() {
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
