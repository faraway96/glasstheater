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
                mGlInput = s;
                if (mCb != null) mCb.onGlassSurface(s);
            }
        });
        mGl.setMode(mSbsMode);
        mGl.setFill(mFill);
        if (m3dofOn) mGl.set3dof(true);
        if (mSbs3dOn) mGl.setSbs3d(true);
        if (mVideoW > 0) mGl.setVideoSize(mVideoW, mVideoH);
        if (mDeskScene != null) mGl.setScene(mDeskScene);
    }

    /** 3D 桌面场景挂载(重建 GL 后仍生效;null=纯巨幕) */
    public void setScene(com.vrglass.glasstheater.desk.DeskScene s) {
        mDeskScene = s;
        if (mGl != null) mGl.setScene(s);
    }
    private volatile com.vrglass.glasstheater.desk.DeskScene mDeskScene;

    /** GL 渲染器的输入面(1280x720):外部内容源(虚拟屏桌面)可直接挂上 */
    public Surface glInputSurface() { return mGlInput; }
    private Surface mGlInput;

    private void stopGl() {
        if (mGl != null) {
            mGl.stop();
            mGl = null;
        }
    }

    public Surface getSurface() { return mGl != null ? mGl.getInputSurface() : null; }

    /** FIX-01②: GL 是否已渲染出首帧(handoff 零空档判据;GL 未启动/未出帧=false) */
    public boolean isFirstFrameDone() { return mGl != null && mGl.isFirstFrameDone(); }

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

    /** V2: 3DoF 开关(记录状态,重建 GL 后仍生效) */
    public void set3dof(boolean on) {
        m3dofOn = on;
        if (mGl != null) mGl.set3dof(on);
    }

    public boolean is3dof() { return mGl != null && m3dofOn; }
    private volatile boolean m3dofOn;

    /** V2: SBS 左右 3D 分目(左眼左半/右眼右半) */
    public void setSbs3d(boolean on) {
        mSbs3dOn = on;
        if (mGl != null) mGl.setSbs3d(on);
    }
    private volatile boolean mSbs3dOn;

    /** IMU 位姿(x,y,z,w 回正后);GL 线程每圈取用 */
    public void setPose(float x, float y, float z, float w) {
        if (mGl != null) mGl.setPose(x, y, z, w);
    }

    public void setScreenParams(float distM, float horizDeg) {
        if (mGl != null) mGl.setScreenParams(distM, horizDeg);
    }

    /* ---- 2026-10-18 阶段一②：2D 待机页作为纹理源汇入 GL 管线 ---- */

    /** 上传待机页两眼位图（走 Cv10 畸变上屏，与 3D 桌面同一路径）。 */
    public void setStandbyBitmaps(android.graphics.Bitmap left, android.graphics.Bitmap right) {
        if (mGl != null) mGl.setStandbyBitmaps(left, right);
    }


    public void setScale(float f) {
        if (mGl != null) mGl.setScale(f);
    }

    public boolean isStretch() { return mFill; }
}
