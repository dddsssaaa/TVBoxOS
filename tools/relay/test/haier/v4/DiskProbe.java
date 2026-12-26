package haier.v4;

import java.io.*;

public final class DiskProbe {
  static void require(boolean ok) {
    if (!ok) throw new AssertionError("disk invariant");
  }

  public static void exercise(File dir) throws Exception {
    final int M = BufferBudget.MIB;
    require(!SegmentStore.fits(300L * M, 0, 1));
    require(SegmentStore.fits(308L * M, 40L * M, 8L * M));
    require(!SegmentStore.fits(308L * M - 1, 0, 8L * M));
    require(!SegmentStore.fits(500L * M, 41L * M, 8L * M));
    require(!SegmentStore.fits(500L * M, 0, 16L * M + 1));
    File keep = File.createTempFile("other-", ".ts", dir);
    File old = File.createTempFile("tv43-", ".ts", dir);
    File abandoned = File.createTempFile("tv55-", ".ts", dir);
    SegmentStore s = new SegmentStore(dir), second = new SegmentStore(dir);
    byte[] block = new byte[16384];
    try {
      SegmentStore.Entry entry = s.open(16 * M, false);
      require(entry != null && second.open(8 * M, false) == null);
      SegmentStore.cleanup(dir);
      require(keep.exists() && !old.exists() && !abandoned.exists());
      for (int i = 0; i < 3; i++) {
        if (i > 0) entry = s.open(16 * M, false);
        require(entry != null);
        for (int n = 0; n < 1024; n++) entry.append(block, block.length);
        try {
          entry.append(block, 1);
          throw new AssertionError("overflow");
        } catch (IOException expected) {
        }
        entry.finish();
      }
      require(second.open(1, false) == null);
      s.close();
      require(dir.list().length == 1);
      SegmentStore.Entry unfinished = second.open(-1, false);
      require(unfinished != null);
      unfinished.append(block, block.length);
      second.close();
      require(dir.list().length == 1);
      try {
        unfinished.append(block, 1);
        throw new AssertionError("late write");
      } catch (IOException expected) {
      }
      unfinished.discard();
    } finally {
      s.close();
      second.close();
      keep.delete();
      old.delete();
      abandoned.delete();
    }
    SegmentStore retry = new SegmentStore(dir);
    SegmentStore.Entry after = retry.open(16384, false);
    require(after != null);
    after.discard();
    retry.close();
  }
}
