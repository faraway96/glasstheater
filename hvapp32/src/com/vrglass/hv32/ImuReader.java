package com.vrglass.hv32;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.hardware.usb.UsbRequest;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * V2 IMU 数据源(docs/02 落地路径第 1-2 步):
 * 12d1:107E 的 IMU = HID 接口(protocol==0,EP84 INT);线控键 = 同设备另一 HID(protocol==1,boot 键盘)。
 * 选接口三级策略(实测标定 2026-10-06,见 docs/03):
 *   ① getInterfaceProtocol()==0 优先(零风险,不用 claim;本机 if1.3=0, if1.4=1)
 *   ② claim 后 controlTransfer 读报告描述符确认 Usage Page FF00(usbfs 规定 recipient=interface
 *      的控制传输必须先 claim 才能发——预判路径行不通,只能事后确认)
 *   ③ 数据探针:UsbRequest 读 400ms 数 60B 帧(bulkTransfer 对 INT 端点被内核 pipe-type 检查拒)
 * 帧格式(docs/03 实测):60B = ReportID 01 + 59B:[8..11]=sampleTime u32 ns(4.29s 回绕)
 *   [16..27]=accel xyz(g) | [32..43]=gyro xyz(rad/s) | [48..59]=mag xyz(µT)
 * ⚠️ 激活必发(2026-10-06 实测修正):新枚举上 IMU MCU 睡眠,面板亮着也不推流;
 *   hidprobe3 的"免激活"是误判(它先跑过激活矩阵)。App 端见 activateLadder()。
 */
public class ImuReader {
    private static final int VID = 0x12d1;
    private static final int PID_IMU = 0x107E;   // HUAWEI GLASS HID(IMU 正主)
    private static final int FRAME = 60;
    private static final float D2R = (float) (Math.PI / 180.0);   // 陀螺原始单位 °/s → rad/s

    /** 主线程生命周期回调 */
    public interface Listener {
        void onImuEvent(String what);   // started / error / ended
    }

    /** 位姿消费口(IMU 线程节流推送,默认 ~200Hz 可调;GL 侧 volatile 写,便宜) */
    public interface PoseSink { void onPose(float x, float y, float z, float w); }

    public static class Stats {
        public volatile String phase = "idle";
        public volatile boolean running;
        public volatile int hz, frames, errs, other;   // other=非ReportID1状态包(2/3/6),不算错
        public volatile int preds;                     // DEV-KNOB: 实际执行了外推的推送次数(0=从未外推,验证开关生效用)
        public volatile float ax, ay, az, gx, gy, gz, mx, my, mz;
        public volatile String ifaceDesc = "-";
    }

    /* ---- DEV-KNOB: 头动陀螺外推旋钮 ----
     * 背景(EXP-04): 头动姿态零预测外推,转头画面滞后/畸变感。渲染消费的姿态=最近一次
     * Mahony 输出,从采样到上镜的管线延迟(USB到达+节流+1帧渲染+显示)全靠"旧姿态"硬扛。
     * 方案: IMU 线程推送前,用最新陀螺角速度(体轴系,与解算器同源同镜像约定)把显示位姿
     * Q 沿 ω 方向前推 predictMs(右乘 Δq,推导: Q=conj(P0)⊗P 且 Ṗ=½P⊗ω_body
     * ⟹ Q̇=½Q⊗ω_body,体轴系右乘)。等价于把姿态时间轴整体前移 predictMs,
     * 每次推送同一偏移→无跳变无断档。
     * 安全: ①旋钮 0=完全跳过外推代码路径,与旧行为逐位一致;②静止保护: 陀螺模长低于
     * GYRO_REST_RADPS 不外推(噪声量级 0.0017~0.012 rad/s,阈值 0.02 在其上、慢转其下);
     * ③全程 try/catch,任何异常保持原姿态(自动退化为无外推,绝不黑屏/跳变)。 */
    private static final float GYRO_REST_RADPS = 0.02f;   // 静止保护阈值(rad/s ≈1.15°/s)
    private static volatile int sPredictMs = 8;           // 外推毫秒(0=关;默认 8ms≈1帧@90Hz 减去流水线富余)
    private static volatile int sPredictLast = 8;         // 最近一次非 0 设定(A/B 切回用,诊断页恢复值)
    private static volatile int sSinkIntervalMs = 5;      // 姿态推送最小间隔 ms(5≈200Hz;10=旧 100Hz,A/B 用)

    /** 设头动外推毫秒(0=关;钳位 0..16)。任意线程可调,IMU 线程 volatile 读 */
    public static void setPredictMs(int ms) {
        int v = ms < 0 ? 0 : (ms > 16 ? 16 : ms);
        sPredictMs = v;
        if (v > 0) sPredictLast = v;
    }
    public static int predictMs() { return sPredictMs; }
    /** 最近一次非 0 外推设定(诊断页 A/B 开关恢复用,只读) */
    public static int predictLast() { return sPredictLast; }

    /** 设姿态推送最小间隔 ms(默认 5=200Hz;旧值 10=100Hz)。钳位 1..50 */
    public static void setSinkIntervalMs(int ms) {
        sSinkIntervalMs = ms < 1 ? 1 : (ms > 50 ? 50 : ms);
    }
    public static int sinkIntervalMs() { return sSinkIntervalMs; }

    /** 旋钮状态一行(诊断 dump/logcat 用,只读) */
    public static String knobState() {
        return "外推=" + sPredictMs + "ms 推送=" + sSinkIntervalMs + "ms(" + (1000 / sSinkIntervalMs) + "Hz)";
    }

    private final Stats mStats = new Stats();
    private final AttitudeSolver mSolver = new AttitudeSolver();
    private final float[] mPose = new float[4];          // x,y,z,w (回正后)
    private volatile long mPoseMs;

    private volatile boolean mRun;
    private Thread mThread;
    private Listener mListener;
    private PoseSink mSink;
    private volatile RawSink mRawSink;
    private android.os.Handler mUi;
    private volatile UsbDeviceConnection mConn;

    /**
     * 原始 60B HID 报文旁路：用于把帧喂回厂商运行时（见 {@link HvPose}）。
     * 就是设备上读到的原样字节（含 report id），与厂商解析器期望的帧逐字段一致。
     */
    public interface RawSink {
        void onRawFrame(byte[] frame, int len);
    }

    public void setListener(Listener l, android.os.Handler ui) {
        mListener = l; mUi = ui;
    }
    public void setPoseSink(PoseSink s) { mSink = s; }
    public void setRawSink(RawSink s) { mRawSink = s; }
    public void getEulerDeg(float[] out3) { mSolver.getEulerDeg(out3); }
    public Stats stats() { return mStats; }

    /** 找 IMU 所在 USB 设备(12d1:107E);无则 null */
    public static UsbDevice findDevice(UsbManager um) {
        for (UsbDevice d : um.getDeviceList().values()) {
            if (d.getVendorId() == VID && d.getProductId() == PID_IMU) return d;
        }
        return null;
    }

    public synchronized void start(UsbManager um, UsbDevice dev) {
        if (mRun) return;
        mRun = true;
        mSolver.reset();
        final UsbManager fum = um;
        final UsbDevice fdev = dev;
        mThread = new Thread(new Runnable() { @Override public void run() {
            runLoop(fum, fdev);
        } }, "ImuUsb");
        mThread.start();
    }

    public synchronized void stop() {
        mRun = false;
        Thread t = mThread;
        mThread = null;
        UsbDeviceConnection c = mConn;
        if (c != null) { try { c.close(); } catch (Exception ignored) { } } // 解开 requestWait 阻塞
        if (t != null) { t.interrupt(); try { t.join(1500); } catch (InterruptedException ignored) { } }
        mStats.running = false;
        mStats.phase = "stopped";
        fire("stopped");
    }

    /** 回正:当前朝向记为零点(巨幕正前方) */
    public void recenter() { mSolver.recenter(); }

    public void getPose(float[] out4) {
        synchronized (mPose) { System.arraycopy(mPose, 0, out4, 0, 4); }
    }
    public long poseAgeMs() { return android.os.SystemClock.uptimeMillis() - mPoseMs; }

    private void fire(String what) {
        final Listener l = mListener;
        final android.os.Handler ui = mUi;
        if (l == null || ui == null) return;
        ui.post(new Runnable() { @Override public void run() { l.onImuEvent(what); } });
    }

    // ------------------------------------------------------------------ 核心

    private void runLoop(UsbManager um, UsbDevice dev) {
        try {
            // 候选: HID 类 + 有 IN 端点;protocol==0 优先(protocol==1=boot 键盘=线控键,最后才碰)
            List<UsbInterface> cands = collectCandidates(dev);
            if (cands.isEmpty()) { fail("无 HID 候选接口"); return; }

            for (int ci = 0; ci < cands.size() && mRun; ci++) {
                UsbInterface ifc = cands.get(ci);
                UsbEndpoint ep = findInEndpoint(ifc);
                mStats.phase = "try if#" + ifc.getId() + "(proto=" + ifc.getInterfaceProtocol() + ")";
                log("候选 if#" + ifc.getId() + " proto=" + ifc.getInterfaceProtocol());

                UsbDeviceConnection conn = um.openDevice(dev);
                if (conn == null) { fail("openDevice 失败(无 USB 权限)"); return; }
                mConn = conn;
                if (!conn.claimInterface(ifc, true)) {
                    log("claim if#" + ifc.getId() + " 失败");
                    closeConn(conn);
                    continue;
                }
                // claim 之后才能读报告描述符:确认 FF00 vendor 页
                int cls = classifyHid(conn, ifc);
                log("if#" + ifc.getId() + " 描述符分类=" + cls + "(2=FF00 vendor)");
                if (cls == 0) {   // 确认是 Consumer 键 → 放掉(proto 规则本应排除)
                    log("跳过 Consumer 接口");
                    closeConn(conn);
                    continue;
                }
                UsbRequest req = new UsbRequest();
                if (!req.initialize(conn, ep)) {
                    log("UsbRequest.initialize 失败");
                    closeConn(conn);
                    continue;
                }
                /* 激活阶梯:新枚举上 IMU 是睡着的(hidprobe3 实为激活工具,docs"免激活"系误判)。
                 * 原语 = SET_REPORT class 请求:0x21/0x09/wValue=0x0300|report_id/wIndex=接口 */
                boolean on = activateLadder(conn, ifc, ep);
                log("if#" + ifc.getId() + " 激活阶梯=" + (on ? "成功" : "无流"));
                if (on) {                              // 数据流实锤
                    mStats.ifaceDesc = "if#" + ifc.getId() + " EP" + ep.getEndpointNumber()
                            + "IN proto" + ifc.getInterfaceProtocol();
                    mStats.running = true;
                    mStats.phase = "streaming " + mStats.ifaceDesc;
                    fire("started " + mStats.ifaceDesc);
                    readStream(conn, ep, req);         // 一直读到 stop()/断流
                    return;
                }
                try { req.cancel(); } catch (Exception ignored) { }
                try { req.close(); } catch (Exception ignored) { }
                closeConn(conn);
            }
            fail("候选接口均无 60B 数据流(眼镜 DP 面板没点亮的话 IMU 不推流)");
        } catch (Throwable t) {
            fail("ImuReader 异常: " + t);
        } finally {
            mStats.running = false;
            if (mStats.phase.startsWith("streaming")) mStats.phase = "ended";
            closeConn(mConn);
            fire("ended");
        }
    }

    private static void closeConn(UsbDeviceConnection c) {
        if (c == null) return;
        try { c.close(); } catch (Exception ignored) { }
    }

    /** HID 类 + IN 端点;proto==0 排前,proto!=0 排后(线控键,万不得已不碰) */
    private static List<UsbInterface> collectCandidates(UsbDevice dev) {
        List<UsbInterface> primary = new ArrayList<>(), secondary = new ArrayList<>();
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface ifc = dev.getInterface(i);
            if (ifc.getInterfaceClass() != UsbConstants.USB_CLASS_HID) continue;
            if (findInEndpoint(ifc) == null) continue;
            if (ifc.getInterfaceProtocol() == 0) primary.add(ifc);
            else secondary.add(ifc);
        }
        List<UsbInterface> all = new ArrayList<>(primary);
        all.addAll(secondary);
        return all;
    }

    /**
     * 数据探针:UsbRequest 短促采样(每次新建,取消后不复用)。
     * 候选接口若静默,requestWait 会阻塞 → 看门狗到点 req.cancel() 使其返回 null。
     */
    private int sniffUsb(UsbDeviceConnection conn, UsbEndpoint ep, int ms) {
        UsbRequest req = new UsbRequest();
        if (!req.initialize(conn, ep)) return 0;
        final boolean[] done = {false};
        final UsbRequest freq = req;
        Thread wd = new Thread(new Runnable() { @Override public void run() {
            try { Thread.sleep(ms + 200L); } catch (InterruptedException ignored) { return; }
            if (!done[0]) { try { freq.cancel(); } catch (Exception ignored) { } }
        } }, "ImuSniffWd");
        wd.start();
        int hits = 0;
        long deadline = android.os.SystemClock.uptimeMillis() + ms;
        ByteBuffer buf = ByteBuffer.allocateDirect(512);
        try {
            while (mRun && android.os.SystemClock.uptimeMillis() < deadline) {
                buf.clear();
                if (!req.queue(buf, buf.capacity())) break;
                UsbRequest r = conn.requestWait();
                if (r == null) break;                       // 被看门狗取消
                int n = buf.position();
                if (n >= FRAME && buf.get(0) == 0x01) {
                    byte[] b = new byte[FRAME];
                    buf.position(0);
                    buf.get(b, 0, FRAME);
                    if (plausible(b)) hits++;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            done[0] = true;
            try { req.cancel(); } catch (Exception ignored) { }
            try { req.close(); } catch (Exception ignored) { }
            try { wd.join(100); } catch (InterruptedException ignored) { }
        }
        return hits;
    }

    /**
     * 激活阶梯(复刻 hidprobe3 的 00:43 成功路径):
     * ① PC 模式 SET_REPORT(0x0304){04 02 0E 01}(Hmd.dll 逆向)
     * ② 手机模式 SET_REPORT(0x0305){05,type,0,0,0} × type 矩阵(libWalleDev ActiveDev)
     * 每步后监听,有 60B 合法帧即认为激活成功。全程 ~5s 上限。
     */
    private boolean activateLadder(UsbDeviceConnection conn, UsbInterface ifc, UsbEndpoint ep) {
        int iface = ifc.getId();
        // ① PC 模式
        byte[] pc = {0x04, 0x02, 0x0E, 0x01};
        int r = conn.controlTransfer(0x21, 0x09, 0x0304, iface, pc, pc.length, 300);
        log("SET PC模式 0x04{02 0E 01}: " + (r >= 0 ? "OK" : "err " + r));
        if (sniffUsb(conn, ep, 500) >= 20) { log("PC 模式激活命中"); return true; }
        // ② 手机模式 type 矩阵
        byte[] types = {0x02, 0x04, 0x06, 0x08, 0x0A, 0x0C, 0x0E, 0x22, 0x24, 0x26};
        for (byte t : types) {
            if (!mRun) return false;
            byte[] mb = {0x05, t, 0, 0, 0};
            r = conn.controlTransfer(0x21, 0x09, 0x0305, iface, mb, mb.length, 300);
            log("SET 手机模式 type=0x" + Integer.toHexString(t & 0xFF) + ": " + (r >= 0 ? "OK" : "err " + r));
            if (sniffUsb(conn, ep, 400) >= 20) {
                log("手机模式激活命中 type=0x" + Integer.toHexString(t & 0xFF));
                return true;
            }
        }
        // ③ 兜底:万一本来免激活,再听一小段
        return sniffUsb(conn, ep, 800) >= 50;
    }

    /** claim 后读 HID 报告描述符分类:2=FF00 vendor(IMU) 0=Consumer 1=未知 -1=读不到 */
    private static int classifyHid(UsbDeviceConnection conn, UsbInterface ifc) {
        try {
            byte[] buf = new byte[512];
            int n = conn.controlTransfer(
                    0x81,          // IN, standard, interface
                    0x06,          // GET_DESCRIPTOR
                    0x2200,        // HID report descriptor
                    ifc.getId(), buf, buf.length, 500);
            if (n <= 0) return -1;
            boolean vendor = false, consumer = false;
            for (int i = 0; i < n - 2; i++) {
                if ((buf[i] & 0xFC) != 0x04) continue;   // Usage Page 全局项(04/05/06/07)
                int size = buf[i] & 0x03;
                int p0 = buf[i + 1] & 0xFF;
                int p1 = buf[i + 2] & 0xFF;
                if (size == 2 && p0 == 0xFF && p1 == 0x00) vendor = true;   // 0xFF00(小端:06 FF 00)
                else if (size <= 1 && p0 == 0x0C) consumer = true;          // 0x0C
            }
            if (vendor) return 2;
            if (consumer) return 0;
            return 1;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static UsbEndpoint findInEndpoint(UsbInterface ifc) {
        for (int j = 0; j < ifc.getEndpointCount(); j++) {
            UsbEndpoint e = ifc.getEndpoint(j);
            if (e.getDirection() == UsbConstants.USB_DIR_IN
                    && (e.getType() == UsbConstants.USB_ENDPOINT_XFER_INT
                        || e.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK)) return e;
        }
        return null;
    }

    /** 帧合理性:accel 模长 0.2~8g(剧烈晃动可到数 g),gyro <2000(量程上限°/s,只挡乱码),全 finite
     *  DEV-T2: private→包私有(仅测试可见性放宽, 逻辑零改动)。 */
    static boolean plausible(byte[] b) {
        try {
            float ax = f(b, 16), ay = f(b, 20), az = f(b, 24);
            float gx = f(b, 32), gy = f(b, 36), gz = f(b, 40);
            if (!(isFin(ax) && isFin(ay) && isFin(az) && isFin(gx) && isFin(gy) && isFin(gz))) return false;
            float am = (float) Math.sqrt(ax * ax + ay * ay + az * az);
            float gm = (float) Math.sqrt(gx * gx + gy * gy + gz * gz);
            return am > 0.2f && am < 8.0f && gm < 2000f;
        } catch (Exception e) { return false; }
    }

    private static float f(byte[] b, int off) {
        return Float.intBitsToFloat((b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24));
    }
    private static boolean isFin(float v) { return !Float.isNaN(v) && !Float.isInfinite(v); }

    /** 常驻读流:req 已 initialize 好并探针通过;stop() 关 conn 或断流即退出 */
    private void readStream(UsbDeviceConnection conn, UsbEndpoint ep, UsbRequest req) {
        ByteBuffer buf = ByteBuffer.allocateDirect(16384).order(ByteOrder.nativeOrder());
        byte[] b = new byte[FRAME];                       // 单读线程复用,免 GC 抖动
        long prevSample = -1, prevArrive = -1;
        int hzWin = 0;
        long hzT0 = android.os.SystemClock.uptimeMillis();
        float gsx = 0, gsy = 0, gsz = 0;                  // 1s 窗陀螺均值(轴向标定用)
        float asx = 0, asy = 0, asz = 0;                  // 1s 窗加速度均值(定重力轴)
        int statLog = 0;                                  // 每 5s 一条统计,便于远程盯日志
        long lastSink = 0;
        float[] pose = new float[4];
        try {
            while (mRun && mConn != null) {
                buf.clear();
                if (!req.queue(buf, buf.capacity())) { fail("queue 失败"); return; }
                UsbRequest done = conn.requestWait();
                if (done == null || !mRun) return;
                int n = buf.position();
                if (n < FRAME || buf.get(0) != 0x01) { mStats.other++; continue; }
                buf.position(0);
                buf.get(b, 0, FRAME);
                RawSink rs = mRawSink;
                if (rs != null) {
                    rs.onRawFrame(b, FRAME);   // 旁路给"喂回厂商运行时"（探测/注入态都走这里）
                }
                if (!plausible(b)) { mStats.errs++; continue; }

                long sample = (b[8] & 0xFFL) | (b[9] & 0xFFL) << 8
                        | (b[10] & 0xFFL) << 16 | (b[11] & 0xFFL) << 24;
                long now = android.os.SystemClock.uptimeMillis();
                float dt;
                if (prevSample >= 0) {
                    long ds = (sample - prevSample) & 0xFFFFFFFFL;   // 4.29s 回绕
                    float dts = ds * 1e-9f;
                    dt = (dts > 1e-4f && dts < 0.05f) ? dts : Math.min(0.05f,
                            Math.max(1e-4f, prevArrive < 0 ? 1e-3f : (now - prevArrive) * 1e-3f));
                } else dt = 1e-3f;
                prevSample = sample;
                prevArrive = now;

                float ax = f(b, 16), ay = f(b, 20), az = f(b, 24);
                float gx = f(b, 32), gy = f(b, 36), gz = f(b, 40);
                float mx = f(b, 48), my = f(b, 52), mz = f(b, 56);

                // ⚠️ 实测(2026-10-06):陀螺原始单位是 °/s(静止噪声 0.1~0.7,慢转均值 10~26),
                // docs/03 误记为 rad/s → 必须转 rad/s 再进滤波器,否则姿态角速度放大 57 倍
                float mgx = gx * D2R, mgy = gy * D2R, mgz = gz * D2R;
                mSolver.update(mgx, mgy, mgz, ax, ay, az, mx, my, mz, dt);
                // DEV-KNOB: 外推用陀螺须与解算器实际积分值同约定——solver 内部 MIRROR 时 gy 取反
                // (此处再镜像一份专供外推,solver 入参保持原值不动,镜像开关行为零变化)
                float egx = mgx, egy = mgy, egz = mgz;
                if (AttitudeSolver.MIRROR != 0) egy = -egy;
                mSolver.getPose(mPose);
                mPoseMs = now;
                int sinkIv = sSinkIntervalMs;                  // DEV-KNOB: 一次读快照,循环内稳定
                if (mSink != null && now - lastSink >= sinkIv) {   // 默认 5ms≈200Hz(旧 10ms=100Hz)
                    lastSink = now;
                    synchronized (mPose) {
                        pose[0] = mPose[0]; pose[1] = mPose[1];
                        pose[2] = mPose[2]; pose[3] = mPose[3];
                    }
                    int pms = sPredictMs;                      // DEV-KNOB: 0=关(完全不进外推,逐位同旧)
                    if (pms > 0 && applyGyroExtrapolation(pose, egx, egy, egz, pms * 0.001f)) {
                        mStats.preds++;
                    }
                    mSink.onPose(pose[0], pose[1], pose[2], pose[3]);
                }

                mStats.ax = ax; mStats.ay = ay; mStats.az = az;
                mStats.gx = gx; mStats.gy = gy; mStats.gz = gz;
                mStats.mx = mx; mStats.my = my; mStats.mz = mz;
                mStats.frames++;
                hzWin++;
                gsx += gx; gsy += gy; gsz += gz;
                asx += ax; asy += ay; asz += az;
                long el = now - hzT0;
                if (el >= 1000) {
                    mStats.hz = (int) (hzWin * 1000L / el);
                    log(String.format("gyro窗 [g %+.2f %+.2f %+.2f][a %+.2f %+.2f %+.2f]",
                            gsx / Math.max(1, hzWin), gsy / Math.max(1, hzWin),
                            gsz / Math.max(1, hzWin),
                            asx / Math.max(1, hzWin), asy / Math.max(1, hzWin),
                            asz / Math.max(1, hzWin)));
                    gsx = gsy = gsz = 0;
                    asx = asy = asz = 0;
                    hzWin = 0; hzT0 = now;
                    if (++statLog >= 5) {
                        statLog = 0;
                        float[] e = new float[3];
                        mSolver.getEulerDeg(e);
                        log("流 " + mStats.hz + "Hz 帧=" + mStats.frames + " 错=" + mStats.errs
                                + " 其他包=" + mStats.other + " 外推推送=" + mStats.preds
                                + " [" + knobState() + "]"
                                + String.format(" yaw=%.0f pitch=%.0f roll=%.0f", e[0], e[1], e[2])
                                + String.format(" |a|=%.2f |m|=%.0f",
                                        Math.sqrt(ax * ax + ay * ay + az * az),
                                        Math.sqrt(mx * mx + my * my + mz * mz)));
                    }
                }
            }
        } finally {
            try { req.cancel(); } catch (Exception ignored) { }
            try { req.close(); } catch (Exception ignored) { }
        }
    }

    /**
     * DEV-KNOB: 头动陀螺短时外推。q(显示位姿 x,y,z,w,回正后)原位前推 dtSec:
     *   Q' = Q ⊗ Δq,Δq = (ω̂·sin(|ω|·dt/2), cos(|ω|·dt/2)),ω=体轴系角速度(rad/s)。
     * 推导: Q=conj(P0)⊗P,Mahony 以 Q̇=½Q⊗ω_body 右乘积分 ⟹ 体轴系右乘外推。
     * 返回 true=执行了外推;false=跳过(静止/退化),q 保持原值。
     * 任何异常吞掉并保持原值(自动退化=无外推,绝不黑屏/姿态跳变)。零堆分配(原位+标量)。
     * DEV-CMDPAD: private→包私有(仅测试可见性放宽,GyroIntegrationTest 直调;逻辑零改动,
     * 同 plausible 的 DEV-T2 先例)。
     */
    static boolean applyGyroExtrapolation(float[] q, float gx, float gy, float gz, float dtSec) {
        try {
            float w2 = gx * gx + gy * gy + gz * gz;
            if (!isFin(w2) || w2 <= 0f) return false;
            float wm = (float) Math.sqrt(w2);
            if (wm < GYRO_REST_RADPS) return false;        // 静止保护: 不外推防噪声抖动
            float h = 0.5f * wm * dtSec;
            float s = (float) Math.sin(h), c = (float) Math.cos(h);
            float ix = gx / wm * s, iy = gy / wm * s, iz = gz / wm * s, iw = c;
            float x = q[0], y = q[1], z = q[2], w = q[3];  // q ⊗ i(哈密顿积,与 VrGlRenderer.quatMul 同式)
            float nx = w * ix + x * iw + y * iz - z * iy;
            float ny = w * iy - x * iz + y * iw + z * ix;
            float nz = w * iz + x * iy - y * ix + z * iw;
            float nw = w * iw - x * ix - y * iy - z * iz;
            float n = (float) Math.sqrt(nx * nx + ny * ny + nz * nz + nw * nw);
            if (!(n > 1e-6f) || !isFin(n)) return false;   // 数值退化 → 放弃外推保持原值
            q[0] = nx / n; q[1] = ny / n; q[2] = nz / n; q[3] = nw / n;
            return true;
        } catch (Throwable t) {
            return false;                                  // 自动退化: 无外推
        }
    }

    private static void log(String s) {
        android.util.Log.i("ImuReader", s);
    }

    private void fail(String msg) {
        mStats.phase = msg;
        android.util.Log.e("ImuReader", msg);
        fire("error: " + msg);
    }
}
