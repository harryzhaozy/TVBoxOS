package xyz.doikki.videoplayer.render;

import android.content.Context;
import android.graphics.Bitmap;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;

import androidx.annotation.NonNull;

import xyz.doikki.videoplayer.player.AbstractPlayer;

/**
 * SurfaceView based video output.
 *
 * SurfaceView lets MediaCodec render directly to a dedicated surface instead
 * of compositing video through a TextureView. This is useful to compare the
 * live-TV rendering path on Android TV devices.
 */
public class SurfaceRenderView extends SurfaceView
        implements IRenderView, SurfaceHolder.Callback {

    private final MeasureHelper mMeasureHelper = new MeasureHelper();
    private AbstractPlayer mMediaPlayer;

    public SurfaceRenderView(Context context) {
        super(context);
        getHolder().addCallback(this);
    }

    @Override
    public void attachToPlayer(@NonNull AbstractPlayer player) {
        mMediaPlayer = player;
        SurfaceHolder holder = getHolder();
        if (holder.getSurface() != null && holder.getSurface().isValid()) {
            player.setDisplay(holder);
        }
    }

    @Override
    public void setVideoSize(int videoWidth, int videoHeight) {
        if (videoWidth > 0 && videoHeight > 0) {
            mMeasureHelper.setVideoSize(videoWidth, videoHeight);
            requestLayout();
        }
    }

    @Override
    public void setVideoRotation(int degree) {
        mMeasureHelper.setVideoRotation(degree);
        setRotation(degree);
    }

    @Override
    public void setScaleType(int scaleType) {
        mMeasureHelper.setScreenScale(scaleType);
        requestLayout();
    }

    @Override
    public View getView() {
        return this;
    }

    @Override
    public Bitmap doScreenShot() {
        // SurfaceView content is rendered in a separate surface and is not
        // available through View drawing-cache APIs.
        return null;
    }

    @Override
    public void release() {
        getHolder().removeCallback(this);
        if (mMediaPlayer != null) {
            mMediaPlayer.setDisplay(null);
            mMediaPlayer = null;
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int[] measuredSize = mMeasureHelper.doMeasure(widthMeasureSpec, heightMeasureSpec);
        setMeasuredDimension(measuredSize[0], measuredSize[1]);
    }

    @Override
    public void surfaceCreated(@NonNull SurfaceHolder holder) {
        if (mMediaPlayer != null) {
            mMediaPlayer.setDisplay(holder);
        }
    }

    @Override
    public void surfaceChanged(@NonNull SurfaceHolder holder, int format, int width, int height) {
        // The player is already attached to this holder; size changes need no
        // additional media-source or decoder reset.
    }

    @Override
    public void surfaceDestroyed(@NonNull SurfaceHolder holder) {
        if (mMediaPlayer != null) {
            mMediaPlayer.setDisplay(null);
        }
    }
}
