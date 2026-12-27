package com.github.tvbox.osc.player;

import android.content.Context;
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

    @Override
    protected void setPlayState(int state) {
        haier.diag.Trace.state(state);
        super.setPlayState(state);
    }

    @Override
    protected void setOptions() {
        super.setOptions();
        if (mMediaPlayer instanceof haier.v4.HaierPlayer)
            ((haier.v4.HaierPlayer) mMediaPlayer).resumeAt(mCurrentPosition, haier.routes.Router.filtered(this));
    }

    @Override
    public void onPrepared() {
        if (mMediaPlayer instanceof haier.v4.HaierPlayer) {
            haier.v4.HaierPlayer player = (haier.v4.HaierPlayer) mMediaPlayer;
            long mapped = player.mappedResume();
            if (mCurrentPosition > 0) mCurrentPosition = mapped;
            haier.routes.Router.timeline(this, player.filtered(), mapped);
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
