package com.github.tvbox.osc.player;

import android.content.Context;

import xyz.doikki.videoplayer.player.PlayerFactory;

public class ExoMediaPlayerFactory extends PlayerFactory<ExoPlayer> {
    private final boolean mIsLivePlayback;
    private final boolean mIsStandbyPlayer;

    public ExoMediaPlayerFactory() {
        this(false, false);
    }

    private ExoMediaPlayerFactory(boolean isLivePlayback) {
        this(isLivePlayback, false);
    }

    private ExoMediaPlayerFactory(boolean isLivePlayback, boolean isStandbyPlayer) {
        mIsLivePlayback = isLivePlayback;
        mIsStandbyPlayer = isStandbyPlayer;
    }

    public static ExoMediaPlayerFactory create() {
        return new ExoMediaPlayerFactory();
    }

    public static ExoMediaPlayerFactory create(boolean isLivePlayback) {
        return new ExoMediaPlayerFactory(isLivePlayback, false);
    }

    public static ExoMediaPlayerFactory createLiveStandby() {
        return new ExoMediaPlayerFactory(true, true);
    }

    @Override
    public ExoPlayer createPlayer(Context context) {
        return new ExoPlayer(context, mIsLivePlayback, mIsStandbyPlayer);
    }
}
