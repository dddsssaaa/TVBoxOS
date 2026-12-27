package haier.v4;

import android.content.Context;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.view.SurfaceHolder;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;
import haier.diag.Trace;
import java.util.Map;
import xyz.doikki.videoplayer.player.AndroidMediaPlayer;
import xyz.doikki.videoplayer.player.AndroidMediaPlayerFactory;

/** App-side adapter keeps the reusable player module independent of the relay. */
public final class HaierPlayer extends AndroidMediaPlayer {
  public static final class Factory extends AndroidMediaPlayerFactory {
    @Override
    public AndroidMediaPlayer createPlayer(Context context) {
      return new HaierPlayer(context);
    }
  }

  private final Context app;
  private long resumeMs;

  private boolean savedFiltered;

  private String previousCuts;

  public String cuts() {
    return Relay.cuts(mMediaPlayer);
  }

  public void resumeAt(long pos, boolean filtered, String cuts) {
    previousCuts = cuts;
    savedFiltered = filtered;
    resumeMs = pos;
  }

  public long mappedResume() {
    resumeMs = Relay.mappedResume(mMediaPlayer, resumeMs);
    return resumeMs;
  }

  public boolean filtered() {
    return Relay.filtered(mMediaPlayer);
  }

  public long offset() {
    return Relay.offset(mMediaPlayer);
  }

  public boolean needsWindow(long pos, long current) {
    return pos >= 0
        && (pos < offset()
            || (Relay.duration(mMediaPlayer) > pos && Math.abs(pos - current) > 60000));
  }

  private long jumpStart, jumpTarget, lastSample = -1;
  private int jump;
  private boolean moved;

  @Override
  public void initPlayer() {
    super.initPlayer();
    mMediaPlayer.setOnSeekCompleteListener(
        mp -> {
          if (mp == mMediaPlayer) stage("native-complete");
        });
  }

  private void stage(String name) {
    if (jumpStart == 0) return;
    long elapsed = SystemClock.elapsedRealtime() - jumpStart;
    if (elapsed <= 24000) Trace.route("jump " + jump + " " + name + " elapsed=" + elapsed);
  }

  public void beforeSeek(long pos, boolean restart) {
    jumpStart = restart ? 0 : SystemClock.elapsedRealtime();
    jumpTarget = pos;
    jump++;
    lastSample = -1;
    moved = false;
    Relay.beforeSeek(mMediaPlayer, pos, restart);
  }

  public String stats() {
    return Relay.stats(mMediaPlayer);
  }

  @Override
  public long getDuration() {
    long full = Relay.duration(mMediaPlayer);
    return full > 0 ? full : super.getDuration();
  }

  @Override
  public long getCurrentPosition() {
    long pos = offset() + Math.max(0, super.getCurrentPosition());
    if (!moved && jumpStart != 0 && Math.abs(pos - jumpTarget) <= 8000) {
      if (lastSample >= 0 && pos - lastSample >= 100) {
        stage("moving pos=" + pos);
        moved = true;
      }
      lastSample = pos;
    }
    return pos;
  }

  @Override
  public void seekTo(long time) {
    long local = Math.max(0, time - offset());
    if (offset() > 0 && local < 10000 && resumeMs == time) {
      resumeMs = 0;
      return;
    }
    super.seekTo(local);
  }

  private HaierPlayer(Context context) {
    super(context);
    app = context.getApplicationContext();
  }

  @Override
  public void setDataSource(String path, Map<String, String> headers) {
    jumpStart = 0;
    Trace.source();
    try {
      Relay.attach(
          mMediaPlayer,
          app,
          Uri.parse(path),
          headers,
          resumeMs,
          Hawk.get(HawkConfig.M3U8_PURIFY, true),
          savedFiltered,
          previousCuts);
    } catch (Exception e) {
      Trace.failed();
      mPlayerEventListener.onError();
    }
  }

  @Override
  public void stop() {
    jumpStart = 0;
    Relay.detach(mMediaPlayer);
    super.stop();
  }

  @Override
  public void prepareAsync() {
    Trace.prepare();
    super.prepareAsync();
  }

  @Override
  public void setDisplay(SurfaceHolder holder) {
    super.setDisplay(holder);
    if (holder != null) Trace.displayBound();
  }

  @Override
  public void onPrepared(MediaPlayer mp) {
    Trace.prepared();
    try {
      Trace.route(
          "clock native="
              + super.getDuration()
              + " total="
              + getDuration()
              + " offset="
              + offset());
    } catch (RuntimeException ignored) {
    }
    super.onPrepared(mp);
    if (Build.VERSION.SDK_INT < 16) Trace.compat();
  }

  @Override
  public void start() {
    super.start();
    Trace.started();
  }

  @Override
  public void onCompletion(MediaPlayer mp) {
    Trace.complete();
    super.onCompletion(mp);
  }

  @Override
  public boolean onError(MediaPlayer mp, int what, int extra) {
    Trace.error(what, extra);
    return super.onError(mp, what, extra);
  }

  @Override
  public boolean onInfo(MediaPlayer mp, int what, int extra) {
    if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) stage("buffer-start");
    if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) stage("buffer-end");
    Trace.info(what, extra);
    return super.onInfo(mp, what, extra);
  }

  @Override
  public void onVideoSizeChanged(MediaPlayer mp, int width, int height) {
    Trace.size(width, height);
    super.onVideoSizeChanged(mp, width, height);
  }
}
