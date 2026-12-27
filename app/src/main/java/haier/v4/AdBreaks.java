package haier.v4;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Classify complete VOD blocks, never individual short segments or arbitrary URLs. */
final class AdBreaks {
  private static final Pattern AD_PATH =
      Pattern.compile("(^|[/.\\-_])(ads?|adverts?|advertising|commercials?|guanggao)([/.\\-_]|$)");
  private static final int MAX_BLOCKS = 192;
  private static final int MAX_BREAK_MS = 120000;

  // A decimal EXTINF is evidence of cadence, not a decoder frame-rate report.
  // Reject ambiguous integer durations and rounded, low precision lists.
  private static final double[] RATES = {24, 25, 30, 24000.0 / 1001, 30000.0 / 1001, 50, 60};

  private static final class Profile {
    final int[] matches = new int[RATES.length];
    int common, peak;
    int ticks;

    void add(double seconds) {
      for (int i = 0; i < RATES.length; i++) {
        double frames = seconds * RATES[i];
        if (Math.abs(frames - Math.round(frames)) < 0.001) matches[i]++;
      }
      int t = (int) Math.round(seconds * 1000);
      if (peak == 0) common = t;
      peak += common == t ? 1 : -1;
      ticks++;
    }

    int rate() {
      for (int i = 0; i < matches.length; i++) {
        if (matches[i] * 100 < 98 * ticks) continue;
        boolean distinct = true;
        for (int j = 0; j < matches.length; j++) {
          if (i == j || RATES[j] == 2 * RATES[i]) continue;
          if (matches[j] > ticks - 3) distinct = false;
        }
        if (distinct) return i;
      }
      return -1;
    }

    boolean follows(int rate) {
      return rate >= 0 && matches[rate] * 100 >= 98 * ticks;
    }

    boolean differsFrom(int rate) {
      return matches[rate] <= ticks - 3;
    }

    boolean differs(int rate) {
      return rate >= 0 && ticks - matches[rate] >= 3 && matches[rate] * 3 <= ticks;
    }
  }

  private static int rateOfInsert(Block left, Block b, Block right, int base) {
    if (!left.profile.follows(base) || !right.profile.follows(base) || !b.profile.differs(base))
      return -1;
    for (int k = 0; k < RATES.length; k++)
      if (b.profile.matches[k] == b.count
          && left.profile.differsFrom(k)
          && right.profile.differsFrom(k)) return k;
    return -1;
  }

  private static boolean inside(Block left, Block b, Block right) {
    return !b.cue
        && !left.cue
        && !right.cue
        && b.count >= 2
        && b.count <= 32
        && b.millis >= 3000
        && b.millis <= 90000
        && !b.mixed
        && b.signature != null
        && left.millis >= 90000
        && right.millis >= 90000
        && left.count >= 20
        && right.count >= 20
        && !left.mixed
        && !right.mixed
        && left.directory.equals(right.directory);
  }

  // All entries in a running playlist are immutable. A weak candidate can gain
  // evidence from normal TS prefetch for the next load of this exact list.
  private static void classify(ArrayList<Block> blocks, Block main, Durations cache, String text) {
    int base = main.profile.rate();
    Map<String, Integer> patterns = new HashMap<>();
    int[] changes = new int[RATES.length];
    for (int i = 1; i + 1 < blocks.size(); i++) {
      Block l = blocks.get(i - 1), b = blocks.get(i), r = blocks.get(i + 1);
      if (!inside(l, b, r)) continue;
      b.candidate = true;
      b.alternate = rateOfInsert(l, b, r, base);
      if (b.alternate >= 0) changes[b.alternate]++;
      String key = b.lengths.toString();
      Integer n = patterns.get(key);
      patterns.put(key, n == null ? 1 : n + 1);
    }
    if (cache != null) cache.observers = new HashMap<>();
    String identity = null;
    for (int i = 1; i + 1 < blocks.size(); i++) {
      Block l = blocks.get(i - 1), b = blocks.get(i), r = blocks.get(i + 1);
      if (!b.candidate) continue;
      if (identity == null)
        identity = (cache == null ? "" : cache.origin) + SegmentProbe.identity(text);
      String key = identity + "/" + b.start;
      int proof = SegmentProbe.evidence(key);
      int score = 20 + 20; // isolated by two boundaries, with matching long flanks
      boolean corroborated = b.alternate >= 0 && changes[b.alternate] >= 2;
      if (b.alternate >= 0) score += 25;
      if (corroborated) score += 10;
      if (patterns.get(b.lengths.toString()) >= 2) score += 15;
      if (!b.directory.equals(l.directory)) score += 10;
      if (l.profile.peak > 0
          && r.profile.peak > 0
          && l.profile.common == r.profile.common
          && b.profile.common != l.profile.common) score += 5;
      if (proof > 0) score += proof;
      // A lone cadence change can be a flashback. Require independent corroboration.
      b.score = score;
      b.inferred = proof >= 0 && score >= 75 && (proof >= 30 || corroborated);
      if (cache != null) {
        SegmentProbe.Join join = new SegmentProbe.Join(key, b.start, l.lastMs);
        cache.observers.put(b.start - 1, join);
        cache.observers.put(b.start, join);
        cache.observers.put(r.start, join);
      }
    }
  }

  final ArrayList<String> decisions = new ArrayList<>();
  private final ArrayList<int[]> legacy = new ArrayList<>();

  String timeline() {
    StringBuilder s = new StringBuilder();
    for (int[] c : cuts) s.append(c[0]).append(':').append(c[1]).append(',');
    return s.toString();
  }

  // Old checkpoints only stored a boolean. Reconstruct the old selection before
  // converting a saved position to the new selection, including on filter toggles.
  static long remap(long pos, boolean saved, String previous, boolean enabled, AdBreaks plan) {
    if (pos <= 0) return pos;
    if (plan == null && previous == null) return pos;
    String next = enabled && plan != null ? plan.timeline() : "";
    if (saved && next.equals(previous)) return pos;
    if (saved) {
      if (previous == null) {
        if (plan != null) pos = translate(plan.legacy, pos, false);
      } else if (!previous.isEmpty()) {
        long original = pos;
        try {
          int end = 0, oldCount = 0, cursor = 0, shared = 0;
          for (String pair : previous.split(",")) {
            String[] fields = pair.split(":");
            if (fields.length != 2) return original;
            int start = Integer.parseInt(fields[0]), n = Integer.parseInt(fields[1]);
            if (start < end || n <= 0 || n > MAX_BREAK_MS || start > Integer.MAX_VALUE - n)
              return original;
            end = start + n;
            oldCount++;
            if (enabled && plan != null) {
              while (cursor < plan.cuts.size() && plan.cuts.get(cursor)[0] < start) cursor++;
              if (cursor < plan.cuts.size()) {
                int[] cut = plan.cuts.get(cursor);
                if (cut[0] == start && cut[1] == n) shared++;
              }
            }
            if (pos >= start) pos += n;
          }
          // A single URL can move inserts between requests. If both sets contain
          // unique breaks there is no common raw timeline. Keep movie time.
          // A strict subset still allows newly detected or vetoed breaks to map.
          if (enabled && plan != null && shared < Math.min(oldCount, plan.cuts.size()))
            return original;
        } catch (NumberFormatException bad) {
          return original;
        }
      }
    }
    return enabled && plan != null ? plan.translate(pos, true) : pos;
  }

  private static final class Block {
    final Profile profile = new Profile();
    final StringBuilder lengths = new StringBuilder();
    int alternate = -1, score, lastMs;
    boolean inferred, candidate;

    final int start;
    final boolean cue;
    int count, millis;
    double seconds;
    String directory;
    boolean mixed;
    // Hold only short candidate paths, not a second copy of a long playlist.
    StringBuilder signature = new StringBuilder();

    Block(int start, boolean cue) {
      this.start = start;
      this.cue = cue;
    }

    void add(String uri, double seconds) {
      int duration = lastMs = (int) Math.round(seconds * 1000);
      profile.add(seconds);
      if (count < 32) lengths.append(duration).append(',');
      count++;
      this.seconds += seconds;
      millis = (int) Math.round(this.seconds * 1000);
      int q = uri.indexOf('?');
      int length = q < 0 ? uri.length() : q;
      int end = uri.lastIndexOf('/', length - 1) + 1;
      if (directory == null) directory = uri.substring(0, end);
      else if (directory.length() != end || !uri.startsWith(directory)) mixed = true;
      if (millis > MAX_BREAK_MS
          || count > 64
          || length > 512
          || (signature != null && signature.length() + length > 4096)) signature = null;
      if (signature != null)
        signature.append(duration).append(':').append(uri, 0, length).append('\n');
    }
  }

  final BitSet skipped = new BitSet();
  private final ArrayList<int[]> cuts = new ArrayList<>();

  // Translate a saved position once when upgrading or toggling filtering.
  long translate(long pos, boolean toFiltered) {
    return translate(cuts, pos, toFiltered);
  }

  private static long translate(ArrayList<int[]> cuts, long pos, boolean toFiltered) {
    if (pos <= 0) return 0;
    long result = pos;
    for (int[] cut : cuts) {
      if (toFiltered) {
        if (pos <= cut[0]) break;
        result -= Math.min(pos - cut[0], cut[1]);
      } else {
        if (result < cut[0]) break;
        result += cut[1];
      }
    }
    return result;
  }

  // Store only numeric durations, never a second list of paths. The relay can use
  // these even if no ad was found. Zero means the scan stopped before this entry.
  static final class Durations {
    private double[] values;
    String origin = "";
    Map<Integer, SegmentProbe.Join> observers;

    SegmentProbe.Join observe(int index) {
      return observers == null ? null : observers.get(index);
    }

    double get(int index) {
      return values != null && index < values.length ? values[index] : 0;
    }
  }

  static AdBreaks scan(String text) throws IOException {
    return scan(text, null);
  }

  static AdBreaks scan(String text, Durations cache) throws IOException {
    if (cache != null) {
      cache.observers = null;
      cache.values = null;
    }
    if (!text.contains("#EXT-X-ENDLIST")
        || (!text.contains("#EXT-X-DISCONTINUITY") && !text.contains("#EXT-X-CUE-OUT"))
        || text.contains("#EXT-X-STREAM-INF")
        || text.contains("#EXT-X-MEDIA:")
        || text.contains("#EXT-X-MAP")
        || text.contains("#EXT-X-BYTERANGE")
        || text.contains("#EXT-X-DISCONTINUITY-SEQUENCE")
        || text.contains("#EXT-X-START")
        || text.contains("#EXT-X-GAP")
        || text.contains("#EXT-X-PART")
        || text.contains("#EXT-X-I-FRAMES-ONLY")) return null;
    if (cache != null) cache.values = new double[Math.min(12000, text.length() / 16)];
    BufferedReader reader = new BufferedReader(new StringReader(text));
    ArrayList<Block> blocks = new ArrayList<>();
    Block current = new Block(0, false);
    int index = 0;
    double pending = 0, total = 0;
    String line;
    while ((line = reader.readLine()) != null) {
      line = line.trim();
      if (line.isEmpty()) continue;
      boolean out = line.equals("#EXT-X-CUE-OUT") || line.startsWith("#EXT-X-CUE-OUT:");
      boolean in = line.equals("#EXT-X-CUE-IN") || line.startsWith("#EXT-X-CUE-IN:");
      if (in || out || (line.equals("#EXT-X-DISCONTINUITY") && !current.cue)) {
        if (pending != 0 || (out && current.cue) || (in && !current.cue)) return null;
        if (current.count > 0) blocks.add(current);
        if (blocks.size() >= MAX_BLOCKS) return null;
        current = new Block(index, out);
      } else if (line.startsWith("#EXTINF:")) {
        if (pending != 0) return null;
        int comma = line.indexOf(',');
        try {
          double seconds = Double.parseDouble(line.substring(8, comma < 0 ? line.length() : comma));
          if (!(seconds > 0 && seconds <= 120)) return null;
          if (cache != null && index < cache.values.length) cache.values[index] = seconds;
          pending = seconds;
        } catch (NumberFormatException e) {
          return null;
        }
      } else if (!line.startsWith("#")) {
        if (pending == 0 || line.contains(".m3u8") || index >= 12000) return null;
        current.add(line, pending);
        total += pending;
        pending = 0;
        index++;
      }
    }
    if (current.cue || pending != 0) return null;
    if (current.count > 0) blocks.add(current);
    Map<String, Integer> repeats = new HashMap<>();
    Block main = null;
    for (Block b : blocks) {
      if (!b.cue && (main == null || main.millis < b.millis)) main = b;
      if (b.signature == null) continue;
      String key = b.signature.toString();
      Integer n = repeats.get(key);
      repeats.put(key, n == null ? 1 : n + 1);
    }
    if (main == null) return null;
    classify(blocks, main, cache, text);
    AdBreaks plan = new AdBreaks();
    double elapsed = 0;
    int removed = 0;
    for (Block b : blocks) {
      int startMs = (int) Math.round(elapsed * 1000);
      elapsed += b.seconds;
      if (b == main || b.millis > MAX_BREAK_MS) continue;
      boolean old = b.cue;
      if (!old
          && !main.mixed
          && main.millis >= 120000
          && !b.mixed
          && b.signature != null
          && !b.directory.equals(main.directory)
          && b.millis >= 3000
          && b.count >= 2) {
        old =
            repeats.get(b.signature.toString()) >= 2
                || (AD_PATH.matcher(b.directory.toLowerCase(Locale.US)).find()
                    && !AD_PATH.matcher(main.directory.toLowerCase(Locale.US)).find());
      }
      if (!old && !b.inferred) continue;
      int[] cut = {startMs, (int) Math.round(elapsed * 1000) - startMs};
      if (old) plan.legacy.add(cut);
      plan.cuts.add(cut);
      plan.decisions.add(
          "start="
              + startMs
              + " ms="
              + b.millis
              + " first="
              + b.start
              + " count="
              + b.count
              + " rule="
              + (old ? "classic" : "profile")
              + " score="
              + b.score);
      plan.skipped.set(b.start, b.start + b.count);
      removed += b.millis;
    }
    // Reject a suspiciously large edit as a whole.
    return removed > 0 && removed <= total * 200 ? plan : null;
  }
}
