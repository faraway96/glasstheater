package com.vrglass.glasstheater.desk;

import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.Display;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;

import java.nio.FloatBuffer;

/**
 * View-as-Texture 面板(docs/06 §4):SurfaceTexture(GL 线程建) → VirtualDisplay(800×450,
 * 160dpi) → Presentation 承载普通 View 树 → OES 贴到世界面板。
 * 交互:射线确认 → UV → MotionEvent 注入 decor(docs/06 §4;滑列表二期间接同路)。
 * 尺寸/数量遵守 docs/06 §7 上限:≤800×450, 全场景 ViewPanel ≤3(本桌面 1)。
 */
public class ViewPanel extends Panel {
    public static final int VW = 800, VH = 450, VDPI = 160;

    /** 上层宿主(service 实现):VD 就绪后建 Presentation 装载 UI */
    public interface ViewHost { void onViewDisplayReady(Display d, int w, int h); }

    private final ViewHost mHost;
    private SurfaceTexture mSt;
    private Surface mSurface;
    private android.hardware.display.VirtualDisplay mVd;
    private volatile View mDecor;                    // Presentation decorView(主线程注入触控)
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private int mOesTex;
    private final float[] mStMat = new float[16];
    private boolean mFrameDirty = true;
    private final FloatBuffer mQuad = ByteBuffer5();

    private static FloatBuffer ByteBuffer5() {
        return java.nio.ByteBuffer.allocateDirect(20 * 4)
                .order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();
    }

    public ViewPanel(float x, float y, float z, float w, float h, float yawDeg, ViewHost host) {
        super(x, y, z, w, h, yawDeg);
        mHost = host;
        setOesMode(VW, VH);
    }

    /** GL 线程:建 SurfaceTexture + VD, 然后回调宿主建 Presentation */
    public void initGl(DisplayManager dm) {
        if (mSt != null || dm == null) return;
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        if (t[0] == 0) return;
        mOesTex = t[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mOesTex);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        mSt = new SurfaceTexture(mOesTex);
        mSt.setDefaultBufferSize(VW, VH);
        // GL 线程无 Looper → 显式主线程回调(仅置脏标记, 开销可忽略)
        mSt.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
            @Override public void onFrameAvailable(SurfaceTexture st) { mFrameDirty = true; }
        }, new android.os.Handler(android.os.Looper.getMainLooper()));
        mSurface = new Surface(mSt);
        mVd = dm.createVirtualDisplay("GTDeskSettings", VW, VH, VDPI,
                mSurface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                        | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
        if (mHost != null && mVd != null) {
            final Display d = mVd.getDisplay();
            mMain.post(new Runnable() { @Override public void run() {
                if (mHost != null) mHost.onViewDisplayReady(d, VW, VH);
            }});
        }
    }

    /** 主线程:setContent 后把 decor 交给本面板(触控注入目标) */
    public void setDecor(View decor) { mDecor = decor; }

    /*  DES-06 视觉批: OES 面板无烘焙 alpha 掩码位图(内容=VD 实时画面) → hover 不走琥珀描边
     *  uniform, 覆写为中性 tint + hover 轻微提亮; ViewPanel 琥珀描边(VD 内 View 自绘)留 P1。 */
    private static final float[] TINT_N = {1f, 1f, 1f, 1f};
    private static final float[] TINT_H = {1.12f, 1.12f, 1.12f, 1f};

    @Override protected float[] tintOf() { return getState() == NORMAL ? TINT_N : TINT_H; }
    @Override protected boolean hoverOn() { return false; }

    /** 射线命中确认 → 注入触控(u,v 左上原点 → view 坐标;down 沿途 move/up) */
    public void dispatchTouch(float u, float v, int action) {
        final View decor = mDecor;
        if (decor == null) return;
        final float x = u * VW, y = v * VH;
        final long now = android.os.SystemClock.uptimeMillis();
        mMain.post(new Runnable() { @Override public void run() {
            try {
                MotionEvent ev = MotionEvent.obtain(now, now, action, x, y, 0);
                decor.dispatchTouchEvent(ev);
                ev.recycle();
            } catch (Throwable ignored) { }
        }});
    }

    /** GL 线程每帧:有新帧 → updateTexImage */
    public void beforeDraw() {
        if (mSt == null) { return; }
        try {
            if (mFrameDirty) {
                mSt.updateTexImage();
                mSt.getTransformMatrix(mStMat);
                mFrameDirty = false;
            }
        } catch (Throwable ignored) { }
    }

    public void markDirty() { mFrameDirty = true; }

    /** GL 线程:OES 绘制(Panel 变换复用) */
    @Override
    public void draw(int vpX, int vpY, int vpW, int vpH, float[] proj, float[] view) {
        if (mSt == null || mOesTex == 0) return;
        beforeDraw();
        int prog = DeskGL.programOes();
        if (prog == 0) return;
        computeMvp(proj, view);
        GLES20.glViewport(vpX, vpY, vpW, vpH);
        GLES20.glUseProgram(prog);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mOesTex);
        GLES20.glUniform1i(DeskGL.oesUniformTex(), 0);
        GLES20.glUniformMatrix4fv(DeskGL.oesUniformST(), 1, false, mStMat, 0);
        GLES20.glUniformMatrix4fv(DeskGL.oesUniformMVP(), 1, false, mModel, 0);
        float[] tint = tintOf();
        GLES20.glUniform4f(DeskGL.oesUniformTint(), tint[0], tint[1], tint[2], mAlphaMul);
        mQuad.position(0);
        mQuad.put(new float[]{
                -0.5f, -0.5f, 0f, 0f, 0f,
                 0.5f, -0.5f, 0f, 1f, 0f,
                -0.5f,  0.5f, 0f, 0f, 1f,
                 0.5f,  0.5f, 0f, 1f, 1f}).position(0);
        GLES20.glVertexAttribPointer(DeskGL.oesAttribPos(), 3, GLES20.GL_FLOAT, false, 20, mQuad);
        GLES20.glEnableVertexAttribArray(DeskGL.oesAttribPos());
        GLES20.glVertexAttribPointer(DeskGL.oesAttribUV(), 2, GLES20.GL_FLOAT,
                false, 20, mQuad.position(3));
        GLES20.glEnableVertexAttribArray(DeskGL.oesAttribUV());
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        mQuad.position(0);
    }

    /** GL 线程释放(桌面下屏) */
    public void releaseGl() {
        if (mVd != null) { try { mVd.release(); } catch (Throwable ignored) { } mVd = null; }
        if (mSurface != null) { try { mSurface.release(); } catch (Throwable ignored) { } mSurface = null; }
        if (mSt != null) { try { mSt.release(); } catch (Throwable ignored) { } mSt = null; }
        if (mOesTex != 0) { DeskGL.deleteTextureLater(mOesTex); mOesTex = 0; }
        mDecor = null;
    }

    /** Presentation 窗口参数(宿主 setContentView 后调用) */
    public static void stylePresentationWindow(Window w) {
        if (w == null) return;
        w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0xFF1C1C1E));   // DES-06: gt_bg_card
    }
}
