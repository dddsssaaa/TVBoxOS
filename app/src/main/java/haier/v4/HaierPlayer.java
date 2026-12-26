package haier.v4;

import android.content.Context;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.view.SurfaceHolder;
import haier.diag.Trace;
import java.util.Map;
import xyz.doikki.videoplayer.player.AndroidMediaPlayer;
import xyz.doikki.videoplayer.player.AndroidMediaPlayerFactory;

/** App-side adapter keeps the reusable player module independent of the relay. */
public final class HaierPlayer extends AndroidMediaPlayer {
    public static final class Factory extends AndroidMediaPlayerFactory {
        @Override public AndroidMediaPlayer createPlayer(Context context) {
            return new HaierPlayer(context);
        }
    }

    private final Context app;

    private HaierPlayer(Context context) {
        super(context);
        app = context.getApplicationContext();
    }

    @Override public void setDataSource(String path, Map<String, String> headers) {
        Trace.source();
        try {
            Relay.attach(mMediaPlayer, app, Uri.parse(path), headers);
        } catch (Exception e) {
            Trace.failed();
            mPlayerEventListener.onError();
        }
    }

    @Override public void stop() {
        Relay.detach(mMediaPlayer);
        super.stop();
    }

    @Override public void prepareAsync() {
        Trace.prepare();
        super.prepareAsync();
    }

    @Override public void setDisplay(SurfaceHolder holder) {
        super.setDisplay(holder);
        if (holder != null) Trace.displayBound();
    }

    @Override public void onPrepared(MediaPlayer mp) {
        Trace.prepared();
        super.onPrepared(mp);
        if (Build.VERSION.SDK_INT < 16) Trace.compat();
    }

    @Override public void start() {
        super.start();
        Trace.started();
    }

    @Override public void onCompletion(MediaPlayer mp) {
        Trace.complete();
        super.onCompletion(mp);
    }

    @Override public boolean onError(MediaPlayer mp, int what, int extra) {
        Trace.error(what, extra);
        return super.onError(mp, what, extra);
    }

    @Override public boolean onInfo(MediaPlayer mp, int what, int extra) {
        Trace.info(what, extra);
        return super.onInfo(mp, what, extra);
    }

    @Override public void onVideoSizeChanged(MediaPlayer mp, int width, int height) {
        Trace.size(width, height);
        super.onVideoSizeChanged(mp, width, height);
    }
}
