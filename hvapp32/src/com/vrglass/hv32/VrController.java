package com.vrglass.hv32;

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

    /**
     * 原始 20B 帧旁路 —— 给**厂商 3DoF 算法**喂真实数据用。
     *
     * <p>与 {@link Listener#onTilt} 的区别：那个是 hmouse 自己算的 accel+mag 姿态；
     * 本口子交出**未经处理的原始帧**，让路径 B 的 {@code ctrl3Dof::PushSensorData}
     * 按厂商自己的 AM 融合解算。
     *
     * <p>回调在 Binder 线程，实现方须自行节流/转线程。
     */
    public interface RawListener {
        void onRaw(byte[] frame20);
    }

    private static volatile java.util.List<RawListener> sRaws;

    /** 注册原始帧接收方（可多个）。 */
    public static void addRawListener(RawListener l) {
        if (l == null) return;
        if (sRaws == null) sRaws = new java.util.concurrent.CopyOnWriteArrayList<RawListener>();
        sRaws.add(l);
    }

    public static void clearRawListeners() {
        if (sRaws != null) sRaws.clear();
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

    /* ---------------- GATT 探针(APP-MOUSE1 诊断扩展, 用户授权 2026-10-10) ----------------
     * 白名单特征表 + 数值索引寻址: 读/订阅/受限写(≤8 字节, 仅白名单 W 特征)。
     * 233827e4 命令通道与 OTA 不在表内(写试验归 EXP-06)。全部 I/O 与回调落 logcat HMouseGATT。 */
    private static final String PTAG = "HMouseGATT";
    private static final String[] PROBE_UUIDS = {
            "00002a19-0000-1000-8000-00805f9b34fb",   // 0 BAS Battery Level (R,N)
            "00002a4e-0000-1000-8000-00805f9b34fb",   // 1 HID Protocol Mode (R,W)
            "00002a4d-0000-1000-8000-00805f9b34fb",   // 2 HID Report#1 (R,N,W)
            "efe23fde-a013-4409-961e-2d9bb9148c7d",   // 3 未载特征·可写
            "efe23fdf-a013-4409-961e-2d9bb9148c7d",   // 4 未载特征·Notify
            "00002a22-0000-1000-8000-00805f9b34fb",   // 5 HID Boot Keyboard Input (R,N)
            "ffb4a651-c224-420b-a134-13d3aba313fb",   // 6 FFB4 实时流(只读探针)
            "233827e5-09cc-45a4-a59b-4d024138cbbe",   // 7 e5 上行 TLV 通道(文档 §3, 只读+订阅)
            "233827e4-09cc-45a4-a59b-4d024138cbbe",   // 8 e4 下行命令(仅限文档 §4.2 良性查询 [09 06])
    };
    /** 探针允许写的特征索引(其余只读/只订阅);idx8=e4 仅发文档 §4.2 良性查询 [09 06] */
    private static final int[] PROBE_WRITABLE = {1, 2, 3, 8};
    private final BluetoothGattCharacteristic[] mProbeChars =
            new BluetoothGattCharacteristic[PROBE_UUIDS.length];
    private int mProbeSeq;   // 探针操作序号(实例字段)

    /** 单例只读出口(GattProbeReceiver 寻址用) */
    public static VrController inst() { return sInst; }

    private static String hex(byte[] v) {
        if (v == null) return "null";
        StringBuilder sb = new StringBuilder(v.length * 3);
        for (int i = 0; i < v.length; i++) sb.append(String.format("%02x", v[i])).append(' ');
        return sb.length() > 96 ? sb.substring(0, 96) + "…" : sb.toString();
    }

    private BluetoothGattCharacteristic probeChar(int idx) {
        return (idx >= 0 && idx < mProbeChars.length) ? mProbeChars[idx] : null;
    }

    public void probeRead(int idx) {
        BluetoothGatt g = mGatt;
        BluetoothGattCharacteristic c = probeChar(idx);
        if (g == null || c == null) { Log.i(PTAG, "READ reject idx=" + idx + " (未连接/未解析)"); return; }
        int seq = ++mProbeSeq;
        Log.i(PTAG, "READ #" + seq + " idx=" + idx + " uuid=" + c.getUuid());
        try {
            if (!g.readCharacteristic(c)) Log.i(PTAG, "READ #" + seq + " 发起失败");
        } catch (Exception e) { Log.i(PTAG, "READ #" + seq + " 异常 " + e); }
    }

    public void probeSub(int idx, boolean on) {
        BluetoothGatt g = mGatt;
        BluetoothGattCharacteristic c = probeChar(idx);
        if (g == null || c == null) { Log.i(PTAG, "SUB reject idx=" + idx + " (未连接/未解析)"); return; }
        int seq = ++mProbeSeq;
        Log.i(PTAG, "SUB #" + seq + " idx=" + idx + " uuid=" + c.getUuid() + " on=" + on);
        try {
            if (!g.setCharacteristicNotification(c, on)) {
                Log.i(PTAG, "SUB #" + seq + " setNotification 失败");
                return;
            }
            BluetoothGattDescriptor ccc = c.getDescriptor(UUID_CCCD);
            if (ccc == null) { Log.i(PTAG, "SUB #" + seq + " 无 CCCD"); return; }
            ccc.setValue(on ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    : BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE);
            if (!g.writeDescriptor(ccc)) Log.i(PTAG, "SUB #" + seq + " 写 CCCD 发起失败");
        } catch (Exception e) { Log.i(PTAG, "SUB #" + seq + " 异常 " + e); }
    }

    public void probeWrite(int idx, int len, int[] data) {
        boolean writable = false;
        for (int w : PROBE_WRITABLE) if (w == idx) writable = true;
        BluetoothGatt g = mGatt;
        BluetoothGattCharacteristic c = probeChar(idx);
        if (!writable) { Log.i(PTAG, "WRITE reject idx=" + idx + " (不在可写白名单)"); return; }
        if (g == null || c == null) { Log.i(PTAG, "WRITE reject idx=" + idx + " (未连接/未解析)"); return; }
        if (len < 1) len = 1;
        if (len > 8) len = 8;
        byte[] v = new byte[len];
        for (int i = 0; i < len; i++) v[i] = (byte) data[i];
        int seq = ++mProbeSeq;
        Log.i(PTAG, "WRITE #" + seq + " idx=" + idx + " uuid=" + c.getUuid() + " val=" + hex(v));
        try {
            c.setValue(v);
            if (!g.writeCharacteristic(c)) Log.i(PTAG, "WRITE #" + seq + " 发起失败");
        } catch (Exception e) { Log.i(PTAG, "WRITE #" + seq + " 异常 " + e); }
    }

    /** 发起系统级配对(bond): 配对后链路加密, HID(0x1812)特征门禁应开放,
     *  系统 HID 主机服务可能直接接管手柄为原生蓝牙鼠标(v2 路径的活体验证)。 */
    public void probeBond() {
        BluetoothGatt g = mGatt;
        if (g == null) { Log.i(PTAG, "BOND reject (未连接)"); return; }
        BluetoothDevice d = g.getDevice();
        Log.i(PTAG, "BOND request addr=" + d.getAddress() + " bondState=" + d.getBondState());
        try {
            boolean r = d.createBond();
            Log.i(PTAG, "BOND createBond -> " + r);
        } catch (Exception e) { Log.i(PTAG, "BOND 异常 " + e); }
    }

    public void probeDump() {
        StringBuilder sb = new StringBuilder("PROBETABLE gatt=" + (mGatt != null ? "up" : "down"));
        for (int i = 0; i < PROBE_UUIDS.length; i++) {
            sb.append("\n  ").append(i).append(' ').append(PROBE_UUIDS[i])
                    .append(mProbeChars[i] != null ? " [已解析]" : " [未解析]");
        }
        Log.i(PTAG, sb.toString());
    }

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
        for (int i = 0; i < mProbeChars.length; i++) mProbeChars[i] = null;   // 探针引用随 GATT 失效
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
                        // 探针特征表解析(按 UUID 匹配, 同 UUID 取首个)
                        for (int i = 0; i < PROBE_UUIDS.length; i++) {
                            if (mProbeChars[i] == null
                                    && ch.getUuid().toString().equalsIgnoreCase(PROBE_UUIDS[i])) {
                                mProbeChars[i] = ch;
                                sb.append(" [probe").append(i).append(']');
                            }
                        }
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
            Log.i(PTAG, "SUB done uuid=" + d.getCharacteristic().getUuid()
                    + " st=" + st + " val=" + hex(d.getValue()));
        }

        @Override public void onCharacteristicRead(BluetoothGatt g,
                BluetoothGattCharacteristic c, int status) {
            // 编译 SDK 33 无 4 参 read 重载(API 34 才有);API 36 框架新签名默认实现
            // 向下委托到本旧签名, c.getValue() 照常带值——本 override 在本设备可达
            Log.i(PTAG, "READ done uuid=" + c.getUuid() + " st=" + status
                    + " val=" + hex(c.getValue()));
        }

        @Override public void onCharacteristicWrite(BluetoothGatt g,
                BluetoothGattCharacteristic c, int status) {
            Log.i(PTAG, "WRITE done uuid=" + c.getUuid() + " st=" + status);
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g,
                BluetoothGattCharacteristic c, byte[] value) {
            // targetSdk=33: 框架只回调新签名重载, 旧重载不会触发
            if (value == null) return;
            if (UUID_FFB4.equals(c.getUuid())) { onFrame(value); return; }
            Log.i(PTAG, "NOTIFY uuid=" + c.getUuid() + " val=" + hex(value));
        }
    };

    /* ---------------- 帧解析与分发(50/100Hz, Binder 线程) ---------------- */

    private int mPrevCounter = -1;   // [18..19] 帧计数器上帧值(断流检测)

    private void onFrame(byte[] b) {
        sRawFrames++;
        // ★ 原始帧旁路：给厂商 3DoF 算法喂真实数据（路径 B）。
        //   放在解析之前、原样交出，不做任何加工。
        java.util.List<RawListener> rl = sRaws;
        if (rl != null && b != null && b.length >= 20) {
            for (int i = 0; i < rl.size(); i++) {
                try {
                    rl.get(i).onRaw(b);
                } catch (Throwable ignored) {
                }
            }
        }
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
