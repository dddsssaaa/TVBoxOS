package com.github.tvbox.osc.player;

import android.content.Context;
import android.view.Gravity;
import android.widget.FrameLayout;
import com.github.tvbox.osc.player.render.SurfaceRenderView;
import com.github.tvbox.osc.player.render.SurfaceRenderViewFactory;
import android.util.AttributeSet;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import xyz.doikki.videoplayer.player.AbstractPlayer;
import xyz.doikki.videoplayer.player.VideoView;

public class MyVideoView extends VideoView {
    public MyVideoView(@NonNull Context context) {
        super(context, null);
    }

    public MyVideoView(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs, 0);
    }

    public MyVideoView(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    // Create the preview at the same time as the detail layout, before network work.
    public void preparePreviewSurface() {
        if (com.github.tvbox.osc.BuildConfig.HAIER && android.os.Build.VERSION.SDK_INT == 15
                && mRenderView == null && mMediaPlayer == null) {
            mRenderView = new SurfaceRenderView(getContext());
            mPlayerContainer.addView(mRenderView.getView(), 0,
                    new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        }
    }

    @Override
    protected void addDisplay() {
        if (mMediaPlayer instanceof haier.v4.HaierPlayer
                && mRenderViewFactory instanceof SurfaceRenderViewFactory
                && mRenderView instanceof SurfaceRenderView && mCurrentPlayState == STATE_IDLE) {
            mRenderView.attachToPlayer(mMediaPlayer);
            haier.diag.Trace.route("preview reuse");
            return;
        }
        super.addDisplay();
    }

    @Override
    protected void setPlayState(int state) {
        haier.diag.Trace.state(state);
        super.setPlayState(state);
    }

    @Override
    protected void setOptions() {
        super.setOptions();
        if (mMediaPlayer instanceof haier.v4.HaierPlayer)
            ((haier.v4.HaierPlayer) mMediaPlayer).resumeAt(mCurrentPosition, haier.routes.Router.filtered(this), haier.routes.Router.cuts(this));
    }

    @Override
    public void onPrepared() {
        if (mMediaPlayer instanceof haier.v4.HaierPlayer) {
            haier.v4.HaierPlayer player = (haier.v4.HaierPlayer) mMediaPlayer;
            long mapped = player.mappedResume();
            if (mCurrentPosition > 0) mCurrentPosition = mapped;
            haier.routes.Router.timeline(this, player.filtered(), mapped, player.cuts());
        }
        super.onPrepared();
    }

    @Override
    public void onCompletion() {
        if (!haier.routes.Router.completed(this)) super.onCompletion();
    }

    @Override
    public void seekTo(long pos) {
        if (mCurrentPlayState != STATE_PREPARED && mMediaPlayer instanceof haier.v4.HaierPlayer) {
            haier.v4.HaierPlayer player = (haier.v4.HaierPlayer) mMediaPlayer;
            if (pos >= 0 && isInPlaybackState()) {
                boolean restart = player.needsWindow(pos, mCurrentPosition);
                player.beforeSeek(pos, restart);
                if (haier.routes.Router.seek(this, pos, mCurrentPosition, restart)) return;
            }
        }
        super.seekTo(pos);
    }

    public AbstractPlayer getMediaPlayer() {
        return mMediaPlayer;
    }

}
