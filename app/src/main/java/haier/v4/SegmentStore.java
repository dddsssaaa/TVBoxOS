package haier.v4;

import android.util.Log;
import java.io.*;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Private, short-lived files. One writer and one quota across overlapping player sessions. */
public final class SegmentStore {
  static final int MAX_FILE = 16 * BufferBudget.MIB, MAX_TOTAL = 48 * BufferBudget.MIB;
  static final long FLOOR = 300L * BufferBudget.MIB;
  private static final Semaphore WRITER = new Semaphore(1, true);
  private static final Set<Entry> live = new HashSet<>();
  private static long reserved;
  private final File dir;
  private boolean closed;

  SegmentStore(File dir) {
    this.dir = dir;
  }

  private static boolean ours(File f) {
    String name = f.getName();
    return (name.startsWith("tv43-") || name.startsWith("tv55-"))
        && name.matches("tv(43|55)--?[0-9]+[.]ts")
        && f.isFile();
  }

  // Called before the first player can be created. Never traverse the cache tree.
  public static void cleanup(File dir) {
    if (dir == null) return;
    synchronized (live) {
      File[] files = dir.listFiles();
      if (files == null) return;
      int deleted = 0, failures = 0;
      for (File file : files) {
        if (!ours(file)) continue;
        boolean held = false;
        for (Entry e : live)
          if (e.file.equals(file)) {
            held = true;
            break;
          }
        if (!held) {
          if (file.delete()) deleted++;
          else failures++;
        }
      }
      Log.i("HaierV4", "disk cleanup removed=" + deleted + " failed=" + failures);
    }
  }

  static boolean fits(long available, long used, long bytes) {
    return bytes > 0
        && bytes <= MAX_FILE
        && used <= MAX_TOTAL - bytes
        && available >= FLOOR + bytes;
  }

  boolean low() {
    return dir == null || dir.getUsableSpace() <= FLOOR;
  }

  Entry open(long length, boolean demand) throws IOException {
    if (dir == null || length > MAX_FILE) return null;
    // Unknown lengths can grow up to the full per-file limit.
    int charge = length > 0 ? (int) length : MAX_FILE;
    try {
      if (!WRITER.tryAcquire(demand ? 160 : 0, TimeUnit.MILLISECONDS)) return null;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException();
    }
    boolean acquired = false;
    try {
      synchronized (live) {
        if (closed || !fits(dir.getUsableSpace(), reserved, charge)) return null;
        File f = File.createTempFile("tv55-", ".ts", dir);
        try {
          Entry e = new Entry(f, charge);
          live.add(e);
          reserved += charge;
          acquired = true;
          return e;
        } finally {
          if (!acquired) f.delete();
        }
      }
    } finally {
      if (!acquired) WRITER.release();
    }
  }

  void close() {
    synchronized (live) {
      if (closed) return;
      closed = true;
      int n = 0;
      for (Entry e : new ArrayList<Entry>(live))
        if (e.owner == this) {
          e.unlink();
          n++;
        }
      Log.i("HaierV4", "disk close detached=" + n + " remainingKiB=" + reserved / 1024);
    }
  }

  final class Entry {
    private final SegmentStore owner = SegmentStore.this;
    private final File file;
    private volatile FileOutputStream writer;
    private int charge;
    private volatile boolean removed;
    private volatile int size;
    private int checkAt;

    Entry(File path, int charge) throws IOException {
      file = path;
      this.charge = charge;
      writer = new FileOutputStream(path);
    }

    void append(byte[] bytes, int count) throws IOException {
      if (removed || count < 0 || count > charge - size) throw new IOException("disk limit");
      if (size + count > checkAt) {
        checkAt = Math.min(size + 262144, charge);
        if (dir.getUsableSpace() < FLOOR + checkAt - size) throw new IOException("disk reserve");
      }
      writer.write(bytes, 0, count);
      size += count;
      synchronized (this) {
        notifyAll();
      }
    }

    void finish() throws IOException {
      if (writer == null) return;
      try {
        writer.close();
      } finally {
        writer = null;
        synchronized (live) {
          if (!removed) {
            reserved -= charge - size;
            charge = size;
          }
        }
        WRITER.release();
        synchronized (this) {
          notifyAll();
        }
      }
    }

    RandomAccessFile reader() throws IOException {
      return new RandomAccessFile(file, "r");
    }

    // A plain segment of known length can be read while the single writer fills it.
    synchronized int available(long pos, int count) throws IOException {
      while (!removed && size <= pos && writer != null) {
        try {
          wait();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new InterruptedIOException();
        }
      }
      if (removed || size <= pos) throw new EOFException();
      return (int) Math.min(count, size - pos);
    }

    private void unlink() {
      synchronized (live) {
        if (removed) return;
        if (file.exists() && !file.delete()) {
          Log.i("HaierV4", "disk delete failed");
          return;
        }
        removed = true;
        reserved -= charge;
        live.remove(this);
      }
      synchronized (this) {
        notifyAll();
      }
    }

    void discard() {
      try {
        finish();
      } catch (IOException ignored) {
      }
      unlink();
    }
  }
}
