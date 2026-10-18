package com.vrglass.hv32;

import android.app.Activity;
import android.app.Presentation;
import android.content.Context;
import android.graphics.Color;
import android.hardware.display.DisplayManager;
import android.opengl.GLES20;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.huawei.vrbase.NativeLib;
import com.huawei.vrbase.data.Pose;

/**
 * GlassTheater HV32 —— 在非华为手机上直接驱动华为高层渲染封装 libxr_renderer.so。
 *
 * 调用序列逐字对照原厂 app（apk_work/vscreen 反编译：GlManager 主循环 + Renderer.g 帧序列）：
 *   init(ctx, surface, RENDER_TYPE_VR_DEFAULT, supportMultiview()?1552:2048)
 *   loop { st = processSdkEvents();
 *          st==READY -> pollHandleEvent(); prepareFrame();
 *                      for eye: prepareSwapchain(pose,viewM,projM,eye) -> draw -> releaseSwapchain(eye)
 *                      submitFrame(); }
 *
 * 库自管 EGL（EglManager::SetupEglEnv），所以本 app 无自写渲染 native 代码，
 * 只需在同一线程上发 GL 命令。
 *
 * ══ 两条输出路径（同一个渲染线程，只有目标 Surface 不同）══
 *   ① 眼镜在插着 → 眼镜屏（Presentation + DisplayContext，按 3200x1600 布局）
 *   ② 眼镜不在   → app 内嵌窗（SurfaceView 放进本应用布局，手机屏可见）
 *   ② 也可以显式强制：--ez simdisplay true
 *
 * ══ 前置条件（必须满足，否则本 app 只能拿到塌缩的畸变网格）══
 *   ro.vr.mode=true（VrPhoneParams 靠它走 WalleX 分支，缺了则 s18=0 → 网格 UV 全塌），
 *   见 docs/pm/reports/探索组_HV32畸变网格塌缩根因_20261016.md。
 */
public class MainActivity extends Activity {
    private static final String TAG = "HV32";

    /** 默认内容源；可用 --es video /path 覆盖。 */
    private static final String DEFAULT_VIDEO = "/sdcard/Download/GlassTest.mp4";

    // ══ 视频纹理朝向（★ 只作用于「输出到眼镜」的路径）══
    //   注意：这里转的是**银幕上贴的那张视频纹理**，只改静态画面，改不了世界/运动的朝向。
    //   面板安装朝向的补偿统一放在 view 上（见 sEyeRollL/R），故此处默认 0。
    //   保留这两个旋钮仅用于「视频内容本身还想再转一点」的临时微调。
    /** 眼镜路径：视频纹理基准旋转（默认 0，面板朝向已由 view 滚转补偿）。 */
    private static volatile int sRotGlasses = 0;
    /** 眼镜路径：eye1（右眼）视频纹理在此之上额外的旋转。 */
    private static volatile int sRotEye1Glasses = 0;

    // ══ IMU 姿态源（眼镜 / 手机，可在 app 内按钮切换）══
    /**
     * 0=关（相机正对银幕，仅用厂商眼位）
     * 1=手机传感器（测试源：我们自己读手机 IMU）
     * 2=★眼镜 IMU（默认，现场已验证）：USB Host API 直读眼镜 HID，免 root
     * 3=厂商姿态：直接用运行时 prepareSwapchain 吐出的 pose 做相机 ——
     *    这是"原厂怎么用我们就怎么用"的目标形态，但本机厂商 pose 恒为静态
     *    （orientation x=0.043619387 不变，tracking not begin），所以当前只作对照。
     * 选 2 而眼镜未插时不会出错：start() 失败 → 姿态回退单位四元数 = 正对银幕的静态画面。
     */
    /* ══ 手柄指针（按华为 VR 桌面 HVRLinePointer 契约）══
     * ★ 架构要点：**指针独立于相机**。相机仍由头显姿态驱动，
     *   手柄只驱动指针射线 —— 所以手柄乱指不会把画面带出视野。 */
    private PointerRenderer mPtr;
    private volatile boolean mPtrOn = false;
    private volatile float[] mPtrDir = {0f, 0f, -1f};      // 世界方向
    private volatile float[] mPtrHitUV = {0f, 0f};         // 命中面板的归一化坐标
    private volatile boolean mPtrHit = false;
    private volatile float mPtrQx, mPtrQy, mPtrQz = 0f, mPtrQw = 1f;  // 最近手柄姿态

    /* ★ 手柄回正参考：绝对朝向 → 相对。缺它会造成"看不到画面" */
    private static final float[] sCtrlRefQ = {0f, 0f, 0f, 1f};
    private static volatile boolean sCtrlRefValid = false;

    private static final int IMU_OFF = 0, IMU_PHONE = 1, IMU_GLASS = 2, IMU_VENDOR = 3,
            IMU_CTRL = 4;   /* ★ 手柄（厂商 3DoF 算法，路径 B）*/
    /* ★ 默认改为「手机传感器」：眼镜未插时这是唯一能让画面跟头的源。
     * 厂商姿态(IMU_VENDOR)在无眼镜时恒为静态，切到它画面不动，容易被误判成"渲染坏了"。 */
    private static volatile int sImuSource = IMU_PHONE;
    /** IMU 安装角（绕设备 x 轴的滚转，度）：手机当"头"时 0；眼镜横装时现场调。 */
    private static volatile int sImuMount = 0;
    /** ★ 姿态注入到运行时（厂商 hvrTrackingSetOrientation）：0=关 1=每帧推当前源 2=每帧推固定值。 */
    private static volatile int sTrackPush = 0;
    /** sTrackPush==2 时推的固定四元数 (x,y,z,w)。 */
    private static volatile float sTrackQx = 0f, sTrackQy = 0f, sTrackQz = 0f, sTrackQw = 1f;
    private volatile boolean mTrackStarted;

    /**
     * ★ 每眼 view 滚转（绕视线轴，度）：补偿 CV10 面板的**横装朝向**。
     *
     * 硬件事实（现场确认）：眼镜两块单眼面板是横着装的，右眼面板被**向左**转 90°、
     * 左眼面板被**向右**转 90° —— 即两眼各横装 90° 且方向相反（相对差 180°）。
     * 合成器按面板朝向采样各眼的 FBO，于是同一份 FBO 到左眼是倒的。
     *
     * 为什么必须滚 **view** 而不是纹理 UV：FBO 到面板的映射是固定 2D 旋转，它对
     * 「静态画面」和「世界运动」一视同仁；只转纹理 UV 能修静态画面，运动方向照旧是反的
     * （实测踩过：用 UV 补左眼 → 画面正了，但右看时右眼画面向左、左眼画面向右）。
     * 滚 view 则两者一起转，正好被面板朝向抵消 → 双眼画面与运动都一致。
     *
     * 终值 = 安装角的直接反解（符号约定：deg>0 = 画面逆时针）：
     *   左眼面板向右转 90° → 补 +90°；右眼面板向左转 90° → 补 −90°(=270°)。
     * 现场实测：这组值下双眼画面正立、运动方向一致（右看双眼都向左、抬头双眼都向下）。
     *
     * 取值约定：eye0=SIDE_LEFT=左眼、eye1=SIDE_RIGHT=右眼（厂商约定）。
     */
    private static volatile int sEyeRollL = 90;
    private static volatile int sEyeRollR = 270;

    /** ★ 安装角（滚转，度）：绕设备 **z 轴**（视线轴）。眼镜 IMU 芯片的帧相对显示帧滚转时用它，
     *  典型症状：向右转头画面却上下走（世界运动的轴被映射错了）。内容旋转 rot 修不了这个。 */
    private static volatile int sImuRoll = 0;
    /** IMU 偏航（度）：绕设备 y 轴，用于现场对准"银幕正前方"或眼镜安装角。 */
    private static volatile int sImuYaw = 0;
    /** 巨幕在视场内的占比（0.1~2.0；>1 会超出视场被裁，等于"贴脸大屏"）。 */
    private static volatile float sScreenFill = 0.85f;
    /**
     * 银幕距离（米）。★ 必须落在厂商投影的远裁剪面内：实测 projM[10]=-1.001、projM[14]≈-0.002
     * → near≈0.001、**far≈2.0**；放 z=-4 会被整个裁掉（第一次改完就是这个问题）。
     * 厂商 view 的相机在 z≈-0.2，所以屏幕实际距离 ≈ dist+0.2。
     */
    private static volatile float sScreenDist = 1.0f;
    /**
     * 几何模式（实测：厂商 prepareSwapchain 填进 viewM 的**不是 view 矩阵**，而是另一个
     * 投影矩阵 —— m[11]=-1 是投影的标志，两个投影相乘必然把整个 quad 裁掉）：
     *   0 = projM × vendorView（按原厂注释的用法，实测全黑）
     *   1 = NDC 全屏拉伸（旧行为，能出画面，比例失真）
     *   2 = projM × 我们自己的相机（相机在视空间原点看 -z，quad 放在 z=-dist）★ 候选正解
     */
    private static volatile int sMvpMode = 2;

    private PhoneImu mPhoneImu;
    private GlassImu mGlassImu;
    private Button mImuBtn;
    private final float[] mQuat = new float[4];
    private final float[] mQuatConj = new float[4];
    private final float[] mRotM = new float[16];
    private final float[] mViewOut = new float[16];
    private final float[] mScreen2 = new float[2];
    private final float[] mViewTmp = new float[16];

    private TextView mLog;
    private final StringBuilder mTail = new StringBuilder();
    private volatile boolean mRunning;
    private Presentation mPresentation;
    private volatile boolean mStarted;
    /** 看门狗用：渲染线程当前卡在哪个 native 调用 + 已完成帧数。 */
    private volatile String mStage = "未开始";
    private volatile int mDoneFrames;
    /** 喂给运行时的 vsync 心跳。 */
    private VsyncFeeder mVsyncFeeder;
    /** 真实内容：视频 → OES → 眼睛 swapchain（null = 回退色块）。 */
    private VideoRenderer mVideo;
    /** 3D 桌面场景(档 A: 自研 DeskScene 搬到 hvapp32, 用华为 projM/合成器渲染)。 */
    private com.vrglass.hv32.desk.DeskScene mDesk;
    /** 运行时参数控制台（见 registerKnobs）。 */
    private DebugConsole mConsole;

    /** true = 输出到 app 内嵌窗（手机屏）；false = 输出到眼镜屏。 */
    private volatile boolean mAppSide;

    /** 根布局（内嵌窗要插进去）。 */
    private LinearLayout mRootLayout;
    /** 内嵌窗的 SurfaceView。 */
    private SurfaceView mAppSurface;
    /** 华为 NativeLib.init() 是否已成功过一次（每进程只允许一次）。 */
    private volatile boolean mInitDone;
    /** 头盔偏移注入是否已成功挂钩（GOT 槽拿到 + 值写入）。 */
    private volatile boolean mHelmetOk;

    /** 3DoF 手柄注入垫片是否已加载并解析出 rsm 符号（HV32-INJECT3DOF）。 */
    private volatile boolean mInject3DofOk;

    /** 厂商 3DoF 算法库 libctrl3dof.so 是否已加载并拿到接口表。 */
    private volatile boolean mC3dOk;
    /** 3DoF 手柄模块是否已 InitModule(7)+StartModule(7)。 */
    private volatile boolean mInject3DofStarted;
    /** 是否持续喂帧（真机在环时由 knob/回放驱动）。 */
    private static volatile boolean sInject3DofFeed;
    /**
     * 手柄 0x7A 帧喂入口：1=走官方 DataStorage::SaveCtrlInfo（原厂真正数据入口，
     * 默认）；0=走 ControllerThreeDoFState::PushCtrlInfo（旧直调，对照用）。
     */
    private static volatile int sFeedViaDataStorage = 1;
    /** 头盔偏移注入强度（%）：100 = 真值原样（默认），0 = 关闭，>100 = 放大做可见性对照。 */
    private static volatile int sHelmetPct = 100;
    /** 渲染链路抓取器：默认关（不影响渲染）。启动参数 --ez grab true 打开，或控制台 set grab 1。 */
    private static volatile boolean sGrabOn = false;
    private boolean mGrabOk;

    /** 眼镜 IMU → 厂商运行时（libWalleDev 设备链路）注入器是否已挂钩。 */
    private volatile boolean mPoseOk;
    /** 0=只探测（透传）1=注入（把 openDev 的 fd 换成我们喂帧的管道）。 */
    private static volatile int sPoseInject;
    /** 待办：在**渲染线程**上补调厂商 HxrHelmet::beginTracking（跨线程调会抢厂商锁死锁）。 */
    private static volatile int sHelmetBeginPending;
    /** 自动接入状态机：0=等开注入 1=等设备链路就绪 2=已补 beginTracking。 */
    private volatile int mAutoStage;
    private volatile int mAutoFrame;
    private volatile int mAutoIdleFrame;
    private volatile int mHelmetRetry;
    /** 相机改用厂商 pose 后打一次确认日志（见 buildEyeView 的 IMU_VENDOR 分支）。 */
    private volatile int mVendorCamLog;
    /** 厂商 pose 的旋转约定翻转（1=先取共轭再走同一条取逆，现场实测的正确方向）。 */
    private static volatile int sVendQInv = 1;
    /** 录制帧回放开关（眼镜不在时验数据路径用）。 */
    private static volatile int sReplayOn;
    private volatile int mReplayFrames;
    private volatile Thread mReplay;
    private Button mPoseBtn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        Button b = new Button(this);
        b.setText("启动眼镜渲染 (libxr_renderer)");
        b.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                start();
            }
        });
        root.addView(b, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 姿态源对切（运行时算 ↔ 自算）+ 回正
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        mImuBtn = new Button(this);
        mImuBtn.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                cycleImuSource();
            }
        });
        row.addView(mImuBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 2f));
        Button rec = new Button(this);
        rec.setText("回正");
        rec.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                log("回正: " + recenterImu());
            }
        });
        row.addView(rec, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 眼镜 IMU → 厂商自己的运行时（libWalleDev 设备链路）注入开关。
        // 开 = 把 WalleCommon::openDev 的 fd 换成我们的管道，帧=眼镜原始 60B HID 报文；
        // 关 = 探测/透传（看厂商自己那套在不存在的 /dev/hwvr1 上会怎么做）。
        mPoseBtn = new Button(this);
        mPoseBtn.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                log("IMU→厂商运行时: " + setPoseInject(sPoseInject != 0 ? 0 : 1)
                        + "  | " + poseStatus());
            }
        });
        root.addView(mPoseBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView sv = new ScrollView(this);
        mLog = new TextView(this);
        mLog.setTextColor(Color.GREEN);
        mLog.setTextSize(11f);
        mLog.setGravity(android.view.Gravity.START);
        sv.addView(mLog);
        root.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        mRootLayout = root;

        mAppSide = getIntent() != null && getIntent().getBooleanExtra("simdisplay", false);
        if (getIntent() != null && getIntent().hasExtra("rot")) {
            sRotGlasses = getIntent().getIntExtra("rot", sRotGlasses);
        }
        if (getIntent() != null && getIntent().hasExtra("roteye")) {
            sRotEye1Glasses = getIntent().getIntExtra("roteye", sRotEye1Glasses);
        }
        if (getIntent() != null && getIntent().hasExtra("grab")) {
            // 原厂渲染链路全参数抓取（写 files/grab.bin）。默认关。
            sGrabOn = getIntent().getBooleanExtra("grab", false);
        }
        if (getIntent() != null && getIntent().hasExtra("helmet")) {
            // 眼镜光学偏移注入强度（百分比，默认 100 = 华为机上读到的真值原样注入）。
            // 0 = 关闭注入（走厂商原输出，本机恒为全零）→ 唯一能做的 A/B 对照；
            // 放大（如 10000 = ×100）→ 把亚像素的偏移放大到肉眼可见，用于证明这 16B 真被消费。
            // ★ 必须走启动参数：该值在 NativeLib.init() 里的 createTextureAndGeometry() 只被消费
            //   一次，运行时改无效；而重启会把 native 默认恢复成"开"，对照留不到下一轮。
            sHelmetPct = getIntent().getIntExtra("helmet", 100);
        }
        log("onCreate pkg=" + getPackageName() + " abi32=" + isAbi32()
                + (mAppSide ? "  [强制 app 内嵌窗输出]" : ""));
        log("nativeLibraryDir=" + getApplicationInfo().nativeLibraryDir);
        dumpDisplays();

        // 读 /sdcard 里的视频需要运行时权限
        try {
            if (checkSelfPermission("android.permission.READ_MEDIA_VIDEO")
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        "android.permission.READ_MEDIA_VIDEO",
                        "android.permission.READ_EXTERNAL_STORAGE"}, 1001);
            }
        } catch (Throwable t) {
            log("申请权限异常(继续): " + t);
        }

        // ★ 默认自动启动：start() 自己判断「有眼镜 → 渲染到眼镜，没眼镜 → 退回 app 内嵌窗」，
        //   所以从桌面点图标直接打开也能出画面，不需要任何参数。
        refreshImuButton();
        refreshPoseButton();

        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                // ★ 让默认 IMU 源真正开始出数据：只设 sImuSource 而不调用 setImuSource，
                //   姿态会恒为单位四元数 —— 画面正确但完全不跟头，很容易被误判成"tracking 坏了"。
                try {
                    setImuSource(sImuSource);
                } catch (Throwable t) {
                    log("启动默认 IMU 源异常(继续): " + t);
                }
                start();
            }
        }, 600);
    }

    private static String isAbi32() {
        for (String s : android.os.Build.SUPPORTED_ABIS) {
            if ("armeabi-v7a".equals(s) || "armeabi".equals(s)) {
                return "yes(" + s + ")";
            }
        }
        return "no";
    }

    private void dumpDisplays() {
        DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        for (Display d : dm.getDisplays()) {
            log("display id=" + d.getDisplayId() + " name=" + d.getName()
                    + " " + d.getWidth() + "x" + d.getHeight()
                    + " state=" + d.getState() + " flags=" + d.getFlags());
        }
    }

    private void log(String s) {
        Log.i(TAG, s);
        if (mTail.length() > 6000) {
            mTail.delete(0, 3000);
        }
        mTail.append(s).append('\n');
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (mLog != null) {
                    mLog.setText(mTail.toString());
                }
            }
        });
    }

    /** 找眼镜屏：按名字命中，否则退回「宽度 ≥ 2000 的最大副屏」。 */
    private Display findGlassDisplay() {
        DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        Display best = null;
        for (Display d : dm.getDisplays()) {
            String n = String.valueOf(d.getName()).toUpperCase();
            if (n.contains("HUAWEI") || n.contains("AV03") || n.contains("CV10") || n.contains("HWV")) {
                return d;
            }
            if (best == null || d.getWidth() > best.getWidth()) {
                best = d;
            }
        }
        if (best != null && best.getWidth() >= 2000) {
            return best;
        }
        return null;
    }

    private void start() {
        if (mStarted) {
            log("已启动过，忽略重复调用");
            return;
        }

        if (mAppSide) {
            mStarted = true;
            log("== app 内嵌窗模式（--ez simdisplay true）：SurfaceView 放进本应用布局 ==");
            setupEmbeddedSurface();
            return;
        }

        Display glass = findGlassDisplay();
        if (glass == null) {
            log("未找到眼镜屏 → 退回 app 内嵌窗（无需任何参数）");
            mAppSide = true;
            mStarted = true;
            setupEmbeddedSurface();
            return;
        }
        mStarted = true;
        log("== 目标屏 id=" + glass.getDisplayId() + " name=" + glass.getName()
                + " " + glass.getWidth() + "x" + glass.getHeight());

        // ★ 折叠机折叠时内屏是竖屏窗口，Activity 镜像到眼镜屏会沿用竖屏几何
        //   （SF 里只有右侧一条）。给眼镜屏单独建 DisplayContext，
        //   Presentation 挂在该 context 上，它才按眼镜屏自己的 3200x1600 布局。
        Context glassCtx = createDisplayContext(glass);
        log("glassCtx=" + glassCtx.getResources().getConfiguration()
                + "  (density=" + glassCtx.getResources().getDisplayMetrics().densityDpi
                + " " + glassCtx.getResources().getDisplayMetrics().widthPixels
                + "x" + glassCtx.getResources().getDisplayMetrics().heightPixels + ")");
        mPresentation = new Presentation(glassCtx, glass);

        FrameLayout fl = new FrameLayout(this);
        SurfaceView sv = new SurfaceView(this);
        fl.addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mPresentation.setContentView(fl);
        attachSurfaceCallback(sv);
        mPresentation.show();
    }

    /**
     * app 内嵌窗：把 SurfaceView 加到 app 主布局（手机屏上可见）。
     *
     * 华为合成器的最终输出是 present 到我们交给它的 Surface，所以把 Surface 挂在手机屏上，
     * 输出就出现在手机屏里 —— 手机屏可以正常截图，判据从「口述颜色」变成「读像素」。
     */
    private void setupEmbeddedSurface() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (mAppSurface != null) {
                    return;
                }
                FrameLayout holder = new FrameLayout(MainActivity.this);
                holder.setBackgroundColor(Color.BLACK);
                SurfaceView sv = new SurfaceView(MainActivity.this);
                holder.addView(sv, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                mAppSurface = sv;
                if (mRootLayout != null) {
                    // ★ 几何对齐眼镜：眼镜屏 = 3200x1600 = 两眼各 1600x1600 正方形、整体 2:1。
                    //   窗口比例与真机不符时，任何「视口/占比」量测都会被宽高比污染。
                    int sw = getResources().getDisplayMetrics().widthPixels;
                    int sh = getResources().getDisplayMetrics().heightPixels;
                    int h = Math.min(sw / 2, (int) (sh * 0.45));
                    int w = h * 2;
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
                    lp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
                    mRootLayout.addView(holder, 2, lp);
                    log("内嵌显示窗已加入布局（" + w + "x" + h + "，每眼 " + h + "x" + h
                            + " 正方形，整体 2:1 —— 对齐眼镜 3200x1600）");
                }
                attachSurfaceCallback(sv);
            }
        });
    }

    /** SurfaceView 回调：创建即起渲染线程。两条路径共用。 */
    private void attachSurfaceCallback(final SurfaceView sv) {
        sv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                log("surfaceCreated " + holder.getSurface());
                // ★ 华为运行时 init() 每进程只能成功一次：Surface 重建后再 init 会返回 0。
                if (mInitDone) {
                    log("⚠️ Surface 已重建，但华为 init() 每进程只能一次 —— 无法把已有渲染接到新 Surface。"
                            + " 请重启 app（manifest 已加 configChanges，正常折叠不会再走到这里）");
                    return;
                }
                startRenderThread(holder);
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
                log("surfaceChanged " + w + "x" + h);
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                log("surfaceDestroyed -> " + (mInitDone ? "保持运行（等 Surface 回来）" : "stop"));
                if (!mInitDone) {
                    mRunning = false;
                }
            }
        });
    }

    /** 配置变化（折叠/旋转）：manifest 已声明 configChanges，这里只做记录与几何刷新。 */
    @Override
    public void onConfigurationChanged(android.content.res.Configuration cfg) {
        super.onConfigurationChanged(cfg);
        log("⚙️ onConfigurationChanged: " + cfg.screenWidthDp + "x" + cfg.screenHeightDp
                + "dp orient=" + cfg.orientation + " (Activity 未重建，渲染保持)");
        final ViewGroup.LayoutParams lp =
                (mAppSurface != null && mAppSurface.getParent() instanceof android.view.View)
                        ? ((android.view.View) mAppSurface.getParent()).getLayoutParams() : null;
        if (lp != null) {
            final int h = (int) (getResources().getDisplayMetrics().heightPixels * 0.45);
            if (lp.height != h) {
                lp.height = h;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        ((android.view.View) mAppSurface.getParent()).setLayoutParams(lp);
                        log("⚙️ 内嵌窗高度已重算 -> " + h + "px");
                    }
                });
            }
        }
    }

    private void startRenderThread(final SurfaceHolder holder) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    runRender(holder.getSurface());
                } catch (Throwable e) {
                    log("✗ FATAL " + Log.getStackTraceString(e));
                }
            }
        }, "hv32-render");
        t.start();
    }

    /** 控制台 state 用：一行运行状态。 */
    public String debugState() {
        return "frames=" + mDoneFrames + " stage=" + mStage
                + " out=" + (mAppSide ? "app内嵌窗" : "眼镜")
                + " rot=" + sRotGlasses + " roteye=" + sRotEye1Glasses
                + " helm=" + (mHelmetOk
                        ? HvHelmet.nativeEnabled() + "/" + HvHelmet.nativeOffsetCalls()
                        : "未装")
                + " imu=" + imuName(sImuSource) + " mvp=" + sMvpMode + " track=" + sTrackPush
                + " pose=" + poseStatus()
                + " i3d=" + inject3DofStatus()
                + " yaw=" + sImuYaw + " mnt=" + sImuMount + " roll=" + sImuRoll
                + " eyerollL=" + sEyeRollL + " eyerollR=" + sEyeRollR
                + " screen=" + sScreenFill
                + " video=" + (mVideo == null ? "无" : (mVideo.ok() ? mVideo.status() : "失败"))
                + " vsync=" + (mVsyncFeeder == null ? -1 : mVsyncFeeder.count());
    }

    /** 控制台参数：眼镜内容朝向 + 头盔偏移注入开关（唯一还需要现场 A/B 的两组）。 */
    /** 只加载 .so（不挂钩子）。返回是否加载成功。 */
    private boolean tryLoadGrab() {
        try {
            HvGrab.load(getApplicationInfo().nativeLibraryDir);
            return true;
        } catch (Throwable e) {
            log("✗ 抓取器 .so 加载失败: " + e);
            return false;
        }
    }

    /** 运行中即时安装钩子（幂等）。返回挂钩数，>0 = 成功。 */
    private int installGrab() {
        if (!HvGrab.loaded) {
            return -1;
        }
        try {
            java.io.File gf = new java.io.File(getFilesDir(), "grab.bin");
            int rc = HvGrab.nativeInstall(gf.getAbsolutePath());
            mGrabOk = rc > 0;
            HvGrab.nativeSetEnable(1);
            sGrabOn = true;
            log("渲染链路抓取器: 已安装 hooks=" + rc + " 文件=" + gf.getAbsolutePath());
            return rc;
        } catch (Throwable e) {
            log("✗ 抓取器安装失败: " + e);
            return -1;
        }
    }

    private void registerKnobs(DebugConsole dc) {
        dc.register("rot", new DebugConsole.Knob() {
            public String get() {
                return String.valueOf(sRotGlasses);
            }

            public String set(String v) {
                sRotGlasses = ((Integer.parseInt(v.trim()) % 360) + 360) % 360;
                applyRotation();
                return String.valueOf(sRotGlasses);
            }
        });
        dc.register("roteye", new DebugConsole.Knob() {
            public String get() {
                return String.valueOf(sRotEye1Glasses);
            }

            public String set(String v) {
                sRotEye1Glasses = ((Integer.parseInt(v.trim()) % 360) + 360) % 360;
                applyRotation();
                return String.valueOf(sRotEye1Glasses);
            }
        });
        dc.register("helmet", new DebugConsole.Knob() {
            public String get() {
                if (!mHelmetOk) {
                    return "未装（GOT 未挂钩）";
                }
                return HvHelmet.nativeEnabled() + " calls=" + HvHelmet.nativeOffsetCalls()
                        + " 强度=" + sHelmetPct + "% 真值=" + HvHelmet.REAL[0] + ","
                        + HvHelmet.REAL[1] + "," + HvHelmet.REAL[2] + "," + HvHelmet.REAL[3];
            }

            public String set(String v) {
                // helmet <百分比>: 100=真值原样(默认) 0=关闭注入(走厂商原输出) >100=放大(做可见性对照)。
                // ★ 真值只在 createTextureAndGeometry() 里被消费一次 → 改了通常要重启 app 才生效；
                //   而重启会把 native 默认恢复成"开"，所以真正的 A/B 对照要用启动参数
                //   `--ei helmet 0`（关闭）/`--ei helmet 10000`（×100 放大）。
                if (!mHelmetOk) {
                    return "ERR GOT 未挂钩";
                }
                int pct = Integer.parseInt(v.trim());
                sHelmetPct = pct;
                float k = pct / 100f;
                int rc = HvHelmet.nativeSetHelmetOffset(HvHelmet.REAL[0] * k, HvHelmet.REAL[1] * k,
                        HvHelmet.REAL[2] * k, HvHelmet.REAL[3] * k, pct != 0 ? 1 : 0);
                return "强度=" + pct + "% rc=" + rc + "（几何初始化时消费一次，通常需重启 app 生效）";
            }
        });
        // IMU → 厂商运行时（libWalleDev 设备链路）：0=只探测 1=注入（喂帧）
        dc.register("pose", new DebugConsole.Knob() {
            public String get() {
                return poseStatus();
            }

            public String set(String v) {
                return setPoseInject(Integer.parseInt(v.trim()));
            }
        });
        // ★ 3DoF 手柄链路注入（HV32-INJECT3DOF）：0=停并反初始化 1=启动模块并喂静止帧
        //   2=启动并持续喂正弦测试帧（验证姿态链路是否真的活了）。
        //   依据：厂商接收端 IMUPushThread→ControllerThreeDoFState::PushCtrlInfo(0x7A)。
        dc.register("i3d", new DebugConsole.Knob() {
            public String get() {
                return inject3DofStatus();
            }

            public String set(String v) {
                return setInject3Dof(Integer.parseInt(v.trim()));
            }
        });
        // 厂商 3DoF 算法库（路径 B：直接调库，不经 0x7A 帧）
        //   c3d 0        = 状态（实例/符号/接口表）
        //   c3d 1        = 取算法实例（需先 i3d 1 让 InitModule(7) 跑过）
        //   c3d 2        = 灌 1 帧静止重力（Z=+9.8）后调 Process，打印返回
        //   c3d 3        = dump 接口表到 logcat
        //   c3d 9        = 用静止帧连续灌 30 帧 + Process（预热）
        //   c3d 4        = 回读厂商姿态 GetCtrlPosture（判据：0=有效 -1=无效）
        dc.register("c3d", new DebugConsole.Knob() {
            public String get() {
                return c3dStatus();
            }

            public String set(String v) {
                int n = Integer.parseInt(v.trim());
                if (!mC3dOk) return "未装（libctrl3dof 未加载）";
                if (n == 0) return c3dStatus();
                if (n == 1) {
                    int r = Inject3DofNative.nativeC3dInstance();
                    Inject3DofNative.nativeC3dSelf();
                    return "nativeC3dInstance() -> " + r
                            + " self=0x" + Integer.toHexString(Inject3DofNative.nativeC3dSelf())
                            + (r == -2 ? "（实例为空：先执行 i3d 1）" : "");
                }
                if (n == 2) return c3dPushFixed(1);
                if (n == 3) {
                    int k = Inject3DofNative.nativeC3dDump();
                    return "已 dump " + k + " 项接口表到 logcat";
                }
                if (n == 4) return c3dDumpPostures();
                if (n == 9) return c3dPushFixed(30);
                if (n == 5) return c3dSpinTest();
                if (n == 6) return c3dReplayReal();
                if (n == 8) return c3dOutBufFull();
                if (n == 7) return c3dOutBuf();
                return "用法: c3d 0状态/1取实例/2灌1帧/3dump表/4扫姿态/5转动/6回放真实/7输出/8输出全/9灌30帧 + ctrl 0停1启";
            }
        });
        // ★ 渲染链路抓取器（jni/hvgrab.c）：grab 0=关 1=开 2=状态 3=清空并重开 5=导出
        //   ★ 默认不安装；set grab 1 会在运行中即时装上钩子（不需重启）。
        dc.register("grab", new DebugConsole.Knob() {
            public String get() {
                return mGrabOk ? ("开=" + (sGrabOn ? 1 : 0) + " " + HvGrab.status()) : "未装";
            }

            public String set(String v) {
                int n = Integer.parseInt(v.trim());
                if (n == 1 && !mGrabOk) {
                    /* 运行中即时安装 —— 不必重启 app */
                    int rc = installGrab();
                    return rc > 0 ? ("已装 hooks=" + rc + " " + HvGrab.status()) : "ERR 安装失败";
                }
                if (n == 1 && mGrabOk) {
                    /* ★ 幂等(2026-10-18): 已装时 set grab 1 不得重复 hook。
                     * GOT 换槽是不可逆的：第二次安装会把"真函数指针"读成我们自己的
                     * 包装函数，套成 my_mat4 -> my_mat4 自递归/断链，表现为计数冻结。
                     * 历史现场：install=12 -> 24 -> 36 -> 48，mat4 卡死在 20780。 */
                    return "已装(幂等跳过) " + HvGrab.status();
                }
                if (!mGrabOk) {
                    return "未安装（set grab 1 即时安装）";
                }
                if (n == 2) {
                    return HvGrab.status() + " | " + HvGrab.progStats();
                }
                if (n == 5) {
                    // 导出到 shell 可读的外部目录（/data/user/0 下 shell 进不去）
                    java.io.File out = new java.io.File(getExternalFilesDir(null), "grab.bin");
                    int bytes = HvGrab.nativeDumpTo(out.getAbsolutePath());
                    return "导出 " + bytes + " 字节 -> " + out.getAbsolutePath();
                }
                if (n == 0) {
                    HvGrab.nativeSetEnable(0);
                    HvGrab.nativeFlush();
                    sGrabOn = false;
                    return "关 " + HvGrab.status();
                }
                if (n == 3) {
                    /* ★ 只清计数与文件，不再重复安装 hook（见上一条的不可逆说明）。
                     * 需要真正重装时必须重启进程。 */
                    HvGrab.nativeSetEnable(1);
                    java.io.File gf = new java.io.File(getFilesDir(), "grab.bin");
                    gf.delete();
                    sGrabOn = true;
                    return "重开(仅清文件, hook 不重复安装) " + HvGrab.status();
                }
                if (n >= 10) {
                    return "stride=" + HvGrab.nativeSetMatStride(n);
                }
                HvGrab.nativeSetEnable(n);
                sGrabOn = n != 0;
                return "开=" + n + " " + HvGrab.status();
            }
        });
        // 手柄指针（华为 HVRLinePointer 契约）：ptr 0=关 1=开
        //   ★ 与"相机源"解耦：指针开着也不影响画面朝向
        dc.register("ptr", new DebugConsole.Knob() {
            public String get() {
                float qx = Inject3DofNative.nativeC3dOutF(2);
                float qy = Inject3DofNative.nativeC3dOutF(3);
                float qz = Inject3DofNative.nativeC3dOutF(4);
                float qw = Inject3DofNative.nativeC3dOutF(5);
                /* 由四元数直接算倾斜角，作为「accel 路径是否工作」的独立判据 */
                double pitch = Math.toDegrees(Math.asin(Math.max(-1, Math.min(1,
                        2 * (qw * qy - qz * qx)))));
                double roll = Math.toDegrees(Math.atan2(2 * (qw * qx + qy * qz),
                        1 - 2 * (qx * qx + qy * qy)));
                return (mPtrOn ? "开" : "关")
                        + " 方向=(" + fmt4(mPtrDir[0]) + "," + fmt4(mPtrDir[1]) + "," + fmt4(mPtrDir[2]) + ")"
                        + " 命中=" + (mPtrHit ? "是 uv=(" + fmt4(mPtrHitUV[0]) + "," + fmt4(mPtrHitUV[1]) + ")" : "否")
                        + "\n  手柄四元数=(" + fmt4(qx) + "," + fmt4(qy) + "," + fmt4(qz) + "," + fmt4(qw) + ")"
                        + " 倾斜 pitch=" + String.format(java.util.Locale.US, "%.1f", pitch)
                        + "° roll=" + String.format(java.util.Locale.US, "%.1f", roll) + "°"
                        + "\n  原始 acc=(" + mCtrlAx + "," + mCtrlAy + "," + mCtrlAz + ")"
                        + " mag=(" + mCtrlMx + "," + mCtrlMy + "," + mCtrlMz + ")"
                        + " 绘制=" + mPtrDrawn
                        + " 回正参考=" + (sCtrlRefValid ? "有" : "无");
            }

            public String set(String v) {
                mPtrOn = Integer.parseInt(v.trim()) != 0;
                return "手柄指针 = " + (mPtrOn ? "开" : "关");
            }
        });
        // 原厂手柄 API 探针：验证 HVR_Android_GetController* 能否直接调用
        dc.register("vapi", new DebugConsole.Knob() {
            public String get() {
                return "原厂手柄 API 探针（结果看 logcat HV32-PROBE-API）";
            }

            public String set(String v) {
                int r = Inject3DofNative.nativeProbeVendorApi();
                String s;
                switch (r) {
                    case 0:  s = "★ 可用！已找到有效 controller（详见 logcat）"; break;
                    case -1: s = "库/符号缺失"; break;
                    case -2: s = "根句柄为空 ⇒ 依赖华为系统服务，此路不通"; break;
                    case -3: s = "无有效 controller"; break;
                    default: s = "返回 " + r;
                }
                return "vapi = " + r + " : " + s;
            }
        });
        // 路 A：原厂初始化链探针（让 getControllerHandle 不再返回 NULL）
        dc.register("vinit", new DebugConsole.Knob() {
            public String get() {
                return "原厂初始化链探针（看 logcat HV32-PROBE-API）";
            }

            public String set(String v) {
                int r = Inject3DofNative.nativeProbeInitChain();
                return "vinit = " + r + (r == 0 ? " ★ 成功拿到句柄" : "（详见 logcat）");
            }
        });
        // 用原厂句柄读姿态（关键验证：能否拿到官方姿态/陀螺）
        dc.register("vpose", new DebugConsole.Knob() {
            public String get() {
                return "原厂句柄读姿态（看 logcat HV32-PROBE-API）";
            }

            public String set(String v) {
                int r = Inject3DofNative.nativeProbeReadPose();
                return "vpose = " + r + (r == 0 ? " ★ 读到 controller" : "（详见 logcat）");
            }
        });
        // 指针手感微调：ptmax <偏航度> <俯仰度>；ptsm <0..1 低通系数>
        dc.register("ptmax", new DebugConsole.Knob() {
            public String get() {
                return "偏航限幅=" + sPtrMaxYaw + "° 俯仰限幅=" + sPtrMaxPitch + "°";
            }

            public String set(String v) {
                String[] p = v.trim().split("\\s+");
                if (p.length >= 2) {
                    sPtrMaxYaw = Math.max(1, Math.min(89, Integer.parseInt(p[0])));
                    sPtrMaxPitch = Math.max(1, Math.min(89, Integer.parseInt(p[1])));
                }
                return get();
            }
        });
        dc.register("ptsm", new DebugConsole.Knob() {
            public String get() {
                return "低通系数=" + sPtrSmooth;
            }

            public String set(String v) {
                float f = Float.parseFloat(v.trim());
                sPtrSmooth = Math.max(0.02f, Math.min(1f, f));
                return get();
            }
        });
        // 指向前向轴映射（对应华为 m_ObjForwardDir）：0:+X 1:-X 2:+Y 3:-Y 4:+Z 5:-Z
        //   逐个扫，选"射线打在银幕上（命中 uv 在 0..1 且随手柄平滑移动）"的那个
        dc.register("ptaxis", new DebugConsole.Knob() {
            public String get() {
                return String.valueOf(PointerRenderer.AXIS)
                        + " 方向=(" + fmt4(mPtrDir[0]) + "," + fmt4(mPtrDir[1]) + "," + fmt4(mPtrDir[2]) + ")"
                        + " 命中=" + (mPtrHit ? "是 uv=(" + fmt4(mPtrHitUV[0]) + "," + fmt4(mPtrHitUV[1]) + ")" : "否");
            }

            public String set(String v) {
                PointerRenderer.setAxis(Integer.parseInt(v.trim()));
                return get();
            }
        });
        // 遥控器手柄 CF20 真实 BLE 接入 → 路径 B 厂商 3DoF 算法
        //   ctrl 0 = 停止；ctrl 1 = 启动（扫描→连接→订阅 ffb4a651→原始 20B 帧喂算法）
        //   依据：mouseapp 已验证的 VrController（UUID 622f5b2a / ffb4a651）
        dc.register("ctrl", new DebugConsole.Knob() {
            public String get() {
                return ctrlStatus();
            }

            public String set(String v) {
                return setCtrl(Integer.parseInt(v.trim()));
            }
        });
        // ★ 手柄 0x7A 帧喂入口切换：1=官方 DataStorage::SaveCtrlInfo（默认，原厂数据入口）
        //   0=ControllerThreeDoFState::PushCtrlInfo（旧直调，对照）。
        dc.register("feedds", new DebugConsole.Knob() {
            public String get() {
                return (sFeedViaDataStorage != 0 ? "官方DataStorage" : "旧PushCtrlInfo")
                        + " dsOk=" + Inject3DofNative.nativeDataStorageOk()
                        + " 眼镜帧已喂=" + mGlassRsmFrames;
            }

            public String set(String v) {
                sFeedViaDataStorage = Integer.parseInt(v.trim()) != 0 ? 1 : 0;
                return get();
            }
        });
        // 回放录制的真实帧（assets/imu.bin）：眼镜不在时验"喂帧→厂商解析→姿态活起来"
        dc.register("replay", new DebugConsole.Knob() {
            public String get() {
                return (mReplay == null ? "停" : "跑") + " 已喂=" + mReplayFrames + " 帧";
            }

            public String set(String v) {
                return replayRecorded(Integer.parseInt(v.trim()));
            }
        });
        // 激活厂商设备链路（现场两步走）：0=只在堆里扫实例（零风险）1=扫到后调 onStartGlass
        dc.register("activate", new DebugConsole.Knob() {            public String get() {
                return poseStatus();
            }

            public String set(String v) {
                return activatePose(Integer.parseInt(v.trim()));
            }
        });
        // ★ 补最后一道门：厂商 HxrHelmet::beginTracking（会话建立时调过一次，那时设备不在场）。
        //   先确保注入已开（设备在场），再 get/set 这个旋钮。
        dc.register("hxr", new DebugConsole.Knob() {
            public String get() {
                int n = HvPose.nativeHelmetFind();
                StringBuilder sb = new StringBuilder("HxrHelmet 候选=" + n);
                for (int i = 0; i < n && i < 4; i++) {
                    sb.append(" [").append(i).append("]=0x")
                            .append(Integer.toHexString(HvPose.nativeHelmetAt(i)));
                }
                return sb.append(" 已调用=").append(HvPose.nativeHelmetCalled()).toString();
            }

            public String set(String v) {
                int on = Integer.parseInt(v.trim());
                if (on == 0) {
                    return get();
                }
                if (sPoseInject == 0) {
                    return "先开注入（set pose 1），否则厂商仍认为眼镜不在场";
                }
                int n = HvPose.nativeHelmetFind();
                if (n <= 0) {
                    return "没找到 HxrHelmet 实例（候选=" + n + "）";
                }
                // ★ 真正的调用必须回到**厂商自己的线程**（渲染线程）：
                //   beginTracking 内部走 getHandle/getHelmetHandle，从控制台线程调会抢锁死锁
                //   （debuggerd 取证：NonPI::MutexLockWithTimeout ← HvrApiImp::getHelmetHandle）。
                sHelmetBeginPending = 1;
                return "候选=" + n + " 首个=0x" + Integer.toHexString(HvPose.nativeHelmetAt(0))
                        + "；已排到渲染线程调用（结果见日志）";
            }
        });
        dc.register("imu", new DebugConsole.Knob() {            public String get() {
                return imuName(sImuSource) + " mnt=" + sImuMount
                        + " phone=" + (mPhoneImu == null ? "-" : (mPhoneImu.samples() + "帧"))
                        + " glass=" + (mGlassImu == null ? "-" : mGlassImu.status());
            }

            public String set(String v) {
                // imu 0|1|2|3 —— 关 / 手机传感器 / 眼镜 IMU / 厂商姿态（与 app 按钮同一入口）
                int s = Integer.parseInt(v.trim());
                /* 手柄(4) 仍可用控制台切（调试），但会提示它不该当相机源 */
                setImuSource((s == IMU_PHONE || s == IMU_GLASS || s == IMU_VENDOR
                        || s == IMU_CTRL) ? s : IMU_OFF);
                if (s == IMU_CTRL) {
                    log("提醒: 手柄作相机源会把画面带出视野（绝对朝向）；"
                            + "正常用法是 set ptr 1 当指针");
                }
                return get();
            }
        });
        dc.register("recenter", new DebugConsole.Knob() {
            public String get() {
                return "任意值即执行回正";
            }

            public String set(String v) {
                return recenterImu();
            }
        });
        dc.register("imumount", new DebugConsole.Knob() {
            public String get() {
                return String.valueOf(sImuMount);
            }

            public String set(String v) {
                sImuMount = ((Integer.parseInt(v.trim()) % 360) + 360) % 360;
                return String.valueOf(sImuMount);
            }
        });
        dc.register("mvp", new DebugConsole.Knob() {
            public String get() {
                return sMvpMode + (sMvpMode == 0 ? " (projM×vendorView)"
                        : (sMvpMode == 1 ? " (NDC 拉伸)" : " (projM×自建相机)"));
            }

            public String set(String v) {
                int m = Integer.parseInt(v.trim());
                sMvpMode = (m >= 0 && m <= 2) ? m : 0;
                return get();
            }
        });
        dc.register("dist", new DebugConsole.Knob() {
            public String get() {
                return String.valueOf(sScreenDist);
            }

            public String set(String v) {
                // dist <米> —— 银幕距离，必须 < 厂商投影的远裁剪面（实测 far≈2.0）
                sScreenDist = Float.parseFloat(v.trim());
                return String.valueOf(sScreenDist);
            }
        });
        dc.register("track", new DebugConsole.Knob() {
            public String get() {
                return sTrackPush + " (0=关 1=推当前源 2=推固定值) started=" + mTrackStarted
                        + " fixedQ=" + sTrackQx + "," + sTrackQy + "," + sTrackQz + "," + sTrackQw;
            }

            public String set(String v) {
                sTrackPush = Integer.parseInt(v.trim());
                mTrackStarted = false;
                if (sTrackPush != 0) {
                    int av = HvSyncNative.nativeTrackAvailable();
                    int st = HvSyncNative.nativeTrackStart();
                    mTrackStarted = true;
                    return "push=" + sTrackPush + " available=" + av + " start=" + st;
                }
                return "push=0";
            }
        });
        dc.register("trackq", new DebugConsole.Knob() {
            public String get() {
                return sTrackQx + "," + sTrackQy + "," + sTrackQz + "," + sTrackQw;
            }

            public String set(String v) {
                String[] c = v.split(",");
                sTrackQx = Float.parseFloat(c[0]);
                sTrackQy = Float.parseFloat(c[1]);
                sTrackQz = Float.parseFloat(c[2]);
                sTrackQw = Float.parseFloat(c[3]);
                sTrackPush = 2;      // 设了固定值就切到固定值模式
                return get();
            }
        });
        // ★ 补最后一步：厂商 hvrInit(Activity)。
        //   hvrTrackingStart 的第一件事是查 libvrsdk 内那个 bool（HvrApi.cpp:432 "Not initialized"），
        //   唯一置 1 的地方是 hvrInit 尾部（0x43622 strb r1,[r6,#0]）。
        //   我们走 NativeLib.init → libxr_renderer 的 Xr 通道，这个 C 门面从未被调过 ⇒ 门恒关。
        //   在 UI 线程调用（SetCurrentActivity 要一个活着的 Activity 引用）。
        dc.register("hvinit", new DebugConsole.Knob() {
            public String get() {
                return "门=" + HvSyncNative.nativeHvrInitFlag()
                        + "（0=未初始化 → hvrTrackingStart 必返回 -1）";
            }

            public String set(String v) {
                final int on;
                try {
                    on = Integer.parseInt(v.trim());
                } catch (Throwable t) {
                    return "ERR 用法: set hvinit 1";
                }
                if (on == 0) {
                    return get();
                }
                runOnUiThread(new Runnable() {
                    public void run() {
                        int rc = HvSyncNative.nativeHvrInit(MainActivity.this);
                        int flag = HvSyncNative.nativeHvrInited();
                        log("★ 厂商 hvrInit(Activity) -> rc=" + rc + " 门→" + flag
                                + (flag == 1 ? "  ✓ 门已打开（再 set track 1 应 start=0）"
                                             : "  ✗ 门仍关（见 HV32-SYNC 日志）"));
                    }
                });
                return "已投递到 UI 线程调厂商 hvrInit（结果见日志，随后 get hvinit / set track 1）";
            }
        });
        // 厂商 pose 旋转约定：1=先取共轭（现场实测的正确方向，默认）0=直接用 conj(q)（旧行为）
        dc.register("vendq", new DebugConsole.Knob() {
            public String get() {
                return String.valueOf(sVendQInv)
                        + (sVendQInv != 0 ? "（先共轭：画面世界锚定，正确）"
                                          : "（旧方向：画面会跟着头跑）");
            }

            public String set(String v) {
                sVendQInv = Integer.parseInt(v.trim()) != 0 ? 1 : 0;
                mVendorCamLog = 0;
                return get();
            }
        });
        // 面板朝向补偿：每眼独立的 view 滚转。eyerollL/eyerollR 是正式名字，
        // eyeroll 保留为左眼（eye0）的别名，方便现场只调一只眼。
        dc.register("eyeroll", new DebugConsole.Knob() {
            public String get() {
                return String.valueOf(sEyeRollL);
            }

            public String set(String v) {
                sEyeRollL = ((Integer.parseInt(v.trim()) % 360) + 360) % 360;
                return String.valueOf(sEyeRollL);
            }
        });
        dc.register("eyerollL", new DebugConsole.Knob() {
            public String get() {
                return String.valueOf(sEyeRollL);
            }

            public String set(String v) {
                sEyeRollL = ((Integer.parseInt(v.trim()) % 360) + 360) % 360;
                return String.valueOf(sEyeRollL);
            }
        });
        dc.register("eyerollR", new DebugConsole.Knob() {
            public String get() {
                return String.valueOf(sEyeRollR);
            }

            public String set(String v) {
                sEyeRollR = ((Integer.parseInt(v.trim()) % 360) + 360) % 360;
                return String.valueOf(sEyeRollR);
            }
        });
        dc.register("imuroll", new DebugConsole.Knob() {
            public String get() {
                return String.valueOf(sImuRoll);
            }

            public String set(String v) {
                sImuRoll = ((Integer.parseInt(v.trim()) % 360) + 360) % 360;
                return String.valueOf(sImuRoll);
            }
        });
        dc.register("imuyaw", new DebugConsole.Knob() {
            public String get() {
                return String.valueOf(sImuYaw);
            }

            public String set(String v) {
                sImuYaw = ((Integer.parseInt(v.trim()) % 360) + 360) % 360;
                return String.valueOf(sImuYaw);
            }
        });
        dc.register("screen", new DebugConsole.Knob() {
            public String get() {
                return String.valueOf(sScreenFill);
            }

            public String set(String v) {
                sScreenFill = Float.parseFloat(v.trim());
                return String.valueOf(sScreenFill);
            }
        });
    }

    /**
     * ★ 内容朝向只作用于眼镜路径。
     *   输出到 app 内嵌窗时手机屏是普通横向显示，转任何角度都是错的，所以固定 0。
     */
    private void applyRotation() {
        if (mVideo == null) {
            return;
        }
        if (mAppSide) {
            mVideo.setRot(0);
            mVideo.setRotEye1(0);
        } else {
            mVideo.setRot(sRotGlasses);
            mVideo.setRotEye1(sRotEye1Glasses);
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    //  IMU：姿态源切换（按键/控制台）、回正、头姿 → view 矩阵
    // ══════════════════════════════════════════════════════════════════════

    private static String imuName(int src) {
        switch (src) {
            case IMU_PHONE: return "手机";
            case IMU_GLASS: return "眼镜";
            case IMU_CTRL: return "手柄";
            case IMU_VENDOR: return "厂商姿态";
            default: return "关";
        }
    }

    private void refreshImuButton() {
        if (mImuBtn == null) {
            return;
        }
        String who;
        if (sImuSource == IMU_VENDOR) {
            who = "运行时算（眼镜IMU喂回→厂商融合）";
        } else if (sImuSource == IMU_GLASS) {
            who = "自算（眼镜IMU→我们融合）";
        } else if (sImuSource == IMU_CTRL) {
            who = "手柄（厂商3DoF算法/路径B）";
        } else if (sImuSource == IMU_PHONE) {
            who = "手机传感器";
        } else {
            who = "关（静态，正对银幕）";
        }
        int n = (mPhoneImu == null) ? 0 : (int) mPhoneImu.samples();
        mImuBtn.setText("姿态源: " + who
                + (sImuSource == IMU_PHONE ? " " + n + "帧" : "")
                + "\n点击切换（关/手机/眼镜/厂商）");
    }

    /**
     * 按钮：在**两条有意义的姿态源**之间对切 —— 这就是要 A/B 的"两种方式"：
     *   ① 运行时算：眼镜 IMU 原始帧喂回厂商运行时（libWalleDev → 厂商融合/预测）→ 相机用它的 pose
     *   ② 自算    ：同一份眼镜 IMU，我们自己解算（Mahony）→ 相机用我们的四元数
     * 两者共用同一条数据链（reader 常开、注入常开），**只有"谁在算姿态"不同**，所以画面差异
     * 直接反映两套融合/预测的差别（含厂商 ATW 用的是它自己那份姿态这一点）。
     * 按钮按「关 → 手机 → 眼镜 → 厂商姿态」循环；眼镜未插时跳过眼镜那一档。
     * 手机源是离机调试的主力（眼镜不在手边时唯一能让画面跟头的源）。
     */
    private void cycleImuSource() {
        /* ★ 四态循环：关 → 手机 → 眼镜 → 厂商姿态 → 关
         *
         * 手机 IMU 是**离机调试的主力源**（眼镜不在手边时唯一能让画面跟头的东西），
         * 之前只留在控制台里，页面上没入口 —— 现场每次都要连 shell 才能开，这次补上。
         * 眼镜没插时自动跳过「眼镜」那一档，避免点了没反应。
         *
         * 手柄 IMU_CTRL 仍**不在**循环里 —— 按华为 VR 桌面契约
         * （HVRLinePointer 与 HVRCamCore 是两套互不接管的组件），
         * 手柄只驱动**指针**，不接管相机；调试仍可用控制台 `set imu 4`。 */
        int next = IMU_OFF;
        switch (sImuSource) {
            case IMU_OFF:
                next = IMU_PHONE;
                break;
            case IMU_PHONE:
                next = glassPresent() ? IMU_GLASS : IMU_VENDOR;
                break;
            case IMU_GLASS:
                next = IMU_VENDOR;
                break;
            default:
                next = IMU_OFF;
                break;
        }
        setImuSource(next);
    }

    /** 眼镜是否插着（GlassImu 已找到 HID 设备）。 */
    private boolean glassPresent() {
        return mGlassImu != null && mGlassImu.found();
    }

    private void refreshPoseButton() {
        if (mPoseBtn == null) {
            return;
        }
        if (!mPoseOk) {
            mPoseBtn.setText("IMU→厂商运行时: 未装");
        } else {
            mPoseBtn.setText(sPoseInject != 0 ? "IMU→厂商运行时: 开（点击关）"
                    : "IMU→厂商运行时: 关（点击开）");
        }
    }

    /**
     * 切换"眼镜 IMU 喂回厂商运行时"。
     * 开 = 把 WalleCommon::openDev 的 fd 换成我们的管道 + 把眼镜原始 60B 报文喂进去；
     * 关 = 回到探测/透传（厂商自己那套，本机本来就没有设备）。
     */
    private String setPoseInject(int on) {
        if (!mPoseOk) {
            return "未装（libWalleDev 未挂钩）";
        }
        sPoseInject = on != 0 ? 1 : 0;
        String r;
        if (sPoseInject != 0) {
            int fd = HvPose.openFeed();
            HvPose.nativeSetMode(1);
            // 帧管道就绪后再激活厂商设备链路（顺序不能反：openDev 会立刻拿 fd）
            int act = HvPose.nativeActivate();
            r = "已开: 喂帧 fd=" + fd + " 激活=" + act
                    + (fd >= 0 ? "（帧=眼镜原始 60B HID 报文）" : " ✗ 建管道失败");
        } else {
            HvPose.nativeSetMode(0);
            HvPose.closeFeed();
            r = "已关（探测/透传）";
        }
        refreshPoseButton();
        return r;
    }

    /**
     * 自动把**真实眼镜数据**接进厂商运行时（在渲染线程节拍上跑，不依赖手动旋钮）。
     *
     * 三步（每步的时序都是现场实测出来的，别合并）：
     *   ① 会话建好、渲染稳定（≈600 帧）后开注入 —— 只能在 init 之后开：init 前让厂商
     *      认为"设备在场"会让它的渲染初始化走另一条分支，随后
     *      ImageBuffer::genFrame ← HxrSwapchain::acquireImage 空函数指针 SIGSEGV（实测）。
     *   ② 等 ≈4s：厂商自己的 ThreadLoop 会按 ~0.65s 周期重试 open("/dev/hwvr1")，
     *      拿到我们的管道后走完 HID 握手（GFEATURE 4/80/4/16 + SFEATURE 5）才开始吃帧；
     *      beginTracking 的第三道门（helmet available）要等这条链路真的活起来。
     *   ③ 补调厂商 HxrHelmet::beginTracking（会话建立时它调过一次且失败了，不会重试）。
     *      失败由 eye 循环里退回本状态机重试。
     */
    private void autoChain(int frame) {
        if (mAutoStage == 0) {
            if (!mPoseOk || frame < 600) {
                return;
            }
            // 没有眼镜时**不要**自动接入：注入会把"设备在场"做给厂商，但没有任何 IMU 帧，
            // 厂商 tracking 起来后无数据可比"压根没设备"更糟。插上后会自动接（每 ~5s 复查一次）。
            if (!glassesAttached()) {
                if (frame - mAutoIdleFrame > 300) {
                    mAutoIdleFrame = frame;
                    log("   等眼镜插入（12d1:107E）后再自动接入厂商运行时");
                }
                return;
            }
            if (sPoseInject == 0) {
                int fd = HvPose.openFeed();
                HvPose.nativeSetMode(1);
                sPoseInject = 1;
                refreshPoseButton();
                log("★ 自动接入① 已开注入 fd=" + fd + "（等厂商设备链路 openDev → 握手 → 吃帧）");
            }
            mAutoStage = 1;
            mAutoFrame = frame;
            return;
        }
        if (mAutoStage == 1) {
            if (frame - mAutoFrame < 240) {          // ≈4s @60fps
                return;
            }
            if (HvPose.nativeHelmetFind() <= 0) {
                log("   等厂商构造 HxrHelmet（构造函数钩子还没抓到实例）—— ~4s 后再看");
                mAutoFrame = frame;
                return;
            }
            sHelmetBeginPending = 1;                 // 交给 eye 循环在渲染线程上调用
            mAutoStage = 2;
            return;
        }
        // mAutoStage == 2：等 eye 循环里的调用结果；失败会把状态退回 1 重试
    }

    /** 眼镜（12d1:107E）是否插着 —— 自动接入的前提。 */
    private boolean glassesAttached() {
        try {
            android.hardware.usb.UsbManager um =
                    (android.hardware.usb.UsbManager) getSystemService(USB_SERVICE);
            return um != null && ImuReader.findDevice(um) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 只扫描/扫描并调用厂商 onStartGlass（控制台现场用；0=只扫描 1=扫描后调用）。 */    private String activatePose(int call) {
        if (!mPoseOk) {
            return "未装（libWalleDev 未挂钩）";
        }
        int n = HvPose.nativeCandidates();
        StringBuilder sb = new StringBuilder("候选实例=" + n);
        for (int i = 0; i < n && i < 4; i++) {
            sb.append(" [").append(i).append("]=0x")
                    .append(Integer.toHexString(HvPose.nativeCandidateAt(i)));
        }
        if (call != 0 && n > 0) {
            sb.append(" → 调用=").append(HvPose.nativeActivate());
        }
        return sb.toString();
    }

    /** 注入器状态一行（控制台/状态栏用）。 */
    /**
     * 3DoF 手柄链路注入（HV32-INJECT3DOF）。
     *
     * <p>方向修正：不再从 BLE 抓到的 20 字节 notify 反推帧格式 —— 那是手柄端压缩后的
     * 产物，不是厂商接收端要的帧。改为照厂商<b>收数据的代码</b>喂：rsm 的
     * {@code IMUPushThread::ThreadLoop → ControllerThreeDoFState::PushCtrlInfo(0x7A 帧)}。
     *
     * <p>注入三步（全在进程内）：{@code InitModule(7) → StartModule(7) → PushCtrlInfo(&frame)}。
     * 注意接收端有 ~20 帧预热计数，前若干帧被静默丢弃属正常。
     *
     * @param mode 0=停并反初始化；1=启动并喂静止帧；2=启动并持续喂正弦测试帧
     */
    private String setInject3Dof(int mode) {
        if (!mInject3DofOk) {
            return "垫片未就绪（见 HV32-INJECT3DOF 日志）";
        }
        if (mode == 0) {
            sInject3DofFeed = false;
            int rc = Inject3DofNative.nativeStop();
            mInject3DofStarted = false;
            return "已停 rc=" + rc + " 累计帧=" + Inject3DofNative.nativeFramesPushed();
        }
        int rc = Inject3DofNative.nativeStart();
        if (rc != 0) {
            return "nativeStart 失败 rc=" + rc + "（见 HV32-INJECT3DOF 日志）";
        }
        mInject3DofStarted = true;
        if (mode == 1) {
            sInject3DofFeed = false;
            // 静止帧：accel = +1g 在 Y（原始计数按厂商系数 0.0047884 反推：
            // 9.80665 m/s² 若按 g 计则 1.0 → raw = 1.0/0.0047884 ≈ 209）
            int[] n = pushTestFrames(1, true);
            return "已启动 + 静止帧 " + n[0] + " 帧（预热期 " + Inject3DofNative.WARMUP_FRAMES
                    + " 帧会被丢）累计=" + Inject3DofNative.nativeFramesPushed();
        }
        sInject3DofFeed = true;
        Thread t = new Thread(new Runnable() {
            public void run() {
                feedSineLoop();
            }
        }, "i3d-feed");
        t.start();
        return "已启动 + 正弦测试帧线程（" + t.getName() + "）";
    }

    /**
     * 厂商帧内时间戳是 **u32 大端 µs**，且 CreateVControlInfo 会 /1e6 转秒。
     * elapsedRealtimeNanos()/1000 早就超过 2^31（约 35 分钟就溢出），
     * 直接 (int) 会变负数 → 大端写出后接收端当成巨大值 → 时间戳判据失配。
     * 这里取「自本进程启动起的 µs」并且只用低 31 位，保证单调且非负。
     */
    private long mI3dT0Us = -1;

    private int nextI3dTs(int i) {
        if (mI3dT0Us < 0) {
            mI3dT0Us = android.os.SystemClock.elapsedRealtimeNanos() / 1000L;
        }
        long us = (android.os.SystemClock.elapsedRealtimeNanos() / 1000L) - mI3dT0Us;
        // 保底单调：至少每帧 +10000µs（100Hz），并限制在 2^31-1 内
        long v = us + (long) i * 10000L;
        return (int) (v & 0x7FFFFFFFL);
    }

    /** 推 n 帧静止帧（可选带轻微正弦便于观察）。返回 {实际帧数}。 */
    private int[] pushTestFrames(int n, boolean still) {
        for (int i = 0; i < n; i++) {
            int ts = nextI3dTs(i);
            double ph = i * 0.05;
            int ax = still ? 0 : (int) (2000 * Math.sin(ph));
            int ay = still ? 209 : (int) (2000 * Math.cos(ph));   // ≈1g
            int az = 0;
            int gx = still ? 0 : (int) (1500 * Math.sin(ph * 1.3));
            int gy = still ? 0 : (int) (1500 * Math.cos(ph * 0.7));
            int gz = still ? 0 : (int) (800 * Math.sin(ph * 0.4));
            Inject3DofNative.nativePushSample(ts, ax, ay, az, gx, gy, gz,
                    32767, 32767, 32767, 0, 0);
        }
        return new int[]{n};
    }

    /** 持续喂正弦帧（~100Hz），直到 sInject3DofFeed 被置 false。 */
    private void feedSineLoop() {
        long i = 0;
        while (sInject3DofFeed) {
            double ph = i * 0.05;
            Inject3DofNative.nativePushSample(nextI3dTs(0),
                    (int) (2000 * Math.sin(ph)), (int) (2000 * Math.cos(ph)), 0,
                    (int) (1500 * Math.sin(ph * 1.3)), (int) (1500 * Math.cos(ph * 0.7)),
                    (int) (800 * Math.sin(ph * 0.4)),
                    32767, 32767, 32767, 0, 0);
            i++;
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                break;
            }
        }
        log("i3d 喂帧线程退出，共 " + i + " 帧");
    }

    private String inject3DofStatus() {
        if (!mInject3DofOk) {
            return "未装（垫片加载或符号解析失败）";
        }
        return (mInject3DofStarted ? (sInject3DofFeed ? "喂帧中" : "已启动") : "已解析未启动")
                + " sym=" + Inject3DofNative.nativeSymOk()
                + " init=" + Inject3DofNative.nativeInited()
                + " start=" + Inject3DofNative.nativeStarted()
                + " 帧=" + Inject3DofNative.nativeFramesPushed()
                + " 预热=" + Inject3DofNative.WARMUP_FRAMES
                + " c3d=" + (mC3dOk
                        ? ("0x" + Integer.toHexString(Inject3DofNative.nativeC3dIface()))
                        : "未装");
    }

    /* ================= 路径 B：直接调厂商 3DoF 算法库 ================= */

    private String c3dStatus() {
        if (!mC3dOk) {
            return "未装（libctrl3dof 未加载）";
        }
        return "原始帧 a=(" + mCtrlAx + "," + mCtrlAy + "," + mCtrlAz + ")"
                + " m=(" + mCtrlMx + "," + mCtrlMy + "," + mCtrlMz + ")"
                + " | iface=0x" + Integer.toHexString(Inject3DofNative.nativeC3dIface())
                + " self=0x" + Integer.toHexString(Inject3DofNative.nativeC3dSelf())
                + " initFn=0x" + Integer.toHexString(Inject3DofNative.nativeC3dInitFn())
                + " | " + caliHookStatus();
    }

    /**
     * 路径 B 实测：灌静止重力帧（Z=+9.8 m/s²，其余 0），走厂商
     * <pre>ctrl3Dof::PushSensorData(this, event)</pre>
     * 换算与融合全部由库完成。返回各步结果，便于定位卡在哪一步。
     */
    private String c3dPushFixed(int count) {
        int inst = Inject3DofNative.nativeC3dInstance();
        if (inst != 0) {
            return "取实例失败 " + inst + "（实例为空时先执行 i3d 1）";
        }
        int last = 0;
        long t0 = System.nanoTime();
        for (int i = 0; i < count; i++) {
            last = Inject3DofNative.nativeC3dPush(
                    0x30, 0.01f,
                    0f, 0f, 9.8f,            // 加速度 m/s²：静止平放，Z 轴受重力
                    0.1f, 0.2f, 0.3f,        // 陀螺 rad/s：给一点点转动，看是否被积分
                    0f, 0f, 0f);
        }
        int proc = Inject3DofNative.nativeC3dProcess(0x30, 0.01f);
        float calAx = Inject3DofNative.nativeC3dEventAt(0x0c);
        float calAy = Inject3DofNative.nativeC3dEventAt(0x10);
        float calAz = Inject3DofNative.nativeC3dEventAt(0x14);
        long dtUs = (System.nanoTime() - t0) / 1000;
        return "灌 " + count + " 帧 push->" + last
                + " process->" + proc
                + " 标定后acc=(" + fmt4(calAx) + "," + fmt4(calAy) + "," + fmt4(calAz) + ")"
                + " 用时=" + dtUs + "us"
                + " self=0x" + Integer.toHexString(Inject3DofNative.nativeC3dSelf());
    }

    private static String fmt4(float f) {
        return String.format(java.util.Locale.US, "%.4f", f);
    }

    /**
     * 回放**真实遥控器 20B 帧**（assets/ctrl20b.bin，15286 帧，来自 HCI 抓包）喂进路径 B。
     *
     * <p>与合成正弦的根本区别：这是设备真实读数（加速度模长均值 30874、计数器 ≈1000/帧
     * 即 100Hz、含真实噪声与微动），能真正检验厂商算法。
     *
     * <p>帧内的物理量归属（用静止段判据从 15286 帧实测确认）：
     * <pre>
     *   [0]    = 0xC0 常量
     *   [2..7] = 加速度 s16×3（模长均值 30874，固定；方向变化中位 0.008°/帧 = 静止）
     *   [8..13]= 磁力计 s16×3（90.1% 静止帧里 |B| 均值仍为 501，**不是**陀螺）
     *   [18..19]= 大端计数器（相邻差 ≈1000 → 99.7Hz，14 帧处回绕 = 真实连续流）
     * </pre>
     * 即 20B 帧**不含陀螺** —— 这与厂商库里有
     * {@code Sensor_fusion::geomagnetic_rotation_vector_AM}（Accel+Mag，无需陀螺）
     * 互相印证：遥控器手柄走的就是 AM 融合路径。
     *
     * <p>量纲：加速度 × 0.004788403864949942（=9.80665/2048，实测自 rsm CreateVControlInfo）。
     */
    private String c3dReplayReal() {
        int inst = Inject3DofNative.nativeC3dInstance();
        if (inst != 0) {
            return "取实例失败 " + inst + "（先执行 i3d 1）";
        }
        java.io.InputStream in = null;
        try {
            in = getAssets().open("ctrl20b.bin");
            byte[] frame = new byte[20];
            Inject3DofNative.nativeResetImu();
            final float ACC = 0.004788403864949942f;
            int n = 0;
            float t = 0f;
            float dt = 0.01f;                 // 100Hz
            int lastAcc = 0;
            while (true) {
                int got = 0;
                while (got < 20) {
                    int r = in.read(frame, got, 20 - got);
                    if (r < 0) {
                        break;
                    }
                    got += r;
                }
                if (got < 20) {
                    break;
                }
                int ax = s16(frame, 2), ay = s16(frame, 4), az = s16(frame, 6);
                int mx = s16(frame, 8), my = s16(frame, 10), mz = s16(frame, 12);
                t += dt;
                Inject3DofNative.nativeC3dPush(
                        0x30, dt,
                        ax * ACC, ay * ACC, az * ACC,
                        0f, 0f, 0f,               // 真实帧无陀螺，据实测不臆造
                        mx, my, mz);
                Inject3DofNative.nativeC3dProcess(0x30, t);
                if (n == 0) {
                    lastAcc = az;
                }
                n++;
            }
            int r = Inject3DofNative.nativeReadPosture(1);
            return "回放真实帧 " + n + " 帧(100Hz, dt=" + dt + "s)"
                    + " -> " + r
                    + " quat=(" + fmt4(Inject3DofNative.nativePostureAt(4)) + ","
                    + fmt4(Inject3DofNative.nativePostureAt(5)) + ","
                    + fmt4(Inject3DofNative.nativePostureAt(6)) + ","
                    + fmt4(Inject3DofNative.nativePostureAt(7)) + ")"
                    + " |q|=" + fmt4((float) Math.sqrt(
                        Math.pow(Inject3DofNative.nativePostureAt(4), 2)
                      + Math.pow(Inject3DofNative.nativePostureAt(5), 2)
                      + Math.pow(Inject3DofNative.nativePostureAt(6), 2)
                      + Math.pow(Inject3DofNative.nativePostureAt(7), 2)));
        } catch (Throwable e) {
            return "回放失败: " + e;
        } finally {
            try {
                if (in != null) {
                    in.close();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static int s16(byte[] b, int o) {
        return (short) ((b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8));
    }

    /** 小端 float 读取（60B 眼镜帧里的 accel/gyro/mag 都是 float LE）。 */
    private static float f32le(byte[] b, int o) {
        int v = (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8)
                | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);
        return java.lang.Float.intBitsToFloat(v);
    }

    /**
     * ★ 把眼镜 60B HID 帧（含陀螺）喂进 rsm 的 3DoF 手柄融合器（官方 DataStorage 通道）。
     *
     * <p>这是对齐原厂跟手手感的关键：原厂 rsm 吃的那帧是「眼镜 HID 60B」，同时含
     * accel(g) + gyro(°/s) + mag(µT) + 按键；而 CF20 蓝牙 ffb4 帧只有 accel+mag、无陀螺，
     * 快速转动必然跟不上（这就是「位移达不到原厂效果」的物理根因）。
     *
     * <p>60B 帧字段（ImuReader/GlassImu 实测）：
     * <pre>
     *   [8..11]  sampleTime u32 ns
     *   [16..27] accel xyz  float g       (f32le @ 16/20/24)
     *   [32..43] gyro  xyz  float °/s     (f32le @ 32/36/40)
     *   [48..59] mag   xyz  float µT      (f32le @ 48/52/56)
     * </pre>
     * 转成 rsm 0x7A 帧期望的原始计数：
     *   accel: 2048 LSB/g      → count = g × 2048
     *   gyro : 0.12207 °/s/LSB → count = (°/s) / 0.12207 = (°/s) × 8.192
     *   mag  : u16 中值 32767  → count = µT × 10.24 + 32767
     */
    private void feedGlassToRsm(byte[] b) {
        if (b == null || b.length < 60 || !mInject3DofStarted) {
            return;
        }
        if (sFeedViaDataStorage == 0 || Inject3DofNative.nativeDataStorageOk() == 0) {
            // 只在官方通道可用时喂；否则让蓝牙链路自己喂（避免双源打架）
            return;
        }
        float agx = f32le(b, 16), agy = f32le(b, 20), agz = f32le(b, 24);
        float gx = f32le(b, 32), gy = f32le(b, 36), gz = f32le(b, 40);
        float mx = f32le(b, 48), my = f32le(b, 52), mz = f32le(b, 56);

        int ax = (int) (agx * 2048f);
        int ayi = (int) (agy * 2048f);
        int az = (int) (agz * 2048f);
        int gxi = (int) (gx * 8.192f);
        int gyi = (int) (gy * 8.192f);
        int gzi = (int) (gz * 8.192f);
        int mxu = (int) (mx * 10.24f) + 32767;
        int myu = (int) (my * 10.24f) + 32767;
        int mzu = (int) (mz * 10.24f) + 32767;
        if (mxu < 0) mxu = 0; if (mxu > 65535) mxu = 65535;
        if (myu < 0) myu = 0; if (myu > 65535) myu = 65535;
        if (mzu < 0) mzu = 0; if (mzu > 65535) mzu = 65535;

        /* 时间戳：用眼镜帧的 sampleTime（ns）→ µs，保证单调且与帧节奏一致 */
        long sample = (b[8] & 0xFFL) | (b[9] & 0xFFL) << 8
                | (b[10] & 0xFFL) << 16 | (b[11] & 0xFFL) << 24;
        int tsUs = (int) (sample / 1000L);   // ns → µs

        Inject3DofNative.nativeSaveCtrlInfo(tsUs,
                ax, ayi, az,
                gxi, gyi, gzi,               // ★ 有陀螺 —— 原厂帧才有的字段
                mxu, myu, mzu,
                0, 1);
        mGlassRsmFrames++;
        /* ★ 喂完眼镜帧立即刷新指针方向（读 rsm 融合器 GetCtrlPosture 姿态）。
         * 之前指针只挂在蓝牙 onRaw 回调上，眼镜帧喂进 DataStorage 了但指针不动。 */
        if (mPtrOn) {
            updatePtrFromCtrl();
        }
    }

    private volatile long mGlassRsmFrames;

    /**
     * 完整打印算法输出记录（48 字节，两条独立分支）。
     *
     * <p>依据 {@code ctrl3Dof::Process}：type==0x30 分支写 {@code +0x00} 起
     * （头 [0]=0x30、[4]=2，值在 +0x08/+0x0c/+0x10/+0x14）；其它 type 写 {@code +0x18} 起
     * （头 [0x18]=0x31、[0x1c]=2，值在 +0x20/+0x24/+0x28/+0x2c）。
     */
    private String c3dOutBufFull() {
        int p = Inject3DofNative.nativeC3dOutPtr();
        if (p == 0) {
            return "输出缓冲为空";
        }
        StringBuilder sb = new StringBuilder("输出记录 @0x" + Integer.toHexString(p));
        sb.append("\n  0x30分支(+0x00): [0]=")
          .append(Integer.toHexString(Inject3DofNative.nativeC3dOutB(0)))
          .append(" [4]=").append(Inject3DofNative.nativeC3dOutB(4))
          .append("  val(+8,+c,+10,+14)=(")
          .append(fmt4(Inject3DofNative.nativeC3dOutF(2))).append(",")
          .append(fmt4(Inject3DofNative.nativeC3dOutF(3))).append(",")
          .append(fmt4(Inject3DofNative.nativeC3dOutF(4))).append(",")
          .append(fmt4(Inject3DofNative.nativeC3dOutF(5))).append(")");
        sb.append("\n  0x31分支(+0x18): [0x18]=")
          .append(Integer.toHexString(Inject3DofNative.nativeC3dOutB(0x18)))
          .append(" [0x1c]=").append(Inject3DofNative.nativeC3dOutB(0x1c))
          .append("  val(+20,+24,+28,+2c)=(")
          .append(fmt4(Inject3DofNative.nativeC3dOutF(8))).append(",")
          .append(fmt4(Inject3DofNative.nativeC3dOutF(9))).append(",")
          .append(fmt4(Inject3DofNative.nativeC3dOutF(10))).append(",")
          .append(fmt4(Inject3DofNative.nativeC3dOutF(11))).append(")");
        return sb.toString();
    }

    /**
     * 读**算法库自己的输出缓冲**（self+0x38C，绕开 rsm 的融合器回读）。
     *
     * <p>判据依据 {@code ctrl3Dof::Process @0xfa74}：每次成功 Process 都会写
     * {@code [0]=0x30}、{@code [4]=2}。所以：
     * <ul>
     *   <li>{@code [0]==0x30 && [4]==2} ⇒ 算法**确实执行过解算**并产出记录</li>
     *   <li>若全 0 ⇒ Process 里的融合分支被跳过（{@code fa50: cmp r0,#0; beq fa74}）</li>
     * </ul>
     */
    private String c3dOutBuf() {
        int p = Inject3DofNative.nativeC3dOutPtr();
        int cap = Inject3DofNative.nativeC3dOutCap();
        if (p == 0) {
            return "输出缓冲为空（self 未取？先 i3d 1 再 c3d 1）";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("输出缓冲 @0x").append(Integer.toHexString(p))
          .append(" 容量=").append(cap)
          .append("\n  头 8 字节: ");
        for (int i = 0; i < 8; i++) {
            sb.append(String.format(java.util.Locale.US, "%02x ", Inject3DofNative.nativeC3dOutB(i)));
        }
        sb.append("\n  [0]=0x").append(Integer.toHexString(Inject3DofNative.nativeC3dOutB(0)))
          .append("  [4]=").append(Inject3DofNative.nativeC3dOutB(4))
          .append("  [8]=").append(Integer.toHexString(Inject3DofNative.nativeC3dOutB(8)))
          .append("\n  floats[0..7]: ");
        for (int i = 0; i < 8; i++) {
            sb.append(fmt4(Inject3DofNative.nativeC3dOutF(i))).append(" ");
        }
        sb.append("\n  floats[8..15]: ");
        for (int i = 8; i < 16; i++) {
            sb.append(fmt4(Inject3DofNative.nativeC3dOutF(i))).append(" ");
        }
        return sb.toString();
    }

    /**
     * 扫描 GetCtrlPosture 的各个 id —— 确认哪一个才是**手柄**、哪一个只是头显。
     *
     * <p>依据 rsm `GetCtrlPosture @0x75f4c`：记录索引 = `(id-1)`，stride 84，
     * `记录[+4] == 0xFF` 判无效。融合结果来自 `PostureFusion::Fusion`，
     * 里面同时含头显与手柄，**两者是不同的记录**。所以固定读 id=1 很可能
     * 一直读的是头显（本机头显无数据 ⇒ 恒为单位四元数）。
     */
    private String c3dDumpPostures() {
        StringBuilder sb = new StringBuilder("姿态记录扫描（每行 = 一个 id）:");
        for (int id = 1; id <= 4; id++) {
            int r = Inject3DofNative.nativeReadPosture(id);
            sb.append("\n  id=").append(id).append(" -> ").append(r)
              .append("  quat=(")
              .append(fmt4(Inject3DofNative.nativePostureAt(4))).append(",")
              .append(fmt4(Inject3DofNative.nativePostureAt(5))).append(",")
              .append(fmt4(Inject3DofNative.nativePostureAt(6))).append(",")
              .append(fmt4(Inject3DofNative.nativePostureAt(7))).append(")");
        }
        return sb.toString();
    }

    /**
     * 转动敏感性测试 —— 回答「姿态对转动是否敏感」这个一直悬着的问题。
     *
     * <p><b>关键</b>：{@code ctrl3Dof::Process(char type, float t)} 的第 2 参不是 dt，
     * 而是**必须单调递增的时间戳（秒）**。依据反汇编 @0xfa00：
     * <pre>
     *   fa28: vldr  s0, [r4, #900]   ; 上次时间戳
     *   fa2c: vcmpe.f32 s0, s16      ; 与本次比较
     *   fa34: bge   fba8             ; 上次 >= 本次 ⇒ 报错并跳过（不积分）
     *   fa3c: vstr  s16, [r4, #900]  ; 否则更新并继续
     * </pre>
     * 传恒定值会让第 2 帧起全部被守卫挡掉 —— 这是先前的测试 bug。
     *
     * <p>灌入恒定角速度（绕 Z 轴 1.0 rad/s，共 100 帧、每帧 10ms），
     * 理论应积分出约 1.0 rad 转角，四元数向 (0,0,sin0.5,cos0.5)≈(0,0,0.479,0.878) 靠近。
     */
    private String c3dSpinTest() {
        int inst = Inject3DofNative.nativeC3dInstance();
        if (inst != 0) {
            return "取实例失败 " + inst + "（先执行 i3d 1）";
        }
        float[] rates = {0.5f, 1.0f, 2.0f};
        StringBuilder sb = new StringBuilder("受控扫描（各 100 帧 × 0.01s，绕 Z 输入，读算法自身输出）：");
        float prev = -1f;
        boolean mono = true;
        for (int k = 0; k < rates.length; k++) {
            Inject3DofNative.nativeResetImu();
            float wz = rates[k];
            /* ★ 时间戳必须**大于库内已存值**（self+0x384，跨命令累积）。
             * 用真实时钟作基准，且每轮偏移 10s 保证严格递增。 */
            float t = (float) (System.nanoTime() / 1e9) + k * 10f;
            int ok = 0;
            for (int i = 0; i < 100; i++) {
                t += 0.01f;
                /* ★ 先写 event+0x08 时间戳（微秒级整数）：PushSensorData 会把它
                 *   写进算法缓冲 +0x24，先前该字段恒 0。 */
                Inject3DofNative.nativeC3dSetTs((int) (t * 1000000f));
                Inject3DofNative.nativeC3dPush(0x30, 0.01f,
                        0f, 0f, 9.8f, 0f, 0f, wz, 0f, 0f, 0f);
                if (Inject3DofNative.nativeC3dProcess(0x30, t) == 1) {
                    ok++;
                }
            }
            float qx = Inject3DofNative.nativeC3dOutF(2);
            float qy = Inject3DofNative.nativeC3dOutF(3);
            float qz = Inject3DofNative.nativeC3dOutF(4);
            float qw = Inject3DofNative.nativeC3dOutF(5);
            sb.append(String.format(java.util.Locale.US,
                "\n     [实时] 0x30通道 q=(%.4f,%.4f,%.4f,%.4f)  0x31通道 q31=(%.4f,%.4f,%.4f,%.4f)",
                qx, qy, qz, qw,
                Inject3DofNative.nativeC3dOutF(8), Inject3DofNative.nativeC3dOutF(9),
                Inject3DofNative.nativeC3dOutF(10), Inject3DofNative.nativeC3dOutF(11)));
            float n = (float) Math.sqrt(qx * qx + qy * qy + qz * qz + qw * qw);
            float deg = (n > 0.5f)
                    ? (float) Math.toDegrees(2 * Math.acos(Math.min(1, Math.abs(qw / n)))) : -1f;
            if (deg > 0 && deg <= prev) {
                mono = false;
            }
            prev = deg;
            sb.append(String.format(java.util.Locale.US,
                "\n  ωz=%.2f 理论=%.1f° 实测=%.1f° ok=%d/100 q=(%.4f,%.4f,%.4f,%.4f) |q|=%.3f",
                wz, Math.toDegrees(wz * 0.01 * 100), deg, ok, qx, qy, qz, qw, n));
        }
        sb.append(mono ? "\n  ★ 输出随输入角速度单调增 ⇒ 算法在真积分" : "\n  非单调，需继续查");
        return sb.toString();
    }

    /* ================= 标定文件重定向（路径 B 的 caliPara 补齐） ================= */

    /**
     * 把厂商**原版** {@code assets/vrglass.xml} 解到私有可写目录，并让 rsm 的
     * {@code fopen("/SlamXml/vrglass.xml")} 落到这份副本上。
     *
     * <p>为什么需要：rsm 的 {@code GetPackageExternelPath()} 反射调 Java
     * {@code getPackageExternalPath} 返回 null，于是标定路径退化成绝对路径
     * {@code /SlamXml/vrglass.xml}；而本机 {@code /} 是 erofs 只读，放不进去，
     * 厂商日志于是报 {@code Read Slam Xml error}，{@code caliPara} 全零。
     *
     * <p>这里只补「文件在哪」，标定数值一个不改 —— 用的就是华为 SDK 自带的
     * {@code assets/vrglass.xml}（md5 fbf5bd442fc776b8d9b4de6bf3fdfd9c）。
     */
    private void installCaliHook() {
        try {
            java.io.File dst = new java.io.File(getFilesDir(), "SlamXml/vrglass.xml");
            java.io.File dir = dst.getParentFile();
            if (dir != null && !dir.exists() && !dir.mkdirs()) {
                log("✗ 标定目录创建失败: " + dir);
                return;
            }
            java.io.InputStream in = getAssets().open("vrglass.xml");
            java.io.FileOutputStream out = new java.io.FileOutputStream(dst);
            byte[] buf = new byte[8192];
            int n;
            long total = 0;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
            }
            out.close();
            in.close();
            String path = dst.getAbsolutePath();
            Inject3DofNative.nativeSetCaliPath(path);
            int rc = Inject3DofNative.nativeInstallCaliHook();
            log("标定重定向: " + total + " 字节 -> " + path
                    + "  hook=" + (rc == 0 ? "已装" : ("失败 " + rc)));
        } catch (Throwable t) {
            log("✗ 标定重定向失败: " + t);
        }
    }

    private String caliHookStatus() {
        return "重定向命中=" + Inject3DofNative.nativeCaliHits()
                + " 文件=" + Inject3DofNative.nativeCaliPath();
    }
    /**
     * 手柄回正：把当前绝对朝向记为参考，指针归到"正前方"。
     *
     * <p>对应华为 {@code RecenterCanvas} / {@code HVR_Android_ResetControllerCenter} 语义。
     * **独立于相机源** —— 指针与相机是两套。
     */
    private String recenterCtrl() {
        float qx = Inject3DofNative.nativeC3dOutF(2);
        float qy = Inject3DofNative.nativeC3dOutF(3);
        float qz = Inject3DofNative.nativeC3dOutF(4);
        float qw = Inject3DofNative.nativeC3dOutF(5);
        float n = (float) Math.sqrt(qx*qx + qy*qy + qz*qz + qw*qw);
        if (n > 0.5f) {
            sCtrlRefQ[0] = qx / n;
            sCtrlRefQ[1] = qy / n;
            sCtrlRefQ[2] = qz / n;
            sCtrlRefQ[3] = qw / n;
            sCtrlRefValid = true;
            mPtrDir[0] = 0f;
            mPtrDir[1] = 0f;
            mPtrDir[2] = -1f;
            return "手柄已回正（当前朝向 = 巨幕正前方，指针归中）";
        }
        return "手柄无有效姿态，无法回正（先 set ctrl 1 并等出帧）";
    }

    /* ================= 手柄指针（华为 HVRLinePointer 契约） ================= */

    /**
     * 画手柄指针：从手柄位置沿姿态前向发出射线，命中银幕处画光标。
     *
     * <p>对应华为 VR 桌面的 {@code HVRLinePointer}：
     * {@code UpdateLineRenderPosition()}（射线）+
     * {@code ShowCircle()} / {@code ReticleController}（光标）+
     * {@code RaycastAll()} → {@code m_PointerIntersection}（命中）。
     *
     * <p>关键：本函数**只画指针，不碰相机**。相机由头显姿态驱动，
     * 因此手柄怎么指都不会让银幕出视野（这正是此前把手柄当相机源的病根）。
     */
    private void drawCtrlPointer(float[] projM, float[] viewM,
                                 float halfW, float halfH, int eye) {
        if (!mPtrOn) {
            return;
        }
        if (mPtr == null) {
            mPtr = new PointerRenderer();
            if (!mPtr.init()) {
                log("手柄指针: shader 编译失败，已关闭");
                mPtr = null;
                mPtrOn = false;
                return;
            }
            log("手柄指针: 渲染器已就绪");
        }
        /* 射线起点：手持位置。相机在原点、银幕在 z=-dist，
         * 手柄取右下方一点（右手习惯），与华为"手臂延伸"语义一致。 */
        float[] org = {0.12f, -0.14f, 0f};
        float[] dir = {mPtrDir[0], mPtrDir[1], mPtrDir[2]};
        float[] end = {
                org[0] + dir[0] * PointerRenderer.MAX_LEN,
                org[1] + dir[1] * PointerRenderer.MAX_LEN,
                org[2] + dir[2] * PointerRenderer.MAX_LEN};
        /* 命中则射线止于命中点（华为同样把线拉到交点） */
        float[] hit = new float[3];
        boolean plane = PointerRenderer.hitPoint(org, dir, sScreenDist, hit);
        /* ★ 只有**落在银幕矩形内**才算命中。
         * 先前 bug：只要与银幕所在平面相交就把 mPtrHit 置真，
         * 而 uv 仅在矩形内才更新 ⇒ ray 打在矩形外时 uv 是陈旧值，
         * 导致 `get ptr` 永远显示同一个 uv（实测卡在 (0.9976,0.0210)）。 */
        boolean inRect = plane && PointerRenderer.raycastScreen(
                org, dir, halfW, halfH, sScreenDist, mPtrHitUV);
        mPtrHit = inRect;
        if (plane) {
            /* 射线止于交点，即使打在矩形外（视觉上更直观，与华为一致） */
            end[0] = hit[0];
            end[1] = hit[1];
            end[2] = hit[2];
        } else {
            mPtrHitUV[0] = -1f;      // 明确标"未命中"，不冒充旧值
            mPtrHitUV[1] = -1f;
        }
        boolean h = inRect;
        /* 射线：淡青色（对应华为 line_render 渐变） */
        mPtr.drawRay(projM, viewM, org, end, 0.35f, 0.85f, 1.0f, 1.0f);
        /* 端点光标：命中银幕 → 亮黄；未命中 → 暗灰（对应 ShowCircle 显隐语义） */
        if (h) {
            mPtr.drawCursor(projM, viewM, hit, 0.02f, 1.0f, 0.85f, 0.2f, 1.0f);
        }
        if (eye == 0 && (mPtrDrawn % 120) == 0) {
            log("手柄指针 #" + mPtrDrawn + " dir=(" + fmt4(dir[0]) + "," + fmt4(dir[1])
                    + "," + fmt4(dir[2]) + ") 命中=" + (h ? "是 uv=(" + fmt4(mPtrHitUV[0])
                    + "," + fmt4(mPtrHitUV[1]) + ")" : "否"));
        }
        mPtrDrawn++;
    }

    private volatile long mPtrDrawn;

    /* 指针手感参数（对应华为 m_PointerTiltAngle / 限幅语义） */
    private static final int  PTR_MAX_YAW_DEG   = 40;    // 偏航限幅
    private static final int  PTR_MAX_PITCH_DEG = 30;    // 俯仰限幅
    private static final float PTR_SMOOTH       = 0.35f; // 低通系数

    /** 控制台 micro-tune：ptmax y p / ptsm v */
    private static volatile int sPtrMaxYaw = PTR_MAX_YAW_DEG;
    private static volatile int sPtrMaxPitch = PTR_MAX_PITCH_DEG;
    private static volatile float sPtrSmooth = PTR_SMOOTH;

    /* ================= 遥控器手柄 CF20：真实 BLE → 路径 B ================= */

    private volatile boolean mCtrlOn;
    private volatile long mCtrlFrames;      // 收到的原始 20B 帧数
    private volatile long mCtrlPushed;      // 已喂给算法的帧数
    private volatile String mCtrlState = "未启动";
    private volatile float mCtrlLastQuat;   // 最近一次算法输出（诊断）
    private volatile float mCtrlTsBase = -1f;  // 库内时间戳基准
    private volatile float mCtrlTs = 0f;       // 当前单调时间戳
    private volatile int mCtrlLastCnt = 0;     // 上一帧计数器
    private volatile int mCtrlAx, mCtrlAy, mCtrlAz;   // 最近一帧加速度原始计数
    private volatile int mCtrlMx, mCtrlMy, mCtrlMz;   // 最近一帧磁力计原始计数
    private volatile long mCtrlProcOk = 0;         // Process 放行次数（返回 1）
    private volatile long mCtrlProcBlocked = 0;    // Process 被时间戳守卫挡掉次数

    private String ctrlStatus() {
        return mCtrlState
                + " 收帧=" + mCtrlFrames
                + " 喂算法=" + mCtrlPushed
                + " rsm帧=" + mRsmFrames
                + " 放行=" + mCtrlProcOk
                + " 挡=" + mCtrlProcBlocked
                + (mCtrlOn ? " [运行]" : " [停]");
    }

    /**
     * 启动/停止遥控器真实链路。
     *
     * <p>链路：BLE 扫描 → 连接 CF20 → 订阅 {@code ffb4a651} → 20B 原始帧
     * → {@link VrController.RawListener} → 路径 B 的
     * {@code ctrl3Dof::PushSensorData}。
     *
     * <p>20B 帧字段（本轮用 15286 帧实测确认，与 mouseapp 结论一致）：
     * {@code [2..7]}=加速度 s16×3、{@code [8..13]}=磁力计 s16×3（**不是陀螺**）、
     * {@code [18..19]} 大端计数器（100Hz）。故走厂商的 **AM（Accel+Mag）融合**。
     */
    private String setCtrl(int on) {
        if (on == 0) {
            mCtrlOn = false;
            mCtrlState = "已停止";
            VrController.clearRawListeners();
            VrController.stop();
            return ctrlStatus();
        }
        if (mCtrlOn) {
            return "已在运行：" + ctrlStatus();
        }
        if (!ensureBlePermission()) {
            return "缺蓝牙权限（BLUETOOTH_CONNECT/SCAN），已弹窗，请授权后重试";
        }
        mCtrlTsBase = -1f;
        mCtrlTs = 0f;
        mCtrlProcOk = 0;
        mCtrlProcBlocked = 0;
        /* ★ 手柄启动即开指针（这才是手柄在 VR 里的正常用法），
         *   而**不**去改动相机源。 */
        mPtrOn = true;
        log("手柄启动 → 指针已自动开启（相机源不变）");
        VrController.addRawListener(new VrController.RawListener() {
            public void onRaw(byte[] f20) {
                mCtrlFrames++;
                if (mCtrlPushed < 3 || (mCtrlPushed % 500) == 0) {
                    log("手柄原始帧 #" + mCtrlPushed + " " + bytesToHex(f20));
                }
                pushCtrlFrameToVendor(f20);
                /* ★ 由手柄姿态更新指针方向（对应华为 m_ObjForwardDir 映射）。
                 *   注意：只更新**指针**，不碰相机 —— 相机仍由头显驱动。 */
                updatePtrFromCtrl();
                mCtrlPushed++;
            }
        });
        VrController.start(this, new VrController.Listener() {
            public void onButton(int bit, boolean down) { }
            public void onTouch(int x, int y, boolean contact) { }
            public void onTilt(float pitch, float roll, float yaw) { }
            public void onBattery(int pct) { }
            public void onState(String s) { mCtrlState = s; log("手柄: " + s); }
        });
        mCtrlOn = true;
        mCtrlState = "启动中（扫描…）";
        return ctrlStatus();
    }

    /** 把一帧真实 20B 手柄数据喂给厂商 3DoF 算法（路径 B）。 */
    private void pushCtrlFrameToVendor(byte[] b) {
        if (b == null || b.length < 20 || !mC3dOk) {
            return;
        }
        // 加速度：库内会自行 ÷9.8，故这里给 m/s²（用 rsm 实测系数换算）
        final float ACC = 0.004788403864949942f;
        float ax = s16(b, 2) * ACC;
        float ay = s16(b, 4) * ACC;
        float az = s16(b, 6) * ACC;
        // 磁力计：库内只做标定旋转，单位不敏感，给原始计数
        float mx = s16(b, 8);
        float my = s16(b, 10);
        float mz = s16(b, 12);
        /* ★ 时间戳必须**大于库内已存值**（self+0x384），否则
         * Process @0xfa28 的 `vcmpe; bge` 守卫会永远跳过、输出冻结。
         * 先前直接用帧计数器 cnt*0.01（≤655），而库内已存 ~132322，
         * 所以每一帧都被挡掉 —— 这才是「输出不变」的真正根因。
         * 作法：首次以库内值为基准，其后按 100Hz 单调递增；
         * 同时用帧计数器做微调，保证与真实采样节奏一致。 */
        int cnt = ((b[18] & 0xFF) << 8) | (b[19] & 0xFF);
        mCtrlAx = s16(b, 2); mCtrlAy = s16(b, 4); mCtrlAz = s16(b, 6);
        mCtrlMx = s16(b, 8); mCtrlMy = s16(b, 10); mCtrlMz = s16(b, 12);
        if (mCtrlTsBase < 0f) {
            mCtrlTsBase = Inject3DofNative.nativeC3dGetTs();
            if (mCtrlTsBase < 0f) mCtrlTsBase = 0f;
            mCtrlTs = mCtrlTsBase;
            mCtrlLastCnt = cnt;
            log("手柄时间戳基准 = " + mCtrlTsBase + "（库内已存值）");
        }
        // 计数器差分（15bit 回绕感知）→ 秒；异常时退回固定 10ms
        int dc = (cnt - mCtrlLastCnt) & 0x7FFF;
        mCtrlLastCnt = cnt;
        float step = (dc > 0 && dc < 4000) ? (dc * 1e-4f) : 0.01f;
        mCtrlTs += step;
        Inject3DofNative.nativeC3dSetTs((int) (mCtrlTs * 1000000f));
        Inject3DofNative.nativeC3dPush(0x30, 0.01f,
                ax, ay, az,
                0f, 0f, 0f,          // 真实帧无陀螺（实测确认）
                mx, my, mz);
        int pr = Inject3DofNative.nativeC3dProcess(0x30, mCtrlTs);
        if (pr == 1) {
            mCtrlProcOk++;
        } else {
            mCtrlProcBlocked++;
        }
        /* ★ 同时把同一份真实数据推进 rsm 的 0x7A 帧链路（PushCtrlInfo）。
         * 原因：rsm 的 GetPosture @0xc0b16 要求两个使能位
         *   +0x1C（StartModule(7) 置）与 +0x1D
         * 而 +0x1D 只在 RuntimeTool::CreateVControlInfo @0x94e1a（收到有效帧）时才置。
         * 只走路径B直调库 ⇒ +0x1D 永远为 0 ⇒ GetCtrlPosture 恒返回单位四元数。
         * 这里把真实帧同时喂给两条链路，让 rsm 的融合器也活起来。 */
        pushRealFrameToRsm(b, mx, my, mz);
    }

    /**
     * 把真实 20B 帧换算成 rsm 的 0x7A 帧并推送（打开 +0x1D 使能位）。
     *
     * <p>0x7A 帧记录里的字段是**原始计数**，由 rsm 的
     * {@code RuntimeTool::CreateVControlInfo @0x94c9c} 自行换算：
     * <pre>
     *   加速度 ×0.004788403864949942（2048 LSB/g）
     *   陀螺   ×0.0021305279806256294
     *   磁力计 u16，(v-32767)/1024*100
     * </pre>
     * 20B 帧的加速度是 1g≈32650 的计数，换算到 2048 LSB/g 量程：
     * {@code a_rsm = a_20b × 2048 / 32650}。
     * 磁力计 20B 是 s16 有符号，转 rsm 期望的 u16（中值 32767）。
     */
    private void pushRealFrameToRsm(byte[] b, float mx, float my, float mz) {
        final float K = 2048f / 32650f;          // 量程换算
        int ax = (int) (s16(b, 2) * K);
        int ay = (int) (s16(b, 4) * K);
        int az = (int) (s16(b, 6) * K);
        int ux = (int) (s16(b, 8)) + 32767;
        int uy = (int) (s16(b, 10)) + 32767;
        int uz = (int) (s16(b, 12)) + 32767;
        if (ux < 0) ux = 0; if (ux > 65535) ux = 65535;
        if (uy < 0) uy = 0; if (uy > 65535) uy = 65535;
        if (uz < 0) uz = 0; if (uz > 65535) uz = 65535;
        int ts = (int) (mCtrlTs * 1000000f);
        /* ★ tsScale(帧+0x48) 传给库内做 out+0x00 的缩放因子。
         * CreateVControlInfo: if(frame[0x48]!=0) out = (ts/1e6)*(float)frame[0x48];
         *                     else out = ts/1e6
         * 原传 0 会让时间戳走 else 分支（等于 1 倍），此处显式传 1 更明确。 */
        if (sFeedViaDataStorage != 0 && Inject3DofNative.nativeDataStorageOk() != 0) {
            /* ★ 走官方 DataStorage::SaveCtrlInfo —— 原厂数据入口，多一层
             * CreateVControlInfo 解析 + VControlState 缓存 + µs→s 时间戳换算。 */
            Inject3DofNative.nativeSaveCtrlInfo(ts,
                    ax, ay, az,
                    0, 0, 0,                 // 20B 帧无陀螺（见 Ffb4FrameParser 实测）
                    ux, uy, uz,
                    0, 1);
        } else {
            Inject3DofNative.nativePushSample(ts,
                    ax, ay, az,
                    0, 0, 0,
                    ux, uy, uz,
                    0, 1);
        }
        mRsmFrames++;
    }

    private volatile long mRsmFrames;

    /**
     * 由手柄姿态更新指针方向（对应华为 {@code m_ObjForwardDir} 映射）。
     *
     * <p>★ 用**相对回正参考**的姿态：手柄绝对朝向毫无意义（开机在哪就指哪），
     * 必须相对"回正时的手柄姿态"。这与华为
     * {@code GetControllerRelativeOrientation} 的做法一致。
     */
    private void updatePtrFromCtrl() {
        float qx, qy, qz, qw;
        /* ★ 优先读官方融合器姿态（rsm GetCtrlPosture），这才是原厂指针吃的姿态；
         * 只有官方通道不可用时才退回 ctrl3Dof 算法库直算输出（旧路径）。 */
        if (sFeedViaDataStorage != 0 && Inject3DofNative.nativeDataStorageOk() != 0) {
            int rc = Inject3DofNative.nativeReadPosture(1);   // id=1 = 3DoF 手柄
            if (rc == 0) {
                qx = Inject3DofNative.nativePostureAt(4);
                qy = Inject3DofNative.nativePostureAt(5);
                qz = Inject3DofNative.nativePostureAt(6);
                qw = Inject3DofNative.nativePostureAt(7);
            } else {
                /* 融合器还没出有效姿态（预热/未喂帧），退回直算路径兜底 */
                qx = Inject3DofNative.nativeC3dOutF(2);
                qy = Inject3DofNative.nativeC3dOutF(3);
                qz = Inject3DofNative.nativeC3dOutF(4);
                qw = Inject3DofNative.nativeC3dOutF(5);
            }
        } else {
            qx = Inject3DofNative.nativeC3dOutF(2);
            qy = Inject3DofNative.nativeC3dOutF(3);
            qz = Inject3DofNative.nativeC3dOutF(4);
            qw = Inject3DofNative.nativeC3dOutF(5);
        }
        float n = (float) Math.sqrt(qx*qx + qy*qy + qz*qz + qw*qw);
        if (n < 0.5f) {
            return;
        }
        qx /= n; qy /= n; qz /= n; qw /= n;
        if (!sCtrlRefValid) {
            sCtrlRefQ[0] = qx; sCtrlRefQ[1] = qy;
            sCtrlRefQ[2] = qz; sCtrlRefQ[3] = qw;
            sCtrlRefValid = true;
        }
        /* q_rel = conj(ref) * q —— 相对回正参考 */
        float rx = sCtrlRefQ[0], ry = sCtrlRefQ[1], rz = sCtrlRefQ[2], rw = sCtrlRefQ[3];
        float[] qrel = new float[4];
        qrel[0] = rw*qx - rx*qw - ry*qz + rz*qy;
        qrel[1] = rw*qy + rx*qz - ry*qw - rz*qx;
        qrel[2] = rw*qz - rx*qy + ry*qx - rz*qw;
        qrel[3] = rw*qw + rx*qx + ry*qy + rz*qz;
        mPtrQx = qrel[0]; mPtrQy = qrel[1]; mPtrQz = qrel[2]; mPtrQw = qrel[3];

        /* 取局部前向轴 → 世界方向 */
        float[] d = new float[3];
        PointerRenderer.dirFromQuat(qrel, d);

        /* ★ 角度限幅（对应华为 m_PointerTiltAngle）：把方向分解为 偏航/俯仰，
         * 各自限幅后再合回。实测用户画横向 8 字时俯仰跨度达 52°，
         * 不限幅会让指针直接偏出银幕（一直"命中=否"）。 */
        double yaw = Math.atan2(d[0], -d[2]);
        double pitch = Math.asin(Math.max(-1, Math.min(1, d[1])));
        final double MAX_YAW = Math.toRadians(sPtrMaxYaw);
        final double MAX_PITCH = Math.toRadians(sPtrMaxPitch);
        yaw = Math.max(-MAX_YAW, Math.min(MAX_YAW, yaw));
        pitch = Math.max(-MAX_PITCH, Math.min(MAX_PITCH, pitch));
        float cy = (float) Math.cos(yaw), sy = (float) Math.sin(yaw);
        float cp = (float) Math.cos(pitch), sp = (float) Math.sin(pitch);
        float nx = sy * cp, ny = sp, nz = -cy * cp;

        /* ★ 低通（指数平滑）：抑制磁力计噪声导致的指针抖动 */
        float a = sPtrSmooth;
        mPtrDir[0] = mPtrDir[0] * (1 - a) + nx * a;
        mPtrDir[1] = mPtrDir[1] * (1 - a) + ny * a;
        mPtrDir[2] = mPtrDir[2] * (1 - a) + nz * a;
        float nn = (float) Math.sqrt(mPtrDir[0]*mPtrDir[0]
                + mPtrDir[1]*mPtrDir[1] + mPtrDir[2]*mPtrDir[2]);
        if (nn > 1e-6f) {
            mPtrDir[0] /= nn; mPtrDir[1] /= nn; mPtrDir[2] /= nn;
        }
    }

    private boolean ensureBlePermission() {
        if (android.os.Build.VERSION.SDK_INT < 31) {
            return true;
        }
        String[] need = {"android.permission.BLUETOOTH_CONNECT",
                         "android.permission.BLUETOOTH_SCAN"};
        java.util.List<String> miss = new java.util.ArrayList<String>();
        for (String p : need) {
            if (checkSelfPermission(p) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                miss.add(p);
            }
        }
        if (!miss.isEmpty()) {
            requestPermissions(miss.toArray(new String[0]), 4711);
            return false;
        }
        return true;
    }

    private static String bytesToHex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b.length && i < 20; i++) {
            sb.append(String.format(java.util.Locale.US, "%02x", b[i]));
        }
        return sb.toString();
    }

    private String poseStatus() {
        if (!mPoseOk) {
            return "未装";
        }
        return (sPoseInject != 0 ? "注入" : "探测")
                + " opens=" + HvPose.nativeOpens()
                + " hwvr=" + HvPose.nativeHwvrOpens()
                + " read=" + HvPose.nativeReads()
                + " ioctl=" + HvPose.nativeIoctls()
                + " 帧=" + HvPose.nativeFrames()
                + " 存活=" + HvPose.nativeMemsets()
                + " 激活=" + HvPose.nativeCalled()
                + " 回放=" + mReplayFrames;
    }

    /**
     * 回放**录制的真实帧**（assets/imu.bin = 12d1:107E 的原始 60B HID 报文）喂给注入器。
     * 用途：眼镜不在时也能验证"喂帧 → 厂商解析 → 姿态活起来"这条数据路径。
     * 节奏 50Hz（约等于厂商 poll 20ms 的消费速度），帧内时间戳保持原始值不动。
     */
    private String replayRecorded(int on) {
        if (on == 0) {
            sReplayOn = 0;
            return "回放停止（已喂 " + mReplayFrames + " 帧）";
        }
        if (sPoseInject == 0) {
            return "先开注入（set pose 1），否则喂进去没人读";
        }
        sReplayOn = 1;
        if (mReplay != null) {
            return "回放中（已喂 " + mReplayFrames + " 帧）";
        }
        Thread t = new Thread(new Runnable() {
            public void run() {
                java.io.InputStream in = null;
                try {
                    in = getAssets().open("imu.bin");
                    byte[] f = new byte[60];
                    while (sReplayOn != 0) {
                        int got = 0;
                        while (got < 60) {
                            int r = in.read(f, got, 60 - got);
                            if (r < 0) {
                                break;
                            }
                            got += r;
                        }
                        if (got < 60) {
                            break;
                        }
                        HvPose.feed(f, 60);
                        mReplayFrames++;
                        Thread.sleep(20);
                    }
                } catch (Throwable e) {
                    log("✗ 回放异常: " + e);
                } finally {
                    try {
                        if (in != null) {
                            in.close();
                        }
                    } catch (Throwable ignored) {
                    }
                    mReplay = null;
                    log("回放结束: 共喂 " + mReplayFrames + " 帧");
                }
            }
        }, "hv32-replay");
        mReplay = t;
        t.start();
        return "回放已启动（assets/imu.bin，50Hz 喂给厂商链路）";
    }

    /**
     * 切换**相机**姿态源（失败只记日志不抛）。
     *
     * ★ 眼镜 reader 与相机源**解耦**：它同时是「厂商运行时的数据源」（原始 60B 帧喂回
     *   libWalleDev）。以前切到"关/手机"会把 reader 一起停掉 ⇒ 厂商融合断粮、pose 僵住/漂移
     *   （现场踩过：画面又变回"贴脸跟着头跑"）。现在任何源下都保持它运行，启停只在进程生命周期上做。
     */
    private synchronized void setImuSource(int src) {
        sImuSource = src;
        /* 切到手柄源时清参考，让下一帧自动捕获为"正前方"；
         * 否则会拿其它源的旧参考去算，画面朝向仍然错。 */
        if (src == IMU_CTRL) {
            sCtrlRefValid = false;
        }
        refreshImuButton();
        String msg;
        try {
            String g = ensureGlassReader();          // ← 永远保证在跑
            if (src == IMU_PHONE) {
                if (mPhoneImu == null) {
                    mPhoneImu = new PhoneImu(this);
                }
                msg = "手机=" + mPhoneImu.start() + " | 眼镜(喂厂商)=" + g;
            } else {
                if (mPhoneImu != null) {
                    mPhoneImu.stop();
                }
                msg = "眼镜(喂厂商)=" + g;
            }
        } catch (Throwable t) {
            msg = "异常: " + t;
        }
        log("IMU 源 → " + imuName(src) + " : " + msg);
    }

    /** 眼镜 reader：没有就建、没跑就起、原始报文旁路常接（给厂商运行时喂帧）。 */
    private String ensureGlassReader() {
        if (mGlassImu == null) {
            mGlassImu = new GlassImu(this);
        }
        mGlassImu.setRawSink(new ImuReader.RawSink() {
            public void onRawFrame(byte[] f, int len) {
                HvPose.feed(f, len);
                /* ★ 眼镜 60B 帧（含陀螺）同时喂 rsm 的 3DoF 手柄融合器 ——
                 * 对齐原厂「眼镜 HID 帧三合一」的数据来源，让指针跟手。 */
                feedGlassToRsm(f);
            }
        });
        if (mGlassImu.running()) {
            return "已在运行";
        }
        return mGlassImu.start();
    }

    private String recenterImu() {
        /* ★ 手柄/指针回正**优先**：指针是独立于相机的另一套，
         * 只要指针开着或手柄链路在跑，就先把手柄归中，
         * 不能因为 camera 源是 IMU_VENDOR 就把手柄回正吞掉。
         * （实测：先前按"回正"只重置了头盔 yaw，指针毫无变化） */
        if (mPtrOn || mCtrlOn) {
            return recenterCtrl();
        }
        if (sImuSource == IMU_VENDOR) {
            int rc = HvSyncNative.nativeTrackResetYaw();
            return "厂商姿态已回正（hvrTrackingResetYaw -> " + rc + "，当前朝向 = 巨幕正前方）";
        }
        if (sImuSource == IMU_PHONE && mPhoneImu != null) {
            mPhoneImu.recenter();
            return "手机 IMU 已回正（当前朝向 = 巨幕正前方）";
        }
        if (sImuSource == IMU_GLASS && mGlassImu != null) {
            mGlassImu.recenter();
            return "眼镜 IMU 已回正";
        }
        return "当前相机源 = 关（静态），无需回正";
    }

    /** 取当前姿态源的回正后四元数 (x,y,z,w)；源关闭/无数据 → 单位四元数。 */
    private void currentImuQuat(float[] out4) {
        out4[0] = 0f;
        out4[1] = 0f;
        out4[2] = 0f;
        out4[3] = 1f;
        try {
            if (sImuSource == IMU_PHONE && mPhoneImu != null) {
                mPhoneImu.getPose(out4);
            } else if (sImuSource == IMU_GLASS && mGlassImu != null) {
                mGlassImu.getPose(out4);
            } else if (sImuSource == IMU_CTRL) {
                /* ★ 手柄姿态：取厂商 3DoF 算法（路径 B）输出记录 0x30 通道。
                 * 值来自 ctrl3Dof::Process 写入的 self+0x38C 缓冲（已实测：静置恒定、
                 * 运动连续变化、模长恒为 1）。
                 *
                 * ★★ 关键：手柄给的是**绝对朝向**（accel+mag 融合 → 相对重力+磁北）。
                 *    直接当相机朝向用 ⇒ 相机会转到绝对方向（常对着墙/地板）⇒
                 *    银幕不在视野里 = "看不到画面"。
                 *    正解与 mouseapp 一致（其 getTilt 里 `mTiltPitch - mPitch0`）：
                 *    存一个回正参考 q0，输出 **q0⁻¹ · q**（相对量）。
                 */
                float qx = Inject3DofNative.nativeC3dOutF(2);
                float qy = Inject3DofNative.nativeC3dOutF(3);
                float qz = Inject3DofNative.nativeC3dOutF(4);
                float qw = Inject3DofNative.nativeC3dOutF(5);
                float n = (float) Math.sqrt(qx*qx + qy*qy + qz*qz + qw*qw);
                if (n > 0.5f) {          /* 非初始/无效值才采用 */
                    qx /= n; qy /= n; qz /= n; qw /= n;
                    if (!sCtrlRefValid) {
                        /* 首次拿到有效姿态即视为"正前方"（等价自动回正），
                         * 避免一上手就是绝对朝向导致画面乱转。 */
                        sCtrlRefQ[0] = qx; sCtrlRefQ[1] = qy;
                        sCtrlRefQ[2] = qz; sCtrlRefQ[3] = qw;
                        sCtrlRefValid = true;
                    }
                    if (sCtrlRefValid) {
                        /* out = conj(ref) * q —— 相对回正参考的旋转 */
                        float rx = sCtrlRefQ[0], ry = sCtrlRefQ[1],
                              rz = sCtrlRefQ[2], rw = sCtrlRefQ[3];
                        out4[0] = rw*qx - rx*qw - ry*qz + rz*qy;
                        out4[1] = rw*qy + rx*qz - ry*qw - rz*qx;
                        out4[2] = rw*qz - rx*qy + ry*qx - rz*qw;
                        out4[3] = rw*qw + rx*qx + ry*qy + rz*qz;
                    }
                    /* 未捕获参考时保持单位四元数（等价"正对银幕"），避免乱转 */
                }
            }
        } catch (Throwable ignored) {
        }
        applyImuTrims(out4);
    }

    /**
     * 安装/微调：yaw（绕设备 y）、roll（绕视线 z）、mount（绕设备 x）。
     * 眼镜 IMU 路径与"厂商姿态"路径**共用同一套**，语义一致（都作用在"头部朝向"四元数上）。
     */
    private void applyImuTrims(float[] out4) {
        // 偏航微调：绕设备 y 轴（对准银幕正前方/眼镜安装角）
        if (sImuYaw % 360 != 0) {
            double hy = Math.toRadians(sImuYaw) / 2.0;
            float[] yw = {0f, (float) Math.sin(hy), 0f, (float) Math.cos(hy)};
            float[] q = {out4[0], out4[1], out4[2], out4[3]};
            out4[0] = q[3] * yw[0] + q[0] * yw[3] + q[1] * yw[2] - q[2] * yw[1];
            out4[1] = q[3] * yw[1] - q[0] * yw[2] + q[1] * yw[3] + q[2] * yw[0];
            out4[2] = q[3] * yw[2] + q[0] * yw[1] - q[1] * yw[0] + q[2] * yw[3];
            out4[3] = q[3] * yw[3] - q[0] * yw[0] - q[1] * yw[1] - q[2] * yw[2];
        }
        // ★ 视线轴安装角：绕设备 z 轴（修"转头时画面上下走"这种轴映射错位）
        if (sImuRoll % 360 != 0) {
            double hz = Math.toRadians(sImuRoll) / 2.0;
            float rz = (float) Math.sin(hz), rw = (float) Math.cos(hz);
            float qx = out4[0], qy = out4[1], qz = out4[2], qw = out4[3];
            out4[0] = qw * 0f + qx * rw + qy * rz - qz * 0f;
            out4[1] = qw * 0f - qx * rz + qy * rw + qz * 0f;
            out4[2] = qw * rz + qx * 0f - qy * 0f + qz * rw;
            out4[3] = qw * rw - qx * 0f - qy * 0f - qz * rz;
        }
        // 安装角：绕设备 x 轴滚转（眼镜横装时用；手机测试填 0）
        if (sImuMount % 360 != 0) {
            double h = Math.toRadians(sImuMount) / 2.0;
            float[] mnt = {(float) Math.sin(h), 0f, 0f, (float) Math.cos(h)};
            float[] q = {out4[0], out4[1], out4[2], out4[3]};
            out4[0] = q[3] * mnt[0] + q[0] * mnt[3] + q[1] * mnt[2] - q[2] * mnt[1];
            out4[1] = q[3] * mnt[1] - q[0] * mnt[2] + q[1] * mnt[3] + q[2] * mnt[0];
            out4[2] = q[3] * mnt[2] + q[0] * mnt[1] - q[1] * mnt[0] + q[2] * mnt[3];
            out4[3] = q[3] * mnt[3] - q[0] * mnt[0] - q[1] * mnt[1] - q[2] * mnt[2];
        }
    }

    /**
     * 合成该眼的 view 矩阵：view = R(头姿)⁻¹ × 厂商 view。
     *
     * 为什么是"左乘逆旋转"：厂商 view 是它对静态姿态算出的 world→eye 变换；我们只在它前面
     * 再叠加一层头部的**额外**旋转（回正后为单位阵），于是银幕留在世界里不动、头一动就看别处。
     * 不涉及任何厂商算法，只改我们喂进去的相机朝向。
     */
    private void buildEyeView(float[] vendorView, Pose pose, int eye, float[] out) {
        if (sImuSource == IMU_VENDOR) {
            // ★ 直接把相机交给厂商 pose：view = R(头姿)⁻¹ × T(−pose.position)，眼位也用厂商算的。
            //
            // ★★ 旋转约定（现场判定，用户实测）：厂商 pose 的旋转方向与我们自算的四元数**相反** ——
            //    直接拿 conj(q) 当相机时，画面会"跟着头跑"（抬头画面往上跑、右转画面往右跑），
            //    也就是世界被反向旋转了。所以默认 sVendQInv=1：先把厂商 quat 转成与眼镜 IMU
            //    路径同一套"头部朝向"约定（此处即取共轭），再走同一条 trim + 取逆 —— 两条路
            //    从此只有"数据来自谁"的区别，数学一模一样。`set vendq 0` 可切回旧方向做对照。
            android.opengl.Matrix.setIdentityM(mViewTmp, 0);
            if (pose != null) {
                android.opengl.Matrix.translateM(mViewTmp, 0,
                        -pose.getPosition().getX(), -pose.getPosition().getY(),
                        -pose.getPosition().getZ());
                com.huawei.vrbase.data.Quaternion qq = pose.getOrientation();
                if (sVendQInv != 0) {
                    mQuat[0] = -qq.getX();
                    mQuat[1] = -qq.getY();
                    mQuat[2] = -qq.getZ();
                    mQuat[3] = qq.getW();
                } else {
                    mQuat[0] = qq.getX();
                    mQuat[1] = qq.getY();
                    mQuat[2] = qq.getZ();
                    mQuat[3] = qq.getW();
                }
                applyImuTrims(mQuat);
                mQuatConj[0] = -mQuat[0];
                mQuatConj[1] = -mQuat[1];
                mQuatConj[2] = -mQuat[2];
                mQuatConj[3] = mQuat[3];
                quatToMatrix(mRotM, mQuatConj);
                // 一次性确认日志：证明相机确实换成了厂商 pose（不是"设了旋钮但没生效"）
                if (mVendorCamLog < 2 && pose.getPosition().getZ() != 0f) {
                    mVendorCamLog++;
                    log("★ 相机源 = 厂商 pose（eye" + eye + "）pos=("
                            + pose.getPosition().getX() + ", " + pose.getPosition().getY() + ", "
                            + pose.getPosition().getZ() + ") quat=(" + qq.getX() + ", " + qq.getY()
                            + ", " + qq.getZ() + ", " + qq.getW() + ")");
                }
            } else {
                android.opengl.Matrix.setIdentityM(mRotM, 0);
            }
            android.opengl.Matrix.multiplyMM(out, 0, mRotM, 0, mViewTmp, 0);
            applyEyeRoll(eye, out);
            return;
        }
        currentImuQuat(mQuat);
        if (sMvpMode == 2) {
            // 相机放在厂商给的眼位上（两眼 ±31.5mm → 立体视差），朝向由 IMU 姿态决定。
            // view = R(姿)⁻¹ × T(-眼位)
            android.opengl.Matrix.setIdentityM(mViewTmp, 0);
            if (pose != null) {
                android.opengl.Matrix.translateM(mViewTmp, 0,
                        -pose.getPosition().getX(), -pose.getPosition().getY(),
                        -pose.getPosition().getZ());
            }
            if (sImuSource == IMU_OFF) {
                System.arraycopy(mViewTmp, 0, out, 0, 16);
                applyEyeRoll(eye, out);
                return;
            }
            mQuatConj[0] = -mQuat[0];
            mQuatConj[1] = -mQuat[1];
            mQuatConj[2] = -mQuat[2];
            mQuatConj[3] = mQuat[3];
            quatToMatrix(mRotM, mQuatConj);
            android.opengl.Matrix.multiplyMM(out, 0, mRotM, 0, mViewTmp, 0);
            applyEyeRoll(eye, out);   // ★ 面板朝向补偿：这一条分支以前漏了，现场调 eyeroll 完全没反应
            return;
        }
        if (sImuSource == IMU_OFF) {
            System.arraycopy(vendorView, 0, out, 0, 16);
            applyEyeRoll(eye, out);
            return;
        }
        // 四元数 (x,y,z,w) → 旋转矩阵；取共轭 = 逆旋转
        mQuatConj[0] = -mQuat[0];
        mQuatConj[1] = -mQuat[1];
        mQuatConj[2] = -mQuat[2];
        mQuatConj[3] = mQuat[3];
        quatToMatrix(mRotM, mQuatConj);

        /* ★★ 顺序至关重要：必须是 out = R × vendorView（先让厂商的视图把世界摆好，
         *    再用头姿旋转世界），**不是**先转再乘。
         *
         *    历史错误：这里曾写成 multiplyMM(out, mRotM, vendorView) 的另一种理解方向，
         *    实测把厂商 view 的平移 (0,0,-0.2) 也卷进了旋转 —— 银幕从 -0.2 被转到
         *    (±0.00003, ∓0.021, ±0.023)，直接掉到近平面之外 ⇒ 整个场景被裁掉 ⇒ 黑屏。
         *
         *    参考为同文件 IMU_VENDOR 分支(2554 行)：它同样是 multiplyMM(out, mRotM, mViewTmp)，
         *    且必须先 setIdentity + translateM 造出 mViewTmp 再乘，顺序一致。 */
        android.opengl.Matrix.multiplyMM(out, 0, mRotM, 0, vendorView, 0);
        applyEyeRoll(eye, out);
    }

    /**
     * 把姿态送进运行时的 tracking 对象（厂商 hvrTrackingSetOrientation）。
     * sTrackPush==1 → 推当前 IMU 源的四元数；==2 → 推固定四元数（用于判定注入是否生效）。
     */
    private void pushPoseToRuntime() {
        try {
            if (!mTrackStarted) {
                mTrackStarted = true;
                int av = HvSyncNative.nativeTrackAvailable();
                int st = HvSyncNative.nativeTrackStart();
                log("★ 运行时 tracking: available=" + av + " start=" + st);
            }
            float x, y, z, w;
            if (sTrackPush == 2) {
                x = sTrackQx; y = sTrackQy; z = sTrackQz; w = sTrackQw;
            } else {
                currentImuQuat(mQuat);
                x = mQuat[0]; y = mQuat[1]; z = mQuat[2]; w = mQuat[3];
            }
            HvSyncNative.nativeTrackSetOrientation(x, y, z, w);
        } catch (Throwable t) {
            sTrackPush = 0;
            log("✗ 姿态注入失败(已关): " + t);
        }
    }

    /**
     * 面板朝向补偿：把该眼的 view 绕**视线轴**滚一个角度。
     *
     * ★ 眼号用厂商自己的约定：NativeLib.SIDE_LEFT=0（左眼）、SIDE_RIGHT=1（右眼），
     *   也就是 prepareSwapchain 收到的那个 eye 参数。
     * ★ 必须在 view 完全合成之后、且**每条分支**都调用 —— 合成器对 FBO 的朝向映射
     *   同时作用于静态画面和世界运动，只有滚 view 能一次修好两者。
     * ★ 只作用于眼镜输出：面板朝向是眼镜的硬件事实，app 内嵌窗（手机屏）没有这回事，
     *   给手机屏也滚一下就等于把"正确的参照画面"弄坏了。
     */
    private void applyEyeRoll(int eye, float[] view) {
        if (mAppSide) {
            return;
        }
        int deg = (eye == 0) ? sEyeRollL : sEyeRollR;
        if (deg == 0) {
            return;
        }
        android.opengl.Matrix.setRotateM(mRotM, 0, deg, 0f, 0f, 1f);
        android.opengl.Matrix.multiplyMM(mViewTmp, 0, mRotM, 0, view, 0);
        System.arraycopy(mViewTmp, 0, view, 0, 16);
    }

    private static void quatToMatrix(float[] m, float[] q) {
        float x = q[0], y = q[1], z = q[2], w = q[3];
        float x2 = x + x, y2 = y + y, z2 = z + z;
        float xx = x * x2, xy = x * y2, xz = x * z2;
        float yy = y * y2, yz = y * z2, zz = z * z2;
        float wx = w * x2, wy = w * y2, wz = w * z2;
        m[0] = 1f - (yy + zz);
        m[1] = xy + wz;
        m[2] = xz - wy;
        m[3] = 0f;
        m[4] = xy - wz;
        m[5] = 1f - (xx + zz);
        m[6] = yz + wx;
        m[7] = 0f;
        m[8] = xz + wy;
        m[9] = yz - wx;
        m[10] = 1f - (xx + yy);
        m[11] = 0f;
        m[12] = 0f;
        m[13] = 0f;
        m[14] = 0f;
        m[15] = 1f;
    }

    /**
     * 银幕半宽/半高：从厂商投影矩阵反推半视场角，取视场内最大的 16:9（或视频宽高比）矩形。
     * projM[0]=1/tan(fovx/2)、projM[5]=1/tan(fovy/2)（透视矩阵约定）。
     */
    private void screenHalfSize(float[] projM, float aspect, float[] out2) {
        float tanx = Math.abs(projM[0]) > 1e-6f ? Math.abs(1f / projM[0]) : 0.44f;
        float tany = Math.abs(projM[5]) > 1e-6f ? Math.abs(1f / projM[5]) : 0.44f;
        float d = sScreenDist;
        float maxW = sScreenFill * tanx * d;
        float maxH = sScreenFill * tany * d;
        float halfW = Math.min(maxW, maxH * aspect);
        out2[0] = halfW;
        out2[1] = halfW / aspect;
    }

    private void runRender(Surface surface) throws Exception {
        log("render thread tid=" + Process.myTid() + " surface=" + surface
                + " 输出=" + (mAppSide ? "app 内嵌窗" : "眼镜屏"));

        // ★★★ 第一件事：把 bionic 的 fdsan 从 FATAL 降到 WARN_ONCE。
        //    华为栈的 EGL 原生围栏（sync_file）会占住 fd 0，Adreno 驱动随后 close(fd 0)，
        //    bionic 认定「fd 0 必须无主」→ 渲染线程在 libgsl.so 里直接 SIGABRT。
        //    fdsan 级别是进程级的，必须在任何 native 库起来之前设好。
        try {
            HvSyncNative.load(getApplicationInfo().nativeLibraryDir);
            int fdsan = HvSyncNative.nativeRelaxFdsan();
            log("fdsan 降级 -> " + fdsan + (fdsan == 0 ? "  (FATAL→WARN_ONCE)" : "  ✗"));
        } catch (Throwable e) {
            log("✗ fdsan 降级失败: " + Log.getStackTraceString(e));
        }

        log("loadSo: " + NativeLib.loadSo(this));

        // ★★ 3DoF 手柄链路注入（HV32-INJECT3DOF）。
        //    方向修正：不再从 BLE 抓到的 20 字节 notify 反推格式 —— 那是手柄端压缩后的
        //    产物，不是厂商接收端要的帧（真机判决：B 通道角速度代理相关仅 +0.009）。
        //    改为照厂商**收数据的代码**喂：rsm 的
        //      IMUPushThread::ThreadLoop → ControllerThreeDoFState::PushCtrlInfo(0x7A 帧)
        //    注入三步：InitModule(7) → StartModule(7) → PushCtrlInfo(&frame7A)。
        //    全部依据见 jni/hvinject3dof.c 与 Inject3DofNative 的类注释。
        //    这里只装载+解析符号，**不自动 Start**（避免影响现有渲染流程；
        //    由 knob `i3d` 显式开启）。
        try {
            if (Inject3DofNative.load(getApplicationInfo().nativeLibraryDir)) {
                int lr = Inject3DofNative.nativeLoad();
                mInject3DofOk = (lr == 0);
                log("3DoF 注入垫片: load=" + lr
                        + (lr == 0 ? "  (rsm 已解析)" : "  ✗ 见 HV32-INJECT3DOF 日志"));
                if (lr == 0) {
                    log("3DoF 符号表:\n" + Inject3DofNative.dump());
                }
                // 厂商 3DoF 算法库：换算由它自己做（加速度÷9.8、陀螺×0.00122173）
                int c3 = Inject3DofNative.nativeLoadC3d();
                mC3dOk = (c3 == 0);
                log("libctrl3dof: load=" + c3
                        + (c3 == 0 ? ("  iface=0x"
                            + Integer.toHexString(Inject3DofNative.nativeC3dIface())
                            + " initFn=0x"
                            + Integer.toHexString(Inject3DofNative.nativeC3dInitFn()))
                                   : "  ✗ 见 HV32-INJECT3DOF 日志"));
                if (c3 == 0) {
                    Inject3DofNative.nativeC3dDump();
                }
                // 标定文件重定向：把厂商**原版** vrglass.xml 解到私有可写目录，
                // 让 rsm 的 fopen("/SlamXml/vrglass.xml") 落到副本上。
                // 依据：rsm GetPackageExternelPath 返回 null → 退化成只读绝对路径
                //       → "Read Slam Xml error" → caliPara 全零。
                // 我们只补文件位置，不改任何标定数值。
                installCaliHook();
            }
        } catch (Throwable e) {
            log("✗ 3DoF 注入垫片加载失败: " + Log.getStackTraceString(e));
        }

        // ★★ 眼镜 IMU 喂回**厂商自己的**运行时：必须在 libWalleDev.so 已加载之后、
        //    NativeLib.init()（厂商设备插件在此初始化）之前装钩子。
        //    默认探测态=全透传 —— 先看清厂商到底有没有去开 /dev/hwvr1：
        //      有尝试 → 缺的只是数据；完全没尝试 → 缺的是"激活设备"这一步（见报告第十三节）。
        try {
            HvPose.load(getApplicationInfo().nativeLibraryDir);
            int prc = HvPose.nativeInstall();
            int vrc = (prc == 0) ? HvPose.nativeResolveVtables() : -9;
            mPoseOk = (prc == 0);
            log("IMU→运行时 注入器: install=" + prc + " vtable=" + vrc
                    + (mPoseOk ? "  (libWalleDev 已挂钩: open/ioctl/poll/read/close)"
                               : "  ✗ 见 HV32-POSE 日志"));
        } catch (Throwable e) {
            log("✗ IMU→运行时 注入器加载失败: " + Log.getStackTraceString(e));
        }

        // ⚠️ 实测教训（别再往回调）：把"注入"提到 Xr 会话创建之前（让厂商在 beginTracking 时
        //    就认为眼镜在场）会让厂商渲染初始化走"设备在场"分支，随后在
        //    ImageBuffer::genFrame ← HxrSwapchain::acquireImage ← PrepareSwapchain 里
        //    空函数指针 SIGSEGV（tombstone: pc=0，7 秒时）。所以注入仍保持**手动/后置**，
        //    beginTracking 改由我们自己按厂商符号调用（见 knobs 里的 `hxr`）。

        // ★★ 眼镜光学偏移注入（必须在 NativeLib.init() 之前装好）。
        //    value 是在 init 内部的 createTextureAndGeometry() 里被消费的，
        //    厂商路径在本机恒为全零（真值靠 Mediator 消息回填，hwvr HID 只在华为内核里），
        //    所以默认注入华为机上读到的真值。见 HvHelmet。
        try {
            HvHelmet.load(getApplicationInfo().nativeLibraryDir);
            int hrc = HvHelmet.nativeInstall();
            int pct = sHelmetPct;
            if (pct < 0) {
                pct = 0;
            }
            if (pct > 1000000) {
                pct = 1000000;
            }
            float k = pct / 100f;
            int src = HvHelmet.nativeSetHelmetOffset(HvHelmet.REAL[0] * k, HvHelmet.REAL[1] * k,
                    HvHelmet.REAL[2] * k, HvHelmet.REAL[3] * k, pct != 0 ? 1 : 0);
            mHelmetOk = (hrc == 0 && src == 0);
            log("HelmetOffsetInfo 注入: install=" + hrc + " set=" + src + " 强度=" + pct + "% 值="
                    + (HvHelmet.REAL[0] * k) + "," + (HvHelmet.REAL[1] * k) + ","
                    + (HvHelmet.REAL[2] * k) + "," + (HvHelmet.REAL[3] * k)
                    + (pct == 0 ? "  (已关闭 = 厂商原输出，本机全零)"
                            : (mHelmetOk ? "  (GOT 已挂钩)" : "  ✗ 见 HV32-HELMET 日志")));
        } catch (Throwable e) {
            log("✗ HelmetOffsetInfo 注入失败: " + Log.getStackTraceString(e));
        }

        // ★★ 原厂渲染链路全参数抓取器（jni/hvgrab.c）。
        //    唯一目的：把 libvrsdk 真实喂给 GPU 的那一份数据原样落盘，供自研 app 逐位复刻与对拍。
        //
        //    ★ 默认**完全不安装**（连钩子都不挂），保证渲染路径与"没有抓取器"时逐位一致。
        //      这是实测要求：抓取器会拦 glBufferData/glVertexAttribPointer/glUniform*，
        //      装上即生效时曾干扰厂商渲染。需要抓时才动：
        //        · 启动参数 --ez grab true
        //        · 控制台 set grab 1（运行中随时装，无需重启）
        HvGrab.loaded = tryLoadGrab();
        if (sGrabOn && HvGrab.loaded) {
            installGrab();
        } else {
            log("渲染链路抓取器: 未安装（需要时 set grab 1）");
        }

        // ★★ 补齐服务端：华为设计是「服务端在客户端进程内」——
        //    LibUpdateClient 用 createPackageContext("com.huawei.hvrsdkserverapp") + DexClassLoader
        //    把服务端的原生库加载进本进程，再由 MyService.startNative() 启动 ServerMain。
        //    少了这一步 libipcserver 的 initServer 永不执行 → 客户端 IMM_Api 的 getEvent 必超时。
        log("── 启动原生服务端 libHVRSDKServerApp ──");
        try {
            com.huawei.hvrsdkserverapp.MyService.boot(this);
        } catch (Throwable e) {
            log("✗ 服务端启动失败: " + Log.getStackTraceString(e));
        }
        Thread.sleep(3000);   // 给服务端开线程/开设备的时间（它要先 open("/dev/hwvr1")）

        // ★★ vsync 心跳垫片。
        //    运行时那一侧的因果链：xrWaitFrame → VRRenderWalleImpl::SleepUntilSignalCome() 的
        //    pthread_cond_wait ← 唯一 signal 者 CreatTargetDisplayFrame ← renderFrameProcess
        //    ← ThreadLoop，而 ThreadLoop 只在 VRRenderVsync::isVsyncWorking() 为真时产帧，
        //    该标志只由 HVR::setVsync 写入。产品里这个心跳由华为 Java 框架（ChoreographerVsync）
        //    提供，我们没加载那套类 → 心跳永久缺失 → 帧循环死锁。
        //    这里用 Android Choreographer 自己喂（HvSyncNative + VsyncFeeder）。
        try {
            HvSyncNative.load(getApplicationInfo().nativeLibraryDir);
            int rc = HvSyncNative.nativeInit();
            log("HvSyncNative.nativeInit -> " + rc + (rc == 0 ? "  (已解析 HVR::setVsync)" : "  ✗"));
        } catch (Throwable e) {
            log("✗ vsync 垫片加载失败: " + Log.getStackTraceString(e));
        }

        // ★★ 补厂商 feature-framework 初始化 hvrInit(Activity) —— **必须在 Xr 会话创建之前**。
        //    证据链（libvrsdk.so armeabi-v7a 逐条反汇编 + PLT/GOT 定位）：
        //      · HxrSession::beginSession 0xaad74 → 0xaadf2 调 HxrHelmet::beginTracking；
        //      · beginTracking 第一件事查 getHandle()->vtbl[4]()，非 0 就
        //        log "HxrHelmet.cpp:beginTracking(37): initInteractive error!" 并返回 -1；
        //      · 同一个门也是渲染线程每帧刷 "HxrHelmet.cpp:getTrackedPose(63): tracking not begin"
        //        （getTrackedPose 入口 a7074 读 this+0x100，那个字节只有 beginTracking 成功才置 1）；
        //      · hvrTrackingStart 查的门 = libvrsdk 内 .bss 0x11f620，唯一置 1 处在 hvrInit 尾部。
        //    华为产品路径（Unity 插件 HVR_SetInitVariables）就是在 App 启动时调 hvrInit；
        //    我们走 NativeLib.init 的 Xr 通道，这一步一直漏了 ⇒ 会话建立时 tracking 起不来。
        try {
            int hi = HvSyncNative.nativeHvrInit(this);
            log("★ 厂商 hvrInit(Activity) -> " + hi + " 门=" + HvSyncNative.nativeHvrInited()
                    + "（0=成功；在会话创建前调用）");
        } catch (Throwable e) {
            log("✗ hvrInit 调用异常: " + Log.getStackTraceString(e));
        }

        boolean multiview = false;
        try {
            multiview = NativeLib.supportMultiview();
        } catch (Throwable e) {
            log("supportMultiview threw " + e);
        }        int size = multiview ? 1552 : 2048;
        int type = NativeLib.RENDER_TYPE_VR_DEFAULT;
        log("supportMultiview=" + multiview + " -> size=" + size + " renderType=" + type);

        // ★ init() 的返回值是「视图数」，不是错误码：2 = 双目。
        int viewCount = NativeLib.init(this, surface, type, size);
        log("★ init(ctx, surface, " + type + ", " + size + ") -> " + viewCount + "  [= 视图数]");
        if (viewCount <= 0) {
            log("✗ init 返回 " + viewCount + "，无可用视图，停止"
                    + (mInitDone ? "（本进程已 init 过一次 —— 华为运行时不允许第二次）" : ""));
            return;
        }
        mInitDone = true;
        mRunning = true;
        mDoneFrames = 0;

        // 运行时参数控制台（--ei dbgport N，0=关闭）。只暴露 rot/roteye 两个旋钮。
        int dbgPort = getIntent() != null ? getIntent().getIntExtra("dbgport", 16666) : 16666;
        if (dbgPort > 0) {
            try {
                DebugConsole dc = new DebugConsole(this, dbgPort);
                registerKnobs(dc);
                dc.start();
                mConsole = dc;
                log("★ 调试控制台已启动 127.0.0.1:" + dbgPort + "（命令见 DebugConsole 注释）");
            } catch (Throwable e) {
                log("控制台启动失败: " + e);
            }
        }

        // ★ 真实内容：视频 → OES 纹理 → 眼睛 swapchain。失败则回退测试色块。
        String videoPath = getIntent() != null ? getIntent().getStringExtra("video") : null;
        if (videoPath == null) {
            videoPath = DEFAULT_VIDEO;
        }
        try {
            mVideo = new VideoRenderer(this, videoPath);
            if (mVideo.start()) {
                log("★ 视频内容已挂载: " + mVideo.status());
            } else {
                log("✗ 视频启动失败(" + mVideo.status() + ") → 回退测试色块");
                mVideo = null;
            }
        } catch (Throwable e) {
            log("✗ 视频异常: " + Log.getStackTraceString(e));
            mVideo = null;
        }
        // ★ 3D 桌面场景(档 A): 用华为 projM + 合成器渲染自研 DeskScene。host=null(无交互)。
        try {
            mDesk = new com.vrglass.hv32.desk.DeskScene(this, null);
            log("★ 3D 桌面场景已挂载(DeskScene, 档 A 无交互)");
        } catch (Throwable e) {
            log("✗ 3D 桌面初始化失败: " + Log.getStackTraceString(e));
            mDesk = null;
        }
        applyRotation();
        if (mVideo != null) {
            log("内容朝向: " + (mAppSide
                    ? "app 内嵌窗输出 → 不旋转（视频纹理 rot=0）"
                    : "眼镜输出 → 面板朝向补偿(view 滚转) 左眼 " + sEyeRollL
                            + "° / 右眼 " + sEyeRollR + "°，视频纹理 rot=" + sRotGlasses
                            + "/" + sRotEye1Glasses));
        }

        // ★ vsync 心跳必须在 init 之后才开始喂（此时运行时的 RenderModule/VRRenderVsync 已建好）
        // ★★ 必须在主线程启动：HandlerThread 新建 Looper 会拿到 fd 0（华为栈刚腾空的），
        //    随后又被华为栈关掉 → Looper::wake() EBADF → 线程 SIGABRT。详见 VsyncFeeder 注释。
        final VsyncFeeder feeder = new VsyncFeeder();
        mVsyncFeeder = feeder;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                feeder.start();
            }
        });
        log("vsync 心跳已派发到主线程启动");

        // 看门狗：每 3s 报一次「渲染线程卡在哪」，卡死时最后一次未配对的 stage 就是阻塞点
        new Thread(new Runnable() {
            @Override
            public void run() {
                int lastFrames = -1;
                while (mRunning) {
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException e) {
                        return;
                    }
                    int f = mDoneFrames;
                    log("⏱ 看门狗: 已完成帧=" + f + "  当前阶段=" + mStage
                            + "  vsync心跳=" + (mVsyncFeeder == null ? -1 : mVsyncFeeder.count())
                            + (f == lastFrames ? "   ⚠️ 3s 内无新帧（卡在此处）" : ""));
                    lastFrames = f;
                }
            }
        }, "hv32-watchdog").start();

        Pose pose = new Pose();
        com.huawei.vrbase.HandleEvent mHandleEvent = new com.huawei.vrbase.HandleEvent();
        float[] viewM = new float[16];
        float[] projM = new float[16];
        int eyeCount = viewCount;
        int frame = 0;
        int notReady = 0;
        boolean videoOn = (mVideo != null && mVideo.ok());

        while (mRunning) {
            mStage = "processSdkEvents";
            long t0 = System.currentTimeMillis();
            int st = NativeLib.processSdkEvents();
            long dPse = System.currentTimeMillis() - t0;
            if (frame < 6 || dPse > 200) {
                log("  [" + frame + "] processSdkEvents -> " + st + "  (" + dPse + "ms)");
            }
            if (st == NativeLib.FRAME_PREPARE_RESULT_QUIT) {
                log("processSdkEvents -> QUIT，退出循环（已渲染 " + frame + " 帧）");
                break;
            }
            if (st == NativeLib.FRAME_PREPARE_RESULT_NOT_READY) {
                if (notReady++ % 60 == 0) {
                    log("frame not ready x" + notReady);
                }
                Thread.sleep(5);
                continue;
            }
            if (st != NativeLib.FRAME_PREPARE_RESULT_READY) {
                log("✗ 异常帧状态 " + st);
                Thread.sleep(5);
                continue;
            }

            // 帧序列：pollHandleEvent（OpenXR 规定 xrSyncActions 每帧一次）
            mStage = "pollHandleEvent";
            try {
                NativeLib.pollHandleEvent(mHandleEvent);
            } catch (Throwable e) {
                log("pollHandleEvent 抛异常: " + e);
            }

            mStage = "prepareFrame";
            t0 = System.currentTimeMillis();
            NativeLib.prepareFrame();
            long dPf = System.currentTimeMillis() - t0;
            if (frame < 6 || dPf > 200) {
                log("  [" + frame + "] prepareFrame (" + dPf + "ms)");
            }

            // ★ 自动接入真实眼镜数据（就在渲染线程自己的节拍里做，不依赖手动旋钮）：
            //   ① 会话建好且渲染稳定后开注入（**必须等 init 之后**：init 前开注入会让厂商走
            //      "设备在场"分支，随后在 ImageBuffer::genFrame 空函数指针 SIGSEGV —— 实测 tombstone）；
            //   ② 等厂商自己把设备链路打开并吃上帧（beginTracking 的第三道门要 helmet available），
            //      再补调厂商 HxrHelmet::beginTracking；失败按帧数退避重试。
            autoChain(frame);

            for (int eye = 0; eye < eyeCount; eye++) {
                android.opengl.Matrix.setIdentityM(viewM, 0);
                android.opengl.Matrix.setIdentityM(projM, 0);
                mStage = "prepareSwapchain eye" + eye;
                t0 = System.currentTimeMillis();
                NativeLib.prepareSwapchain(pose, viewM, projM, eye);
                long dPs = System.currentTimeMillis() - t0;
                // ★ 把姿态交回运行时（厂商 API）。放在 prepareSwapchain 之后，
                //   下一帧的 pose 就能反映注入是否被消费 —— 这是"补数据"而不是"改算法"。
                if (sTrackPush != 0 && eye == 0) {
                    pushPoseToRuntime();
                }
                // ★ 补厂商 HxrHelmet::beginTracking：必须在本线程（渲染线程）调 ——
                //   厂商那条链路的锁只有它自己的线程时序才安全，跨线程调实测死锁。
                if (sHelmetBeginPending != 0 && eye == 0) {
                    sHelmetBeginPending = 0;
                    mStage = "helmetBegin";
                    int rc = HvPose.nativeHelmetBegin();
                    int flag = HvPose.nativeHelmetFlag();
                    log("★ 渲染线程补调厂商 HxrHelmet::beginTracking -> 调用=" + rc
                            + " inst=0x" + Integer.toHexString(HvPose.nativeHelmetAt(0))
                            + " 已begin标志=" + flag);
                    if (flag != 1 && mHelmetRetry < 6) {
                        mHelmetRetry++;
                        mAutoStage = 1;              // 退避 4s 后再试（设备链路可能还没就绪）
                        mAutoFrame = frame;
                        log("   beginTracking 未生效，第 " + mHelmetRetry + " 次退避重试");
                    }
                }
                mStage = "draw eye" + eye;
                final int[] fbo = new int[1];
                final int[] vp = new int[4];
                GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, fbo, 0);
                GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, vp, 0);
                if (frame < 3) {
                    float far = (projM[10] + 1f) != 0f ? Math.abs(projM[14] / (projM[10] + 1f)) : -1f;
                    float near = (projM[10] - 1f) != 0f ? Math.abs(projM[14] / (projM[10] - 1f)) : -1f;
                    float[] hw = new float[2];
                    if (mVideo != null) {
                        screenHalfSize(projM, mVideo.aspect(), hw);
                    }
                    if (frame == 0) {
                        StringBuilder pm = new StringBuilder("  projM=");
                        for (int i = 0; i < 16; i++) pm.append(projM[i]).append(i == 15 ? "" : ",");
                        log(pm.toString());
                        StringBuilder vm = new StringBuilder("  vendorView=");
                        for (int i = 0; i < 16; i++) vm.append(viewM[i]).append(i == 15 ? "" : ",");
                        log(vm.toString());
                    }
                    log("  银幕 half=" + hw[0] + "x" + hw[1] + " dist=" + sScreenDist
                            + " | proj[0,5,10,14]=" + projM[0] + "," + projM[5] + ","
                            + projM[10] + "," + projM[14]
                            + " → near=" + near + " far=" + far);
                }
                if (frame < 3 || frame % 300 == 0 || dPs > 200) {
                    log("f" + frame + " eye=" + eye + " (" + dPs + "ms)"
                            + " pose=" + pose
                            + " viewM[12,13,14]=" + viewM[12] + "," + viewM[13] + "," + viewM[14]
                            + " projM[0,5,10]=" + projM[0] + "," + projM[5] + "," + projM[10]
                            + " fbo=" + fbo[0]
                            + " vp=" + vp[0] + "," + vp[1] + "," + vp[2] + "," + vp[3]);
                }

                GLES20.glClearColor(0f, 0f, 0f, 1f);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
                if (videoOn) {
                    // 每帧只在第一只眼前 updateTexImage（OES 纹理全屏共享，重复调用会丢帧）
                    if (eye == 0) {
                        mVideo.updateTex();
                    }
                    // 厂商给的是"静态姿态"下的 world→eye；我们只在其前面叠加头部的额外旋转，
                    // 再用厂商投影把银幕放到世界坐标里 —— 于是有正确宽高比、双眼视差和跟头。
                    buildEyeView(viewM, pose, eye, mViewOut);
                    // 一次性自检：把**合成后**的 view 打出来，证明面板朝向补偿真的进了矩阵。
                    // 预测：左眼 = 右眼绕视线轴滚 180° ⇒ 同姿态下左眼 view 的第 0/1 行是右眼的相反数。
                    if (frame < 2) {
                        log("  ★viewOut eye=" + eye
                                + " r0=[" + mViewOut[0] + "," + mViewOut[4] + "," + mViewOut[8] + "]"
                                + " r1=[" + mViewOut[1] + "," + mViewOut[5] + "," + mViewOut[9] + "]");
                    }
                    /* ★ 诊断：对比"厂商给的 viewM"与"我们合成的 mViewOut" —— 黑屏时
                     *   这两者的平移量差异就是根因所在（前者由 prepareSwapchain 填） */
                    if (frame < 3 || frame % 600 == 0) {
                        log("  ◇VIEW eye=" + eye
                                + " vendor[12,13,14]=" + viewM[12] + "," + viewM[13] + "," + viewM[14]
                                + " out[12,13,14]=" + mViewOut[12] + "," + mViewOut[13] + "," + mViewOut[14]
                                + " quat=" + mQuat[0] + "," + mQuat[1] + "," + mQuat[2] + "," + mQuat[3]);
                    }
                    screenHalfSize(projM, mVideo.aspect(), mScreen2);
                    if (mDesk != null) {
                        /* ★ 档 A: 3D 桌面替换视频墙 —— 用华为 projM + 合成后 view 渲染自研 DeskScene。
                         *   环境球+面板画在厂商投影里, 上屏走华为合成器(畸变+ATW)。 */
                        mDesk.drawEye(vp[0], vp[1], vp[2], vp[3], projM, mViewOut);
                    } else {
                        mVideo.drawEye(vp[0], vp[1], vp[2], vp[3], projM, mViewOut,
                                mScreen2[0], mScreen2[1], sScreenDist, sMvpMode, eye);
                    }
                    /* ★ 手柄指针：射线 + 光标，独立于相机绘制（华为 HVRLinePointer 同构）。
                     *   只在两眼都画（每眼各自 viewport），保证立体正确。 */
                    drawCtrlPointer(projM, mViewOut, mScreen2[0], mScreen2[1], eye);
                } else {
                    // 回退测试图案：每眼不同纯色，便于区分左右眼
                    float t = (frame % 120) / 120.0f;
                    if (eye == 0) {
                        GLES20.glClearColor(0.0f, t, 1.0f - t, 1.0f);
                    } else {
                        GLES20.glClearColor(1.0f - t, 0.0f, t, 1.0f);
                    }
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
                }

                mStage = "releaseSwapchain eye" + eye;
                NativeLib.releaseSwapchain(eye);
            }

            mStage = "submitFrame";
            t0 = System.currentTimeMillis();
            NativeLib.submitFrame();
            long dSf = System.currentTimeMillis() - t0;
            if (frame < 6 || dSf > 200) {
                log("  [" + frame + "] submitFrame (" + dSf + "ms)");
            }
            frame++;
            mDoneFrames = frame;
            if (frame == 1) {
                log("★ 首帧已提交（submitFrame 返回，无异常）");
            }
        }

        log("loop end. frames=" + frame);
    }

    @Override
    protected void onDestroy() {
        mRunning = false;
        try {
            if (mPhoneImu != null) {
                mPhoneImu.stop();
            }
            if (mGlassImu != null) {
                mGlassImu.stop();
            }
        } catch (Throwable ignored) {
        }
        if (mVsyncFeeder != null) {
            mVsyncFeeder.stop();
        }
        if (mVideo != null) {
            mVideo.release();
            mVideo = null;
        }
        if (mConsole != null) {
            mConsole.stop();
            mConsole = null;
        }
        try {
            NativeLib.requestExit(true);
        } catch (Throwable ignored) {
        }
        if (mPresentation != null) {
            mPresentation.dismiss();
            mPresentation = null;
        }
        super.onDestroy();
    }
}
