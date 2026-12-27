package haier.v4;

import java.util.LinkedHashMap;
import java.util.Map;

/** Tiny passive TS sampler. Never opens a connection or retains media. */
final class SegmentProbe {
  private static final Map<String, Integer> learned =
      new LinkedHashMap<String, Integer>() {
        protected boolean removeEldestEntry(Map.Entry<String, Integer> e) {
          return size() > 96;
        }
      };

  // Non-security cache identifier, scoped to one playlist and origin.
  static String identity(String text) {
    long x = 1;
    for (int i = 0; i < text.length(); i++) x = x * 1000003L + text.charAt(i);
    return text.length() + "-" + Long.toHexString(x);
  }

  static synchronized int evidence(String key) {
    Integer n = learned.get(key);
    return n == null ? 0 : n;
  }

  private static synchronized void remember(String key, int n) {
    learned.put(key, n);
  }

  static final class Sample {
    long pts = -1;
    int width, height, audio, rate;

    boolean changed(Sample other) {
      return (width > 0 && other.width > 0 && (width != other.width || height != other.height))
          || (audio != 0 && other.audio != 0 && audio != other.audio)
          || (rate != 0 && other.rate != 0 && rate != other.rate);
    }
  }

  static final class Join {
    final int first, leftMs;
    final String key;
    private Sample left, middle, right;

    Join(String key, int start, int ms) {
      this.key = key;
      first = start;
      leftMs = ms;
    }

    synchronized String accept(int index, Sample s) {
      if (s.pts < 0) return null;
      if (index == first - 1) left = s;
      else if (index == first) middle = s;
      else right = s;
      if (left == null || right == null) return null;
      long delta = right.pts - left.pts - leftMs;
      boolean clean = Math.abs(delta) <= 160 && !left.changed(right);
      if (!clean) remember(key, -1);
      else if (middle != null
          && middle.pts < 3000
          && left.pts - middle.pts > 5000
          && left.changed(middle)) remember(key, 45);
      return "splice first="
          + first
          + " deltaMs="
          + delta
          + " clean="
          + clean
          + " middle="
          + (middle != null)
          + " video="
          + left.width
          + "x"
          + left.height
          + " fps="
          + left.rate
          + " audio="
          + left.audio;
    }
  }

  private final byte[] packet = new byte[188];
  private int used, packets;
  // Skip payloads without copying. Some HD key frames exceed 100 KiB before
  // the next PES header. Keep only one TS packet, never the video frame.
  private static final int MAX_PACKETS = 4096;
  private long min = Long.MAX_VALUE, previous = -1, anchor = -1;
  final Sample sample = new Sample();

  void feed(byte[] bytes, int count) {
    for (int i = 0; i < count && packets < MAX_PACKETS; ) {
      if (used == 0 && i + 188 <= count && bytes[i] == 0x47 && (bytes[i + 1] & 0x40) == 0) {
        i += 188;
        packets++;
        continue;
      }
      int n = Math.min(count - i, 188 - used);
      System.arraycopy(bytes, i, packet, used, n);
      used += n;
      i += n;
      if (used == 188) {
        used = 0;
        packets++;
        if (packet[0] != 0x47) {
          packets = MAX_PACKETS;
          return;
        }
        pes();
        if (sample.audio != 0 && sample.width != 0 && sample.rate != 0 && packets > 2048) {
          packets = MAX_PACKETS;
          return;
        }
      }
    }
  }

  private int u(int i) {
    return packet[i] & 255;
  }

  private void pes() {
    if ((u(1) & 0xc0) != 0x40 || (u(3) & 0xd0) != 0x10) return;
    int p = 4;
    if ((u(3) & 32) != 0) p += 1 + u(4);
    if (p + 14 > 188 || u(p) != 0 || u(p + 1) != 0 || u(p + 2) != 1) return;
    int id = u(p + 3), data = p + 9 + u(p + 8);
    if (data > 183) return;
    if ((id & 0xe0) == 0xc0) {
      if (u(data) == 255 && (u(data + 1) & 0xf6) == 0xf0)
        sample.audio = ((u(data + 2) & 0xfd) << 2) | (u(data + 3) >> 6);
      return;
    }
    if ((id & 0xf0) != 0xe0) return;
    if ((u(p + 7) & 128) != 0 && u(p + 8) >= 5) {
      long pts =
          ((long) (u(p + 9) & 14) << 29)
              | ((long) u(p + 10) << 22)
              | ((u(p + 11) & 254) << 14)
              | (u(p + 12) << 7)
              | (u(p + 13) >> 1);
      if (sample.pts < 0) {
        sample.pts = pts / 90;
        anchor = pts;
      }
      // Decode order may differ from presentation order (B frames).
      long step = previous < 0 ? 0 : Math.min(Math.abs(pts - previous), Math.abs(pts - anchor));
      previous = pts;
      if (step >= 1400 && step <= 4000 && step < min) {
        int fps = (int) Math.round(90000d / step);
        if (fps == 24 || fps == 25 || fps == 30 || fps == 50 || fps == 60) {
          min = step;
          sample.rate = fps;
        }
      }
    }
    if (sample.width == 0)
      for (int i = data; i + 7 < 188; i++)
        if (u(i) == 0 && u(i + 1) == 0 && u(i + 2) == 1 && (u(i + 3) & 31) == 7) {
          try {
            sps(i + 4);
          } catch (IllegalArgumentException ignored) {
            /* Truncated or uncommon SPS. */
          }
          break;
        }
  }

  // Only dimensions from an in-packet H.264 SPS. Skip uncommon profiles and scaling lists.
  private int bit;

  private int read(int n) {
    if (bit + n > 188 * 8) throw new IllegalArgumentException();
    int x = 0;
    while (n-- > 0) {
      x = x * 2 + ((u(bit / 8) >> (7 - bit % 8)) & 1);
      bit++;
    }
    return x;
  }

  private int ue() {
    int n = 0;
    while (read(1) == 0) if (++n > 15) throw new IllegalArgumentException();
    return (1 << n) - 1 + read(n);
  }

  private void sps(int start) {
    bit = start * 8;
    int profile = read(8);
    read(16);
    ue();
    if (profile == 100 || profile == 110 || profile == 122 || profile == 244) {
      if (ue() != 1) return;
      ue();
      ue();
      read(1);
      if (read(1) != 0) return;
    } else if (profile != 66 && profile != 77 && profile != 88) return;
    ue();
    int order = ue();
    if (order == 0) ue();
    else if (order != 2) return;
    ue();
    read(1);
    int w = 16 * (ue() + 1), h = 16 * (ue() + 1);
    if (read(1) == 0) h *= 2;
    if (w <= 8192 && h <= 8192) {
      sample.width = w;
      sample.height = h;
    }
  }
}
