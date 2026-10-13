package com.vrglass.glasstheater;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** GL 双视口渲染器: 输入=MediaPlayer SurfaceTexture, 输出=眼镜屏 Surface
 *  模式: 0=平铺 1=SBS-A(左半区逆90/右半区顺90) 2=SBS-B(反向) */
public class VrGlRenderer {
    private static final String TAG = "VrGlRenderer";
    public interface Host { void onInputSurface(Surface s); }

    /* ---- 3D 桌面场景钩子(docs/06 §1):null=纯巨幕(原行为, 零回归);
     *   非 null 且 3DoF 开 → 每眼先画场景(环境球+面板), 再走 drawEye3d 画视频墙 ---- */
    private volatile com.vrglass.glasstheater.desk.DeskScene mScene;
    public void setScene(com.vrglass.glasstheater.desk.DeskScene s) { mScene = s; kick(); }

    /* 预览模式(无眼镜自测):整屏单眼渲染, 关闭=原双目半屏(glasses 真实路径) */
    private volatile boolean mSingleEye;
    public void setSingleEye(boolean b) { mSingleEye = b; kick(); }

    /* 预览 FOV 覆盖(默认 78=glasses 标定值;preview 视口横纵比不同, 拉宽看全场景) */
    private volatile float mFovY = -1f;
    /* DES-VR01 K1(P3 显示批 B2): 眼镜渲染 FOV_Y 覆盖旋钮, 默认 -1=逐位同旧行为;
     *  55-78 可调, 广播口=VR_FOV(VdDiagReceiver);镜下收敛前不落盘。 */
    private static volatile float FOV_Y_OVERRIDE = -1f;
    public static void setFovYOverride(float deg) { FOV_Y_OVERRIDE = deg; }
    public static float fovYOverride() { return FOV_Y_OVERRIDE; }
    private float fovY() { return FOV_Y_OVERRIDE > 0f ? FOV_Y_OVERRIDE : (mFovY > 0f ? mFovY : FOV_Y); }
    public void setFovY(float deg) { mFovY = deg; kick(); }

    /* REV-01a P1-9: 死旋钮已删(VER-02 C4/C5 判定 + 本批全仓 grep 复核: setDeskRoll
     *  零调用, 渲染从未消费 mDeskRoll)——原「桌面全局 roll」注释与实现均为遗留残骸,
     *  一并不留;桌面滚转语义从未依赖此字段(GlassService deskcw 仅 toast 回显)。 */

    /** 当前视图矩阵 R(G)ᵀ(渲染线程快照;drawEye3d 与桌面场景共用同一相机) */
    private float[] snapshotView() {
        float[] q = new float[4];
        synchronized (mPoseLock) { System.arraycopy(mQ, 0, q, 0, 4); }
        return rotMatFromQuat(new float[]{-q[0], -q[1], -q[2], q[3]});
    }

    /** 当前头位姿原值(桌面射线起点用;docs/07 §2 头系锚点) */
    private float[] snapshotQ() {
        float[] q = new float[4];
        synchronized (mPoseLock) { System.arraycopy(mQ, 0, q, 0, 4); }
        return q;
    }

    /** 桌面单眼(带 SBS 半屏物理旋转的相机 roll 补偿, 与 drawEye3d 的 rollImg 同规则;
     *  2026-10-08 镜下实测: 无补偿时整个场景旋转 90°——背景倒置/宽面板变竖条) */
    private void drawSceneEye(com.vrglass.glasstheater.desk.DeskScene s, float[] V,
            int vx, int vy, int vpw, int vph, int rollImg) {
        float[] Rcam = new float[16];
        Matrix.setIdentityM(Rcam, 0);
        Matrix.rotateM(Rcam, 0, rollImg, 0, 0, 1);
        float[] Veye = new float[16];
        Matrix.multiplyMM(Veye, 0, Rcam, 0, V, 0);
        float[] proj = new float[16];
        Matrix.perspectiveM(proj, 0, fovY(), vpw / (float) vph, 0.05f, 200f);
        s.drawEye(vx, vy, vpw, vph, proj, Veye);
    }

    private volatile Thread mThread;
    private volatile boolean mRunning;
    private volatile Surface mPendingOut;
    private volatile int mVideoW, mVideoH;
    private volatile int mMode = 1;
    private volatile boolean mFill;
    private volatile int mMirror = 0;   /* 0原始 1居中方大 2旋转铺满 */
    private volatile float mScale = 1.0f; /* 画面占比, 往后推=调小 */
    private volatile boolean mFrameDirty = true;
    private volatile Surface mInput;
    private int mMediaOesTex;   // P3 迭代五: 媒体/海报墙 OES 纹理 id(drawEye3d 显式回绑)
    private volatile Host mHost;
    private final Object mLock = new Object();
    private android.os.HandlerThread mCbThread;

    /* ---- V2: 3DoF 头动追踪巨幕(docs/02 落地路径第 4 步) ---- */
    private volatile boolean m3dof;
    /* DES-VR01 K2(P3 显示批 B2;迭代五定档): 巨幕虚拟距离旋钮(米, 正值)。
     *  出厂默认 4.5=用户镜下定档(2026-10-11), 与张角按「世界尺寸不变」语义配对
     *  (wallScreenDeg: 幕布恒 3.606×2.028m, 4.5m→43.67°)。
     *  单源: DeskScene 海报墙命中代理(z=-WALL_Z)与巨幕投影(mDist=+WALL_Z)同读本旋钮;
     *  广播口=WALL_Z(VdDiagReceiver, 2.0-6.0 钳位)。 */
    private static volatile float WALL_Z = 4.5f;
    public static void setWallZ(float z) { WALL_Z = z; }
    public static float wallZ() { return WALL_Z; }

    private volatile float mDist = WALL_Z;     // 巨幕距离(米;初值同源 K2, setScreenParams 仍可覆写)
    private volatile float mScreenDeg =
            com.vrglass.glasstheater.desk.DeskScene.wallScreenDeg(WALL_Z);   // 与 K2 世界尺寸语义配对(3.0 时=62f 逐位同旧)
    private volatile boolean mSbs3d;           // SBS 左右 3D 分目
    private final Object mPoseLock = new Object();
    private final float[] mQ = {0, 0, 0, 1};   // 显示位姿 x,y,z,w(回正后,IMU 世界系)
    private volatile long mPoseMs;             // 0=尚无数据
    private long mLastQLog;                    // 渲染侧诊断日志节流

    public void start(Surface out, Host host) {
        mHost = host;
        mPendingOut = out;
        mRunning = true;
        mFrameDirty = true;
        Thread t = new Thread(new Runnable() { @Override public void run() { loop(); } }, "VrGl");
        mThread = t;
        t.start();
    }

    public void stop() {
        mRunning = false;
        kick();
        Thread t = mThread;
        mThread = null;
        if (t != null) {
            t.interrupt();
            try { t.join(1000); } catch (InterruptedException ignored) { }
        }
        if (mCbThread != null) {
            mCbThread.quitSafely();
            mCbThread = null;
        }
    }

    public Surface getInputSurface() { return mInput; }

    public void setVideoSize(int w, int h) { mVideoW = w; mVideoH = h; mFrameDirty = true; kick(); }
    public void setMode(int m) { mMode = m; mFrameDirty = true; kick(); }
    public void setFill(boolean f) { mFill = f; mFrameDirty = true; kick(); }
    public void setMirrorMode(int m) { mMirror = m; mFrameDirty = true; kick(); }
    public void setScale(float f) { mScale = f; mFrameDirty = true; kick(); }

    /** SBS 左右 3D:左眼取左半幅、右眼取右半幅(双眼视差→立体感) */
    public void setSbs3d(boolean on) { mSbs3d = on; mFrameDirty = true; kick(); }

    /** 3DoF 开关:开=连续渲染+四元数旋转巨幕(世界锚定);关=原 2D SBS 管道 */
    public void set3dof(boolean on) {
        m3dof = on;
        if (!on) mPoseMs = 0;
        mFrameDirty = true;
        kick();
    }

    /** IMU 线程投喂位姿(x,y,z,w,回正后) */
    public void setPose(float x, float y, float z, float w) {
        synchronized (mPoseLock) {
            mQ[0] = x; mQ[1] = y; mQ[2] = z; mQ[3] = w;
        }
        mPoseMs = android.os.SystemClock.uptimeMillis();
    }
    public void setScreenParams(float distM, float horizDeg) {
        mDist = distM; mScreenDeg = horizDeg; mFrameDirty = true; kick();
    }

    private void kick() { synchronized (mLock) { mLock.notifyAll(); } }

    /* ---- DEV-T1 帧时间统计: GL 线程写/任意线程经只读方法读(不新增 public static 可变字段——刹车令);
     *   只加 long 计数与 SystemClock 计时, 渲染逻辑零改动, 无每帧堆分配 ---- */
    private static final long SLOW_FRAME_NS = 11_000_000L;   // 90Hz 帧预算 ≈11.1ms
    private static volatile long sFramesRendered;            // 已渲染帧数(全实例累计)
    private static volatile long sFramesSlow;                // 单帧耗时 >11ms 的慢帧数

    /* ---- DEV-KNOB 帧计时拆分(EXP-04 定位 MTP 瓶颈): 把 DEV-T1 的总慢帧拆成两段分别计数+最大值。
     *   渲染段=帧起点(fStartNs,含 updateTexImage+draw 调用)→swap 前; swap 段=eglSwapBuffers 阻塞
     *   (通常=等 vsync/缓冲背压)。渲染段超限=CPU/GPU 绘制瓶颈; swap 段超限=present 阻塞。
     *   GL 线程单写者,volatile 仅保证跨线程读可见;渲染逻辑/总慢帧计数语义零改动。---- */
    private static volatile long sFramesDrawSlow;            // 渲染段 >11ms 帧数
    private static volatile long sFramesSwapSlow;            // swap 段 >11ms 帧数
    private static volatile long sMaxDrawNs;                 // 渲染段单帧最大耗时
    private static volatile long sMaxSwapNs;                 // swap 段单帧最大耗时

    /* FIX-01②: 首帧就绪标志(handoff 零空档切换判据)。只加标志位,渲染路径零改动;
     * 首次 eglSwapBuffers 成功后置位;每实例独立(start→新 loop 新标志)。§9.7 4s 稳定窗未触碰。 */
    private volatile boolean mFirstFrameDone;

    /** 首帧是否已上屏( handoff 判据;false=GL 未出帧,撤旧 Presentation 会露空档 ) */
    public boolean isFirstFrameDone() { return mFirstFrameDone; }

    /** 已渲染总帧数(诊断只读; 自进程起含全部渲染器实例) */
    public static long statFrames() { return sFramesRendered; }

    /** >11ms 慢帧数(诊断只读; 换算慢帧率请与 statFrames 同时刻取样) */
    public static long statSlowFrames() { return sFramesSlow; }

    /* ---- DEV-KNOB: 帧计时拆分只读出口(cmd framesnap / 诊断中心用) ---- */
    /** 渲染段(updateTexImage+draw)>11ms 帧数(诊断只读) */
    public static long statSlowDrawFrames() { return sFramesDrawSlow; }
    /** swap 段(eglSwapBuffers)>11ms 帧数(诊断只读; 大=present 阻塞等 vsync) */
    public static long statSlowSwapFrames() { return sFramesSwapSlow; }
    /** 渲染段单帧最大耗时 ms(诊断只读) */
    public static float statMaxDrawMs() { return sMaxDrawNs / 1_000_000f; }
    /** swap 段单帧最大耗时 ms(诊断只读) */
    public static float statMaxSwapMs() { return sMaxSwapNs / 1_000_000f; }

    /** 帧计时拆分一行快照(logcat/toast 用,只读;与 statFrames 同进程累计) */
    public static String statFrameSplit() {
        return "帧拆分 总=" + sFramesRendered + " 慢=" + sFramesSlow
                + " 渲染段慢=" + sFramesDrawSlow + " swap段慢=" + sFramesSwapSlow
                + String.format(" max渲染=%.1fms maxSwap=%.1fms",
                        sMaxDrawNs / 1_000_000f, sMaxSwapNs / 1_000_000f);
    }

    private void loop() {
        /* DEV-T1(R3): EGL 初始化失败路径逐级释放已分配资源并记日志后退出(原五处静默裸退);
         * happy path(全部成功)路径与渲染行为零改动。roll/FOV/轴系/投影数学未触碰。 */
        EGLDisplay disp = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(disp, ver, 0, ver, 1)) {          // R3-①: 尚无资源可释, 记日志即退
            android.util.Log.w(TAG, "EGL eglInitialize 失败, 渲染线程退出 disp=" + disp);
            return;
        }
        int[] cfgAttr = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE};
        int[] num = new int[1];
        EGLConfig[] cfg = new EGLConfig[1];
        EGL14.eglChooseConfig(disp, cfgAttr, 0, cfg, 0, 1, num, 0);
        if (num[0] == 0) {                                         // R3-②: display 已初始化 → terminate
            android.util.Log.w(TAG, "EGL 无可用 config, 渲染线程退出");
            EGL14.eglTerminate(disp);
            return;
        }
        int[] ctxAttr = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        EGLContext ctx = EGL14.eglCreateContext(disp, cfg[0], EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
        if (ctx == EGL14.EGL_NO_CONTEXT) {                         // R3-③: 同上
            android.util.Log.w(TAG, "EGL createContext 失败 err=0x"
                    + Integer.toHexString(EGL14.eglGetError()));
            EGL14.eglTerminate(disp);
            return;
        }
        EGLSurface eglOut = EGL14.eglCreateWindowSurface(disp, cfg[0], mPendingOut, new int[]{EGL14.EGL_NONE}, 0);
        if (eglOut == EGL14.EGL_NO_SURFACE) {                      // R3-④: 补删 context
            android.util.Log.w(TAG, "EGL createWindowSurface 失败 err=0x"
                    + Integer.toHexString(EGL14.eglGetError()));
            EGL14.eglDestroyContext(disp, ctx);
            EGL14.eglTerminate(disp);
            return;
        }
        if (!EGL14.eglMakeCurrent(disp, eglOut, eglOut, ctx)) {    // R3-⑤: 补删 surface+context
            android.util.Log.w(TAG, "EGL makeCurrent 失败 err=0x"
                    + Integer.toHexString(EGL14.eglGetError()));
            EGL14.eglDestroySurface(disp, eglOut);
            EGL14.eglDestroyContext(disp, ctx);
            EGL14.eglTerminate(disp);
            return;
        }

        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        mMediaOesTex = tex[0];   // P3 迭代五: 墙面显式回绑用(场景面板会抢占 unit0 OES 绑定)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0]);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        mCbThread = new android.os.HandlerThread("VrGlCb");
        mCbThread.start();
        android.os.Handler cbh = new android.os.Handler(mCbThread.getLooper());
        SurfaceTexture st = new SurfaceTexture(tex[0]);
        st.setDefaultBufferSize(1280, 720);
        Surface in = new Surface(st);
        mInput = in;
        Host host = mHost;
        if (host != null) host.onInputSurface(in);

        int prog = buildProgram();
        int aPos = GLES20.glGetAttribLocation(prog, "aPos");
        int uXform = GLES20.glGetUniformLocation(prog, "uXform");
        int uCrop = GLES20.glGetUniformLocation(prog, "uCrop");
        int uST = GLES20.glGetUniformLocation(prog, "uST");
        int uTex = GLES20.glGetUniformLocation(prog, "uTex");

        /* 3DoF 透视管线 */
        int prog3 = buildProgram3();
        int aPos3 = GLES20.glGetAttribLocation(prog3, "aPos3");
        int aUV = GLES20.glGetAttribLocation(prog3, "aUV");
        int uMVP = GLES20.glGetUniformLocation(prog3, "uMVP");
        int uCrop3 = GLES20.glGetUniformLocation(prog3, "uCrop");
        int uST3 = GLES20.glGetUniformLocation(prog3, "uST");
        int uTex3 = GLES20.glGetUniformLocation(prog3, "uTex");

        final Object frameLock = new Object();
        st.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
            @Override public void onFrameAvailable(SurfaceTexture s) {
                mFrameDirty = true;
                synchronized (frameLock) { frameLock.notifyAll(); }
            }
        }, cbh);
        float[] xform = new float[16];
        long mLastTexLog = 0;
        long lastRender = 0;
        int lastW = 0, lastH = 0;

        while (mRunning) {
            synchronized (frameLock) {
                try { frameLock.wait(m3dof ? 6 : 50); } catch (InterruptedException ignored) { }
            }
            if (!mRunning) break;
            long nowN = System.nanoTime();
            if (nowN - lastRender > 100_000_000L) mFrameDirty = true;  /* 100ms 兜底 */
            if (!mFrameDirty && !m3dof) continue;   /* 3DoF=头在动,每圈都画(swap 阻塞到 90Hz) */
            lastRender = nowN;
            long fStartNs = android.os.SystemClock.elapsedRealtimeNanos();   // DEV-T1: 帧计时起点(long 原语, 无堆分配)
            if (mFrameDirty) {
                try {
                    st.updateTexImage();
                } catch (Exception e) {
                    if (!m3dof) continue;
                }
                mFrameDirty = false;
                st.getTransformMatrix(xform);
            }

            int[] sz = new int[2];
            EGL14.eglQuerySurface(disp, eglOut, EGL14.EGL_WIDTH, sz, 0);
            EGL14.eglQuerySurface(disp, eglOut, EGL14.EGL_HEIGHT, sz, 1);
            int W = sz[0], H = sz[1];
            int vw = mVideoW > 0 ? mVideoW : 1280;
            int vh = mVideoH > 0 ? mVideoH : 720;
            int mode = mMode;
            int mirror = mMirror;

            /* VirtualDisplay 不会自己改缓冲尺寸 → 必须跟随 */
            if (vw != lastW || vh != lastH) {
                try { st.setDefaultBufferSize(vw, vh); } catch (Exception ignored) { }
                lastW = vw; lastH = vh;
                mFrameDirty = true;
            }

            /* 桌面链路遥测:texTs=0 ⇒ VD 从未产出帧(内容源问题);非 0 ⇒ 帧已进纹理(绘制侧问题) */
            if (nowN - mLastTexLog > 5_000_000_000L) {   // DEV-AXIS: 5s·纳秒域(旧 5000 单位错: nowN=nanoTime, 5000ns<帧间隔恒真→每帧刷, DESK3D §6-⑦ 移交)
                mLastTexLog = nowN;
                android.util.Log.i("Desk", "GL循环 W=" + W + " H=" + H
                        + " mode=" + mode + " texTs=" + st.getTimestamp()
                        + " videoWH=" + mVideoW + "x" + mVideoH);
            }
            /* 裁切窗(uv)与有效内容尺寸 */
            float cx0 = 0f, cy0 = 0f, cx1 = 1f, cy1 = 1f;
            int rotX = 0;
            int vw2 = vw, vh2b = vh;
            if (mirror == 1 && vh > vw) {           /* 居中方大: 裁中央正方形 */
                float frac = vw / (float) vh;
                cy0 = (1f - frac) / 2f;
                cy1 = 1f - cy0;
                vh2b = vw;                           /* 方形内容 */
            }
            if (mirror == 2) rotX = 90;              /* 旋转铺满 */

            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glUseProgram(prog);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0]);
            GLES20.glUniform1i(uTex, 0);
            GLES20.glUniformMatrix4fv(uST, 1, false, xform, 0);

            GLES20.glUniform4f(uCrop, cx0, cy0, cx1, cy1);
            float midX = cx0 + (cx1 - cx0) * 0.5f;          // SBS 3D:左右半幅分界
            int eyeW = mSbs3d ? Math.max(1, vw2 / 2) : vw2; // SBS 时单眼内容宽=整幅一半(修正宽高比)
            /* DEV-DISTORT H4: distgrid=镜上对照网格诊断态(独占画面, 不走任何常规绘制);
             * 关(默认)时本分支短路, 下方路径与旧版逐位一致。 */
            if (LensWarp.grid()) {
                drawDistGrid(W, H);
            } else if (m3dof) {
                /* SBS 双视口,左右眼同姿(3DoF);roll 对齐面板几何(SBS-B: 左+90/右-90)。
                 * SBS 3D:左眼取左半幅、右眼取右半幅(uCrop 半窗),宽高比按单眼内容算 */
                int rL = ((mode == 1) ? -90 : 90) + rotX;
                int rR = ((mode == 1) ? 90 : -90) + rotX;
                if (mSingleEye) {
                    /* 预览模式(无眼镜自测):整屏单眼, 无物理旋转 */
                    if (mScene != null) {
                        com.vrglass.glasstheater.desk.DeskScene sc = mScene;
                        sc.setBootRoll(rotX);
                        sc.setHeadPose(snapshotQ());
                        drawSceneEye(sc, snapshotView(), 0, 0, W, H, 0);   // 镜下实测(2026-10-08): 场景无 roll 才正
                    }
                    drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                            xform, cx0, cy0, cx1, cy1, 0, 0, W, H, vw2, vh2b, rotX);
                } else {
                if (mScene != null) {
                    com.vrglass.glasstheater.desk.DeskScene sc = mScene;
                    sc.setBootRoll(rL);
                    sc.setHeadPose(snapshotQ());
                    float[] V = snapshotView();
                    drawSceneEye(sc, V, 0, 0, W / 2, H, rL);     // 场景与 boot/视频墙同规则: 每眼 rL/rR(boot 实测正立佐证)
                    sc.setBootRoll(rR);
                    drawSceneEye(sc, V, W / 2, 0, W / 2, H, rR);
                }
                if (mSbs3d) {
                    drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                            xform, cx0, cy0, midX, cy1, 0, 0, W / 2, H, eyeW, vh2b, rL);
                    drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                            xform, midX, cy0, cx1, cy1, W / 2, 0, W / 2, H, eyeW, vh2b, rR);
                } else {
                    drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                            xform, cx0, cy0, cx1, cy1, 0, 0, W / 2, H, vw2, vh2b, rL);
                    drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                            xform, cx0, cy0, cx1, cy1, W / 2, 0, W / 2, H, vw2, vh2b, rR);
                }
                }
            } else if (mode == 0) {
                drawViewport(aPos, uXform, 0, 0, W, H, vw2, vh2b, rotX, mFill, mScale);
            } else {
                int rL = ((mode == 1) ? -90 : 90) + rotX;
                int rR = ((mode == 1) ? 90 : -90) + rotX;
                if (mSbs3d) {
                    GLES20.glUniform4f(uCrop, cx0, cy0, midX, cy1);
                    drawViewport(aPos, uXform, 0, 0, W / 2, H, eyeW, vh2b, rL, mFill, mScale);
                    GLES20.glUniform4f(uCrop, midX, cy0, cx1, cy1);
                    drawViewport(aPos, uXform, W / 2, 0, W / 2, H, eyeW, vh2b, rR, mFill, mScale);
                } else {
                    drawViewport(aPos, uXform, 0, 0, W / 2, H, vw2, vh2b, rL, mFill, mScale);
                    drawViewport(aPos, uXform, W / 2, 0, W / 2, H, vw2, vh2b, rR, mFill, mScale);
                }
            }
            /* DEV-KNOB: swap 段计时起点=渲染段终点(渲染段含 fStartNs 起的 updateTexImage+draw 全程) */
            long swap0Ns = android.os.SystemClock.elapsedRealtimeNanos();
            EGL14.eglSwapBuffers(disp, eglOut);
            long swap1Ns = android.os.SystemClock.elapsedRealtimeNanos();
            long drawNs = swap0Ns - fStartNs;   // 渲染段
            long swapNs = swap1Ns - swap0Ns;    // swap 段(present 阻塞)
            if (drawNs > SLOW_FRAME_NS) sFramesDrawSlow++;   // >11ms=绘制侧瓶颈(CPU/GPU)
            if (swapNs > SLOW_FRAME_NS) sFramesSwapSlow++;   // >11ms=present 阻塞(vsync/背压)
            if (drawNs > sMaxDrawNs) sMaxDrawNs = drawNs;    // GL 线程单写者,volatile 供跨线程读
            if (swapNs > sMaxSwapNs) sMaxSwapNs = swapNs;
            if (!mFirstFrameDone) mFirstFrameDone = true;   // FIX-01②: 首帧已上屏(仅标志位写入)
            if (android.os.SystemClock.elapsedRealtimeNanos() - fStartNs > SLOW_FRAME_NS) {
                sFramesSlow++;                       // DEV-T1: >11ms 慢帧计数(含 swap 等 vsync 阻塞;语义不动)
            }
            sFramesRendered++;                       // DEV-T1: 渲染帧总数
        }

        try { st.setOnFrameAvailableListener(null); } catch (Exception ignored) { }
        try { in.release(); st.release(); } catch (Exception ignored) { }
        mInput = null;
        GLES20.glDeleteProgram(prog);
        GLES20.glDeleteProgram(prog3);
        /* DEV-DISTORT H5: 懒建的 warp/网格 program 随 context 销毁(off 时为 0, 空操作) */
        if (mProgWarp > 0) GLES20.glDeleteProgram(mProgWarp);
        if (mProgGrid > 0) GLES20.glDeleteProgram(mProgGrid);
        mProgWarp = 0; mProgGrid = 0;
        GLES20.glDeleteTextures(1, tex, 0);
        EGL14.eglMakeCurrent(disp, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroySurface(disp, eglOut);
        EGL14.eglDestroyContext(disp, ctx);
    }

    /**
     * V2 3DoF 单眼:透视投影 + 四元数视图,巨幕 quad 世界锚定。
     * 约定:G = A ⊗ Q ⊗ B,Q=显示位姿(回正后 identity);
     *   A=Rx(-90°) IMU世界(ẑ=上)→GL世界(+Y=上);B=Rx(+90°) 头体系约定(forward=+Y,up=+Z)。
     *   回正时 A⊗B=I → 相机正对 (0,0,-dist) 的巨幕。rollImg 对齐面板几何(图像+θ ⟺ 相机 roll -θ)。
     */
    private void drawEye3d(int prog, int aPos, int aUV, int uMVP, int uST, int uCrop, int uTex,
            float[] xform, float cx0, float cy0, float cx1, float cy1,
            int vx, int vy, int vpw, int vph, int contW, int contH, int rollImg) {
        /* DEV-DISTORT H2: 畸变预校正开且 3D 场景在线 → 换 warp mesh 路径(华为同款思路);
         * off(默认)或纯视频路径(mScene==null)走下方原代码, 与旧版逐位一致。
         * warp 只动「采哪里的纹」, MVP/roll/FOV/轴系与原路径同一公式(H3 镜像), 投影零改动。 */
        if (mScene != null && LensWarp.enabled() && ensureWarpRes()) {
            drawEye3dWarp(xform, cx0, cy0, cx1, cy1, vx, vy, vpw, vph, contW, contH, rollImg);
            return;
        }
        GLES20.glUseProgram(prog);
        // P3 迭代五修复: drawSceneEye 里 ViewPanel(OES 面板)会把 unit0 的 OES 绑定改成
        // 设置面板纹理, 本方法原先依赖 init 期遗留绑定 → 海报墙显示设置内容(插镜实锤)。
        // 墙必须显式回绑媒体纹理(一行级绑定修复, 非结构性改动;登记红线偏离)。
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mMediaOesTex);
        GLES20.glUniformMatrix4fv(uST, 1, false, xform, 0);
        GLES20.glUniform4f(uCrop, cx0, cy0, cx1, cy1);
        GLES20.glUniform1i(uTex, 0);

        float[] q = new float[4];
        synchronized (mPoseLock) { System.arraycopy(mQ, 0, q, 0, 4); }
        /* G = Q 直接用(2026-10-06 实测定案):Q 的数值系=回正体轴(x右/y上/z后),
         * 与 GL 相机静止系一一对应(ŷ_b↦+Y上、-ẑ_b↦-Z视线、x̂_b↦+X右),无需任何固定共轭。
         * 旧写法 A⊗Q⊗conj(A) 会把 yaw(绕ŷ_b)共轭到视轴 roll、roll(绕ẑ_b)共轭到 yaw
         * ——实测症状"低头抬头正确、摇头屏幕跟着移动和旋转"完全吻合。 */
        float[] G = q;

        /* 诊断:每秒一条渲染侧位姿(与 ImuReader 的 流/gyro窗 行并排对比,定位投递链路) */
        long nowMs = android.os.SystemClock.uptimeMillis();
        if (nowMs - mLastQLog >= 1000) {
            mLastQLog = nowMs;
            android.util.Log.i("ImuReader", String.format(
                    "渲染侧Q q=[%.3f %.3f %.3f %.3f] age=%dms G=[%.3f %.3f %.3f %.3f]",
                    q[0], q[1], q[2], q[3], nowMs - mPoseMs, G[0], G[1], G[2], G[3]));
        }

        /* 巨幕 quad(世界系,z 轴负方向) */
        float d = mDist;
        float halfW = d * (float) Math.tan(Math.toRadians(mScreenDeg) / 2f) * Math.max(0.2f, mScale);
        float aspect = contH > 0 ? contW / (float) contH : 16f / 9f;
        float halfH = halfW / aspect;

        float[] V = rotMatFromQuat(new float[]{-G[0], -G[1], -G[2], G[3]});  // R(G)ᵀ
        float[] proj = new float[16];
        Matrix.perspectiveM(proj, 0, fovY(), vpw / (float) vph, 0.05f, 200f);
        float[] Rcam = new float[16];
        Matrix.setIdentityM(Rcam, 0);
        Matrix.rotateM(Rcam, 0, rollImg, 0, 0, 1);       // 相机 roll +rollImg(实测:-号会 180° 颠倒)
        float[] Veye = new float[16];
        Matrix.multiplyMM(Veye, 0, Rcam, 0, V, 0);
        float[] mvp = new float[16];
        Matrix.multiplyMM(mvp, 0, proj, 0, Veye, 0);
        GLES20.glUniformMatrix4fv(uMVP, 1, false, mvp, 0);

        mQuadPos.position(0);
        mQuadPos.put(new float[]{
                -halfW, -halfH, -d,
                 halfW, -halfH, -d,
                -halfW,  halfH, -d,
                 halfW,  halfH, -d}).position(0);
        mQuadUV.position(0);
        mQuadUV.put(new float[]{0, 0, 1, 0, 0, 1, 1, 1}).position(0);

        GLES20.glViewport(vx, vy, vpw, vph);
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, mQuadPos);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aUV, 2, GLES20.GL_FLOAT, false, 0, mQuadUV);
        GLES20.glEnableVertexAttribArray(aUV);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private static final float[] AX_A = qFromAxisAngle(1, 0, 0, -90);  // ẑ上→+Y
    private static final float[] AX_B = qFromAxisAngle(1, 0, 0, 90);   // 体轴约定 fwd=+Y,up=+Z
    private static final float FOV_Y = 78f;
    private final FloatBuffer mQuadPos = ByteBuffer.allocateDirect(12 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final FloatBuffer mQuadUV = ByteBuffer.allocateDirect(8 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();

    /* ---- DEV-DISTORT H1: 镜片畸变预校正 GL 资源(懒建, 首次 diston 才编译/烘焙; off=全 null 零开销) ----
     * 网格静态烘焙一次(33×25 段, EXP-04 §3-A 建议 32×24 足够), 每帧只更新 4 个 uniform,
     * 零逐帧堆分配(位姿/MVP 全部走预分配 scratch)。draw call 与 quad 路径 1:1(每眼仍 1 次)。 */
    private int mProgWarp;                 // 0=未建
    private int mWPos, mWMVP, mWST, mWCrop, mWTex, mWQuad, mWNdc, mWK, mWC, mWS;
    private FloatBuffer mMeshPos;          // 单位平面网格顶点[-1,1]²(z=0), 静态
    private java.nio.ShortBuffer mMeshIdx; // 三角形索引, 静态
    private int mMeshIdxCount;
    /* 网格对照诊断(distgrid)资源, 同样懒建 */
    private int mProgGrid;
    private int mGPos, mGWK, mGWC, mGWS, mGColor, mGYOff, mGFlag;
    private FloatBuffer mGridBuf;
    private int mGridVertCount;
    /* warp 路径预分配 scratch(避免每帧堆分配; 仅 GL 线程触碰) */
    private final float[] mSq = new float[4], mSqn = new float[4], mSV = new float[16],
            mSProj = new float[16], mSRcam = new float[16], mSVeye = new float[16],
            mSmvp = new float[16];

    /** 哈密顿积 (x,y,z,w) */
    private static float[] quatMul(float[] a, float[] b, float[] out) {
        float ax = a[0], ay = a[1], az = a[2], aw = a[3];
        float bx = b[0], by = b[1], bz = b[2], bw = b[3];
        float[] r = out != null ? out : new float[4];
        r[0] = aw * bx + ax * bw + ay * bz - az * by;
        r[1] = aw * by - ax * bz + ay * bw + az * bx;
        r[2] = aw * bz + ax * by - ay * bx + az * bw;
        r[3] = aw * bw - ax * bx - ay * by - az * bz;
        return r;
    }

    private static float[] qFromAxisAngle(int x, int y, int z, float deg) {
        float h = (float) Math.toRadians(deg) / 2f;
        float s = (float) Math.sin(h);
        return new float[]{x * s, y * s, z * s, (float) Math.cos(h)};
    }

    /** 单位四元数 → 旋转矩阵(列主序)。DEV-DISTORT: 原签名保留(原路径 snapshotView/drawEye3d
     *  逐位不动), 实现委托预分配版, 数值与旧实现完全一致。 */
    private static float[] rotMatFromQuat(float[] q) {
        float[] r = new float[16];
        rotMatFromQuat(q, r);
        return r;
    }

    /** 单位四元数 → 旋转矩阵(列主序, 写入调用方预分配 out;DEV-DISTORT warp 路径零堆分配用) */
    private static void rotMatFromQuat(float[] q, float[] out) {
        float x = q[0], y = q[1], z = q[2], w = q[3];
        float xx = x * x, yy = y * y, zz = z * z;
        float xy = x * y, xz = x * z, yz = y * z;
        float wx = w * x, wy = w * y, wz = w * z;
        out[0] = 1 - 2 * (yy + zz); out[1] = 2 * (xy + wz); out[2] = 2 * (xz - wy); out[3] = 0;
        out[4] = 2 * (xy - wz); out[5] = 1 - 2 * (xx + zz); out[6] = 2 * (yz + wx); out[7] = 0;
        out[8] = 2 * (xz + wy); out[9] = 2 * (yz - wx); out[10] = 1 - 2 * (xx + yy); out[11] = 0;
        out[12] = 0; out[13] = 0; out[14] = 0; out[15] = 1;
    }

    /* ================================================================
     * DEV-DISTORT H3: 镜片畸变预校正 warp mesh(华为同款思路, EXP-04 §3 路线A)
     * 模型: s(r)=k0+k1·r²+k2·r⁴+k3·r⁶(LensWarp 注释与报告§2);顶点着色器把采样 UV 按
     * s(r)/s(R) 预扭曲(R=巨幕角点 NDC 半径, 角点钉住→不扩 FOV/不动投影矩阵, 红线合规)。
     * 网格静态烘焙一次;每帧仅 4 组 uniform;零逐帧堆分配;每眼仍 1 次 draw call。
     * ================================================================ */
    private static final int WARP_SEG_X = 32, WARP_SEG_Y = 24;

    /** warp 版单眼巨幕——位姿/MVP 逐行镜像 drawEye3d(两处同源, 勿单边修改);
     * 差异仅: progWarp + 静态 33×25 网格 + 着色器内 UV 预扭曲。 */
    private void drawEye3dWarp(float[] xform, float cx0, float cy0, float cx1, float cy1,
            int vx, int vy, int vpw, int vph, int contW, int contH, int rollImg) {
        GLES20.glUseProgram(mProgWarp);
        // P3 迭代五: 同 drawEye3d——场景面板抢占 unit0 OES 绑定后墙须显式回绑媒体纹理
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mMediaOesTex);
        GLES20.glUniformMatrix4fv(mWST, 1, false, xform, 0);
        GLES20.glUniform4f(mWCrop, cx0, cy0, cx1, cy1);
        GLES20.glUniform1i(mWTex, 0);

        synchronized (mPoseLock) { System.arraycopy(mQ, 0, mSq, 0, 4); }
        /* G=Q 直用约定与 drawEye3d 同(2026-10-06 实测定案, 详见其注释) */
        mSqn[0] = -mSq[0]; mSqn[1] = -mSq[1]; mSqn[2] = -mSq[2]; mSqn[3] = mSq[3];
        rotMatFromQuat(mSqn, mSV);                                   // R(G)ᵀ

        float d = mDist;
        float scale = Math.max(0.2f, mScale);
        float halfW = d * (float) Math.tan(Math.toRadians(mScreenDeg) / 2f) * scale;
        float aspect = contH > 0 ? contW / (float) contH : 16f / 9f;
        float halfH = halfW / aspect;

        Matrix.perspectiveM(mSProj, 0, fovY(), vpw / (float) vph, 0.05f, 200f);
        Matrix.setIdentityM(mSRcam, 0);
        Matrix.rotateM(mSRcam, 0, rollImg, 0, 0, 1);
        Matrix.multiplyMM(mSVeye, 0, mSRcam, 0, mSV, 0);
        Matrix.multiplyMM(mSmvp, 0, mSProj, 0, mSVeye, 0);
        GLES20.glUniformMatrix4fv(mWMVP, 1, false, mSmvp, 0);

        /* 巨幕角点在该眼视口 NDC 的半径(与 d 无关: 分子分母同含 d;随 scale/aspect/FOV 变) */
        float t = (float) Math.tan(Math.toRadians(fovY()) / 2f);
        float tanH = (float) Math.tan(Math.toRadians(mScreenDeg) / 2f) * scale;
        float nX = tanH / (t * (vpw / (float) vph));
        float nY = tanH / (t * aspect);
        float k0 = LensWarp.k0(), k1 = LensWarp.k1(), k2 = LensWarp.k2(), k3 = LensWarp.k3();
        float r2c = nX * nX + nY * nY;
        float denom = k0 + k1 * r2c + k2 * r2c * r2c + k3 * r2c * r2c * r2c;
        float ws = Math.abs(denom) > 1e-4f ? 1f / denom : 1f;   // 退化参数保护
        GLES20.glUniform3f(mWQuad, halfW, halfH, -d);
        GLES20.glUniform2f(mWNdc, nX, nY);
        GLES20.glUniform4f(mWK, k0, k1, k2, k3);
        GLES20.glUniform2f(mWC, LensWarp.cx(), LensWarp.cy());
        GLES20.glUniform1f(mWS, ws);

        GLES20.glViewport(vx, vy, vpw, vph);
        mMeshPos.position(0);
        GLES20.glVertexAttribPointer(mWPos, 3, GLES20.GL_FLOAT, false, 0, mMeshPos);
        GLES20.glEnableVertexAttribArray(mWPos);
        mMeshIdx.position(0);
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, mMeshIdxCount, GLES20.GL_UNSIGNED_SHORT, mMeshIdx);
    }

    /** 懒建 warp 资源(仅 GL 线程调用);失败置 -1 哨兵不再重试(渲染不中断, 回落原路径)。 */
    private boolean ensureWarpRes() {
        if (mProgWarp != 0) return mProgWarp > 0;
        int p = buildWarpProgram();
        if (p == 0) { mProgWarp = -1; return false; }
        mWPos = GLES20.glGetAttribLocation(p, "aPos3");
        mWMVP = GLES20.glGetUniformLocation(p, "uMVP");
        mWST = GLES20.glGetUniformLocation(p, "uST");
        mWCrop = GLES20.glGetUniformLocation(p, "uCrop");
        mWTex = GLES20.glGetUniformLocation(p, "uTex");
        mWQuad = GLES20.glGetUniformLocation(p, "uQuad");
        mWNdc = GLES20.glGetUniformLocation(p, "uNdc");
        mWK = GLES20.glGetUniformLocation(p, "uWK");
        mWC = GLES20.glGetUniformLocation(p, "uWC");
        mWS = GLES20.glGetUniformLocation(p, "uWS");
        buildWarpMesh();
        if (mWPos < 0 || mWMVP < 0 || mWST < 0 || mWCrop < 0 || mWTex < 0
                || mWQuad < 0 || mWNdc < 0 || mWK < 0 || mWC < 0 || mWS < 0
                || mMeshIdxCount == 0) {
            GLES20.glDeleteProgram(p);
            android.util.Log.w(TAG, "DEV-DISTORT warp 资源构建失败, 回落原路径");
            mProgWarp = -1;
            return false;
        }
        mProgWarp = p;
        android.util.Log.i(TAG, "DEV-DISTORT warp mesh 就绪 " + WARP_SEG_X + "x" + WARP_SEG_Y
                + " 段 k=" + LensWarp.state());
        return true;
    }

    /** warp 着色器: 位置=单位平面×巨幕尺寸(MVP 与 quad 路径同);采样 UV=径向多项式预扭曲。 */
    private static int buildWarpProgram() {
        String vs = "attribute vec3 aPos3;\n"
                + "uniform mat4 uMVP;\n"
                + "uniform mat4 uST;\n"
                + "uniform vec4 uCrop;\n"
                + "uniform vec3 uQuad;\n"      // (halfW, halfH, -d)
                + "uniform vec2 uNdc;\n"       // 巨幕角点 NDC 半径
                + "uniform vec4 uWK;\n"        // k0..k3
                + "uniform vec2 uWC;\n"        // 畸变中心
                + "uniform float uWS;\n"       // 1/poly(|uNdc|)
                + "varying vec2 vTC;\n"
                + "void main(){"
                + " gl_Position = uMVP * vec4(aPos3.x*uQuad.x, aPos3.y*uQuad.y, uQuad.z, 1.0);"
                + " vec2 dvec = aPos3.xy*uNdc - uWC;"
                + " float r2 = dot(dvec,dvec);"
                + " float s = (uWK.x + uWK.y*r2 + uWK.z*r2*r2 + uWK.w*r2*r2*r2) * uWS;"
                + " vec2 uvw = 0.5 + 0.5*(uWC + dvec*s)/uNdc;"
                + " vTC = (uST * vec4(mix(uCrop.xy, uCrop.zw, uvw),0.0,1.0)).xy; }";
        String fs = "#extension GL_OES_EGL_image_external : require\n"
                + "precision mediump float;\n"
                + "uniform samplerExternalOES uTex;\n"
                + "varying vec2 vTC;\n"
                + "void main(){ gl_FragColor = texture2D(uTex, vTC); }";
        return buildLinkedProgram(vs, fs);
    }

    /** 静态单位平面网格(33×25 顶点, 三角形索引), 进程内烘焙一次。 */
    private void buildWarpMesh() {
        int cols = WARP_SEG_X + 1, rows = WARP_SEG_Y + 1;
        mMeshPos = ByteBuffer.allocateDirect(cols * rows * 3 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        for (int j = 0; j < rows; j++) {
            for (int i = 0; i < cols; i++) {
                mMeshPos.put(i / (float) WARP_SEG_X * 2f - 1f);
                mMeshPos.put(j / (float) WARP_SEG_Y * 2f - 1f);
                mMeshPos.put(0f);
            }
        }
        mMeshPos.position(0);
        mMeshIdx = ByteBuffer.allocateDirect(WARP_SEG_X * WARP_SEG_Y * 6 * 2)
                .order(ByteOrder.nativeOrder()).asShortBuffer();
        for (int j = 0; j < WARP_SEG_Y; j++) {
            for (int i = 0; i < WARP_SEG_X; i++) {
                short a = (short) (j * cols + i);
                short b = (short) (a + 1);
                short c = (short) (a + cols);
                short e = (short) (c + 1);
                mMeshIdx.put(a).put(b).put(c).put(b).put(e).put(c);
            }
        }
        mMeshIdx.position(0);
        mMeshIdxCount = WARP_SEG_X * WARP_SEG_Y * 6;
    }

    /* ---- DEV-DISTORT H4: 镜上畸变对照网格(cmd distgrid;诊断态独占画面) ----
     * 每眼上半=未校正原始格(镜下看是弯的), 下半=同模型预扭曲格(校正对了镜下是直的)。
     * 径向模型/中心与渲染路径同参数; 归一化半径取整视口角 √2(诊断固定参考, 与渲染的内容角点
     * 归一不同——全局径向缩放不影响直线度判断, 差异见报告§5)。 */
    private void drawDistGrid(int W, int H) {
        if (!ensureGridRes()) return;
        GLES20.glUseProgram(mProgGrid);
        float k0 = LensWarp.k0(), k1 = LensWarp.k1(), k2 = LensWarp.k2(), k3 = LensWarp.k3();
        float denom = k0 + k1 * 2f + k2 * 4f + k3 * 8f;          // r²=2 (√2²)
        float ws = Math.abs(denom) > 1e-4f ? 1f / denom : 1f;
        GLES20.glUniform4f(mGWK, k0, k1, k2, k3);
        GLES20.glUniform2f(mGWC, LensWarp.cx(), LensWarp.cy());
        GLES20.glUniform1f(mGWS, ws);
        GLES20.glUniform4f(mGColor, 1f, 1f, 1f, 1f);
        mGridBuf.position(0);
        GLES20.glVertexAttribPointer(mGPos, 2, GLES20.GL_FLOAT, false, 0, mGridBuf);
        GLES20.glEnableVertexAttribArray(mGPos);
        GLES20.glLineWidth(2f);
        int hw = Math.max(1, W / 2);
        for (int e = 0; e < 2; e++) {
            GLES20.glViewport(e * hw, 0, hw, H);
            GLES20.glUniform1f(mGYOff, 0.5f);                    // 上半: 原始
            GLES20.glUniform1f(mGFlag, 0f);
            GLES20.glDrawArrays(GLES20.GL_LINES, 0, mGridVertCount);
            GLES20.glUniform1f(mGYOff, -0.5f);                   // 下半: 预扭曲
            GLES20.glUniform1f(mGFlag, 1f);
            GLES20.glDrawArrays(GLES20.GL_LINES, 0, mGridVertCount);
        }
    }

    private boolean ensureGridRes() {
        if (mProgGrid != 0) return mProgGrid > 0;
        String vs = "attribute vec2 aP;\n"
                + "uniform vec4 uWK;\n"
                + "uniform vec2 uWC;\n"
                + "uniform float uWS;\n"
                + "uniform float uYOff;\n"     // +0.5 上半 / -0.5 下半
                + "uniform float uFlag;\n"     // 0=原样 1=预扭曲
                + "void main(){"
                + " vec2 p = vec2(aP.x, aP.y*0.5 + uYOff);"
                + " vec2 dvec = p - uWC;"
                + " float r2 = dot(dvec,dvec);"
                + " float s = (uWK.x + uWK.y*r2 + uWK.z*r2*r2 + uWK.w*r2*r2*r2) * uWS;"
                + " gl_Position = vec4(uWC + dvec*mix(1.0, s, uFlag), 0.0, 1.0); }";
        String fs = "precision mediump float;\n"
                + "uniform vec4 uColor;\n"
                + "void main(){ gl_FragColor = uColor; }";
        int p = buildLinkedProgram(vs, fs);
        if (p == 0) { mProgGrid = -1; return false; }
        mGPos = GLES20.glGetAttribLocation(p, "aP");
        mGWK = GLES20.glGetUniformLocation(p, "uWK");
        mGWC = GLES20.glGetUniformLocation(p, "uWC");
        mGWS = GLES20.glGetUniformLocation(p, "uWS");
        mGColor = GLES20.glGetUniformLocation(p, "uColor");
        mGYOff = GLES20.glGetUniformLocation(p, "uYOff");
        mGFlag = GLES20.glGetUniformLocation(p, "uFlag");
        /* 21×21 格线(0.1 步进): 竖 21 条 + 横 21 条, 每条 2 顶点 */
        mGridBuf = ByteBuffer.allocateDirect(42 * 2 * 2 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        for (int i = 0; i <= 20; i++) {
            float t = i / 10f - 1f;
            mGridBuf.put(t).put(-1f).put(t).put(1f);             // 竖线
            mGridBuf.put(-1f).put(t).put(1f).put(t);             // 横线
        }
        mGridBuf.position(0);
        mGridVertCount = 84;
        if (mGPos < 0 || mGWK < 0 || mGWC < 0 || mGWS < 0 || mGColor < 0
                || mGYOff < 0 || mGFlag < 0) {
            GLES20.glDeleteProgram(p);
            android.util.Log.w(TAG, "DEV-DISTORT 网格资源构建失败");
            mProgGrid = -1;
            return false;
        }
        mProgGrid = p;
        return true;
    }

    /** 两个新着色器共用的编译链接(fail→0, 不抛不崩; 原有 buildProgram/buildProgram3 不动)。 */
    private static int buildLinkedProgram(String vs, String fs) {
        int[] ok = new int[1];
        int v = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER);
        GLES20.glShaderSource(v, vs);
        GLES20.glCompileShader(v);
        int f = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER);
        GLES20.glShaderSource(f, fs);
        GLES20.glCompileShader(f);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        GLES20.glDeleteShader(v);
        GLES20.glDeleteShader(f);
        return ok[0] == GLES20.GL_TRUE ? p : 0;
    }

    private static int buildProgram3() {
        String vs = "attribute vec3 aPos3;\n"
                + "attribute vec2 aUV;\n"
                + "uniform mat4 uMVP;\n"
                + "uniform mat4 uST;\n"
                + "uniform vec4 uCrop;\n"
                + "varying vec2 vTC;\n"
                + "void main(){ gl_Position = uMVP * vec4(aPos3,1.0);"
                + " vTC = (uST * vec4(mix(uCrop.xy, uCrop.zw, aUV),0.0,1.0)).xy; }";
        String fs = "#extension GL_OES_EGL_image_external : require\n"
                + "precision mediump float;\n"
                + "uniform samplerExternalOES uTex;\n"
                + "varying vec2 vTC;\n"
                + "void main(){ gl_FragColor = texture2D(uTex, vTC); }";
        int[] ok = new int[1];
        int v = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER);
        GLES20.glShaderSource(v, vs);
        GLES20.glCompileShader(v);
        int f = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER);
        GLES20.glShaderSource(f, fs);
        GLES20.glCompileShader(f);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        GLES20.glDeleteShader(v);
        GLES20.glDeleteShader(f);
        return p;
    }

    private static void drawViewport(int aPos, int uXform,
            int vx, int vy, int vpw, int vph, int contW, int contH, int rotDeg, boolean fill, float scale) {
        GLES20.glViewport(vx, vy, vpw, vph);
        boolean noRot = (rotDeg % 180 == 0);
        float effW = noRot ? contW : contH;
        float effH = noRot ? contH : contW;
        float s = fill ? Math.max(vpw / effW, vph / effH) : Math.min(vpw / effW, vph / effH);
        float kx = contW * s / vpw * scale;
        float ky = contH * s / vph * scale;
        float[] m = new float[16];
        Matrix.setIdentityM(m, 0);
        Matrix.rotateM(m, 0, rotDeg, 0, 0, 1);
        Matrix.scaleM(m, 0, kx, ky, 1);
        GLES20.glUniformMatrix4fv(uXform, 1, false, m, 0);

        FloatBuffer fb = ByteBuffer.allocateDirect(32)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, fb);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private static int buildProgram() {
        String vs = "attribute vec2 aPos;\n"
                + "uniform mat4 uXform;\n"
                + "uniform mat4 uST;\n"
                + "uniform vec4 uCrop;\n"
                + "varying vec2 vTC;\n"
                + "void main(){ gl_Position = uXform * vec4(aPos,0.0,1.0);"
                + " vTC = (uST * vec4(mix(uCrop.xy, uCrop.zw, aPos*0.5+0.5),0.0,1.0)).xy; }";
        String fs = "#extension GL_OES_EGL_image_external : require\n"
                + "precision mediump float;\n"
                + "uniform samplerExternalOES uTex;\n"
                + "varying vec2 vTC;\n"
                + "void main(){ gl_FragColor = texture2D(uTex, vTC); }";
        int[] ok = new int[1];
        int v = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER);
        GLES20.glShaderSource(v, vs);
        GLES20.glCompileShader(v);
        int f = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER);
        GLES20.glShaderSource(f, fs);
        GLES20.glCompileShader(f);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        GLES20.glDeleteShader(v);
        GLES20.glDeleteShader(f);
        return p;
    }
}
