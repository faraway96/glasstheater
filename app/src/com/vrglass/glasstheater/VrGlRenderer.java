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

    /* ★ 畸变通道专用 FOV：每眼是正方形眼缓冲，必须用原厂正方形视场
     *   （projM[0]==projM[5]==2.272673 反解出 47.5°）。
     *   不能复用 mFovY —— 预览为了"长条视口看全"会把它设成 95°，
     *   正方视口下 95° 会把场景放得过大、巨幕撑满上下。 */
    private volatile float mDistFovY = 47.5f;

    public void setDistFovY(float deg) { mDistFovY = deg; mFrameDirty = true; kick(); }
    public float distFovY() { return mDistFovY; }

    /** 原厂正方视场角（projM[0]==projM[5]==2.272673 -> 2*atan(1/2.272673)）。 */
    public static final float CV10_SQUARE_FOV = 47.5f;
    /* DES-VR01 K1(P3 显示批 B2): 眼镜渲染 FOV_Y 覆盖旋钮, 默认 -1=逐位同旧行为;
     *  55-78 可调, 广播口=VR_FOV(VdDiagReceiver);镜下收敛前不落盘。 */
    /* 原厂单眼视场 47.5°（正方）。设为覆盖值，使自研与眼镜同构。 */
    private static volatile float FOV_Y_OVERRIDE = 47.5f;
    public static void setFovYOverride(float deg) { FOV_Y_OVERRIDE = deg; }
    public static float fovYOverride() { return FOV_Y_OVERRIDE; }
    private float fovY() { return FOV_Y_OVERRIDE > 0f ? FOV_Y_OVERRIDE : (mFovY > 0f ? mFovY : FOV_Y); }
    public void setFovY(float deg) { mFovY = deg; kick(); }

    /* ================================================================
     * ★ 原厂投影语义：**正方形视场，不随视口宽高比修正**
     *
     * 实抓 libvrsdk 的 projM（hvapp32 prepareSwapchain 出参，2026-10-16 首帧日志）：
     *   projM[0] == projM[5] == 2.272673   ← 水平半视场 == 垂直半视场 == 23.75°
     *   projM[10]=-1.0010005  projM[14]=-0.20010005  projM[11]=-1
     *   反解 near=0.1  far=200.0（不是 0.001/2.0 —— 早期报告 §11.1 的"near=0.1 far=200"才对）
     *
     * 原厂**不把 projM[0] 除以视口宽高比**。它这么做是自洽的：眼镜每只眼天生是
     * 1600×1600 正方形面板（3200×1600 SBS 对半分），视口宽高比恒为 1.0，
     * 「正方形视场 + 正方形视口」⇔「perspectiveM(fovY, aspect=1)」。
     *
     * ★ 我们之前用 Matrix.perspectiveM(fovY, vpw/vph, ...)：垂直 47.5° 固定、水平被
     *   视口宽高比"修正"。在手机竖屏预览（1080×2640, aspect=0.409）下水平视场被压到
     *   2·atan(0.409·tan(23.75°))=20.6°，画面横向被放大约 2.4 倍 → 用户报的
     *   「内容过大、距离不对」。在眼镜正方视口下两者恰好等价，所以只是预览暴露出来。
     *
     * 修法：还原原厂语义 —— 用**正方**投影(aspect=1)，再让**视口本身**按正方取。
     * 非正方视口由 drawSceneEye/drawEye3d 里的 letterbox 视口收口，画面不拉伸。
     * ================================================================ */

    /** 原厂投影是否严格正方形（true=与 libvrsdk projM 同构；false=旧行为，按视口宽高比修正） */
    private static volatile boolean SQUARE_FOV = true;
    public static void setSquareFov(boolean on) { SQUARE_FOV = on; }
    public static boolean squareFov() { return SQUARE_FOV; }

    /** 原厂 near / far（实抓 projM 反解，见上）。 */
    private static final float Z_NEAR = 0.1f;
    private static final float Z_FAR = 200.0f;

    /* ★★ overscan（2026-10-18）：畸变通道的**采样余量**，这是"亮带"的真正解药。
     *
     * 原厂实测：眼缓冲 2048×2048 / 面板每眼 1600×1600 = **1.28 倍余量**
     *   （hvapp32 首帧日志 vp=0,0,2048,2048；面板 3200×1600 SBS 对半 = 1600×1600）
     *
     * 为什么必须有：桶形预畸变要把边缘内容**往外推**，采样点必然落到原图边界之外。
     *   原厂有 1.28x 余量 → 界外仍有真实内容 → 画面完整。
     *   我们没有余量（FBO 720² 正好等于屏幕）→ 界外被 CLAMP 钳成边缘像素
     *   → 边缘整片被拉伸 = 用户报的「亮带」。
     *
     * 做法：渲染 FOV 按 overscan 放大，场景画得比最终可见范围更宽；
     *   畸变网格再按原厂映射把它压回 [0,1]，多出来的边被自然裁掉。
     * 注：不能简单放大 fovY —— perspectiveM 的角定义，tan 值与角不是线性关系。 */
    private static volatile float OVERSCAN = 1.28f;
    public static void setOverscan(float k) { OVERSCAN = k < 1f ? 1f : (k > 2f ? 2f : k); }
    public static float overscan() { return OVERSCAN; }

    /**
     * 畸变通道的基准 FOV：<b>原厂正方形视场</b>，不是预览用的 mFovY。
     *
     * <p>依据：实抓 {@code projM[0] == projM[5] == 2.272673}，反解
     * {@code fov = 2*atan(1/2.272673) = 47.5°}。每眼是正方形眼缓冲，
     * 只有用这个角才与镜片的实际视场匹配。
     *
     * <p>预览为了在长条视口里看全场景会调 {@code setFovY(95)}；
     * 正方视口下 95° 会把场景放得过大、巨幕撑满上下 —— 那是"预览画面过大"的来源。
     */
    private float distBaseFovY() {
        return mDistFovY > 0f ? mDistFovY : CV10_SQUARE_FOV;
    }

    /** 按 overscan 放大后的渲染半角 tan（畸变通道走原厂正方 FOV）。 */
    private float renderTanHalf() {
        float base = (CV10_DISTORT_ON == 1) ? distBaseFovY() : fovY();
        return (float) Math.tan(Math.toRadians(base) / 2.0) * OVERSCAN;
    }

    /** 按 overscan 放大后的等效 fovY（度），供 perspectiveM 用。 */
    private float renderFovY() {
        return (float) Math.toDegrees(2.0 * Math.atan(renderTanHalf()));
    }

    /**
     * 按原厂语义建投影。
     *
     * @param vpw 视口宽 @param vph 视口高
     * @return 列主序 16
     */
    private float[] buildProj(int vpw, int vph) {
        float[] proj = new float[16];
        /* 畸变通道在线时按 overscan 放大视场，给预畸变的边界外采样留出真实内容；
         * 非畸变路径逐位不变（OVERSCAN 不参与）。 */
        float fov = (CV10_DISTORT_ON == 1) ? renderFovY() : fovY();
        if (SQUARE_FOV) {
            // 正方视场：水平与垂直半角相同（原厂 projM[0]==projM[5]）
            Matrix.perspectiveM(proj, 0, fov, 1.0f, Z_NEAR, Z_FAR);
        } else {
            float asp = vph > 0 ? vpw / (float) vph : 1.0f;
            Matrix.perspectiveM(proj, 0, fov, asp, Z_NEAR, Z_FAR);
        }
        /* ★ 只有当 overscan 参与时（畸变开），才把矩阵放大到"渲染覆盖范围"；
         * 同时**缩回**最终可见范围 —— 两者合起来：场景画得更大，但显示区域不变。
         * 这里不做缩放，靠采样侧（DistortionPass）压回，见其注释。 */
        return proj;
    }

    /**
     * 把「非正方视口」收成正方（letterbox）：原厂正方形视场只有在正方视口上才不拉伸。
     *
     * <p>原理：NDC 的 x/y 都映射到视口整个矩形。视口非正方时，同一 NDC 单位在 x/y 上
     * 对应的实际米数不同 → 画面被按视口宽高比拉伸。把视口改成内接正方后恢复 1:1。
     *
     * @return {x, y, w, h} —— 已居中收口的视口
     */
    private static int[] squareViewport(int vx, int vy, int vpw, int vph) {
        if (!SQUARE_FOV) return new int[] { vx, vy, vpw, vph };
        int side = Math.min(vpw, vph);
        if (side <= 0) return new int[] { vx, vy, vpw, vph };
        int ox = vx + (vpw - side) / 2;
        int oy = vy + (vph - side) / 2;
        return new int[] { ox, oy, side, side };
    }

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
        float[] proj = buildProj(vpw, vph);          // ★ 原厂正方视场(详见 buildProj 注释)
        int[] vp = squareViewport(vx, vy, vpw, vph); // ★ 非正方视口 letterbox 收口, 不拉伸
        s.drawEye(vp[0], vp[1], vp[2], vp[3], proj, Veye);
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
    /* ★★ 原厂对齐（实抓 libvrsdk 运行参数 + hvapp32 已验证的用法）：
     *   单眼视场 = 47.5° 正方形    ← projM[0] == projM[5] == 2.272673
     *                                atan(1/2.272673) = 23.75° 半角 → 47.5° 全角
     *   银幕距离 = 1.0 m           ← hvapp32 sScreenDist（已验证可用）
     *   near/far   = 0.1 / 200.0   ← projM[10]=-1.0010005、[14]=-0.20010005 联立反解
     *                                （见 buildProj；早期"near=0.001/far=2.0"是一次解错）
     *
     * ★ 注意区分两个"0.2"：
     *   · viewM[14] = -0.2001 是**厂商相机眼位**的 z 偏移，不是银幕距离
     *   · 银幕距离是 sScreenDist=1.0，两者不能混为一谈（曾因此把画面缩成一条缝）
     *   硬约束：dist 必须 < far=200，否则整个银幕被裁掉。
     *
     * ★★ 3.0 的来源（不是猜）：hvapp32 的 DeskScene（原厂链路下用户确认"效果正常"的那一份）
     *   硬编码 mWall z=-3.0，且同场景 mDock z=-2.16 / mLeft z=-2.22 / mHud z=-2.2 —— 几张面板
     *   构成一个深度序列，银幕在它们**后面**约 0.8 m。自研 DeskScene 是它的同源副本，
     *   因此 3.0 是"与已验证基线一致"的值。
     *
     * ★ 曾误取 1.0（把 hvapp32 的 sScreenDist 当成银幕距离）。sScreenDist 是"视频墙取视场
     *   内多大矩形"的**占比**参数(screenHalfSize: halfW=min(fill·tanx·d, ...))，不是场景深度。
     *   取 1.0 后 wallScreenDeg(1.0)=2·atan(1.803/1)=121.97°，而单眼视场只有 47.5° →
     *   银幕占 2.57 倍视场、画面被放大 2.6 倍 = 用户报的「内容过大」；
     *   同时 mWall 跑到 -1.0 却把 mDock/-2.16、mLeft/-2.22 留在原处 → 深度序列错乱 = 「距离不对」。 */
    private static volatile float WALL_Z = 3.0f;
    public static void setWallZ(float z) { WALL_Z = z; }
    public static float wallZ() { return WALL_Z; }

    private volatile float mDist = WALL_Z;     // 巨幕距离(米;初值同源 K2, setScreenParams 仍可覆写)
    private volatile float mScreenDeg =
            com.vrglass.glasstheater.desk.DeskScene.wallScreenDeg(WALL_Z);   // 与 K2 世界尺寸语义配对(3.0 时=62f 逐位同旧)
    private volatile boolean mSbs3d;           // 内容是 SBS 左右半幅（视频源语义）
    /* ★ 2026-10-18 新增：左右眼各渲染一遍（立体渲染语义）。
     *   与 mSbs3d 是两件事：mSbs3d 说的是"素材本身是左右半幅"，
     *   mStereoRender 说的是"要渲两只眼"。3D 桌面的素材不是 SBS，
     *   所以以前借用 mSbs3d 会导致巨幕按半宽取景 → 画面被压成窄条。 */
    private volatile boolean mStereoRender;

    /* ★ 面板物理旋转：SBS-B 面板是**装反的**（每只眼镜片相对水平转了 ±90 度），
     *   所以真实眼镜必须做 ±90 补偿，否则整幅画面躺着。
     *   但无眼镜的手机预览里没有这块物理面板，补了反而会转倒 ——
     *   实测症状：预览里巨幕缩成一根竖条（"5"和"00:06"竖着排）。
     *
     *   true  = 眼镜路径（默认，按物理面板补偿 ±90）
     *   false = 预览路径（不做任何旋转，直接出正向画面） */
    private volatile boolean mPanelRoll = true;

    public void setPanelRoll(boolean on) { mPanelRoll = on; mFrameDirty = true; kick(); }
    public boolean panelRoll() { return mPanelRoll; }

    public void setStereoRender(boolean on) { mStereoRender = on; mFrameDirty = true; kick(); }
    public boolean stereoRender() { return mStereoRender; }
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

            /* CV10 畸变分支: 开时整帧先画进离屏眼缓冲, swap 前用畸变网格上屏。
             * ★★ 2026-10-18 对齐 hvapp32：原厂是**每眼一张正方形 FBO**（实测 vp=0,0,2048,2048），
             *   不是整面板比例。相机投影也是正方 47.5°，两者必须配对，否则一边按面板 aspect
             *   渲染、一边按正方投影采样 → 画面被横向压缩/拉伸。
             *   这里 FBO 也取正方（边长 = min(W,H) 取偶），每眼各渲染一次。 */
            final int eyeSide = eyeSquareSide(W, H);
            final boolean cv10 = CV10_DISTORT_ON == 1 && ensureEyeFbo(eyeSide, eyeSide);
            /* cv10 时每眼各渲染一次（双通道）：左眼写 mEyeFboL，右眼写 mEyeFboR。
             * 下面 branch 里 cv10 && !mSingleEye 会分别绑一次并各画一遍场景。 */

            /* ATW: 开时先绑离屏 FBO, 并快照「渲染时姿态」(整帧画进 FBO, swap 前再重投影上屏) */
            boolean atw = ATW_ON == 1;
            if (atw && ensureAtwRes(W, H)) {
                synchronized (mPoseLock) { System.arraycopy(mQ, 0, mAtwRenderQ, 0, 4); }
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mAtwFbo);
            }

            /* ★ 渲染目标尺寸：cv10 时画进正方形 FBO，否则画进 surface。
             *   下方所有 W/H 使用处都必须换成这个 mRW/mRH，否则视口与 FBO 不匹配
             *   （正方 FBO 却按面板比例划视口 → 每眼被压成竖条 = 亮边根因）。 */
            final int mRW = cv10 ? eyeSide : W;
            final int mRH = cv10 ? eyeSide : H;

            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glUseProgram(prog);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0]);
            GLES20.glUniform1i(uTex, 0);
            GLES20.glUniformMatrix4fv(uST, 1, false, xform, 0);

            GLES20.glUniform4f(uCrop, cx0, cy0, cx1, cy1);
            float midX = cx0 + (cx1 - cx0) * 0.5f;          // SBS 3D:左右半幅分界
            int eyeW = mSbs3d ? Math.max(1, vw2 / 2) : vw2; // 仅"素材是 SBS"时才减半；立体渲染不减半
            /* DEV-DISTORT H4: distgrid=镜上对照网格诊断态(独占画面, 不走任何常规绘制);
             * 关(默认)时本分支短路, 下方路径与旧版逐位一致。 */
            if (LensWarp.grid()) {
                drawDistGrid(mRW, mRH);
            } else if (m3dof) {
                /* SBS 双视口,左右眼同姿(3DoF);roll 对齐面板几何(SBS-B: 左+90/右-90)。
                 * SBS 3D:左眼取左半幅、右眼取右半幅(uCrop 半窗),宽高比按单眼内容算 */
                int rL = mPanelRoll ? (((mode == 1) ? -90 : 90) + rotX) : rotX;
                int rR = mPanelRoll ? (((mode == 1) ? 90 : -90) + rotX) : rotX;
                if (mSingleEye) {
                    /* 预览模式(无眼镜自测):整屏单眼, 无物理旋转 */
                    if (mScene != null) {
                        com.vrglass.glasstheater.desk.DeskScene sc = mScene;
                        sc.setBootRoll(rotX);
                        sc.setHeadPose(snapshotQ());
                        drawSceneEye(sc, snapshotView(), 0, 0, mRW, mRH, 0);   // 镜下实测(2026-10-08): 场景无 roll 才正
                    }
                    drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                            xform, cx0, cy0, cx1, cy1, 0, 0, mRW, mRH, vw2, vh2b, rotX, 0f);
                } else if (cv10 && (mStereoRender || !mSingleEye)) {
                    /* ★ 双通道：每眼各渲染一次进自己的正方 FBO，再各自畸变上屏。
                     *   不能像非畸变路径那样把两只眼画进同一张纹理的左右半幅 ——
                     *   那样每眼只有半宽，过畸变后会被横向压扁（实测症状：画面缩成圆团）。 */
                    float[] V = snapshotView();
                    if (mScene != null) {
                        com.vrglass.glasstheater.desk.DeskScene sc = mScene;
                        sc.setHeadPose(snapshotQ());
                        /* 左眼 */
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mEyeFboL);
                        GLES20.glViewport(0, 0, mRW, mRH);
                        GLES20.glClearColor(0f, 0f, 0f, 1f);
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                        /* ★ 每眼是独立的正方 FBO，不做 SBS-B 面板的 ±90 物理旋转补偿。
                         *   套用 rL/rR 会把 16:9 内容转成 9:16 —— 实测症状就是
                         *   巨幕缩成一根竖条（"5"和"00:06"竖着排）。 */
                        sc.setBootRoll(rL);
                        drawSceneEye(sc, V, 0, 0, mRW, mRH, rL);
                        drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                                xform, cx0, cy0, midX, cy1, 0, 0, mRW, mRH, eyeW, vh2b, rL, 0f);
                        /* 右眼 */
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mEyeFboR);
                        GLES20.glViewport(0, 0, mRW, mRH);
                        GLES20.glClearColor(0f, 0f, 0f, 1f);
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                        sc.setBootRoll(rR);
                        drawSceneEye(sc, V, 0, 0, mRW, mRH, rR);
                        drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                                xform, midX, cy0, cx1, cy1, 0, 0, mRW, mRH, eyeW, vh2b, rR, 0f);
                    } else {
                        /* 纯视频、无场景：两眼各画一遍面板 */
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mEyeFboL);
                        GLES20.glViewport(0, 0, mRW, mRH);
                        GLES20.glClearColor(0f, 0f, 0f, 1f);
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                        drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                                xform, cx0, cy0, midX, cy1, 0, 0, mRW, mRH, eyeW, vh2b, rL, 0f);
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mEyeFboR);
                        GLES20.glViewport(0, 0, mRW, mRH);
                        GLES20.glClearColor(0f, 0f, 0f, 1f);
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                        drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                                xform, midX, cy0, cx1, cy1, 0, 0, mRW, mRH, eyeW, vh2b, rR, 0f);
                    }
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                } else {
                if (mScene != null) {
                    com.vrglass.glasstheater.desk.DeskScene sc = mScene;
                    sc.setBootRoll(rL);
                    sc.setHeadPose(snapshotQ());
                    float[] V = snapshotView();
                    drawSceneEye(sc, V, 0, 0, mRW / 2, mRH, rL);     // 场景与 boot/视频墙同规则: 每眼 rL/rR(boot 实测正立佐证)
                    sc.setBootRoll(rR);
                    drawSceneEye(sc, V, mRW / 2, 0, mRW / 2, mRH, rR);
                }
                if (mSbs3d) {
                    final float ipdHalf = IPD_M * 0.5f;
                    drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                            xform, cx0, cy0, midX, cy1, 0, 0, mRW / 2, mRH, eyeW, vh2b, rL, ipdHalf);
                    drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                            xform, midX, cy0, cx1, cy1, mRW / 2, 0, mRW / 2, mRH, eyeW, vh2b, rR, -ipdHalf);
                } else {
                    final float ipdHalf = IPD_M * 0.5f;
                    drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                            xform, cx0, cy0, cx1, cy1, 0, 0, mRW / 2, mRH, vw2, vh2b, rL, ipdHalf);
                    drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                            xform, cx0, cy0, cx1, cy1, mRW / 2, 0, mRW / 2, mRH, vw2, vh2b, rR, -ipdHalf);
                }
                }
            } else if (mode == 0) {
                drawViewport(aPos, uXform, 0, 0, mRW, mRH, vw2, vh2b, rotX, mFill, mScale);
            } else {
                int rL = mPanelRoll ? (((mode == 1) ? -90 : 90) + rotX) : rotX;
                int rR = mPanelRoll ? (((mode == 1) ? 90 : -90) + rotX) : rotX;
                if (mSbs3d) {
                    GLES20.glUniform4f(uCrop, cx0, cy0, midX, cy1);
                    drawViewport(aPos, uXform, 0, 0, mRW / 2, mRH, eyeW, vh2b, rL, mFill, mScale);
                    GLES20.glUniform4f(uCrop, midX, cy0, cx1, cy1);
                    drawViewport(aPos, uXform, mRW / 2, 0, mRW / 2, mRH, eyeW, vh2b, rR, mFill, mScale);
                } else {
                    drawViewport(aPos, uXform, 0, 0, mRW / 2, mRH, vw2, vh2b, rL, mFill, mScale);
                    drawViewport(aPos, uXform, mRW / 2, 0, mRW / 2, mRH, vw2, vh2b, rR, mFill, mScale);
                }
            }
            /* CV10 畸变分支: 解绑 FBO, 用 32×32 畸变网格把眼缓冲上屏(原厂 getUV 复刻)
             *
             * ★ 双通道：每眼各有一张正方眼缓冲，各自畸变一次、各占屏幕左右半幅。
             *   这与原厂一致（原厂 2048x2048 每眼、面板 SBS 对半），
             *   而不是把两只眼塞进一张纹理再整体畸变 —— 那样每眼只有半宽，会被横向压扁。 */
            if (cv10) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                if (mSingleEye) {
                    mDistPass.setEyeRight(false);
                    mDistPass.setSbsTarget(false);
                    mDistPass.setViewport(0, 0, W, H);
                    drawCv10Distort(W, H);
                } else {
                    /* ★ 每眼占屏幕半幅的**内接正方**：眼缓冲是正方形，若把它铺满
                     *   374x720 这种竖长半幅，圆形视野会被拉成竖椭圆（实测症状）。
                     *   取半幅的边长作为正方边长并垂直居中，圆才还是圆。 */
                    int halfW = W / 2;
                    int side = Math.min(halfW, H);
                    int oy = (H - side) / 2;
                    /* 左眼 → 屏幕左半 */
                    mDistPass.setEyeRight(false);
                    mDistPass.setSbsTarget(false);
                    mDistPass.setViewport((halfW - side) / 2, oy, side, side);
                    drawCv10Distort(side, side, mEyeTexL);
                    /* 右眼 → 屏幕右半 */
                    mDistPass.setEyeRight(true);
                    mDistPass.setSbsTarget(false);
                    mDistPass.setViewport(halfW + (halfW - side) / 2, oy, side, side);
                    drawCv10Distort(side, side, mEyeTexR);
                }
            }

            /* ATW: swap 前解绑 FBO, 用「最新姿态」相对「渲染时姿态」的差旋转重投影上屏 */
            if (atw && mAtwFbo != 0) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                drawAtwPass(W, H);
            }

            /* 畸变标定网格: 叠加在最终画面之上(眼镜屏全幅, 不动场景) */
            {
                int gm = CV10_GRID;
                if (gm != 0) {
                    if (gm == 2 && cv10) {
                        // 经畸变: 先在离屏 FBO 里画原始网格, 再走同一条畸变上屏 → 可看畸变对网格的作用
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mEyeFboL);
                        drawGrid(eyeSide, eyeSide);
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                        drawCv10Distort(W, H);
                    } else {
                        drawGrid(W, H);
                    }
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
        /* ATW 资源随 context 销毁 */
        if (mProgAtw > 0) GLES20.glDeleteProgram(mProgAtw);
        if (mAtwFbo != 0) GLES20.glDeleteFramebuffers(1, new int[]{mAtwFbo}, 0);
        if (mAtwTex != 0) GLES20.glDeleteTextures(1, new int[]{mAtwTex}, 0);
        mProgAtw = 0; mAtwFbo = 0; mAtwTex = 0;
        /* CV10 畸变分支资源 */
        if (mDistPass != null) mDistPass.release();
        if (mEyeFboL != 0) GLES20.glDeleteFramebuffers(2, new int[]{mEyeFboL, mEyeFboR}, 0);
        if (mEyeTexL != 0) GLES20.glDeleteTextures(2, new int[]{mEyeTexL, mEyeTexR}, 0);
        mEyeFboL = mEyeFboR = 0; mEyeTexL = mEyeTexR = 0; mDistBuiltAspect = -1f;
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
            int vx, int vy, int vpw, int vph, int contW, int contH, int rollImg, float eyeX) {
        /* DEV-DISTORT H2: 畸变预校正开且 3D 场景在线 → 换 warp mesh 路径(华为同款思路);
         * off(默认)或纯视频路径(mScene==null)走下方原代码, 与旧版逐位一致。
         * warp 只动「采哪里的纹」, MVP/roll/FOV/轴系与原路径同一公式(H3 镜像), 投影零改动。 */
        if (mScene != null && LensWarp.enabled() && ensureWarpRes()) {
            drawEye3dWarp(xform, cx0, cy0, cx1, cy1, vx, vy, vpw, vph, contW, contH, rollImg, eyeX);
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
        /* 畸变通道：巨幕按"被原厂 47.5 正方视场包住"定尺寸。
         *   实测 mScreenDeg=62、d=3 -> halfW=1.8026m，而 47.5 视场在 3m 处
         *   只看到 1.3200m 半宽 —— 巨幕超出视野 37%，这就是"画面过大、撑满上下"。
         *   非畸变路径逐位不变。 */
        if (CV10_DISTORT_ON == 1) {
            float visHalf = d * (float) Math.tan(Math.toRadians(distBaseFovY()) / 2.0) / OVERSCAN;
            if (halfW > visHalf) {
                float kk = visHalf / halfW;
                halfW = visHalf;
                halfH *= kk;
            }
        }

        float[] V = rotMatFromQuat(new float[]{-G[0], -G[1], -G[2], G[3]});  // R(G)ᵀ
        float[] proj = buildProj(vpw, vph);          // ★ 原厂正方视场(详见 buildProj 注释)
        float[] Rcam = new float[16];
        Matrix.setIdentityM(Rcam, 0);
        /* IPD 立体视差(docs/眼镜硬件既定事实-可移植参数.md §一.3): 相机沿 X 平移 eyeX。
         *   eyeX=0(默认)时 translateM 是单位平移, 逐位同旧行为(零回归)。 */
        Matrix.translateM(Rcam, 0, eyeX, 0f, 0f);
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

        int[] vpSq = squareViewport(vx, vy, vpw, vph);     // ★ 与场景同一收口, 两者不许错位
        GLES20.glViewport(vpSq[0], vpSq[1], vpSq[2], vpSq[3]);
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, mQuadPos);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aUV, 2, GLES20.GL_FLOAT, false, 0, mQuadUV);
        GLES20.glEnableVertexAttribArray(aUV);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private static final float[] AX_A = qFromAxisAngle(1, 0, 0, -90);  // ẑ上→+Y
    private static final float[] AX_B = qFromAxisAngle(1, 0, 0, 90);   // 体轴约定 fwd=+Y,up=+Z
    /* 原厂单眼视场 47.5°（实抓 projM[0]=projM[5]=2.272673 → atan(1/2.272673)=23.75° 半角） */
    private static final float FOV_Y = 47.5f;

    /* ---- 眼镜硬件既定事实(docs/眼镜硬件既定事实-可移植参数.md §一.3):
     *   瞳距 IPD = ±0.0315m(双眼 63mm)。加 IPD 立体视差 = 左右眼相机各平移 ±IPD/2。
     *   默认 0 = 关闭(逐位同旧行为); >0 时左眼 +IPD/2、右眼 -IPD/2。
     *   静态宿主旋钮(与 FOV_Y_OVERRIDE/WALL_Z 同模式, 已有先例)。 ---- */
    private static volatile float IPD_M = 0f;
    /** 设瞳距(米, 0=关, 出厂真值 0.063)。广播口见 VdDiagReceiver。 */
    public static void setIpd(float m) { IPD_M = m < 0f ? 0f : m; }
    public static float ipd() { return IPD_M; }

    /* ================================================================
     * CV10 原厂畸变分支(docs/12_原厂畸变移植分支.md)
     * 与旧的 LensWarp 完全独立: 作用于**整面板**(3200×1600), 算法来自原厂 getUV 的复刻。
     * 形态: 场景先渲染到离屏眼缓冲(FBO, 面板比例) → 32×32 畸变网格上屏。
     * 默认 0 = 关(逐位同旧); 1 = 开。
     * ================================================================ */
    private static volatile int CV10_DISTORT_ON = 0;
    public static void setCv10Distort(int on) { CV10_DISTORT_ON = on == 0 ? 0 : 1; }
    public static int cv10Distort() { return CV10_DISTORT_ON; }
    /** 畸变强度 0..1.5(镜下 A/B 扫参; 1=全量原厂)。 */
    private static volatile float CV10_STRENGTH = 1f;
    public static void setCv10Strength(float s) { CV10_STRENGTH = s; }
    public static float cv10Strength() { return CV10_STRENGTH; }

    /* ---- 畸变标定网格: 0=关 1=原始(不畸变) 2=经畸变网格(与原厂同路) ---- */
    private static volatile int CV10_GRID = 0;
    public static void setCv10Grid(int m) { CV10_GRID = (m < 0 || m > 2) ? 0 : m; }
    public static int cv10Grid() { return CV10_GRID; }
    private int mGridProg, mGridPos, mGridColor;
    private FloatBuffer mGridVerts;

    private com.vrglass.glasstheater.distort.DistortionPass mDistPass;
    /* 双通道：左右眼各一张正方眼缓冲（对齐原厂 2048²/眼） */
    private int mEyeFboL, mEyeFboR, mEyeTexL, mEyeTexR, mEyeW, mEyeH;
    private float mDistBuiltAspect = -1f;
    private float mDistBuiltStrength = -1f;

    /* ---- ATW(异步时间扭曲)应用侧等效复刻(原厂 libvrsdk.so GLSL 明文逆向, docs/眼镜硬件既定事实-可移植参数.md 无此项, 见逆向):
     *   原厂数学: proj = mix(uMovMatrix*tex, uMovMatrix2*tex, aGridPosition.x) —— 顶点级双姿态重投影。
     *   我们等效: 渲染到 FBO → swap 前用「最新姿态」相对「渲染时姿态」的差旋转重投影 FBO → 上屏。
     *   默认 0 = 关(直接上屏, 逐位同旧); 1 = 开(两段式: FBO → ATW warp → 上屏)。 ---- */
    private static volatile int ATW_ON = 0;
    public static void setAtw(int on) { ATW_ON = on == 0 ? 0 : 1; }
    public static int atw() { return ATW_ON; }

    private final FloatBuffer mQuadPos = ByteBuffer.allocateDirect(12 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final FloatBuffer mQuadUV = ByteBuffer.allocateDirect(8 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();

    /* ---- ATW 资源: 离屏 FBO + 纹理(渲染目标), 全屏 warp quad, 双姿态快照 ---- */
    private int mAtwFbo, mAtwTex;          // 0=未建
    private int mProgAtw;                  // 0=未建
    private int mAAtwPos, mAUAtw, mAUAtwTex, mAUAtwM1, mAUAtwM2;
    private FloatBuffer mAtwQuad;          // 全屏 quad 顶点(NDC)
    private final float[] mAtwRenderQ = new float[4];   // 渲染时姿态(渲染 FBO 前快照)
    private final float[] mAtwLatestQ = new float[4];   // 上屏时最新姿态(swap 前快照)
    private final float[] mAtwDeltaQ = new float[4];    // delta = conj(render) * latest

    /* ---- DEV-DISTORT H1: 镜片畸变预校正 GL 资源(懒建, 首次 diston 才编译/烘焙; off=全 null 零开销) ----
     * 网格静态烘焙一次(33×25 段, EXP-04 §3-A 建议 32×24 足够), 每帧只更新 4 个 uniform,
     * 零逐帧堆分配(位姿/MVP 全部走预分配 scratch)。draw call 与 quad 路径 1:1(每眼仍 1 次)。 */
    private int mProgWarp;                 // 0=未建
    private int mWPos, mWMVP, mWST, mWCrop, mWTex, mWQuad, mWNdc, mWK, mWC, mWS, mWD, mWDOn;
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
            int vx, int vy, int vpw, int vph, int contW, int contH, int rollImg, float eyeX) {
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

        /* ★ 与主路径同源的正方视场投影(见 buildProj 注释); 下面 nX/nY 的推导依赖
         *   「NDC x/y 都按 fovY 的半角 tan 归一」, 正方视场下该项对两轴一致。 */
        System.arraycopy(buildProj(vpw, vph), 0, mSProj, 0, 16);
        Matrix.setIdentityM(mSRcam, 0);
        /* IPD 立体视差(与 drawEye3d 同源): eyeX=0 时为单位平移, 逐位同旧。 */
        Matrix.translateM(mSRcam, 0, eyeX, 0f, 0f);
        Matrix.rotateM(mSRcam, 0, rollImg, 0, 0, 1);
        Matrix.multiplyMM(mSVeye, 0, mSRcam, 0, mSV, 0);
        Matrix.multiplyMM(mSmvp, 0, mSProj, 0, mSVeye, 0);
        GLES20.glUniformMatrix4fv(mWMVP, 1, false, mSmvp, 0);

        /* 巨幕角点在该眼视口 NDC 的半径(与 d 无关: 分子分母同含 d;随 scale/aspect/FOV 变) */
        float t = (float) Math.tan(Math.toRadians(fovY()) / 2f);
        float tanH = (float) Math.tan(Math.toRadians(mScreenDeg) / 2f) * scale;
        /* 正方视场: NDC 两轴同一尺度 → nX/nY 都只除以 t */
        float aspX = SQUARE_FOV ? 1.0f : (vpw / (float) vph);
        float nX = tanH / (t * aspX);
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
        /* 色散(docs/眼镜硬件既定事实-可移植参数.md §四): 默认关 → uWDOn=0, 单通道同旧 */
        GLES20.glUniform4f(mWD, LensWarp.d0(), LensWarp.d1(), LensWarp.d2(), LensWarp.d3());
        GLES20.glUniform1f(mWDOn, LensWarp.dispersion() ? 1f : 0f);

        int[] vpW = squareViewport(vx, vy, vpw, vph);      // ★ 与主路径同一收口
        GLES20.glViewport(vpW[0], vpW[1], vpW[2], vpW[3]);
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
        mWD = GLES20.glGetUniformLocation(p, "uWD");
        mWDOn = GLES20.glGetUniformLocation(p, "uWDOn");
        buildWarpMesh();
        if (mWPos < 0 || mWMVP < 0 || mWST < 0 || mWCrop < 0 || mWTex < 0
                || mWQuad < 0 || mWNdc < 0 || mWK < 0 || mWC < 0 || mWS < 0
                || mWD < 0 || mWDOn < 0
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

    /* ================================================================
     * ATW(异步时间扭曲)应用侧等效复刻 —— 原厂 libvrsdk.so GLSL 明文逆向
     * 原厂顶点着色器(两套: 单通道 + R/G/B 色散通道)核心:
     *   vec3 left  = vec3(uMovMatrix  * vec4(aTexCoordG, -1, 1));
     *   vec3 right = vec3(uMovMatrix2 * vec4(aTexCoordG, -1, 1));
     *   vec3 proj  = mix(left, right, aGridPosition.x);
     *   float projIZ = 1.0 / max(proj.z, 0.00001);
     *   oTexCoord = vec2(proj.x * projIZ, proj.y * projIZ);
     * 即: 两个「投影逆矩阵」(渲染时旧姿态 / 上屏时新姿态)按网格顶点位置混合,
     * 把屏幕坐标反投影到纹理坐标 → 整帧被重投影到新视角。
     * 我们等效: 渲染到 FBO 后, 用 delta=conj(renderQ)*latestQ 构造旋转矩阵,
     * 在 swap 前做一次全屏重投影, 补偿「渲染开始→光子到达」这 ~1 帧的头动。
     * ================================================================ */

    /* ================================================================
     * CV10 原厂畸变分支 —— 离屏眼缓冲 + 畸变上屏
     * ================================================================ */

    /**
     * 每眼正方缓冲的边长（对齐原厂 2048×2048/眼）。
     *
     * <p>原厂实测（hvapp32 首帧日志 {@code vp=0,0,2048,2048}）：厂商 prepareSwapchain 直接把
     * GL viewport 设成每眼正方形，相机投影 projM[0]==projM[5] 也是正方形 —— 二者配对，
     * 所以画面在任何面板比例下都不被拉伸。我们此前用整面板比例(2640×1080)建 FBO，
     * 却用正方投影渲染，导致 FBO 内的像素被横向摊开 → 采样回面板时压缩 → 亮边/拉伸。
     *
     * <p>取 {@code min(W,H)} 并按 4 对齐（GPU 对未对齐尺寸可能降速），上限 2048 与原厂一致。
     */
    private static int eyeSquareSide(int W, int H) {
        int s = Math.min(W, H);
        if (s > 2048) s = 2048;
        s &= ~3;                    // 4 对齐
        return s <= 0 ? 256 : s;
    }

    /** 懒建眼缓冲(正方形, RGBA8888) + 畸变 pass; 尺寸不变则复用。仅 GL 线程。 */
    private boolean ensureEyeFbo(int w, int h) {
        if (w <= 0 || h <= 0) return false;
        if (mEyeFboL != 0 && mEyeW == w && mEyeH == h) {
            syncDistParams(w / (float) h);
            return true;
        }
        if (mEyeFboL != 0) {
            GLES20.glDeleteFramebuffers(2, new int[]{mEyeFboL, mEyeFboR}, 0);
            GLES20.glDeleteTextures(2, new int[]{mEyeTexL, mEyeTexR}, 0);
            mEyeFboL = mEyeFboR = 0;
            mEyeTexL = mEyeTexR = 0;
        }
        int[] t = new int[2];
        GLES20.glGenTextures(2, t, 0);
        mEyeTexL = t[0];
        mEyeTexR = t[1];
        for (int tex : t) {
            setupEyeTexture(tex, w, h);
        }
        int[] fb = new int[2];
        GLES20.glGenFramebuffers(2, fb, 0);
        mEyeFboL = fb[0];
        mEyeFboR = fb[1];
        for (int i = 0; i < 2; i++) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb[i]);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, t[i], 0);
            int st = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
            if (st != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                android.util.Log.w(TAG, "CV10 眼缓冲 FBO[" + i + "] 不完整 0x" + Integer.toHexString(st));
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                GLES20.glDeleteFramebuffers(2, fb, 0);
                GLES20.glDeleteTextures(2, t, 0);
                mEyeFboL = mEyeFboR = 0;
                mEyeTexL = mEyeTexR = 0;
                return false;
            }
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        mEyeW = w; mEyeH = h;
        if (mDistPass == null) mDistPass = new com.vrglass.glasstheater.distort.DistortionPass();
        mDistBuiltAspect = -1f;
        syncDistParams(w / (float) h);
        android.util.Log.i(TAG, "CV10 双通道眼缓冲就绪 " + w + "x" + h + " (L/R 各一张)");
        return true;
    }

    /** 建一张眼纹理（CLAMP + 线性过滤 + RGBA8888）。 */
    private void setupEyeTexture(int tex, int w, int h) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        /* ★ 2026-10-18 复盘：REPEAT 实测是错误的 —— 顶部出现一块"从底部滚上来"的画面，
         * 正是 v 越界后被环绕取到对边的典型现象。改回 CLAMP_TO_EDGE。
         *
         * 根因不在环绕模式，而在**喂给 uMovMatrix 的输入**：
         * 实测 aTexCoord = -3.4（.shots/grab_vbo2.bin attrib1 off=0x10），但
         * 只有当输入是 [-1,1] 时，该矩阵才把 (-1,-1)->(0.04,0.08)、(+1,+1)->(1.05,1.10)，
         * 恰好铺满 [0,1]。喂 -3.4 会得到 -0.78（越界）→ 越界部分被 CLAMP 拉成亮带。
         * 所以正确做法是：UV 必须落在 [0,1]，不能靠环绕去"包住"越界。 */
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
    }

    /** 参数(宽高比/强度)变化时重烘焙网格。 */
    private void syncDistParams(float aspect) {
        if (mDistPass == null) return;
        float s = CV10_STRENGTH;
        if (Math.abs(aspect - mDistBuiltAspect) < 1e-6f && Math.abs(s - mDistBuiltStrength) < 1e-6f) return;
        mDistPass.setStrength(s);
        if (!mDistPass.ready()) mDistPass.build(aspect);
        else mDistPass.rebake(aspect);
        mDistBuiltAspect = aspect;
        mDistBuiltStrength = s;
    }

    private void drawCv10Distort(int W, int H) {
        drawCv10Distort(W, H, mEyeTexL);
    }

    /** 指定眼纹理上屏（双通道时左右眼各调一次）。 */
    private void drawCv10Distort(int W, int H, int tex) {
        if (mDistPass == null || !mDistPass.ready() || tex == 0) return;
        if (mDistPass.consumeRebake()) {
            mDistPass.setStrength(cv10Strength());
            mDistPass.rebake(W / (float) H);
        }
        mDistPass.draw(tex, W, H);
    }

    /**
     * 畸变标定网格(GL 线程)。画等间距方格 + 中心十字 + 每 1/4 处加粗线。
     *
     * <p>用途(静态即可判定): 镜片若是桶形, 方格在镜内会呈"中间密、边缘疏"或整体外鼓;
     * 若格子是**直的且等间距**, 说明该方向无畸变或畸变被抵消。头转动再对比一次:
     * 格子随画面整体平移 = 正常; 格子被"扯开/拖影" = 姿态与渲染不同步(另一类问题)。
     */
    private void drawGrid(int W, int H) {
        if (mGridProg == 0) {
            mGridProg = buildGridProgram();
            if (mGridProg == 0) return;
            mGridPos = GLES20.glGetAttribLocation(mGridProg, "aPos");
            mGridColor = GLES20.glGetUniformLocation(mGridProg, "uColor");
            // 16×16 格 + 分隔线, 顶点用 NDC 直线
            mGridVerts = ByteBuffer.allocateDirect((17 * 2 + 17 * 2) * 2 * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            for (int i = 0; i <= 16; i++) {
                float t = i / 8f - 1f;
                mGridVerts.put(t).put(-1f).put(t).put(1f);   // 竖线
                mGridVerts.put(-1f).put(t).put(1f).put(t);   // 横线
            }
            mGridVerts.position(0);
        }
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glDisable(GLES20.GL_CULL_FACE);
        GLES20.glUseProgram(mGridProg);
        GLES20.glViewport(0, 0, W, H);
        GLES20.glLineWidth(2f);
        GLES20.glUniform4f(mGridColor, 1f, 1f, 1f, 1f);
        mGridVerts.position(0);
        GLES20.glVertexAttribPointer(mGridPos, 2, GLES20.GL_FLOAT, false, 0, mGridVerts);
        GLES20.glEnableVertexAttribArray(mGridPos);
        GLES20.glDrawArrays(GLES20.GL_LINES, 0, 17 * 2 * 2);
    }

    private static int buildGridProgram() {
        String vs = "attribute vec2 aPos;\n"
                + "uniform vec4 uColor;\n"
                + "varying vec4 vC;\n"
                + "void main(){ gl_Position = vec4(aPos, 0.0, 1.0); vC = uColor; }";
        String fs = "precision mediump float;\n"
                + "varying vec4 vC;\n"
                + "void main(){ gl_FragColor = vC; }";
        int[] ok = new int[1];
        int v = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER);
        GLES20.glShaderSource(v, vs); GLES20.glCompileShader(v);
        GLES20.glGetShaderiv(v, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] != GLES20.GL_TRUE) { GLES20.glDeleteShader(v); return 0; }
        int fsh = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER);
        GLES20.glShaderSource(fsh, fs); GLES20.glCompileShader(fsh);
        GLES20.glGetShaderiv(fsh, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] != GLES20.GL_TRUE) { GLES20.glDeleteShader(v); GLES20.glDeleteShader(fsh); return 0; }
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v); GLES20.glAttachShader(p, fsh);
        GLES20.glLinkProgram(p);
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        GLES20.glDeleteShader(v); GLES20.glDeleteShader(fsh);
        if (ok[0] != GLES20.GL_TRUE) { GLES20.glDeleteProgram(p); return 0; }
        return p;
    }

    /** 懒建 ATW FBO + 全屏 quad(仅 GL 线程;失败置 -1 回落直上屏)。 */
    private boolean ensureAtwRes(int w, int h) {
        if (mProgAtw != 0) {
            if (mAtwFbo != 0) return mProgAtw > 0;
            mProgAtw = 0;   // FBO 丢了(尺寸变了会重建), 程序保留重挂
        }
        // 全屏 quad(NDC 两个三角形)
        if (mAtwQuad == null) {
            mAtwQuad = ByteBuffer.allocateDirect(4 * 2 * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            mAtwQuad.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
        }
        // 离屏纹理 + FBO
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        mAtwTex = t[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mAtwTex);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        int[] f = new int[1];
        GLES20.glGenFramebuffers(1, f, 0);
        mAtwFbo = f[0];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mAtwFbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, mAtwTex, 0);
        int st = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        if (st != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            android.util.Log.w(TAG, "ATW FBO 不完整 0x" + Integer.toHexString(st) + ", 回落直上屏");
            GLES20.glDeleteFramebuffers(1, f, 0);
            GLES20.glDeleteTextures(1, t, 0);
            mAtwFbo = 0; mAtwTex = 0;
            return false;
        }
        // ATW warp 程序
        if (mProgAtw == 0) {
            int p = buildAtwProgram();
            if (p == 0) { mProgAtw = -1; return false; }
            mProgAtw = p;
            mAAtwPos = GLES20.glGetAttribLocation(p, "aPos");
            mAUAtwTex = GLES20.glGetUniformLocation(p, "uTex");
            mAUAtwM1 = GLES20.glGetUniformLocation(p, "uRot");   // 复用 mAUAtwM1 存 uRot; mAUAtwM2 弃用
        }
        android.util.Log.i(TAG, "ATW FBO " + w + "x" + h + " 就绪");
        return true;
    }

    /** ATW 全屏重投影着色器: 对采样 UV 应用 delta 旋转, 把 FBO(旧姿态)画面重投影到新姿态视角。
     *  简化自原厂 mix 双矩阵数学: uRot = delta 旋转矩阵(3x3, 作用在 [-1,1] NDC 上),
     *  采样 UV = 0.5 + 0.5 * (uRot * ndc).xy(仅 x/y, 忽略 z 透视, 3DoF 下够用)。 */
    private static int buildAtwProgram() {
        String vs = "attribute vec2 aPos;\n"
                + "uniform mat3 uRot;\n"
                + "varying vec2 vTC;\n"
                + "void main(){"
                + " gl_Position = vec4(aPos, 0.0, 1.0);"
                + " vec3 ndc = vec3(aPos, 1.0);"
                + " vec3 r = uRot * ndc;"
                + " vTC = vec2(r.x, r.y) * 0.5 + 0.5; }";
        String fs = "precision mediump float;\n"
                + "uniform sampler2D uTex;\n"
                + "varying vec2 vTC;\n"
                + "void main(){"
                + " if (vTC.x < 0.0 || vTC.x > 1.0 || vTC.y < 0.0 || vTC.y > 1.0)"
                + "   gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);"
                + " else gl_FragColor = texture2D(uTex, vTC); }";
        return buildLinkedProgram(vs, fs);
    }

    /** ATW swap 前重投影: 用最新姿态相对渲染时姿态的差旋转, 把 FBO 纹理重投影到屏幕。
     *  数学与原厂一致(投影逆矩阵混合), 简化: uMov1=渲染视角(单位, FBO 即此视角), uMov2=delta 旋转。 */
    private void drawAtwPass(int W, int H) {
        if (mProgAtw <= 0 || mAtwTex == 0) return;
        synchronized (mPoseLock) { System.arraycopy(mQ, 0, mAtwLatestQ, 0, 4); }
        /* delta = conj(render) * latest —— 渲染后头又转了多少 */
        float rx = mAtwRenderQ[0], ry = mAtwRenderQ[1], rz = mAtwRenderQ[2], rw = mAtwRenderQ[3];
        float lx = mAtwLatestQ[0], ly = mAtwLatestQ[1], lz = mAtwLatestQ[2], lw = mAtwLatestQ[3];
        mAtwDeltaQ[0] = rw * lx - rx * lw - ry * lz + rz * ly;
        mAtwDeltaQ[1] = rw * ly + rx * lz - ry * lw - rz * lx;
        mAtwDeltaQ[2] = rw * lz - rx * ly + ry * lx - rz * lw;
        mAtwDeltaQ[3] = rw * lw + rx * lx + ry * ly + rz * lz;
        float n = (float) Math.sqrt(mAtwDeltaQ[0] * mAtwDeltaQ[0] + mAtwDeltaQ[1] * mAtwDeltaQ[1]
                + mAtwDeltaQ[2] * mAtwDeltaQ[2] + mAtwDeltaQ[3] * mAtwDeltaQ[3]);
        /* 静止(delta≈0)也必须把 FBO 原样上屏(等价直上屏), 不能 return —— 否则黑屏 */
        if (n < 1e-6f) {
            mAtwDeltaQ[0] = 0f; mAtwDeltaQ[1] = 0f; mAtwDeltaQ[2] = 0f; mAtwDeltaQ[3] = 1f;
        } else {
            mAtwDeltaQ[0] /= n; mAtwDeltaQ[1] /= n; mAtwDeltaQ[2] /= n; mAtwDeltaQ[3] /= n;
        }

        /* delta 旋转 → 3x3 矩阵(列主序), 取共轭 = 反向补偿头动, 作用在 NDC [-1,1] */
        float[] m2 = new float[16];
        rotMatFromQuat(new float[]{mAtwDeltaQ[0], mAtwDeltaQ[1], mAtwDeltaQ[2], -mAtwDeltaQ[3]}, m2);
        float[] rot3 = {m2[0], m2[1], m2[2], m2[4], m2[5], m2[6], m2[8], m2[9], m2[10]};

        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glDisable(GLES20.GL_CULL_FACE);
        GLES20.glUseProgram(mProgAtw);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mAtwTex);
        GLES20.glUniform1i(mAUAtwTex, 0);
        GLES20.glUniformMatrix3fv(mAUAtwM1, 1, false, rot3, 0);
        GLES20.glViewport(0, 0, W, H);
        mAtwQuad.position(0);
        GLES20.glVertexAttribPointer(mAAtwPos, 2, GLES20.GL_FLOAT, false, 0, mAtwQuad);
        GLES20.glEnableVertexAttribArray(mAAtwPos);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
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
                + "uniform vec4 uWD;\n"        // 色散 d0..d3 (R/B 在 G 两侧的增量)
                + "uniform float uWDOn;\n"     // 色散开关 0/1
                + "varying vec2 vTCr;\n"
                + "varying vec2 vTCg;\n"
                + "varying vec2 vTCb;\n"
                + "void main(){"
                + " gl_Position = uMVP * vec4(aPos3.x*uQuad.x, aPos3.y*uQuad.y, uQuad.z, 1.0);"
                + " vec2 dvec = aPos3.xy*uNdc - uWC;"
                + " float r2 = dot(dvec,dvec);"
                + " float sg = (uWK.x + uWK.y*r2 + uWK.z*r2*r2 + uWK.w*r2*r2*r2) * uWS;"
                + " float sd = uWDOn * (uWD.x + uWD.y*r2 + uWD.z*r2*r2 + uWD.w*r2*r2*r2);"
                + " vec2 uvG = 0.5 + 0.5*(uWC + dvec*sg)/uNdc;"
                + " vec2 uvR = 0.5 + 0.5*(uWC + dvec*(sg+sd))/uNdc;"
                + " vec2 uvB = 0.5 + 0.5*(uWC + dvec*(sg-sd))/uNdc;"
                + " vTCr = (uST * vec4(mix(uCrop.xy, uCrop.zw, uvR),0.0,1.0)).xy;"
                + " vTCg = (uST * vec4(mix(uCrop.xy, uCrop.zw, uvG),0.0,1.0)).xy;"
                + " vTCb = (uST * vec4(mix(uCrop.xy, uCrop.zw, uvB),0.0,1.0)).xy; }";
        String fs = "#extension GL_OES_EGL_image_external : require\n"
                + "precision mediump float;\n"
                + "uniform samplerExternalOES uTex;\n"
                + "varying vec2 vTCr;\n"
                + "varying vec2 vTCg;\n"
                + "varying vec2 vTCb;\n"
                + "void main(){"
                + " float r = texture2D(uTex, vTCr).r;"
                + " float g = texture2D(uTex, vTCg).g;"
                + " float b = texture2D(uTex, vTCb).b;"
                + " gl_FragColor = vec4(r, g, b, 1.0); }";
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
