package com.vrglass.glasstheater;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;

import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * V3: 华为 VR 手柄(3DoF)接入。BLE 名/MAC 过滤 → GATT 直连(免配对)→ 订阅 ffb4a651
 * → 20 字节帧 @100Hz(2026-10 活体滑动实验全解):
 *   [0]=按键掩码 0xc0|bit0扳机 bit1触摸接触 bit2音量− bit3音量+ bit4Home bit5返回
 *   [1]=帧序号  [2..7]=accel xyz int16 LE(1g≈32650)  [8..13]=gyro xyz int16 LE
 *   [14]=未知噪声  [15]=触Y  [16]=触X(0..255,抬手=(0,0)哨兵)
 *   [17]=电量%  [18..19]=BE16 帧计数
 * IMU 喂现有 AttitudeSolver(Mahony 6 轴)→ 四元数回调;触点 → onTouch 回调。
 * 注意:禁用 lambda(构建器 ecj 编译 lambda 会失败),全部匿名内部类。
 */
public class VrController {
    private static final String TAG = "VrCtrl";
    private static final UUID UUID_SVC =
            UUID.fromString("622f5b2a-60da-4484-929a-69e3a9140258");
    private static final UUID UUID_FFB4 =
            UUID.fromString("ffb4a651-c224-420b-a134-13d3aba313fb");
    private static final UUID UUID_CCCD =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    /** gyro 原始值→rad/s:量程未活体钉死,按同系列 ±2000dps 满量程 int16 取 2000/32768
     *  (挥动 ±1300 ≈ 79dps,与抓包观感吻合);可经 90° 校准向导实测修正(SharedPreferences 持久化)。 */
    public static volatile float GYRO_DPS_PER_LSB = 2000f / 32768f;
    /** accel 原始值→g:抓包实测 1g≈32650 */
    public static final float ACCEL_LSB_PER_G = 32650f;
    private static final float RAD2DEG = 180f / (float) Math.PI;
    /** 轴向贴片预设 0..5(传感器轴→体轴 x右/y上/z后 的重映射),测试页可循环切换实时生效 */
    public static volatile int AXIS_PRESET = 0;

    public interface Listener {
        void onButton(int bit, boolean down);  // bit: 1触摸板按压/0扳机/2/3/4/5
        void onPose(float[] quat);            // {x,y,z,w}
        void onState(String s);               // 连接状态文本
        void onTouch(int x, int y, boolean contact);  // 触摸板触点 0..255
    }

    /** 指针来源:0=3DoF 指向投影(默认,指哪打哪),1=触摸板拖动(测试页可切) */
    public static volatile int POINTER_SRC = 0;

    /** (遗留旋钮)倾斜解无积分源,预测无作用;字段保留兼容测试页按钮 */
    public static volatile int PREDICT_MS = 0;

    private static volatile int sBattery = -1;   // 电量%(帧[17];-1=未知)

    /** 手柄电量%(帧[17] 实时;-1=未知/未连接) */
    public static int getBattery() { return sBattery; }

    /* 原始传感器诊断快照(体轴, post AXIS_PRESET; 供测试页自检) */
    private static final float[] sGyroDps = new float[3];   // [8..13] 原始计数(实测行为=磁力计, 非角速度)
    private static final float[] sBiasDps = new float[3];   // (遗留)自动零偏 dps
    private static final float[] sAccelG = new float[3];    // 加计 g

    /** 诊断快照: gyroDps3(未扣零偏)/biasDps3(自动零偏)/accelG3(比力) */
    public static void getImuSnapshot(float[] gyroDps3, float[] biasDps3, float[] accelG3) {
        System.arraycopy(sGyroDps, 0, gyroDps3, 0, 3);
        System.arraycopy(sBiasDps, 0, biasDps3, 0, 3);
        System.arraycopy(sAccelG, 0, accelG3, 0, 3);
    }

    private static volatile VrController sInst;

    /** 多监听:眼镜待机页/播放页/手机测试页并存;复制时遍历,注册去重 */
    private static final CopyOnWriteArrayList<Listener> sListeners =
            new CopyOnWriteArrayList<Listener>();

    private final Context mApp;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    /* 倾斜姿态解(加计绝对, 无积分零漂): FFB4 无陀螺源, [8..13] 实为磁力计(受扰不可靠) */
    private static final float TILT_ALPHA = 0.25f;   // 加计低通系数
    private volatile float mTiltPitch, mTiltRoll;    // 绝对倾斜(度, 平滑后); DEV-T1(B4/N1): binder 线程写(onFrame)/主线程读(getTilt)
    private volatile float mPitch0, mRoll0;          // 回正参考(=躯干方向, 躯干跟随会缓移); DEV-T1(B4/N1) 同上
    private boolean mTiltInit;
    private float mTiltPitchPrev, mTiltRollPrev;     // 帧间差 → 角速度

    /* 磁偏航(倾斜补偿罗盘): [8..13]=磁力计, yaw=atan2(m·east, m·north) */
    public static volatile int MAG_INV_X = 0;   // 磁轴取反(方向不符时逐轴切换)
    public static volatile int MAG_INV_Y = 0;
    public static volatile int MAG_INV_Z = 0;
    private volatile float mYawAbs;       // 绝对磁航向(度, 平滑后); DEV-T1(B4/N1): binder 写/主线程读(getTilt)
    private volatile float mYaw0;         // 回正参考; DEV-T1(B4/N1) 同上
    private boolean mYawInit;

    /* ---- 躯干跟随软回正(docs/09 §3.2-① 官方参数移植, 倾斜空间适配) ----
     *  静止(角速度<死区): 参考以时间常数 τ 指数靠拢当前倾斜 → 指针缓慢漂回画面中心;
     *  慢速重瞄准(死区..150°/s): 参考以官方权重 clamp((ω−0.2)/45,0,0.1) 限速跟随;
     *  快甩(>150°/s): 不跟随(甩腕不带动肩)。仅 POINTER_SRC=0(指向模式)生效。 */
    public static volatile boolean TORSO_FOLLOW = true;
    public static volatile float TORSO_DEADZONE_DPS = 11.5f;  // 官方死区 0.2 rad/s ≈ 11.5°/s
    public static volatile float TORSO_STILL_TAU = 2.5f;      // 静止回中时间常数(秒)
    public static volatile float TORSO_DIV = 45f;             // 官方权重斜率
    public static volatile float TORSO_WMAX = 0.1f;           // 官方权重上限
    public static volatile float TORSO_MOVE_RATE = 15f;       // 慢速重瞄准时参考跟随限速(°/s)
    public static volatile float TORSO_FAST_DPS = 150f;       // 快甩阈值(不跟随)
    private BluetoothAdapter mAdapter;
    private BluetoothLeScanner mScanner;
    private BluetoothGatt mGatt;
    private volatile boolean mStarted;    // start() 后为 true,stop() 后为 false
    private volatile boolean mConnected;  // GATT 已连 + ffb4 CCCD 已写
    private boolean mConnecting;          // 已发起 connectGatt(防重复连接)
    private int mPrevKeys = -1;           // -1=尚未收到首帧(不做沿检测)
    private long mPrevTs;                 // u32 10µs tick
    private final float[] mQuat = new float[4];
    private int mPrevTouchX = -1, mPrevTouchY = -1;   // 触点沿/节流状态
    private boolean mPrevTouchOn = false;
    private long mLastTouchSent;

    /* 启动静态零偏自动扣除:连接后前 ~1.5s 采样陀螺均值作为零偏,之后扣除 */
    private static final int BIAS_FRAMES = 150;
    private static final float BIAS_MOVE_LSB = 120f;   // 原始计数总幅度超此=被移动,重启采样
    private float mBiasGx, mBiasGy, mBiasGz;
    private float mBiasSx, mBiasSy, mBiasSz;
    private int mBiasN;
    private boolean mBiasDone;

    /** 断线自动重连:2s 后重启扫描 */
    private final Runnable mRescan = new Runnable() {
        @Override public void run() { if (mStarted) startScan("断线重连扫描…"); }
    };
    /** 扫描 30s 兜底超时:省电 + 规避系统应用扫描限流 */
    private final Runnable mScanTimeout = new Runnable() {
        @Override public void run() {
            if (mStarted && !mConnected && mScanner != null) {
                stopScanQuiet();
                state("未发现手柄(唤醒手柄后重试)");
            }
        }
    };
    /** DEV-V1UX(P1-11): 10 分钟未连接自动停扫待命(DES-01 §6.1 可选项落地)。
     *  复用 mScanTimeout 模式:每次扫描开始重排,连接成功/关闭即撤销。
     *  触发=完整 stop()(区别于 30s 超时只停扫描);唤醒手柄后手机点「手柄连接」即可恢复。 */
    private static final long IDLE_STOP_MS = 10 * 60 * 1000L;   // 10min
    private final Runnable mIdleStop = new Runnable() {
        @Override public void run() {
            if (mStarted && !mConnected) {
                mStarted = false;
                shutdown();
                state("10 分钟未发现手柄,已停止待命(点「手柄连接」重新开启)");
            }
        }
    };

    private VrController(Context app) {
        mApp = app;
        try {
            SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            float v = sp.getFloat("gyro_dps_per_lsb", -1f);
            if (v > 0.001f && v < 1f) GYRO_DPS_PER_LSB = v;
        } catch (Exception ignored) { }
        BluetoothManager bm = (BluetoothManager) app.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm != null) mAdapter = bm.getAdapter();
        if (mAdapter != null) mScanner = mAdapter.getBluetoothLeScanner();
    }

    /* ---------------- 公共 API(静态) ---------------- */

    public static void start(Context c, Listener l) {
        VrController i = sInst;
        if (i == null) { i = new VrController(c.getApplicationContext()); sInst = i; }
        addListener(l);
        i.mStarted = true;
        i.begin();
    }

    /** 注册监听(去重;不改变连接运行状态) */
    public static void addListener(Listener l) {
        if (l != null) sListeners.addIfAbsent(l);
    }

    /** 注销监听(不影响连接;手机页退出时用,勿调 stop) */
    public static void removeListener(Listener l) {
        if (l != null) sListeners.remove(l);
    }

    public static void stop() {
        VrController i = sInst;
        if (i == null) return;
        i.mStarted = false;
        i.shutdown();
        i.state("手柄未启用");
    }

    public static boolean isConnected() {
        VrController i = sInst;
        return i != null && i.mConnected;
    }

    private static final String PREFS = "vrctrl";

    /** 指针回正:当前倾斜+磁航向定义为指针画面中心 */
    public static void recenter() {
        VrController i = sInst;
        if (i != null) {
            i.mPitch0 = i.mTiltPitch;
            i.mRoll0 = i.mTiltRoll;
            i.mYaw0 = i.mYawAbs;
        }
    }

    /** 姿态重置(轴向预设切换后调用;参考归零,下一帧重新平滑) */
    public static void resetAttitude() {
        VrController i = sInst;
        if (i != null) { i.mPitch0 = 0; i.mRoll0 = 0; i.mYaw0 = i.mYawAbs; }
    }

    /** 90° 校准向导回调:按实测 Δ 折算量程修正系数,立即生效并持久化 */
    public static void calibrateGyroScale(float factor) {
        if (!(factor > 0.2f) || factor > 5f) return;   // 荒谬系数拒收
        float v = GYRO_DPS_PER_LSB * factor;
        if (v < 0.004f) v = 0.004f;
        if (v > 0.4f) v = 0.4f;
        GYRO_DPS_PER_LSB = v;
        log("量程校准: ×" + factor + " → " + v + " dps/LSB");
        VrController i = sInst;
        if (i != null) {
            try {
                i.mApp.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit().putFloat("gyro_dps_per_lsb", v).apply();
            } catch (Exception ignored) { }
        }
    }

    /* ---------------- 生命周期 ---------------- */

    private void begin() {
        mMain.removeCallbacks(mRescan);
        mMain.removeCallbacks(mScanTimeout);
        if (mAdapter == null || !mAdapter.isEnabled()) {
            state("蓝牙未开启");
            return;
        }
        if (mApp.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN)
                != PackageManager.PERMISSION_GRANTED
                || mApp.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            state("缺蓝牙运行时权限(先到「手柄扫描」页授权)");
            return;
        }
        if (mConnected || mGatt != null) {
            state("手柄已连接");
            return;  // 已有连接(切换 Listener 场景),不动 GATT
        }
        startScan("扫描手柄中…");
    }


    private void startScan(String msg) {
        if (mScanner == null || !mStarted) return;
        mConnecting = false;
        try {
            mScanner.startScan(mScanCb);
            state(msg);
            mMain.removeCallbacks(mScanTimeout);
            mMain.postDelayed(mScanTimeout, 30_000);
            mMain.removeCallbacks(mIdleStop);   // P1-11: 每次扫描开始重排 10min 停扫
            mMain.postDelayed(mIdleStop, IDLE_STOP_MS);
            log("扫描开始");
        } catch (Exception e) {
            state("扫描失败: " + e);
        }
    }

    private void stopScanQuiet() {
        try { mScanner.stopScan(mScanCb); } catch (Exception ignored) { }
    }

    private void shutdown() {
        mMain.removeCallbacks(mRescan);
        mMain.removeCallbacks(mScanTimeout);
        mMain.removeCallbacks(mIdleStop);   // P1-11
        if (mScanner != null) stopScanQuiet();
        if (mGatt != null) {
            try { mGatt.disconnect(); } catch (Exception ignored) { }
            try { mGatt.close(); } catch (Exception ignored) { }
            mGatt = null;
        }
        mConnecting = false;
        mConnected = false;
        mPrevKeys = -1;
        mPrevTs = 0;
        resetTouch();
        resetBias();
    }

    private void resetTouch() {
        mPrevTouchX = -1; mPrevTouchY = -1;
        mPrevTouchOn = false;
        mLastTouchSent = 0;
        mYawInit = false;   // 重连后磁航向重新初始化
    }

    private void resetBias() {
        mBiasGx = 0; mBiasGy = 0; mBiasGz = 0;
        mBiasSx = 0; mBiasSy = 0; mBiasSz = 0;
        mBiasN = 0;
        mBiasDone = false;
    }


    /* ---------------- 回调 ---------------- */

    private final ScanCallback mScanCb = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult r) {
            try {
                if (!mStarted || mConnecting || mConnected) return;
                BluetoothDevice d = r.getDevice();
                String name = d.getName();  // 需 BLUETOOTH_CONNECT,begin() 已把关
                if (name == null) name = "";
                String low = name.toLowerCase();
                boolean hit = low.contains("cf20") || low.contains("controller")
                        || low.contains("huawei") || name.contains("华为");
                if (!hit) return;
                mConnecting = true;
                stopScanQuiet();
                mMain.removeCallbacks(mScanTimeout);
                state("发现手柄 " + name + ",连接中…");
                log("发现目标: " + name + " " + d.getAddress());
                mGatt = d.connectGatt(mApp, false, mGattCb);
            } catch (Exception e) {
                mConnecting = false;
                state("连接发起失败: " + e);
            }
        }
        @Override public void onScanFailed(int e) {
            state("扫描失败: code=" + e);
        }
    };

    private final BluetoothGattCallback mGattCb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int st, int nw) {
            log("连接状态: " + st + " → " + nw);
            if (nw == BluetoothProfile.STATE_CONNECTED) {
                state("GATT 已连,发现服务…");
                try { g.discoverServices(); } catch (Exception e) { log("discoverServices: " + e); }
            } else if (nw == BluetoothProfile.STATE_DISCONNECTED) {
                boolean was = mConnected;
                mConnected = false;
                mConnecting = false;
                try { g.close(); } catch (Exception ignored) { }
                if (mGatt == g) mGatt = null;
                mPrevKeys = -1;
                mPrevTs = 0;
                if (mStarted) {
                    state(was ? "手柄已断开,自动重连…" : "连接断开(st=" + st + "),重试中…");
                    mMain.removeCallbacks(mRescan);
                    mMain.postDelayed(mRescan, 2_000);
                } else {
                    state("手柄已断开");
                }
            }
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int st) {
            if (st != 0) { state("服务发现失败 st=" + st); return; }
            BluetoothGattService svc = g.getService(UUID_SVC);
            if (svc == null) { state("未发现华为私有服务"); return; }
            BluetoothGattCharacteristic ch = svc.getCharacteristic(UUID_FFB4);
            if (ch == null) { state("未发现 ffb4 特征"); return; }
            try {
                g.setCharacteristicNotification(ch, true);
                BluetoothGattDescriptor ccc = ch.getDescriptor(UUID_CCCD);
                if (ccc == null) { state("ffb4 无 CCCD"); return; }
                ccc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                if (!g.writeDescriptor(ccc)) state("CCCD 写入发起失败");
            } catch (Exception e) {
                state("订阅失败: " + e);
            }
        }

        @Override public void onDescriptorWrite(BluetoothGatt g,
                BluetoothGattDescriptor d, int st) {
            if (UUID_FFB4.equals(d.getCharacteristic().getUuid())) {
                if (st != 0) { state("CCCD 写失败 st=" + st); return; }
                mConnected = true;
                mPrevKeys = -1;
                mPrevTs = 0;
                resetTouch();
                resetBias();
                mMain.removeCallbacks(mIdleStop);   // P1-11: 已连接,撤销停扫
                state("手柄已连接 ✓");
                log("ffb4 订阅成功,数据流开始");
                return;
            }
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g,
                BluetoothGattCharacteristic c, byte[] value) {
            // targetSdk=33:框架只回调新签名重载,旧重载不会触发
            if (value == null) return;
            if (UUID_FFB4.equals(c.getUuid())) onFrame(value);
        }
    };

    /* ---------------- 帧解析(100Hz,Binder 线程) ---------------- */

    /** 原始帧日志开关(已定案: [15]=触点X [16]=触点Y, 默认关) */
    public static volatile boolean LOG_RAW = false;   // C1(VER-02 R4): 生产默认关; 姿态抓包经 cmd rawon 临时开
    /** 标定日志开关(90° 翻转/快甩参数标定用, 平时关) */
    public static volatile boolean CAL_LOG = false;
    private static int mRawSeq = 0;

    /* FIX-01④: BLE 帧到达计数(onFrame 入口自增, binder 线程写/任意线程读;
     * 与 GlassService.mPoseN 对读可定位「BLE 收到帧但姿态链路断」的断点。只增计数,只读出口) */
    private static volatile long sRawFrames;

    /** 已收原始帧总数(诊断只读;deskdiag/待机页状态区用) */
    public static long statRawFrames() { return sRawFrames; }

    private void onFrame(byte[] b) {
        sRawFrames++;   // FIX-01④: 帧到达计数(含短帧,进 binder 即计)
        if (LOG_RAW && b != null && b.length >= 16 && (mRawSeq++ % 2 == 0)) {
            StringBuilder sb = new StringBuilder(80);
            for (int i = 0; i < b.length; i++) sb.append(String.format("%02x", b[i])).append(' ');
            android.util.Log.i("FFB4raw", "b1=" + (b[1] & 0xff) + " x14=" + (b[14] & 0xff)
                    + " y15=" + (b[15] & 0xff) + " | " + sb);
        }
        if (b.length < 14) return;
        int keys = b[0] & 0xFF;

        // 触摸板触点: [15]=X [16]=Y(0..255;终审定标, 抬手后保持约 0.2s 清零)
        if (b.length >= 17) {
            int tx = b[15] & 0xFF;   // X(左右滑扫掠实测)
            int ty = b[16] & 0xFF;   // Y(上下滑扫掠实测)
            // 轻触判定 = 坐标流(0,0=无触摸);bit1=按压(点击), 走 onButton 沿
            boolean tc = (tx != 0 || ty != 0);
            boolean contactChanged = tc != mPrevTouchOn;
            boolean moved = Math.abs(tx - mPrevTouchX) >= 2
                    || Math.abs(ty - mPrevTouchY) >= 2;
            mPrevTouchX = tx;
            mPrevTouchY = ty;
            mPrevTouchOn = tc;
            if (contactChanged || moved) {
                long nowMs = android.os.SystemClock.uptimeMillis();
                if (contactChanged || nowMs - mLastTouchSent >= 25) {   // ~40Hz;沿必发
                    mLastTouchSent = nowMs;
                    notifyTouch(tx, ty, tc);
                }
            }
        }

        // 电量%:帧[17],变化才记
        if (b.length >= 18) {
            int pct = b[17] & 0xFF;
            if (pct != sBattery) {
                sBattery = pct;
                log("电量: " + pct + "%");
            }
        }

        // 按键上升/下降沿(bit0=扳机/1=触摸板按压/2音量-/3音量+/4Home/5返回)
        if (mPrevKeys >= 0 && keys != mPrevKeys) {
            int diff = keys ^ mPrevKeys;
            for (int bit = 0; bit <= 5; bit++) {
                if ((diff & (1 << bit)) != 0) {
                    notifyButton(bit, (keys & (1 << bit)) != 0);
                }
            }
        }
        mPrevKeys = keys;

        // accel(g)+ gyro(rad/s)
        float ax = le16(b, 2) / ACCEL_LSB_PER_G;
        float ay = le16(b, 4) / ACCEL_LSB_PER_G;
        float az = le16(b, 6) / ACCEL_LSB_PER_G;
        float k = GYRO_DPS_PER_LSB * (float) Math.PI / 180f;
        float gx = le16(b, 8) * k;
        float gy = le16(b, 10) * k;
        float gz = le16(b, 12) * k;
        if (CAL_LOG) {
            int tsRaw = ((b[18] & 0xFF) << 8) | (b[19] & 0xFF);
            android.util.Log.i("CalLog", "ts=" + tsRaw
                    + " g=" + gx + "," + gy + "," + gz
                    + " a=" + ax + "," + ay + "," + az);
        }

        // 轴向贴片预设(传感器轴→体轴 x右/y上/z后;全部为 det=+1 的 Proper Rotation)
        switch (AXIS_PRESET) {
            case 1: { float nx = gy,  ny = gx,  nz = -gz; gx = nx; gy = ny; gz = nz;
                      float mx = ay,  my = ax,  mz = -az; ax = mx; ay = my; az = mz; break; }
            case 2: { float nx = gx,  ny = gz,  nz = -gy; gx = nx; gy = ny; gz = nz;
                      float mx = ax,  my = az,  mz = -ay; ax = mx; ay = my; az = mz; break; }
            case 3: { float nx = gz,  ny = gy,  nz = -gx; gx = nx; gy = ny; gz = nz;
                      float mx = az,  my = ay,  mz = -ax; ax = mx; ay = my; az = mz; break; }
            case 4: { gx = -gx; gy = gy;  gz = -gz;  ax = -ax; ay = ay;  az = -az; break; }
            case 5: { float nx = -gy, ny = -gx, nz = -gz; gx = nx; gy = ny; gz = nz;
                      float mx = -ay, my = -ax, mz = -az; ax = mx; ay = my; az = mz; break; }
            default: break;
        }

        // 诊断快照([8..13] 原始计数; 实测=磁力计而非陀螺, 详见 docs)
        sGyroDps[0] = gx * RAD2DEG;
        sGyroDps[1] = gy * RAD2DEG;
        sGyroDps[2] = gz * RAD2DEG;
        sAccelG[0] = ax;
        sAccelG[1] = ay;
        sAccelG[2] = az;
        if (mBiasDone) {
            sBiasDps[0] = mBiasGx * RAD2DEG;
            sBiasDps[1] = mBiasGy * RAD2DEG;
            sBiasDps[2] = mBiasGz * RAD2DEG;
        }

        // 启动静态零偏采样:原始计数幅度小=静止;采满 150 帧(~1.5s)得均值零偏
        if (!mBiasDone) {
            float rx = le16(b, 8), ry = le16(b, 10), rz = le16(b, 12);
            if (Math.abs(rx) + Math.abs(ry) + Math.abs(rz) > BIAS_MOVE_LSB) {
                mBiasN = 0; mBiasSx = 0; mBiasSy = 0; mBiasSz = 0;   // 被移动,重新采样
            } else {
                mBiasSx += gx; mBiasSy += gy; mBiasSz += gz;
                mBiasN++;
            }
            if (mBiasN >= BIAS_FRAMES) {
                mBiasGx = mBiasSx / mBiasN;
                mBiasGy = mBiasSy / mBiasN;
                mBiasGz = mBiasSz / mBiasN;
                mBiasDone = true;
                log("静态零偏自动扣除: (" + mBiasGx + "," + mBiasGy + "," + mBiasGz + ") rad/s");
            }
        }
        gx -= mBiasGx; gy -= mBiasGy; gz -= mBiasGz;

        // dt 用系统时钟毫秒(帧内 [16..19] 已确证非时间戳: 触X/电量/帧计数)
        long nowMs = android.os.SystemClock.uptimeMillis();
        // 倾斜姿态解(加计绝对, 无积分): roll=atan2(ax,-ay) 右倾+, pitch=atan2(-az,hypot) 抬头+
        float an = (float) Math.sqrt(ax * ax + ay * ay + az * az);
        if (an > 0.2f) {
            float axn = ax / an, ayn = ay / an, azn = az / an;
            float roll = (float) Math.toDegrees(Math.atan2(axn, -ayn));
            float pitch = (float) Math.toDegrees(-Math.atan2(azn,
                    (float) Math.sqrt(axn * axn + ayn * ayn)));
            if (!mTiltInit) {
                mTiltPitch = pitch;
                mTiltRoll = roll;
                mPitch0 = pitch;
                mRoll0 = roll;
                mTiltPitchPrev = pitch;
                mTiltRollPrev = roll;
                mTiltInit = true;
            } else {
                mTiltPitch += TILT_ALPHA * (pitch - mTiltPitch);
                mTiltRoll += TILT_ALPHA * (roll - mTiltRoll);
            }
            // 磁偏航: up=normalize(accel), fwd=(0,0,-1); east=up×fwd, north=east×up
            float ex = -ayn, ey = axn;                    // up × (0,0,-1) = (-uy, ux, 0)
            float en = (float) Math.sqrt(ex * ex + ey * ey);
            if (en > 0.05f) {
                ex /= en; ey /= en;
                float nx = ey * azn, ny = -ex * azn, nz = ex * ayn - ey * axn;   // east×up
                float mx = le16(b, 8) * (MAG_INV_X != 0 ? -1f : 1f);
                float my = le16(b, 10) * (MAG_INV_Y != 0 ? -1f : 1f);
                float mz = le16(b, 12) * (MAG_INV_Z != 0 ? -1f : 1f);
                float mh = mx * ex + my * ey;             // 磁水平 east 分量
                float mn = mx * nx + my * ny + mz * nz;   // 磁水平 north 分量
                float yaw = (float) Math.toDegrees(Math.atan2(mh, mn));
                if (!mYawInit) {
                    mYawAbs = yaw;
                    mYaw0 = yaw;
                    mYawInit = true;
                } else {
                    float d = yaw - mYawAbs;              // 回绕感知低通
                    if (d > 180f) d -= 360f;
                    if (d < -180f) d += 360f;
                    mYawAbs += 0.25f * d;
                }
            }
        }
        torsoFollow(nowMs);
        if (mPrevTs == 0) {
            // 首帧:确立回正参考
            mPrevTs = nowMs;
            notifyPose(new float[]{0, 0, 0, 1});
            return;
        }
        float dtMs = nowMs - mPrevTs;
        mPrevTs = nowMs;
        if (dtMs < 8f) return;   // <8ms 无新信息(触摸沿等已即时回调)

        notifyPose(new float[]{0, 0, 0, 1});   // 姿态经 getTilt 静态快照传递
    }

    /** 躯干跟随软回正: 参考角按角速度分档缓移(仅指向模式; 触摸拖动不受影响) */
    private void torsoFollow(long nowMs) {
        if (!TORSO_FOLLOW || !mTiltInit || POINTER_SRC != 0) return;
        float dtS = (nowMs - mPrevTs) * 1e-3f;
        if (dtS <= 0.001f || dtS > 0.5f) return;
        float dP = mTiltPitch - mTiltPitchPrev;
        float dR = mTiltRoll - mTiltRollPrev;
        float wDps = (float) (Math.sqrt(dP * dP + dR * dR) / dtS);   // 角速度 °/s
        mTiltPitchPrev = mTiltPitch;
        mTiltRollPrev = mTiltRoll;
        if (wDps >= TORSO_FAST_DPS) return;                          // 快甩: 不跟随
        if (wDps < TORSO_DEADZONE_DPS) {
            // 静止(官方死区内): 参考指数靠拢当前倾斜 → 指针缓慢漂回中心
            float k = 1f - (float) Math.exp(-dtS / Math.max(0.3f, TORSO_STILL_TAU));
            mPitch0 += (mTiltPitch - mPitch0) * k;
            mRoll0 += (mTiltRoll - mRoll0) * k;
        } else {
            // 慢速重瞄准: 官方权重 clamp((ω−0.2)/45, 0, 0.1), 参考限速跟随
            float wRad = wDps * 0.0174533f;
            float w = Math.min(TORSO_WMAX, Math.max(0f, (wRad - 0.2f) / TORSO_DIV));
            float dPx = mTiltPitch - mPitch0, dRx = mTiltRoll - mRoll0;
            float dist = (float) Math.sqrt(dPx * dPx + dRx * dRx);
            if (dist > 0.5f) {
                float step = Math.min(w * dist, TORSO_MOVE_RATE * dtS);
                mPitch0 += dPx / dist * step;
                mRoll0 += dRx / dist * step;
            }
        }
    }

    /** 姿态快照: out3 = {pitch(抬头+), roll(右倾+), yaw(磁航向)} 相对回正, 单位度 */
    public static void getTilt(float[] out3) {
        VrController i = sInst;
        if (i != null) {
            out3[0] = i.mTiltPitch - i.mPitch0;
            out3[1] = i.mTiltRoll - i.mRoll0;
            float dy = i.mYawAbs - i.mYaw0;
            if (dy > 180f) dy -= 360f;
            if (dy < -180f) dy += 360f;
            out3[2] = dy;
        } else {
            out3[0] = 0;
            out3[1] = 0;
            out3[2] = 0;
        }
    }

    private static short le16(byte[] b, int off) {
        return (short) ((b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8));
    }

    /* ---------------- 主线程分发(遍历全部监听者,单个异常不互相影响) ---------------- */

    private void state(final String s) {
        log(s);
        mMain.post(new Runnable() {
            @Override public void run() {
                for (Listener l : sListeners) {
                    try { l.onState(s); } catch (Throwable ignored) { }
                }
            }
        });
    }

    private void notifyButton(final int bit, final boolean down) {
        mMain.post(new Runnable() {
            @Override public void run() {
                for (Listener l : sListeners) {
                    try { l.onButton(bit, down); } catch (Throwable ignored) { }
                }
            }
        });
    }

    private void notifyPose(final float[] q) {
        mMain.post(new Runnable() {
            @Override public void run() {
                for (Listener l : sListeners) {
                    try { l.onPose(q); } catch (Throwable ignored) { }
                }
            }
        });
    }

    private void notifyTouch(final int x, final int y, final boolean contact) {
        mMain.post(new Runnable() {
            @Override public void run() {
                for (Listener l : sListeners) {
                    try { l.onTouch(x, y, contact); } catch (Throwable ignored) { }
                }
            }
        });
    }

    private static void log(String s) {
        android.util.Log.i(TAG, s);
    }
}
