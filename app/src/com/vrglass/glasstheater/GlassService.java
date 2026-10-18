package com.vrglass.glasstheater;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Presentation;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.hardware.display.DisplayManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Display;
import android.view.Window;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.Toast;

import com.vrglass.glasstheater.xr.XrBridgeSender;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 眼镜常驻服务: 插入即接管显示待机页(正确 SBS 几何), 拔线即退出 */
public class GlassService extends Service {
    /* ARCH-1②(VER-02 §2.2 方案1/B1): 巨幕/镜像会话接管标志由 public static sPlaying
     * 收敛为实例字段 mTheaterActive(声明在 mGlassSeen 邻位)——写方(GlassPlayActivity/
     * MirrorActivity)改发 cmd theaterEnter/theaterExit,不再 import 本类静态字段;
     * reconcile/handoff/复屏/hideIdle 四读点只换来源、判定式零改动。进程被杀即复位
     * 的粘性语义不变(static 与实例字段同随进程重建归零)。 */
    private static final String CH = "glass";
    /** DEV-DESK2D(F9): heads-up 临时高优先级通道(投屏请求提醒;不常驻,DES-04 §6.2) */
    private static final String CH_HI = "glass_hi";
    private static final int NOTI_FG = 1;          // FGS 常驻通知 id(现成)
    private static final int NOTI_MIRROR = 2;      // heads-up 投屏请求通知 id(与 FGS 分开,防顶掉前台态)
    /** 平台定稿(docs/00 §0/§3): 插眼镜默认 3D 桌面(docs/06);false=回退 2D 待机页(调试用, cmd desk2d/desk3d 切) */
    public static volatile boolean sDeskMode = false;   // 2026-10-08 实测插入即上 GL 桌面崩显示栈(system_server 重启), 回退 2D 待机; desk3d 手动开

    private DisplayManager mDm;
    private volatile Presentation mIdle;   // REV-01a P0-1: IMU 线程读者(mSharedImuSink.onPose), 须 volatile + 局部快照
    private volatile int mGlassId = -1;
    /** DEV-POLISH(任务2): 眼镜在场边沿检测(本服务会话内是否已发现过眼镜屏)。
     *  实例字段随服务会话重建——拔线 stopSelf → 重插新实例=false,天然标记「新插入会话」。 */
    private boolean mGlassSeen = false;
    /** ARCH-1②: 巨幕/镜像会话接管标志(原 public static sPlaying,收编为实例态;
     *  写入口唯一=cmd theaterEnter/theaterExit,静态包装见 notifyTheater())。 */
    private volatile boolean mTheaterActive = false;
    /* ---- DES-07 §5.3: XR 集成(P2 头动批)——私有实例字段, 全部增量=加分支/私有方法 ----
     * mXrBridge: UDP 桥发送端(xr 包新文件);mSharedImuSink 第二消费者, ImuReader 一行不动。
     * mXrActive: XR 会话标志(P3 B1 §3.1 时序: 唯一写点=cmd xrready(让位点)/xrTeardown 回滚;
     * reconcile 仅加两处条件项(§3.3: mTheaterActive 同形态读法 + mVdPres==null 空判先例))。 */
    private volatile XrBridgeSender mXrBridge;   // REV-01a P0-1: IMU 线程读者(mSharedImuSink.onPose), 须 volatile + 局部快照
    /* P3.1 案A 方案B: 显式 bind runtime MonadoService(binder 控制面, 免疫本机广播丢弃);
     * onServiceConnected≈XR_READY / onDisconnected≈EXITED; 探活双信号=bind 存活+sentHead 增长。 */
    private com.vrglass.glasstheater.xr.XrServiceBinder mXrBinder;
    private volatile boolean mXrActive = false;
    /* XR-P2FIX2: xrenter 进入中标志——reconcile 因 mXrActive 置位收起 2D 待机页(wantIdle 条件项),
     * 该收起会走 hideIdle, 若不豁免会触发 XR 收口 → 进入即退出(会话自杀)。仅由 xrEnter 置位、
     * hideIdle XR 分支消费清零, 其余 hideIdle 路径行为不变。 */
    private volatile boolean mXrEntering = false;
    /** 1Hz 重 arm 重试计数(§5.2 要点4: send 失败后有限次重试, 10 次放弃降级提示) */
    private int mXrRearmTries = 0;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat mFmt = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);
    private final SimpleDateFormat mDateFmt =                      // DEV-DESK2D: 氛围层日期行(DES-04 §4.1 #4)
            new SimpleDateFormat("M月d日 EEE", Locale.CHINA);

    private final Runnable mReconcile = new Runnable() {
        @Override public void run() {
            try {
                Display glass = findGlass();
                mGlassId = glass != null ? glass.getDisplayId() : -1;
                // DEV-POLISH(任务2): 重插眼镜=新插入会话——本服务实例随拔线 stopSelf 销毁、
                // 重插由 UsbAttachReceiver 拉起全新实例,故「本实例首次发现眼镜屏」即插入链路
                // 首次发现点。此处自动复位 FIX-01③ 软关闭标志,恢复「关闭=一次性会话态」定案
                // 语义(重插回正常出待机页/按既有插入链路恢复;ModePrefs 自动进 VR 消费者不在
                // 本批,§9.7 闸门未过,不实施)。
                // §9.7 敏感区: 仅复位既有标志位——reconcile 周期/4s 稳定窗/showIdle 时序零改动;
                // 清除后本 tick 下方 wantIdle 立即读到新值,点亮走既有 reconcile→showIdle 原路径。
                if (glass != null && !mGlassSeen && ModePrefs.screenOff(GlassService.this)) {
                    ModePrefs.setScreenOff(GlassService.this, false);
                    android.util.Log.i("GlassService",
                            "重插眼镜(新会话): 自动清除软关闭态(§9.7 仅标志复位,时序零改动)");
                }
                mGlassSeen = glass != null;   // DEV-POLISH: 在场边沿检测(缺席→在场=新插入会话)
                // FIX-01③: 软关闭(设备页「关闭眼镜画面」)期间我方不上屏,屏回系统态自然休眠
                boolean wantIdle = glass != null && !mTheaterActive && !mXrActive   // DES-07 §3.3: XR 会话收桌面(mTheaterActive 同形态读法)
                        && !ModePrefs.screenOff(GlassService.this);
                boolean haveIdle = mIdle != null;
                if (wantIdle && !haveIdle) {
                    android.util.Log.i("GlassService", "reconcile: 显示待机页 disp=" + mGlassId);
                    showIdle(glass);
                } else if ((!wantIdle || glass == null) && haveIdle) {
                    android.util.Log.i("GlassService", "reconcile: 收起待机页");
                    hideIdle();
                }
                if (mIdle != null && !mTestMode && mVdPres == null && !mXrActive) {   // DES-07 §3.3: XR 态暂停 1Hz 重绘(mVdPres==null 空判先例)
                    updateStandbyInfo();   // 每秒刷时钟/状态行(DEV-VD: 上镜态暂停 1Hz 重绘,§8.2)
                }
                if (mDeskScene != null) {
                    updateBatteryHud(false);   // P3: 电量 HUD(值变化才重建纹理)
                }
                if (mIdle != null) {       // V3 诊断:定位指针不显示问题
                    long dN = mPoseN - mPoseNLast;
                    mPoseNLast = mPoseN;
                    android.util.Log.i("GlassService",
                            "dbg pose/s=" + dN + " ptr=(" + (int) mPtrX + "," + (int) mPtrY
                                    + ") on=" + (mStandby != null && mStandby.isPointerOn())
                                    + " conn=" + VrController.isConnected()
                                    + " ang=(" + String.format("%.0f,%.0f,%.0f", mYaw, mPitch, mRoll) + ")"
                                    + " test=" + mTestMode);
                }
            } catch (Throwable ignored) { }
            mHandler.postDelayed(this, 1000);
        }
    };

    /* ---- V3: 待机页手柄交互 ---- */
    private static final int S = 1600;              // 内容逻辑坐标(与 StandbyView 一致)
    /** 线性系数: 每度 22px(±36° 全屏, 均匀跟手)——实现即本值; 旧「透视 K≈1386」注释与实现漂移已清(VER-02 C5/EXP-01 R8) */
    public static volatile float PTR_K = 22f;
    /** 方向反转身开关(实测若左右/上下反了,置 1;作用于指向向量 vx/vy) */
    public static volatile int PTR_INVERT_X = 0;
    public static volatile int PTR_INVERT_Y = 1;   /* 实测(2026-10-08): 倾斜指向上/下与十字相反, 默认反转 */

    /* One Euro 滤波参数(实时可调; 测试页三档 低/中/高) */
    public static volatile float OE_MINCUTOFF = 1.0f;   // 静止稳定性(越小越稳)
    public static volatile float OE_BETA = 0.007f;      // 速度系数(越大越跟手)
    public static volatile float OE_DCUTOFF = 1.0f;
    private static OneEuro mEuroX = new OneEuro(1f, 0.007f, 1f);
    private static OneEuro mEuroY = new OneEuro(1f, 0.007f, 1f);
    private final float[] mProj = new float[2];        // DEV-CMDPAD(A): handlePose 投影暂存(零堆分配)
    private final float[] mGazeProj = new float[2];    // DEV-CMDPAD(A): mGazeSink 投影暂存(同上)

    /* ---- DEV-POINT: 指针投影 A/B(切线透视=新 / 线性角度=旧, EXP-05 §A1) ----
     * 默认=新切线模型(projectGaze, f=FOCAL_PX 灵敏度后置 + 手机源头系参考);
     * cmd projlin 临时切回旧路径(projectGazeLinear + 世界系 + 桌面射线恒等, 与旧版逐位一致),
     * projtan 切回。会话级不落盘(KNOB 批 A/B 同款: 诊断回退用, 默认即交付语义)。
     * 无新 public static 可变字段: 状态=本私有实例字段, 暂存数组全实例私有。 */
    private boolean mProjTan = true;
    private final float[] mQIdent = {0, 0, 0, 1};      // A/B 旧档桌面射线恒等(禁改内容, 旧行为还原)
    private final float[] mHeadQ4 = new float[4];      // 手机源 2D 头系变换暂存(头 Q 快照)
    private final float[] mGazeDir3 = new float[3];    // 同上: 世界系方向 → 头系方向
    private final float[] mGazeEul2 = new float[2];    // 同上: 头系方向 → yaw/pitch 欧拉

    /** 测试页三档切换: 设参数并重建滤波器(丢历史, 即时生效)
     *  ARCH-1③: 档位经 ConfigStore 落盘留痕(只写不回读,重启回默认的现行语义不变)。 */
    public static void setEuroParams(float minCutoff, float beta, float dCutoff) {
        OE_MINCUTOFF = minCutoff;
        OE_BETA = beta;
        OE_DCUTOFF = dCutoff;
        mEuroX = new OneEuro(minCutoff, beta, dCutoff);
        mEuroY = new OneEuro(minCutoff, beta, dCutoff);
        ConfigStore.journalEuro(minCutoff, beta, dCutoff);
    }

    private StandbyView mStandby;
    /* ---- DEV-DESK2D: 2D 桌面数据(服务侧持有,DES-04 §1.3 F1/F2/F10) ----
     * 全部实例字段(随服务重建),非 public static(刹车令);媒体卡点击换算在此侧完成。 */
    private String[] m2dPaths = new String[0];     // MediaStore 扫库结果(最新在前,≤20)
    private String[] m2dTitles = new String[0];
    private String mHistPath, mHistTitle;          // PlayHistory.latest(c,1)
    private long mHistPos, mHistDur;
    private int mBriPct = 100;                     // 当前亮度(托盘激活态+Dock 标签回喂)
    private long mMirrorTipUntil;                  // 投屏请求状态行保留期(10s 回落,DES-04 §4.4)
    /* ---- DEV-VD(DES-04 §8): 可信虚拟屏「应用上镜」——会话状态全在 VdSession 内,
     *  本类只持会话引用与全屏接管呈现;所有落点=增分支与私有方法(红线#2)。 ---- */
    private VdSession mVd;                         // null=非上镜态
    private GlassPresentation mVdPres;             // VD 态全屏接管呈现(§8.2a;叠 2D 桌面上,撤即回=零空档)
    private String mVdPkg;                         // 当前上镜应用(失败兜底手机启动用)
    private long mVdTipUntil;                      // 上镜状态行保留期(10s 回落,同 mMirrorTipUntil 形态)
    private String mVdTip;
    private int mVdTipKind;
    private long mHomeDownMs;                      // Home 按下时刻(VD 态短按<600ms=退出上镜;长按=回正不变)
    private int mVdPendingMode;                    // DEV-VD3: 通道就绪后的待办(0=上镜 1=测试卡 2=应用检查)
    private boolean mVdChannelSettled;             // DEV-VD2: 通道准备已出结果(防超时/失败双触发)
    private boolean mVdAppCheckDone;               // DEV-VD3: 检查已出结论(teardown 不覆盖其状态行)
    /** DEV-VD: VD 会话回调(匿名类持有,不加 public static) */
    private final VdSession.Host mVdHost = new VdSession.Host() {
        @Override public void onVdFirstFrame() {
            vdTip("应用已上镜 - 按 Home 返回桌面", StandbyView.STATUS_STATE);
        }
        @Override public void onVdGone(String reason) { vdTeardown(reason); }
        @Override public void onAppCheckResult(boolean ok, String reason) {
            mVdAppCheckDone = true;
            String tip = ok ? "应用画面上屏 通过 - 按 Home 返回桌面"
                    : "应用画面检查失败: " + reason;
            vdTip(tip, ok ? StandbyView.STATUS_STATE : StandbyView.STATUS_WARN);
            toast(tip);                            // 一键验收工具: 手机端同步可见
        }
    };
    /** DEV-VD: VD 呈现 GL 输入面就绪(镜像 DeskMedia.attach 同形态) */
    private final GlassPresentation.SurfaceCb mVdSurfaceCb = new GlassPresentation.SurfaceCb() {
        @Override public void onGlassSurface(Surface s) {
            if (mVd != null) mVd.setGlassSurface(s);
        }
    };
    /** DEV-VD2: 通道就绪 → 按待办分流(上镜/测试卡/应用检查);接管层只在就绪后才展示(消灭空帧闪现) */
    private final Runnable mVdShellReady = new Runnable() { @Override public void run() {
        if (mVdChannelSettled) return;
        mVdChannelSettled = true;
        mHandler.removeCallbacks(mVdShellTimeout);
        int mode = mVdPendingMode;
        mVdPendingMode = 0;                                   // 待办消费即复位(防残留影响下次)
        Display g = findGlassVd();
        if (mode == 1) {
            if (g != null) vdTestGo(g); else vdProbeGo();
        } else if (mode == 2) {
            if (g != null) {
                vdAppCheckGo(g);
            } else {                                          // 无眼镜: 直出提示(settled 已置,不走幂等守卫)
                String tip = "真实应用画面检查需要眼镜 - 请插入眼镜后重试";
                vdTip(tip, StandbyView.STATUS_WARN);
                toast(tip);
                android.util.Log.w("GlassService", "DEV-VD3 检查不可用: " + tip);
            }
        } else {
            doLaunchVd(mVdPkg);
        }
    }};
    /** DEV-VD2: 通道彻底失败 → **可见**降级(返工铁律: 禁止静默回退;幂等防超时双触发) */
    private final Runnable mVdShellFail = new Runnable() { @Override public void run() {
        vdShellFailWith(shizukuGuideTip());
    }};
    /** DEV-VD3(修正一): Shizuku 三态引导文案——白话、无 root/uid 技术词、强调一次授权永久有效 */
    private String shizukuGuideTip() {
        int st = shizukuState();
        if (st == 0) return "应用上镜需要 Shizuku: 请打开 Shizuku 应用启动服务 - 已在手机打开";
        if (st == 1) return "请在手机端授权管理页允许 GlassTheater(一次授权永久有效)";
        return "虚拟屏不可用: Shizuku 未就绪 - 已在手机打开";
    }
    /** DEV-VD3(修正一): Shizuku 三态——0=服务未运行 1=运行但未授权 2=就绪 */
    private int shizukuState() {
        try {
            if (!PermShellHolder.pullBinder(this)) return 0;
            if (rikka.shizuku.Shizuku.checkSelfPermission()
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) return 1;
            return 2;
        } catch (Throwable t) {
            return 0;
        }
    }
    private void vdShellFailWith(String tip) {
        if (mVdChannelSettled) return;                        // 幂等: 超时与失败只出一次
        mVdChannelSettled = true;
        mHandler.removeCallbacks(mVdShellTimeout);
        int mode = mVdPendingMode;
        String pkg = mVdPkg;
        mVdPendingMode = 0;
        vdTip(tip, StandbyView.STATUS_WARN);
        android.util.Log.w("GlassService", "DEV-VD3 通道失败降级: " + tip);
        if (mode != 0) toast(tip);                            // 检查类=用户主动触发,手机端同步可见
        else if (pkg != null) launchAppOnPhone(pkg);
    }
    /** DEV-VD3: 通道总超时(8s;UserService 冷启动窗口)——按三态出引导文案 */
    private final Runnable mVdShellTimeout = new Runnable() { @Override public void run() {
        if (PermShellHolder.user() != null) { mVdShellReady.run(); return; }
        vdShellFailWith(shizukuGuideTip());
    }};
    /** DEV-VD: Shizuku/UserService 就绪回调(所有路径汇聚点) */
    private final Runnable mVdBindReady = new Runnable() { @Override public void run() {
        if (PermShellHolder.user() != null) mVdShellReady.run();
    }};
    /** DEV-VD2: 无眼镜探针专用回调(静默;只记日志不清状态行) */
    private final VdSession.Host mVdProbeHost = new VdSession.Host() {
        @Override public void onVdFirstFrame() {
            android.util.Log.i("GlassService", "vdprobe: 首帧到达(ImageReader 链路通)");
        }
        @Override public void onVdGone(String reason) {
            android.util.Log.i("GlassService", "vdprobe: 会话结束 reason=" + reason);
            if (mVdPres == null) mVd = null;   // 探针态: 会话已自毁,只清引用
            else vdTeardown(reason);
        }
        @Override public void onAppCheckResult(boolean ok, String reason) {
            android.util.Log.i("GlassService", "vdprobe: appcheck=" + ok + " " + reason);
        }
    };

    private TestPadView mTestPad;
    /** 阶段一②：待机页离屏推送节流(指针高频更新源，~60Hz 与原来 View 重绘同级) */
    private long mLastStandbyPushMs;
    private com.vrglass.glasstheater.desk.DeskMedia mDeskMedia;
    private com.vrglass.glasstheater.desk.DeskScene mDeskScene;
    private ImuReader mImu;
    /* ---- ARCH-1④(B3): IMU 所有权统一——全 App 唯一 ImuReader 归本服务(mImu),
     *  巨幕页(GlassPlayActivity)不再自建实例/自行授权,经 cmd imuon/imuoff + 静态注册
     *  位姿出口取流;桌面会话与巨幕会话共用同一实例,路由见 mSharedImuSink。 ---- */

    /** 服务存活引用(巨幕页静态出口 theaterImu() 用;私有 static,sUp/isServiceUp 同款先例) */
    private static volatile GlassService sLive;
    /** 巨幕页位姿出口(私有 static volatile;巨幕 3DoF 开启时注册,onDestroy 注销) */
    private static volatile ImuReader.PoseSink sTheaterSink;
    /** 巨幕页 IMU 事件转发(原巨幕自建时 setListener 的 toast 通道;随位姿出口同注册) */
    private static volatile ImuReader.Listener sTheaterListener;
    private static volatile android.os.Handler sTheaterListenerUi;

    /** 巨幕页注册位姿出口(3DoF 开启;注销传 null) */
    public static void setTheaterPoseSink(ImuReader.PoseSink sink) { sTheaterSink = sink; }

    /** 巨幕页注册 IMU 事件监听(原 startImu 的 toast 通道;注销传 null) */
    public static void setTheaterImuListener(ImuReader.Listener l, android.os.Handler ui) {
        sTheaterListener = l;
        sTheaterListenerUi = ui;
    }

    /** 巨幕页只读访问共享 IMU(mPoll 状态行 stats/euler/回正;未启动=null) */
    public static ImuReader theaterImu() {
        GlassService s = sLive;
        return s != null ? s.mImu : null;
    }

    /** ARCH-1④: 巨幕 3DoF 共享 IMU 启停请求(写方不 import 内部状态,cmd 总线同形态) */
    public static void notifyTheaterImu(Context c, boolean on) {
        sendCmd(c, on ? "imuon" : "imuoff");
    }

    /** 共享 IMU 路由 sink: 巨幕会话在场→巨幕呈现;否则→桌面原路径(handoff 直投语义原样) */
    private volatile long mLastSinkPoseMs;   // P3.2 件3: 共享 sink 最近位姿时刻(自愈看门狗判据)

    private final ImuReader.PoseSink mSharedImuSink = new ImuReader.PoseSink() {
        @Override public void onPose(float x, float y, float z, float w) {
            mLastSinkPoseMs = android.os.SystemClock.uptimeMillis();   // P3.2 件3
            // DES-07 §5.3: XR 桥第二消费者分支(匿名回调内增分支, DEV-VD :82 允许项;
            // ARCH-1 报告预留的「二期 PoseHub 挂点即此路由器」兑现)。不 return, 不影响下游。
            // REV-01a P0-1: 本回调跑在 ImuUsb 线程(ImuReader readStream 直调), 以下三字段
            // 均主线程写——先快照到局部变量再判空, 消除读-判-用间的 stale/null 竞态
            // (对齐 :335 sTheaterSink 的既有样板)。快照语义保守: 分支逻辑与旧码逐位等价。
            XrBridgeSender xb = mXrBridge;
            if (xb != null) xb.onHeadPose(x, y, z, w);
            ImuReader.PoseSink t = sTheaterSink;
            if (t != null) { t.onPose(x, y, z, w); return; }
            // FIX-01②: handoff 期间 mIdle 还是 2D 待机(非 GlassPresentation),
            // 位姿直投 mDeskPres,首帧后视角无断档;常规路径 mIdle 即桌面(原 startDeskImu sink 体)
            Presentation idle = mIdle;
            GlassPresentation desk = mDeskPres;
            GlassPresentation gp = desk != null ? desk
                    : (idle instanceof GlassPresentation ? (GlassPresentation) idle : null);
            if (gp != null) gp.setPose(x, y, z, w);
        }
    };

    /** ARCH-1④: 桌面 IMU 授权宿主(冷却/日志保留原语义;流程收编 GlassUsbGranter 单一入口) */
    private final GlassUsbGranter.Host mImuGrantHost = new GlassUsbGranter.Host() {
        @Override public void onSilentGranted() {
            android.util.Log.i("GlassService", "IMU 权限: Shizuku 静默授权");
        }
        @Override public boolean onDialogNeeded(UsbManager um, UsbDevice d,
                    android.app.PendingIntent pi) {
            // DEV-V1UX(P0-6): 拒绝/失败后本插拔会话不再重复弹系统窗(实例标志随
            // 服务 stopSelf 重建自动复位);静默授权已生效时不进入本回调
            if (mUsbDialogShownThisSession) return false;
            mUsbDialogShownThisSession = true;
            try {
                um.requestPermission(d, pi);
                android.util.Log.i("GlassService", "IMU 权限请求已发(拒绝则桌面视角固定)");
                return true;
            } catch (Throwable t) {
                android.util.Log.w("GlassService", "IMU 权限请求失败 " + t);
                return true;   // 已尝试(原 catch 后落到底部 hasPermission 复查=不启动)
            }
        }
        @Override public void onDialogSendFailed(Throwable t) { }
    };
    /* ---- C2: 手机陀螺仪源(POINTER_SRC=2, docs/00 §2 回退主力) ---- */
    private PhoneGazeSource mPhoneGaze;
    private float mGazeYaw, mGazePitch;                 // 回正后 yaw/pitch(°, 已滤波)
    private final OneEuro mEuroGX = new OneEuro(1f, 0.007f, 1f);
    private final OneEuro mEuroGY = new OneEuro(1f, 0.007f, 1f);
    private long mLastGazeMs;
    /* DEV-AXIS: 阿西西整形链(死区0.012→EMA0.34→限幅±1;切线投影后归一化域, 仅本手机源路径) */
    private final GazeShaper mGazeShaper = new GazeShaper();
    private final float[] mGazeShaped = new float[2];  // 整形输出暂存(零堆分配)
    /* ---- V3-PAD(DES-05 §7.2): 四类型手柄选择器服务侧状态(全部私有实例字段) ----
     * 类型唯一写点=cmd ctrltype 分支(经 ConfigStore 落盘);本类零新增静态可变字段。 ---- */
    private final VirtualPadSource mVPad = VirtualPadSource.get();
    private String mCtrlType = ConfigStore.CTRL_T1;    // 当前类型(t1/t3/t4;onCreate 恢复)
    private long mConfirmFreezeUntil;                  // T4 确认去抖窗(§4.3: down 后 120ms 姿态帧丢弃)
    private float mGazeSens = 1f;                      // T4 灵敏度系数(§4.4;缺省 1.0=原行为)
    /* ---- DEV-CMDPAD(C): 命令手柄(调试 E2E 工具;padon 才生效,默认关=零行为) ----
     * 数据来自命令(cmd 总线/broadcast)的 VirtualPadSource 同构源;唯一管线读点变化=
     * ctrlOnline() 追加 isActive 项(默认 false,短路后与旧式逐位一致)。 */
    private final CmdPadSource mCmdPad = CmdPadSource.get();
    private int mCmdPadSrcRestore = -1;                // padon 前指针源(padoff 还原;-1=未接管)
    private final float[] mCmdPadProj = new float[2];  // padgyro 投影暂存(零堆分配)
    private boolean mTestMode;
    private boolean mDeskSettlePosted;   // 桌面 4s 稳定窗在途标志
    /* ---- FIX-01②: 2D→3D handoff 零空档 ----
     * mDeskPres 非 null = 桌面 Presentation 已叠上但首帧未就绪,2D 待机保持上屏;
     * 首帧就绪(FIX-01② VrGlRenderer 标志)才 dismiss 待机——任意时刻眼镜屏都有我方画面。
     * §9.7 红线: 4s 稳定窗时序未动(仍经 postDeskSettle 原样 4000ms),只推迟撤旧时机。 */
    private volatile GlassPresentation mDeskPres;   // REV-01a P0-1: IMU 线程读者(mSharedImuSink.onPose), 须 volatile + 局部快照(handoff 在途的桌面 Presentation)
    private boolean mHandoffWatchOn;              // 首帧观察器在途(200ms 轮询,上限 8s 兜底)
    /* (ARCH-1③ 死旋钮清理)DESK_ROLL 已删: 注释称「VrGlRenderer.drawSceneEye 消费」实为
     *  注释漂移——原 VrGlRenderer.mDeskRoll/setDeskRoll 已于 REV-01a P1-9 一并删除
     *  (全仓 grep 零调用, 渲染从未消费);cmd deskcw 保留同款 toast 回显(私有计数,
     *  渲染从未受其影响)。 */
    private int mDeskRollEcho = 0;   // deskcw 回显计数(原公开死旋钮退役后的私有残影, 不再外泄)
    private boolean mWantTest;   /* 粘性: showIdle 重建视图时保留测试模式 */
    /** 待机页是否为 VrController 的启动者(hideIdle 时只停自己启的,防误杀播放页连接) */
    private boolean mVrOwned;
    private final int[] mCounts = new int[6];
    private final boolean[] mPressed = new boolean[6];
    private String mVrState = "未启用";
    /** DEV-V1UX(P0-6): USB 系统弹窗冷却 —— 本插拔会话只弹一次(DES-01 §3.4 E1)。
     *  用实例字段而非 static: 服务随拔线 stopSelf 重建实例, 天然=「一次插拔会话」作用域,
     *  避免 static 标志跨会话残留导致下次插入不再弹窗。 */
    private boolean mUsbDialogShownThisSession = false;
    private float mPtrX = S / 2f, mPtrY = S / 2f;
    private float mYaw, mPitch, mRoll;
    private long mLastPoseMs;
    private long mPoseN, mPoseNLast;   // 诊断:位姿回调计数
    private int mCalibStep;            // 90° 校准向导:0=未进行 1=待记起点 2=待记终点
    private float mCalibYaw1;
    private float mPtrFx = S / 2f, mPtrFy = S / 2f;   // 3DoF 指向分量(合成前)
    private boolean mTouchOn;                          // 触摸接触(bit1)
    private int mTouchX, mTouchY;                      // 触点 0..255
    private int mTouchDownX, mTouchDownY;              // 本次接触起点
    private float mTouchMaxDisp;                       // 会话最大位移(内容 px)

    /** 长按 Home(0.6s)= 指针回正:重置 qRel 参考系,十字回到画面中心;桌面模式顺带头动回正 */
    private final Runnable mRecenterRun = new Runnable() {
        @Override public void run() {
            VrController.recenter();
            if (mImu != null) mImu.recenter();
            mEuroX.reset();
            mEuroY.reset();
            pushPose();
            android.util.Log.i("GlassService", "手柄: 指针回正");
        }
    };

    private final VrController.Listener mVrListener = new VrController.Listener() {
        @Override public void onButton(int bit, boolean down) {
            if (mDeskScene != null) mDeskScene.onButton(bit, down);   // 桌面交互路由(P2)
            if (bit == 0 && down) maybeDoubleTapRecenter();           // 双击触摸板回正(docs/07 §4.6)
            handleButton(bit, down);
        }
        @Override public void onPose(float[] q) {
            if (mDeskScene != null && VrController.getPointerSrc() != 2) {
                /* DEV-POINT: 新档消费 VrController 真四元数(tiltToQuat, 3D 手柄指向解锁);
                 * 旧档喂恒等(=改造前行为逐位还原, 射线恒正前)。源=2 时射线由手机陀螺仪驱动。 */
                mDeskScene.onHandlePose(mProjTan ? q : mQIdent);
            }
            handlePose(q);
        }
        @Override public void onTouch(int x, int y, boolean contact) {
            if (mDeskScene != null) mDeskScene.onTouch(x, y, contact);
            handleTouch(x, y, contact);
        }
        @Override public void onState(String s) {
            mVrState = s;
            if (!VrController.isConnected() && mStandby != null && !mTestMode) {
                mStandby.setPointer(mPtrX, mPtrY, false);   // 断连即隐藏指针
            }
            updateStandbyInfo();
        }
    };

    /** ARCH-1②: 控制源切换宿主回调(单监听,onCreate 注册)——启停手机陀螺仪源的
     *  唯一副作用点(原 togglePointerSrc/onPointerSrcCycle/SettingsUi 钩子 3 处散调收拢)。 */
    private final VrController.SrcListener mSrcListener = new VrController.SrcListener() {
        @Override public void onPointerSrcChanged(int src) { syncPhoneGaze(); }
    };

    /** V3-PAD(DES-05 §3.3): 虚拟手柄转发宿主——onTouch/onButton 直连 mVrListener 现有链
     *  (handleTouch/handleButton/maybeDoubleTapRecenter 原样复用);onState 不委托
     *  mVrListener(其断连隐指针分支以 VrController.isConnected() 为准,虚拟态可见性
     *  由 ctrlOnline() 在 pushPose/updateStandbyInfo 决定)。 */
    private final VirtualPadSource.Host mVPadHost = new VirtualPadSource.Host() {
        @Override public void onTouch(int x, int y, boolean contact) {
            if (mDeskScene != null) mDeskScene.onTouch(x, y, contact);
            handleTouch(x, y, contact);
        }
        @Override public void onButton(int bit, boolean down) {
            if (mDeskScene != null) mDeskScene.onButton(bit, down);
            if (bit == 0 && down) maybeDoubleTapRecenter();
            handleButton(bit, down);
        }
        @Override public void onState(String s) {
            mVrState = s;
            updateStandbyInfo();
        }
        @Override public void onGesture(String desc) {
            android.util.Log.i("GlassService", "虚拟手柄: " + desc);
        }
    };

    /** DEV-CMDPAD(C): 命令手柄转发宿主——与 mVPadHost 同位同链(桌面路由+handleTouch/
     *  handleButton/maybeDoubleTapRecenter 原样复用,零管线改动);onPose=padgyro 陀螺
     *  命令经 PointerProjector.projectGaze 投影直写指针(与 mGazeSink 同式单源),
     *  命令串行到达,padmove(触摸绝对)与 padgyro(角度)后写者赢,同多源既有语义。 */
    private final CmdPadSource.Host mCmdPadHost = new CmdPadSource.Host() {
        @Override public void onTouch(int x, int y, boolean contact) {
            if (mDeskScene != null) mDeskScene.onTouch(x, y, contact);
            handleTouch(x, y, contact);
        }
        @Override public void onButton(int bit, boolean down) {
            if (mDeskScene != null) mDeskScene.onButton(bit, down);
            if (bit == 0 && down) maybeDoubleTapRecenter();
            handleButton(bit, down);
        }
        @Override public void onPose(float yawDeg, float pitchDeg) {
            /* DEV-POINT: A/B 分支——新=切线透视(f=FOCAL_PX, 灵敏度后置);
             * 旧=线性角度缩放(原式, PTR_K)。命令陀螺无头系语义(合成相对偏移), 仅投影换。 */
            if (mProjTan) {
                PointerProjector.projectGaze(yawDeg, pitchDeg, S, PointerProjector.FOCAL_PX,
                        mGazeSens, mCmdPadProj);
            } else {
                PointerProjector.projectGazeLinear(yawDeg, pitchDeg, S, PTR_K, mGazeSens, mCmdPadProj);
            }
            mPtrX = PointerProjector.clampCoord(mCmdPadProj[0], S);
            mPtrY = PointerProjector.clampCoord(mCmdPadProj[1], S);
            pushPose();
        }
        @Override public void onEcho(String line) {
            android.util.Log.i("GlassService", "cmdpad " + line);
        }
    };

    /** 双击触摸板=回正(两次下降沿 <300ms;docs/07 §4.6) */
    private long mLastPadDownMs;
    private void maybeDoubleTapRecenter() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - mLastPadDownMs < 300 && mTouchMaxDisp < 20f) {
            VrController.recenter();
            if (mImu != null) mImu.recenter();   // 头动参考一并对齐, 桌面回正前
            mEuroX.reset();
            mEuroY.reset();
            android.util.Log.i("GlassService", "手柄: 双击触摸板回正");
        }
        mLastPadDownMs = now;
    }

    /* ---- C2: 手机陀螺仪源生命周期与数据流(docs/00 §2 POINTER_SRC=2) ---- */

    /** 手机源数据:桌面射线(源=2 时替换手柄射线) + 2D 指针投影(与手柄同一出口) */
    private final PhoneGazeSource.Sink mGazeSink = new PhoneGazeSource.Sink() {
        @Override public void onGaze(float[] qDelta, float yawDeg, float pitchDeg) {
            // V3-PAD(DES-05 §4.3): 确认去抖窗——down 已命中,窗内姿态帧丢弃(光标不漂移)
            if (android.os.SystemClock.uptimeMillis() < mConfirmFreezeUntil) return;
            if (mDeskScene != null && VrController.getPointerSrc() == 2) {
                mDeskScene.onHandlePose(qDelta);   // 射线方向改由手机驱动(DEV-POINT: 手机源 3D 本批不动)
            }
            long now = android.os.SystemClock.uptimeMillis();
            /* DEV-POINT: 新模型=切线投影 + 头系参考;旧模型=线性 + 世界系(A/B: projtan/projlin)。
             * 头系(EXP-05 §A1.3): w = conj(头Q)·u——头Q=眼镜 IMU 回正系快照(ImuReader.getPose,
             * 数值系=回正体轴 x右/y上/z后, 与 GL 一一对应, VrGlRenderer「G=Q 直接用」实测定案);
             * u=R(qDelta)·(0,0,−1)=手机相对回正方向(DEV-POINT: qDelta 现为持机回正系全姿态相对
             * ——PhoneGazeSource 已修「方向差 roll 盲」根因, 持机横滚不再旋转响应图案;
             * 联合回正语义: 回正刻手机前向=头前向=屏法向,
             * 双回正链 mRecenterRun 同拍还原)。头动时指针在头固定的 2D 页上钉住。
             * 无 IMU/位姿过期 → 退回世界系 yaw/pitch(原行为, EXP-05 §A1.3 退回语义)。 */
            float yawP = yawDeg, pitchP = pitchDeg;
            if (mProjTan) {
                ImuReader imu = mImu;
                if (imu != null && imu.poseAgeMs() < 500) {
                    imu.getPose(mHeadQ4);
                    PointerProjector.fwdOfQuat(qDelta, mGazeDir3);
                    PointerProjector.conjRotate(mHeadQ4, mGazeDir3);
                    PointerProjector.eulerOfDir(mGazeDir3, mGazeEul2);
                    yawP = mGazeEul2[0];
                    pitchP = mGazeEul2[1];
                }
            }
            mGazeYaw = mEuroGX.filter(yawP, now);
            mGazePitch = mEuroGY.filter(pitchP, now);
            if (VrController.getPointerSrc() != 2 || mIdle == null) return;
            if (now - mLastGazeMs < 16) return;    // ~60Hz
            mLastGazeMs = now;
            if (mProjTan) {
                PointerProjector.projectGaze(mGazeYaw, mGazePitch, S, PointerProjector.FOCAL_PX,
                        mGazeSens, mGazeProj);
                /* DEV-AXIS: 阿西西整形链(死区0.012→EMA α=0.34→限幅±1)·归一化域=像素偏移/f,
                 * 仅手机陀螺仪源(本 sink 即 T4/SRC=2 传感器路径;padgyro 测试驱动不整形);
                 * projlin A/B 旧路径不整形(逃生门与旧版逐位一致)。 */
                mGazeShaper.step(
                        (mGazeProj[0] - S / 2f) / PointerProjector.FOCAL_PX,
                        (mGazeProj[1] - S / 2f) / PointerProjector.FOCAL_PX,
                        mGazeShaped);
                mGazeProj[0] = S / 2f + mGazeShaped[0] * PointerProjector.FOCAL_PX;
                mGazeProj[1] = S / 2f + mGazeShaped[1] * PointerProjector.FOCAL_PX;
            } else {
                PointerProjector.projectGazeLinear(mGazeYaw, mGazePitch, S, PTR_K, mGazeSens, mGazeProj);
            }
            mPtrX = PointerProjector.clampCoord(mGazeProj[0], S);   // 钳位保留在最后(几何纯净)
            mPtrY = PointerProjector.clampCoord(mGazeProj[1], S);
            pushPose();   // → 待机页/测试页渲染更新(桌面 HUD P3 接)
        }
    };

    /** 手机源开关对齐:在屏 && 控制源==2 → 启动, 否则停(手动切换, 不做自动降级)。
     *  ARCH-1②: 切源副作用唯一触发点=VrController.SrcListener 回调(原 3 处散调收拢)。 */
    private void syncPhoneGaze() {
        boolean want = mIdle != null && VrController.getPointerSrc() == 2;
        if (want && mPhoneGaze == null) {
            mPhoneGaze = new PhoneGazeSource();
            mPhoneGaze.start(this, mGazeSink);
            mEuroGX.reset();
            mEuroGY.reset();
            mGazeShaper.reset();   // DEV-AXIS: 整形链与滤波同拍归零
        } else if (!want && mPhoneGaze != null) {
            mPhoneGaze.stop();
            mPhoneGaze = null;
        }
    }

    /** 外部命令入口:手机音量键确认 / 触屏双指回正(本 App Activity 前台时拦截转发) */
    public static void notifyPhoneConfirm(Context c) { sendCmd(c, "phoneconfirm"); }
    public static void notifyPhoneRecenter(Context c) { sendCmd(c, "phonerecenter"); }

    /* ---- V3-PAD(DES-05 §7.2): 类型绑定/在线判定/手柄段文案(全部新增私有方法+分支) ---- */

    /** 当前是否虚拟手柄类型(T3 模拟·触摸 / T4 模拟·指针) */
    private boolean isVirtualCtrl() {
        return !ConfigStore.CTRL_T1.equals(mCtrlType);
    }

    /** DES-05 §3.4: 控制源在线判定(本批唯一必增行为点)——T3/T4 看虚拟源 isActive(),
     *  T1 看 BLE;T3/T4 下 BLE 未连不再导致指针静默失效。原 VrController.isConnected()
     *  读点(pushPose ×2 / updateStandbyInfo ×1)替换为本方法。
     *  DEV-CMDPAD(C): T1 分支追加命令手柄 isActive 项——padon 调试语义下指针可见
     *  (无真柄无虚拟类型时 pushPose 的 setPointer(true) 需要在线态);默认关时该项
     *  恒 false,短路后与旧式逐位一致。 */
    private boolean ctrlOnline() {
        if (isVirtualCtrl()) return mVPad.isActive();
        return VrController.isConnected() || mCmdPad.isActive();
    }

    /** 手柄类型绑定(幂等;cmd ctrltype 唯一触发+onCreate 恢复):置 SRC+切 Listener
     *  提供方+(T4)手机源启停(经 setter 内 SrcListener)。切模拟不断 BLE(§2.2):
     *  只摘/回挂服务侧 mVrListener,GATT 连接态原样保留。 */
    private void rebindCtrlSource() {
        mCtrlType = ConfigStore.getCtrlType(this);
        if (ConfigStore.CTRL_T4.equals(mCtrlType)) {
            VrController.setPointerSrc(2);   // T4=手机陀螺仪源(setter 回调启停手机源)
        } else if (ConfigStore.CTRL_T3.equals(mCtrlType)) {
            VrController.setPointerSrc(1);   // T3 借道 SRC=1 管线(触点绝对映射,数据源直喂)
        } else if (VrController.getPointerSrc() == 2) {
            VrController.setPointerSrc(0);   // 回 T1:从手机源退出到指向子模式
        }
        if (isVirtualCtrl()) {
            VrController.removeListener(mVrListener);   // 提供方切换:服务侧不再消费 BLE 事件
            mVPad.start(mVPadHost);
        } else {
            mVPad.stop();
            if (mVrOwned || mIdle != null) VrController.start(this, mVrListener);   // 原路径
            else VrController.addListener(mVrListener);   // 未启过 BLE:只回挂,不自行开扫描
        }
        refreshFgNoti();          // §7.2-4: 通知栏「手柄面板」action 随类型
        updateStandbyInfo();      // 状态行/Dock 手柄格即时刷新(§8 清单9: ≤1s 生效)
        android.util.Log.i("GlassService", "V3-PAD: ctrltype=" + mCtrlType
                + " src=" + VrController.getPointerSrc()
                + " bleConn=" + VrController.isConnected());
    }

    /** showIdle/showDesk 原直启点收口(两处调用点替换,均在本批枚举):按当前类型决定
     *  挂虚拟源还是走原 VrController.start(T1 行为逐位一致);模拟态不启 BLE。 */
    private void ensureCtrlBound() {
        if (isVirtualCtrl()) {
            mVPad.start(mVPadHost);
            return;
        }
        VrController.start(this, mVrListener);
    }

    /** V3-PAD §6-5: 状态行手柄段——T1「手柄 85%」;T3/T4「手柄 · 模拟触摸」;
     *  BLE 在线但选模拟 → 追加「真柄在线未使用」(不断链可见性,§2.2)。 */
    private String padSegment() {
        if (isVirtualCtrl()) {
            String s = "手柄 · " + ConfigStore.ctrlTypeName(mCtrlType);
            if (VrController.isConnected()) s += " · 真柄在线未使用";
            return s;
        }
        int batt = VrController.getBattery();
        return "手柄 " + (batt >= 0 ? batt + "%" : "--");
    }

    /** V3-PAD §6-3: Dock「手柄」格标签(当前类型+在线态;命中区/坐标零改动) */
    private String padCellLabel() {
        if (!ctrlOnline()) return "手柄·未连接";
        return "手柄·" + ConfigStore.ctrlTypeName(mCtrlType);
    }

    /** V3-PAD §6-3/6-4: Dock「手柄」格动作——眼镜端只出可见提示,拉起手机端
     *  (模拟类型→手柄面板,T1→参数化测试页);眼镜端测试页仅诊断 cmd "test" 可入。 */
    private void padCellAction() {
        if (mStandby != null) {
            mStandby.setStatusLine("手柄设置与测试在手机 App", StandbyView.STATUS_GUIDE);
        }
        try {
            Intent it = new Intent(this, isVirtualCtrl() ? CtrlPadActivity.class
                    : ControllerTestActivity.class);
            if (isVirtualCtrl()) it.putExtra("mode", mCtrlType);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
        } catch (Throwable t) {
            android.util.Log.w("GlassService", "拉起手机端手柄页失败 " + t);
        }
    }

    /** V3-PAD §7.2-4: FGS 常驻通知随类型刷新——T3/T4 生效期附「手柄面板」action
     *  (startForeground 同 id 重发;T1 回基本通知)。onCreate 原构建保持不动。 */
    private void refreshFgNoti() {
        try {
            Notification.Builder b = new Notification.Builder(this, CH)
                    .setSmallIcon(android.R.drawable.ic_media_play)
                    .setContentTitle("GlassTheater")
                    .setContentText(isVirtualCtrl()
                            ? "手柄 · " + ConfigStore.ctrlTypeName(mCtrlType) + " 生效中"
                            : "眼镜服务运行中")
                    .setOngoing(true)
                    .addAction(mirrorAction());
            if (isVirtualCtrl()) b.addAction(padAction());
            Notification n = b.build();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, n,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(1, n);
            }
        } catch (Throwable t) {
            android.util.Log.w("GlassService", "通知刷新失败 " + t);
        }
    }

    /** [手柄面板] action(PendingIntent → CtrlPadActivity,携带当前模式) */
    private Notification.Action padAction() {
        Intent it = new Intent(this, CtrlPadActivity.class);
        it.putExtra("mode", mCtrlType);
        android.app.PendingIntent pi = android.app.PendingIntent.getActivity(this, 1, it,
                android.app.PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(null, "手柄面板", pi).build();
    }

    /* ---- V3-PAD(DES-05): 选择器/面板手机端静态入口(cmd 总线包装,零新增静态可变字段) ---- */

    /** 选择器类型切换(MainActivity 调;类型先落盘 ConfigStore,服务端回读绑定) */
    public static void notifyCtrlType(Context c) { sendCmd(c, "ctrltype"); }

    /** DEV-CMDPAD(C): 命令手柄 cmd 总线公共出口(CmdPadReceiver 转发用)——broadcast
     *  与 in-app 命令同一条解析路径(onStartCommand 分支),语义单源。 */
    public static void cmdPad(Context c, String cmd) { sendCmd(c, cmd); }

    /** 面板「翻页」钮(dir=+1 下一页 / -1 上一页;落 pageStep 同一入口,§3.2) */
    public static void notifyPadPage(Context c, int dir) {
        try {
            Intent i = new Intent(c, GlassService.class);
            i.putExtra("cmd", "padpage");
            i.putExtra("dir", dir);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable ignored) { }
    }

    /** T4 灵敏度档切换(测试页调;服务端回读档位刷新系数) */
    public static void notifyGazeSens(Context c) { sendCmd(c, "gazesens"); }

    /** One-tap: desk mode + show now (glasses must be plugged)
     *  ARCH-1②: 直写 sDeskMode 收编为 cmd desk3d(既有分支内 sDeskMode=true 原样);
     *  start+cmd 合并为单条 startForegroundService 意图,主线程一跳即达。 */
    public static void enable3dDesk(Context c) {
        sendCmd(c, "desk3d");
    }

    /** DEV-V1UX(P0-3/C4 接线): 桌面 cmd 分支「desk2d」已存在(onStartCommand 内 sDeskMode=false;
     *  hideIdle), 此处只补对称静态包装, 复用既有 2D 路径 —— 不动 showIdle 逻辑。
     *  ARCH-1②: 直写 sDeskMode 收编为 cmd desk2d,同 enable3dDesk 单意图化。 */
    public static void disable3dDesk(Context c) {
        sendCmd(c, "desk2d");
    }

    /** ARCH-1②(VER-02 §2.2 方案1): 巨幕/镜像会话接管标志写入口——写方不再 import
     *  静态字段,经 cmd theaterEnter/theaterExit 置实例态 mTheaterActive;将来串流会话
     *  第三态在此状态机上长。cmd 意图即前台服务启动(同原 start(this) 语义)。 */
    public static void notifyTheater(Context c, boolean enter) {
        sendCmd(c, enter ? "theaterEnter" : "theaterExit");
    }

    /** FIX-01③: 设备页「眼镜画面」软开关(cmd 总线;on=true 点亮/false 关闭)。
     *  DP Alt Mode 无公开断开 API,语义=撤/恢复我方 Presentation,不新增 static 可变字段。 */
    public static void setScreenOn(Context c, boolean on) {
        start(c);
        sendCmd(c, on ? "screenon" : "screenoff");
    }

    /** FIX-01④: 指针链路诊断 dump 入口(诊断中心「手柄」区;cmd 总线同链路——
     *  本服务 exported=false,ROM 禁 shell 直启,用户侧只能从 App 内触发) */
    public static void deskDiag(Context c) {
        start(c);
        sendCmd(c, "deskdiag");
    }

    /** DEV-VD: 应用上镜自检入口(诊断中心「眼镜」区;deskDiag 同款 cmd 总线形态) */
    public static void vdTest(Context c) {
        start(c);
        sendCmd(c, "vdtest");
    }

    /** DEV-VD2: 强制回收上镜会话(诊断 broadcast VD_STOP 用;免 UI 收尾) */
    public static void vdStop(Context c) {
        start(c);
        sendCmd(c, "vdstop");
    }

    /** DES-VR01 K2(P3 迭代四): WALL_Z 运行时落到渲染顶点——巨幕渲染 quad 的距离是
     *  renderer 实例字段(构造时从 WALL_Z 快照), 广播只写静态不影响已建会话。
     *  此处经 GlassPresentation.setScreenParams 既有公共口把新距离下发给全部在屏
     *  Presentation(巨幕/桌面), DeskScene 命中代理由 GL 线程条件重建(既有)——
     *  描/hit 双面同帧生效;默认 3.0 从不广播=逐位同旧。 */
    public static void applyWallZ(Context c) {
        start(c);
        sendCmd(c, "applywallz");
    }

    /** DEV-VD3(修正二): 真实应用画面检查入口(诊断中心+broadcast;手工清单 #3/#4 自动化) */
    public static void vdAppCheck(Context c) {
        start(c);
        sendCmd(c, "vdappcheck");
    }

    /* ==================== DES-07 §5.3: XR 静态包装区(vdTest/vdStop 同款形态) ====================
     * 五个 public static 只读包装方法(方法非可变字段, 刹车令对照); receiver/诊断页统一入口。
     * runtime 包名定案 com.vrglass.glasstheater.xr(DES-07 评审意见①, P1a patch P2 批对齐)。 */

    /** runtime 包名(包名对齐定案;与 xr/patch 协议单源一致) */
    public static final String XR_RUNTIME_PKG = "com.vrglass.glasstheater.xr";
    /** runtime→壳 事件动作前缀(XrEventReceiver/XrDiagReceiver 同源) */
    public static final String XR_EVENT_PREFIX = "com.vrglass.glasstheater.xr.";
    /** runtime 已断开仲裁时长(ms): 心跳缺失(3s×4=12s, §3.2 看门狗语义; P2 用心跳刷新惰性判) */
    public static final long XR_HEARTBEAT_TIMEOUT_MS = 12000;

    /** cmd 总线入口: xron/xroff/xrenter/xrexit/xrstop/xrstate + receiver 转发事件面 */
    public static void xrEvent(Context c, String ev) {
        start(c);
        sendCmd(c, ev);
    }

    /** 桥总开关(诊断页/设置; 默认关)。 */
    public static void xrSetEnabled(Context c, boolean on) {
        start(c);
        sendCmd(c, on ? "xron" : "xroff");
    }

    /** xrprefs/xr_enabled 读取(默认关; DES-07 §6 P2) */
    public static boolean xrEnabled(Context c) {
        try {
            return c.getApplicationContext().getSharedPreferences("xrprefs", Context.MODE_PRIVATE)
                    .getBoolean("xr_enabled", false);
        } catch (Throwable t) { return false; }
    }

    private static void setXrEnabled(Context c, boolean on) {
        try {
            c.getApplicationContext().getSharedPreferences("xrprefs", Context.MODE_PRIVATE)
                    .edit().putBoolean("xr_enabled", on).commit();
        } catch (Throwable ignored) { }
    }

    /** runtime 是否已安装(PackageManager 探测, §7.1 行 2) */
    public static boolean xrRuntimeInstalled(Context c) {
        try {
            c.getPackageManager().getPackageInfo(XR_RUNTIME_PKG, 0);
            return true;
        } catch (Throwable t) { return false; }
    }

    /**
     * runtime stopped 态检测(XR-P1B §11 现场定案: system_server 重启后包回 stopped,
     * broker provider 不注册, loader 报 -51)。ApplicationInfo.FLAG_STOPPED 逐位判。
     * 提示不代操作(VD3 产品原则): 不自动 monkey 拉起, 由壳提示用户引导。
     */
    public static boolean xrRuntimeStopped(Context c) {
        try {
            android.content.pm.ApplicationInfo ai =
                    c.getPackageManager().getApplicationInfo(XR_RUNTIME_PKG, 0);
            return (ai.flags & android.content.pm.ApplicationInfo.FLAG_STOPPED) != 0;
        } catch (Throwable t) { return true; }
    }

    /** 用户可见一行状态(诊断页 XR 卡; 只读) */
    public static String xrStateLine(Context c) {
        if (!xrEnabled(c)) return "XR 桥关(默认)";
        if (!xrRuntimeInstalled(c)) return "XR: runtime 未安装";
        GlassService s = sLive;
        if (s == null) return "XR: 服务未运行";
        StringBuilder sb = new StringBuilder("XR: ").append(s.mXrActive ? "会话中" : "待机");
        if (s.mXrBridge != null) {
            sb.append(" [");
            s.mXrBridge.dumpDiag(sb);
            sb.append("]");
        }
        return sb.toString();
    }

    /* ---- DEV-V1UX(P0-2): 手机端状态卡只读查询 ----
     * 仅新增 static 只读方法, 不触碰 reconcile/稳定窗/sPlaying 协议(DES-02 §4 #2)。
     * VER-02 刹车令: 不新增 public static 可变字段 —— 存活标志私有化, 外部经 isServiceUp() 只读。 */

    /** 服务存活标志(私有; onCreate/onDestroy 维护; 外部只读走 isServiceUp()) */
    private static volatile boolean sUp = false;

    /** DEV-DESK2D(F9): 镜像投屏请求标志(DES-04 §6.2 辅通道)。DES-04 原文为 public static,
     *  按 VER-02 刹车令「不新增 public static 可变字段」私有化——MainActivity 经
     *  consumeMirrorRequest() 读清(读到即消费并跳 MirrorActivity)。 */
    private static volatile boolean sMirrorRequested = false;

    /** 读清投屏请求标志(MainActivity 前台轮询用;true=有一次待处理请求) */
    public static boolean consumeMirrorRequest() {
        boolean v = sMirrorRequested;
        sMirrorRequested = false;
        return v;
    }

    /** 服务是否在跑(状态卡「当前模式」行用; 只读, 外部不可写) */
    public static boolean isServiceUp() { return sUp; }

    /** 眼镜 IMU USB 设备(12d1:107E)是否已插入 */
    public static boolean hasImuDevice(Context c) {
        try {
            UsbManager um = (UsbManager) c.getSystemService(Context.USB_SERVICE);
            return ImuReader.findDevice(um) != null;
        } catch (Throwable t) { return false; }
    }

    /** 眼镜 IMU USB 是否已授权(未插入= false, 用 hasImuDevice 区分三种态) */
    public static boolean isUsbGranted(Context c) {
        try {
            UsbManager um = (UsbManager) c.getSystemService(Context.USB_SERVICE);
            UsbDevice d = ImuReader.findDevice(um);
            return d != null && um.hasPermission(d);
        } catch (Throwable t) { return false; }
    }

    /** 当前模式文本(状态卡; 只读 sDeskMode, 不改默认值) */
    public static String currentMode() {
        if (!sUp) return "服务未运行";
        return sDeskMode ? "VR(3D 桌面)" : "标准(2D 待机)";
    }

    private static void sendCmd(Context c, String cmd) {
        try {
            Intent i = new Intent(c, GlassService.class);
            i.putExtra("cmd", cmd);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable ignored) { }
    }

    private static float clampf(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** One Euro 滤波(Casiez 2012): 自适应低通, 静止稳、快动跟手 */
    static class OneEuro {
        private final float mMinCutoff, mBeta, mDCutoff;
        private boolean mInit;
        private float mPrev, mPrevD;
        private long mPrevT;

        OneEuro(float minCutoff, float beta, float dCutoff) {
            mMinCutoff = minCutoff;
            mBeta = beta;
            mDCutoff = dCutoff;
        }

        void reset() { mInit = false; mPrevD = 0f; }

        float filter(float v, long tMs) {
            if (!mInit) { mInit = true; mPrev = v; mPrevT = tMs; return v; }
            float dt = (tMs - mPrevT) * 0.001f;
            mPrevT = tMs;
            if (dt <= 0f) return v;
            float dx = (v - mPrev) / dt;                    // 速度估计(经低通)
            float ad = alpha(dt, mDCutoff);
            float dxHat = ad * dx + (1f - ad) * mPrevD;
            mPrevD = dxHat;
            float cutoff = mMinCutoff + mBeta * Math.abs(dxHat);   // 速度自适应截止
            float a = alpha(dt, cutoff);
            float vHat = a * v + (1f - a) * mPrev;          // 指数平滑
            mPrev = vHat;
            return vHat;
        }

        private static float alpha(float dt, float cutoff) {
            float tau = 1f / (2f * (float) Math.PI * cutoff);
            return 1f / (1f + tau / dt);
        }
    }

    /** 姿态→内容坐标指针:指向投影模型。回调四元数即 qRel(相对最近一次回正),
     *  v = R(qRel)·(0,0,-1) 为指向单位向量,透视投影 px=800+(vx/−vz)·K,py=800−(vy/−vz)·K
     *  DEV-CMDPAD(A): 投影公式已收进 PointerProjector(VER-02 §2.4 接缝抽取,同输入同
     *  输出零行为变化);本方法只留时序状态(OneEuro/60Hz 节流)与调试欧拉角回显。 */
    private void handlePose(float[] q) {
        // 倾斜+磁偏航(e-compass): pitch 驱动纵向, yaw 驱动横向 → 完整 2D 指向
        float[] t = new float[3];
        VrController.getTilt(t);
        float sx = PTR_INVERT_X != 0 ? -1f : 1f;
        float sy = PTR_INVERT_Y != 0 ? -1f : 1f;
        long nowMs = android.os.SystemClock.uptimeMillis();
        PointerProjector.project(t[0], t[1], S, PTR_K, PTR_INVERT_X, PTR_INVERT_Y, mProj);
        mPtrFx = PointerProjector.clampCoord(mEuroX.filter(mProj[0], nowMs), S);   // One Euro: 静稳+动态跟手
        mPtrFy = PointerProjector.clampCoord(mEuroY.filter(mProj[1], nowMs), S);
        // 欧拉角(测试页显示,相对回正参考)
        mYaw = t[2] * sx;
        mPitch = t[0] * sy;
        mRoll = t[1] * sx;
        mPoseN++;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - mLastPoseMs < 16) return;   // ~60Hz 节流
        mLastPoseMs = now;
        pushPose();
    }

    private void pushPose() {
        if (mIdle == null) return;
        // 双模式合成:触摸源+接触中 → 触点瞬移;抬手停在原地;指向源 → 3DoF 投影
        if (VrController.getPointerSrc() == 1 && mTouchOn) {
            mPtrX = clampf(mTouchX / 255f * S, 120, S - 120);
            mPtrY = clampf(mTouchY / 255f * S, 120, S - 120);
        } else if (VrController.getPointerSrc() == 0 || !mTouchOn) {
            if (VrController.getPointerSrc() == 0) { mPtrX = mPtrFx; mPtrY = mPtrFy; }
            // 源==1 且未接触:保持原地(不回落、不淡出)
        }
        boolean pressing = mTouchOn || mPressed[0];   // 触摸接触或扳机按下 → 光标按下态
        if (mTestMode && mTestPad != null) {
            mTestPad.setTouch(mTouchX, mTouchY, mTouchOn);
            mTestPad.setPtrPressed(pressing);
            mTestPad.update(mPressed, mCounts, mYaw, mPitch, mRoll,
                    mPtrX, mPtrY, ctrlOnline());   // V3-PAD §3.4: 原 isConnected() 读点替换
        } else if (mStandby != null && mVdPres == null) {
            // DEV-VD: 上镜态 2D 桌面被 VD 呈现覆盖,暂停其位姿重绘(§8.2: 合成器只画 VD 纹理)
            mStandby.setPtrPressed(pressing);
            mStandby.setPointer(mPtrX, mPtrY, ctrlOnline());   // V3-PAD §3.4: 原读点替换
            /* ★ 2026-10-18 阶段一②：指针是**高频**更新源(触摸/陀螺 ~60-200Hz)，
             * 以前靠 View.invalidate() 由窗口合成器上屏；现在待机页只是离屏画布，
             * 必须跟着重画+上传，否则指针会"只有 1Hz 时钟在动、光标卡住"。
             * 节流到 ~60Hz(16ms) 与原来 View 重绘节奏同级，避免每帧 1600² 上传把
             * CPU/带宽打满。 */
            long nowP = android.os.SystemClock.uptimeMillis();
            if (nowP - mLastStandbyPushMs >= 16) {
                mLastStandbyPushMs = nowP;
                pushStandbyToGl();
            }
        }
        if (mVdPres != null && mVd != null) {
            mVd.onPointer(mPtrX, mPtrY);   // DEV-VD: VD 光标跟随(§8.3 Y−350 映射在会话内)
        }
    }

    /** 触摸板:接触沿/拖动/抬手。bit1 下降沿 + 会话位移 <40 内容px = 轻点确认 */
    private void handleTouch(int x, int y, boolean contact) {
        if (contact && !mTouchOn) {                 // 接触开始
            mTouchDownX = x;
            mTouchDownY = y;
            mTouchMaxDisp = 0f;
            if (mVdPres != null && mVd != null) mVd.onPadContact();   // DEV-VD: 拖动注入起点
        } else if (contact) {                        // 拖动:累计最大位移
            float dx = Math.abs(x / 255f * S - mTouchDownX / 255f * S);
            float dy = Math.abs(y / 255f * S - mTouchDownY / 255f * S);
            mTouchMaxDisp = Math.max(mTouchMaxDisp, Math.max(dx, dy));
            if (mVdPres != null && mVd != null) mVd.onPadMove();      // DEV-VD: 150ms 节流步进 swipe
        } else if (!contact && mTouchOn) {           // DEV-DESK2D(P1): 抬手横向滑动=翻页脉冲(DES-04 §2)
            float dx = (x - mTouchDownX) / 255f * S;
            float dy = (y - mTouchDownY) / 255f * S;
            if (mVdPres != null && mVd != null) {
                mVd.onPadLift(mTouchMaxDisp, dx);   // DEV-VD: 快滑(接触位移>300px,§8.3)
            } else if (!mTestMode && mStandby != null && mTouchMaxDisp >= 160f) {
                if (Math.abs(dx) > Math.abs(dy) * 1.5f) {
                    mStandby.pageStep(dx < 0 ? 1 : -1);   // 左滑=下一页(与手机桌面惯例一致)
                }
            }
        }
        mTouchOn = contact;
        if (contact) { mTouchX = x; mTouchY = y; }
        pushPose();
    }

    /** 主确认动作:扳机按下与触摸板轻点共用 */
    private void handlePrimaryDown() {
        if (mVdPres != null && mVd != null) {      // DEV-VD: 上镜态确认=注入 tap(§8.3,不碰桌面命中表)
            mVd.injectTapAt(mPtrX, mPtrY);
            return;
        }
        if (mTestMode) {
            if (mCalibStep == 1) {                   // 校准①:记起点
                mCalibYaw1 = mYaw;
                mCalibStep = 2;
                if (mTestPad != null) mTestPad.setCalib(2);
                toast("已记录起点,沿桌面边缓慢转 90°");
                return;
            }
            if (mCalibStep == 2) { finishCalib(); return; }
            if (mTestPad == null) return;
            if (mTestPad.hitCalib(mPtrX, mPtrY)) {
                mCalibStep = 1;
                mTestPad.setCalib(1);
                toast("把任一条棱对准桌面边角,按扳机开始");
                return;
            }
            if (mTestPad.hitSrc(mPtrX, mPtrY)) { togglePointerSrc(); return; }
            if (mTestPad.hitAxis(mPtrX, mPtrY)) {
                VrController.AXIS_PRESET = (VrController.AXIS_PRESET + 1) % 6;
                VrController.resetAttitude();        // 轴向变了,姿态作废重初始化
                pushPose();
                toast("轴向预设 → " + VrController.AXIS_PRESET);
                return;
            }
            if (mTestPad.hitExit(mPtrX, mPtrY)) { exitTest(); return; }
            pushPose();
        } else {
            dispatchStandbyRegions();   // DEV-DESK2D: hit 区域表分发(DES-04 §5,原 hitTest/hitMode 两分支替换)
        }
    }

    /** DEV-DESK2D: 待机桌面命中区域分发(DES-04 §5 命中区域表;轻点与扳机共用同一路径)。
     *  只增分支: 不碰 reconcile/稳定窗/sPlaying 写点;动作落点全部现成链路或本批复增私有方法。 */
    private void dispatchStandbyRegions() {
        if (mStandby == null) return;
        int r = mStandby.hit(mPtrX, mPtrY);
        if (r >= StandbyView.R_APP0 && r <= StandbyView.R_APP7) {   // 覆盖层应用格(浮层态才命中)
            mStandby.flashRegion(r);
            launchApp(mStandby.appPkg(r - StandbyView.R_APP0));
            return;
        }
        switch (r) {
            case StandbyView.R_TEST:   mStandby.flashRegion(r); padCellAction(); break;   // V3-PAD §6-3: 测试格→手柄格
            case StandbyView.R_MODE:   mStandby.flashRegion(r); toggleStandbyMode(); break;
            case StandbyView.R_OFF:    mStandby.flashRegion(r); softCloseScreen(); break;
            case StandbyView.R_BRI:    mStandby.toggleTray(); break;   // 开/合托盘(托盘本身即反馈,免闪)
            case StandbyView.R_BRI0:   mStandby.flashRegion(r); applyBrightness(0.15f); break;
            case StandbyView.R_BRI1:   mStandby.flashRegion(r); applyBrightness(0.40f); break;
            case StandbyView.R_BRI2:   mStandby.flashRegion(r); applyBrightness(0.70f); break;
            case StandbyView.R_BRI3:   mStandby.flashRegion(r); applyBrightness(1.00f); break;
            case StandbyView.R_HIST:   mStandby.flashRegion(r); launchHist(); break;
            case StandbyView.R_MED0:
            case StandbyView.R_MED1:
            case StandbyView.R_MED2:
            case StandbyView.R_MED3:
                mStandby.flashRegion(r);
                launchFromCard(r - StandbyView.R_MED0);
                break;
            case StandbyView.R_PGL:    mStandby.pageStep(-1); break;
            case StandbyView.R_PGR:    mStandby.pageStep(1); break;
            case StandbyView.R_MIRROR: mStandby.flashRegion(r); requestMirror(); break;
            case StandbyView.R_APPS:   mStandby.toggleAppOverlay(); break;   // 开/关覆盖层
            default: break;                                            // R_NONE: 无区域不动作
        }
    }

    /** 指针源切换(测试页):0/1 循环;C2 手机源(2)从桌面设置/ControllerTest 切。
     *  ARCH-1②: 走 setter(启停手机源经 SrcListener 在 setter 内完成),此处只留 toast+重投影。 */
    private void togglePointerSrc() {
        VrController.setPointerSrc(VrController.getPointerSrc() == 1 ? 0 : 1);
        toast("指针源 → " + (VrController.getPointerSrc() == 1 ? "触摸板" : "3DoF 指向"));
        pushPose();
    }

    private void handleButton(int bit, boolean down) {
        if (bit < 0 || bit > 5) return;
        mPressed[bit] = down;
        if (bit == 4) {   // Home:VD 态短按=退出上镜(§8.2/§8.3);长按=指针回正(语义不变)
            if (down) {
                mHomeDownMs = android.os.SystemClock.uptimeMillis();
                mHandler.postDelayed(mRecenterRun, 600);
            } else {
                mHandler.removeCallbacks(mRecenterRun);
                if (mVdPres != null
                        && android.os.SystemClock.uptimeMillis() - mHomeDownMs < 600) {
                    exitVd();   // DEV-VD: 本地毁 VD 回桌面,不注入
                }
            }
        }
        if (!down) return;
        mCounts[bit]++;
        if (bit == 1 && mTouchOn && mTouchMaxDisp < 40f) {
            android.util.Log.i("GlassService", "手柄: 触摸按压点击 ("
                    + mTouchX + "," + mTouchY + ") disp=" + (int) mTouchMaxDisp);
            handlePrimaryDown();   // 按压触摸板 = 点击(位移小才有效)
        }
        if (mTestMode) {
            if (mTestPad != null) mTestPad.flash(bit);
            if (bit == 5) {                                   // 返回键
                if (mCalibStep != 0) cancelCalib();           // 校准中=取消向导
                else exitTest();
            } else if (bit == 0) {
                handlePrimaryDown();
            } else {
                pushPose();
            }
        } else {
            if (bit == 0) {
                dispatchStandbyRegions();   // DEV-DESK2D: 扳机与轻点同一命中表(原 hitTest/hitMode 分支替换)
            } else if (bit == 5 && mVdPres != null && mVd != null) {
                mVd.injectBack();           // DEV-VD: VD 态返回=App 内返回(§8.3 keyevent 4)
            } else if (bit == 5 && mStandby != null) {
                mStandby.dismissTop();      // DEV-DESK2D: 返回键=关最上层浮层(DES-04 §2,覆盖层→托盘)
            }
        }
    }

    /** 校准终点:Δ=|yaw2−yaw1|,越接近 90° 越好;|Δ−90|>40° 判失误不计入 */
    private void finishCalib() {
        float d = mYaw - mCalibYaw1;
        if (d > 180f) d -= 360f;
        if (d < -180f) d += 360f;
        d = Math.abs(d);
        mCalibStep = 0;
        if (Math.abs(d - 90f) > 40f) {
            if (mTestPad != null) mTestPad.setCalib(4);
            toast("校准失误:Δ=" + Math.round(d) + "°(需接近 90°),未修改量程,可重试");
            android.util.Log.i("GlassService", "校准失败 Δ=" + d);
        } else {
            float factor = 90f / d;
            VrController.calibrateGyroScale(factor);
            if (mTestPad != null) mTestPad.setCalib(0);
            toast("量程校准成功:Δ=" + Math.round(d) + "°,量程 ×"
                    + String.format("%.2f", factor));
        }
        pushPose();
    }

    private void cancelCalib() {
        mCalibStep = 0;
        if (mTestPad != null) mTestPad.setCalib(0);
        toast("校准已取消");
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    /* ==================== DEV-DESK2D: 2D 桌面功能私有方法(DES-04 §1.3/§6) ====================
     * 纪律: 本段只增私有方法与实例字段,不改 reconcile/稳定窗/sPlaying 写点(红线#2);
     * 色值/几何全部在 StandbyView,服务侧只管数据与动作。 */

    /** FIX-01③ 语义抽取(DEV-DESK2D 复用): 软关闭=撤我方 Presentation 让眼镜屏自然休眠。
     *  设备页 cmd「screenoff」与桌面 R_OFF 同走此处,勿两处漂移(对接 FIX-01,不重复实现)。 */
    private void softCloseScreen() {
        ModePrefs.setScreenOff(this, true);
        hideIdle();   // 撤我方 Presentation → 屏回系统态自然休眠;reconcile 按位不上屏
        android.util.Log.i("GlassService", "眼镜画面: 已软关闭");
    }

    /** DEV-DESK2D(F5): 亮度四档(DES-04 §4.1 #12)——Presentation 窗 screenBrightness,
     *  零权限(SettingsUi :81-93 同语义先例);mBriPct 回喂 View 托盘/Dock 标签。 */
    private void applyBrightness(float f) {
        mBriPct = Math.round(f * 100f);
        if (mStandby != null) mStandby.setBrightnessPct(mBriPct);
        Window w = mIdle != null ? mIdle.getWindow() : null;
        if (w == null) return;
        try {
            WindowManager.LayoutParams a = w.getAttributes();
            a.screenBrightness = Math.max(0.02f, f);
            w.setAttributes(a);
        } catch (Throwable t) {
            android.util.Log.w("GlassService", "亮度设置失败 " + t);
        }
    }

    /** DEV-DESK2D(F9): 手机投眼镜遥控触发(DES-04 §6.1)——置标志(MainActivity 前台辅通道)
     *  + heads-up 通知([开始投屏] action 主通道) + 状态行提示 10s。系统同意窗必须由前台
     *  Activity 发起(系统限制),眼镜端职责=「把手机送到确认窗前」。 */
    private void requestMirror() {
        sMirrorRequested = true;
        mMirrorTipUntil = android.os.SystemClock.uptimeMillis() + 10000;
        if (mStandby != null) {
            mStandby.setStatusLine("投屏请求已发:解锁手机点「开始投屏」", StandbyView.STATUS_GUIDE);
        }
        postMirrorHeadsUp();
        android.util.Log.i("GlassService", "镜像: 投屏请求已发(标志+heads-up)");
    }

    /** DEV-DESK2D(F9 主通道): heads-up 通知(IMPORTANCE_HIGH 临时通道,点通知=进 MirrorActivity;
     *  不做超时撤回——通知栏可补点,防打扰不做重发,DES-04 §4.4)。 */
    private void postMirrorHeadsUp() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(CH_HI, "投屏请求",
                    NotificationManager.IMPORTANCE_HIGH));
            Notification n = new Notification.Builder(this, CH_HI)
                    .setSmallIcon(android.R.drawable.ic_media_play)
                    .setContentTitle("投屏请求")
                    .setContentText("眼镜端请求把手机画面投到眼镜,点按开始")
                    .setAutoCancel(true)
                    .addAction(mirrorAction())
                    .build();
            nm.notify(NOTI_MIRROR, n);   // 独立 id,不动 FGS 前台通知(id=1)
        } catch (Throwable t) {
            android.util.Log.w("GlassService", "heads-up 通知失败 " + t);
        }
    }

    /** [开始投屏] action(PendingIntent → MirrorActivity;FGS 常驻与 heads-up 共用) */
    private Notification.Action mirrorAction() {
        Intent it = new Intent(this, MirrorActivity.class);
        android.app.PendingIntent pi = android.app.PendingIntent.getActivity(this, 0, it,
                android.app.PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(null, "开始投屏", pi).build();
    }

    /** DEV-POLISH(任务1): 视频扩展名白名单(static final 只读,非可变红线内)。
     *  选型理由(报告中详述): MediaStore video 表被 MediaScanner 误收非视频——实测 index.ts
     *  以 video/mp2ts 入库(Android MIME 表 .ts→video/mp2ts),即冒犯样本本身已带 video/*
     *  MIME,查询侧加 MIME video/* 约束对它无效 → 只能按扩展名白名单二次过滤(路线B)。
     *  白名单不含 ts: 含 ts 则 index.ts 案例原样保留,用户投诉不解决;代价=真 MPEG-TS
     *  视频不入库(相机/下载源主流为 mp4/mkv,接受此残差,报告遗留节说明)。 */
    private static final String[] VIDEO_EXTS = {
            "mp4", "m4v", "mkv", "webm", "avi", "mov", "mpg", "mpeg", "3gp", "3gpp", "wmv", "flv"};

    /** DEV-POLISH(任务1): 路径是否命中视频扩展名白名单(null/无扩展名=false) */
    private static boolean isVideoPath(String p) {
        if (p == null) return false;
        int dot = p.lastIndexOf('.');
        if (dot < 0 || dot == p.length() - 1) return false;
        String ext = p.substring(dot + 1).toLowerCase(Locale.US);
        for (int i = 0; i < VIDEO_EXTS.length; i++) {
            if (VIDEO_EXTS[i].equals(ext)) return true;
        }
        return false;
    }

    /** DEV-DESK2D(F1): MediaStore 扫库(DeskMedia.scanAndOpen 同款查询去播放器;
     *  最新在前 ≤20 条,无媒体权限静默空库)。主线程低频(showIdle 时一次)。 */
    private void scanLocalVideos() {
        java.util.ArrayList<String> ps = new java.util.ArrayList<String>();
        java.util.ArrayList<String> ts = new java.util.ArrayList<String>();
        java.util.ArrayList<Long> ds = new java.util.ArrayList<Long>();
        Cursor c = null;
        try {
            c = getContentResolver().query(
                    android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    new String[]{android.provider.MediaStore.Video.Media.DATA,
                            android.provider.MediaStore.Video.Media.DISPLAY_NAME,
                            android.provider.MediaStore.Video.Media.DURATION},
                    MediaFilters.SELECTION, MediaFilters.selectionArgs(),
                    android.provider.MediaStore.Video.Media.DATE_ADDED + " DESC");
            while (c != null && c.moveToNext() && ps.size() < 20) {
                String p = c.getString(0);
                if (p == null || p.length() == 0) continue;
                if (!isVideoPath(p)) continue;   // DEV-POLISH(任务1): 扩展名白名单二次过滤
                // REV-CLEAN P1-1: 逆向/分析产物路径硬过滤(Java 侧双保险, 与 SQL 同判据源)。
                if (MediaFilters.isExcludedPath(p)) continue;
                ps.add(p);
                String nm2 = c.getString(1);
                if (nm2 == null || nm2.length() == 0) {
                    int k = p.lastIndexOf('/');
                    nm2 = k >= 0 ? p.substring(k + 1) : p;
                }
                ts.add(nm2);
                ds.add(c.getLong(2));
            }
        } catch (Throwable t) {
            android.util.Log.w("GlassService", "桌面扫库失败(无媒体权限?): " + t);
        } finally {
            if (c != null) c.close();
        }
        m2dPaths = ps.toArray(new String[0]);
        m2dTitles = ts.toArray(new String[0]);
        long[] durs = new long[ds.size()];
        for (int i = 0; i < ds.size(); i++) durs[i] = ds.get(i);
        if (mStandby != null) mStandby.setMediaList(m2dTitles, durs);
        android.util.Log.i("GlassService", "2D 桌面扫库 " + m2dPaths.length + " 条");
    }

    /** DEV-DESK2D: 桌面数据一次性喂给(DES-04 §6.2:插入后扫一次,应用安装变化属低频,
     *  重插眼镜自然刷新;播放退出回桌面经 reconcile 重建 showIdle 亦走到这里)。 */
    private void feedStandbyData() {
        if (mStandby == null) return;
        scanLocalVideos();
        String[][] h = PlayHistory.latest(this, 1);
        if (h.length > 0 && h[0][0].length() > 0) {
            mHistPath = h[0][0];
            mHistTitle = h[0][1];
            try { mHistPos = Long.parseLong(h[0][2]); } catch (Throwable t) { mHistPos = 0; }
            try { mHistDur = Long.parseLong(h[0][3]); } catch (Throwable t) { mHistDur = 0; }
        } else {
            mHistPath = null;
            mHistTitle = null;
            mHistPos = 0;
            mHistDur = 0;
        }
        mStandby.setHistory(mHistPath, mHistTitle, mHistPos, mHistDur);
        try {
            String[][] np = LauncherApps.load(this);
            mStandby.setApps(np[0], np[1]);
        } catch (Throwable t) {
            android.util.Log.w("GlassService", "应用扫描失败 " + t);
            mStandby.setApps(new String[0], new String[0]);
        }
        mStandby.setBrightnessPct(mBriPct);
    }

    /** DEV-DESK2D(R_HIST): 续播最近一条(P0 单条片单;startPos 断点续播属 P1,本批不做) */
    private void launchHist() {
        if (mHistPath == null) return;
        launchPlay(new String[]{mHistPath}, new String[]{mHistTitle}, 0);
    }

    /** DEV-DESK2D(R_MEDi): 媒体卡 i 起播——片单=从第 i 条起剩余(DES-04 §1.3 F1/§5;
     *  index 换算用 View 的 pageBase 保证与绘制同源) */
    private void launchFromCard(int cardIdx) {
        int base = mStandby.pageBase() + cardIdx;
        if (base < 0 || base >= m2dPaths.length) return;
        launchPlay(java.util.Arrays.copyOfRange(m2dPaths, base, m2dPaths.length),
                java.util.Arrays.copyOfRange(m2dTitles, base, m2dTitles.length), 0);
    }

    /** DEV-DESK2D: 眼镜端起播(onLaunchTheater 同款 startActivity 模式,§1.2 修正表落点;
     *  GlassPlayActivity 发 theaterEnter → mTheaterActive=true → reconcile 收桌面
     *  (ARCH-1②: 协议改 cmd 总线,时序单跳差异见报告§2①) */
    private void launchPlay(String[] paths, String[] titles, int index) {
        try {
            Intent it = new Intent(this, GlassPlayActivity.class);
            it.putExtra("paths", paths);
            it.putExtra("titles", titles);
            it.putExtra("index", index);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
        } catch (Throwable t) {
            android.util.Log.w("GlassService", "桌面起播失败 " + t);
            toast("起播失败,请从手机端重试");
        }
    }

    /** DEV-DESK2D(F10)→DEV-VD(§8.5)升级: 应用格点击=上镜主链(五步管线)。
     *  DEV-VD2 返工: 所有降级**可见化**(状态行显示原因,禁静默回退);
     *  特权通道就绪前不展接管层(首轮实测的空帧/镜像观感即源于此)。 */
    private void launchApp(String pkg) {
        if (pkg == null) return;
        if (tryLaunchVd(pkg)) return;
        launchAppOnPhone(pkg);
    }

    /** DEV-VD: 尝试「应用上镜」。true=已接管流程(成功/失败均有可见处置)。
     *  DEV-VD2: 守卫不满足→可见提示+手机启动;守卫通过→ensureShellChannel 就绪后 doLaunchVd。 */
    private boolean tryLaunchVd(String pkg) {
        if (mVdPres != null || mVd != null) return false;     // 单实例(§8.4,一次一个应用)
        if (!VdSession.enabled(this)) {                       // 开关关=永远手机链路(§8.5)
            vdTip("应用上镜已关闭 - 已在手机打开", StandbyView.STATUS_STATE);
            return false;
        }
        if (VdSession.blacklisted(this, pkg)) {               // 黑名单(§8.4①②)
            vdTip("该应用不适合眼镜屏 - 已在手机打开", StandbyView.STATUS_STATE);
            return false;
        }
        Display g = findGlassVd();
        if (g == null) {
            vdTip("未检测到眼镜屏 - 已在手机打开", StandbyView.STATUS_WARN);
            return false;
        }
        mVdPkg = pkg;
        mVdPendingMode = 0;
        vdTip("正在准备应用上镜 ...", StandbyView.STATUS_GUIDE);
        ensureShellChannel();
        android.util.Log.i("GlassService", "DEV-VD2 上镜链路发起: " + pkg);
        return true;
    }

    /** DEV-VD3(修正一): 确保特权通道可用——App 不代用户操作: Shizuku 未运行/未授权
     *  仅出白话提示引导用户自己启动与授权(一次授权永久有效),不做任何 root 拉起。
     *  就绪=mVdShellReady(接管层此刻才展);失败/超时=vdShellFailWith(可见降级)。 */
    private void ensureShellChannel() {
        mHandler.removeCallbacks(mVdShellTimeout);
        mVdChannelSettled = false;                            // 新一轮准备(幂等复位)
        if (PermShellHolder.user() != null) {
            mVdShellReady.run();
            return;
        }
        int st = shizukuState();
        if (st == 0) {                                        // 服务未运行: 即时引导,不等超时
            vdShellFailWith(shizukuGuideTip());
            return;
        }
        PermShellHolder.bindUserService(this, mVdBindReady);  // 就绪回调→mVdShellReady
        mHandler.postDelayed(mVdShellTimeout, 8000);          // UserService 冷启动窗口
    }


    /** DEV-VD: 通道就绪后真正建接管层+会话(原 tryLaunchVd 后半段;顺序反转防空帧闪现) */
    private void doLaunchVd(String pkg) {
        if (mVdPres != null || mVd != null) return;
        Display g = findGlassVd();
        if (g == null) {
            vdTip("未检测到眼镜屏 - 已在手机打开", StandbyView.STATUS_WARN);
            launchAppOnPhone(pkg);
            return;
        }
        GlassPresentation p = new GlassPresentation(this, g, mVdSurfaceCb);
        p.setSbsMode(2);                                      // 实测正确 SBS(与镜像/播放同款)
        p.setVideoSize(VdSession.VD_W, VdSession.VD_H);       // 1600×900 1:1 合成(§8.1 分辨率定案)
        try {
            p.show();
        } catch (Throwable t) {
            android.util.Log.w("GlassService", "VD 接管呈现失败 " + t);
            vdTip("虚拟屏呈现失败 - 已在手机打开", StandbyView.STATUS_WARN);
            launchAppOnPhone(pkg);
            return;
        }
        mVdPres = p;
        mVdPkg = pkg;
        mVd = new VdSession(this, mVdHost, pkg, VdSession.MODE_APP);
        mVd.setGlassSurface(p.getSurface());                  // GL 已起则立取;未起由 cb 回喂
        if (!mVd.begin(PermShellHolder.user())) { }           // false: 会话已自毁并回调 vdTeardown
        else vdTip("正在启动 " + pkg + " ...", StandbyView.STATUS_GUIDE);
        android.util.Log.i("GlassService", "DEV-VD2 VD 会话建立: " + pkg);
    }

    /** DEV-VD 自检(vdtest): 无应用上镜——VdSession 注测试卡自证 ①建屏→②收帧→④合成全链。
     *  dumpsys display 可见新虚拟屏;Home 短按退出。无眼镜时降级为纯建屏探针(交付门槛 2)。
     *  DEV-VD3: 三态引导流(不代用户拉起);接管层等通道就绪才展。 */
    private void vdSelfTest() {
        if (mVdPres != null || mVd != null) { toast("上镜会话已在进行"); return; }
        mVdPkg = findGlassVd() != null ? "(vdtest)" : "(vdprobe)";
        mVdPendingMode = 1;
        vdTip("自检准备中 ...", StandbyView.STATUS_GUIDE);
        toast("自检发起: 眼镜应显示测试卡,Home 短按退出");
        ensureShellChannel();
    }

    /** DEV-VD3(修正二): 真实应用画面检查——启动系统设置上镜,≤5s 帧证据判定
     *  (非黑+帧间有差异=通过);一键验收工具(手工清单 #3/#4 自动化)。 */
    private void vdAppCheck() {
        if (mVdPres != null || mVd != null) { toast("上镜会话已在进行"); return; }
        mVdPkg = "com.android.settings";
        mVdPendingMode = 2;
        vdTip("应用画面检查中: 正在启动系统设置 ...", StandbyView.STATUS_GUIDE);
        toast("应用画面检查: 启动系统设置上镜,5s 内判定");
        ensureShellChannel();
    }

    /** DEV-VD2: 通道就绪后的自检(有眼镜: 测试卡全链) */
    private void vdTestGo(Display g) {
        vdCheckGo(g, VdSession.MODE_CARD, "(vdtest)", "眼镜应显示测试卡,Home 短按退出");
    }

    /** DEV-VD3: 通道就绪后的应用画面检查(有眼镜: 系统设置上镜+5s 帧判定) */
    private void vdAppCheckGo(Display g) {
        vdCheckGo(g, VdSession.MODE_APPCHECK, "com.android.settings",
                "正在上镜系统设置,5s 内自动判定");
    }

    /** 测试卡/应用检查共用发起(mode 决定 VdSession 行为) */
    private void vdCheckGo(Display g, int mode, String pkg, String hint) {
        GlassPresentation p = new GlassPresentation(this, g, mVdSurfaceCb);
        p.setSbsMode(2);
        p.setVideoSize(VdSession.VD_W, VdSession.VD_H);
        try {
            p.show();
        } catch (Throwable t) {
            toast("接管呈现失败: " + t);
            return;
        }
        mVdPres = p;
        mVdPkg = pkg;
        mVd = new VdSession(this, mVdHost, mVdPkg, mode);
        mVd.setGlassSurface(p.getSurface());
        if (!mVd.begin(PermShellHolder.user())) toast("VD 创建失败(见 logcat VdSession)");
        else toast(hint);
    }

    /** DEV-VD2: 通道就绪后的无眼镜探针(同一 begin 链路建受信 VD,不挂呈现,4s 后自动毁屏) */
    private void vdProbeGo() {
        mVdPkg = "(vdprobe)";
        mVd = new VdSession(this, mVdProbeHost, mVdPkg, VdSession.MODE_CARD);
        if (mVd.begin(PermShellHolder.user())) {
            android.util.Log.i("GlassService", "vdprobe: begin 已发,4s 后回收");
            mHandler.postDelayed(new Runnable() { @Override public void run() {
                if (mVd != null) destroyVdQuiet();
            }}, 4000);
        } else {
            toast("建屏失败(见 logcat VdSession)");
        }
    }

    /** DEV-VD: Home 短按退出上镜(§8.2: 本地毁 VD 回桌面,不注入) */
    private void exitVd() {
        if (mVd != null) mVd.exit();                          // teardown → onVdGone(user_exit)
        else if (mVdPres != null) vdTeardown("user_exit");
    }

    /** DEV-VD: 会话结束统一出口——撤接管层+按因处置(§8.5 全路径回退,不留黑屏;DEV-VD2 全可见) */
    private void vdTeardown(String reason) {
        mHandler.removeCallbacks(mVdShellTimeout);
        if (mVd != null) {
            VdSession v = mVd;
            mVd = null;
            v.destroy();                                      // 幂等,回收资源不回回调
        }
        if (mVdPres != null) {
            try { mVdPres.dismiss(); } catch (Throwable ignored) { }
            mVdPres = null;                                   // 2D 桌面即刻复见(零空档)
        }
        boolean phone = false;
        if ("launch_fail".equals(reason)) {                   // §8.4②: 会话侧已自学习黑名单
            vdTip("该应用不支持眼镜屏 - 已在手机打开", StandbyView.STATUS_WARN);
            phone = true;
        } else if ("create_fail".equals(reason)) {
            vdTip("虚拟屏创建失败 - 已在手机打开", StandbyView.STATUS_WARN);
            phone = true;
        } else if ("app_gone".equals(reason)) {
            if (mVdAppCheckDone) {
                mVdAppCheckDone = false;           // DEV-VD3: 检查结论已在屏,不覆盖
            } else {
                vdTip("应用已退出 - 已回桌面", StandbyView.STATUS_STATE);
            }
        } else if ("shizuku_lost".equals(reason)) {
            vdTip("Shizuku 掉线 - 已回桌面", StandbyView.STATUS_WARN);
        } else {                                              // user_exit / detach
            vdTip("已回桌面", StandbyView.STATUS_STATE);
        }
        if (phone && mVdPkg != null) launchAppOnPhone(mVdPkg);
        if (mStandby != null) updateStandbyInfo();
    }

    /** DEV-VD: 静默回收(拔线/下屏/切桌面/服务销毁路径;不提示不兜底) */
    private void destroyVdQuiet() {
        if (mVd != null) {
            VdSession v = mVd;
            mVd = null;
            v.destroy();
        }
        if (mVdPres != null) {
            try { mVdPres.dismiss(); } catch (Throwable ignored) { }
            mVdPres = null;
        }
    }

    /** DEV-VD: 上镜状态行(10s 保留,经 updateStandbyInfo 优先级链回喂) */
    private void vdTip(String msg, int kind) {
        mVdTip = msg;
        mVdTipKind = kind;
        mVdTipUntil = android.os.SystemClock.uptimeMillis() + 10000;
    }

    /** 原 F10 手机启动链路(DEV-DESK2D 实现,现为本批回退路径,勿另写一份) */
    private void launchAppOnPhone(String pkg) {
        try {
            Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } else {
                toast("该应用不可启动");
            }
        } catch (Throwable t) {
            android.util.Log.w("GlassService", "启动应用失败 " + pkg + " " + t);
        }
    }

    private void enterTest() {
        mWantTest = true;
        mTestMode = true;
        mCalibStep = 0;
        if (mStandby != null) mStandby.setVisibility(View.GONE);
        if (mTestPad != null) {
            mTestPad.setCalib(0);
            mTestPad.setVisibility(View.VISIBLE);
            mTestPad.update(mPressed, mCounts, mYaw, mPitch, mRoll,
                    mPtrX, mPtrY, VrController.isConnected());
        }
        android.util.Log.i("GlassService", "手柄: 进入测试页");
    }

    private void exitTest() {
        mWantTest = false;
        mTestMode = mWantTest;
        mCalibStep = 0;
        if (mTestPad != null) mTestPad.setVisibility(View.GONE);
        if (mStandby != null) {
            mStandby.setVisibility(View.VISIBLE);
            updateStandbyInfo();
            pushPose();
        }
        android.util.Log.i("GlassService", "手柄: 退出测试页");
    }

    private void updateStandbyInfo() {
        if (mStandby == null) return;
        mStandby.setClock(mFmt.format(new Date()), mDateFmt.format(new Date()));   // DEV-DESK2D: 时钟+日期
        boolean c = ctrlOnline();   // V3-PAD §3.4: 在线判定随类型(原 VrController.isConnected())
        int batt = VrController.getBattery();
        mStandby.setModeLabel(sDeskMode ? "回 2D 桌面" : "进 VR 桌面");   // Dock 模式格二态(DES-04 §4.1 14a)
        mStandby.setPadCell(padCellLabel());   // V3-PAD §6-3: Dock「测试」格→「手柄」格(类型+在线态)
        /* DEV-DESK2D(F8): setInfo/setTip 合并为单槽状态行(DES-04 §1.1,一次只说一件事)。
         * 优先级: 上镜提示(10s,DEV-VD) > 投屏请求提示(10s) > 引导(USB 待授权=警示黄,其余=琥珀) > 状态摘要(三级灰)。
         * 原 3 行状态区/emoji 随四段改版移除(DES-04 §3.2 无 emoji 铁律)。 */
        if (android.os.SystemClock.uptimeMillis() < mVdTipUntil) {
            mStandby.setStatusLine(mVdTip, mVdTipKind);   // DEV-VD: 上镜/回退提示(§8.5)
        } else if (android.os.SystemClock.uptimeMillis() < mMirrorTipUntil) {
            mStandby.setStatusLine("投屏请求已发:解锁手机点「开始投屏」", StandbyView.STATUS_GUIDE);
        } else if (!isUsbGranted(this) && hasImuDevice(this)) {
            mStandby.setStatusLine(computeGuideTip(c), StandbyView.STATUS_WARN);
        } else if (!blePermOk() || !c) {
            mStandby.setStatusLine(computeGuideTip(c), StandbyView.STATUS_GUIDE);
        } else {
            mStandby.setStatusLine("眼镜已连接 · " + padSegment()   // V3-PAD §6-5: 高度段随类型
                    + " · " + (sDeskMode ? "VR 模式" : "标准模式"), StandbyView.STATUS_STATE);
        }
        /* ★ 2026-10-18 阶段一②：数据更新后把待机页**离屏渲一遍**并推给 GL 渲染器。
         * 这是本批的关键接线点 —— 以前 mStandby 是窗口里的 View，改完数据靠
         * invalidate() 由系统窗口合成器上屏；现在它只是数据源+离屏画布，
         * 必须显式重画并上传纹理，否则改变不会出现在眼镜上。
         * 频率=本方法既有调用频率(reconcile 的 1Hz + 事件驱动单帧)，与原来同级。 */
        pushStandbyToGl();
    }

    /** 待机页离屏推送互斥（调用方可能来自主线程 1Hz 定时、触摸回调、或 BLE 姿态回调）。 */
    private final Object mStandbyPushLock = new Object();

    /**
     * 把待机页渲进离屏位图并交给 GL 渲染器（阶段一②③）。
     *
     * <p>两个调用源频率不同、线程也不同：
     * <ul>
     *   <li>1Hz 时钟/事件 — 主线程（reconcile）；</li>
     *   <li>指针 ~60Hz — 触摸回调或 BLE/IMU 回调线程。</li>
     * </ul>
     * 二者都会写同一对 Bitmap，必须串行化：Bitmap 的 Canvas 绘制不是线程安全的，
     * 撕裂事小、驱动层崩溃事大。锁内只做"画 + 交引用"，GL 线程拿的是同一对
     * Bitmap，读的时候由渲染器自己的 mStandbyDirty 标志保证不会读到半张。
     */
    private void pushStandbyToGl() {
        StandbyView sv = mStandby;
        if (sv == null) return;
        synchronized (mStandbyPushLock) {
            try {
                if (!sv.renderToOffscreen()) return;
                GlassPresentation gp = mDeskPres;
                if (gp == null && mIdle instanceof GlassPresentation) {
                    gp = (GlassPresentation) mIdle;
                }
                if (gp != null) gp.setStandbyBitmaps(sv.offscreenL(), sv.offscreenR());
            } catch (Throwable t) {
                android.util.Log.w("GlassService", "待机页推 GL 失败: " + t);
            }
        }
    }

    /** DEV-V1UX(P0-4): 引导区一条最高优先级提示(DES-01 §2.3④)
     *  优先级: USB 未授权 ＞ 蓝牙权限缺失 ＞ 手柄未连 ＞ 常驻引导(齐权时)。 */
    private String computeGuideTip(boolean padConnected) {
        if (!isUsbGranted(this) && hasImuDevice(this)) {
            return "眼镜待授权:VR 头动需要,手机「眼镜」页可授权";
        }
        if (isVirtualCtrl()) {   // V3-PAD: 模拟手柄不依赖 BLE——BLE 缺权/未连不再引导(§2.2)
            return sDeskMode ? "手机可在「眼镜」页切回标准模式" : "手机上可选 VR 模式体验 3D 桌面";
        }
        if (!blePermOk()) {
            return "缺蓝牙权限:手柄连接需要,手机「手柄」页可授权";
        }
        if (!padConnected) {
            return "手柄未连接:唤醒手柄即自动重连";
        }
        return sDeskMode ? "手机可在「眼镜」页切回标准模式" : "手机上可选 VR 模式体验 3D 桌面";
    }

    /** 蓝牙运行时权限是否齐全(待机页引导用; 异常按齐全处理避免误导) */
    private boolean blePermOk() {
        try {
            return checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) { return true; }
    }

    /** DEV-V1UX(P0-4/C4): 待机页模式按钮命中(DES-01 §2.3⑤)。
     *  VR 触发一律走 enable3dDesk 同一条已验证链路(4s 稳定窗在 showIdle 内统一生效);
     *  退回 2D 走既有 desk2d 分支同款 sDeskMode=false + hideIdle。
     *  不做插入即 GL —— 插入后默认仍 2D 待机页(docs/06 §9.7 定稿, sDeskMode 默认值未动)。 */
    private void toggleStandbyMode() {
        if (sDeskMode) {
            sDeskMode = false;
            hideIdle();   // reconcile 下一秒重建 2D 待机页(既有路径)
            toast("已切回 2D 待机(标准模式)");
        } else {
            enable3dDesk(this);   // ARCH-1②: cmd desk3d → 服务端 sDeskMode=true → 4s 稳定窗
            toast("进入 VR 桌面:4s 稳定窗后上屏");
        }
    }

    private final BroadcastReceiver mDetach = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            UsbDevice d = (UsbDevice) i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (d != null && d.getVendorId() == 0x12d1) {
                hideIdle();
                stopSelf();
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        mDm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CH, "眼镜服务",
                NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, CH)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("GlassTheater")
                .setContentText("眼镜服务运行中")
                .setOngoing(true)
                .addAction(mirrorAction())   // DEV-DESK2D(F9 主通道): 常驻 [开始投屏] action(DES-04 §6.2)
                .build();
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else
            startForeground(1, n);
        registerReceiver(mDetach, new IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED));
        VrController.setSrcListener(mSrcListener);   // ARCH-1②: 切源副作用单监听注册
        // V3-PAD(DES-05 §8 清单8): 服务被杀重启 → 手柄类型粘性恢复(绑定+通知+SRC 对齐)
        mGazeSens = ConfigStore.GAZE_SENS_FACTORS[ConfigStore.getGazeSensIdx(this)];
        rebindCtrlSource();
        mHandler.post(mReconcile);
        sLive = this;   // ARCH-1④: 巨幕页静态出口 theaterImu() 用
        sUp = true;   // DEV-V1UX(P0-2): 状态卡只读查询用(VER-02: 私有, 经 isServiceUp() 只读)
    }

    @Override
    public int onStartCommand(Intent i, int f, int id) {
        if (i != null && i.hasExtra("cmd")) {
            String cmd = i.getStringExtra("cmd");
            android.util.Log.i("GlassService", "外部命令: " + cmd);
            if ("test".equals(cmd)) enterTest();
            else if ("standby".equals(cmd)) exitTest();
            else if ("desk3d".equals(cmd)) {
                sDeskMode = true;
                if (mVdPres != null || mVd != null) {
                    destroyVdQuiet();   // DEV-VD: 上镜中切 3D 桌面 → 先静默回收再走 handoff
                }
                if (mIdle != null && mDeskPres == null
                        && !(mIdle instanceof GlassPresentation)) {
                    // FIX-01② handoff: 2D 待机保持在屏 → 4s 稳定窗后叠建桌面 → 首帧再撤待机。
                    // §9.7 红线: 4s 稳定窗时序未动,仅把「撤旧 Presentation」推迟到首帧(消除空档)
                    postDeskSettle();
                    beginHandoffWatch();
                    toast("进入 VR 桌面:桌面就绪前 2D 画面保持(零空档)");
                } else {
                    hideIdle();   // 原路径: 屏上无 2D 待机(reconcile 下个 tick 走 showIdle→稳定窗)
                }
            }
            else if ("deskrc".equals(cmd)) {   // 镜下回正: 当前视线=桌面正前
                com.vrglass.glasstheater.desk.DeskScene.recenterAll(mImu, mPhoneGaze);
                mEuroX.reset(); mEuroY.reset(); mEuroGX.reset(); mEuroGY.reset();
                toast("已回正: 当前视线=桌面正前");
            }
            else if ("deskcw".equals(cmd)) {   // 桌面滚转微调(死旋钮退役: 仅存回显,渲染从未消费——ARCH-1③)
                mDeskRollEcho = (mDeskRollEcho + 90) % 360;
                toast("桌面滚转 → " + mDeskRollEcho + "°");
            }   // reconcile 下一秒重建
            else if ("theaterEnter".equals(cmd)) {   // ARCH-1②: 巨幕/镜像接管置位(原 sPlaying=true 直写)
                mTheaterActive = true;
            }
            else if ("theaterExit".equals(cmd)) {    // ARCH-1②: 接管解除(原 sPlaying=false 直写)
                mTheaterActive = false;
            }
            else if ("imuon".equals(cmd)) {          // ARCH-1④: 巨幕 3DoF 请求共享 IMU(未授权静默,原自建守卫同款)
                startTheaterImu();
            }
            else if ("imuoff".equals(cmd)) {         // ARCH-1④: 巨幕 3DoF 释放共享 IMU
                stopTheaterImu();
            }
            else if ("desk2d".equals(cmd)) { sDeskMode = false; hideIdle(); }
            else if ("screenoff".equals(cmd)) {   // FIX-01③: 设备页「关闭眼镜画面」(软关闭)
                softCloseScreen();   // DEV-DESK2D: 同一实现被桌面 R_OFF 复用(勿两处漂移)
            }
            else if ("screenon".equals(cmd)) {    // FIX-01③: 「重新点亮眼镜画面」(按 ModePrefs 恢复)
                ModePrefs.setScreenOff(this, false);
                sDeskMode = ModePrefs.remembered(this) && ModePrefs.mode(this) == 1;
                android.util.Log.i("GlassService", "眼镜画面: 重新点亮 mode="
                        + (sDeskMode ? "VR(3D 桌面)" : "2D 待机"));
                Display g = findGlass();
                if (g != null && !mTheaterActive && mIdle == null) showIdle(g);   // 立即恢复,不等 reconcile 一秒
            }
            else if ("deskdiag".equals(cmd)) {    // FIX-01④: 指针链路一次性诊断 dump
                dumpDeskDiag();
            }
            else if ("vdtest".equals(cmd)) {      // DEV-VD: 无应用上镜自检(测试卡,dumpsys display 验屏)
                vdSelfTest();
            }
            else if ("vdstop".equals(cmd)) {      // DEV-VD2: 强制回收(broadcast VD_STOP;免 UI 收尾)
                if (mVdPres != null || mVd != null) destroyVdQuiet();
                toast("上镜会话已回收");
            }
            else if ("vdappcheck".equals(cmd)) {  // DEV-VD3: 真实应用画面检查(系统设置上镜 5s 判定)
                vdAppCheck();
            }
            else if ("phoneconfirm".equals(cmd)) {                     // C2: 手机音量键/轻点=确认
                if (VrController.getPointerSrc() == 2) {
                    // V3-PAD(DES-05 §4.3): 命中取 down 时刻指向,120ms 姿态去抖窗防点按晃动
                    mConfirmFreezeUntil = android.os.SystemClock.uptimeMillis() + 120;
                    if (mDeskScene != null) mDeskScene.onButton(0, true);   // 桌面=射线确认
                    else handlePrimaryDown();                                // 待机页=命中测试
                }
            }
            else if ("ctrltype".equals(cmd)) {    // V3-PAD(DES-05 §2.2): 选择器类型切换唯一写点
                rebindCtrlSource();
                toast("手柄 → " + ConfigStore.ctrlTypeName(mCtrlType)
                        + (isVirtualCtrl() && VrController.isConnected()
                        ? "（真柄在线但未使用）" : ""));
            }
            else if ("padpage".equals(cmd)) {     // V3-PAD(§3.2): 面板「翻页」钮→pageStep 同一入口
                int dir = i.getIntExtra("dir", 1);
                if (mVdPres != null && mVd != null) {
                    mVd.onPadLift(400f, dir > 0 ? -400f : 400f);   // VD:快滑语义注入(内部 SRC=1 守卫)
                } else if (mStandby != null) {
                    mStandby.pageStep(dir > 0 ? 1 : -1);
                }
            }
            else if (cmd.startsWith("gazesens")) {   // V3-PAD(§4.4): T4 灵敏度档(测试页切换;DEV-AXIS 5 档)
                /* DEV-POINT: "gazesens N"(N=0..4)直接设档——adb 取证用(receiver 转发);
                 * 裸 "gazesens" 行为不变(从 store 刷新, 档位写点仍在测试页)。 */
                String gArg = cmd.length() > 8 ? cmd.substring(8).trim() : "";
                if (!gArg.isEmpty()) {
                    try { ConfigStore.putGazeSensIdx(this, Integer.parseInt(gArg)); }
                    catch (Exception ignored) { }
                }
                mGazeSens = ConfigStore.GAZE_SENS_FACTORS[ConfigStore.getGazeSensIdx(this)];
                int idx = ConfigStore.getGazeSensIdx(this);
                android.util.Log.i("GlassService", "gazesens idx=" + idx + " sens=" + mGazeSens);
                toast("指针灵敏度 → " + ConfigStore.gazeSensName(idx));
            }
            else if ("phonerecenter".equals(cmd)) {                    // C2: 触屏双指=回正记参考
                if (mPhoneGaze != null) {
                    mPhoneGaze.recenter();
                    mEuroGX.reset();
                    mEuroGY.reset();
                    mGazeShaper.reset();   // DEV-AXIS: 整形链与滤波同拍归零
                    toast("手机陀螺仪: 已回正记参考");
                }
            }
            else if ("calon".equals(cmd)) { VrController.CAL_LOG = true; toast("标定日志: 开"); }
            else if ("caloff".equals(cmd)) { VrController.CAL_LOG = false; toast("标定日志: 关"); }
            else if ("rawon".equals(cmd)) { VrController.LOG_RAW = true; toast("原始帧日志: 开"); }
            else if ("rawoff".equals(cmd)) { VrController.LOG_RAW = false; toast("原始帧日志: 关"); }
            /* ---- DEV-KNOB: A/B 对比旋钮(cmd 总线;诊断中心同名控件同源,ImuReader 静态旋钮全局生效) ---- */
            else if ("predoff".equals(cmd)) {          // 头动外推关(与旧版逐位一致)
                ImuReader.setPredictMs(0);
                toast("头动外推: 关" + ImuReader.knobState());
            }
            else if ("pred8".equals(cmd)) {            // 头动外推默认值 8ms
                ImuReader.setPredictMs(8);
                toast("头动外推: 开 8ms" + ImuReader.knobState());
            }
            else if ("pred16".equals(cmd)) {           // 头动外推上限 16ms
                ImuReader.setPredictMs(16);
                toast("头动外推: 开 16ms" + ImuReader.knobState());
            }
            else if ("hz200".equals(cmd)) {            // 姿态推送 200Hz(新默认)
                ImuReader.setSinkIntervalMs(5);
                toast("姿态推送: 200Hz" + ImuReader.knobState());
            }
            else if ("hz100".equals(cmd)) {            // 姿态推送 100Hz(旧值,A/B 用)
                ImuReader.setSinkIntervalMs(10);
                toast("姿态推送: 100Hz" + ImuReader.knobState());
            }
            else if ("framesnap".equals(cmd)) {        // 帧计时拆分快照(logcat 过滤 GlassService)
                ImuReader.Stats st = mImu != null ? mImu.stats() : null;
                String line = VrGlRenderer.statFrameSplit()
                        + " IMU[" + (st != null ? "帧=" + st.frames + " 外推推送=" + st.preds + " " : "未启动 ")
                        + ImuReader.knobState() + "]";
                android.util.Log.i("GlassService", "framesnap " + line);
                toast("帧计时已 dump: logcat 过滤 framesnap");
            }
            /* ★ 2026-10-18 阶段一收敛：LensWarp 的六条旋钮命令
             *   (diston / distoff / distgrid / distk / distc / distreset) 全部删除，
             *   **不转发到 Cv10**——Cv10 是已验证的原厂算法（getUV 闭式解，
             *   拟合残差 1.27e-06），它有自己的稳定开关面 CV10D_*（VdDiagReceiver），
             *   不该变成旧旋钮的兼容层。旧名字一律失效，想开畸变请用 CV10D_ON。 */
            /* ---- DEV-POINT: 指针投影 A/B(KNOB 批 predon/predoff 同款互补分支)。
             *  tan=新切线透视+头系参考(默认);lin=旧线性角度+世界系+桌面射线恒等(改造前逐位)。 ---- */
            else if ("projtan".equals(cmd)) {
                mProjTan = true;
                toast("指针投影: 切线透视(新)");
            }
            else if ("projlin".equals(cmd)) {
                mProjTan = false;
                toast("指针投影: 线性角度(旧)");
            }
            /* ---- DEV-CMDPAD(C): 命令手柄(调试 E2E 工具;broadcast 入口 CmdPadReceiver
             *   转同一条 cmd 总线,语义单源)。默认关:仅 padon 后命令注入管线。 ---- */
            else if ("padon".equals(cmd)) {            // 开启命令手柄(指针源临时切触摸管线)
                cmdPadSet(true);
            }
            else if ("padoff".equals(cmd)) {           // 关闭并还原指针源(padmove 中则自动抬手)
                cmdPadSet(false);
            }
            else if (cmd.startsWith("padmove ")) {     // padmove x y(触点 0..255 绝对值)
                int[] xy = padXY(cmd.substring(8));
                if (xy != null) mCmdPad.move(xy[0], xy[1]);
            }
            else if ("padup".equals(cmd)) {            // 抬手收笔
                mCmdPad.up();
            }
            else if ("padtap".equals(cmd) || cmd.startsWith("padtap ")) {   // padtap [x y]:轻点(缺省=最近触点)
                String arg = cmd.length() > 6 ? cmd.substring(7).trim() : "";
                if (arg.isEmpty()) {
                    mCmdPad.tap(mCmdPad.lastX255(), mCmdPad.lastY255());
                } else {
                    int[] xy = padXY(arg);
                    if (xy != null) mCmdPad.tap(xy[0], xy[1]);
                }
            }
            else if (cmd.startsWith("padbtn ")) {      // padbtn N down|up(或 1/0)
                try {
                    String[] p = cmd.substring(7).trim().split("[,， ]+");
                    int bit = Integer.parseInt(p[0].trim());
                    boolean down = p.length < 2 || !("up".equalsIgnoreCase(p[1].trim())
                            || "0".equals(p[1].trim()));
                    mCmdPad.button(bit, down);
                } catch (Exception e) { toast("用法: padbtn N down|up (N=0..5)"); }
            }
            else if (cmd.startsWith("padgyro ")) {     // padgyro yaw pitch(度;yaw 右转+/pitch 抬头+)
                try {
                    String[] p = cmd.substring(8).trim().split("[,， ]+");
                    mCmdPad.gyro(Float.parseFloat(p[0].trim()),
                            p.length > 1 ? Float.parseFloat(p[1].trim()) : 0f);
                } catch (Exception e) { toast("用法: padgyro yaw pitch(度)"); }
            }
            else if ("padstate".equals(cmd)) {         // 诊断: 命令手柄状态一行(logcat)
                android.util.Log.i("GlassService", "cmdpad state active=" + mCmdPad.isActive()
                        + " src=" + VrController.getPointerSrc() + "(还原=" + mCmdPadSrcRestore + ")"
                        + " last=(" + mCmdPad.lastX255() + "," + mCmdPad.lastY255() + ")"
                        + " ptr=(" + (int) mPtrX + "," + (int) mPtrY + ")"     // DEV-POINT: 位置证据
                        + " proj=" + (mProjTan ? "tan" : "lin")
                        + " sens=" + mGazeSens);
                toast("命令手柄: " + (mCmdPad.isActive() ? "开" : "关")
                        + " · 指针源=" + VrController.getPointerSrc());
            }
            /* ---- DES-07 §5.3/§6 P2: XR 桥命令面(六分支;默认关=xrprefs/xr_enabled)。
             *  P2 边界: 不碰显示通路(runtime 输出仍走 P1 hello 通路/手机屏),
             *  xrenter 仅做前置校验+桥 arm+mXrActive 置位, 无让位/无 GL/无稳定窗触碰。 ---- */
            else if ("xron".equals(cmd)) {              // 桥总开关开(默认关)
                setXrEnabled(this, true);
                toast("XR 桥: 已开启(xrenter 进入)");
            }
            else if ("xroff".equals(cmd)) {             // 桥总开关关(会话中先退出)
                setXrEnabled(this, false);
                xrTeardown("XR 桥: 已关闭");
                toast("XR 桥: 已关闭");
            }
            else if ("xrenter".equals(cmd)) {           // 进入 XR 会话(桥 arm 点)
                xrEnter();
            }
            else if ("xrexit".equals(cmd)) {            // 正常退出(粘性恢复桌面序, §3.2)
                xrTeardown("XR 会话: 已退出-回桌面");
                toast("XR 会话: 已退出");
            }
            else if ("xrstop".equals(cmd)) {            // 强制回收(幂等; A/B 一键回退, §7.2)
                xrTeardown("XR 会话: 强制回收-回桌面");
                toast("XR: 已强制回收");
            }
            else if ("xrstate".equals(cmd)) {           // 取证(§7.3: logcat 过滤 XrBridge/XrSession)
                xrDumpState();
            }
            else if ("xrready".equals(cmd)) {           // runtime XR_READY(§3.1 ④⑤: P3 起为让位点——
                //   mXrActive 唯一置位点, reconcile ≤1s 收桌面;8s 启动超时取消+12s 心跳看门狗起)
                mHandler.removeCallbacks(mXrReadyTimeout);
                if (!mXrActive) {
                    mXrActive = true;   // DES-07 §3.1 ⑤: 让位只发生在 XR_READY 之后
                    mXrRearmTries = 0;
                    toast("XR 会话: runtime 就绪-桌面让位");
                }
                // DEV-P3.3 C1: XR 是独立入口,冷启动时不依赖用户先开 3D 桌面。
                // 之前此处只 arm 桥+起看门狗,全程无 IMU 启动 → mImu==null → 共享 sink 从不
                // 回调 → sentHead 恒 0 → 12s 看门狗收线(验证组 XR-VERIFY2 §四实锤)。
                // 收口为幂等的「确保共享 IMU 已启动」,与 imuStopAllowed 的 XR 消费者语义对称。
                ensureSharedImu();
                xrKickWatchdog();
                android.util.Log.i("XrSession", "XR_READY: runtime 就绪(mXrActive=true, 心跳看门狗 12s 起)");
            }
            else if ("xrheartbeat".equals(cmd)) {       // 心跳: 无条件喂 12s 看门狗(P3 迭代三:
                //   插镜实证 READY+12s 整点被拆——喂狗不得有 mXrActive 条件门槛)+ 桥 down 重 arm
                xrKickWatchdog();
                if (mXrActive && mXrBridge != null && mXrBridge.downAtMs() != 0) {
                    mHandler.removeCallbacks(mXrRearm);
                    mHandler.post(mXrRearm);
                }
            }
            else if ("applywallz".equals(cmd)) {        // P3 迭代四: K2 WALL_Z 下发渲染顶点(见 applyWallZ 注)
                float z = com.vrglass.glasstheater.VrGlRenderer.wallZ();
                float deg = com.vrglass.glasstheater.desk.DeskScene.wallScreenDeg(z);   // 世界尺寸不变语义
                int n = 0;
                if (mVdPres != null) { mVdPres.setScreenParams(z, deg); n++; }
                if (mDeskPres != null) { mDeskPres.setScreenParams(z, deg); n++; }
                if (mIdle instanceof GlassPresentation) { ((GlassPresentation) mIdle).setScreenParams(z, deg); n++; }
                android.util.Log.i("XrSession", "applyWallZ: " + z + "m/" + deg + "° 下发 " + n + " 个在屏 Presentation");
            }
            else if ("xrbinderdead".equals(cmd)) {      // 方案B: binder 断链/断流 → 粘性回桌面(≈XR_EXITED)
                if (mXrActive) {
                    xrTeardown("XR 运行时已断开(binder)-已回桌面");
                    toast("XR 运行时已断开-已回桌面");
                }
            }
            else if ("xrexited".equals(cmd)) {          // §3.2: 应用退出-壳提示不自动退出
                toast("XR 应用已退出-可回桌面或再启动");
            }
        }
        return START_STICKY;
    }

    /** DEV-DISTORT: cmd 数值参数钳位(防误输入把画面打飞;越界取边界)。 */
    private static float clampF(String v, float lo, float hi) {
        float f = Float.parseFloat(v.trim());
        return f < lo ? lo : (f > hi ? hi : f);
    }

    /* ---- DES-07 §5.3: XR 会话私有方法(xrenter/xrTeardown/重 arm/取证;全部私有实例方法) ---- */

    /** xrenter(§3.1 完整时序, P3 显示批 B1): 前置校验→桥 arm→XR_PREPARE 广播→等 XR_READY
     *  (8s 超时)→xrready 分支才置 mXrActive 让位。让位/收桌面只发生在 XR_READY 之后;
     *  超时路径不撤桌面(进入期间 mXrActive=false, reconcile 不收待机页)。 */
    private void xrEnter() {
        if (!xrEnabled(this)) { toast("XR 未开启: 先发 xron"); return; }              // 降级矩阵行 1
        if (mVdPres != null || mVd != null || mTheaterActive) {                       // 行 11: 会话互斥
            toast("请先退出当前会话(VD/巨幕)");
            return;
        }
        if (!xrRuntimeInstalled(this)) {                                              // 行 2: 未安装
            toast("XR runtime 未安装-请先安装 GlassTheater Runtime");
            return;
        }
        if (xrRuntimeStopped(this)) {                                                 // XR-P1B §11: stopped 态
            toast("XR runtime 处于 stopped 态: 请先打开一次 GlassTheater Runtime 再试");
            android.util.Log.w("XrSession",
                    "xrenter 拒绝: runtime FLAG_STOPPED(提示不代操作, VD3 产品原则)");
            return;
        }
        if (findGlass() == null) {   // 无镜替身模式允许(display0 回退); 仅记录不拒绝
            android.util.Log.i("XrSession", "xrenter: 眼镜不在场(runtime 侧回退 display0)");
        }
        if (mXrBridge == null) mXrBridge = new XrBridgeSender();
        try {
            mXrBridge.arm(java.net.InetAddress.getByName("127.0.0.1"));
        } catch (Throwable t) {
            toast("XR 桥 arm 失败");
            return;
        }
        if (mXrBinder == null) {
            mXrBinder = new com.vrglass.glasstheater.xr.XrServiceBinder(this.getApplicationContext(),
                    new com.vrglass.glasstheater.xr.XrServiceBinder.Host() {
                        @Override public void onServiceReady() {
                            // ≈ XR_READY: 与广播路径同一收敛点(cmd xrready 分支逻辑)
                            sendCmd(GlassService.this, "xrready");
                        }
                        @Override public void onServiceGone() {
                            // ≈ XR_EXITED: 断链/断流 → 粘性回桌面
                            if (mXrActive) sendCmd(GlassService.this, "xrbinderdead");
                        }
                        @Override public String logTag() { return "XrSession"; }
                    });
        }
        boolean bound = mXrBinder.bind();
        mXrEntering = true;   // XR-P2FIX2: READY 后 reconcile 收起待机页的那次 hideIdle 走进入豁免
        mXrRearmTries = 0;
        xrBroadcastRuntime("com.vrglass.glasstheater.xr.XR_PREPARE");   // [deprecated] 广播面保留取证, 主路径=binder
        mHandler.removeCallbacks(mXrReadyTimeout);
        mHandler.postDelayed(mXrReadyTimeout, 8000);                    // §3.1 超时: 8s 无 READY(binder/broadcast 任一)
        mHandler.removeCallbacks(mXrBindProbe);
        mHandler.postDelayed(mXrBindProbe, 3000);                       // 方案B: 3s 探活双信号
        toast("XR 会话: 进入中(bind " + (bound ? "ok" : "失败, 仅广播路径") + ")");
        android.util.Log.i("XrSession", "xrenter: 桥已 arm, bind=" + bound
                + ", XR_PREPARE[deprecated] 已发(proto_ver="
                + com.vrglass.glasstheater.xr.XrFrame.PROTOCOL_VERSION + "), 等 READY 8s;此时桌面未让位");
    }

    /** §3.1 超时(降级矩阵行 4): XR_PREPARE 后 8s 无 XR_READY → XR_STOP 收敛, 桌面全程未撤。 */
    private final Runnable mXrReadyTimeout = new Runnable() {
        @Override public void run() {
            if (mXrActive || mXrBridge == null || !mXrBridge.armed()) return;
            xrTeardown("XR 启动失败: 8s 无 XR_READY-已回桌面(XR_STOP 已发)");
            toast("XR 启动失败-已回桌面");
        }
    };

    /** §3.2 心跳看门狗(降级矩阵行 5): 12s 无心跳 → 判 runtime 死亡 → 粘性恢复桌面。 */
    private final Runnable mXrWatchdog = new Runnable() {
        @Override public void run() {
            if (!mXrActive) return;
            xrTeardown("XR 运行时已断开: 心跳缺失≥12s-已回桌面");
            toast("XR 运行时已断开-已回桌面");
        }
    };

    /** 方案B 探活(3s): 双信号=bind 存活+sentHead 增长; 探活成功=喂 12s 看门狗
     *  (与广播心跳等价转换, IMonado 无探活方法——DES-07 §3.1 ④ 取舍已报告)。 */
    private final Runnable mXrBindProbe = new Runnable() {
        @Override public void run() {
            if (!mXrActive || mXrBinder == null) return;
            long sent = mXrBridge != null ? mXrBridge.sentHead() : 0;
            if (mXrBinder.probe(sent)) {
                xrKickWatchdog();   // 存活: 喂狗
                mHandler.postDelayed(this, 3000);
            }   // 断流: xrbinderdead 已由 onServiceGone 路径收口; stale 路径在此收口
            else if (mXrActive) {
                xrTeardown("XR 运行时已断开(头帧断流≥12s)-已回桌面");
                toast("XR 运行时已断开-已回桌面");
            }
        }
    };

    /** 看门狗喂狗: xrready/xrheartbeat/探活 各重排一次(仅主线程 mHandler 路径写, 免竞态)。 */
    private void xrKickWatchdog() {
        mHandler.removeCallbacks(mXrWatchdog);
        mHandler.postDelayed(mXrWatchdog, 12000);
    }

    /** xrexit/xrstop/xroff 共用收口: disarm + 标志复位 + XR_STOP 广播(§3.2; 显示零直接操作,
     *  待机页由 reconcile ≤1s 自恢复——mXrActive 条件项已加, 零新增显示时序)。 */
    private void xrTeardown(String log) {
        mXrActive = false;
        mXrEntering = false;   // XR-P2FIX2: 收口后不留滞留标志
        if (mXrBridge != null) mXrBridge.disarm();
        mXrRearmTries = 0;
        mHandler.removeCallbacks(mXrRearm);
        mHandler.removeCallbacks(mXrReadyTimeout);   // P3 B1: 8s 启动超时撤销
        mHandler.removeCallbacks(mXrWatchdog);       // P3 B1: 12s 心跳看门狗撤销
        mHandler.removeCallbacks(mXrBindProbe);      // P3.1 方案B: 探活撤销
        if (mXrBinder != null) mXrBinder.unbind();
        xrBroadcastRuntime("com.vrglass.glasstheater.xr.XR_STOP");   // 幂等: runtime 未跑则无人收
        android.util.Log.i("XrSession", log);
    }

    /** DEV-P3.3 C1: XR 会话确保共享 IMU 已启动(幂等收口)。
     *  语义: XR 会话期桥需要持续头帧供给(imuStopAllowed 已把 XR 列为活跃消费者),
     *  但进入路径此前没有「启动」动作(只堵了「误停」,未堵「未启动」=件2 的镜像缺口)。
     *  实现: 直接复用 startDeskImu() 的成熟逻辑(GlasUsbGranter.ensure USB 授权引导 +
     *  notifyImuPermissionNeeded 通知 + scheduleImuHeal 自愈),仅日志文案改为 XR/共享语义,
     *  避免「桌面」字样误导归因。幂等性由 startDeskImu 的 mImu!=null 早退保证。
     *  无镜替身模式: 无 USB 设备(d==null)时静默返回——XR 仍在 display0 回退模式下建立会话,
     *  不得因 IMU 缺失而拒绝 XR 进入(与 xrEnter 的 findGlass()==null 仅记录不拒绝一致)。 */
    private void ensureSharedImu() {
        int before = mImu == null ? 0 : 1;
        startDeskImu();
        android.util.Log.i("XrSession", "确保共享 IMU: "
                + (mImu != null ? "XR/共享 IMU 已启动" : "未启动(无镜/未授权, XR 走视角固定兜底)")
                + (before == 1 ? " [幂等命中原实例]" : ""));
    }

    /** §7.3 取证: xrstate 一行到 logcat(tag XrSession)+toast 摘要。 */
    private void xrDumpState() {
        StringBuilder sb = new StringBuilder("xrstate enabled=" + xrEnabled(this)
                + " installed=" + xrRuntimeInstalled(this)
                + " stopped=" + (xrRuntimeInstalled(this) ? xrRuntimeStopped(this) : "-")
                + " active=" + mXrActive
                + " imu=" + (mImu != null ? "on" : "off")   // DEV-P3.3 C1: 免 logcat 归因(冷启动 XR 是否已拉起 IMU)
                + " overlay=" + xrOverlayState());   // P3.1: SAW 授权取证(comp 自建窗口路径前置)
        if (mXrBridge != null) {
            sb.append(" bridge[");
            mXrBridge.dumpDiag(sb);
            sb.append("]");
        }
        // REV-01a P1-4: XrServiceBinder.connected() 此前零调用(死代码), 收编为 xrstate
        // 取证字段——binder 链路一眼可判: connected=false+active=true = 断链(归因价值);
        // 双 false = 从未 bind 成功。null=未走 P3.1 binder 路径(老广播路径)。
        sb.append(" binder=").append(mXrBinder == null ? "none"
                : (mXrBinder.connected() ? "connected" : "disconnected"));
        android.util.Log.i("XrSession", sb.toString());
        toast("XR 状态已 dump: logcat 过滤 XrSession");
    }

    /** runtime SAW(SYSTEM_ALERT_WINDOW)授权态取证(P3.1 B: comp 自建窗口路径前置;
     *  P1B 已授权、system_server 重启后可能回 default——xrstate 一眼可判)。 */
    private String xrOverlayState() {
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            android.content.pm.ApplicationInfo ai = pm.getApplicationInfo(XR_RUNTIME_PKG, 0);
            android.app.AppOpsManager ao = (android.app.AppOpsManager) getSystemService(APP_OPS_SERVICE);
            int mode = ao.checkOpNoThrow(android.app.AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
                    ai.uid, XR_RUNTIME_PKG);
            return mode == android.app.AppOpsManager.MODE_ALLOWED ? "granted" : "mode=" + mode;
        } catch (Throwable t) {
            return "unknown";
        }
    }

    /** 壳→runtime 显式广播(setPackage 限定 runtime 包; runtime 侧 receiver=P3 面本批不要求)。
     *  XR_PREPARE 附协议版本 extra(§4.3: 不匹配=拒绝进入 reason=4)。 */
    private void xrBroadcastRuntime(String action) {
        try {
            Intent i = new Intent(action).setPackage(XR_RUNTIME_PKG);
            i.putExtra("proto_ver", com.vrglass.glasstheater.xr.XrFrame.PROTOCOL_VERSION);
            sendBroadcast(i);
        } catch (Throwable t) {
            android.util.Log.w("XrSession", "runtime 广播失败(未安装/stopped): " + t);
        }
    }

    /** §5.2 要点4: send 失败 1Hz 重 arm(有限 10 次, 放弃后状态行降级提示;逻辑全在私有侧)。 */
    private final Runnable mXrRearm = new Runnable() {
        @Override public void run() {
            if (!mXrActive || mXrBridge == null) return;
            if (mXrBridge.downAtMs() == 0) return;   // 已恢复(桥降级演练的壳侧观测量)
            if (mXrRearmTries >= 10) {
                toast("XR 桥已断开(重试放弃)-显示不受影响");
                return;
            }
            mXrRearmTries++;
            try {
                mXrBridge.arm(java.net.InetAddress.getByName("127.0.0.1"));
                android.util.Log.i("XrBridge", "重 arm 第 " + mXrRearmTries + " 次");
            } catch (Throwable ignored) { }
            mHandler.postDelayed(this, 1000);
        }
    };

    /* ---- DEV-CMDPAD(C): 命令手柄服务侧(padon/padoff 生命周期与解析;全部私有) ----
     * padon 语义: 指针源临时切 1(触点绝对映射管线,padmove/padtap 的落点通道),
     * 经 setPointerSrc 官方写点(SrcListener→syncPhoneGaze 幂等,手机源照常启停);
     * padoff 还原 padon 前源。不碰 ctrltype/BLE/虚拟类型——真柄优先级不受影响,
     * 模拟类型(t3/t4)下 padon 只是追加一个命令数据源,padoff 即回到原状。 */

    /** padon/padoff 唯一写点(幂等;toast 只在状态翻转时发,防脚本连发刷屏) */
    private void cmdPadSet(boolean on) {
        if (on) {
            if (mCmdPad.isActive()) return;
            mCmdPad.start(mCmdPadHost);
            if (mCmdPadSrcRestore < 0) mCmdPadSrcRestore = VrController.getPointerSrc();
            if (VrController.getPointerSrc() != 1) VrController.setPointerSrc(1);
            toast("命令手柄: 开(padmove/padtap/padbtn/padgyro,padoff 关)");
            android.util.Log.i("GlassService", "cmdpad on(指针源 1, 还原=" + mCmdPadSrcRestore + ")");
        } else {
            if (!mCmdPad.isActive() && mCmdPadSrcRestore < 0) return;
            mCmdPad.stop();   // 内部自动抬手,防悬挂笔画
            if (mCmdPadSrcRestore >= 0 && VrController.getPointerSrc() != mCmdPadSrcRestore) {
                VrController.setPointerSrc(mCmdPadSrcRestore);
            }
            mCmdPadSrcRestore = -1;
            toast("命令手柄: 关(指针源已还原)");
            android.util.Log.i("GlassService", "cmdpad off");
            pushPose();
        }
    }

    /** "x y" → int[2]{0..255 钳位};非法返回 null 并 toast 用法 */
    private int[] padXY(String arg) {
        try {
            String[] p = arg.trim().split("[,， ]+");
            if (!mCmdPad.isActive()) { toast("命令手柄未开启: 先发 padon"); return null; }
            return new int[]{ Integer.parseInt(p[0].trim()),
                    p.length > 1 ? Integer.parseInt(p[1].trim()) : mCmdPad.lastY255() };
        } catch (Exception e) {
            toast("用法: padmove x y(触点 0..255)");
            return null;
        }
    }

    /** FIX-01④: 手柄/指针链路四项一次性 dump(3DoF 桌面指针无反应排查;logcat 过滤 deskdiag)。
     *  ①手柄连接态 ②帧到达计数(BLE 原始帧 vs Service 位姿回调帧——两者差值定位断点)
     *  ③pointer_src ④IMU 态。另附画面链路环境位。 */
    private void dumpDeskDiag() {
        ImuReader.Stats st = mImu != null ? mImu.stats() : null;
        String imu = mImu == null ? "未启动(桌面视角固定兜底,docs/06 §7)"
                : "running=" + st.running + " iface=" + st.ifaceDesc + " phase=" + st.phase
                        + " hz=" + st.hz + " frames=" + st.frames + " errs=" + st.errs;
        String[] lines = new String[]{
                "deskdiag ===== 指针链路诊断 =====",
                "deskdiag ①手柄 conn=" + VrController.isConnected()
                        + " state=" + mVrState + " batt=" + VrController.getBattery(),
                "deskdiag ②帧计数 bleRaw=" + VrController.statRawFrames()
                        + " poseCb=" + mPoseN + " touchOn=" + mTouchOn
                        + "(" + mTouchX + "," + mTouchY + ")"
                        + "  [bleRaw 增 poseCb 不增=姿态解析/回调断;两者都不增=BLE/Binder 断]",
                "deskdiag ③pointer_src=" + VrController.getPointerSrc()
                        + " (0=倾斜+磁偏航 1=触摸板 2=手机陀螺仪)"
                        + " ptr=(" + (int) mPtrX + "," + (int) mPtrY + ")"
                        + " invert=" + PTR_INVERT_X + "/" + PTR_INVERT_Y + " K=" + PTR_K
                        + " proj=" + (mProjTan ? "tan(f=" + PointerProjector.FOCAL_PX + ")"
                                              : "lin(K=" + PTR_K + ")"),   // DEV-POINT: 投影模型 A/B
                "deskdiag ④IMU " + imu + " " + ImuReader.knobState()   // DEV-KNOB: 旋钮态随 dump 一并可见
                        + " 外推推送=" + (st != null ? st.preds : 0),
                "deskdiag 环境 scene=" + (mDeskScene != null) + " idle=" + (mIdle != null)
                        + " deskPres=" + (mDeskPres != null) + " playing=" + mTheaterActive
                        + " deskMode=" + sDeskMode + " screenOff=" + ModePrefs.screenOff(this)
        };
        for (int i = 0; i < lines.length; i++) {
            android.util.Log.i("GlassService", lines[i]);
        }
    }

    /** ARCH-1①(VER-02 §2.1 L1): 识别规则唯一权威实现收进 GlassDisplay;本类只留委托,
     *  reconcile/稳定窗等 §9.7 敏感调用图原样(调用点不动,只换实现来源)。 */
    private Display findGlass() {
        return GlassDisplay.find(mDm);
    }

    /** DEV-VD2: VD 链路专用眼镜查找(findGlass 名字表失配时的外接屏兜底,规则原样)
     *  ARCH-1①: 兜底实现同址收进 GlassDisplay.findOrFallback(日志串/tag 逐字保留)。 */
    private Display findGlassVd() {
        return GlassDisplay.findOrFallback(mDm);
    }

    /** P3.1 热修: 显示接入就绪门——热插拔竞态实锤(CV10 刚挂载、SF 物理显示表未就绪时
     *  Presentation.show() 在 HWUI 侧 SIGABRT "Failed to acquire physical displays for
     *  WCG support!", abort 不可 try/catch)。就绪判据=isValid+STATE_ON+真实尺寸非 0;
     *  未就绪 200ms 步进重试(上限 15 次=3s), 期间待机页不上屏、reconcile 照常零报错;
     *  仅作用于 2D 非 GL 路径, §9.7 4s 稳定窗语义零触碰。 */
    private int mIdleRetryCount = 0;

    private static boolean displayAttachable(Display d) {
        if (d == null || !d.isValid()) return false;
        if (d.getState() != Display.STATE_ON) return false;
        try {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            d.getRealMetrics(dm);
            return dm.widthPixels > 0 && dm.heightPixels > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 待机屏上屏入口（阶段一③ 后只有一条路）。
     *
     * <p>只发 4s 稳定窗；窗过后由 {@link #showGlScene} 按 sDeskMode 选**场景来源**
     * （DeskScene 或待机页纹理），承载与光学始终是 GlassPresentation + VrGlRenderer。
     *
     * <p>★ 2026-10-18：原来的「窗口直画 Presentation + StandbyView」整条分支已删除。
     * 那种画法绕过 GL，没有畸变/姿态/FOV 模型，等于同一块镜片两套光学假设；
     * 现在待机页和 3D 桌面走同一条 Cv10 路径。GL 起不来就是真空档——
     * 不为此保留一条"看起来能用、其实光学不对"的旁路。
     */
    private void showIdle(Display glass) {
        if (!displayAttachable(glass)) {   // 热修: 就绪门(热插拔竞态, 见上注)
            if (mIdleRetryCount < 15) {
                mIdleRetryCount++;
                final Display fd = glass;
                mHandler.postDelayed(new Runnable() { @Override public void run() {
                    if (!sUp) return;   // REV-01a P0-3 顺手收口: 服务已销毁不得复活待机页(同 postDeskSettle 守卫)
                    showIdle(fd); } }, 200);
            } else {
                mIdleRetryCount = 0;
                android.util.Log.w("GlassService", "showIdle: display 3s 未就绪, 放弃本轮(reconcile 下轮重试)");
            }
            return;
        }
        mIdleRetryCount = 0;
        /* ★★ 2026-10-18 阶段一③：两分支合一。
         *
         * 以前这里是：
         *   if (sDeskMode) { 4s 稳定窗 → GL 桌面 Presentation }
         *   else           { new Presentation + StandbyView(窗口直画，绕过 GL) }
         * 两条分支的差别是「同一个眼镜屏用两套光学假设」。现在统一走
         * GlassPresentation + VrGlRenderer：sDeskMode 只决定**场景来源**
         * （DeskScene 还是待机页纹理），光学/畸变/面板几何只有一套。
         *
         * 4s 热插拔稳定窗仍然保留并作用于**两种模式**：2026-10-08 实测眼镜 DP 屏
         * 挂载后 1.1s 内上 GL 会伴随 system_server 重启（用户已复验该问题消失，
         * 但稳定窗成本低、风险面大，保留）。2D 待机也不再豁免——因为它现在也走 GL 了。
         * FIX-01②: handoff(待机在屏)也允许进入稳定窗——旧画面保持到新首帧再撤。 */
        if (!mDeskSettlePosted
                && (mIdle == null || !(mIdle instanceof GlassPresentation))) {
            postDeskSettle();
        }
    }


    /** §9.7 桌面 4s 稳定窗(FIX-01② 自 showIdle 原样抽取: 时序/复验条件零改动, 仍 4000ms)。
     *  失败回退分支区分 handoff: 2D 待机还在屏时不重复建待机(零空档优先)。 */
    private void postDeskSettle() {
        mDeskSettlePosted = true;
        mHandler.postDelayed(new Runnable() { @Override public void run() {
            if (!sUp) return;   // REV-01a P0-3 顺手收口: 服务已销毁(如划掉 FGS 卡片)不得复活桌面
            mDeskSettlePosted = false;
            Display g = findGlass();
            if (g == null || mTheaterActive || mDeskPres != null) return;
            if (mIdle instanceof GlassPresentation) return;   // 已经是 GL 呈现, 无需再建
            /* ★ 2026-10-18 阶段一③：稳定窗过后按 sDeskMode 选**场景来源**，
             *   但承载始终是 GlassPresentation + VrGlRenderer（光学只有一套）。
             *     sDeskMode=true  → 场景 = DeskScene(3D 桌面)
             *     sDeskMode=false → 场景 = 待机页纹理(2D 桌面, 走同一条 Cv10 畸变)
             *   以前 false 分支根本不进这里（2D 待机在窗口里自画），所以眼镜屏
             *   一直有两套光学假设。 */
            try {
                showGlScene(g, sDeskMode);
            } catch (Throwable t) {
                /* 不兜底：GL 起不来就是真空档。reconcile 下一秒会再试一次，
                 * 保留一条"看起来能用、其实光学不对"的窗口旁路只会掩盖问题。 */
                android.util.Log.e("GlassService",
                        "showGlScene 失败" + (mIdle != null ? ", handoff 保持旧画面(零空档)" : ""), t);
            }
        }}, 4000);
    }

    /**
     * 上 GL 场景（阶段一③ 统一入口）。两种模式只差**场景来源**，承载/光学完全一致。
     *
     * @param desk true=3D 桌面(DeskScene)；false=2D 待机页(纹理源)
     */
    private void showGlScene(Display glass, boolean desk) {
        if (desk) {
            showDesk(glass);
            return;
        }
        showGlStandby(glass);
    }

    /**
     * 2D 待机页经 GL 管线上屏（阶段一②③ 主路径）。
     *
     * <p>与 {@link #showDesk} 同构：都是 GlassPresentation + VrGlRenderer，
     * 差别只在喂进去的东西 —— 桌面喂 DeskScene，这里喂待机页纹理。
     * 这样待机页与 3D 桌面/播放页共用同一条 Cv10 畸变与面板几何。
     *
     * <p>待机页 View 仍然存在，但**不再自己上屏**：它只做两件事——
     * ① 作为数据容器（时钟/媒体/应用/指针状态）；② 提供离屏画布。
     */
    private void showGlStandby(Display glass) {
        if (mStandby == null) {
            mStandby = new StandbyView(this);
            feedStandbyData();
        }
        if (mTestPad == null) {
            mTestPad = new TestPadView(this);
            mTestPad.setVisibility(View.GONE);
        }
        final StandbyView standbyView = mStandby;
        GlassPresentation p = new GlassPresentation(this, glass,
                new GlassPresentation.SurfaceCb() {
                    @Override public void onGlassSurface(Surface s) { }
                });
        p.setSbsMode(2);          // SBS-B, 与桌面/播放同款
        p.set3dof(false);         // 待机页是 2D 平面，无姿态语义
        p.setSbs3d(false);
        p.show();
        mIdle = p;
        mTestMode = mWantTest;
        java.util.Arrays.fill(mCounts, 0);
        java.util.Arrays.fill(mPressed, false);
        mVrOwned = true;
        ensureCtrlBound();
        updateStandbyInfo();
        /* 首帧握手完成后由 GL 自己每帧上传；这里先推一版让画面立刻有内容 */
        pushStandbyToGl();
        android.util.Log.i("GlassService", "showGlStandby: 2D 待机经 GL 管线上屏(Cv10 共用)");
    }

    /** FIX-01②: 首帧观察器——桌面 Presentation 创建后 200ms 轮询 isFirstFrameDone,
     *  就绪即 finishHandoff();8s 上限兜底(GL 死亡时不永久悬挂)。只读标志,不触碰渲染。 */
    private void beginHandoffWatch() {
        if (mHandoffWatchOn) return;
        mHandoffWatchOn = true;
        mHandler.post(mHandoffWatchRun);
    }

    private final Runnable mHandoffWatchRun = new Runnable() { @Override public void run() {
        if (!mHandoffWatchOn) return;
        if (mDeskPres == null) {
            if (mDeskSettlePosted) {           // 4s 稳定窗仍在途,继续等
                mHandler.postDelayed(this, 200);
                return;
            }
            mHandoffWatchOn = false;           // handoff 被取消(desk2d/拔线/播放接管)
            return;
        }
        if (mDeskPres.isFirstFrameDone() || mDeskPres2LongWait()) {
            mHandoffWatchOn = false;
            finishHandoff();
            return;
        }
        mHandler.postDelayed(this, 200);
    }};

    private long mHandoffStartMs;
    private boolean mDeskPres2LongWait() {   // 8s 兜底: GL 一直没出帧也完成切换(与旧行为等价,不留悬挂)
        if (mHandoffStartMs == 0) { mHandoffStartMs = android.os.SystemClock.uptimeMillis(); return false; }
        return android.os.SystemClock.uptimeMillis() - mHandoffStartMs > 8000;
    }

    /** FIX-01②: handoff 收尾——桌面首帧已上屏,此刻才撤 2D 待机。只拆 2D 部分(待机视图),
     *  桌面资源(mDeskScene/mDeskMedia/IMU/手柄)原样保留;先切 mIdle 再 dismiss,引用无缝。 */
    private void finishHandoff() {
        android.app.Presentation old = mIdle;
        mIdle = mDeskPres;
        mDeskPres = null;
        mHandoffStartMs = 0;
        if (old != null) { try { old.dismiss(); } catch (Throwable ignored) { } }
        mStandby = null;
        mTestPad = null;
        mTestMode = false;   // 桌面模式本就 false(与 showDesk 语义一致)
        android.util.Log.i("GlassService", "handoff: 桌面首帧已上屏,撤 2D 待机(零空档切换完成)");
    }

    /** 3D 桌面上屏(docs/06 P1 + docs/07 P2 交互):Presentation + DeskScene + 视频墙 + IMU 视角 */
    private void showDesk(Display glass) {
        if (mDeskMedia == null) {
            mDeskMedia = new com.vrglass.glasstheater.desk.DeskMedia(this,
                    new com.vrglass.glasstheater.desk.DeskMedia.Host() {
                        @Override public void onVideoSize(int w, int h) {
                            if (mIdle instanceof GlassPresentation) {
                                ((GlassPresentation) mIdle).setVideoSize(w, h);
                            }
                        }
                        @Override public void onLibrary(String[] titles, long[] durMs,
                                int resumeIdx, long resumeMs) {
                            if (mDeskScene != null) {
                                mDeskScene.setLibrary(titles, durMs, resumeIdx, resumeMs);
                            }
                        }
                    });
        }
        final com.vrglass.glasstheater.desk.DeskScene scene =
                new com.vrglass.glasstheater.desk.DeskScene(this,
                        new com.vrglass.glasstheater.desk.DeskScene.Host() {
                            @Override public void onLaunchTheater() {
                                String[] paths = MainActivity.sLastPaths;
                                String[] titles = MainActivity.sLastTitles;
                                if (paths == null || paths.length == 0) {
                                    toast("先在手机端选择视频(巨幕页)再从桌面进入");
                                    return;
                                }
                                try {
                                    Intent it = new Intent(GlassService.this, GlassPlayActivity.class);
                                    it.putExtra("paths", paths);
                                    it.putExtra("titles", titles);
                                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                    startActivity(it);   // 播放页 theaterEnter 置位 → reconcile 收桌面
                                } catch (Throwable t) {
                                    android.util.Log.w("GlassService", "桌面进巨幕失败 " + t);
                                }
                            }
                            @Override public void onPlayMedia(int libIndex) {
                                String p = mDeskMedia != null ? mDeskMedia.pathAt(libIndex) : null;
                                if (p != null) mDeskMedia.playPath(p);
                            }
                            @Override public void onPointerSrcCycle() {
                                // V3-PAD 6-2(DES-05 §6): 控制源选择统一手机端——桌面不再渲染
                                // 三键入口,本回调保留(DeskScene.Host 接口零改动)但为空实现;
                                // togglePointerSrc(诊断)与选择器成为仅存写路径(setter 收口)。
                            }
                            @Override public void onPhoneRecenter() {   // C2: 面板按钮回正记参考
                                if (mPhoneGaze != null) {
                                    mPhoneGaze.recenter();
                                    mEuroGX.reset();
                                    mEuroGY.reset();
                                }
                            }
                            @Override public void onLaunchApp(String pkg) {   // P3: 应用网格
                                launchApp(pkg);   // DEV-DESK2D: 同款模式抽私有复用(2D 覆盖层同落点)
                            }
                            @Override public void onWallTap() {   // DES-06 N1 §5-1: 海报墙点击=播当前片
                                // P3 迭代五: 媒体库空不再静默(镜下「墙点不动」实证=空库 no-op)
                                if (mDeskMedia == null || !mDeskMedia.hasMedia()) {
                                    toast("海报墙: 媒体库为空-先在手机端添加媒体");
                                } else {
                                    mDeskMedia.playCurrent();
                                }
                            }
                            @Override public void onWallSwipe(int dir) {   // N1 §5-2: 轻扫切海报
                                if (mDeskMedia != null) mDeskMedia.stepPoster(dir);
                            }
                        });
        mDeskScene = scene;
        loadAppsInto(scene);
        GlassPresentation p = new GlassPresentation(this, glass,
                new GlassPresentation.SurfaceCb() {
                    @Override public void onGlassSurface(Surface s) {
                        if (mDeskMedia == null) return;
                        if (s != null) mDeskMedia.attach(s); else mDeskMedia.detach();
                    }
                });
        p.setScene(scene);
        p.set3dof(true);
        p.show();
        if (mIdle != null) {
            // FIX-01② handoff: 2D 待机仍在屏 → 桌面 Presentation 先叠上,首帧就绪再撤待机
            // (同 display 双窗口,后 show 者居上;任意时刻眼镜屏都有我方画面=零空档)
            mDeskPres = p;
            mHandoffStartMs = 0;
            beginHandoffWatch();
            android.util.Log.i("GlassService", "handoff: 桌面 Presentation 已叠上 display="
                    + glass.getDisplayId() + ",待首帧后撤待机");
        } else {
            mIdle = p;
        }
        mTestMode = false;
        mVrOwned = true;
        ensureCtrlBound();   // V3-PAD: 原直启点收口(同 showIdle)
        startDeskImu();
        syncPhoneGaze();   // C2: 源=2 时手机陀螺仪射线接管(docs/00 §2)
        // 首次进入自动回正: IMU 流稳定后把"正前"定为当前视线(手柄 Home 长按/双击触摸板仍可手动)
        mHandler.postDelayed(new Runnable() { @Override public void run() {
            if (mIdle != null) {
                com.vrglass.glasstheater.desk.DeskScene.recenterAll(mImu, mPhoneGaze);
                mEuroX.reset(); mEuroY.reset(); mEuroGX.reset(); mEuroGY.reset();
                android.util.Log.i("GlassService", "桌面: 自动回正(正前=当前视线)");
            }
        }}, 3000);
        android.util.Log.i("GlassService", "3D 桌面上屏 display=" + glass.getDisplayId());
    }

    /* ---- P3: 应用网格数据 + 电量 HUD ---- */

    private int mLastHandleBatt = -2, mLastPhoneBatt = -2;

    /** 启动器应用(按名排序, 跳过自己, 前 24 个) → 场景网格(C8/VER-02: 公共抽取见 LauncherApps) */
    private void loadAppsInto(com.vrglass.glasstheater.desk.DeskScene scene) {
        try {
            String[][] np = LauncherApps.load(this);
            scene.setApps(np[0], np[1], LauncherApps.vdUsable(this, np[1]));   // DES-06 N3: 角标同源预计算
        } catch (Throwable t) {
            android.util.Log.w("GlassService", "应用扫描失败 " + t);
        }
    }

    /** P3: 电量 HUD 文本(手柄+手机;值变化才重建纹理) */
    private void updateBatteryHud(boolean force) {
        if (mDeskScene == null) return;
        int hb = VrController.getBattery();
        int pb;
        try {
            android.os.BatteryManager bm =
                    (android.os.BatteryManager) getSystemService(BATTERY_SERVICE);
            pb = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
        } catch (Throwable t) { pb = -1; }
        if (!force && hb == mLastHandleBatt && pb == mLastPhoneBatt) return;
        mLastHandleBatt = hb;
        mLastPhoneBatt = pb;
        mDeskScene.setBatteryHud("🎮 " + (hb >= 0 ? hb + "%" : "--")
                + "    📱 " + (pb >= 0 ? pb + "%" : "--"));
    }

    /** 桌面 3DoF 视角:IMU 已授权直启;未授权请求一次(拒绝/失败=视角固定, docs/06 §7 兜底)。
     *  ARCH-1④: 授权流程收编 GlassUsbGranter.ensure 单一入口(静默→弹窗与冷却语义逐点对齐
     *  原实现,宿主差异在 mImuGrantHost);位姿 sink 换共享路由器(巨幕会话在场时让位)。 */
    private void startDeskImu() {
        if (mImu != null) return;
        int r = GlassUsbGranter.ensure(this,
                android.app.PendingIntent.getBroadcast(this, 0,
                        new Intent("com.vrglass.glasstheater.GLASS_IMU_PERM")
                                .setPackage(getPackageName()),
                        android.app.PendingIntent.FLAG_MUTABLE),
                mImuGrantHost);
        if (r == GlassUsbGranter.NO_DEVICE) return;
        if (!GlassUsbGranter.isGranted(this)) {   // 仍未授权 → 通知引导(不依赖弹窗路由)+视角固定兜底
            notifyImuPermissionNeeded();
            return;
        }
        UsbManager um = (UsbManager) getSystemService(USB_SERVICE);
        UsbDevice d = ImuReader.findDevice(um);
        if (d == null) return;
        ImuReader imu = new ImuReader();
        imu.setPoseSink(mSharedImuSink);
        if (sTheaterListener != null) imu.setListener(sTheaterListener, sTheaterListenerUi);
        imu.start(um, d);
        mImu = imu;
        scheduleImuHeal();
        android.util.Log.i("GlassService", "桌面 IMU 已启动(3DoF 视角)");
    }

    /** cmd「imuon」: 为巨幕会话确保共享 IMU 已启动(未授权=静默不启,原巨幕自建守卫同款) */
    private void startTheaterImu() {
        if (mImu != null) return;   // 已在跑(桌面/先前请求)——路由 sink 已覆盖巨幕出口
        UsbManager um = (UsbManager) getSystemService(USB_SERVICE);
        UsbDevice d = ImuReader.findDevice(um);
        if (d == null || !um.hasPermission(d)) return;
        ImuReader r = new ImuReader();
        r.setPoseSink(mSharedImuSink);
        if (sTheaterListener != null) r.setListener(sTheaterListener, sTheaterListenerUi);
        r.start(um, d);
        mImu = r;
        scheduleImuHeal();
        android.util.Log.i("GlassService", "巨幕 IMU 已启动(共享实例)");
    }

    /** cmd「imuoff」: 巨幕会话释放共享 IMU(巨幕出口已注销才真停,防误杀) */
    private void stopTheaterImu() {
        if (sTheaterSink != null) return;   // 出口未注销=巨幕仍在用;注销由巨幕页 onDestroy 保证
        stopDeskImu();
    }

    /** 件2 单测钉(P3.2): IMU 停止允许性(纯函数)。XR 会话期桥喂帧是活跃消费者,
     *  供给不得随桌面呈现撤除而切断(实锤: sentHead 停在 147=hello 拉起→hideIdle→
     *  mIdle dismiss→stopDeskImu→IMU 停; 推送循环与呈现生命周期错误耦合)。 */
    static boolean imuStopAllowed(boolean theaterSinkActive, boolean xrActive) {
        return !theaterSinkActive && !xrActive;
    }

    /** P3.2 件3: 半开态自愈——读线程启动后 8s 共享 sink 无一位姿(授权阶梯半开/
     *  open 半死, 实锤: 授权后二次 imuon 激活阶梯不出现) → close→重新 open 一轮。
     *  有数据即撤销; 自愈后仍无数据允许再走一轮(重开本身重挂看门狗, 天然单循环)。 */
    private static final long IMU_HEAL_TIMEOUT_MS = 8000;
    private final Runnable mImuHeal = new Runnable() {
        @Override public void run() {
            if (mImu == null) return;
            long now = android.os.SystemClock.uptimeMillis();
            boolean noData = mLastSinkPoseMs == 0
                    || (now - mLastSinkPoseMs) > IMU_HEAL_TIMEOUT_MS;
            if (!noData) return;   // 有数据: 撤销(一次自愈循环结束)
            android.util.Log.w("GlassService", "IMU 自愈: 启动后 8s 无位姿, close→重新 open");
            try { mImu.stop(); } catch (Throwable ignored) { }
            mImu = null;
            startDeskImu();   // 重开(内部重新 scheduleImuHeal; 仍死则再自愈一轮)
        }
    };

    private void scheduleImuHeal() {
        mHandler.removeCallbacks(mImuHeal);
        mHandler.postDelayed(mImuHeal, IMU_HEAL_TIMEOUT_MS);
    }

    /** P3.2 件3: IMU 授权缺失引导走通知(不依赖 USB 弹窗路由——坏内屏上系统弹窗
     *  成僵尸的 AOSP 定性见报告; 系统侧登记不修)。 */
    private void notifyImuPermissionNeeded() {
        try {
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            android.app.NotificationChannel ch = new android.app.NotificationChannel(
                    "gt_imu", "眼镜 IMU", android.app.NotificationManager.IMPORTANCE_DEFAULT);
            nm.createNotificationChannel(ch);
            android.app.Notification n = new android.app.Notification.Builder(this, "gt_imu")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle("眼镜 IMU 需要授权")
                    .setContentText("点按打开 GlassTheater 完成 USB 设备授权(头动追踪)")
                    .setContentIntent(android.app.PendingIntent.getActivity(this, 1,
                            new Intent(this, MainActivity.class),
                            android.app.PendingIntent.FLAG_IMMUTABLE))
                    .setAutoCancel(true)
                    .build();
            nm.notify(2001, n);
        } catch (Throwable t) {
            android.util.Log.w("GlassService", "IMU 授权通知失败 " + t);
        }
    }

    private void stopDeskImu() {
        if (!imuStopAllowed(sTheaterSink != null, mXrActive)) return;   // ARCH-1④ + P3.2 件2(XR 消费者门控)
        if (mImu != null) {
            try { mImu.stop(); } catch (Throwable ignored) { }
            mImu = null;
        }
    }

    private void hideIdle() {
        // DES-07 §5.3: XR 侧收口(与 destroyVdQuiet 同位同级;增分支不改时序)——
        // 拔线/软关闭/播放接管等任一 hideIdle 路径都粘性退出 XR 会话+通知 runtime 停。
        // XR-P2FIX2: xrenter 触发的待机页收起(reconcile wantIdle 项)属进入路径而非退出意图,
        // mXrEntering 置位时豁免本次 teardown 并消费标志; 其余路径照旧收口。
        if (mXrEntering) {
            mXrEntering = false;
            android.util.Log.i("XrSession", "hideIdle: XR 进入豁免(待机页收起不收口会话)");
        } else if (mXrActive || (mXrBridge != null && mXrBridge.armed())) {
            xrTeardown("hideIdle: XR 会话随显示收口退出");
        }
        if (mVdPres != null || mVd != null) {
            destroyVdQuiet();   // DEV-VD: 拔线/下屏/播放接管前先静默回收上镜会话(§8.4②③)
        }
        mHandoffWatchOn = false;   // FIX-01②: handoff 观察器一并停(拔线/desk2d/播放接管)
        mHandoffStartMs = 0;
        if (mDeskPres != null) {   // FIX-01②: handoff 在途的桌面 Presentation 一并撤(全清)
            try { mDeskPres.dismiss(); } catch (Throwable ignored) { }
            mDeskPres = null;
        }
        if (mIdle != null) {
            try { mIdle.dismiss(); } catch (Throwable ignored) { }
            mIdle = null;
            mStandby = null;
            mTestPad = null;
            mTestMode = false;
            mDeskSettlePosted = false;   // 桌面稳定窗复位(拔插重新计时)
            if (mDeskMedia != null) mDeskMedia.detach();
            stopDeskImu();
            syncPhoneGaze();   // C2: 下屏后手机源一并停
            if (mDeskScene != null) {
                try { mDeskScene.releaseGl(); } catch (Throwable ignored) { }
                mDeskScene = null;
            }
            if (mVrOwned) {
                mVrOwned = false;
                // 播放页接管期间(mTheaterActive)连接归播放页管,不停
                if (!mTheaterActive) VrController.stop();
            }
        }
    }

    public static void start(Context c) {
        try {
            Intent i = new Intent(c, GlassService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable ignored) {
            /* 后台启动受限时静默;前台再试 */
        }
    }

    @Override
    public IBinder onBind(Intent i) { return null; }

    @Override
    public void onDestroy() {
        sUp = false;   // DEV-V1UX(P0-2)
        sLive = null;   // ARCH-1④
        mHandler.removeCallbacks(mReconcile);
        // REV-01a P0-3: 清理清单补齐新增会话资源——否则 sTheaterSink 悬挂持有已死
        // Activity 的匿名 sink 实例(泄漏), 且 stopTheaterImu 的 `if (sTheaterSink
        // != null) return;` 恒真 → 共享 IMU 永不停。对称性: 巨幕页正常退出走的注销
        // 就是 setTheaterPoseSink(null)/setTheaterImuListener(null,null)(纯置静态,
        // 无独立 remove/unregister), 此处同形态置 null 等价。
        sTheaterSink = null;
        sTheaterListener = null;
        sTheaterListenerUi = null;
        mHandler.removeCallbacks(mImuHeal);      // REV-01a P0-3: 排队自愈 Runnable 一并撤
        mHandler.removeCallbacks(mRecenterRun);  // REV-01a P0-3: postDelayed 600ms 的回正 Runnable 一并撤
        unregisterReceiver(mDetach);
        if (mXrBridge != null) mXrBridge.disarm();   // DES-07 §5.3: onDestroy 增 disarm 一行
        hideIdle();
        super.onDestroy();
    }
}
