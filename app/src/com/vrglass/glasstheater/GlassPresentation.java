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
    /* ★ 2026-10-19 收敛：mSbsMode 三态(0平铺/1 SBS-A/2 SBS-B)与 setSbsMode/getSbsMode 已删除。
     *   三态里只有 SBS-B 实测正确：SBS-A 是左右眼旋转角对调(画面反)；
     *   平铺在畸变开启(默认开)时改动 glViewport 却不绑 FBO，随后畸变段去采样
     *   从未写入的 mEyeTexL/R —— 与已删除的 mSingleEye 是同一类坏组合。
     *   显示朝向现在直接在 VrGlRenderer 内固定为 SBS-B(左眼+90/右眼-90)，
     *   视频 / 3D 桌面 / 2D 待机走**同一条**上屏链路，不再有朝向开关。 */
    /* 2026-10-19: mFill/setStretch/isStretch 已删除 —— 统一到 3D 巨幕后不再有"铺屏比例"调节。 */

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
        mGl.setContext(getContext());      // 环境球背景读 assets/env/starmap.png
        mGl.start(out, new VrGlRenderer.Host() {
            @Override public void onInputSurface(Surface s) {
                mGlInput = s;
                if (mCb != null) mCb.onGlassSurface(s);
            }
        });
        if (m3dofOn) mGl.set3dof(true);
        mGl.setPoseFollow(mPoseFollowOn);      // 重建 GL 后姿态开关仍生效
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

    /* 2026-10-19: setSbsMode(int)/getSbsMode() 已删除 —— 三态里只有 SBS-B 正确，固定之。 */

    /* 2026-10-19: setStretch/isStretch 已删除（统一到 3D 巨幕，无铺屏比例）。 */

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

    /** 头部跟随开关(手动)。开=相机跟随+连续渲染；关=冻结当前姿态+节流省电。
     *  与 VrGlRenderer.setPoseFollow 同语义；GL 重建后仍生效。 */
    public void setPoseFollow(boolean on) {
        mPoseFollowOn = on;
        if (mGl != null) mGl.setPoseFollow(on);
    }
    public boolean isPoseFollow() { return mPoseFollowOn; }
    private volatile boolean mPoseFollowOn = true;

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

    /* ---- 2026-10-18 阶段一②：2D 待机页作为纹理源汇入 GL 管线 ---- */

    /** 上传待机页两眼位图（走 Cv10 畸变上屏，与 3D 桌面同一路径）。 */
    public void setStandbyBitmaps(android.graphics.Bitmap left, android.graphics.Bitmap right) {
        if (mGl != null) mGl.setStandbyBitmaps(left, right);
    }
}
