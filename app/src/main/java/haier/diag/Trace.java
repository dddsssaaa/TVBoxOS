package haier.diag;

import java.io.*;
import java.net.*;
import java.util.concurrent.*;

public final class Trace implements Thread.UncaughtExceptionHandler {
  private static final long start = System.nanoTime();
  private static final ThreadPoolExecutor queue =
      new ThreadPoolExecutor(
          0,
          1,
          15,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<Runnable>(40),
          new ThreadPoolExecutor.DiscardPolicy());
  private final Thread.UncaughtExceptionHandler previous;

  private Trace(Thread.UncaughtExceptionHandler h) {
    previous = h;
  }

  private static boolean active() {
    long now = System.currentTimeMillis();
    return now >= Session.BEGIN && now < Session.END;
  }

  private static volatile boolean local;

  public static void install(android.content.Context context) {
    local = true;
    Session.load(context);
    try {
      if (!active()) return;
      Thread.UncaughtExceptionHandler h = Thread.getDefaultUncaughtExceptionHandler();
      if (h != null && !(h instanceof Trace))
        Thread.setDefaultUncaughtExceptionHandler(new Trace(h));
      send(Session.VERSION + " app");
    } catch (Throwable ignored) {
    }
  }

  public static void home() {
    send("home");
  }

  public static void route(String event) {
    send("route " + event);
  }

  public static void detail() {
    send("detail");
  }

  public static void play() {
    send("play");
  }

  public static void source() {
    send("system.source");
  }

  public static void prepare() {
    send("prepare");
  }

  public static void prepared() {
    send("prepared");
  }

  public static void started() {
    send("start.returned");
  }

  public static void compat() {
    send("legacy.track.skip");
  }

  public static void complete() {
    send("completed");
  }

  public static void error(int a, int b) {
    send("error " + a + " " + b);
  }

  public static void info(int a, int b) {
    send("info " + a + " " + b);
  }

  public static void size(int a, int b) {
    send("video.size " + a + "x" + b);
  }

  public static void textureReady(int a, int b) {
    send("texture.created " + a + "x" + b);
  }

  public static void textureResize(int a, int b) {
    send("texture.resized " + a + "x" + b);
  }

  public static void surfaceResize(int a, int b) {
    send("surface.changed " + a + "x" + b);
  }

  public static void displayBound() {
    send("display.bound");
  }

  public static void toggle(boolean full) {
    send(full ? "layout.full" : "layout.preview");
  }

  public static void state(int a) {
    send("state " + a);
  }

  public static void failed() {
    send("player.exception");
  }

  private static void send(String name) {
    if (local) android.util.Log.i("HaierTrace", name);
    try {
      if (active()) queue.execute(new Post(name));
    } catch (Throwable ignored) {
    }
  }

  private static class Post implements Runnable {
    final String msg;

    Post(String text) {
      msg = "t=" + ((System.nanoTime() - start) / 1000000L) + " " + text;
    }

    public void run() {
      HttpURLConnection c = null;
      try {
        if (!active()) return;
        c = (HttpURLConnection) new URL(Session.URL).openConnection(Proxy.NO_PROXY);
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(550);
        c.setReadTimeout(600);
        c.setUseCaches(false);
        c.setDoOutput(true);
        c.setRequestMethod("POST");
        c.setRequestProperty("X-Session", Session.TOKEN);
        c.setRequestProperty("Connection", "close");
        c.setRequestProperty("Content-Type", "text/plain");
        byte[] b = msg.getBytes("US-ASCII");
        c.setFixedLengthStreamingMode(b.length);
        OutputStream out = c.getOutputStream();
        out.write(b);
        out.close();
        c.getResponseCode();
      } catch (Throwable ignored) {
      } finally {
        if (c != null) c.disconnect();
      }
    }
  }

  public void uncaughtException(Thread thread, Throwable error) {
    try {
      if (active()) {
        StringBuilder b = new StringBuilder("CRASH");
        Throwable t = error;
        for (int i = 0; i < 4 && t != null; i++, t = t.getCause()) {
          b.append(" cause=").append(t.getClass().getName());
          StackTraceElement[] frames = t.getStackTrace();
          for (int j = 0; j < frames.length && j < 12 && b.length() < 3500; j++) {
            StackTraceElement f = frames[j];
            b.append(" at ")
                .append(f.getClassName())
                .append('.')
                .append(f.getMethodName())
                .append(':')
                .append(f.getLineNumber());
          }
        }
        String trace = b.toString().replaceAll("[^a-zA-Z0-9_.$ :=-]", "_");
        Thread crash =
            new Thread(new Post(trace.substring(0, Math.min(3800, trace.length()))), "TV-Diag");
        crash.start();
        crash.join(1250);
      }
    } catch (Throwable ignored) {
    } finally {
      previous.uncaughtException(thread, error);
    }
  }
}
