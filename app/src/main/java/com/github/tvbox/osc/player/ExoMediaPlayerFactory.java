package com.github.tvbox.osc.player;

import android.content.Context;

import xyz.doikki.videoplayer.player.PlayerFactory;

/** Creates the normal single-player ExoPlayer instance. */
public class ExoMediaPlayerFactory extends PlayerFactory<ExoPlayer> {
    private final boolean mIsLivePlayback;

    public ExoMediaPlayerFactory() {
        this(false);
    }

    private ExoMediaPlayerFactory(boolean isLivePlayback) {
        mIsLivePlayback = isLivePlayback;
    }

    public static ExoMediaPlayerFactory create() {
        return new ExoMediaPlayerFactory(false);
    }

    public static ExoMediaPlayerFactory create(boolean isLivePlayback) {
        return new ExoMediaPlayerFactory(isLivePlayback);
    }

    @Override
    public ExoPlayer createPlayer(Context context) {
        return new ExoPlayer(context, mIsLivePlayback);
    }
}
