package com.github.tvbox.osc.player;

import android.content.Context;

import xyz.doikki.videoplayer.player.PlayerFactory;

public class ExoMediaPlayerFactory extends PlayerFactory<ExoPlayer> {
    private final boolean mIsLivePlayback;
    private final boolean mIsStandbyPlayer;
    private final String mActiveVideoDecoderName;

    public ExoMediaPlayerFactory() {
        this(false, false);
    }

    private ExoMediaPlayerFactory(boolean isLivePlayback) {
        this(isLivePlayback, false);
    }

    private ExoMediaPlayerFactory(boolean isLivePlayback, boolean isStandbyPlayer) {
        this(isLivePlayback, isStandbyPlayer, null);
    }

    private ExoMediaPlayerFactory(boolean isLivePlayback, boolean isStandbyPlayer,
                                  String activeVideoDecoderName) {
        mIsLivePlayback = isLivePlayback;
        mIsStandbyPlayer = isStandbyPlayer;
        mActiveVideoDecoderName = activeVideoDecoderName;
    }

    public static ExoMediaPlayerFactory create() {
        return new ExoMediaPlayerFactory();
    }

    public static ExoMediaPlayerFactory create(boolean isLivePlayback) {
        return new ExoMediaPlayerFactory(isLivePlayback, false);
    }

    public static ExoMediaPlayerFactory createLiveStandby() {
        return createLiveStandby(null);
    }

    public static ExoMediaPlayerFactory createLiveStandby(String activeVideoDecoderName) {
        return new ExoMediaPlayerFactory(true, true, activeVideoDecoderName);
    }

    @Override
    public ExoPlayer createPlayer(Context context) {
        return new ExoPlayer(context, mIsLivePlayback, mIsStandbyPlayer, mActiveVideoDecoderName);
    }
}
