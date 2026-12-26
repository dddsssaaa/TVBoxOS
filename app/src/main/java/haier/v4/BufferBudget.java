package haier.v4;

import android.app.ActivityManager;
import android.content.Context;

/** Always leave room for the decoder, UI and transient allocations. */
final class BufferBudget {
  static final int MIB = 1024 * 1024;
  static final int MAX = 4 * MIB;
  private final ActivityManager manager;
  private final ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();

  BufferBudget(Context context) {
    manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
  }

  static long heapRoom() {
    Runtime vm = Runtime.getRuntime();
    return vm.maxMemory() - (vm.totalMemory() - vm.freeMemory());
  }

  static int limit(boolean low, long aboveThreshold, long heapRoom) {
    if (low || aboveThreshold < 7L * MIB || heapRoom < 9L * MIB) return 0;
    if (aboveThreshold < 12L * MIB || heapRoom < 12L * MIB) return MIB;
    if (aboveThreshold < 20L * MIB || heapRoom < 16L * MIB) return 5 * MIB / 2;
    return MAX;
  }

  static int ahead(int bytes) {
    return bytes >= MAX ? 3 : bytes >= 2 * MIB ? 2 : bytes > 0 ? 1 : 0;
  }

  synchronized int sample() {
    if (manager == null) return 0;
    try {
      manager.getMemoryInfo(info);
      return limit(info.lowMemory, info.availMem - info.threshold, heapRoom());
    } catch (RuntimeException unavailable) {
      return 0;
    }
  }
}
