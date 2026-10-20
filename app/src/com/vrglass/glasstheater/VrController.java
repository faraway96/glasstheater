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
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;

import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * V3: 华为 VR 手柄(3DoF)接入。BLE 名/MAC 过滤 → GATT 直连(免配对)→ 订阅 ffb4a651
 * → 20 字节帧 @100Hz(2026-10 活体滑动实验全解):
 *   [0]=按键掩码 0xc0|bit0扳机 bit1触摸接触 bit2音量− bit3音量+ bit4Home bit5返回
 *   [1]=帧序号(磁力计辅助轴)  [2..7]=accel xyz int16 LE(1g≈32650)
 *   [8..13]=mag xyz int16 LE(三轴磁力计, 直出未标定; docs/优化清单 §0 定案)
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

    /** gyro 原始值→rad/s(名字遗留: [8..13] 定案=磁力计, 此系数现仅作计数→诊断快照换算):
     *  量程未活体钉死,按同系列 ±2000dps 满量程 int16 取 2000/32768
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

    /** P10: 原始 20B 帧旁路。
     *
     * 为什么需要它: 遥控器的 accel+mag 姿态融合放在 runtime 的 C 侧做——Monado 的
     * m_imu_3dof 是陀螺优先结构(遥控器无陀螺), m_imu_pre_filter 连磁力计分支都没有,
     * 而 Android 官方的 GEOMAGNETIC_ROTATION_VECTOR 不在 AOSP 里(在厂商 HAL 里)。
     * C 侧需要的是 accel/mag 的原始 int16 计数, 不是上面 Listener 已解析好的欧拉角,
     * 所以这里给一条只做"搬运"的旁路: 不解析、不改动主链路任何行为。
     *
     * 回调在 Binder 线程, 实现方必须零分配、快速返回。 */
    public interface RawListener {
        /** @param frame 原始帧(只读; 调用方不得保留引用) @param len 有效长度 */
        void onRawFrame(byte[] frame, int len);
    }

    /** P10: 注册/替换原始帧旁路(null = 注销)。 */
    public static void setRawListener(RawListener l) {
        sRawListener = l;
    }

    private static volatile RawListener sRawListener;

    /** 指针来源:0=3DoF 指向投影(默认,指哪打哪),1=触摸板拖动(测试页可切),2=手机陀螺仪(C2)。
     *  ARCH-1②(VER-02 §2.2 方案2 / DES-05 §7.1): 字段私有化,写点唯一=setPointerSrc——
     *  切源副作用(启停 PhoneGazeSource)经 SrcListener 单监听回调宿主,VrController 不反依赖上层;
     *  新增源(V3 预留 3)不再扩散写点。读一律 getPointerSrc()。 */
    private static volatile int mPointerSrc = 0;

    /** 控制源切换宿主回调(单监听):GlassService 注册,启停手机陀螺仪源 */
    public interface SrcListener { void onPointerSrcChanged(int src); }

    private static volatile SrcListener sSrcListener;

    /** 注册切源宿主回调(单监听,后注册覆盖;null=注销) */
    public static void setSrcListener(SrcListener l) { sSrcListener = l; }

    /** 控制源只读出口(帧解析/GL/投影/诊断路径) */
    public static int getPointerSrc() { return mPointerSrc; }

    /** 控制源唯一写入口(0..3,越界拒收)。与旧值同值时不发回调(宿主 syncPhoneGaze 幂等,
     *  跳过=可观察行为零差异)。写后落盘留痕见 ConfigStore(V3 接入)。 */
    public static void setPointerSrc(int src) { setPointerSrc(src, true); }

    /** 诊断页静默变体(不回调宿主):手机端 ControllerTestActivity 历史上切源不触发手机源
     *  启停(无 syncPhoneGaze 调用,VER-02 §2.2 L3 实测 3 处副作用散布之外的例外),
     *  行为保持=保留该差异;写点仍唯一收口在本类。 */
    public static void setPointerSrcQuiet(int src) { setPointerSrc(src, false); }

    private static void setPointerSrc(int src, boolean notify) {
        if (src < 0 || src > 3) return;
        int old = mPointerSrc;
        mPointerSrc = src;
        if (src == old) return;
        ConfigStore.journalPointerSrc(src);   // ARCH-1③: 落盘留痕(只写不回读,重启归零语义不变)
        if (notify) {
            SrcListener l = sSrcListener;
            if (l != null) {
                try { l.onPointerSrcChanged(src); } catch (Throwable ignored) { }
            }
        }
    }

    /* (ARCH-1③ 死旋钮清理)PREDICT_MS 已删:倾斜解无积分源,预测无作用且全仓无算法
     *  消费者(仅测试页自写自显,grep 实证);测试页按钮保留本地状态回显,行为不变。 */

    private static volatile int sBattery = -1;   // 电量%(帧[17];-1=未知)

    /** 手柄电量%(帧[17] 实时;-1=未知/未连接) */
    public static int getBattery() { return sBattery; }

    /* 原始传感器诊断快照(体轴, post AXIS_PRESET; 供测试页自检)。
     * 包私有(DEV-T2): Ffb4FrameParser 同包直写, 免拷贝零行为变化。 */
    static final float[] sGyroDps = new float[3];           // [8..13] 计数×量程(名字遗留, 语义=磁力计原始计数换算, 非角速度)
    /** (DEV-HANDLE-1 T3 已退役)原「自动零偏」诊断通道: [8..13] 实为磁力计, 零偏语义不成立
     *  (优化清单 §1.1), 写点已删, 恒为零。为不动 getImuSnapshot 3 参签名/ControllerTestActivity
     *  与 mB3 显示位而保留壳(名字遗留), 后续批次可整删。 */
    static final float[] sBiasDps = new float[3];           // 恒零(退役, 无写点)
    static final float[] sAccelG = new float[3];            // 加计 g

    /** 诊断快照: gyroDps3([8..13] 原始计数×量程, 实为磁力计)/biasDps3(恒零退役通道)/accelG3(比力) */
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
    /* DEV-T2: 倾斜/磁偏航可变解析态已收进 Ffb4FrameParser.ParserState(mPs),
     * 读取路径 getTilt/recenter/resetAttitude 不变, binder 写/主线程读的 volatile 语义原样保留。 */
    final Ffb4FrameParser.ParserState mPs = new Ffb4FrameParser.ParserState();
    final Ffb4FrameParser.Out mOut = new Ffb4FrameParser.Out();   // 单帧解析输出(复用, 零逐帧分配)
    private final float[] mTilt3 = new float[3];   // DEV-POINT: getTilt 快照暂存(仅 binder 线程 onFrame 用, 无竞争)

    /* 磁偏航(倾斜补偿罗盘): [8..13]=磁力计, yaw=atan2(m·east, m·north) */
    public static volatile int MAG_INV_X = 0;   // 磁轴取反(方向不符时逐轴切换)
    public static volatile int MAG_INV_Y = 0;
    public static volatile int MAG_INV_Z = 0;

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
    private final float[] mQuat = new float[4];   // (保留占位: 原帧路径缓冲, 不参与解析)

    /* DEV-T2: 触摸追踪/按键沿等可变解析态见 ParserState(mPs), 此处不再重复持有。
     * (DEV-HANDLE-1 T3: 原「启动零偏」解析态已退役, 见 Ffb4FrameParser T3 注。) */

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
            /* ARCH-1③(§7.6): 校准系数(唯一既有持久化项)迁 ConfigStore——旧 vrctrl 键
             * 回退搬迁+双写,历史校准值无缝延续;顺带暖启动配置层(TORSO 参数组/
             * CONTENT_SCALE 读回,缺省=代码默认逐位一致;留痕上下文捕获)。 */
            float v = ConfigStore.getGyroScale(app);
            if (v > 0.001f && v < 1f) GYRO_DPS_PER_LSB = v;
        } catch (Exception ignored) { }
        try { ConfigStore.warmup(app); } catch (Throwable ignored) { }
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

    /* (ARCH-1③)旧 vrctrl SP 文件退役: 读取/写入均经 ConfigStore(旧键回退搬迁+双写) */

    /** 指针回正:当前倾斜+磁航向定义为指针画面中心 */
    public static void recenter() {
        VrController i = sInst;
        if (i != null) {
            i.mPs.mPitch0 = i.mPs.mTiltPitch;
            i.mPs.mRoll0 = i.mPs.mTiltRoll;
            i.mPs.mYaw0 = i.mPs.mYawAbs;
        }
    }

    /** 姿态重置(轴向预设切换后调用;参考归零,下一帧重新平滑) */
    public static void resetAttitude() {
        VrController i = sInst;
        if (i != null) { i.mPs.mPitch0 = 0; i.mPs.mRoll0 = 0; i.mPs.mYaw0 = i.mPs.mYawAbs; }
    }

    /** 90° 校准向导回调:按实测 Δ 折算量程修正系数,立即生效并持久化(ARCH-1③: 经 ConfigStore 双写) */
    public static void calibrateGyroScale(float factor) {
        if (!(factor > 0.2f) || factor > 5f) return;   // 荒谬系数拒收
        float v = GYRO_DPS_PER_LSB * factor;
        if (v < 0.004f) v = 0.004f;
        if (v > 0.4f) v = 0.4f;
        GYRO_DPS_PER_LSB = v;
        log("量程校准: ×" + factor + " → " + v + " dps/LSB");
        VrController i = sInst;
        if (i != null) {
            try { ConfigStore.putGyroScale(i.mApp, v); } catch (Exception ignored) { }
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
        mPs.mPrevKeys = -1;
        mPs.mPrevTs = 0;
        mPs.mPrevCnt = -1;   // DEV-HANDLE-1 T2: 帧计数基准一并重置(新会话首帧只立基准不出 dt)
        resetTouch();
        /* (DEV-HANDLE-1 T3 退役)原 resetBias() 调用点已删——[8..13]=磁力计, 无零偏可重置。 */
    }

    private void resetTouch() {
        mPs.mPrevTouchX = -1; mPs.mPrevTouchY = -1;
        mPs.mPrevTouchOn = false;
        mPs.mLastTouchSent = 0;
        mPs.mYawInit = false;   // 重连后磁航向重新初始化
    }

    /* (DEV-HANDLE-1 T3 退役)原 resetBias()(清 mBias* 七字段)已删: [8..13] 实为三轴磁力计
     *  (优化清单 §0/§1.1), 零偏语义不成立;ParserState 中 mBias* 字段已一并移除。 */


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
                mPs.mPrevKeys = -1;
                mPs.mPrevTs = 0;
                mPs.mPrevCnt = -1;   // DEV-HANDLE-1 T2: 帧计数基准一并重置(同 shutdown)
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
                mPs.mPrevKeys = -1;
                mPs.mPrevTs = 0;
                mPs.mPrevCnt = -1;   // DEV-HANDLE-1 T2: 帧计数基准一并重置(同 shutdown)
                resetTouch();
                /* (DEV-HANDLE-1 T3 退役)原 resetBias() 调用点已删——[8..13]=磁力计, 无零偏可重置。 */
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
        if (b == null || b.length < 14) return;
        /* P10: 原始帧旁路(只搬运, 不解析)。放在解析之前——C 侧的 accel+mag 融合
         * 需要原始 int16 计数, 与下面已解析的欧拉角是两条独立消费链。
         * 未注册旁路时 sRawListener 为 null, 零开销。 */
        RawListener rl = sRawListener;
        if (rl != null && b.length == 20) {
            rl.onRawFrame(b, b.length);
        }
        /* DEV-T2: 字节解析全部委托 Ffb4FrameParser.parse(逐行搬运, 零行为变化);
         * 本薄壳只剩三件事: 传输计数+原始帧日志(留在传输侧) / 时钟读取 / 按原可观察顺序分发。 */
        long nowMs = android.os.SystemClock.uptimeMillis();
        Ffb4FrameParser.parse(b, mPs, nowMs, mOut);

        // ---- 分发(时序对齐原 onFrame: touch → battery → 按键沿 → CalLog → pose) ----
        if (mOut.hasTouch) notifyTouch(mOut.touchX, mOut.touchY, mOut.touchContact);
        if (mOut.hasBattery && mOut.batteryPct != sBattery) {   // 电量%:变化才记
            sBattery = mOut.batteryPct;
            log("电量: " + mOut.batteryPct + "%");
        }
        if (mOut.keysChanged != 0) {
            for (int bit = 0; bit <= 5; bit++) {
                if ((mOut.keysChanged & (1 << bit)) != 0) {
                    notifyButton(bit, (mOut.keys & (1 << bit)) != 0);
                }
            }
        }
        if (mOut.calLog != null) android.util.Log.i("CalLog", mOut.calLog);
        /* (DEV-HANDLE-1 T3 退役)原「静态零偏自动扣除完成」日志分支(旧 :480-482,
         *  消费 out.biasJustDone)已随零偏家族一并删除, 分发时序其余项不动。 */
        if (mOut.poseReady) {
            /* DEV-POINT(3D): 真·手柄四元数(原恒 identity 推送 → 3D 桌面射线恒正前,
             * 3D 手柄指向从未实现, EXP-05 §A2.2 证伪点)。值源=getTilt 快照(accel 倾斜
             * roll/pitch + mag 航向 yaw, 相对回正, 与 2D 倾斜源同语义同 mPitch0/mYaw0
             * 回正链——回正瞬间 q=identity 射线回正前);构造=PointerProjector.tiltToQuat
             * 纯函数(GyroProjectTest G9 黄金钉)。2D 路径零变化(handlePose 仍走 getTilt
             * 线性投影);本推送只解锁 3D 射线 desk.Ray.dir = R(q)·(0,0,−1)。
             * A/B 回退: GlassService mVrListener 按 projtan/projlin 决定消费真 q 或旧恒等。 */
            getTilt(mTilt3);
            float[] q = new float[4];
            PointerProjector.tiltToQuat(mTilt3[0], mTilt3[1], mTilt3[2], q);
            notifyPose(q);
        }
    }

    /** 姿态快照: out3 = {pitch(抬头+), roll(右倾+), yaw(磁航向)} 相对回正, 单位度 */
    public static void getTilt(float[] out3) {
        VrController i = sInst;
        if (i != null) {
            out3[0] = i.mPs.mTiltPitch - i.mPs.mPitch0;
            out3[1] = i.mPs.mTiltRoll - i.mPs.mRoll0;
            float dy = i.mPs.mYawAbs - i.mPs.mYaw0;
            if (dy > 180f) dy -= 360f;
            if (dy < -180f) dy += 360f;
            out3[2] = dy;
        } else {
            out3[0] = 0;
            out3[1] = 0;
            out3[2] = 0;
        }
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
