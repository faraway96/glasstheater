package com.vrglass.hmouse;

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
import android.util.Log;
import android.os.Looper;

import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * APP-MOUSE1: 华为 VR 手柄(3DoF) BLE 接入 —— 自 GlassTheater VrController 整体搬运改包
 * (单例多监听架构原样保留)。BLE 名过滤(cf20/controller/huawei/华为) → GATT 直连(免配对)
 * → 订阅 ffb4a651 → 20 字节帧 50/100Hz → Ffb4FrameParser 解析 → 回调分发。
 *
 * 回调面(本 APP 定制): onButton/onTouch/onTilt/onBattery/onState。
 *   onTilt = {pitch(抬头+), roll(右倾+), yaw(磁航向)} 相对回正, 单位度——气鼠模式消费逐帧差。
 *
 * 相对 GlassTheater 原版的裁剪(独立 APP 语境):
 *   - 去 ConfigStore 依赖(校准持久化/指针源留痕——本 APP 无指针源概念);
 *   - 去 指针源/torsoFollow/AXIS_PRESET/90° 量程校准(均为指向投影服务, 气鼠=逐帧增量不需要);
 *   - 去 原始帧日志/CAL_LOG/诊断快照;去 onPose 四元数(改 onTilt 直达);
 *   - 原 public static volatile 旋钮字段全部收编为 private 或删除(红线: 无 public static 可变字段)。
 * 保留: 扫描 30s 超时/断线 2s 重连/10min 未连停扫/状态文本语义/连接时序, 手柄实测行为面不变。
 * 注意: 禁 lambda(构建器 ecj), 全部匿名内部类。
 */
public class VrController {
    private static final String TAG = "HMouseBLE";
    private static final UUID UUID_SVC =
            UUID.fromString("622f5b2a-60da-4484-929a-69e3a9140258");
    private static final UUID UUID_FFB4 =
            UUID.fromString("ffb4a651-c224-420b-a134-13d3aba313fb");
    private static final UUID UUID_CCCD =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    public interface Listener {
        void onButton(int bit, boolean down);         // bit: 1触摸板按压/0扳机/2音量-/3音量+/4Home/5返回
        void onTouch(int x, int y, boolean contact);  // 触摸板触点 0..255
        void onTilt(float pitch, float roll, float yaw); // 相对回正, 度
        void onBattery(int pct);                      // 电量%(帧[17]; 变化才发)
        void onState(String s);                       // 连接状态文本
    }

    private static volatile int sBattery = -1;   // 电量%(-1=未知/未连接)

    /** 手柄电量%(帧[17] 实时;-1=未知/未连接) */
    public static int getBattery() { return sBattery; }

    /** 已收原始帧总数(诊断只读; HMOUSE_STATE 取证用) */
    private static volatile long sRawFrames;

    public static long statRawFrames() { return sRawFrames; }

    /** 帧完整性: [18..19] BE16 计数器(10µs tick, 15bit 回绕)检测到的断流次数
     *  (帧间隔>80ms 视为丢帧窗; 0=无丢帧)。HMOUSE_STATE 取证用。 */
    private static volatile long sFrameGaps;

    public static long statFrameGaps() { return sFrameGaps; }

    private static volatile VrController sInst;

    /** 多监听: 前台服务(通知/日志)与无障碍服务(光标)并存;复制时遍历,注册去重 */
    private static final CopyOnWriteArrayList<Listener> sListeners =
            new CopyOnWriteArrayList<Listener>();

    private final Context mApp;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    final Ffb4FrameParser.ParserState mPs = new Ffb4FrameParser.ParserState();
    final Ffb4FrameParser.Out mOut = new Ffb4FrameParser.Out();   // 单帧解析输出(复用, 零逐帧分配)
    private final float[] mTilt3 = new float[3];   // getTilt 快照暂存(仅 binder 线程 onFrame 用, 无竞争)

    private BluetoothAdapter mAdapter;
    private BluetoothLeScanner mScanner;
    private BluetoothGatt mGatt;
    private volatile boolean mStarted;    // start() 后为 true,stop() 后为 false
    private volatile boolean mConnected;  // GATT 已连 + ffb4 CCCD 已写
    private boolean mConnecting;          // 已发起 connectGatt(防重复连接)

    /** 断线自动重连: 2s 后重启扫描 */
    private final Runnable mRescan = new Runnable() {
        @Override public void run() { if (mStarted) startScan("断线重连扫描…"); }
    };
    /** 扫描 30s 兜底超时: 省电 + 规避系统应用扫描限流 */
    private final Runnable mScanTimeout = new Runnable() {
        @Override public void run() {
            if (mStarted && !mConnected && mScanner != null) {
                stopScanQuiet();
                state("未发现手柄(唤醒手柄后重试)");
            }
        }
    };
    /** 10 分钟未连接自动停扫待命(v1 UX 沿用主应用 P1-11 语义) */
    private static final long IDLE_STOP_MS = 10 * 60 * 1000L;
    private final Runnable mIdleStop = new Runnable() {
        @Override public void run() {
            if (mStarted && !mConnected) {
                mStarted = false;
                shutdown();
                state("10 分钟未发现手柄,已停止待命(重新打开手柄鼠标恢复)");
            }
        }
    };

    private VrController(Context app) {
        mApp = app;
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

    /** 注销监听(不影响连接) */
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

    /** 指针回正: 当前倾斜+磁航向定义为参考零点(气鼠长按触发/设置页按钮) */
    public static void recenter() {
        VrController i = sInst;
        if (i != null) {
            i.mPs.mPitch0 = i.mPs.mTiltPitch;
            i.mPs.mRoll0 = i.mPs.mTiltRoll;
            i.mPs.mYaw0 = i.mPs.mYawAbs;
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

    /* ---------------- 生命周期 ---------------- */

    private void begin() {
        mMain.removeCallbacks(mRescan);
        mMain.removeCallbacks(mScanTimeout);
        mMain.removeCallbacks(mIdleStop);
        if (mAdapter == null || !mAdapter.isEnabled()) {
            state("蓝牙未开启");
            return;
        }
        if (mApp.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN)
                != PackageManager.PERMISSION_GRANTED
                || mApp.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            state("缺蓝牙运行时权限(请在手柄鼠标首页授权)");
            return;
        }
        if (mConnected || mGatt != null) {
            state("手柄已连接");
            return;  // 已有连接,不动 GATT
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
            mMain.removeCallbacks(mIdleStop);
            mMain.postDelayed(mIdleStop, IDLE_STOP_MS);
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
        mMain.removeCallbacks(mIdleStop);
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
        resetTouch();
    }

    private void resetTouch() {
        mPs.mPrevTouchX = -1; mPs.mPrevTouchY = -1;
        mPs.mPrevTouchOn = false;
        mPs.mLastTouchSent = 0;
        mPs.mYawInit = false;   // 重连后磁航向重新初始化
    }

    /* ---------------- 回调 ---------------- */

    private final ScanCallback mScanCb = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult r) {
            try {
                if (!mStarted || mConnecting || mConnected) return;
                BluetoothDevice d = r.getDevice();
                String name = d.getName();  // 需 BLUETOOTH_CONNECT, begin() 已把关
                if (name == null) name = "";
                String low = name.toLowerCase();
                boolean hit = low.contains("cf20") || low.contains("controller")
                        || low.contains("huawei") || name.contains("华为");
                if (!hit) return;
                mConnecting = true;
                stopScanQuiet();
                mMain.removeCallbacks(mScanTimeout);
                state("发现手柄 " + name + ",连接中…");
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
            if (nw == BluetoothProfile.STATE_CONNECTED) {
                state("GATT 已连,发现服务…");
                try { g.discoverServices(); } catch (Exception e) { }
            } else if (nw == BluetoothProfile.STATE_DISCONNECTED) {
                boolean was = mConnected;
                mConnected = false;
                mConnecting = false;
                try { g.close(); } catch (Exception ignored) { }
                if (mGatt == g) mGatt = null;
                sBattery = -1;
                mPs.mPrevKeys = -1;
                mPs.mPrevTs = 0;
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
            // GATT 通道地图(被动记录 discovery 结果, 零额外 BLE 操作)——
            // 对照协议文档 §1: 预期 233827e4(Write 下行)/233827e5(Notify e5 上行)/ffb4a651(Notify 实时流),
            // 实际枚举结果供 EXP-06 穷举任务对账
            StringBuilder sb = new StringBuilder("GATTMAP:");
            try {
                for (BluetoothGattService s : g.getServices()) {
                    sb.append("\nSVC ").append(s.getUuid());
                    for (BluetoothGattCharacteristic ch : s.getCharacteristics()) {
                        int p = ch.getProperties();
                        sb.append("\n  CHR ").append(ch.getUuid()).append(" prop=")
                                .append(((p & 0x02) != 0) ? "R" : "-")
                                .append(((p & 0x08) != 0) ? "Wnr" : "")
                                .append(((p & 0x04) != 0) ? "W" : "-")
                                .append(((p & 0x10) != 0) ? "N" : "-");
                    }
                }
            } catch (Exception ignored) { }
            Log.i(TAG, sb.toString());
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
                resetTouch();
                mMain.removeCallbacks(mIdleStop);
                state("手柄已连接 ✓");
                return;
            }
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g,
                BluetoothGattCharacteristic c, byte[] value) {
            // targetSdk=33: 框架只回调新签名重载, 旧重载不会触发
            if (value == null) return;
            if (UUID_FFB4.equals(c.getUuid())) onFrame(value);
        }
    };

    /* ---------------- 帧解析与分发(50/100Hz, Binder 线程) ---------------- */

    private int mPrevCounter = -1;   // [18..19] 帧计数器上帧值(断流检测)

    private void onFrame(byte[] b) {
        sRawFrames++;
        // 帧完整性: 计数器差分(10µs tick; 10/20ms 帧距→差≈1000/2000; >80ms=断流)
        if (b != null && b.length >= 20) {
            int c = ((b[18] & 0xFF) << 8) | (b[19] & 0xFF);
            if (mPrevCounter >= 0) {
                int d = (c - mPrevCounter) & 0x7FFF;   // 15bit 回绕感知
                if (d == 0 || d > 8000) sFrameGaps++;
            }
            mPrevCounter = c;
        }
        if (b == null || b.length < 14) return;
        long nowMs = android.os.SystemClock.uptimeMillis();
        Ffb4FrameParser.parse(b, mPs, nowMs, mOut);

        // 分发顺序对齐原版: touch → battery → 按键沿 → pose(tilt)
        if (mOut.hasTouch) notifyTouch(mOut.touchX, mOut.touchY, mOut.touchContact);
        if (mOut.hasBattery && mOut.batteryPct != sBattery && mOut.batteryPct > 0
                && mOut.batteryPct <= 100) {
            sBattery = mOut.batteryPct;
            notifyBattery(sBattery);
        }
        if (mOut.keysChanged != 0) {
            for (int bit = 0; bit <= 5; bit++) {
                if ((mOut.keysChanged & (1 << bit)) != 0) {
                    notifyButton(bit, (mOut.keys & (1 << bit)) != 0);
                }
            }
        }
        if (mOut.poseReady) {
            getTilt(mTilt3);
            notifyTilt(mTilt3[0], mTilt3[1], mTilt3[2]);
        }
    }

    /* ---------------- 主线程分发(遍历全部监听者,单个异常不互相影响) ---------------- */

    private void state(final String s) {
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

    private void notifyTilt(final float p, final float r, final float y) {
        mMain.post(new Runnable() {
            @Override public void run() {
                for (Listener l : sListeners) {
                    try { l.onTilt(p, r, y); } catch (Throwable ignored) { }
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

    private void notifyBattery(final int pct) {
        mMain.post(new Runnable() {
            @Override public void run() {
                for (Listener l : sListeners) {
                    try { l.onBattery(pct); } catch (Throwable ignored) { }
                }
            }
        });
    }
}
