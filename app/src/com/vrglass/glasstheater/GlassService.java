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
import android.hardware.display.DisplayManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Display;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 眼镜常驻服务: 插入即接管显示待机页(正确 SBS 几何), 拔线即退出 */
public class GlassService extends Service {
    public static volatile boolean sPlaying = false;  // 播放器接管期间为 true
    private static final String CH = "glass";
    /** 平台定稿(docs/00 §0/§3): 插眼镜默认 3D 桌面(docs/06);false=回退 2D 待机页(调试用, cmd desk2d/desk3d 切) */
    public static volatile boolean sDeskMode = true;

    private DisplayManager mDm;
    private Presentation mIdle;
    private volatile int mGlassId = -1;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat mFmt = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);

    private final Runnable mReconcile = new Runnable() {
        @Override public void run() {
            try {
                Display glass = findGlass();
                mGlassId = glass != null ? glass.getDisplayId() : -1;
                boolean wantIdle = glass != null && !sPlaying;
                boolean haveIdle = mIdle != null;
                if (wantIdle && !haveIdle) {
                    android.util.Log.i("GlassService", "reconcile: 显示待机页 disp=" + mGlassId);
                    showIdle(glass);
                } else if ((!wantIdle || glass == null) && haveIdle) {
                    android.util.Log.i("GlassService", "reconcile: 收起待机页");
                    hideIdle();
                }
                if (mIdle != null && !mTestMode) {
                    updateStandbyInfo();   // 每秒刷时钟/状态行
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
    /** 透视系数:半屏 800px 对应 ±30° FOV → K=800/tan30°≈1386(指哪打哪的指向投影) */
    public static volatile float PTR_K = 22f;   /* 线性映射: 每度 22px(±36° 全屏), 均匀跟手 */
    /** 方向反转身开关(实测若左右/上下反了,置 1;作用于指向向量 vx/vy) */
    public static volatile int PTR_INVERT_X = 0;
    public static volatile int PTR_INVERT_Y = 1;   /* 实测(2026-10-08): 倾斜指向上/下与十字相反, 默认反转 */

    /* One Euro 滤波参数(实时可调; 测试页三档 低/中/高) */
    public static volatile float OE_MINCUTOFF = 1.0f;   // 静止稳定性(越小越稳)
    public static volatile float OE_BETA = 0.007f;      // 速度系数(越大越跟手)
    public static volatile float OE_DCUTOFF = 1.0f;
    private static OneEuro mEuroX = new OneEuro(1f, 0.007f, 1f);
    private static OneEuro mEuroY = new OneEuro(1f, 0.007f, 1f);

    /** 测试页三档切换: 设参数并重建滤波器(丢历史, 即时生效) */
    public static void setEuroParams(float minCutoff, float beta, float dCutoff) {
        OE_MINCUTOFF = minCutoff;
        OE_BETA = beta;
        OE_DCUTOFF = dCutoff;
        mEuroX = new OneEuro(minCutoff, beta, dCutoff);
        mEuroY = new OneEuro(minCutoff, beta, dCutoff);
    }

    private StandbyView mStandby;
    private TestPadView mTestPad;
    private com.vrglass.glasstheater.desk.DeskMedia mDeskMedia;
    private com.vrglass.glasstheater.desk.DeskScene mDeskScene;
    private ImuReader mImu;
    /* ---- C2: 手机陀螺仪源(POINTER_SRC=2, docs/00 §2 回退主力) ---- */
    private PhoneGazeSource mPhoneGaze;
    private float mGazeYaw, mGazePitch;                 // 回正后 yaw/pitch(°, 已滤波)
    private final OneEuro mEuroGX = new OneEuro(1f, 0.007f, 1f);
    private final OneEuro mEuroGY = new OneEuro(1f, 0.007f, 1f);
    private long mLastGazeMs;
    private boolean mTestMode;
    private boolean mWantTest;   /* 粘性: showIdle 重建视图时保留测试模式 */
    /** 待机页是否为 VrController 的启动者(hideIdle 时只停自己启的,防误杀播放页连接) */
    private boolean mVrOwned;
    private final int[] mCounts = new int[6];
    private final boolean[] mPressed = new boolean[6];
    private String mVrState = "未启用";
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
            if (mDeskScene != null && VrController.POINTER_SRC != 2) {
                mDeskScene.onHandlePose(q);   // 源=2 时射线由手机陀螺仪驱动(mGazeSink)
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
            if (mDeskScene != null && VrController.POINTER_SRC == 2) {
                mDeskScene.onHandlePose(qDelta);   // 射线方向改由手机驱动
            }
            long now = android.os.SystemClock.uptimeMillis();
            mGazeYaw = mEuroGX.filter(yawDeg, now);
            mGazePitch = mEuroGY.filter(pitchDeg, now);
            if (VrController.POINTER_SRC != 2 || mIdle == null) return;
            if (now - mLastGazeMs < 16) return;    // ~60Hz
            mLastGazeMs = now;
            mPtrX = clampf(S / 2f + mGazeYaw * PTR_K, 120, S - 120);
            mPtrY = clampf(S / 2f - mGazePitch * PTR_K, 120, S - 120);
            pushPose();   // → 待机页/测试页渲染更新(桌面 HUD P3 接)
        }
    };

    /** 手机源开关对齐:在屏 && POINTER_SRC==2 → 启动, 否则停(手动切换, 不做自动降级) */
    private void syncPhoneGaze() {
        boolean want = mIdle != null && VrController.POINTER_SRC == 2;
        if (want && mPhoneGaze == null) {
            mPhoneGaze = new PhoneGazeSource();
            mPhoneGaze.start(this, mGazeSink);
            mEuroGX.reset();
            mEuroGY.reset();
        } else if (!want && mPhoneGaze != null) {
            mPhoneGaze.stop();
            mPhoneGaze = null;
        }
    }

    /** 外部命令入口:手机音量键确认 / 触屏双指回正(本 App Activity 前台时拦截转发) */
    public static void notifyPhoneConfirm(Context c) { sendCmd(c, "phoneconfirm"); }
    public static void notifyPhoneRecenter(Context c) { sendCmd(c, "phonerecenter"); }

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
     *  v = R(qRel)·(0,0,-1) 为指向单位向量,透视投影 px=800+(vx/−vz)·K,py=800−(vy/−vz)·K */
    private void handlePose(float[] q) {
        // 倾斜+磁偏航(e-compass): pitch 驱动纵向, yaw 驱动横向 → 完整 2D 指向
        float[] t = new float[3];
        VrController.getTilt(t);
        float sx = PTR_INVERT_X != 0 ? -1f : 1f;
        float sy = PTR_INVERT_Y != 0 ? -1f : 1f;
        float pitchDeg = t[0] * sy;    // 抬头+
        float rollDeg = t[1] * sx;     // 右倾+
        float yawDeg = t[2] * sx;      // 磁航向(相对回正, ±180)
        long nowMs = android.os.SystemClock.uptimeMillis();
        float rawFx = S / 2f + rollDeg * PTR_K;       // 右倾 → 右移(回退: 磁航向对角退化, 滚转横向稳定)
        float rawFy = S / 2f - pitchDeg * PTR_K;      // 俯仰 → 上下
        mPtrFx = clampf(mEuroX.filter(rawFx, nowMs), 120, S - 120);   // One Euro: 静稳+动态跟手
        mPtrFy = clampf(mEuroY.filter(rawFy, nowMs), 120, S - 120);
        // 欧拉角(测试页显示,相对回正参考)
        mYaw = yawDeg;
        mPitch = pitchDeg;
        mRoll = rollDeg;
        mPoseN++;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - mLastPoseMs < 16) return;   // ~60Hz 节流
        mLastPoseMs = now;
        pushPose();
    }

    private void pushPose() {
        if (mIdle == null) return;
        // 双模式合成:触摸源+接触中 → 触点瞬移;抬手停在原地;指向源 → 3DoF 投影
        if (VrController.POINTER_SRC == 1 && mTouchOn) {
            mPtrX = clampf(mTouchX / 255f * S, 120, S - 120);
            mPtrY = clampf(mTouchY / 255f * S, 120, S - 120);
        } else if (VrController.POINTER_SRC == 0 || !mTouchOn) {
            if (VrController.POINTER_SRC == 0) { mPtrX = mPtrFx; mPtrY = mPtrFy; }
            // POINTER_SRC==1 且未接触:保持原地(不回落、不淡出)
        }
        boolean pressing = mTouchOn || mPressed[0];   // 触摸接触或扳机按下 → 光标按下态
        if (mTestMode && mTestPad != null) {
            mTestPad.setTouch(mTouchX, mTouchY, mTouchOn);
            mTestPad.setPtrPressed(pressing);
            mTestPad.update(mPressed, mCounts, mYaw, mPitch, mRoll,
                    mPtrX, mPtrY, VrController.isConnected());
        } else if (mStandby != null) {
            mStandby.setPtrPressed(pressing);
            mStandby.setPointer(mPtrX, mPtrY, VrController.isConnected());
        }
    }

    /** 触摸板:接触沿/拖动/抬手。bit1 下降沿 + 会话位移 <40 内容px = 轻点确认 */
    private void handleTouch(int x, int y, boolean contact) {
        if (contact && !mTouchOn) {                 // 接触开始
            mTouchDownX = x;
            mTouchDownY = y;
            mTouchMaxDisp = 0f;
        } else if (contact) {                        // 拖动:累计最大位移
            float dx = Math.abs(x / 255f * S - mTouchDownX / 255f * S);
            float dy = Math.abs(y / 255f * S - mTouchDownY / 255f * S);
            mTouchMaxDisp = Math.max(mTouchMaxDisp, Math.max(dx, dy));
        }
        mTouchOn = contact;
        if (contact) { mTouchX = x; mTouchY = y; }
        pushPose();
    }

    /** 主确认动作:扳机按下与触摸板轻点共用 */
    private void handlePrimaryDown() {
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
            if (mStandby != null && mStandby.hitTest(mPtrX, mPtrY)) {
                mStandby.flashButton();
                enterTest();                         // 指针命中「🧪 测试」
            }
        }
    }

    /** 指针源切换(测试页):0/1 循环;C2 手机源(2)从桌面设置/ControllerTest 切 */
    private void togglePointerSrc() {
        VrController.POINTER_SRC = VrController.POINTER_SRC == 1 ? 0 : 1;
        toast("指针源 → " + (VrController.POINTER_SRC == 1 ? "触摸板" : "3DoF 指向"));
        syncPhoneGaze();
        pushPose();
    }

    private void handleButton(int bit, boolean down) {
        if (bit < 0 || bit > 5) return;
        mPressed[bit] = down;
        if (bit == 4) {   // Home:长按=指针回正
            if (down) mHandler.postDelayed(mRecenterRun, 600);
            else mHandler.removeCallbacks(mRecenterRun);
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
            if (bit == 0 && mStandby != null && mStandby.hitTest(mPtrX, mPtrY)) {
                mStandby.flashButton();
                enterTest();                      // 指针命中「🧪 测试」+扳机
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
        mStandby.setClock(mFmt.format(new Date()));
        boolean c = VrController.isConnected();
        int batt = VrController.getBattery();
        mStandby.setInfo(new String[]{
                "GlassTheater 待机中",
                "🎮 手柄: " + mVrState + (batt >= 0 ? " · 🔋" + batt + "%" : ""),
                c ? "指/触「🧪 测试」,扳机或轻点确认" : "等待手柄连接…",
                "display " + mGlassId + " · SBS-B"});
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
                .build();
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else
            startForeground(1, n);
        registerReceiver(mDetach, new IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED));
        mHandler.post(mReconcile);
    }

    @Override
    public int onStartCommand(Intent i, int f, int id) {
        if (i != null && i.hasExtra("cmd")) {
            String cmd = i.getStringExtra("cmd");
            android.util.Log.i("GlassService", "外部命令: " + cmd);
            if ("test".equals(cmd)) enterTest();
            else if ("standby".equals(cmd)) exitTest();
            else if ("desk3d".equals(cmd)) { sDeskMode = true; hideIdle(); }   // reconcile 下一秒重建
            else if ("desk2d".equals(cmd)) { sDeskMode = false; hideIdle(); }
            else if ("phoneconfirm".equals(cmd)) {                     // C2: 手机音量键/轻点=确认
                if (VrController.POINTER_SRC == 2) {
                    if (mDeskScene != null) mDeskScene.onButton(0, true);   // 桌面=射线确认
                    else handlePrimaryDown();                                // 待机页=命中测试
                }
            }
            else if ("phonerecenter".equals(cmd)) {                    // C2: 触屏双指=回正记参考
                if (mPhoneGaze != null) {
                    mPhoneGaze.recenter();
                    mEuroGX.reset();
                    mEuroGY.reset();
                    toast("手机陀螺仪: 已回正记参考");
                }
            }
            else if ("calon".equals(cmd)) { VrController.CAL_LOG = true; toast("标定日志: 开"); }
            else if ("caloff".equals(cmd)) { VrController.CAL_LOG = false; toast("标定日志: 关"); }
            else if ("rawon".equals(cmd)) { VrController.LOG_RAW = true; toast("原始帧日志: 开"); }
            else if ("rawoff".equals(cmd)) { VrController.LOG_RAW = false; toast("原始帧日志: 关"); }
        }
        return START_STICKY;
    }

    private Display findGlass() {
        for (Display d : mDm.getDisplays()) {
            if (d.getDisplayId() == Display.DEFAULT_DISPLAY) continue;
            String nm = d.getName();
            if (nm == null) continue;
            String u = nm.toUpperCase();
            if (u.contains("HUAWEI") || u.contains("AV03") || u.contains("CV10")) return d;
        }
        return null;
    }

    private void showIdle(Display glass) {
        if (sDeskMode) {
            try {
                showDesk(glass);
                return;
            } catch (Throwable t) {
                android.util.Log.e("GlassService", "showDesk 失败, 本轮回退 2D 待机页", t);
            }
        }
        try {
            Presentation p = new Presentation(this, glass);
            FrameLayout root = new FrameLayout(this);
            mStandby = new StandbyView(this);
            mTestPad = new TestPadView(this);
            mTestPad.setVisibility(View.GONE);
            root.addView(mStandby, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            root.addView(mTestPad, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            p.setContentView(root, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            p.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            p.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= 28) {
                try {
                    p.getWindow().getAttributes().layoutInDisplayCutoutMode =
                            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                } catch (Throwable ignored) { }
            }
            p.getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN);
            p.show();
            mIdle = p;
            mTestMode = mWantTest;   /* 命令/交互请求的测试模式在重建后保留 */
            java.util.Arrays.fill(mCounts, 0);
            java.util.Arrays.fill(mPressed, false);
            mVrOwned = true;
            VrController.start(this, mVrListener);   // 手柄一连,待机页即出指针
            updateStandbyInfo();
        } catch (Throwable t) {
            android.util.Log.e("GlassService", "showIdle 失败", t);
            mIdle = null;
        }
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
                        @Override public void onLibrary(String[] titles) {
                            if (mDeskScene != null) mDeskScene.setLibrary(titles);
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
                                    startActivity(it);   // sPlaying 置位 → reconcile 收桌面
                                } catch (Throwable t) {
                                    android.util.Log.w("GlassService", "桌面进巨幕失败 " + t);
                                }
                            }
                            @Override public void onPlayMedia(int libIndex) {
                                String p = mDeskMedia != null ? mDeskMedia.pathAt(libIndex) : null;
                                if (p != null) mDeskMedia.playPath(p);
                            }
                            @Override public void onPointerSrcCycle() {
                                VrController.POINTER_SRC =
                                        (VrController.POINTER_SRC + 1) % 3;   // 0/1/2(C2 手机源)
                                toast("指针源 → " + (VrController.POINTER_SRC == 1 ? "触摸板拖动"
                                        : (VrController.POINTER_SRC == 0 ? "倾斜+磁偏航" : "手机陀螺仪")));
                                syncPhoneGaze();   // 源=2 → 启手机陀螺仪, 其他 → 停
                                if (mDeskScene != null) mDeskScene.invalidateSettings();
                            }
                            @Override public void onPhoneRecenter() {   // C2: 面板按钮回正记参考
                                if (mPhoneGaze != null) {
                                    mPhoneGaze.recenter();
                                    mEuroGX.reset();
                                    mEuroGY.reset();
                                }
                            }
                            @Override public void onLaunchApp(String pkg) {   // P3: 应用网格
                                try {
                                    Intent i = getPackageManager()
                                            .getLaunchIntentForPackage(pkg);
                                    if (i != null) {
                                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                        startActivity(i);
                                    }
                                } catch (Throwable t) {
                                    android.util.Log.w("GlassService", "启动应用失败 " + pkg + " " + t);
                                }
                            }
                            @Override public void onViewPanelReady(          // P3: 设置 VD 就绪
                                    com.vrglass.glasstheater.desk.ViewPanel vp,
                                    android.view.Display d, int w, int h) {
                                showSettingsPanel(vp, d);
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
        mIdle = p;
        mTestMode = false;
        mVrOwned = true;
        VrController.start(this, mVrListener);   // 手柄一连即出射线(P2 交互件)
        startDeskImu();
        syncPhoneGaze();   // C2: 源=2 时手机陀螺仪射线接管(docs/00 §2)
        android.util.Log.i("GlassService", "3D 桌面上屏 display=" + glass.getDisplayId());
    }

    /* ---- P3: 应用网格数据 + 设置 ViewPanel + 电量 HUD ---- */

    private android.app.Presentation mVpPres;      // 设置面板 Presentation(VD 上)
    private int mLastHandleBatt = -2, mLastPhoneBatt = -2;

    /** 启动器应用(按名排序, 跳过自己, 前 8 个) → 场景网格 */
    private void loadAppsInto(com.vrglass.glasstheater.desk.DeskScene scene) {
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            Intent li = new Intent(Intent.ACTION_MAIN);
            li.addCategory(Intent.CATEGORY_LAUNCHER);
            java.util.List<android.content.pm.ResolveInfo> rl =
                    pm.queryIntentActivities(li, 0);
            java.util.ArrayList<String> names = new java.util.ArrayList<String>();
            java.util.ArrayList<String> pkgs = new java.util.ArrayList<String>();
            java.util.Collections.sort(rl, new java.util.Comparator<android.content.pm.ResolveInfo>() {
                @Override public int compare(android.content.pm.ResolveInfo a,
                        android.content.pm.ResolveInfo b) {
                    String an = a.loadLabel(getPackageManager()) == null ? ""
                            : a.loadLabel(getPackageManager()).toString();
                    String bn = b.loadLabel(getPackageManager()) == null ? ""
                            : b.loadLabel(getPackageManager()).toString();
                    return an.compareToIgnoreCase(bn);
                }
            });
            for (android.content.pm.ResolveInfo r : rl) {
                String pkg = r.activityInfo != null ? r.activityInfo.packageName : null;
                if (pkg == null || getPackageName().equals(pkg)) continue;
                CharSequence lb = r.loadLabel(pm);
                names.add(lb != null ? lb.toString() : pkg);
                pkgs.add(pkg);
                if (pkgs.size() >= 8) break;   // docs/06 §6 验收: 能启动手机应用(一页 2×4)
            }
            scene.setApps(names.toArray(new String[0]), pkgs.toArray(new String[0]));
        } catch (Throwable t) {
            android.util.Log.w("GlassService", "应用扫描失败 " + t);
        }
    }

    /** P3: 设置 ViewPanel — Presentation 承载普通 View(亮度/音量滑条 + 控制源 + 回正) */
    private void showSettingsPanel(final com.vrglass.glasstheater.desk.ViewPanel vp,
            android.view.Display d) {
        try {
            if (mVpPres != null) { try { mVpPres.dismiss(); } catch (Throwable ignored) { } }
            mVpPres = new Presentation(this, d) {
                @Override protected void onCreate(android.os.Bundle b) {
                    super.onCreate(b);
                    setContentView(buildSettingsUi(this));
                }
            };
            mVpPres.show();
            vp.setDecor(mVpPres.getWindow().getDecorView());
            android.util.Log.i("GlassService", "设置 ViewPanel 上屏 display=" + d.getDisplayId());
        } catch (Throwable t) {
            android.util.Log.w("GlassService", "设置 ViewPanel 失败 " + t);
        }
    }

    /** 设置 UI:全部普通 Widget, 射线→MotionEvent 注入驱动(docs/06 §4) */
    private android.view.View buildSettingsUi(final Presentation pres) {
        android.content.Context c = pres.getContext();
        float den = c.getResources().getDisplayMetrics().density;
        android.widget.LinearLayout root = new android.widget.LinearLayout(c);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (14 * den);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(0xF2101014);

        android.widget.TextView title = new android.widget.TextView(c);
        title.setText("设置");
        title.setTextSize(20);
        title.setTextColor(0xFFFFFFFF);
        root.addView(title);

        root.addView(label(c, "亮度(眼镜屏)"));
        final android.widget.SeekBar bright = new android.widget.SeekBar(c);
        bright.setMax(100);
        WindowManager.LayoutParams la = mIdle != null ? mIdle.getWindow().getAttributes() : null;
        float cur = la != null && la.screenBrightness > 0 ? la.screenBrightness : 0.6f;
        bright.setProgress((int) (cur * 100f));
        bright.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar s,
                    int p, boolean fromUser) {
                if (!fromUser || mIdle == null) return;
                WindowManager.LayoutParams a = mIdle.getWindow().getAttributes();
                a.screenBrightness = Math.max(0.02f, p / 100f);
                try { mIdle.getWindow().setAttributes(a); } catch (Throwable ignored) { }
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar s) { }
            @Override public void onStopTrackingTouch(android.widget.SeekBar s) { }
        });
        root.addView(bright);

        root.addView(label(c, "媒体音量"));
        final android.media.AudioManager am =
                (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        final android.widget.SeekBar vol = new android.widget.SeekBar(c);
        vol.setMax(am != null ? am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) : 15);
        vol.setProgress(am != null ? am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) : 0);
        vol.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar s,
                    int p, boolean fromUser) {
                if (!fromUser || am == null) return;
                try {
                    am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, p, 0);
                } catch (Throwable ignored) { }
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar s) { }
            @Override public void onStopTrackingTouch(android.widget.SeekBar s) { }
        });
        root.addView(vol);

        root.addView(label(c, "控制源(手动, 不自动降级)"));
        android.widget.LinearLayout srcRow = new android.widget.LinearLayout(c);
        srcRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        String[] srcNames = {"倾斜", "触摸板", "手机陀螺仪"};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            android.widget.Button b = new android.widget.Button(c);
            b.setText(srcNames[i]);
            b.setOnClickListener(new android.view.View.OnClickListener() {
                @Override public void onClick(View v) {
                    VrController.POINTER_SRC = idx;
                    syncPhoneGaze();
                    toast("指针源 → " + (idx == 1 ? "触摸板拖动"
                            : (idx == 0 ? "倾斜+磁偏航" : "手机陀螺仪")));
                    if (mDeskScene != null) mDeskScene.invalidateSettings();
                }
            });
            srcRow.addView(b, new android.widget.LinearLayout.LayoutParams(
                    0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        root.addView(srcRow);

        android.widget.LinearLayout btnRow = new android.widget.LinearLayout(c);
        btnRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        android.widget.Button rc = new android.widget.Button(c);
        rc.setText("回正(全源)");
        rc.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(View v) {
                VrController.recenter();
                if (mImu != null) mImu.recenter();
                if (mPhoneGaze != null) mPhoneGaze.recenter();
                mEuroX.reset(); mEuroY.reset(); mEuroGX.reset(); mEuroGY.reset();
                toast("已回正: 视角对齐正前");
            }
        });
        btnRow.addView(rc, new android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        android.widget.Button info = new android.widget.Button(c);
        info.setText("电量刷新");
        info.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(View v) {
                updateBatteryHud(true);
            }
        });
        btnRow.addView(info, new android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(btnRow);
        return root;
    }

    private android.widget.TextView label(android.content.Context c, String s) {
        android.widget.TextView t = new android.widget.TextView(c);
        t.setText(s);
        t.setTextSize(13);
        t.setTextColor(0xFFCCCCCC);
        int tp = (int) (6 * c.getResources().getDisplayMetrics().density);
        t.setPadding(0, tp, 0, tp / 2);
        return t;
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

    /** 桌面 3DoF 视角:IMU 已授权直启;未授权请求一次(拒绝/失败=视角固定, docs/06 §7 兜底) */
    private void startDeskImu() {
        if (mImu != null) return;
        UsbManager um = (UsbManager) getSystemService(USB_SERVICE);
        UsbDevice d = ImuReader.findDevice(um);
        if (d == null) return;
        if (!um.hasPermission(d)) {
            try {
                Intent pi = new Intent("com.vrglass.glasstheater.GLASS_IMU_PERM")
                        .setPackage(getPackageName());
                um.requestPermission(d, android.app.PendingIntent.getBroadcast(
                        this, 0, pi, android.app.PendingIntent.FLAG_MUTABLE));
                android.util.Log.i("GlassService", "IMU 权限请求已发(拒绝则桌面视角固定)");
            } catch (Throwable t) {
                android.util.Log.w("GlassService", "IMU 权限请求失败 " + t);
            }
            return;
        }
        ImuReader r = new ImuReader();
        r.setPoseSink(new ImuReader.PoseSink() {
            @Override public void onPose(float x, float y, float z, float w) {
                if (mIdle instanceof GlassPresentation) {
                    ((GlassPresentation) mIdle).setPose(x, y, z, w);
                }
            }
        });
        r.start(um, d);
        mImu = r;
        android.util.Log.i("GlassService", "桌面 IMU 已启动(3DoF 视角)");
    }

    private void stopDeskImu() {
        if (mImu != null) {
            try { mImu.stop(); } catch (Throwable ignored) { }
            mImu = null;
        }
    }

    private void hideIdle() {
        if (mIdle != null) {
            try { mIdle.dismiss(); } catch (Throwable ignored) { }
            mIdle = null;
            mStandby = null;
            mTestPad = null;
            mTestMode = false;
            if (mDeskMedia != null) mDeskMedia.detach();
            stopDeskImu();
            syncPhoneGaze();   // C2: 下屏后手机源一并停
            if (mVpPres != null) {
                try { mVpPres.dismiss(); } catch (Throwable ignored) { }
                mVpPres = null;
            }
            if (mDeskScene != null) {
                try { mDeskScene.releaseGl(); } catch (Throwable ignored) { }
                mDeskScene = null;
            }
            if (mVrOwned) {
                mVrOwned = false;
                // 播放页接管期间(sPlaying)连接归播放页管,不停
                if (!sPlaying) VrController.stop();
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
        mHandler.removeCallbacks(mReconcile);
        unregisterReceiver(mDetach);
        hideIdle();
        super.onDestroy();
    }
}
