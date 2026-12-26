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

  private static final class Block {
    final int start;
    final boolean cue;
    int count, millis;
    String directory;
    boolean mixed;
    // Hold only short candidate paths, not a second copy of a long playlist.
    StringBuilder signature = new StringBuilder();

    Block(int start, boolean cue) {
      this.start = start;
      this.cue = cue;
    }

    void add(String uri, int duration) {
      count++;
      millis += duration;
      int q = uri.indexOf('?');
      String path = q < 0 ? uri : uri.substring(0, q);
      String dir = path.substring(0, path.lastIndexOf('/') + 1);
      if (directory == null) directory = dir;
      else if (!directory.equals(dir)) mixed = true;
      if (millis > MAX_BREAK_MS
          || count > 64
          || path.length() > 512
          || (signature != null && signature.length() + path.length() > 4096)) signature = null;
      if (signature != null) signature.append(duration).append(':').append(path).append('\n');
    }
  }

  final BitSet skipped = new BitSet();
  private final ArrayList<int[]> cuts = new ArrayList<>();

  // Translate a saved position once when upgrading or toggling filtering.
  long translate(long pos, boolean toFiltered) {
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

  static AdBreaks scan(String text) throws IOException {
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
    BufferedReader reader = new BufferedReader(new StringReader(text));
    ArrayList<Block> blocks = new ArrayList<>();
    Block current = new Block(0, false);
    int index = 0, pending = 0, total = 0;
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
          pending = (int) Math.round(seconds * 1000);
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
    AdBreaks plan = new AdBreaks();
    int elapsed = 0;
    int removed = 0;
    for (Block b : blocks) {
      elapsed += b.millis;
      if (b == main || b.millis > MAX_BREAK_MS) continue;
      if (!b.cue) {
        if (main.mixed
            || main.millis < 120000
            || b.mixed
            || b.signature == null
            || b.directory.equals(main.directory)
            || b.millis < 3000
            || b.count < 2) continue;
        boolean repeated = repeats.get(b.signature.toString()) >= 2;
        boolean named =
            AD_PATH.matcher(b.directory.toLowerCase(Locale.US)).find()
                && !AD_PATH.matcher(main.directory.toLowerCase(Locale.US)).find();
        if (!repeated && !named) continue;
      }
      plan.cuts.add(new int[] {elapsed - b.millis, b.millis});
      plan.skipped.set(b.start, b.start + b.count);
      removed += b.millis;
    }
    // Reject a suspiciously large edit as a whole.
    return removed > 0 && removed <= total / 5 ? plan : null;
  }
}
