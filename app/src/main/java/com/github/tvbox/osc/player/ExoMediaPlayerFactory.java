package com.github.tvbox.osc.player;

import android.content.Context;

import xyz.doikki.videoplayer.player.PlayerFactory;

public class ExoMediaPlayerFactory extends PlayerFactory<ExoPlayer> {
    private final boolean mIsLivePlayback;
    private final boolean mIsStandbyPlayer;
    private final String mActiveVideoDecoderName;
    private final String mActiveVideoMimeType;
    private final boolean mAvoidHardwareAvcForStandby;

    public ExoMediaPlayerFactory() {
        this(false, false);
    }

    private ExoMediaPlayerFactory(boolean isLivePlayback) {
        this(isLivePlayback, false);
    }

    private ExoMediaPlayerFactory(boolean isLivePlayback, boolean isStandbyPlayer) {
        this(isLivePlayback, isStandbyPlayer, null, null, false);
    }

    private ExoMediaPlayerFactory(boolean isLivePlayback, boolean isStandbyPlayer,
                                  String activeVideoDecoderName, String activeVideoMimeType,
                                  boolean avoidHardwareAvcForStandby) {
        mIsLivePlayback = isLivePlayback;
        mIsStandbyPlayer = isStandbyPlayer;
        mActiveVideoDecoderName = activeVideoDecoderName;
        mActiveVideoMimeType = activeVideoMimeType;
        mAvoidHardwareAvcForStandby = avoidHardwareAvcForStandby;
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
        return createLiveStandby(activeVideoDecoderName, null, false);
    }

    public static ExoMediaPlayerFactory createLiveStandby(String activeVideoDecoderName,
                                                           boolean avoidHardwareAvcForStandby) {
        return createLiveStandby(activeVideoDecoderName, null, avoidHardwareAvcForStandby);
    }

    public static ExoMediaPlayerFactory createLiveStandby(String activeVideoDecoderName,
                                                           String activeVideoMimeType,
                                                           boolean avoidHardwareAvcForStandby) {
        return new ExoMediaPlayerFactory(true, true, activeVideoDecoderName,
                activeVideoMimeType, avoidHardwareAvcForStandby);
    }

    @Override
    public ExoPlayer createPlayer(Context context) {
        return new ExoPlayer(context, mIsLivePlayback, mIsStandbyPlayer, mActiveVideoDecoderName,
                mActiveVideoMimeType, mAvoidHardwareAvcForStandby);
    }
}
