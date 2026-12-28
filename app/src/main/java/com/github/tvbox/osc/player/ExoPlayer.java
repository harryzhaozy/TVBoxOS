package com.github.tvbox.osc.player;

import android.content.Context;
import android.graphics.Point;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.Build;
import android.view.Surface;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Pair;

import com.github.tvbox.osc.util.AudioTrackMemory;
import com.github.tvbox.osc.util.LOG;
import com.orhanobut.hawk.Hawk;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.common.Format;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer;
import androidx.media3.exoplayer.video.VideoRendererEventListener;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.RenderersFactory;
import androidx.media3.common.Tracks;
import androidx.media3.exoplayer.DecoderCounters;
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;
import androidx.media3.common.TrackGroup;
import androidx.media3.exoplayer.source.TrackGroupArray;
import androidx.media3.common.text.Cue;
import androidx.media3.common.text.CueGroup;
import androidx.media3.exoplayer.text.TextOutput;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.trackselection.MappingTrackSelector;
import androidx.media3.common.MimeTypes;

import java.util.ArrayList;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;

import xyz.doikki.videoplayer.exo.ExoMediaPlayer;

public class ExoPlayer extends ExoMediaPlayer {

    public interface OnVideoDecoderInitializedListener {
        void onVideoDecoderInitialized(String decoderName);
    }

    private static final long BUFFERING_TIMEOUT_MS = 15_000;
    private static final long RECOVERY_SUCCESS_PROGRESS_MS = 5_000;
    private static AudioTrackMemory memory;
    private static final String SURFACE_RECREATE_COMPAT_KEY = "videoPlayerSurfaceRecreateCompat";

    /** Allows settings UI to override the device-detected Surface recreation workaround. */
    public static void setSurfaceRecreateCompatEnabled(boolean enabled) {
        Hawk.put(SURFACE_RECREATE_COMPAT_KEY, enabled);
    }
    private volatile String videoDecoderName;
    private volatile String videoDecoderMimeType;
    private volatile Format videoInputFormat;
    private volatile Format audioInputFormat;
    private volatile Boolean videoDecoderHardwareAccelerated;
    private volatile OnVideoDecoderInitializedListener videoDecoderInitializedListener;
    private boolean activeLivePlayback;
    private boolean softDecodeAudioFallback;
    private boolean softDecodeVideoFallback;
    private Surface videoSurface;
    private volatile long internalSubtitleDelayUs;
    private OnCuesListener onCuesListener;
    private boolean defaultSubtitleTrackSelected;
    private boolean defaultSubtitleTrackSelectionClosed;
    private Handler bufferingHandler;
    private boolean vodPlaybackReady;
    private boolean bufferingRecoveryAttempted;
    private long bufferingRecoveryReadyPosition = C.TIME_UNSET;
    private long bufferingPosition;
    private long bufferingBufferedPosition;

    private static final long LIVE_VIDEO_STARTUP_TIMEOUT_MS = 12_000;
    private static final long LIVE_VIDEO_STALL_TIMEOUT_MS = 5_000;
    private static final long LIVE_VIDEO_STALL_CHECK_INTERVAL_MS = 1_000;
    private static final long LIVE_BUFFERING_RECOVERY_TIMEOUT_MS = 8_000;
    private boolean liveVideoRecoveryAttempted;
    private boolean liveVideoFirstFrameRendered;
    private long liveDataSourceStartRealtimeMs = C.TIME_UNSET;
    private long liveAudioDataSourceStartRealtimeMs = C.TIME_UNSET;
    private boolean liveAudioPositionAdvancingLogged;
    private boolean liveAudioRendererEnabledLogged;
    private boolean liveAudioTrackInitializedLogged;
    private int liveVideoRenderedBufferCount = -1;
    private long liveVideoLastRenderedAt;
    private final Runnable liveVideoStartupTimeout = new Runnable() {
        @Override
        public void run() {
            if (!shouldCheckLiveVideoStartup()) return;
            LOG.i("echo-exo-live-video-startup-timeout format=" + mInternalPlayer.getVideoFormat()
                    + ", state=" + mInternalPlayer.getPlaybackState());
            recoverLivePlaybackOnce();
        }
    };
    private final Runnable liveVideoStallCheck = new Runnable() {
        @Override
        public void run() {
            if (!shouldCheckLiveVideoOutput()) {
                resetLiveVideoStallSample();
                return;
            }
            DecoderCounters counters = mInternalPlayer.getVideoDecoderCounters();
            if (counters == null) {
                scheduleLiveVideoStallCheck();
                return;
            }
            counters.ensureUpdated();
            int rendered = counters.renderedOutputBufferCount;
            long now = SystemClock.elapsedRealtime();
            if (liveVideoRenderedBufferCount < 0 || rendered != liveVideoRenderedBufferCount) {
                liveVideoRenderedBufferCount = rendered;
                liveVideoLastRenderedAt = now;
            } else if (liveVideoLastRenderedAt > 0
                    && now - liveVideoLastRenderedAt >= LIVE_VIDEO_STALL_TIMEOUT_MS) {
                recoverLivePlaybackOnce();
                resetLiveVideoStallSample();
            }
            scheduleLiveVideoStallCheck();
        }
    };
    private final Runnable liveBufferingRecovery = new Runnable() {
        @Override
        public void run() {
            if (shouldCheckLiveBuffering()) {
                recoverLivePlaybackOnce();
            }
        }
    };
    private final Runnable bufferingTimeout = new Runnable() {
        @Override
        public void run() {
            if (!shouldCheckBuffering()) return;
            long position = mInternalPlayer.getCurrentPosition();
            long bufferedPosition = mInternalPlayer.getBufferedPosition();
            if (position != bufferingPosition || bufferedPosition > bufferingBufferedPosition) {
                scheduleBufferingCheck();
                return;
            }
            LOG.i("echo-exo-buffering-stalled position=" + position
                    + ", buffered=" + bufferedPosition + ", loading=" + mInternalPlayer.isLoading()
                    + ", speed=" + mInternalPlayer.getPlaybackParameters().speed
                    + ", totalBuffered=" + mInternalPlayer.getTotalBufferedDuration()
                    + ", recoveryAttempted=" + bufferingRecoveryAttempted
                    + ", recoveryReadyPosition=" + bufferingRecoveryReadyPosition);
            logBufferingDecoders("stalled");
            if (bufferingRecoveryAttempted) {
                mInternalPlayer.stop();
                onPlayerError(new PlaybackException("echo-exo-buffering-stalled-after-recovery", null,
                        PlaybackException.ERROR_CODE_TIMEOUT));
                return;
            }
            bufferingRecoveryAttempted = true;
            // 同一次持续卡死只重载一次；确认恢复播放后，后续独立卡顿可以再次恢复。
            mInternalPlayer.setMediaSource(mMediaSource, position);
            mInternalPlayer.prepare();
            mInternalPlayer.setPlayWhenReady(true);
        }
    };

    public ExoPlayer(Context context) {
        this(context, false);
    }

    public ExoPlayer(Context context, boolean isLivePlayback) {
        super(context);
        // A VOD player must not run live-output stall monitoring.
        activeLivePlayback = isLivePlayback;
        DefaultLoadControl.Builder loadControlBuilder = new DefaultLoadControl.Builder();
        if (isLivePlayback) {
            // Match MyTV's live LoadControl timing policy:
            // start/rebuffer immediately, cap prefetch at 30s, and retain no back buffer.
            // VOD keeps Media3's standard defaults.
            loadControlBuilder.setBufferDurationsMs(0, 30_000, 0, 0);
            loadControlBuilder.setBackBuffer(0, false);
        } else {
            loadControlBuilder.setBufferDurationsMs(
                    DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                    DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                    DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
                    DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS);
        }
        setLoadControl(loadControlBuilder.build());
        setRenderersFactory(buildRenderersFactory(context, isLivePlayback, false));
        if (isLivePlayback) {
            // Match MyTV's live track-selection defaults: don't impose a 1080p cap
            // and select the highest supported rendition when a source exposes variants.
            DefaultTrackSelector liveTrackSelector = new DefaultTrackSelector(context);
            DefaultTrackSelector.Parameters.Builder liveParameters = liveTrackSelector.buildUponParameters()
                    .setMaxVideoSize(Integer.MAX_VALUE, Integer.MAX_VALUE)
                    .setForceHighestSupportedBitrate(true);
            Locale systemLocale = Locale.getDefault();
            if (systemLocale != null && !systemLocale.getLanguage().isEmpty()) {
                String systemLanguage = systemLocale.toLanguageTag();
                liveParameters.setPreferredAudioLanguages(systemLanguage);
                liveParameters.setPreferredTextLanguages(systemLanguage);
            }
            liveParameters.setSelectUndeterminedTextLanguage(true);
            liveTrackSelector.setParameters(liveParameters.build());
            setTrackSelector(liveTrackSelector);
        }
        memory = AudioTrackMemory.getInstance(context);
    }

    @Override
    public void initPlayer() {
        videoDecoderName = null;
        videoDecoderMimeType = null;
        videoInputFormat = null;
        videoDecoderHardwareAccelerated = null;
        super.initPlayer();
        bufferingHandler = new Handler(mInternalPlayer.getApplicationLooper());
        mInternalPlayer.addAnalyticsListener(new AnalyticsListener() {
            @Override
            public void onVideoInputFormatChanged(AnalyticsListener.EventTime eventTime, Format format,
                    androidx.media3.exoplayer.DecoderReuseEvaluation decoderReuseEvaluation) {
                videoInputFormat = format;
                videoDecoderMimeType = format == null ? null : format.sampleMimeType;
                scheduleLiveVideoStartupTimeout();
                String reuseResult = decoderReuseEvaluation == null
                        ? "unknown" : String.valueOf(decoderReuseEvaluation.result);
                int reuseDiscardReasons = decoderReuseEvaluation == null
                        ? -1 : decoderReuseEvaluation.discardReasons;
                LOG.i("echo-exo-video-decoder-reuse result=" + reuseResult
                        + ", discardReasons=" + reuseDiscardReasons
                        + ", initData=" + ExpandableMediaCodecVideoRenderer.summarizeInitializationData(format)
                        + ", codecs=" + (format == null ? "unknown" : format.codecs)
                        + ", format=" + format);
                String decoderName = videoDecoderName;
                if (decoderName != null && videoDecoderMimeType != null) {
                    classifyVideoDecoder(decoderName, videoDecoderMimeType);
                }
                LOG.i("echo-exo-video-input-format mime=" + videoDecoderMimeType
                        + ", decoder=" + (decoderName == null ? "unknown" : decoderName)
                        + ", hardware=" + (videoDecoderHardwareAccelerated == null
                                ? "unknown" : videoDecoderHardwareAccelerated.toString()));
            }

            @Override
            public void onVideoDecoderInitialized(AnalyticsListener.EventTime eventTime, String decoderName,
                                                  long initializedTimestampMs, long initializationDurationMs) {
                videoDecoderName = decoderName;
                videoDecoderHardwareAccelerated = null;
                Format activeVideoFormat = videoInputFormat;
                if (activeVideoFormat == null && mInternalPlayer != null) {
                    activeVideoFormat = mInternalPlayer.getVideoFormat();
                }
                if (activeVideoFormat != null && activeVideoFormat.sampleMimeType != null) {
                    videoDecoderMimeType = activeVideoFormat.sampleMimeType;
                    classifyVideoDecoder(decoderName, activeVideoFormat.sampleMimeType);
                } else {
                    LOG.i("echo-exo-video-decoder-format-missing name=" + decoderName
                            + ", awaiting-input-format=true");
                }
                LOG.i("echo-exo-video-decoder-initialized name=" + decoderName
                        + ", mime=" + (videoDecoderMimeType == null ? "unknown" : videoDecoderMimeType)
                        + ", hardware=" + (videoDecoderHardwareAccelerated == null
                                ? "unknown" : videoDecoderHardwareAccelerated.toString())
                        + ", initializationMs=" + initializationDurationMs);
                OnVideoDecoderInitializedListener listener = videoDecoderInitializedListener;
                if (listener != null) {
                    listener.onVideoDecoderInitialized(decoderName);
                }
            }

            @Override
            public void onAudioInputFormatChanged(AnalyticsListener.EventTime eventTime, Format format,
                    androidx.media3.exoplayer.DecoderReuseEvaluation decoderReuseEvaluation) {
                String reuseResult = decoderReuseEvaluation == null
                        ? "unknown" : String.valueOf(decoderReuseEvaluation.result);
                int reuseDiscardReasons = decoderReuseEvaluation == null
                        ? -1 : decoderReuseEvaluation.discardReasons;
                Format previousAudioFormat = audioInputFormat;
                audioInputFormat = format;
                long elapsedSinceSourceMs = liveAudioDataSourceStartRealtimeMs == C.TIME_UNSET
                        ? -1 : SystemClock.elapsedRealtime() - liveAudioDataSourceStartRealtimeMs;
                LOG.i("echo-exo-audio-format-discovered elapsedSinceSourceMs=" + elapsedSinceSourceMs
                        + ", mime=" + (format == null ? "unknown" : format.sampleMimeType)
                        + ", sampleRate=" + (format == null ? -1 : format.sampleRate)
                        + ", channelCount=" + (format == null ? -1 : format.channelCount)
                        + ", codecs=" + (format == null ? "unknown" : format.codecs)
                        + ", format=" + format);
                LOG.i("echo-exo-audio-decoder-reuse result=" + reuseResult
                        + ", discardReasons=" + reuseDiscardReasons
                        + ", previousFormat=" + previousAudioFormat
                        + ", format=" + format);
            }

            @Override
            public void onAudioDecoderInitialized(AnalyticsListener.EventTime eventTime, String decoderName,
                                                  long initializedTimestampMs, long initializationDurationMs) {
                long elapsedSinceSourceMs = liveAudioDataSourceStartRealtimeMs == C.TIME_UNSET
                        ? -1 : SystemClock.elapsedRealtime() - liveAudioDataSourceStartRealtimeMs;
                LOG.i("echo-exo-audio-decoder-initialized name=" + decoderName
                        + ", initializationMs=" + initializationDurationMs
                        + ", elapsedSinceSourceMs=" + elapsedSinceSourceMs);
            }

            @Override
            public void onAudioDecoderReleased(AnalyticsListener.EventTime eventTime, String decoderName) {
                long elapsedSinceSourceMs = liveAudioDataSourceStartRealtimeMs == C.TIME_UNSET
                        ? -1 : SystemClock.elapsedRealtime() - liveAudioDataSourceStartRealtimeMs;
                LOG.i("echo-exo-audio-decoder-released name=" + decoderName
                        + ", elapsedSinceSourceMs=" + elapsedSinceSourceMs);
            }

            @Override
            public void onAudioEnabled(AnalyticsListener.EventTime eventTime, DecoderCounters counters) {
                if (!activeLivePlayback || liveAudioRendererEnabledLogged) return;
                liveAudioRendererEnabledLogged = true;
                long elapsedSinceSourceMs = liveAudioDataSourceStartRealtimeMs == C.TIME_UNSET
                        ? -1 : SystemClock.elapsedRealtime() - liveAudioDataSourceStartRealtimeMs;
                LOG.i("echo-exo-live-audio-renderer-enabled elapsedSinceSourceMs=" + elapsedSinceSourceMs
                        + ", audioFormat=" + audioInputFormat);
            }

            @Override
            public void onAudioTrackInitialized(AnalyticsListener.EventTime eventTime,
                                                AudioSink.AudioTrackConfig audioTrackConfig) {
                if (!activeLivePlayback || liveAudioTrackInitializedLogged) return;
                liveAudioTrackInitializedLogged = true;
                long elapsedSinceSourceMs = liveAudioDataSourceStartRealtimeMs == C.TIME_UNSET
                        ? -1 : SystemClock.elapsedRealtime() - liveAudioDataSourceStartRealtimeMs;
                LOG.i("echo-exo-live-audio-track-initialized elapsedSinceSourceMs=" + elapsedSinceSourceMs
                        + ", audioTrackConfig=" + audioTrackConfig);
            }

            @Override
            public void onAudioUnderrun(AnalyticsListener.EventTime eventTime, int bufferSize,
                                        long bufferSizeMs, long elapsedSinceLastFeedMs) {
                if (!activeLivePlayback) return;
                LOG.i("echo-exo-live-audio-underrun bufferSize=" + bufferSize
                        + ", bufferSizeMs=" + bufferSizeMs
                        + ", elapsedSinceLastFeedMs=" + elapsedSinceLastFeedMs
                        + ", audioFormat=" + audioInputFormat);
            }

            @Override
            public void onAudioPositionAdvancing(AnalyticsListener.EventTime eventTime,
                                                 long playoutStartSystemTimeMs) {
                if (!activeLivePlayback || liveAudioPositionAdvancingLogged) return;
                liveAudioPositionAdvancingLogged = true;
                long elapsedSinceSourceMs = liveAudioDataSourceStartRealtimeMs == C.TIME_UNSET
                        ? -1 : SystemClock.elapsedRealtime() - liveAudioDataSourceStartRealtimeMs;
                LOG.i("echo-exo-live-audio-start elapsedMs=" + elapsedSinceSourceMs
                        + ", playoutStartSystemTimeMs=" + playoutStartSystemTimeMs
                        + ", audioFormat=" + audioInputFormat);
            }
        });
        mInternalPlayer.addListener(new Player.Listener() {
            @Override
            public void onTracksChanged(Tracks tracks) {
                loadDefaultSubtitleTrackBeforeReady();
            }

            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (playbackState == Player.STATE_READY) {
                    defaultSubtitleTrackSelectionClosed = true;
                    vodPlaybackReady = !activeLivePlayback && !mInternalPlayer.isCurrentMediaItemLive()
                            && mInternalPlayer.isCurrentMediaItemSeekable() && mInternalPlayer.getDuration() > 0;
                    if (bufferingRecoveryAttempted && bufferingRecoveryReadyPosition == C.TIME_UNSET) {
                        bufferingRecoveryReadyPosition = mInternalPlayer.getCurrentPosition();
                    }
                } else if (playbackState == Player.STATE_BUFFERING && shouldCheckBuffering()) {
                    logBufferingDecoders("start");
                }
                scheduleBufferingCheck();
                scheduleLiveVideoStartupTimeout();
                scheduleLiveVideoStallCheck();
                scheduleLiveBufferingRecovery();
            }

            @Override
            public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
                scheduleBufferingCheck();
                scheduleLiveVideoStartupTimeout();
                scheduleLiveVideoStallCheck();
                scheduleLiveBufferingRecovery();
            }

            @Override
            public void onPlaybackSuppressionReasonChanged(int playbackSuppressionReason) {
                scheduleBufferingCheck();
                scheduleLiveVideoStartupTimeout();
                scheduleLiveVideoStallCheck();
                scheduleLiveBufferingRecovery();
            }

            @Override
            public void onCues(CueGroup cueGroup) {
                OnCuesListener listener = onCuesListener;
                if (listener != null) {
                    listener.onCues(cueGroup.cues);
                }
            }
        });
        LOG.i("echo-exo-cues-listener-ready");
    }

    @Override
    public void setLiveStream(boolean liveStream) {
        // LivePlayActivity creates this player for every IPTV channel, including HTTP/HLS
        // URLs which the generic VideoView URL heuristic cannot identify as live.
        super.setLiveStream(liveStream || activeLivePlayback);
    }

    @Override
    public void setDataSource(String path, Map<String, String> headers) {
        resetBufferingRecovery();
        resetLiveVideoRecovery();
        liveVideoFirstFrameRendered = false;
        liveDataSourceStartRealtimeMs = SystemClock.elapsedRealtime();
        liveAudioDataSourceStartRealtimeMs = liveDataSourceStartRealtimeMs;
        liveAudioPositionAdvancingLogged = false;
        liveAudioRendererEnabledLogged = false;
        liveAudioTrackInitializedLogged = false;
        defaultSubtitleTrackSelected = false;
        defaultSubtitleTrackSelectionClosed = false;
        LOG.i("echo-exo-live-source-start realtimeMs=" + liveDataSourceStartRealtimeMs);
        super.setDataSource(path, headers);
    }

    @Override
    public void setSurface(Surface surface) {
        videoSurface = surface;
        super.setSurface(surface);
    }

    @Override
    public void onPlayerError(PlaybackException error) {
        MediaCodecRenderer.DecoderInitializationException decoderError =
                findDecoderInitializationException(error);
        String mimeType = decoderError == null ? null : decoderError.mimeType;
        boolean audioFailed = mimeType != null && MimeTypes.isAudio(mimeType);
        boolean videoFailed = mimeType != null && MimeTypes.isVideo(mimeType);

        if ((audioFailed && !softDecodeAudioFallback)
                || (videoFailed && !softDecodeVideoFallback)) {
            if (audioFailed) softDecodeAudioFallback = true;
            if (videoFailed) softDecodeVideoFallback = true;
            LOG.i("echo-exo-decoder-soft-fallback mime=" + mimeType
                    + ", audio=" + audioFailed + ", video=" + videoFailed
                    + ", ffmpeg=" + (softDecodeAudioFallback ? "preferred" : "unchanged"));
            try {
                rebuildPlayerForDecoderFallback();
                return;
            } catch (RuntimeException rebuildError) {
                LOG.i("echo-exo-decoder-soft-fallback-rebuild-failed:"
                        + rebuildError.getClass().getSimpleName());
            }
        }
        super.onPlayerError(error);
    }

    @Nullable
    private MediaCodecRenderer.DecoderInitializationException findDecoderInitializationException(
            Throwable error) {
        Throwable cause = error;
        while (cause != null) {
            if (cause instanceof MediaCodecRenderer.DecoderInitializationException) {
                return (MediaCodecRenderer.DecoderInitializationException) cause;
            }
            cause = cause.getCause();
        }
        return null;
    }

    /**
     * Rebuild only after a decoder initialization failure. The normal channel-switch path
     * continues to reuse the same player, renderer instances and Surface.
     */
    private void rebuildPlayerForDecoderFallback() {
        if (mInternalPlayer == null || mMediaSource == null) {
            throw new IllegalStateException("player or media source unavailable");
        }
        final boolean playWhenReady = mInternalPlayer.getPlayWhenReady();
        final float volume = mInternalPlayer.getVolume();
        final int repeatMode = mInternalPlayer.getRepeatMode();
        final float speed = getSpeed();

        resetBufferingRecovery();
        resetLiveVideoRecovery();
        bufferingHandler = null;

        // A released MediaSource should not be carried into a newly-created player.
        // Recreate it from the original URL/headers, preserving an HLS retry if one was used.
        if (currentPlayPath != null) {
            boolean wasHlsSource = mMediaSource.getClass().getName().toLowerCase(Locale.US).contains("hls");
            mMediaSource = wasHlsSource
                    ? mMediaSourceHelper.getHlsMediaSource(currentPlayPath, currentHeaders)
                    : mMediaSourceHelper.getMediaSource(currentPlayPath, currentHeaders);
            LOG.i("echo-exo-fallback-source-recreated hls=" + wasHlsSource
                    + ", source=" + mMediaSource.getClass().getSimpleName());
        }
        setRenderersFactory(buildRenderersFactory(mAppContext, activeLivePlayback, softDecodeAudioFallback));

        // Call the base release directly so the public decoder listener survives this
        // one-time fallback rebuild.
        super.release();
        initPlayer();
        if (mInternalPlayer == null) {
            throw new IllegalStateException("player recreation failed");
        }
        mInternalPlayer.setVolume(volume);
        mInternalPlayer.setRepeatMode(repeatMode);
        if (speed != 1f) setSpeed(speed);
        if (videoSurface != null && videoSurface.isValid()) {
            setSurface(videoSurface);
        }
        prepareAsync();
        mInternalPlayer.setPlayWhenReady(playWhenReady);
    }

    @Override
    public void onRenderedFirstFrame() {
        if (!liveVideoFirstFrameRendered) {
            long firstFrameRealtimeMs = SystemClock.elapsedRealtime();
            long elapsedMs = liveDataSourceStartRealtimeMs == C.TIME_UNSET
                    ? -1 : firstFrameRealtimeMs - liveDataSourceStartRealtimeMs;
            LOG.i("echo-exo-live-first-frame elapsedMs=" + elapsedMs
                    + ", realtimeMs=" + firstFrameRealtimeMs
                    + ", format=" + (videoInputFormat == null ? "unknown" : videoInputFormat));
            liveDataSourceStartRealtimeMs = C.TIME_UNSET;
        }
        liveVideoFirstFrameRendered = true;
        if (bufferingHandler != null) {
            bufferingHandler.removeCallbacks(liveVideoStartupTimeout);
        }
        resetLiveVideoStallSample();
        scheduleLiveVideoStallCheck();
        scheduleLiveBufferingRecovery();
        super.onRenderedFirstFrame();
    }

    private boolean shouldCheckBuffering() {
        return mInternalPlayer != null && mMediaSource != null && vodPlaybackReady
                && mInternalPlayer.getPlaybackState() == Player.STATE_BUFFERING
                && mInternalPlayer.getPlayWhenReady()
                && mInternalPlayer.getPlaybackSuppressionReason() == Player.PLAYBACK_SUPPRESSION_REASON_NONE
                && !activeLivePlayback && !mInternalPlayer.isCurrentMediaItemLive();
    }

    private void scheduleBufferingCheck() {
        if (bufferingHandler == null) return;
        bufferingHandler.removeCallbacks(bufferingTimeout);
        if (!shouldCheckBuffering()) return;
        bufferingPosition = mInternalPlayer.getCurrentPosition();
        // READY 可能只短暂出现，必须在 READY 之后实际推进进度，才重置恢复次数。
        if (bufferingRecoveryAttempted && bufferingRecoveryReadyPosition != C.TIME_UNSET
                && bufferingPosition - bufferingRecoveryReadyPosition >= RECOVERY_SUCCESS_PROGRESS_MS) {
            LOG.i("echo-exo-buffering-recovery-succeeded readyPosition=" + bufferingRecoveryReadyPosition
                    + ", position=" + bufferingPosition);
            bufferingRecoveryAttempted = false;
            bufferingRecoveryReadyPosition = C.TIME_UNSET;
        }
        bufferingBufferedPosition = mInternalPlayer.getBufferedPosition();
        bufferingHandler.postDelayed(bufferingTimeout, BUFFERING_TIMEOUT_MS);
    }

    private void resetBufferingRecovery() {
        if (bufferingHandler != null) bufferingHandler.removeCallbacks(bufferingTimeout);
        vodPlaybackReady = false;
        bufferingRecoveryAttempted = false;
        bufferingRecoveryReadyPosition = C.TIME_UNSET;
    }


    public String getVideoDecoderName() {
        return videoDecoderName;
    }

    private void classifyVideoDecoder(String decoderName, String mimeType) {
        if (decoderName == null || mimeType == null) return;
        videoDecoderHardwareAccelerated = null;
        String lowerName = decoderName.toLowerCase(java.util.Locale.US);
        // Codec names are authoritative for the platform software decoders on legacy Android.
        if (lowerName.startsWith("omx.google.")
                || lowerName.startsWith("c2.google.")
                || lowerName.startsWith("c2.android.")
                || lowerName.startsWith("omx.ffmpeg.")
                || lowerName.startsWith("c2.ffmpeg.")) {
            videoDecoderHardwareAccelerated = false;
            LOG.i("echo-exo-video-decoder-classified name=" + decoderName
                    + ", classification=software-by-name, mime=" + mimeType
                    + ", api=" + android.os.Build.VERSION.SDK_INT);
            return;
        }
        try {
            List<MediaCodecInfo> decoders = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, false, false);
            for (MediaCodecInfo decoder : decoders) {
                if (decoderName.equalsIgnoreCase(decoder.name)) {
                    // Media3 derives softwareOnly on API 19-28 from codec naming/vendor
                    // heuristics; hardwareAccelerated is only authoritative from API 29.
                    boolean softwareOnly = decoder.softwareOnly;
                    if (android.os.Build.VERSION.SDK_INT < 29) {
                        videoDecoderHardwareAccelerated = !softwareOnly;
                    } else {
                        videoDecoderHardwareAccelerated = decoder.hardwareAccelerated && !softwareOnly;
                    }
                    LOG.i("echo-exo-video-decoder-classified name=" + decoderName
                            + ", hardwareAccelerated=" + decoder.hardwareAccelerated
                            + ", softwareOnly=" + softwareOnly
                            + ", vendor=" + decoder.vendor
                            + ", classification=" + (Boolean.TRUE.equals(videoDecoderHardwareAccelerated)
                                    ? "hardware" : "software")
                            + ", mime=" + mimeType
                            + ", api=" + android.os.Build.VERSION.SDK_INT);
                    return;
                }
            }
            LOG.i("echo-exo-video-decoder-classification-unmatched name=" + decoderName
                    + ", mime=" + mimeType + ", api=" + android.os.Build.VERSION.SDK_INT);
        } catch (MediaCodecUtil.DecoderQueryException queryError) {
            LOG.i("echo-exo-video-decoder-classification-failed:"
                    + queryError.getClass().getSimpleName());
        }
    }

    public String getVideoDecoderMimeType() {
        return videoDecoderMimeType;
    }

    public boolean hasVideoDecoderInitialized() {
        return videoDecoderName != null && !videoDecoderName.trim().isEmpty();
    }

    public boolean isVideoDecoderTypeKnown() {
        return videoDecoderHardwareAccelerated != null;
    }

    public boolean isUsingHardwareVideoDecoder() {
        return Boolean.TRUE.equals(videoDecoderHardwareAccelerated);
    }

    public void setOnVideoDecoderInitializedListener(OnVideoDecoderInitializedListener listener) {
        videoDecoderInitializedListener = listener;
        String decoderName = videoDecoderName;
        if (listener != null && decoderName != null && !decoderName.trim().isEmpty()) {
            listener.onVideoDecoderInitialized(decoderName);
        }
    }

    public boolean isUsingSoftwareVideoDecoder() {
        String name = videoDecoderName;
        if (name == null) return false;
        String lowerName = name.toLowerCase(java.util.Locale.US);
        return lowerName.startsWith("omx.google.")
                || lowerName.startsWith("c2.google.")
                || lowerName.startsWith("c2.android.")
                || lowerName.startsWith("omx.ffmpeg.")
                || lowerName.startsWith("c2.ffmpeg.");
    }

    private boolean shouldCheckLiveVideoStartup() {
        if (!activeLivePlayback || liveVideoFirstFrameRendered || liveVideoRecoveryAttempted
                || mInternalPlayer == null || mMediaSource == null
                || !mInternalPlayer.getPlayWhenReady()
                || mInternalPlayer.getPlaybackSuppressionReason() != Player.PLAYBACK_SUPPRESSION_REASON_NONE
                || mInternalPlayer.getVideoFormat() == null) {
            return false;
        }
        int state = mInternalPlayer.getPlaybackState();
        return state == Player.STATE_BUFFERING || state == Player.STATE_READY;
    }

    private void scheduleLiveVideoStartupTimeout() {
        if (bufferingHandler == null) return;
        bufferingHandler.removeCallbacks(liveVideoStartupTimeout);
        if (shouldCheckLiveVideoStartup()) {
            bufferingHandler.postDelayed(liveVideoStartupTimeout, LIVE_VIDEO_STARTUP_TIMEOUT_MS);
        }
    }

    private boolean shouldCheckLiveVideoOutput() {
        return activeLivePlayback && liveVideoFirstFrameRendered
                && mInternalPlayer != null && mMediaSource != null
                && mInternalPlayer.getPlaybackState() == Player.STATE_READY
                && mInternalPlayer.getPlayWhenReady()
                && mInternalPlayer.getPlaybackSuppressionReason() == Player.PLAYBACK_SUPPRESSION_REASON_NONE
                && mInternalPlayer.getVideoFormat() != null;
    }

    private boolean shouldCheckLiveBuffering() {
        return activeLivePlayback && liveVideoFirstFrameRendered
                && mInternalPlayer != null && mMediaSource != null
                && mInternalPlayer.getPlaybackState() == Player.STATE_BUFFERING
                && mInternalPlayer.getPlayWhenReady()
                && mInternalPlayer.getPlaybackSuppressionReason() == Player.PLAYBACK_SUPPRESSION_REASON_NONE;
    }

    private void scheduleLiveBufferingRecovery() {
        if (bufferingHandler == null) return;
        bufferingHandler.removeCallbacks(liveBufferingRecovery);
        if (!liveVideoRecoveryAttempted && shouldCheckLiveBuffering()) {
            bufferingHandler.postDelayed(liveBufferingRecovery, LIVE_BUFFERING_RECOVERY_TIMEOUT_MS);
        }
    }

    private void recoverLivePlaybackOnce() {
        if (liveVideoRecoveryAttempted || !activeLivePlayback || mInternalPlayer == null || mMediaSource == null) {
            return;
        }
        liveVideoRecoveryAttempted = true;
        if (bufferingHandler != null) {
            bufferingHandler.removeCallbacks(liveVideoStartupTimeout);
            bufferingHandler.removeCallbacks(liveVideoStallCheck);
            bufferingHandler.removeCallbacks(liveBufferingRecovery);
        }
        // Re-enter the current live window once; never seek to a stale live position.
        mInternalPlayer.setMediaSource(mMediaSource, C.TIME_UNSET);
        mInternalPlayer.prepare();
        mInternalPlayer.setPlayWhenReady(true);
    }

    private void scheduleLiveVideoStallCheck() {
        if (bufferingHandler == null) return;
        bufferingHandler.removeCallbacks(liveVideoStallCheck);
        if (shouldCheckLiveVideoOutput() && !liveVideoRecoveryAttempted) {
            bufferingHandler.postDelayed(liveVideoStallCheck, LIVE_VIDEO_STALL_CHECK_INTERVAL_MS);
        } else {
            resetLiveVideoStallSample();
        }
    }

    private void resetLiveVideoStallSample() {
        liveVideoRenderedBufferCount = -1;
        liveVideoLastRenderedAt = 0;
    }

    private void resetLiveVideoRecovery() {
        if (bufferingHandler != null) {
            bufferingHandler.removeCallbacks(liveVideoStartupTimeout);
            bufferingHandler.removeCallbacks(liveVideoStallCheck);
            bufferingHandler.removeCallbacks(liveBufferingRecovery);
        }
        liveVideoRecoveryAttempted = false;
        liveVideoFirstFrameRendered = false;
        resetLiveVideoStallSample();
    }

    private void logBufferingDecoders(String stage) {
        logBufferingDecoder(stage, "audio", mInternalPlayer.getAudioFormat(), mInternalPlayer.getAudioDecoderCounters());
        logBufferingDecoder(stage, "video", mInternalPlayer.getVideoFormat(), mInternalPlayer.getVideoDecoderCounters());
    }

    private void logBufferingDecoder(String stage, String type, Format format, DecoderCounters counters) {
        String counts = "none";
        if (counters != null) {
            counters.ensureUpdated();
            counts = "queued=" + counters.queuedInputBufferCount + ", rendered=" + counters.renderedOutputBufferCount
                    + ", skipped=" + counters.skippedOutputBufferCount + ", dropped=" + counters.droppedBufferCount;
        }
        LOG.i("echo-exo-buffering-decoder stage=" + stage + ", type=" + type
                + ", format=" + format + ", counters=" + counts);
    }

    @Override
    public void seekTo(long time) {
        bufferingRecoveryAttempted = false;
        bufferingRecoveryReadyPosition = C.TIME_UNSET;
        super.seekTo(time);
        scheduleBufferingCheck();
    }

    @Override
    public void reset() {
        resetBufferingRecovery();
        resetLiveVideoRecovery();
        super.reset();
    }

    @Override
    public void release() {
        resetBufferingRecovery();
        resetLiveVideoRecovery();
        videoDecoderInitializedListener = null;
        super.release();
        bufferingHandler = null;
    }

    private static String getDecoderNames(List<MediaCodecInfo> decoders) {
        StringBuilder names = new StringBuilder();
        for (MediaCodecInfo decoder : decoders) {
            if (names.length() > 0) names.append(',');
            names.append(decoder.name);
        }
        return names.length() == 0 ? "none" : names.toString();
    }

    private RenderersFactory buildRenderersFactory(Context context, boolean isLivePlayback,
                                                   boolean preferSoftwareAudio) {
        DefaultRenderersFactory factory = new SubtitleOffsetRenderersFactory(context, new SubtitleDelayProvider() {
            @Override
            public long getDelayUs() {
                return internalSubtitleDelayUs;
            }
        }, preferSoftwareAudio)
                .setEnableDecoderFallback(true)
                // Keep video extension renderers at normal priority. Audio fallback priority
                // is applied only in buildAudioRenderers(), not globally to video renderers.
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON);
        // Follow MyTV: use normal platform selection first. Only after a decoder
        // initialization failure do we prefer software for that specific track type.
        factory.setMediaCodecSelector(new MediaCodecSelector() {
            @Override
            public List<MediaCodecInfo> getDecoderInfos(String mimeType, boolean secure, boolean tunneling)
                    throws MediaCodecUtil.DecoderQueryException {
                boolean preferSoftware = (softDecodeAudioFallback && MimeTypes.isAudio(mimeType))
                        || (softDecodeVideoFallback && MimeTypes.isVideo(mimeType));
                List<MediaCodecInfo> decoders = (preferSoftware
                        ? MediaCodecSelector.PREFER_SOFTWARE
                        : MediaCodecSelector.DEFAULT).getDecoderInfos(mimeType, secure, tunneling);
                if (preferSoftware || "audio/mp4a-latm".equalsIgnoreCase(mimeType)
                        || "audio/aac-latm".equalsIgnoreCase(mimeType)
                        || "audio/mpeg".equalsIgnoreCase(mimeType)
                        || "audio/mpeg-l2".equalsIgnoreCase(mimeType)) {
                    LOG.i("echo-exo-decoder-select mime=" + mimeType
                            + ", policy=" + (preferSoftware ? "prefer-software" : "device-default")
                            + ", available=" + getDecoderNames(decoders));
                }
                return decoders;
            }
        });
        // Keep Media3's default asynchronous MediaCodec queueing, as MyTV does.
        // Do not globally disable it: throughput varies across TV SoCs and codec vendors.
        return factory;
    }

    public TrackInfo getTrackInfo() {
        TrackInfo data = new TrackInfo();
        MappingTrackSelector.MappedTrackInfo mappedInfo = trackSelector.getCurrentMappedTrackInfo();
        if (mappedInfo == null) return data;

        for (int rendererIndex = 0; rendererIndex < mappedInfo.getRendererCount(); rendererIndex++) {
            int type = mappedInfo.getRendererType(rendererIndex);
            if (type != C.TRACK_TYPE_AUDIO && type != C.TRACK_TYPE_VIDEO && type != C.TRACK_TYPE_TEXT) continue;

            TrackGroupArray groups = mappedInfo.getTrackGroups(rendererIndex);
            for (int groupIndex = 0; groupIndex < groups.length; groupIndex++) {
                TrackGroup group = groups.get(groupIndex);
                for (int trackIndex = 0; trackIndex < group.length; trackIndex++) {
                    Format fmt = group.getFormat(trackIndex);
                    if (type == C.TRACK_TYPE_TEXT && isUndeclaredClosedCaptionTrack(fmt)) continue;
                    String language = getLanguage(fmt);
                    String detail = type == C.TRACK_TYPE_VIDEO ? getVideoName(fmt) : getName(fmt);
                    TrackInfoBean bean = new TrackInfoBean();
                    bean.language = language;
                    bean.name = buildDisplayName(type == C.TRACK_TYPE_AUDIO ? "\u97f3\u8f68" : type == C.TRACK_TYPE_VIDEO ? "\u89c6\u8f68" : "\u5b57\u5e55",
                            type == C.TRACK_TYPE_AUDIO ? data.getAudio().size() + 1 : type == C.TRACK_TYPE_VIDEO ? data.getVideo().size() + 1 : data.getSubtitle().size() + 1,
                            language, detail);
                    bean.renderId = rendererIndex;
                    bean.trackGroupId = groupIndex;
                    bean.trackId = trackIndex;
                    bean.groupIndex = groupIndex;
                    bean.index = trackIndex;
                    bean.selected = isCurrentTrackSelected(fmt, type);
                    bean.bitmapSubtitle = type == C.TRACK_TYPE_TEXT && isBitmapSubtitle(fmt);

                    if (type == C.TRACK_TYPE_AUDIO) {
                        data.addAudio(bean);
                    } else if (type == C.TRACK_TYPE_VIDEO) {
                        data.addVideo(bean);
                    } else {
                        data.addSubtitle(bean);
                    }
                }
            }
        }
        return data;
    }

    public void setTrack(int groupIndex, int trackIndex, String playKey) {
        MappingTrackSelector.MappedTrackInfo mappedInfo = trackSelector.getCurrentMappedTrackInfo();
        setTrack(findAudioRendererIndex(mappedInfo), groupIndex, trackIndex, playKey);
    }

    public void setTrack(TrackInfoBean track, String playKey) {
        if (track == null) return;
        setTrack(track.renderId, track.trackGroupId, track.trackId, playKey);
    }

    private void setTrack(int rendererIndex, int groupIndex, int trackIndex, String playKey) {
        try {
            MappingTrackSelector.MappedTrackInfo mappedInfo = trackSelector.getCurrentMappedTrackInfo();
            if (mappedInfo == null) {
                LOG.i("echo-setTrack: MappedTrackInfo is null");
                return;
            }
            if (rendererIndex == C.INDEX_UNSET || rendererIndex < 0 || rendererIndex >= mappedInfo.getRendererCount()) {
                LOG.i("echo-setTrack: No renderer found");
                return;
            }

            TrackGroupArray groups = mappedInfo.getTrackGroups(rendererIndex);
            if (!isTrackIndexValid(groups, groupIndex, trackIndex)) {
                LOG.i("echo-setTrack: Invalid track index - group:" + groupIndex + ", track:" + trackIndex);
                return;
            }
            
            DefaultTrackSelector.Parameters.Builder builder = trackSelector.buildUponParameters();
            builder.setRendererDisabled(rendererIndex, false);
            builder.clearOverridesOfType(mappedInfo.getRendererType(rendererIndex));
            builder.setOverrideForType(new androidx.media3.common.TrackSelectionOverride(groups.get(groupIndex), trackIndex));
            trackSelector.setParameters(builder.build());

            if (mappedInfo.getRendererType(rendererIndex) == C.TRACK_TYPE_AUDIO && !playKey.isEmpty()) {
                memory.save(playKey, groupIndex, trackIndex);
            }
        } catch (Exception e) {
            LOG.i("echo-setTrack error: " + e.getMessage());
        }
    }

    public void loadDefaultTrack(String playKey) {
        Pair<Integer, Integer> pair = memory.exoLoad(playKey);
        if (pair == null) return;

        MappingTrackSelector.MappedTrackInfo mappedInfo = trackSelector.getCurrentMappedTrackInfo();
        if (mappedInfo == null) return;

        int audioRendererIndex = findAudioRendererIndex(mappedInfo);
        if (audioRendererIndex == C.INDEX_UNSET) return;

        setTrack(audioRendererIndex, pair.first, pair.second, "");
    }

    public void loadDefaultSubtitleTrack() {
        if (defaultSubtitleTrackSelected) return;
        TrackInfo trackInfo = getTrackInfo();
        List<TrackInfoBean> subtitles = trackInfo.getSubtitle();
        if (subtitles.isEmpty()) return;

        defaultSubtitleTrackSelected = true;
        TrackInfoBean target = subtitles.get(0);
        for (TrackInfoBean subtitle : subtitles) {
            if ("国语".equals(subtitle.language)) {
                target = subtitle;
                break;
            }
        }
        setTrack(target, "");
    }

    private void loadDefaultSubtitleTrackBeforeReady() {
        if (defaultSubtitleTrackSelectionClosed) return;
        loadDefaultSubtitleTrack();
    }

    public void setOnCuesListener(OnCuesListener listener) {
        onCuesListener = listener;
    }

    public void setInternalSubtitleDelay(int milliseconds) {
        internalSubtitleDelayUs = milliseconds * 1000L;
    }

    private int findAudioRendererIndex(MappingTrackSelector.MappedTrackInfo mappedInfo) {
        if (mappedInfo == null) return C.INDEX_UNSET;
        for (int i = 0; i < mappedInfo.getRendererCount(); i++) {
            if (mappedInfo.getRendererType(i) == C.TRACK_TYPE_AUDIO) {
                return i;
            }
        }
        return C.INDEX_UNSET;
    }

    private boolean isTrackIndexValid(TrackGroupArray groups, int groupIndex, int trackIndex) {
        if (groupIndex < 0 || groupIndex >= groups.length) return false;
        TrackGroup group = groups.get(groupIndex);
        return trackIndex >= 0 && trackIndex < group.length;
    }

    private boolean isBitmapSubtitle(Format format) {
        if (format == null || format.sampleMimeType == null) return false;
        String mimeType = format.sampleMimeType.toLowerCase();
        return mimeType.contains("pgs") || mimeType.contains("dvb") || mimeType.contains("vobsub");
    }

    private boolean isUndeclaredClosedCaptionTrack(Format format) {
        if (format == null || format.accessibilityChannel != Format.NO_VALUE) return false;
        return MimeTypes.APPLICATION_CEA608.equals(format.sampleMimeType)
                || MimeTypes.APPLICATION_CEA708.equals(format.sampleMimeType);
    }

    private boolean isCurrentTrackSelected(Format format, int trackType) {
        if (mInternalPlayer == null) return false;
        Tracks tracks = mInternalPlayer.getCurrentTracks();
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != trackType || !group.isSelected()) continue;
            for (int i = 0; i < group.length; i++) {
                if (group.isTrackSelected(i) && isSameFormat(format, group.getTrackFormat(i))) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isSameFormat(Format a, Format b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a.id != null && b.id != null && a.id.equals(b.id)) return true;
        return a.equals(b);
    }

    private static final Map<String, String> LANG_MAP = new HashMap<>();

    static {
        LANG_MAP.put("zh", "\u56fd\u8bed");
        LANG_MAP.put("zh-cn", "\u56fd\u8bed");
        LANG_MAP.put("cmn", "\u56fd\u8bed");
        LANG_MAP.put("chi", "\u56fd\u8bed");
        LANG_MAP.put("zho", "\u56fd\u8bed");
        LANG_MAP.put("chs", "\u56fd\u8bed");
        LANG_MAP.put("yue", "\u7ca4\u8bed");
        LANG_MAP.put("zh-hk", "\u7ca4\u8bed");
        LANG_MAP.put("zh-yue", "\u7ca4\u8bed");
        LANG_MAP.put("en", "\u82f1\u8bed");
        LANG_MAP.put("en-us", "\u82f1\u8bed");
        LANG_MAP.put("eng", "\u82f1\u8bed");
        LANG_MAP.put("ja", "\u65e5\u8bed");
        LANG_MAP.put("jpn", "\u65e5\u8bed");
        LANG_MAP.put("ko", "\u97e9\u8bed");
        LANG_MAP.put("kor", "\u97e9\u8bed");
        LANG_MAP.put("th", "\u6cf0\u8bed");
        LANG_MAP.put("tha", "\u6cf0\u8bed");
    }

    private String getLanguage(Format fmt) {
        String language = matchLanguage(fmt.language);
        if (!language.isEmpty()) {
            return language;
        }
        return matchLanguage((fmt.label == null ? "" : fmt.label) + " "
                + (fmt.id == null ? "" : fmt.id) + " "
                + (fmt.codecs == null ? "" : fmt.codecs));
    }

    private String matchLanguage(String text) {
        if (text == null) return "";
        String value = text.toLowerCase();
        String mapped = LANG_MAP.get(value);
        if (mapped != null) return mapped;
        if (value.contains("yue") || value.contains("cantonese") || value.contains("\u7ca4") || value.contains("\u5e7f\u4e1c")) {
            return "\u7ca4\u8bed";
        }
        if (value.contains("zh") || value.contains("chi") || value.contains("zho") || value.contains("chs")
                || value.contains("cht") || value.contains("cmn") || value.contains("\u4e2d")
                || value.contains("\u56fd\u8bed") || value.contains("\u666e\u901a\u8bdd")) {
            return "\u56fd\u8bed";
        }
        if (value.contains("en") || value.contains("eng") || value.contains("english") || value.contains("\u82f1")) {
            return "\u82f1\u8bed";
        }
        if (value.contains("ja") || value.contains("jpn") || value.contains("japanese") || value.contains("\u65e5")) {
            return "\u65e5\u8bed";
        }
        if (value.contains("ko") || value.contains("kor") || value.contains("korean") || value.contains("\u97e9")) {
            return "\u97e9\u8bed";
        }
        if (value.contains("tha") || value.contains("thai") || value.contains("th")) {
            return "\u6cf0\u8bed";
        }
        return "";
    }

    private String getName(Format fmt) {
        String channelLabel;
        if (fmt.channelCount <= 0) {
            channelLabel = "";
        } else if (fmt.channelCount == 1) {
            channelLabel = "\u5355\u58f0\u9053";
        } else if (fmt.channelCount == 2) {
            channelLabel = "\u7acb\u4f53\u58f0";
        } else {
            channelLabel = fmt.channelCount + " \u58f0\u9053";
        }

        String codec = "";
        if (fmt.codecs != null && !fmt.codecs.isEmpty()) {
            codec = fmt.codecs.toUpperCase();
        }
        if (fmt.sampleMimeType != null && fmt.sampleMimeType.contains("/")) {
            String mime = fmt.sampleMimeType.substring(fmt.sampleMimeType.indexOf('/') + 1);
            if (codec.isEmpty()) {
                codec = mime.toUpperCase();
            }
        }
        StringBuilder builder = new StringBuilder();
        appendPart(builder, fmt.label);
        appendPart(builder, codec);
        appendPart(builder, channelLabel);
        return builder.toString();
    }

    private String getVideoName(Format fmt) {
        StringBuilder builder = new StringBuilder();
        appendPart(builder, fmt.label);
        if (fmt.width > 0 && fmt.height > 0) {
            appendPart(builder, fmt.width + "x" + fmt.height);
        }
        if (fmt.codecs != null && !fmt.codecs.isEmpty()) {
            appendPart(builder, fmt.codecs.toUpperCase());
        } else if (fmt.sampleMimeType != null && fmt.sampleMimeType.contains("/")) {
            appendPart(builder, fmt.sampleMimeType.substring(fmt.sampleMimeType.indexOf('/') + 1).toUpperCase());
        }
        return builder.toString();
    }

    private String buildDisplayName(String prefix, int number, String language, String detail) {
        StringBuilder builder = new StringBuilder(prefix).append(number);
        if (language != null && !language.isEmpty()) {
            builder.append(" - ").append(language);
        }
        if (detail != null && !detail.isEmpty()) {
            builder.append(" ").append(detail);
        }
        return builder.toString();
    }

    private void appendPart(StringBuilder builder, String value) {
        if (value == null) return;
        String part = value.trim();
        if (part.isEmpty() || "und".equalsIgnoreCase(part) || "\u672a\u77e5".equals(part)) return;
        if (builder.length() > 0) {
            builder.append(" / ");
        }
        builder.append(part);
    }

    public interface OnCuesListener {
        void onCues(List<Cue> cues);
    }

    private interface SubtitleDelayProvider {
        long getDelayUs();
    }

    private static final class SubtitleOffsetRenderersFactory extends DefaultRenderersFactory {
        private final SubtitleDelayProvider subtitleDelayProvider;
        private final boolean preferSoftwareAudio;

        SubtitleOffsetRenderersFactory(Context context, SubtitleDelayProvider subtitleDelayProvider,
                                       boolean preferSoftwareAudio) {
            super(context);
            this.subtitleDelayProvider = subtitleDelayProvider;
            this.preferSoftwareAudio = preferSoftwareAudio;
        }

        @Override
        protected void buildAudioRenderers(Context context, int extensionRendererMode,
                                           MediaCodecSelector mediaCodecSelector,
                                           boolean enableDecoderFallback, AudioSink audioSink,
                                           Handler eventHandler, AudioRendererEventListener eventListener,
                                           ArrayList<Renderer> out) {
            int audioExtensionMode = preferSoftwareAudio
                    ? DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                    : extensionRendererMode;
            super.buildAudioRenderers(context, audioExtensionMode, mediaCodecSelector,
                    enableDecoderFallback, audioSink, eventHandler, eventListener, out);
        }

        @Override
        protected void buildVideoRenderers(Context context, int extensionRendererMode,
                                           MediaCodecSelector mediaCodecSelector,
                                           boolean enableDecoderFallback, Handler eventHandler,
                                           VideoRendererEventListener eventListener,
                                           long allowedVideoJoiningTimeMs, ArrayList<Renderer> out) {
            int firstRendererIndex = out.size();
            super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector,
                    enableDecoderFallback, eventHandler, eventListener, allowedVideoJoiningTimeMs, out);
            for (int i = firstRendererIndex; i < out.size(); i++) {
                if (out.get(i) instanceof MediaCodecVideoRenderer) {
                    MediaCodecVideoRenderer.Builder builder = new MediaCodecVideoRenderer.Builder(context)
                            .setCodecAdapterFactory(getCodecAdapterFactory())
                            .setMediaCodecSelector(mediaCodecSelector)
                            .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                            .setEnableDecoderFallback(enableDecoderFallback)
                            .setEventHandler(eventHandler)
                            .setEventListener(eventListener)
                            .setMaxDroppedFramesToNotify(
                                    DefaultRenderersFactory.MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY);
                    out.set(i, new ExpandableMediaCodecVideoRenderer(builder));
                    break;
                }
            }
        }

        @Override
        protected void buildTextRenderers(Context context, TextOutput output, Looper outputLooper,
                                          int extensionRendererMode, ArrayList<Renderer> out) {
            int firstRendererIndex = out.size();
            super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, out);
            for (int i = firstRendererIndex; i < out.size(); i++) {
                Renderer renderer = out.get(i);
                out.set(i, (Renderer) Proxy.newProxyInstance(Renderer.class.getClassLoader(),
                        new Class<?>[]{Renderer.class},
                        new SubtitleOffsetRendererHandler(renderer, subtitleDelayProvider)));
            }
        }
    }

    /** Uses MyTV's single-format codec size expansion to improve cross-channel decoder reuse. */
    private static final class ExpandableMediaCodecVideoRenderer extends MediaCodecVideoRenderer {
        private static final int EXPAND_CODEC_MAX_SIZE_MIN_LONG_EDGE_PX = 1280;
        private static final int[] STANDARD_LONG_EDGE_VIDEO_PX =
                new int[] {1920, 1600, 1440, 1280, 960, 854, 640, 540, 480};

        ExpandableMediaCodecVideoRenderer(MediaCodecVideoRenderer.Builder builder) {
            super(builder);
        }

        @Override
        protected CodecMaxValues getCodecMaxValues(MediaCodecInfo codecInfo, Format format,
                                                   Format[] streamFormats) {
            CodecMaxValues values = super.getCodecMaxValues(codecInfo, format, streamFormats);
            if (streamFormats.length != 1 || !codecInfo.adaptive
                    || Math.max(format.width, format.height) < EXPAND_CODEC_MAX_SIZE_MIN_LONG_EDGE_PX) {
                return values;
            }

            Point expandedSize = findExpandedCodecSize(codecInfo, format);
            if (expandedSize == null) return values;

            int maxWidth = Math.max(values.width, expandedSize.x);
            int maxHeight = Math.max(values.height, expandedSize.y);
            int maxInputSize = Math.max(values.inputSize,
                    MediaCodecVideoRenderer.getCodecMaxInputSize(codecInfo,
                            format.buildUpon().setWidth(maxWidth).setHeight(maxHeight).build()));
            return new CodecMaxValues(maxWidth, maxHeight, maxInputSize);
        }

        @Override
        protected MediaFormat getMediaFormat(Format format, String codecMimeType,
                                             CodecMaxValues codecMaxValues, float codecOperatingRate,
                                             boolean deviceNeedsNoPostProcessWorkaround,
                                             int tunnelingAudioSessionId) {
            MediaFormat mediaFormat = super.getMediaFormat(format, codecMimeType, codecMaxValues,
                    codecOperatingRate, deviceNeedsNoPostProcessWorkaround, tunnelingAudioSessionId);
            if (format.frameRate == Format.NO_VALUE) {
                String country = Locale.getDefault().getCountry();
                float fallbackFrameRate = isNtscBroadcastCountry(country) ? 29.97f : 25f;
                mediaFormat.setFloat(MediaFormat.KEY_FRAME_RATE, fallbackFrameRate);
                LOG.i("echo-exo-frame-rate-fallback country="
                        + (country == null || country.isEmpty() ? "unknown" : country)
                        + ", fps=" + fallbackFrameRate + ", format=" + format);
            }
            return mediaFormat;
        }

        private static String summarizeInitializationData(Format format) {
        if (format == null || format.initializationData == null || format.initializationData.isEmpty()) {
            return "count=0,bytes=0,hash=0";
        }
        int hash = 1;
        int totalBytes = 0;
        for (byte[] data : format.initializationData) {
            if (data == null) continue;
            totalBytes += data.length;
            for (byte value : data) {
                hash = 31 * hash + (value & 0xff);
            }
        }
        return "count=" + format.initializationData.size()
                + ",bytes=" + totalBytes
                + ",hash=" + Integer.toHexString(hash);
    }

    private static boolean isNtscBroadcastCountry(String country) {
            if (country == null) return false;
            switch (country.toUpperCase(Locale.US)) {
                case "JP": case "KR": case "PH": case "TW":
                case "US": case "CA": case "MX":
                case "BZ": case "CR": case "SV": case "GT": case "HN": case "NI": case "PA":
                case "AG": case "BS": case "BB": case "CU": case "DM": case "DO": case "GD":
                case "HT": case "JM": case "KN": case "LC": case "VC": case "TT":
                case "BR": case "CL": case "PE": case "BO": case "EC": case "VE": case "CO":
                case "SR": case "GY":
                case "MH": case "NR": case "PW":
                    return true;
                default:
                    return false;
            }
        }

        @Nullable
        private static Point findExpandedCodecSize(MediaCodecInfo codecInfo, Format format) {
            boolean verticalVideo = format.height > format.width;
            int formatLongEdge = verticalVideo ? format.height : format.width;
            int formatShortEdge = verticalVideo ? format.width : format.height;
            float aspectRatio = (float) formatShortEdge / formatLongEdge;

            for (int longEdge : STANDARD_LONG_EDGE_VIDEO_PX) {
                int shortEdge = (int) (longEdge * aspectRatio);
                if (longEdge <= formatLongEdge || shortEdge <= formatShortEdge) return null;

                Point alignedSize = codecInfo.alignVideoSize(
                        verticalVideo ? shortEdge : longEdge,
                        verticalVideo ? longEdge : shortEdge);
                if (alignedSize != null
                        && codecInfo.isVideoSizeAndRateSupported(
                                alignedSize.x, alignedSize.y, format.frameRate)) {
                    return alignedSize;
                }
            }
            return null;
        }

        @Override
        protected boolean codecNeedsSetOutputSurfaceWorkaround(String name) {
            String manufacturer = Build.MANUFACTURER;
            boolean affectedDevice = manufacturer != null && manufacturer.equalsIgnoreCase("TPV");
            String lowerName = name == null ? "" : name.toLowerCase(java.util.Locale.US);
            boolean affectedCodec = lowerName.startsWith("omx.amlogic.")
                    || lowerName.startsWith("c2.amlogic.")
                    || lowerName.startsWith("omx.nvt.")
                    || lowerName.startsWith("c2.nvt.");
            boolean deviceDefault = affectedDevice || affectedCodec;
            boolean recreateCompat = deviceDefault;
            try {
                recreateCompat = Hawk.get(SURFACE_RECREATE_COMPAT_KEY, deviceDefault);
            } catch (RuntimeException ignored) {
                // Keep the device-derived default if persistent settings are unavailable.
            }
            if (recreateCompat) {
                LOG.i("echo-exo-surface-recreate-compat manufacturer=" + manufacturer
                        + ", codec=" + name + ", source=" + (deviceDefault ? "device-default" : "user-enabled"));
            }
            // Preserve Media3's built-in device workarounds even when the app-specific
            // compatibility preference is disabled.
            return recreateCompat || super.codecNeedsSetOutputSurfaceWorkaround(name);
        }
    }

    private static final class SubtitleOffsetRendererHandler implements InvocationHandler {
        private final Renderer renderer;
        private final SubtitleDelayProvider subtitleDelayProvider;

        SubtitleOffsetRendererHandler(Renderer renderer, SubtitleDelayProvider subtitleDelayProvider) {
            this.renderer = renderer;
            this.subtitleDelayProvider = subtitleDelayProvider;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            Object[] invokeArgs = args;
            if ("render".equals(method.getName()) && args != null && args.length > 0
                    && args[0] instanceof Long) {
                invokeArgs = args.clone();
                long positionUs = (Long) invokeArgs[0];
                invokeArgs[0] = Math.max(0, positionUs - subtitleDelayProvider.getDelayUs());
            }
            try {
                return method.invoke(renderer, invokeArgs);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }
    }
}
