package com.vrglass.glasstheater;

import android.app.Presentation;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.view.ViewGroup;
import android.view.WindowManager;

/** 眼镜端呈现: SurfaceView + VrGlRenderer(SBS 预扭曲), 视频经 GL 画入 */
public class GlassPresentation extends Presentation {
    public interface SurfaceCb { void onGlassSurface(Surface s); }

    private final SurfaceCb mCb;
    private SurfaceView mSv;
    private VrGlRenderer mGl;
    private int mVideoW, mVideoH;
    private int mSbsMode = 2;      // 0平铺 1 SBS-A 2 SBS-B(实测正确)
    private boolean mFill = false;

    public GlassPresentation(Context outerContext, Display display, SurfaceCb cb) {
        super(outerContext, display);
        mCb = cb;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.glass_presentation);
        Window w = getWindow();
        w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                w.getAttributes().layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            } catch (Throwable ignored) { }
        }
        w.getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        mSv = (SurfaceView) findViewById(R.id.video);
        mSv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) { }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                startGl(holder.getSurface());
            }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                stopGl();
                if (mCb != null) mCb.onGlassSurface(null);
            }
        });
    }

    private void startGl(Surface out) {
        stopGl();
        mGl = new VrGlRenderer();
        mGl.start(out, new VrGlRenderer.Host() {
            @Override public void onInputSurface(Surface s) {
                if (mCb != null) mCb.onGlassSurface(s);
            }
        });
        mGl.setMode(mSbsMode);
        mGl.setFill(mFill);
        if (mVideoW > 0) mGl.setVideoSize(mVideoW, mVideoH);
    }

    private void stopGl() {
        if (mGl != null) {
            mGl.stop();
            mGl = null;
        }
    }

    public Surface getSurface() { return mGl != null ? mGl.getInputSurface() : null; }

    public void setVideoSize(int w, int h) {
        mVideoW = w; mVideoH = h;
        if (mGl != null) mGl.setVideoSize(w, h);
    }

    public void setSbsMode(int m) {
        mSbsMode = ((m % 3) + 3) % 3;
        if (mGl != null) mGl.setMode(mSbsMode);
    }

    public int getSbsMode() { return mSbsMode; }

    public void setStretch(boolean s) {
        mFill = s;
        if (mGl != null) mGl.setFill(s);
    }

    public void setMirrorMode(int m) {
        if (mGl != null) mGl.setMirrorMode(m);
    }

    public void setScale(float f) {
        if (mGl != null) mGl.setScale(f);
    }

    public boolean isStretch() { return mFill; }
}
