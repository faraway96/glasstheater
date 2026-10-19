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

    /* ================================================================
     * ★ 2026-10-18 阶段一②：2D 待机页作为「纹理源」汇入 GL 管线
     *
     * 背景：2D 待机页(StandbyView)原本是在 Presentation 窗口里直接 onDraw 上屏，
     *   完全绕过本渲染器 —— 于是它没有畸变、没有姿态、没有 FOV 模型，和 3D 桌面
     *   是两套光学假设。收敛目标：把它当一块纹理喂进来，走与桌面**完全相同**的
     *   Cv10 畸变与上屏路径。
     *
     * 语义开关 mStandbyTex：非 0 时，本渲染器忽略视频/场景输入，改为每帧把这块
     *   2D 纹理按「正方形眼缓冲」铺满，再走既有 cv10 分支畸变上屏。
     *   为 0 时（默认）逐位同旧行为，任何既有路径零影响。
     *
     * 为什么要两块纹理：Cv10 是**每眼一张正方眼缓冲**（对齐原厂 2048²/眼）。
     *   待机页左右眼内容 zwar 相同，但若共用一张纹理重复采样，色散/权重按眼别不同的
     *   部分（DISP_R/DISP_B、L/R 各自的 S10/CA/CB）会失去意义。所以按眼各传一块。
     * ================================================================ */
    private volatile int mStandbyTexL, mStandbyTexR;
    private volatile boolean mStandbyDirty;
    /** 待机页纹理就绪标志：置位后本渲染器切到「待机页模式」 */
    private volatile boolean mStandbyOn;

    /** 上传待机页两眼的位图并切到待机页模式（主线程调；纹理创建在 GL 线程做）。 */
    public void setStandbyBitmaps(android.graphics.Bitmap left, android.graphics.Bitmap right) {
        mStandbyPendingL = left;
        mStandbyPendingR = right;
        mStandbyDirty = true;
        mStandbyOn = true;
        mFrameDirty = true;
        kick();
    }
    private volatile android.graphics.Bitmap mStandbyPendingL, mStandbyPendingR;

    /* ★ 2026-10-19 收敛：mSingleEye / setSingleEye 已删除。
     *   它控制的 B1「单眼预览」分支是坏组合（画到屏幕却去采样从未写入的 mEyeTexL），
     *   且两个调用方(DeskPreviewActivity MONO 固定 false / StandbyPreviewActivity)都传 false。
     *   预览的唯一价值是"看到眼镜会看到什么"，那就是双目 —— 见 DeskPreviewActivity 的 MONO 注释。 */

    /** 原厂正方视场角（projM[0]==projM[5]==2.272673 -> 2*atan(1/2.272673)）。 */
    public static final float CV10_SQUARE_FOV = 47.5f;

    /* ★ 2026-10-19 清理：mDistFovY / setDistFovY() / distFovY() 已删除。
     *   它是又一个假旋钮：默认 47.5f，而全仓仅有的两个调用点
     *   (DeskPreviewActivity:185 / StandbyPreviewActivity:141) 传的也是 47.5f ——
     *   写进去的值永远等于默认值，从未改变过任何一帧。
     *   正方视场是**硬件事实**(实抓 projM[0]=projM[5]=2.272673 反解), 不是可调项,
     *   所以直接由下面的 distBaseFovY() 返回 CV10_SQUARE_FOV 常量。 */
    /* ---- 非畸变路径的单眼视场（固定常量，不可调）----
     *
     * ★ 2026-10-18 收敛：原先这里是三层可调（FOV_Y_OVERRIDE / mFovY / FOV_Y），
     *   实测全是假自由度：
     *     · FOV_Y_OVERRIDE 默认 47.5（>0 恒真）→ fovY() 三元表达式永远走第一支，
     *       mFovY 与 setFovY() **从未被读过一次**（预览页那两处 setFovY(95f) 是空操作）。
     *     · 而 Cv10 畸变默认开启后，buildProj:170 直接走 renderFovY()，
     *       连 FOV_Y_OVERRIDE 都不参与了。
     *   所以真正生效的值只有一个：47.5° = 实抓 projM[0]=2.272673 反解
     *   （2·atan(1/2.272673)），可见光路与眼镜同构就靠它。定为常量。
     *   非畸变路径（CV10D_OFF 回退态）仍用同一个 47.5°。 */
    private static final float FOV_Y = 47.5f;
    private float fovY() { return FOV_Y; }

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

    /* ★ 2026-10-19 清理：SQUARE_FOV 开关 / setSquareFov() / squareFov() 已删除。
     *   它原本是"正方视场 vs 按视口宽高比修正"的二选一，但**后者已被实测证伪**：
     *   手机竖屏预览(aspect=0.409)下水平视场被压到 20.6°，画面横向放大约 2.4 倍，
     *   正是用户当年报的「内容过大、距离不对」。原厂语义就是正方的(projM[0]==projM[5])，
     *   不存在"另一种合法形态"。
     *   全仓也从未有过 setSquareFov() 的调用者 —— 又一个能赋值但从不改变行为的假旋钮。 */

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
     * 畸变通道的基准 FOV：<b>原厂正方形视场</b>（硬件事实，不可调）。
     *
     * <p>依据：实抓 {@code projM[0] == projM[5] == 2.272673}，反解
     * {@code fov = 2*atan(1/2.272673) = 47.5°}。每眼是正方形眼缓冲，
     * 只有用这个角才与镜片的实际视场匹配。改它 = 改光学标定，不是调参。
     */
    private float distBaseFovY() {
        return CV10_SQUARE_FOV;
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
        /* 正方视场：水平与垂直半角相同（原厂 projM[0]==projM[5]）。
         * aspect 恒为 1.0，不随视口宽高比修正 —— 原厂语义，非可选项。
         * 非正方视口由 squareViewport() 收口成内接正方来适配，而不是改投影。 */
        Matrix.perspectiveM(proj, 0, fov, 1.0f, Z_NEAR, Z_FAR);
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
            int vx, int vy, int vpw, int vph, int rollImg, float eyeX) {
        float[] Veye = buildEyeView(V, rollImg, eyeX);   // 统一相机: eyeX(IPD) + -zShift(视距)
        float[] proj = buildProj(vpw, vph);          // ★ 原厂正方视场(详见 buildProj 注释)
        int[] vp = squareViewport(vx, vy, vpw, vph); // ★ 非正方视口 letterbox 收口, 不拉伸
        s.drawEye(vp[0], vp[1], vp[2], vp[3], proj, Veye);
    }

    /** 统一单眼相机 view: Veye = T(eyeX)·R(roll)·R(head)ᵀ·T(0,0,-zShift)。
     *  eyeX = IPD 半瞳距(左右眼 ±), 相机**本地** X 平移, 左乘(跟头一起转, 立体视差正确)。
     *  zShift = 场景距离偏移(SCENE_Z-3.0), 世界系 -Z 平移, **右乘**(物体后退)。
     *
     *  ★ 3DoF 几何正确性(2026-10-19 回归修复): zShift 必须右乘, 不能左乘。
     *    左乘 = "相机本地平移", 相机世界位置 = R(head)·(0,0,zShift) → 相机随转头绕原点
     *    画圆, 视距越远位移越大(用户实锤: "调远后转头画面跟着位移");
     *    右乘 = "物体世界坐标整体 -Z 后退", 相机钉在原点做纯旋转, 转头时物体固定在
     *    空间中, 才是 3DoF 正确语义。射线求交/光标/环境球零额外同步: 全局 z 平移在
     *    求交方程两边抵消, 命中 UV 不变; EnvSphere 剥平移保持无穷远(且无穷远无视差)。
     *  eyeX=0 且 SCENE_Z=3.0 时两处平移皆单位, 逐位同旧行为(零回归)。 */
    private float[] buildEyeView(float[] V, int rollImg, float eyeX) {
        float zShift = SCENE_Z - 3.0f;
        float[] Rcam = new float[16];
        Matrix.setIdentityM(Rcam, 0);
        Matrix.translateM(Rcam, 0, eyeX, 0f, 0f);   // eyeX: 相机本地 X(左乘, IPD 立体视差)
        Matrix.rotateM(Rcam, 0, rollImg, 0, 0, 1);
        float[] Veye = new float[16];
        Matrix.multiplyMM(Veye, 0, Rcam, 0, V, 0);  // Veye = T(eyeX)·R(roll)·R(head)ᵀ
        if (Math.abs(zShift) > 1e-4f) {
            float[] Tz = new float[16];
            Matrix.setIdentityM(Tz, 0);
            Matrix.translateM(Tz, 0, 0f, 0f, -zShift);   // 世界系 -Z 后退(右乘)
            float[] tmp = new float[16];
            Matrix.multiplyMM(tmp, 0, Veye, 0, Tz, 0);   // tmp = Veye · T(0,0,-zShift)
            return tmp;
        }
        return Veye;
    }

    private volatile Thread mThread;
    private volatile boolean mRunning;
    private volatile Surface mPendingOut;
    private volatile int mVideoW, mVideoH;
    /* 2026-10-19: mMode / setMode(int) 已删除 —— 显示朝向固定 SBS-B(左眼+90/右眼-90)。
     *   原三态(0平铺/1 SBS-A/2 SBS-B)里只有 SBS-B 实测正确；SBS-A 画面反；
     *   平铺在畸变开启时改动 glViewport 却不绑 FBO，导致畸变段采样空纹理。 */
    private volatile int mMirror = 0;   /* 0原始 1居中方大 2旋转铺满 */
    /* ★ 2026-10-19 渲染链路统一：原 mFill(适应/充满) 与 mScale(画面占比) 已删除。
     *   这两个旋钮只被 drawViewport(2D 直出)读取；统一到 3D 巨幕后尺寸由
     *   drawEye3d 的 halfW(=d·tan(47.5°/2)/OVERSCAN) 与 SCENE_Z 决定，
     *   不再需要「铺屏比例」这一层调节。 */
    private volatile boolean mFrameDirty = true;
    private volatile Surface mInput;
    private int mMediaOesTex;   // P3 迭代五: 媒体/海报墙 OES 纹理 id(drawEye3d 显式回绑)
    private volatile Host mHost;
    private final Object mLock = new Object();
    private android.os.HandlerThread mCbThread;

    /* ---- V2: 3DoF 头动追踪巨幕(docs/02 落地路径第 4 步) ---- */
    private volatile boolean m3dof;
    /* DES-VR01 场景距离(视距)旋钮: 相机沿 -Z 平移, 巨幕/Dock/网格/HUD 一起远近。
     *  默认 3.0 = hvapp32 基线深度序列(银幕 -3.0, Dock -2.16, Left -2.22, HUD -2.2)。
     *  广播口=SCENE_Z(VdDiagReceiver, 2.0-6.0 钳位)。 */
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
     *   取 1.0 后银幕张角 2·atan(1.803/1)=121.97°，而单眼视场只有 47.5° →
     *   银幕占 2.57 倍视场、画面被放大 2.6 倍 = 用户报的「内容过大」；
     *   同时 mWall 跑到 -1.0 却把 mDock/-2.16、mLeft/-2.22 留在原处 → 深度序列错乱 = 「距离不对」。 */
    private static volatile float SCENE_Z = 3.0f;   // 场景距离(米): 相机沿 -Z 平移, 整场景一起远近; 默认 3.0 = 逐位同旧
    public static void setSceneZ(float z) { SCENE_Z = z; }
    public static float sceneZ() { return SCENE_Z; }
    /**
     * 内容是 SBS 左右半幅（**素材语义**，不是渲染模式）。
     *
     * <p>true  = 片源本身左右半幅 → 左右眼各取半幅（uCrop 半窗）
     * <p>false = 普通片源         → 两眼都看整幅
     *
     * <p>★ 它现在是**唯一的**眼别裁剪开关。此前的 mSingleEye / mStereoRender 都已删除：
     * 前者是坏的预览分支（画到屏幕却采样从未写入的 mEyeTexL），后者从未改变过行为。
     * 渲染只数固定为 2（每眼一张眼缓冲），没有"渲几只眼"这个维度。 */
    private volatile boolean mSbs3d;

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
    public void setMirrorMode(int m) { mMirror = m; mFrameDirty = true; kick(); }

    /** SBS 左右 3D:左眼取左半幅、右眼取右半幅(双眼视差→立体感) */
    public void setSbs3d(boolean on) { mSbs3d = on; mFrameDirty = true; kick(); }

    /**
     * 3DoF 开关：开 = 连续渲染（头在动，每圈都画）；关 = 按脏帧节流。
     *
     * <p>★ 2026-10-19：**不再清零 mPoseMs**。原先 {@code if (!on) mPoseMs = 0} 把
     * 「是否启用连续渲染」和「是否收到过姿态」两件事绑死了——待机页调
     * {@code set3dof(false)}（它确实不需要连续渲染）就会把"收到过姿态"这条事实抹掉，
     * 于是 2D 待机永远判定为"无 IMU"、永远看不到背景。
     * 现拆开：m3dof 只管节流；mPoseMs 只由 {@link #setPose} 写、
     * {@link #resetPose} 清，语义单一。
     *
     * <p>⚠️ 注意它不是"能不能转头"的开关 —— 那个是 {@link #setPoseFollow}。
     * 本方法只决定重绘节奏；姿态照常更新，只是画面按脏帧刷新（转头会卡顿）。
     */
    public void set3dof(boolean on) {
        m3dof = on;
        mFrameDirty = true;
        kick();
    }

    /**
     * 头部跟随开关（用户手动控制「能不能转头」）。
     *
     * <p>★ 2026-10-19（用户定案）：这不是自动行为，是**手动开关**。
     * <pre>
     *   开 → 相机跟随头部姿态，且连续渲染（否则转头会卡成 1Hz）
     *   关 → 相机固定在当前姿态，按脏帧节流（省电；画面不再随头动）
     * </pre>
     *
     * <p>为什么关的时候是「冻结在当前姿态」而不是「回到恒等」：
     * 回恒等等于把画面猛地甩回正前方，是很粗暴的跳变；冻结在原地则只是"停住"，
     * 用户继续转头时画面纹丝不动 —— 这才是"不能转头"该有的手感。
     *
     * <p>与 {@link #set3dof} 的分工：本方法管**语义**（跟不跟），set3dof 管**节奏**（画多快）。
     * 跟随必须配连续渲染，所以这里联动把 m3dof 一起置位，调用方不必记得配。
     */
    public void setPoseFollow(boolean on) {
        mPoseFollow = on;
        m3dof = on;              // 跟随⇒必须连续渲染，避免转头卡顿
        mFrameDirty = true;
        kick();
    }
    public boolean poseFollow() { return mPoseFollow; }
    private volatile boolean mPoseFollow = true;

    /** 显式清空姿态（回落到"无 IMU"状态：相机恒等、固定视角）。 */
    public void resetPose() {
        synchronized (mPoseLock) {
            mQ[0] = 0; mQ[1] = 0; mQ[2] = 0; mQ[3] = 1;
        }
        mPoseMs = 0;
        mFrameDirty = true;
        kick();
    }

    /** 是否收到过 IMU 姿态（false = 无 IMU，2D 内容退化为满屏、不画背景）。 */
    public boolean hasPose() { return mPoseMs != 0; }

    /** IMU 线程投喂位姿(x,y,z,w,回正后)。
     *
     *  <p>★ 跟随关闭时**直接丢弃**新姿态：相机停在冻结的那一刻不动。
     *  这里不能"只更新 mQ 不重绘"—— 那样画面虽然不动，但下次任何脏帧
     *  （时钟每秒变）都会把相机瞬间跳到最新姿态，表现为"每秒抖一下"。
     *  丢弃才是真正的固定视角。
     *
     *  <p>mPoseMs 仍然照常写：它表示"这个渲染器曾经收到过有效姿态"，
     *  是 2D 内容选方案 A（居中+星空）的依据，与"是否跟随"无关。
     *  否则手动关掉跟随会让 2D 内容意外退化成满屏无背景。 */
    public void setPose(float x, float y, float z, float w) {
        mPoseMs = android.os.SystemClock.uptimeMillis();
        if (!mPoseFollow) return;              // 冻结：丢弃新姿态
        synchronized (mPoseLock) {
            mQ[0] = x; mQ[1] = y; mQ[2] = z; mQ[3] = w;
        }
    }
    private void kick() { synchronized (mLock) { mLock.notifyAll(); } }

    /* ---- DEV-T1 帧时间统计: GL 线程写/任意线程经只读方法读(不新增 public static 可变字段——刹车令);
     *   只加 long 计数与 SystemClock 计时, 渲染逻辑零改动, 无每帧堆分配 ---- */
    private static final long SLOW_FRAME_NS = 11_000_000L;   // 90Hz 帧预算 ≈11.1ms
    private static volatile long sFramesRendered;            // 已渲染帧数(全实例累计)
    private static volatile long sFramesSlow;                // 单帧耗时 >11ms 的慢帧数

    /* FIX-01②: 首帧就绪标志(handoff 零空档切换判据)。只加标志位,渲染路径零改动;
     * 首次 eglSwapBuffers 成功后置位;每实例独立(start→新 loop 新标志)。§9.7 4s 稳定窗未触碰。 */
    private volatile boolean mFirstFrameDone;

    /** 首帧是否已上屏( handoff 判据;false=GL 未出帧,撤旧 Presentation 会露空档 ) */
    public boolean isFirstFrameDone() { return mFirstFrameDone; }

    /* 最近一帧的实际渲染参数(perfdump 只读出口;判断 A/B 时是否真的走了不同尺寸) */
    private static volatile int sLastW, sLastH, sLastEyeSide;
    public static int statLastW() { return sLastW; }
    public static int statLastH() { return sLastH; }
    /** 最近一帧的正方眼缓冲边长(0=未走 Cv10 分支) */
    public static int statLastEyeSide() { return sLastEyeSide; }

    /* ---- 渲染段耗时遥测(2026-10-18) ----
     * 为什么需要：锁 60fps 时"帧率"永远是 60.1，开关畸变看不出差别 —— 帧预算有余量。
     * 真正要回答的是"每帧 CPU/GPU 干了多少活"，那只体现在**单帧渲染段耗时**上。
     * 这里只累计 CPU 侧从帧起点到 eglSwapBuffers 之前的时间(GL 调用同步返回, 含
     * 驱动排队, 但不是 GPU 完成时刻)。是**只读遥测**, 不参与任何渲染决策。
     * GL 线程单写者, volatile 仅保证跨线程读可见。 */
    private static volatile long sDrawNsSum;    // 渲染段累计纳秒
    private static volatile long sDrawNsCount;  // 参与累计的帧数
    public static long statDrawFrames() { return sDrawNsCount; }
    /** 渲染段累计纳秒(perfdump 高精度差值用;两次采样作差再除以帧数差 = 该区间真实均值) */
    public static long statDrawNsSum() { return sDrawNsSum; }
    /** 渲染段平均耗时 ms(perfdump 用;两次采样取差值即可排除启动期离群) */
    public static float statDrawAvgMs() {
        long n = sDrawNsCount;
        return n > 0 ? sDrawNsSum / (float) n / 1_000_000f : 0f;
    }

    /** 已渲染总帧数(诊断只读; 自进程起含全部渲染器实例) */
    public static long statFrames() { return sFramesRendered; }

    /** >11ms 慢帧数(诊断只读; 换算慢帧率请与 statFrames 同时刻取样) */
    public static long statSlowFrames() { return sFramesSlow; }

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

        /* ★ 2026-10-19 清理：2D 直出管线(buildProgram/prog/aPos/uXform/uCrop/uST/uTex)已整体删除。
         *   它服务于 drawViewport(NDC 全屏 quad 直接铺屏), 而 drawViewport 早在 9f18380
         *   随「平铺」模式一并删除——但它的 program 与 uniform 没跟着走, 于是主循环里留下
         *   每帧一次 glUseProgram(prog) + 四条 uniform 上传, 然后立刻被 drawEye3d 的
         *   glUseProgram(prog3) 覆盖。**全程不参与任何绘制**, 纯粹空转且误导人以为有第二条路。
         *   现在全部内容都走 drawEye3d(prog3) / drawStandbyQuad / drawGrid 三选一。 */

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
                        + " texTs=" + st.getTimestamp()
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
            /* perfdump 只读快照: A/B 时必须能看到尺寸真的变了, 而不是靠"应该是" */
            if (sLastW != W || sLastH != H || sLastEyeSide != (cv10 ? eyeSide : 0)) {
                sLastW = W; sLastH = H; sLastEyeSide = cv10 ? eyeSide : 0;
            }
            /* cv10 时每眼各渲染一次（双通道）：左眼写 mEyeFboL，右眼写 mEyeFboR。
             * 下方内容分支里 cv10 一支会分别绑一次 FBO 并各画一遍场景——固定两只眼，
             * 没有"渲几只眼"这个维度（mSingleEye 已删除）。 */

            /* ★ 渲染目标尺寸：cv10 时画进正方形 FBO，否则画进 surface。
             *   下方所有 W/H 使用处都必须换成这个 mRW/mRH，否则视口与 FBO 不匹配
             *   （正方 FBO 却按面板比例划视口 → 每眼被压成竖条 = 亮边根因）。 */
            final int mRW = cv10 ? eyeSide : W;
            final int mRH = cv10 ? eyeSide : H;

            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            float midX = cx0 + (cx1 - cx0) * 0.5f;          // SBS 3D:左右半幅分界
            int eyeW = mSbs3d ? Math.max(1, vw2 / 2) : vw2; // 仅"素材是 SBS"时才减半；立体渲染不减半
            /* 内容分叉：这是**唯一**的分支轴 —— 2D 待机纹理 vs 3D 场景/视频。
             *   待机页没有场景语义（不画 DeskScene），只把它那张位图贴到 z=-3.0 巨幕上；
             *   其余所有内容（桌面/视频/投屏）走 else 分支。
             *   两者之后的 cv10 畸变上屏是**同一段**（每眼一张 FBO → DistortionPass），
             *   所以"畸变是否生效"与内容类型完全无关。 */
            final boolean standby = mStandbyOn && (mStandbyTexL != 0 || mStandbyDirty);
            if (standby) {
                uploadStandbyIfDirty();
                if (mStandbyTexL == 0) {
                    /* 纹理还没建好(首帧)；先清黑，下一帧再来 */
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                    EGL14.eglSwapBuffers(disp, eglOut);
                    continue;
                }
                /* ★★ 2026-10-19 2D 待机接入 3D 空间（用户定案）：
                 *   · **有 IMU**（能识别姿态）→ 2D 内容贴到 z=-3.0 巨幕、居中，
                 *     四周露出环境球星空（= 方案 A，内容占比由 CONTENT_SCALE 控制）；
                 *   · **无 IMU**（识别不到姿态）→ 退化为满屏铺满（= 方案 B），
                 *     因为没有姿态就没有"空间"可言，居中留边只会白丢视野。
                 *   判定用 mPoseMs：setPose 未被调用过 = 0 = 从未收到 IMU。
                 *   两条路都共用下方同一段 cv10 畸变上屏。 */
                final boolean hasPose = mPoseMs != 0;
                /* 面板物理补偿角：与 m3dof 分支完全同一条规则（SBS-B 面板 ±90）。
                 * mPanelRoll=false(手机预览)时为 0 —— 预览没有那块物理反装的面板。 */
                final int sbRotL = mPanelRoll ? (90 + rotX) : rotX;
                final int sbRotR = mPanelRoll ? (-90 + rotX) : rotX;
                final float ipdHalf = IPD_M * 0.5f;   // XR-P2FIX8: 2D 待机也吃 IPD 视差(与 3D 桌面一致)
                if (cv10) {
                    final float[] V = snapshotView();
                    final float[] proj = buildProj(mRW, mRH);
                    /* ---- 左眼 ---- */
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mEyeFboL);
                    GLES20.glViewport(0, 0, mRW, mRH);
                    GLES20.glClearColor(0f, 0f, 0f, 1f);
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                    if (hasPose) drawEnvSphere(0, 0, mRW, mRH, proj, V, sbRotL);
                    drawStandbyQuad(mStandbyTexL, sbRotL, mRW, mRH, proj, V, ipdHalf, hasPose);

                    /* ---- 右眼 ---- */
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mEyeFboR);
                    GLES20.glViewport(0, 0, mRW, mRH);
                    GLES20.glClearColor(0f, 0f, 0f, 1f);
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                    if (hasPose) drawEnvSphere(0, 0, mRW, mRH, proj, V, sbRotR);
                    drawStandbyQuad(mStandbyTexR, sbRotR, mRW, mRH, proj, V, -ipdHalf, hasPose);
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);

                } else {
                    /* 畸变关：直接左右半屏各铺一张(无离屏眼缓冲)。
                     *   此路径同样尊重 hasPose: 有姿态时背景+居中, 无姿态时满屏。 */
                    final float[] V = snapshotView();
                    final float[] proj = buildProj(mRW / 2, mRH);
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                    GLES20.glViewport(0, 0, mRW / 2, mRH);
                    GLES20.glClearColor(0f, 0f, 0f, 1f);
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                    if (hasPose) drawEnvSphere(0, 0, mRW / 2, mRH, proj, V, sbRotL);
                    drawStandbyQuad(mStandbyTexL, sbRotL, mRW / 2, mRH, proj, V, ipdHalf, hasPose);

                    GLES20.glViewport(mRW / 2, 0, mRW / 2, mRH);
                    GLES20.glClearColor(0f, 0f, 0f, 1f);
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                    if (hasPose) drawEnvSphere(mRW / 2, 0, mRW / 2, mRH, proj, V, sbRotR);
                    drawStandbyQuad(mStandbyTexR, sbRotR, mRW / 2, mRH, proj, V, -ipdHalf, hasPose);
                }
            /* ★ 2026-10-18 阶段一收敛：原 LensWarp.grid() 的 distgrid 独占分支已删。
             *   等效能力保留在 CV10_GRID（模式 1=原始格 / 2=经畸变格），见下方叠加段。 */
            } else {
                /* ★★ 2026-10-19 渲染链路统一：**3D 桌面 与 纯视频 走同一条路**。
                 *   除 standby(2D 待机纹理)外的所有内容，都贴到 3D 空间里那块巨幕
                 *   (drawEye3d, 世界锚定 z=-3.0) 上，不再有"2D 直出 vs 3D 巨幕"两套画法。
                 *
                 *   ★ 面板旋转不再是用户可切的开关，而是**物理属性**：
                 *     眼镜屏(SBS-B 反装面板) → 左右眼 ±90
                 *     手机屏预览          → 0（预览没有那块物理面板）
                 *   由 mPanelRoll 承载(true=眼镜, false=手机预览)，没有第三个状态。
                 *   原先"平铺/SBS-A/SBS-B"三态已删除：只有 SBS-B 实测正确，
                 *   SBS-A 画面反，平铺在畸变开启时会画出错。
                 *
                 *   SBS 3D 是唯一的**素材语义**开关(mSbs3d)：
                 *     true  = 片源本身左右半幅 → 左右眼各取半幅(uCrop 半窗)
                 *     false = 普通片源         → 两眼都看整幅
                 *   contW 取 eyeW(= mSbs3d ? vw2/2 : vw2)，两种情形自适应。 */
                final int rL = mPanelRoll ? (90 + rotX) : rotX;
                final int rR = mPanelRoll ? (-90 + rotX) : rotX;
                final float eyeLx0 = cx0;
                final float eyeLx1 = mSbs3d ? midX : cx1;
                final float eyeRx0 = mSbs3d ? midX : cx0;
                final float eyeRx1 = cx1;
                final float ipdHalf = IPD_M * 0.5f;   // 63mm 硬件事实 → 每眼 ±31.5mm

                if (cv10) {
                    /* 畸变开：每眼各画进自己的正方眼缓冲，再统一畸变上屏(见下方 cv10 段)。
                     *   不能把两只眼画进同一张纹理的左右半幅 —— 那样每眼只有半宽，
                     *   过畸变后会被横向压扁(实测症状：画面缩成圆团)。 */
                    float[] V = snapshotView();
                    final float[] proj = buildProj(mRW, mRH);
                    /* ---- 左眼 ---- */
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mEyeFboL);
                    GLES20.glViewport(0, 0, mRW, mRH);
                    GLES20.glClearColor(0f, 0f, 0f, 1f);
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                    /* ★★ 2026-10-19 修：3D 桌面/视频也必须有环境球背景。
                     *   EnvSphere 从 DeskScene 上提到渲染器时，只在 standby 分支加了调用，
                     *   这里（唯一的内容分支）漏了 —— DeskScene.drawEye 里那句已删，
                     *   于是「3D 桌面背景没了」= 两个地方都不画，黑底。
                     *   背景属于"环境"而非任何一个内容源，所以必须在渲染器里、
                     *   在**所有内容之前**、每只眼各画一次。 */
                    drawEnvSphere(0, 0, mRW, mRH, proj, V, rL);
                    if (mScene != null) {
                        mScene.setHeadPose(snapshotQ());
                        mScene.setBootRoll(rL);
                        drawSceneEye(mScene, V, 0, 0, mRW, mRH, rL, ipdHalf);
                    }
                    drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                            xform, eyeLx0, cy0, eyeLx1, cy1, 0, 0, mRW, mRH, eyeW, vh2b, rL, ipdHalf);
                    /* ---- 右眼 ---- */
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mEyeFboR);
                    GLES20.glViewport(0, 0, mRW, mRH);
                    GLES20.glClearColor(0f, 0f, 0f, 1f);
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                    drawEnvSphere(0, 0, mRW, mRH, proj, V, rR);
                    if (mScene != null) {
                        mScene.setBootRoll(rR);
                        drawSceneEye(mScene, V, 0, 0, mRW, mRH, rR, -ipdHalf);
                    }
                    drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                            xform, eyeRx0, cy0, eyeRx1, cy1, 0, 0, mRW, mRH, eyeW, vh2b, rR, -ipdHalf);
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                } else {
                    /* 畸变关：直接画到 surface 的左右半屏(无离屏眼缓冲)。
                     *   场景(若有)与巨幕同样走 drawSceneEye / drawEye3d，只是目标换成半屏视口。 */
                    /* 畸变关时同样要有背景：与 cv10 分支保持**同一套语义**，
                     * 只是把"每眼一张正方眼缓冲"换成"每眼一块半屏视口"。
                     *
                     * ★ 视口必须与 drawSceneEye 完全一致：后者内部走 squareViewport()
                     *   把半屏收成内接正方（SQUARE_FOV=47.5° ⇒ 收口必然发生）。
                     *   背景若按整块半屏画，就会比场景多出一圈，转头时边缘露底。
                     *   这里直接复用 squareViewport，两者不允许各算一套。 */
                    {
                        float[] V = snapshotView();
                        final int[] vpL = squareViewport(0, 0, mRW / 2, mRH);
                        final int[] vpR = squareViewport(mRW / 2, 0, mRW / 2, mRH);
                        final float[] projE = buildProj(vpL[2], vpL[3]);
                        drawEnvSphere(vpL[0], vpL[1], vpL[2], vpL[3], projE, V, rL);
                        drawEnvSphere(vpR[0], vpR[1], vpR[2], vpR[3], projE, V, rR);
                        if (mScene != null) {
                            mScene.setBootRoll(rL);
                            mScene.setHeadPose(snapshotQ());
                            drawSceneEye(mScene, V, 0, 0, mRW / 2, mRH, rL, ipdHalf);
                            mScene.setBootRoll(rR);
                            drawSceneEye(mScene, V, mRW / 2, 0, mRW / 2, mRH, rR, -ipdHalf);
                        }
                    }
                    drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                            xform, eyeLx0, cy0, eyeLx1, cy1, 0, 0, mRW / 2, mRH, eyeW, vh2b, rL, ipdHalf);
                    drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,
                            xform, eyeRx0, cy0, eyeRx1, cy1, mRW / 2, 0, mRW / 2, mRH, eyeW, vh2b, rR, -ipdHalf);
                }
            }
            /* CV10 畸变分支: 解绑 FBO, 用 32×32 畸变网格把眼缓冲上屏(原厂 getUV 复刻)
             *
             * ★ 双通道：每眼各有一张正方眼缓冲，各自畸变一次、各占屏幕左右半幅。
             *   这与原厂一致（原厂 2048x2048 每眼、面板 SBS 对半），
             *   而不是把两只眼塞进一张纹理再整体畸变 —— 那样每眼只有半宽，会被横向压扁。 */
            if (cv10) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                {
                    /* ★ 每眼占屏幕半幅的**内接正方**：眼缓冲是正方形，若把它铺满
                     *   374x720 这种竖长半幅，圆形视野会被拉成竖椭圆（实测症状）。
                     *   取半幅的边长作为正方边长并垂直居中，圆才还是圆。
                     *   2026-10-19: 单眼整屏铺满分支已随 mSingleEye 删除。 */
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

            /* 渲染段遥测：帧起点 → swap 之前(不含 vsync 等待)。
             * eglSwapBuffers 会阻塞等 vsync, 把"我们干了多少活"淹没掉, 所以必须在这之前取。 */
            long drawNs = android.os.SystemClock.elapsedRealtimeNanos() - fStartNs;
            sDrawNsSum += drawNs;
            sDrawNsCount++;

            EGL14.eglSwapBuffers(disp, eglOut);
            if (!mFirstFrameDone) mFirstFrameDone = true;   // FIX-01②: 首帧已上屏(仅标志位写入)
            if (android.os.SystemClock.elapsedRealtimeNanos() - fStartNs > SLOW_FRAME_NS) {
                sFramesSlow++;                       // DEV-T1: >11ms 慢帧计数(含 swap 等 vsync 阻塞;语义不动)
            }
            sFramesRendered++;                       // DEV-T1: 渲染帧总数
        }

        try { st.setOnFrameAvailableListener(null); } catch (Exception ignored) { }
        try { in.release(); st.release(); } catch (Exception ignored) { }
        mInput = null;
        GLES20.glDeleteProgram(prog3);
        /* (2026-10-18 阶段一收敛：mProgWarp / mProgGrid 随 LensWarp 一并删除，此处无需释放) */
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
        /* ★ 2026-10-18 阶段一收敛：旧 LensWarp 的 warp-mesh 旁路已删除。
         *   曾在此处 if (mScene != null && LensWarp.enabled()) → drawEye3dWarp(...)。
         *   删除理由（不是"看起来重复"，是它被证明是错的）：
         *     · LensWarp 用自拟径向多项式 s(r)=k0+k1r²+k2r⁴+k3r⁶，把 Hmd.dll 的四个
         *       出厂系数直接当四个幂次用，精确幂次**从未还原**（LensWarp 类注释原文
         *       "精确幂次未还原（EXP-04 诚实声明）"）；
         *     · Cv10DistortionTest R1/R2 实测反证其方向相反：它给出枕形，而原厂是桶形；
         *     · 同一组系数已被 Cv10GridUv 用**闭式解**正确还原（拟合残差 1.27e-06，
         *       零自由参数，见 docs/15），Cv10 是严格超集。
         *   所以 LensWarp 是"参数对、模型错"的一代实现，留着只会让人误以为有两条可选
         *   光学路径。光学处理从此只有 Cv10Pipeline 一条。 */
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

        /* 巨幕 quad: 世界锚定 z=-3.0, 半宽 = 修改前 Cv10 钳位后的**实际显示值**。
         *  修改前钳位 visHalf = d·tan(47.5°/2)/1.28, d=3.0 时 = 1.0313m → 张角 37.94°,
         *  整块落在 58.74° 渲染视锥内(转头无裁切位移), 且不遮挡 Dock/HUD/Left。
         *  这里把 d 固定为世界锚定 3.0, 复用原钳位公式 = 逐位同修改前(零回归);
         *  视距由相机 -Z 平移(buildEyeView)统一控制, 巨幕随场景一起远近。
         *  (注: 上一版误把半宽写成角锁定值 1.803m/62°, 超出视锥→转头位移+遮挡, 已回退;
         *   命中代理 mWall 尺寸保持 3.606×2.028 不变, 与修改前一致, 本次不扩大改动面) */
        final float d = 3.0f;   // 巨幕世界 z(与场景 Panel 深度序列一致, 不随视距变)
        float halfW = d * (float) Math.tan(Math.toRadians(distBaseFovY()) / 2.0) / OVERSCAN;
        float aspect = contH > 0 ? contW / (float) contH : 16f / 9f;
        float halfH = halfW / aspect;

        float[] V = rotMatFromQuat(new float[]{-G[0], -G[1], -G[2], G[3]});  // R(G)ᵀ
        float[] proj = buildProj(vpw, vph);          // ★ 原厂正方视场(详见 buildProj 注释)
        /* 统一相机 view(与 drawSceneEye 同一 buildEyeView): eyeX(IPD) + -zShift(视距)。 */
        float[] Veye = buildEyeView(V, rollImg, eyeX);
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
    /* (原厂单眼视场常量已上移到 :87 —— 两处同值时容易改一处漏一处) */

    /**
     * 瞳距（米）。硬件事实：IPD = 63mm（docs 眼镜硬件既定事实:22，pose.position 实测）。
     *
     * <p>立体视差 = 左右眼相机各沿本地 X 平移 ±IPD/2，见 {@link #buildEyeView}。
     * drawSceneEye 与 drawEye3d **共用同一相机**，所以场景与巨幕的视差天然一致。
     *
     * <p>★ 2026-10-19：**默认开启**（用户定案）。此前默认 0 只是"还没真机验证"的
     * 临时状态，不是设计意图——63mm 是从硬件实测出来的既定事实，不是可选项。
     *
     * <p>为什么必须开：IPD=0 时左右眼渲染的是**完全相同**的图像，人眼得不到任何
     * 水平视差，大脑只会把巨幕解释成一块贴在两三米外的平面板——那是"2D 画面贴在
     * 3D 空间里"，不是 3D。开启后墙在 3.0m 处左右眼相差约 40.5px
     * （1600px 眼缓冲 / 47.5° 视场 ⇒ 1px = 0.0297° ⇒ 2·atan(31.5mm/3m) = 1.203°），
     * 这才是"东西浮在空间里"的深度感来源。
     *
     * <p>场景与巨幕吃同一个 {@code eyeX}（都经 {@link #buildEyeView}），
     * 所以视差天然一致，不会出现"半空间错位"。
     *
     * <p>关掉是**对照手段**（诊断页开关 + ConfigStore 持久化），用于真机上
     * A/B 核对"是否有重影/斜视感/边缘配准偏差"，不是另一种正常形态。 */
    private static volatile float IPD_M = 0.063f;
    /** 当前瞳距(米)。0=关(无视差，用于对照)。 */
    public static float ipd() { return IPD_M; }
    /** 设瞳距(米)。诊断页开关与 ConfigStore warmup 共用这一入口。 */
    public static void setIpd(float m) { IPD_M = m < 0f ? 0f : m; }

    /* ================================================================
     * CV10 原厂畸变分支(docs/12_原厂畸变移植分支.md)
     * 与旧的 LensWarp 完全独立: 作用于**整面板**(3200×1600), 算法来自原厂 getUV 的复刻。
     * 形态: 场景先渲染到离屏眼缓冲(FBO, 面板比例) → 32×32 畸变网格上屏。
     *
     * ★ 2026-10-18 定档：**默认 1 = 开**。
     *   此前默认 0（移植期"先保证不影响旧行为"的保守选择，从 e5057a2 引入起未变）。
     *   现在畸变是产品意图，不是实验分支 —— 眼镜看到的必须是经镜片预校正的画面，
     *   否则用户看到的是"透过鱼眼镜头看平面图"。关闭能力保留（CV10D_OFF），
     *   但它是**回退/对照**手段，不是默认态。
     * ================================================================ */
    private static volatile int CV10_DISTORT_ON = 1;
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


    private final FloatBuffer mQuadPos = ByteBuffer.allocateDirect(12 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final FloatBuffer mQuadUV = ByteBuffer.allocateDirect(8 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();

    /* (2026-10-18 阶段一收敛：LensWarp 的 warp-mesh 与 distgrid 资源字段已删
     *  —— mProgWarp、mW 系列 uniform、mMeshPos、mMeshIdx、mProgGrid、mG 系列 uniform、
     *  mGridBuf、mGridVertCount，以及只服务于它们的 scratch
     *  mSq、mSqn、mSV、mSProj、mSRcam、mSVeye、mSmvp。
     *  诊断网格能力保留：CV10_GRID + mGridProg、mGridPos、mGridColor、mGridVerts。) */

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
     * ★ 2026-10-18 阶段一收敛：旧 LensWarp 的 warp-mesh 实现已整体删除。
     *
     * 删掉的东西（原 976-1078 行，约 100 行）：
     *   drawEye3dWarp() / ensureWarpRes() / buildWarpMesh() / buildWarpProgram()
     *   + WARP_SEG_X/Y、mProgWarp、mW* uniform、mMeshPos/mMeshIdx 等字段。
     *
     * 为什么删而不是留作 A/B：
     *   · LensWarp 把 Hmd.dll 的四个出厂系数直接当四个幂次用，精确幂次从未还原
     *     （LensWarp 类注释原文「精确幂次未还原（EXP-04 诚实声明）」）；
     *   · Cv10DistortionTest R1/R2 实测反证：它给出枕形，原厂是桶形，方向相反；
     *   · 同一组系数已被 Cv10GridUv 以**闭式解**正确还原（拟合残差 1.27e-06，
     *     零自由参数，docs/15），Cv10 是严格超集。
     *   ⇒ LensWarp 是「参数对、模型错」的一代实现。留两条可选光学路径只会让人
     *     误以为它们等价。光学处理从此只有 Cv10Pipeline 一条。
     *
     * 保留的等效能力（未损失任何诊断面）：
     *   · 畸变开关     → CV10_DISTORT_ON（cv10d_on/off）
     *   · 标定网格     → CV10_GRID 模式 1(原始)/2(经畸变)（cv10d_grid --ei mode N）
     *   · 强度扫参     → CV10_STRENGTH（cv10d_strength --ef s）
     *   · 采样余量     → OVERSCAN（cv10d_overscan --ef k）
     * ================================================================ */

    /* ================================================================
     * ★ 2026-10-18 阶段一：ATW（异步时间扭曲）整体删除。
     *
     * 删掉的东西：ensureAtwRes / buildAtwProgram / drawAtwPass +
     *   ATW_ON、setAtw()、atw()、mAtwFbo、mAtwTex、mProgAtw、mAAtwPos、
     *   mAUAtw*、mAtwQuad、mAtwRenderQ/LatestQ/DeltaQ。
     *
     * 为什么删（三条，前两条是充分理由，第三条是决定性）：
     *   ① 从未验证过。出厂就是 0（关），唯一的开关挂在诊断页并标注「实验性」，
     *      没有任何现场数据证明它在真机上有效。一个从没被证实有效的东西
     *      不能占用渲染主循环的两个分支点。
     *   ② 与 Cv10 **互相冲突**。两者都想「渲染到 FBO → swap 前自己上屏」：
     *        cv10 分支内部： bindFramebuffer(0) → drawCv10Distort  （负责上屏）
     *        ATW 之后又：   bindFramebuffer(0) → drawAtwPass        （再覆盖一次）
     *      而 mAtwFbo 是整面板 W×H，cv10 渲染的是每眼 eyeSide² —— 同时开会把
     *      cv10 已上屏的结果整帧重投影到一张空 FBO 上，得到黑屏。
     *      也就是说它不是「另一个可选优化」，而是「一个会破坏主路径的开关」。
     *   ③ 它的价值已被别处覆盖。ATW 要补的是「渲染开始→光子到达」的头动延迟，
     *      而这个项目实际用的是 ImuReader 的**陀螺外推**（PREDICT_MS，固定 8ms，
     *      在姿态源头就把时间轴前移），比在最后一级做重投影更简单也更少副作用。
     *      ATW 属于「同一问题两套解法」，且是较差的那一套。
     *
     * 若将来真需要 ATW：正确形态应是**每眼**重投影（与 Cv10 的眼缓冲同构），
     * 而不是整面板重投影 —— 重构时请从 Cv10 分支内部接，不要另起一条上屏路径。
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

    /* ================================================================
     * ★ 2026-10-18 阶段一②：待机页纹理上传与绘制（仅 GL 线程）
     * ================================================================ */

    /**
     * 把待机页两眼位图上传成纹理。仅 GL 线程调用。
     *
     * <p>用 {@code glTexSubImage2D} 而非 {@code glTexImage2D}：待机页每秒重建一次，
     * 尺寸恒定，重复 {@code glTexImage2D} 每次都会重新分配显存（1Hz × 2 张 1600²
     * ARGB 会持续抖动并可能触发 GC/驱动重分配）。首次 {@code glTexImage2D} 分配，
     * 之后只 {@code glTexSubImage2D} 覆盖内容。
     *
     * @return true=纹理已就绪
     */
    private boolean uploadStandbyIfDirty() {
        if (!mStandbyDirty) return mStandbyTexL != 0 && mStandbyTexR != 0;
        android.graphics.Bitmap bl = mStandbyPendingL;
        android.graphics.Bitmap br = mStandbyPendingR;
        if (bl == null || br == null || bl.isRecycled() || br.isRecycled()) return false;
        mStandbyDirty = false;

        int w = bl.getWidth(), h = bl.getHeight();
        if (br.getWidth() != w || br.getHeight() != h) {
            android.util.Log.w(TAG, "待机页两眼底图尺寸不一致, 放弃上传");
            return false;
        }
        if (mStandbyTexL == 0) {
            int[] t = new int[2];
            GLES20.glGenTextures(2, t, 0);
            mStandbyTexL = t[0];
            mStandbyTexR = t[1];
            for (int tex : t) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                        GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                        GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                        GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                        GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                        GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            }
            mStandbyTexW = w;
            mStandbyTexH = h;
            android.util.Log.i(TAG, "待机页纹理就绪 " + w + "x" + h + " (L/R)");
        } else if (mStandbyTexW != w || mStandbyTexH != h) {
            /* 尺寸变了(如面板切换)→ 重新分配 */
            for (int tex : new int[]{mStandbyTexL, mStandbyTexR}) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                        GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            }
            mStandbyTexW = w;
            mStandbyTexH = h;
        }
        /* ★★ 2026-10-18 修：GLUtils.texSubImage2D 作用于**当前绑定**的纹理。
         * 以前这里连着调两次却没重新 bind —— 两张位图都进了最后绑定的那张
         * （mStandbyTexR），左眼纹理自始至终是空的 ⇒ 实测「左眼全黑、右眼有画面」。
         * 上传前必须逐张绑定。 */
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mStandbyTexL);
        android.opengl.GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bl);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mStandbyTexR);
        android.opengl.GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, br);
        return true;
    }
    private int mStandbyTexW, mStandbyTexH;

    /**
     * 把待机页纹理铺满一个正方眼缓冲，并按需做面板旋转补偿。仅 GL 线程。
     *
     * @param rotDeg 面板物理补偿角（眼镜 = ±90，手机预览 = 0）。
     *               ★ 待机位图存的是**正向内容**（StandbyView.renderToOffscreen 刻意不转），
     *               所以 ±90 必须在这里**恰好施加一次**。以前这一步由 StandbyView.onDraw
     *               的 drawHalf 做——那条窗口直画路径已经删除，补偿也就跟着搬到这里。
     */
    /**
     * 把一个 2D 纹理画成 **3D 空间里的一块正交矩形**（贴在 z=-3.0 巨幕平面上）。
     *
     * <h3>为什么要走到 3D 空间（2026-10-19）</h3>
     * 原实现是纯 NDC 全屏 quad（{@code {-1,-1,1,-1,-1,1,1,1}} + 旋转矩阵），
     * 它是整条链路上**唯一不经过相机**的绘制——没有透视、没有姿态、没有"空间"。
     * 现在与 3D 桌面/视频共用 {@link #buildEyeView} 与同一套 proj，于是：
     * <pre>
     *   有 IMU → 内容居中在巨幕上，四周露出环境球（转头正常看）
     *   无 IMU → 相机恒等，内容铺满（等同于旧观感，不丢视野）
     * </pre>
     *
     * <h3>透明度</h3>
     * 待机位图四周是透明区（StandbyView 的 GT_BG 已置 transparent），
     * 开启 GL_BLEND 后能透出背后的环境球。**预乘 alpha**：片元直接输出
     * {@code texel.rgb * texel.a}——与 Bitmap 的非预乘数据、SRC_ALPHA 混合配套。
     *
     * @param rotDeg 面板物理补偿角（眼镜 ±90 / 手机预览 0）
     */
    private void drawStandbyQuad(int tex, int rotDeg, int vw, int vh,
                                 float[] proj, float[] V, float eyeX, boolean hasPose) {
        if (tex == 0) return;
        if (mProgSb3d == 0) {
            mProgSb3d = buildStandby3dProgram();
            if (mProgSb3d == 0) return;
            mSb3Pos = GLES20.glGetAttribLocation(mProgSb3d, "aPos");
            mSb3UV  = GLES20.glGetAttribLocation(mProgSb3d, "aUV");
            mSb3Tex = GLES20.glGetUniformLocation(mProgSb3d, "uTex");
            mSb3MVP = GLES20.glGetUniformLocation(mProgSb3d, "uMVP");
        }
        /* 巨幕半宽：与 drawEye3d 同一公式（d·tan(47.5°/2)/OVERSCAN）。
         *
         * ★ 两种模式（用户定案 2026-10-19）：
         *   有 IMU → quad 恒为巨幕满幅。位图内容已缩到 60% 居中、四周透明，
         *            于是自然露出背后的星空背景（= 方案 A）。
         *   无 IMU → 位图仍是 60% 居中 + 透明四周，但没有背景可露，会看到黑框。
         *            故把 quad 放大 1/CONTENT_SCALE，让**内容**正好铺满视锥（= 方案 B）。
         *            这是"撤销离屏缩放"，不是二次缩放——内容仍是位图里那块 60%，
         *            只是把它顶到满屏，视觉上等同旧版满幅观感。 */
        final float d = 3.0f;
        float halfW = d * (float) Math.tan(Math.toRadians(distBaseFovY()) / 2.0) / OVERSCAN;
        if (!hasPose) {
            float cs = StandbyView.CONTENT_SCALE;
            if (cs > 0.05f) halfW /= cs;     // 放大到内容刚好铺满
        }
        final float halfH = halfW;           // 正方：待机位图是 S×S
        mSbM.position(0);
        mSbM.put(new float[]{
                -halfW, -halfH, -d,
                 halfW, -halfH, -d,
                -halfW,  halfH, -d,
                 halfW,  halfH, -d}).position(0);
        /* XR-P2FIX8(左右眼不重叠/转头运动方向不一致): 相机 view 必须与 drawEye3d/drawSceneEye
         * 同一条 buildEyeView —— eyeX(IPD 半瞳距)左乘 + R(roll) 左乘 + 头旋转 R(head)ᵀ。
         * 旧实现把 roll 塞进 model(proj·V·R(roll)·quad), 且完全没 eyeX:
         *   · roll 加错位置(应是 view 层的 R(roll), 不是 model 层), 左右眼 roll 方向相反时
         *     投影结果不对 → 转头画面运动方向不一致;
         *   · 无 eyeX → 左右眼同一视点 → 无立体视差 → 双眼画面完全重合(或错位感)。
         * 现在: Veye = buildEyeView(V, rotDeg, eyeX), 巨幕世界坐标不动(model=identity)。 */
        float[] mvp = mSbMVPBuf;
        float[] Veye = buildEyeView(V, rotDeg, eyeX);
        Matrix.multiplyMM(mvp, 0, proj, 0, Veye, 0);

        GLES20.glUseProgram(mProgSb3d);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
        GLES20.glUniform1i(mSb3Tex, 0);
        GLES20.glUniformMatrix4fv(mSb3MVP, 1, false, mvp, 0);
        GLES20.glVertexAttribPointer(mSb3Pos, 3, GLES20.GL_FLOAT, false, 0, mSbM);
        GLES20.glEnableVertexAttribArray(mSb3Pos);
        /* ★★ 2026-10-19 修：mSbUV 此前**从未被写入**（只在声明处 allocateDirect 分配，
         *   没有任何 put）。FloatBuffer 初始全 0 ⇒ 四个顶点 UV 全是 (0,0) ⇒ 整块 quad
         *   采样同一个像素 ⇒ 2D 内容整片丢失/变成单色块。
         *   症状正是用户报的「2D 桌面眼镜内只能看到星星」：背景球正常，quad 画了但等于没画。
         *   UV 必须每帧填（成本 4 个 float，可忽略），与顶点同序（三角带: 左下/右下/左上/右上）。 */
        mSbUV.position(0);
        mSbUV.put(new float[]{0, 0, 1, 0, 0, 1, 1, 1}).position(0);
        GLES20.glVertexAttribPointer(mSb3UV, 2, GLES20.GL_FLOAT, false, 0, mSbUV);
        GLES20.glEnableVertexAttribArray(mSb3UV);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisable(GLES20.GL_BLEND);
    }
    private int mProgSb3d, mSb3Pos, mSb3UV, mSb3Tex, mSb3MVP;
    private final FloatBuffer mSbM = ByteBuffer.allocateDirect(12 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final FloatBuffer mSbUV = ByteBuffer.allocateDirect(8 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final float[] mSbMVPBuf = new float[16];

    /**
     * 2D 内容 quad 着色器（3D 空间正交矩形 + 预乘 alpha）。
     *
     * <p>★ V 轴必须翻转：{@code GLUtils.texSubImage2D} 把 Bitmap 的**第 0 行（图像顶部）**
     * 传到纹理 {@code v=0}，而 GL 约定 {@code v=0} 是**底部**。不翻转就得到上下颠倒的画面。
     */
    private static int buildStandby3dProgram() {
        String vs = "attribute vec3 aPos;\n"
                + "attribute vec2 aUV;\n"
                + "uniform mat4 uMVP;\n"
                + "varying vec2 vTC;\n"
                + "void main(){ gl_Position = uMVP * vec4(aPos, 1.0);\n"
                + "  vTC = vec2(aUV.x, 1.0 - aUV.y); }";
        String fs = "precision mediump float;\n"
                + "uniform sampler2D uTex;\n"
                + "varying vec2 vTC;\n"
                + "void main(){ vec4 c = texture2D(uTex, vTC);\n"
                + "  gl_FragColor = vec4(c.rgb * c.a, c.a); }";
        return buildLinkedProgram(vs, fs);
    }

    /** 环境球（背景）：每眼绘制一次。纹理未就绪时静默跳过。 */
    /**
     * 环境球（背景）：每眼绘制一次。
     *
     * <p>⚠️ 必须显式传 **viewport 原点**：EnvSphere.draw 内部会自己 glViewport，
     * 非 cv10 路径右眼的视口原点是 {@code vw/2,0} 而不是 {@code 0,0} ——
     * 此前这里写死 0,0，右眼背景会被画到左半屏去。
     *
     * <p>纹理未就绪（资产缺失/解码失败）时静默不画，画面只剩内容，不会崩。
     */
    private void drawEnvSphere(int vx, int vy, int vw, int vh, float[] proj, float[] V, int rollImg) {
        if (mEnv == null) {
            mEnv = new com.vrglass.glasstheater.desk.EnvSphere();
            if (mEnvCtx != null) mEnv.load(mEnvCtx.getAssets());
        }
        /* ★★ XR-P2FIX6(星空背景不对): 环境球必须施加与内容同款的面板 ±90° roll 补偿。
         *   内容(drawStandbyQuad/drawSceneEye/drawEye3d)都通过 rollImg(sbRotL/rL 等)
         *   走 buildEyeView 把 R(roll) 叠进 view；唯独这里传的是原始 V(roll=0),
         *   于是眼镜屏(SBS-B 反装面板)上星空相对内容错位 90°(用户实锤: 星空/3D桌面背景不对)。
         *   eyeX=0: 星空是无穷远球, EnvSphere.draw 内部又剥平移列(mViewNoT[12..14]=0),
         *   所以 IPD 视差本就不该加(无穷远无视差), 只要 roll。zShift 平移同样被剥, 无副作用。 */
        float[] Vr = buildEyeView(V, rollImg, 0f);
        mEnv.draw(vx, vy, vw, vh, proj, Vr);
    }
    private com.vrglass.glasstheater.desk.EnvSphere mEnv;
    private android.content.Context mEnvCtx;

    /** 注入 Context（用于读 env/starmap.png；须在 start() 前调）。 */
    public void setContext(android.content.Context c) { mEnvCtx = c; }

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

    /**
     * 指定眼纹理上屏（双通道时左右眼各调一次）。
     *
     * <p>★ 2026-10-18 修：网格是**眼别相关**的（左/右眼 S10/CA/CB 不同、色散方向相反，
     * 见 Cv10GridUv），而 {@code DistortionPass} 只有一份网格缓冲。原实现靠
     * {@code consumeRebake()} 懒重烘 —— 但左右眼交替绘制时会出现：
     * <pre>
     *   帧 N: setEyeRight(false) [无变化, 不置脏] → 画左眼
     *         setEyeRight(true)  [置脏]          → consumeRebake() 重烘成右眼 → 画右眼
     *   帧 N+1: setEyeRight(false)[置脏] → consumeRebake() 重烘成左眼 → 画左眼
     *         setEyeRight(true) [置脏]  → consumeRebake() 重烘成右眼 → 画右眼
     * </pre>
     * 表面看没问题，但**顺序一旦被别的调用插进来**（例如标定网格路径也调 draw），
     * 或者某一帧某只眼被跳过，网格就会与当前眼别不匹配 → 一只眼黑/错位（实测现象）。
     *
     * <p>改法：绘制前**无条件**确认网格与当前眼别一致。rebake 本身是纯 CPU
     * 网格重建（1089 顶点 × 3 通道），每次调用都在 GL 线程内完成，
     * 代价远低于一次错眼渲染。用 mBakedEyeRight 记住"当前网格是给哪只眼烘的"，
     * 一致就跳过，避免每帧无谓重算。 */
    private void drawCv10Distort(int W, int H, int tex) {
        if (mDistPass == null || !mDistPass.ready() || tex == 0) return;
        boolean wantRight = mDistPass.eyeRight();
        if (mDistPass.consumeRebake()) {
            mDistPass.setStrength(cv10Strength());
            mDistPass.rebake(W / (float) H);
            mBakedEyeRight = wantRight;
        } else if (mBakedEyeRight != wantRight) {
            /* 网格是按另一只眼烘的 —— 必须重烘，否则采样错位 */
            mDistPass.setStrength(cv10Strength());
            mDistPass.rebake(W / (float) H);
            mBakedEyeRight = wantRight;
        }
        mDistPass.draw(tex, W, H);
    }
    /** 当前畸变网格是按哪只眼烘焙的（true=右）。仅在 GL 线程读写。 */
    private boolean mBakedEyeRight;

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

    /* ★ 2026-10-19 清理：buildProgram() 已删除。
     *   它是 drawViewport(NCD 全屏 quad 直接铺屏) 的专用着色器(attribute vec2 aPos +
     *   uXform + samplerExternalOES)。drawViewport 在 9f18380 随「平铺」模式删除后，
     *   这个 program 无人使用却仍被每帧 glUseProgram —— 现一并删除。
     *   现存着色器只剩三个, 各自唯一职责:
     *     buildProgram3()      → drawEye3d        (3D 巨幕, 媒体 OES)
     *     buildStandby3dProgram() → drawStandbyQuad (2D 待机纹理, 预乘 alpha)
     *     buildLinkedProgram() → drawGrid         (畸变标定网格) */
}
