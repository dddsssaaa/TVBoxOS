package android.app;

public class ActivityManager {
  public volatile boolean low;
  public volatile long available = 64L << 20;

  public static class MemoryInfo {
    public boolean lowMemory;
    public long availMem, threshold;
  }

  public void getMemoryInfo(MemoryInfo info) {
    info.lowMemory = low;
    info.availMem = available;
    info.threshold = 8L << 20;
  }
}
