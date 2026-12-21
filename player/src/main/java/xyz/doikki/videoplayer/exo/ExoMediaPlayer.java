package xyz.doikki.videoplayer.exo;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.os.SystemClock;
import android.os.Handler;
import android.os.Looper;
import android.net.Uri;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;

import androidx.annotation.NonNull;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.DefaultLoadControl;
import com.google.android.exoplayer2.DefaultRenderersFactory;
import com.google.android.exoplayer2.LoadControl;
import com.google.android.exoplayer2.PlaybackException;
import com.google.android.exoplayer2.Format;
import com.google.android.exoplayer2.decoder.DecoderReuseEvaluation;
import com.google.android.exoplayer2.PlaybackParameters;
import com.google.android.exoplayer2.Player;
import com.google.android.exoplayer2.RenderersFactory;
import com.google.android.exoplayer2.SimpleExoPlayer;
import com.google.android.exoplayer2.analytics.AnalyticsListener;
import com.google.android.exoplayer2.analytics.DefaultAnalyticsCollector;
import com.google.android.exoplayer2.source.LoadEventInfo;
import com.google.android.exoplayer2.source.MediaLoadData;
import com.google.android.exoplayer2.Tracks;
import com.google.android.exoplayer2.source.DefaultMediaSourceFactory;
import com.google.android.exoplayer2.source.MediaSource;
import com.google.android.exoplayer2.trackselection.DefaultTrackSelector;
import com.google.android.exoplayer2.trackselection.MappingTrackSelector;
import com.google.android.exoplayer2.trackselection.TrackSelector;
import com.google.android.exoplayer2.upstream.DefaultBandwidthMeter;
import com.google.android.exoplayer2.util.Clock;
import com.google.android.exoplayer2.util.EventLogger;
import com.google.android.exoplayer2.video.VideoSize;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import xyz.doikki.videoplayer.player.AbstractPlayer;
import xyz.doikki.videoplayer.player.VideoViewManager;
import xyz.doikki.videoplayer.util.PlayerUtils;

public class ExoMediaPlayer extends AbstractPlayer implements Player.Listener {

    protected Context mAppContext;
    protected SimpleExoPlayer mInternalPlayer;
    protected MediaSource mMediaSource;
    protected ExoMediaSourceHelper mMediaSourceHelper;

    private PlaybackParameters mSpeedPlaybackParameters;

    private boolean mIsPreparing;

    private LoadControl mLoadControl;
    private RenderersFactory mRenderersFactory;
    protected TrackSelector mTrackSelector;

    protected DefaultTrackSelector trackSelector;

    protected String currentPlayPath;
    protected Map<String, String> currentHeaders;
    private boolean mRetriedAsHls;

    // Live tune diagnostics: observation only; does not change buffering or playback policy.
    private static final AtomicInteger NEXT_DIAGNOSTIC_PLAYER_ID = new AtomicInteger();
    private final int diagnosticPlayerId = NEXT_DIAGNOSTIC_PLAYER_ID.incrementAndGet();
    private final Handler diagnosticHandler = new Handler(Looper.getMainLooper());
    private final Runnable diagnosticSampler = new Runnable() {
        @Override public void run() {
            if (mInternalPlayer == null) return;
            logTuneEvent("buffer_sample", "state=" + playbackStateName(mInternalPlayer.getPlaybackState())
                    + " " + playbackMetrics(""));
            diagnosticHandler.postDelayed(this, 1000L);
        }
    };
    private int diagnosticSourceId;
    private long diagnosticSourceStartMs;
    private boolean diagnosticFirstFrameLogged;
    private final Map<String, DiagnosticLoadContext> diagnosticLoadContexts = new HashMap<>();
    private final Map<Long, DiagnosticLoadContext> diagnosticLoadTasks = new HashMap<>();

    private static final class DiagnosticLoadContext {
        final int sourceId;
        final long sourceStartMs;

        DiagnosticLoadContext(int sourceId, long sourceStartMs) {
            this.sourceId = sourceId;
            this.sourceStartMs = sourceStartMs;
        }
    }

    private final AnalyticsListener tuneAnalyticsListener = new AnalyticsListener() {
        @Override
        public void onLoadStarted(EventTime eventTime, LoadEventInfo loadEventInfo, MediaLoadData mediaLoadData) {
            String uri = loadEventInfo.dataSpec.uri.toString();
            DiagnosticLoadContext context = diagnosticLoadContexts.get(diagnosticUriKey(uri));
            if (context != null) {
                diagnosticLoadTasks.put(loadEventInfo.taskId, context);
            }
            logLoadTuneEvent("load_started", uri, loadEventInfo.taskId,
                    "dataType=" + mediaLoadData.dataType
                    + " mediaStartMs=" + mediaLoadData.mediaStartTimeMs
                    + " mediaEndMs=" + mediaLoadData.mediaEndTimeMs);
        }

        @Override
        public void onLoadCanceled(EventTime eventTime, LoadEventInfo loadEventInfo, MediaLoadData mediaLoadData) {
            String uri = loadEventInfo.dataSpec.uri.toString();
            logLoadTuneEvent("load_canceled", uri, loadEventInfo.taskId,
                    "dataType=" + mediaLoadData.dataType
                    + " bytes=" + loadEventInfo.bytesLoaded
                    + " loadMs=" + loadEventInfo.loadDurationMs);
            clearDiagnosticLoadContext(uri, loadEventInfo.taskId);
        }

        @Override
        public void onIsLoadingChanged(EventTime eventTime, boolean isLoading) {
            logTuneEvent("is_loading_changed", playbackMetrics("isLoading=" + isLoading));
        }

        @Override
        public void onLoadCompleted(EventTime eventTime, LoadEventInfo loadEventInfo, MediaLoadData mediaLoadData) {
            String uri = loadEventInfo.dataSpec.uri.toString();
            logLoadTuneEvent("load_completed", uri, loadEventInfo.taskId,
                    "dataType=" + mediaLoadData.dataType
                    + " bytes=" + loadEventInfo.bytesLoaded
                    + " loadMs=" + loadEventInfo.loadDurationMs);
            clearDiagnosticLoadContext(uri, loadEventInfo.taskId);
        }

        @Override
        public void onLoadError(EventTime eventTime, LoadEventInfo loadEventInfo,
                                MediaLoadData mediaLoadData, IOException error, boolean wasCanceled) {
            String uri = loadEventInfo.dataSpec.uri.toString();
            logLoadTuneEvent("load_error", uri, loadEventInfo.taskId,
                    "dataType=" + mediaLoadData.dataType
                    + " canceled=" + wasCanceled + " error=" + error.getClass().getSimpleName()
                    + " message=" + safeMessage(error.getMessage()));
            clearDiagnosticLoadContext(uri, loadEventInfo.taskId);
        }

        @Override
        public void onTracksChanged(EventTime eventTime, Tracks tracks) {
            logTuneEvent("tracks_changed", "groups=" + tracks.getGroups().size());
        }

        @Override
        public void onVideoDecoderInitialized(EventTime eventTime, String decoderName,
                                              long initializedTimestampMs, long initializationDurationMs) {
            logTuneEvent("video_decoder_initialized", "decoder=" + decoderName
                    + " initMs=" + initializationDurationMs);
        }

        @Override
        public void onVideoDecoderReleased(EventTime eventTime, String decoderName) {
            logTuneEvent("video_decoder_released", "decoder=" + decoderName);
        }

        @Override
        public void onAudioDecoderReleased(EventTime eventTime, String decoderName) {
            logTuneEvent("audio_decoder_released", "decoder=" + decoderName);
        }

        @Override
        public void onVideoInputFormatChanged(EventTime eventTime, Format format,
                                              DecoderReuseEvaluation decoderReuseEvaluation) {
            logTuneEvent("video_input_format", "mime=" + format.sampleMimeType
                    + " width=" + format.width + " height=" + format.height
                    + " frameRate=" + format.frameRate + " bitrate=" + format.bitrate
                    + " codecs=" + safeMessage(format.codecs));
        }

        @Override
        public void onAudioDecoderInitialized(EventTime eventTime, String decoderName,
                                              long initializationDurationMs) {
            logTuneEvent("audio_decoder_initialized", "decoder=" + decoderName
                    + " initMs=" + initializationDurationMs);
        }

        @Override
        public void onAudioInputFormatChanged(EventTime eventTime, Format format,
                                              DecoderReuseEvaluation decoderReuseEvaluation) {
            logTuneEvent("audio_input_format", "mime=" + format.sampleMimeType
                    + " channels=" + format.channelCount + " sampleRate=" + format.sampleRate
                    + " bitrate=" + format.bitrate + " codecs=" + safeMessage(format.codecs));
        }

        @Override
        public void onAudioUnderrun(EventTime eventTime, int bufferSize, long bufferSizeMs,
                                    long elapsedSinceLastFeedMs) {
            logTuneEvent("audio_underrun", "bufferBytes=" + bufferSize
                    + " bufferMs=" + bufferSizeMs
                    + " elapsedSinceLastFeedMs=" + elapsedSinceLastFeedMs);
        }

        @Override
        public void onDroppedVideoFrames(EventTime eventTime, int droppedFrames, long elapsedMs) {
            logTuneEvent("video_dropped_frames", "count=" + droppedFrames + " elapsedMs=" + elapsedMs);
        }

        @Override
        public void onVideoFrameProcessingOffset(EventTime eventTime, long totalProcessingOffsetUs,
                                                 int frameCount) {
            logTuneEvent("video_frame_processing", "totalOffsetUs=" + totalProcessingOffsetUs
                    + " frameCount=" + frameCount);
        }

        @Override
        public void onRenderedFirstFrame(EventTime eventTime, Object output, long renderTimeMs) {
            if (!diagnosticFirstFrameLogged) {
                diagnosticFirstFrameLogged = true;
                logTuneEvent("first_frame", "renderTimeMs=" + renderTimeMs);
            }
        }
    };

    public ExoMediaPlayer(Context context) {
        mAppContext = context.getApplicationContext();
        mMediaSourceHelper = ExoMediaSourceHelper.getInstance(context);
    }

    @Override
    public void initPlayer() {
        if (mLoadControl == null) {
            mLoadControl = new DefaultLoadControl.Builder()
                    .setBufferDurationsMs(15_000, 30_000, 1_000, 3_000)
                    .setTargetBufferBytes(32 * 1024 * 1024)
                    .setPrioritizeTimeOverSizeThresholds(false)
                    .setBackBuffer(0, false)
                    .build();
        }
        mInternalPlayer = new SimpleExoPlayer.Builder(
                mAppContext,
                mRenderersFactory == null ? mRenderersFactory = new DefaultRenderersFactory(mAppContext).setEnableDecoderFallback(true)  // 启用解码器回退，避免硬件加速问题
                        .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER) : mRenderersFactory,
                mTrackSelector == null ? mTrackSelector = new DefaultTrackSelector(mAppContext) : mTrackSelector,
                new DefaultMediaSourceFactory(mAppContext),
                mLoadControl,
                DefaultBandwidthMeter.getSingletonInstance(mAppContext),
                new DefaultAnalyticsCollector(Clock.DEFAULT))
                .build();
        setOptions();

        // 播放器日志（当开启日志且 mTrackSelector 为 MappingTrackSelector 时）
        if (VideoViewManager.getConfig().mIsEnableLog && mTrackSelector instanceof MappingTrackSelector) {
            mInternalPlayer.addAnalyticsListener(new EventLogger((MappingTrackSelector) mTrackSelector, "ExoPlayer"));
        }
        if(trackSelector == null)trackSelector=(DefaultTrackSelector)mTrackSelector;
        mInternalPlayer.addListener(this);
        mInternalPlayer.addAnalyticsListener(tuneAnalyticsListener);
        logTuneEvent("player_init", "playerId=" + diagnosticPlayerId + " loadControlMinBufferMs=15000"
                + " maxBufferMs=30000 bufferForPlaybackMs=1000"
                + " bufferForPlaybackAfterRebufferMs=3000");
    }

    public void setTrackSelector(TrackSelector trackSelector) {
        mTrackSelector = trackSelector;
    }

    public void setRenderersFactory(RenderersFactory renderersFactory) {
        mRenderersFactory = renderersFactory;
    }

    public void setLoadControl(LoadControl loadControl) {
        mLoadControl = loadControl;
    }

    @Override
    public void setDataSource(String path, Map<String, String> headers) {
        Log.i("Tvbox-runtime", "echo-setDataSource:" + path);
        diagnosticSourceId++;
        diagnosticSourceStartMs = SystemClock.elapsedRealtime();
        diagnosticFirstFrameLogged = false;
        if (path != null) {
            diagnosticLoadContexts.put(diagnosticUriKey(path),
                    new DiagnosticLoadContext(diagnosticSourceId, diagnosticSourceStartMs));
        }
        logTuneEvent("set_data_source", "scheme=" + safeScheme(path));
        currentPlayPath = path;
        currentHeaders = copyHeaders(headers);
        mRetriedAsHls = false;
        mMediaSource = mMediaSourceHelper.getMediaSource(path, copyHeaders(currentHeaders));
    }

    @Override
    public void setDataSource(AssetFileDescriptor fd) {
        // 不支持AssetFileDescriptor方式
    }

    @Override
    public void start() {
        if (mInternalPlayer == null)
            return;
        mInternalPlayer.setPlayWhenReady(true);
    }

    @Override
    public void pause() {
        if (mInternalPlayer == null)
            return;
        mInternalPlayer.setPlayWhenReady(false);
    }

    @Override
    public void stop() {
        stopDiagnosticSampling();
        if (mInternalPlayer == null)
            return;
        mInternalPlayer.stop();
    }

    @Override
    public void prepareAsync() {
        if (mInternalPlayer == null)
            return;
        if (mMediaSource == null) return;
        if (mSpeedPlaybackParameters != null) {
            mInternalPlayer.setPlaybackParameters(mSpeedPlaybackParameters);
        }
        mIsPreparing = true;
        startDiagnosticSampling();
        logTuneEvent("prepare_async", "mediaSource=" + (mMediaSource == null ? "null" : mMediaSource.getClass().getSimpleName()));
        mInternalPlayer.setMediaSource(mMediaSource, getStartPosition());
        markStartPositionApplied();
        mInternalPlayer.prepare();
    }

    @Override
    public void reset() {
        stopDiagnosticSampling();
        if (mInternalPlayer != null) {
            logTuneEvent("player_reset", playbackMetrics("beforeStop"));
            mInternalPlayer.stop();
            mInternalPlayer.clearMediaItems();
            mIsPreparing = false;
            mRetriedAsHls = false;
        }
    }

    @Override
    public boolean keepRenderViewOnReset() {
        return true;
    }

    @Override
    public boolean isPlaying() {
        if (mInternalPlayer == null)
            return false;
        int state = mInternalPlayer.getPlaybackState();
        switch (state) {
            case Player.STATE_BUFFERING:
            case Player.STATE_READY:
                return mInternalPlayer.getPlayWhenReady();
            case Player.STATE_IDLE:
            case Player.STATE_ENDED:
            default:
                return false;
        }
    }

    @Override
    public void seekTo(long time) {
        if (mInternalPlayer == null)
            return;
        mInternalPlayer.seekTo(time);
    }

    @Override
    public void release() {
        stopDiagnosticSampling();
        if (mInternalPlayer != null) {
            logTuneEvent("player_release", playbackMetrics("beforeRelease"));
            mInternalPlayer.removeListener(this);
            mInternalPlayer.removeAnalyticsListener(tuneAnalyticsListener);
            mInternalPlayer.release();
            mInternalPlayer = null;
        }
        mIsPreparing = false;
        mSpeedPlaybackParameters = null;
    }

    @Override
    public long getCurrentPosition() {
        if (mInternalPlayer == null)
            return 0;
        return mInternalPlayer.getCurrentPosition();
    }

    @Override
    public long getDuration() {
        if (mInternalPlayer == null)
            return 0;
        return mInternalPlayer.getDuration();
    }

    @Override
    public int getBufferedPercentage() {
        return mInternalPlayer == null ? 0 : mInternalPlayer.getBufferedPercentage();
    }

    @Override
    public void setSurface(Surface surface) {
        if (mInternalPlayer != null) {
            mInternalPlayer.setVideoSurface(surface);
        }
    }

    @Override
    public void setDisplay(SurfaceHolder holder) {
        if (holder == null)
            setSurface(null);
        else
            setSurface(holder.getSurface());
    }

    @Override
    public void setVolume(float leftVolume, float rightVolume) {
        if (mInternalPlayer != null)
            mInternalPlayer.setVolume((leftVolume + rightVolume) / 2);
    }

    @Override
    public void setLooping(boolean isLooping) {
        if (mInternalPlayer != null)
            mInternalPlayer.setRepeatMode(isLooping ? Player.REPEAT_MODE_ALL : Player.REPEAT_MODE_OFF);
    }

    @Override
    public void setOptions() {
        //准备好就开始播放
        mInternalPlayer.setPlayWhenReady(true);
    }

    @Override
    public void setSpeed(float speed) {
        PlaybackParameters playbackParameters = new PlaybackParameters(speed);
        mSpeedPlaybackParameters = playbackParameters;
        if (mInternalPlayer != null) {
            mInternalPlayer.setPlaybackParameters(playbackParameters);
        }
    }

    @Override
    public float getSpeed() {
        if (mSpeedPlaybackParameters != null) {
            return mSpeedPlaybackParameters.speed;
        }
        return 1f;
    }

    @Override
    public long getTcpSpeed() {
        return PlayerUtils.getNetSpeed(mAppContext);
    }

    @Override
    public void onPlaybackStateChanged(int playbackState) {
        logTuneEvent("playback_state", "state=" + playbackStateName(playbackState)
                + " " + playbackMetrics(""));

        if (mPlayerEventListener == null) return;
        if (mIsPreparing) {
            if (playbackState == Player.STATE_READY) {
                mPlayerEventListener.onPrepared();
                mPlayerEventListener.onInfo(MEDIA_INFO_RENDERING_START, 0);
                mIsPreparing = false;
            }
            return;
        }
        switch (playbackState) {
            case Player.STATE_BUFFERING:
                mPlayerEventListener.onInfo(MEDIA_INFO_BUFFERING_START, getBufferedPercentage());
                break;
            case Player.STATE_READY:
                mPlayerEventListener.onInfo(MEDIA_INFO_BUFFERING_END, getBufferedPercentage());
                break;
            case Player.STATE_ENDED:
                mPlayerEventListener.onCompletion();
                break;
        }
    }

    @Override
    public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
        logTuneEvent("play_when_ready_changed", "playWhenReady=" + playWhenReady
                + " reason=" + reason + " " + playbackMetrics(""));
    }

    @Override
    public void onIsPlayingChanged(boolean isPlaying) {
        logTuneEvent("is_playing_changed", "isPlaying=" + isPlaying
                + " " + playbackMetrics(""));
    }

    @Override
    public void onPlaybackSuppressionReasonChanged(int playbackSuppressionReason) {
        logTuneEvent("playback_suppression_changed", "reason=" + playbackSuppressionReason
                + " " + playbackMetrics(""));
    }

    @Override
    public void onPlayerError(PlaybackException error) {
        logTuneEvent("player_error", "code=" + error.errorCode
                + " cause=" + (error.getCause() == null ? "null" : error.getCause().getClass().getSimpleName())
                + " message=" + safeMessage(error.getMessage()));
        Log.e("Tvbox-runtime", "echo-Exo player error: " + currentPlayPath, error);
        if (retryAsHls(error)) {
            return;
        }
        if (mPlayerEventListener != null) {
            mPlayerEventListener.onError();
        }
    }

    private boolean retryAsHls(PlaybackException error) {
        if (mRetriedAsHls || mInternalPlayer == null || currentPlayPath == null) {
            return false;
        }
        if (!isParsingError(error)) {
            return false;
        }
        mRetriedAsHls = true;
        Log.i("Tvbox-runtime", "echo-Exo retry as HLS: " + currentPlayPath);
        mMediaSource = mMediaSourceHelper.getHlsMediaSource(currentPlayPath, copyHeaders(currentHeaders));
        mIsPreparing = true;
        mInternalPlayer.setMediaSource(mMediaSource, getStartPosition());
        markStartPositionApplied();
        mInternalPlayer.prepare();
        mInternalPlayer.setPlayWhenReady(true);
        return true;
    }

    private boolean isParsingError(PlaybackException error) {
        int errorCode = error.errorCode;
        return errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                || errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                || errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                || errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
                || errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED;
    }

    private String playbackMetrics(String prefix) {
        if (mInternalPlayer == null) {
            return (prefix == null || prefix.length() == 0 ? "" : prefix + " ") + "player=null";
        }
        long positionMs = mInternalPlayer.getCurrentPosition();
        long bufferedPositionMs = mInternalPlayer.getBufferedPosition();
        long bufferAheadMs = (bufferedPositionMs == C.TIME_UNSET || bufferedPositionMs == C.TIME_END_OF_SOURCE)
                ? -1L : Math.max(0L, bufferedPositionMs - positionMs);
        long totalBufferedMs = mInternalPlayer.getTotalBufferedDuration();
        String start = prefix == null || prefix.length() == 0 ? "" : prefix + " ";
        return start + "positionMs=" + positionMs
                + " bufferedPositionMs=" + bufferedPositionMs
                + " bufferAheadMs=" + bufferAheadMs
                + " totalBufferedMs=" + totalBufferedMs
                + " isLoading=" + mInternalPlayer.isLoading()
                + " playWhenReady=" + mInternalPlayer.getPlayWhenReady();
    }

    private void startDiagnosticSampling() {
        stopDiagnosticSampling();
        diagnosticHandler.post(diagnosticSampler);
    }

    private void stopDiagnosticSampling() {
        diagnosticHandler.removeCallbacks(diagnosticSampler);
    }

    private String safeUri(String value) {
        if (value == null) return "null";
        try {
            Uri uri = Uri.parse(value);
            String host = uri.getHost();
            String path = uri.getEncodedPath();
            return uri.getScheme() + "://" + (host == null ? "" : host)
                    + (uri.getPort() >= 0 ? ":" + uri.getPort() : "")
                    + (path == null ? "" : path);
        } catch (Exception ignored) {
            return safeScheme(value);
        }
    }

    private String safeMessage(String value) {
        if (value == null) return "null";
        String clean = value.replace('\n', ' ').replace('\r', ' ');
        return clean.length() > 180 ? clean.substring(0, 180) : clean;
    }

    private String diagnosticUriKey(String value) {
        return safeUri(value);
    }

    private void clearDiagnosticLoadContext(String uri, long taskId) {
        DiagnosticLoadContext taskContext = diagnosticLoadTasks.remove(taskId);
        String key = diagnosticUriKey(uri);
        if (diagnosticLoadContexts.get(key) == taskContext) {
            diagnosticLoadContexts.remove(key);
        }
    }

    private void logLoadTuneEvent(String event, String uri, long taskId, String detail) {
        DiagnosticLoadContext context = diagnosticLoadTasks.get(taskId);
        if (context == null && "load_started".equals(event)) {
            context = diagnosticLoadContexts.get(diagnosticUriKey(uri));
        }
        int sourceId = context == null ? 0 : context.sourceId;
        long elapsed = context == null ? -1L : SystemClock.elapsedRealtime() - context.sourceStartMs;
        Log.i("LiveTuneDiag", "playerId=" + diagnosticPlayerId + " sourceId=" + sourceId
                + " event=" + event + " elapsedMs=" + elapsed
                + " uri=" + safeUri(uri)
                + (detail == null || detail.length() == 0 ? "" : " " + detail)
                + (context == null ? " sourceContext=unmatched" : " sourceContext=matched"));
    }

    private void logTuneEvent(String event, String detail) {
        long elapsed = diagnosticSourceStartMs > 0
                ? SystemClock.elapsedRealtime() - diagnosticSourceStartMs : -1L;
        Log.i("LiveTuneDiag", "playerId=" + diagnosticPlayerId + " sourceId=" + diagnosticSourceId
                + " event=" + event + " elapsedMs=" + elapsed
                + (detail == null || detail.length() == 0 ? "" : " " + detail));
    }

    private String safeScheme(String path) {
        if (path == null) return "null";
        int separator = path.indexOf(':');
        return separator > 0 ? path.substring(0, separator).toLowerCase() : "unknown";
    }

    private String playbackStateName(int state) {
        switch (state) {
            case Player.STATE_IDLE: return "IDLE";
            case Player.STATE_BUFFERING: return "BUFFERING";
            case Player.STATE_READY: return "READY";
            case Player.STATE_ENDED: return "ENDED";
            default: return "UNKNOWN(" + state + ")";
        }
    }

    private Map<String, String> copyHeaders(Map<String, String> headers) {
        return headers == null ? null : new HashMap<>(headers);
    }

    @Override
    public void onPositionDiscontinuity(Player.PositionInfo oldPosition, Player.PositionInfo newPosition, int reason) {
        logTuneEvent("position_discontinuity", "reason=" + reason
                + " oldPositionMs=" + oldPosition.positionMs
                + " newPositionMs=" + newPosition.positionMs);
    }

    @Override
    public void onMediaItemTransition(com.google.android.exoplayer2.MediaItem mediaItem, int reason) {
        String uri = mediaItem == null || mediaItem.localConfiguration == null
                ? "null" : safeUri(mediaItem.localConfiguration.uri.toString());
        logTuneEvent("media_item_transition", "reason=" + reason + " uri=" + uri);
    }

    @Override
    public void onVideoSizeChanged(VideoSize videoSize) {
        logTuneEvent("video_size", "width=" + videoSize.width + " height=" + videoSize.height
                + " unappliedRotationDegrees=" + videoSize.unappliedRotationDegrees);
        if (mPlayerEventListener != null) {
            mPlayerEventListener.onVideoSizeChanged(videoSize.width, videoSize.height);
            if (videoSize.unappliedRotationDegrees > 0) {
                mPlayerEventListener.onInfo(MEDIA_INFO_VIDEO_ROTATION_CHANGED, videoSize.unappliedRotationDegrees);
            }
        }
    }
}
