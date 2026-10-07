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
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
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
    /* HID over GATT(1812):触摸板 x/y 走这里(二阶段)。Report Map 描述报告格式 */
    private static final UUID UUID_HID_SVC =
            UUID.fromString("00001812-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_REPORT_MAP =
            UUID.fromString("00002a4b-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_HID_INFO =
            UUID.fromString("00002a4a-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_PROTO_MODE =
            UUID.fromString("00002a4e-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_REPORT =
            UUID.fromString("00002a4d-0000-1000-8000-00805f9b34fb");

    /** gyro 原始值→rad/s:量程未活体钉死,按同系列 ±2000dps 满量程 int16 取 2000/32768
     *  (挥动 ±1300 ≈ 79dps,与抓包观感吻合);可经 90° 校准向导实测修正(SharedPreferences 持久化)。 */
    public static volatile float GYRO_DPS_PER_LSB = 2000f / 32768f;
    /** accel 原始值→g:抓包实测 1g≈32650 */
    public static final float ACCEL_LSB_PER_G = 32650f;
    /** 轴向贴片预设 0..5(传感器轴→体轴 x右/y上/z后 的重映射),测试页可循环切换实时生效 */
    public static volatile int AXIS_PRESET = 0;

    public interface Listener {
        void onButton(int bit, boolean down);  // bit: 0扳机/2/3/4/5
        void onPose(float[] quat);            // {x,y,z,w}
        void onState(String s);               // 连接状态文本
        void onTouch(int x, int y, boolean contact);  // 触摸板触点 0..255
    }

    /** 指针来源:0=3DoF 指向投影,1=触摸板拖动(触摸优先,抬手回落指向)。默认 1 */
    public static volatile int POINTER_SRC = 1;

    private static volatile int sBattery = -1;   // 电量%(帧[17];-1=未知)

    /** 手柄电量%(帧[17] 实时;-1=未知/未连接) */
    public static int getBattery() { return sBattery; }

    private static volatile VrController sInst;

    /** 多监听:眼镜待机页/播放页/手机测试页并存;复制时遍历,注册去重 */
    private static final CopyOnWriteArrayList<Listener> sListeners =
            new CopyOnWriteArrayList<Listener>();

    private final Context mApp;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final AttitudeSolver mSolver = new AttitudeSolver();
    private BluetoothAdapter mAdapter;
    private BluetoothLeScanner mScanner;
    private BluetoothGatt mGatt;
    private volatile boolean mStarted;    // start() 后为 true,stop() 后为 false
    private volatile boolean mConnected;  // GATT 已连 + ffb4 CCCD 已写
    private boolean mConnecting;          // 已发起 connectGatt(防重复连接)
    private int mPrevKeys = -1;           // -1=尚未收到首帧(不做沿检测)
    private long mPrevTs;                 // u32 10µs tick
    private final float[] mQuat = new float[4];
    /* HID 探测/订阅状态 */
    private final java.util.ArrayDeque<BluetoothGattCharacteristic> mHidNotifyQ =
            new java.util.ArrayDeque<BluetoothGattCharacteristic>();
    private long mLastHidLog;             // HID 报告日志节流(触摸会刷屏)
    private boolean mBondRequested;       // createBond 每次连接只发一次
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
                if (connectBonded()) return;   // 扫不到(配对后不广播)→ 直连兜底
                state("未发现手柄(唤醒手柄后重试)");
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
        try {   // 配对完成广播(触摸板 HID 需要加密链路)
            IntentFilter bf = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
            app.registerReceiver(mBondRc, bf);
        } catch (Exception ignored) { }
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

    /** 指针回正:当前手柄朝向定义为正前方(qRel 参考系重置) */
    public static void recenter() {
        VrController i = sInst;
        if (i != null) i.mSolver.recenter();
    }

    /** 姿态重置(轴向预设切换后调用;下一帧自动从重力重初始化并回正) */
    public static void resetAttitude() {
        VrController i = sInst;
        if (i != null) i.mSolver.reset();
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
        if (connectBonded()) return;   // 已系统配对:直连(配对后手柄常不广播)
        startScan("扫描手柄中…");
    }

    /** 本机手柄 MAC(docs 钉死);bonded 匹配优先按地址(名字可能取不到) */
    private static final String HANDLE_MAC = "E6:F6:E7:4C:4C:A4";

    /** 已系统配对的手柄直接连(强制 LE 传输)。autoConnect=true:bonded 重连栈会自动加密链路
     *  (direct 连接不加密,三星栈对明文链路的 HID 订阅抛 BLUETOOTH_PRIVILEGED) */
    private boolean connectBonded() {
        try {
            java.util.Set<BluetoothDevice> bonded = mAdapter.getBondedDevices();
            int nMatch = 0;
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    String n = d.getName();
                    String low = n == null ? "" : n.toLowerCase();
                    log("bonded: " + d.getAddress() + " name=" + n
                            + " state=" + d.getBondState());
                    boolean nameHit = low.contains("cf20") || low.contains("controller")
                            || low.contains("huawei") || (n != null && n.contains("华为"));
                    boolean macHit = HANDLE_MAC.equalsIgnoreCase(d.getAddress());
                    if (nameHit || macHit) {
                        nMatch++;
                        mConnecting = true;
                        state("已配对手柄 " + (n != null ? n : d.getAddress()) + ",直连中…");
                        log("直连已配对手柄 " + d.getAddress() + "(autoConnect 自动加密)");
                        mGatt = d.connectGatt(mApp, true, mGattCb, BluetoothDevice.TRANSPORT_LE);
                        mMain.removeCallbacks(mDirectWatchdog);
                        mMain.postDelayed(mDirectWatchdog, 40_000);
                        return true;
                    }
                }
            }
            log("bonded 直连: 集合=" + (bonded == null ? "null" : bonded.size()) + " 匹配=" + nMatch);
        } catch (Exception e) {
            log("直连异常: " + e);
        }
        return false;
    }

    /** autoConnect 直连没有超时:40s 未连上转扫描 */
    private final Runnable mDirectWatchdog = new Runnable() {
        @Override public void run() {
            if (mStarted && mConnecting && !mConnected) {
                mConnecting = false;
                state("直连超时,转扫描…");
                startScan("扫描手柄中…");
            }
        }
    };

    private void startScan(String msg) {
        if (mScanner == null || !mStarted) return;
        mConnecting = false;
        try {
            mScanner.startScan(mScanCb);
            state(msg);
            mMain.removeCallbacks(mScanTimeout);
            mMain.postDelayed(mScanTimeout, 30_000);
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
        mSolver.reset();
    }

    private void resetTouch() {
        mPrevTouchX = -1; mPrevTouchY = -1;
        mPrevTouchOn = false;
        mLastTouchSent = 0;
    }

    private void resetBias() {
        mBiasGx = 0; mBiasGy = 0; mBiasGz = 0;
        mBiasSx = 0; mBiasSy = 0; mBiasSz = 0;
        mBiasN = 0;
        mBiasDone = false;
    }

    /* ---------------- HID(1812) 二阶段:触摸板 x/y ---------------- */

    /** 枚举 HID 特征 → 串行订阅 Report 通知 → 读 Report Map(读取被拒则发起配对) */
    private void exploreHid(BluetoothGatt g) {
        try {
            BluetoothGattService svc = g.getService(UUID_HID_SVC);
            if (svc == null) { log("无 HID(1812) 服务"); return; }
            for (BluetoothGattCharacteristic c : svc.getCharacteristics()) {
                StringBuilder ds = new StringBuilder();
                for (BluetoothGattDescriptor d : c.getDescriptors()) {
                    ds.append(UUID_CCCD.equals(d.getUuid()) ? " CCCD"
                            : " d:" + shortUuid(d.getUuid()));
                }
                log("HID CHR " + shortUuid(c.getUuid()) + " prop=" + c.getProperties() + ds);
            }
            mHidNotifyQ.clear();
            for (BluetoothGattCharacteristic c : svc.getCharacteristics()) {
                if ((c.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                        && c.getDescriptor(UUID_CCCD) != null) {
                    mHidNotifyQ.addLast(c);
                }
            }
            enableNextHidNotify(g);
            readHidChar(g, svc, UUID_REPORT_MAP);
            readHidChar(g, svc, UUID_HID_INFO);
        } catch (SecurityException se) {
            log("HID 访问被系统拒绝: " + se.getMessage());
            requestBondOnce();
        } catch (Exception e) {
            log("HID 探测异常: " + e);
        }
    }

    private void readHidChar(BluetoothGatt g, BluetoothGattService svc, UUID uuid) {
        try {
            BluetoothGattCharacteristic c = svc.getCharacteristic(uuid);
            if (c != null && (c.getProperties()
                    & BluetoothGattCharacteristic.PROPERTY_READ) != 0) {
                g.readCharacteristic(c);
            }
        } catch (SecurityException se) {
            log("读 " + shortUuid(uuid) + " 被拒(需加密链路)");
            requestBondOnce();
        } catch (Exception e) {
            log("读 " + shortUuid(uuid) + " 异常: " + e);
        }
    }

    /** HID 特征要求加密/认证链路:发起系统配对(用户确认后重连即加密) */
    private void requestBondOnce() {
        if (mBondRequested) return;
        mBondRequested = true;
        try {
            BluetoothGatt g = mGatt;
            if (g == null) return;
            BluetoothDevice d = g.getDevice();
            if (d.getBondState() == BluetoothDevice.BOND_NONE) {
                log("发起系统配对 createBond,请在手机弹窗中确认…");
                state("触摸板需要配对(请在弹窗中确认)");
                d.createBond();
            }
        } catch (Exception e) {
            log("createBond 失败: " + e);
        }
    }

    /** 配对完成 → 重连 GATT 获得加密链路 */
    private final BroadcastReceiver mBondRc = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            int st = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
            if (d == null || st != BluetoothDevice.BOND_BONDED) return;
            log("配对完成 " + d.getAddress() + ",重连以获得加密链路…");
            mMain.postDelayed(new Runnable() {
                @Override public void run() {
                    BluetoothGatt g = mGatt;
                    if (g != null && g.getDevice().getAddress().equals(d.getAddress())) {
                        try { g.disconnect(); } catch (Exception ignored) { }
                        try { g.close(); } catch (Exception ignored) { }
                        mGatt = null;
                        mConnected = false;
                    }
                    if (mStarted) connectBonded();
                }
            }, 800);
        }
    };

    /** 串行开启下一个 HID Report 通知(GATT 操作不可并发) */
    private void enableNextHidNotify(BluetoothGatt g) {
        BluetoothGattCharacteristic c = mHidNotifyQ.pollFirst();
        if (c == null) return;
        try {
            g.setCharacteristicNotification(c, true);
            BluetoothGattDescriptor ccc = c.getDescriptor(UUID_CCCD);
            if (ccc == null) { enableNextHidNotify(g); return; }
            ccc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            if (!g.writeDescriptor(ccc)) {
                log("HID CCCD 写失败 " + shortUuid(c.getUuid()));
                enableNextHidNotify(g);
            } else {
                log("HID 订阅 " + shortUuid(c.getUuid()) + " …");
            }
        } catch (SecurityException se) {
            // 三星栈对未加密链路的 HID 订阅直接抛权限异常 → 只能走系统配对解锁
            log("HID 订阅被拒(需加密链路): " + se.getMessage());
            requestBondOnce();
        } catch (Exception e) {
            log("HID 订阅异常: " + e);
            enableNextHidNotify(g);
        }
    }

    private static String shortUuid(UUID u) {
        String s = u.toString();
        return s.length() >= 8 ? s.substring(0, 8) : s;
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
                // 已配对设备用 autoConnect:bonded 重连栈自动加密链路(解锁 HID 1812)
                boolean bonded = d.getBondState() == BluetoothDevice.BOND_BONDED;
                mGatt = bonded
                        ? d.connectGatt(mApp, true, mGattCb, BluetoothDevice.TRANSPORT_LE)
                        : d.connectGatt(mApp, false, mGattCb);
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
                mSolver.reset();
                state("手柄已连接 ✓");
                log("ffb4 订阅成功,数据流开始");
                exploreHid(g);   // 二阶段:探测 HID(1812),触摸板 x/y 走这里
                return;
            }
            // HID Report 通知链:一个写完再开下一个
            log("HID 订阅完成 " + shortUuid(d.getCharacteristic().getUuid()) + " st=" + st);
            enableNextHidNotify(g);
        }

        @Override public void onCharacteristicRead(BluetoothGatt g,
                BluetoothGattCharacteristic c, byte[] v, int st) {
            if (v == null) return;
            if (UUID_REPORT_MAP.equals(c.getUuid())) {
                StringBuilder sb = new StringBuilder("ReportMap[").append(v.length).append("] ");
                for (byte b : v) sb.append(String.format("%02x", b));
                log(sb.toString());
            } else if (UUID_HID_INFO.equals(c.getUuid())) {
                log(String.format("HidInfo bcdHID=%x flags=%x len=%d",
                        v.length > 1 ? ((v[1] & 0xFF) << 8) | (v[0] & 0xFF) : v[0],
                        v.length > 2 ? v[2] : 0, v.length));
            } else {
                log("read " + shortUuid(c.getUuid()) + " st=" + st + " len=" + v.length);
            }
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g,
                BluetoothGattCharacteristic c, byte[] value) {
            // targetSdk=33:框架只回调新签名重载,旧重载不会触发
            if (value == null) return;
            if (UUID_FFB4.equals(c.getUuid())) { onFrame(value); return; }
            if (UUID_HID_SVC.equals(c.getService().getUuid())) {
                // HID 报告(疑似触摸板 x/y):节流打日志,格式待 ReportMap 解析
                long now = android.os.SystemClock.uptimeMillis();
                if (now - mLastHidLog > 200) {
                    mLastHidLog = now;
                    StringBuilder sb = new StringBuilder("HID ")
                            .append(shortUuid(c.getUuid())).append("[")
                            .append(value.length).append("] ");
                    for (int i = 0; i < value.length; i++)
                        sb.append(String.format("%02x", value[i]));
                    log(sb.toString());
                }
            }
        }
    };

    /* ---------------- 帧解析(100Hz,Binder 线程) ---------------- */

    /** 原始帧日志开关(触摸板触点假设验证用, 已定案: [15]=Y [16]=X, 默认关) */
    public static volatile boolean LOG_RAW = false;
    private static int mRawSeq = 0;

    private void onFrame(byte[] b) {
        if (LOG_RAW && b != null && b.length >= 16 && (mRawSeq++ % 2 == 0)) {
            StringBuilder sb = new StringBuilder(80);
            for (int i = 0; i < b.length; i++) sb.append(String.format("%02x", b[i])).append(' ');
            android.util.Log.i("FFB4raw", "b1=" + (b[1] & 0xff) + " x14=" + (b[14] & 0xff)
                    + " y15=" + (b[15] & 0xff) + " | " + sb);
        }
        if (b.length < 14) return;
        int keys = b[0] & 0xFF;

        // 触摸板触点: [15]=Y [16]=X(0..255,抬手=(0,0)哨兵);contact=bit1 或坐标非零
        if (b.length >= 17) {
            int tx = b[16] & 0xFF;
            int ty = b[15] & 0xFF;
            // 接触状态只信 bit1(抬手后 [15]/[16] 保持最后值, 无坐标哨兵)
            boolean tc = (keys & 0x02) != 0;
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

        // 按键上升/下降沿(bit0/2/3/4/5;bit1=触摸接触位,走 onTouch)
        if (mPrevKeys >= 0 && keys != mPrevKeys) {
            int diff = keys ^ mPrevKeys;
            for (int bit = 0; bit <= 5; bit++) {
                if (bit == 1) continue;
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
        if (mPrevTs == 0) {
            // 首帧:先用重力初始化姿态,并把当前握姿定为正前方
            mPrevTs = nowMs;
            mSolver.update(0, 0, 0, ax, ay, az, 0, 0, 0, 0.001f);
            mSolver.recenter();
            mSolver.getPose(mQuat);
            notifyPose(new float[]{mQuat[0], mQuat[1], mQuat[2], mQuat[3]});
            return;
        }
        float dt = (nowMs - mPrevTs) * 1e-3f;
        mPrevTs = nowMs;
        if (dt <= 0f || dt > 0.1f) dt = 0.0101f;  // 丢帧兜底,不喂野 dt

        mSolver.update(gx, gy, gz, ax, ay, az, 0, 0, 0, dt);
        mSolver.getPose(mQuat);
        notifyPose(new float[]{mQuat[0], mQuat[1], mQuat[2], mQuat[3]});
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
