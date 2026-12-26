package haier.routes;

/** Per-episode playback clock. Only real player samples may commit a new resume point. */
final class Recovery {
  static final long STALL_MS = 24000, START_MS = 45000, STABLE_MS = 30000;
  long position, duration, target, lastMove, savedAt;
  private long previous = -1, retryAt = -1;
  boolean advancing;

  void restore(long pos) {
    position = target = Math.max(0, pos);
    retryAt = -1;
  }

  void translate(long mapped) {
    long delta = mapped - target;
    position = Math.max(0, position + delta);
    if (retryAt >= 0) retryAt = Math.max(0, retryAt + delta);
    target = mapped;
  }

  void start(long now) {
    lastMove = now;
    previous = -1;
    advancing = false;
    duration = 0;
  }

  boolean sample(long now, long pos, long total) {
    if (total > 0) duration = total;
    if (pos < 0 || (duration > 0 && pos > duration + 5000)) return false;
    // A player that ignores seekTo and starts at zero must not win the route.
    if (target > 0 && (pos < target - 12000 || pos > target + START_MS + 5000)) return false;
    if (previous < 0) {
      previous = pos;
      return false;
    }
    if (pos < previous) {
      previous = pos;
      lastMove = now;
      return false;
    }
    if (pos - previous < 250) return false;
    previous = pos;
    lastMove = now;
    position = pos;
    if (retryAt >= 0 && pos >= retryAt + STABLE_MS) retryAt = -1;
    boolean first = !advancing;
    advancing = true;
    target = 0;
    return first;
  }

  boolean earlyEnd() {
    if (target > 0) return true;
    if (duration <= 0) return false;
    long margin = Math.max(3000, Math.min(15000, duration / 20));
    return duration > margin && duration - position > margin;
  }

  boolean expired(long now) {
    return now - lastMove >= (advancing ? STALL_MS : START_MS);
  }

  boolean interrupt() {
    if (position <= 0) return false;
    target = Math.max(1, position - 3000);
    if (!advancing || retryAt >= 0) return false;
    retryAt = position;
    return true;
  }
}
