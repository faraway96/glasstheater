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
 * V3: 华为 VR 手柄(3DoF)接入。BLE 名过滤 → GATT 直连(免配对)→ 订阅 ffb4a651
 * → 20 字节帧 @100Hz(协议钉死,见 docs/vrhandle_协议逆向.md §3.7):
 *   [0]=按键掩码(基础 0xc0;bit0=触摸板 bit2=音量− bit3=音量+ bit4=Home bit5=返回)
 *   [2..7]=accel xyz int16 LE(1g≈32650)  [8..13]=gyro xyz int16 LE
 *   [16..19]=BE u32 时间戳(10µs tick)
 * IMU 喂现有 AttitudeSolver(Mahony 6 轴)→ 四元数回调。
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
    /** 轴向贴片预设 0..5(传感器轴→体轴 x右/y上/z后 的重映射),测试页可循环切换实时生效 */
    public static volatile int AXIS_PRESET = 0;

    public interface Listener {
        void onButton(int bit, boolean down);  // bit: 0/2/3/4/5
        void onPose(float[] quat);            // {x,y,z,w}
        void onState(String s);               // 连接状态文本
    }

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
        mSolver.reset();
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
            if (!UUID_FFB4.equals(d.getCharacteristic().getUuid())) return;
            if (st != 0) { state("CCCD 写失败 st=" + st); return; }
            mConnected = true;
            mPrevKeys = -1;
            mPrevTs = 0;
            mSolver.reset();
            state("手柄已连接 ✓");
            log("ffb4 订阅成功,数据流开始");
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g,
                BluetoothGattCharacteristic c, byte[] value) {
            // targetSdk=33:框架只回调新签名重载,旧重载不会触发
            if (value != null && UUID_FFB4.equals(c.getUuid())) onFrame(value);
        }
    };

    /* ---------------- 帧解析(100Hz,Binder 线程) ---------------- */

    private void onFrame(byte[] b) {
        if (b.length < 14) return;
        int keys = b[0] & 0xFF;

        // 按键上升/下降沿(bit0/2/3/4/5)
        if (mPrevKeys >= 0 && keys != mPrevKeys) {
            int diff = keys ^ mPrevKeys;
            for (int bit = 0; bit <= 5; bit++) {
                if (bit == 1) continue;  // bit1=confirm,本手柄保留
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

        // dt 用帧内 BE u32 时间戳(10µs tick),u32 回绕安全
        long ts = 0;
        if (b.length >= 20) {
            ts = ((long) (b[16] & 0xFF) << 24) | ((long) (b[17] & 0xFF) << 16)
                    | ((long) (b[18] & 0xFF) << 8) | (long) (b[19] & 0xFF);
        }
        if (mPrevTs == 0) {
            // 首帧:先用重力初始化姿态,并把当前握姿定为正前方
            mPrevTs = ts;
            mSolver.update(0, 0, 0, ax, ay, az, 0, 0, 0, 0.001f);
            mSolver.recenter();
            mSolver.getPose(mQuat);
            notifyPose(new float[]{mQuat[0], mQuat[1], mQuat[2], mQuat[3]});
            return;
        }
        long dts = (ts - mPrevTs) & 0xFFFFFFFFL;
        mPrevTs = ts;
        float dt = dts * 1e-5f;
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

    private static void log(String s) {
        android.util.Log.i(TAG, s);
    }
}
