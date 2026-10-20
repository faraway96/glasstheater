package com.vrglass.glasstheater.xr;

import com.vrglass.glasstheater.VrController;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;

/**
 * DES-07 §5: UDP 桥发送端(壳侧, 严格单向: 不 connect 不 listen, 仅 send)。
 *
 * - 头帧 'I' 32B: mSharedImuSink 第二消费者分支(ImuUsb 线程调 onHeadPose), 127.0.0.1:42430;
 * - 柄 'P'/'E': VrController.Listener 四方法(GATT binder 线程调), 127.0.0.1:42431;
 * - 零每帧堆分配: 预分配 byte[]/DatagramPacket 复用, hot path 只手工位移写偏移;
 * - 会话门控: 仅 xrEnter(XR_READY)至 xrexit 之间 mArmed=true, 门控外 send 静默短路
 *   (桌面/巨幕/VD 期间零 UDP 包);
 * - 双 socket 双线程独占(§4.2: 一 socket 一线程, 回避多线程 send 线程安全问题);
 * - send IOException → mErr++ 标记 down, 异常不外泄; 1Hz 重 arm 由 GlassService 私有侧驱动。
 * P2 批: 'P'/'E' 字段预留不发送(§6 P2), 柄侧回调只更新诊断计数, 不组帧。
 */
public final class XrBridgeSender implements VrController.Listener, VrController.RawListener {

    private DatagramSocket mHeadSock, mPadSock;         // 各归一个线程 send, §4.2
    private final byte[] mHeadBuf = new byte[XrFrame.HEAD_LEN];   // 预分配复用
    private final byte[] mPadBuf = new byte[XrFrame.PAD_LEN];
    private final byte[] mEvtBuf = new byte[XrFrame.EVT_LEN];
    /* P10: 原始 BLE 帧直通缓冲。runtime 侧 cv10_ctrl.c 收 20 字节原始帧并在 C 里
     * 做 accel+mag 融合(见 cv10_ctrl_fusion.h)。这里只搬运, 不解析。
     * 用 R 作 magic 前缀会让长度变 21 破坏"原样转发", 因此直接发 20 字节原帧,
     * runtime 侧按长度+结构校验(magic 字节 [0] 是按键掩码, 不能占用)。 */
    private final byte[] mRawBuf = new byte[20];
    private DatagramPacket mHeadPkt, mPadPkt, mEvtPkt, mRawPkt;  // arm() 时一次性 new, 复用
    private volatile boolean mArmed;                    // 会话门控(§5.3)
    private int mHeadSeq;                               // 仅 ImuUsb 线程写, 免锁
    private int mPadSeq, mEvtSeq;                       // 仅 GATT binder 线程写(P4 起用)
    private volatile long mSentHead, mSentEvt, mSentRaw, mErr, mDownAtMs, mLastHeadMs;

    /** 建 2 socket + 3 packet; 注册柄监听。任一 socket 建失败→整桥 down(全清, 不半开)。 */
    public void arm(InetAddress lo) {
        disarm();
        try {
            mHeadSock = new DatagramSocket();
            mPadSock = new DatagramSocket();
        } catch (SocketException e) {
            mErr++;
            disarm();
            return;
        }
        mHeadPkt = new DatagramPacket(mHeadBuf, XrFrame.HEAD_LEN, lo, XrFrame.PORT_HEAD);
        mPadPkt = new DatagramPacket(mPadBuf, XrFrame.PAD_LEN, lo, XrFrame.PORT_PAD);
        mEvtPkt = new DatagramPacket(mEvtBuf, XrFrame.EVT_LEN, lo, XrFrame.PORT_PAD);
        mRawPkt = new DatagramPacket(mRawBuf, 20, lo, XrFrame.PORT_PAD);
        VrController.addListener(this);
        VrController.setRawListener(this);   // P10: 原始帧旁路(runtime 侧做 accel+mag 融合)
        mArmed = true;
        mDownAtMs = 0;
    }

    /** 关 2 socket + 注销监听; 幂等。armed=false 后所有 send 静默短路。 */
    public void disarm() {
        mArmed = false;
        try { VrController.removeListener(this); } catch (Throwable ignored) { }
        try { VrController.setRawListener(null); } catch (Throwable ignored) { }
        try { if (mHeadSock != null) mHeadSock.close(); } catch (Throwable ignored) { }
        try { if (mPadSock != null) mPadSock.close(); } catch (Throwable ignored) { }
        mHeadSock = null;
        mPadSock = null;
        mHeadPkt = null;
        mPadPkt = null;
        mEvtPkt = null;
        mRawPkt = null;
    }

    public boolean armed() { return mArmed; }

    /** send 失败时刻(1Hz 重 arm 判定用; 0=健康) */
    public long downAtMs() { return mDownAtMs; }
    public long sentHead() { return mSentHead; }   // P3.1 案A 方案B: binder 探活双信号用

    // —— 头侧(ImuUsb 线程调): 从 mSharedImuSink 第二消费者分支进入 ——
    // hot path: 手工 LE 写偏移→send; 无 String/format/装箱/迭代器, 零分配。
    public void onHeadPose(float x, float y, float z, float w) {
        if (!mArmed || mHeadPkt == null) return;
        byte[] b = mHeadBuf;
        b[0] = XrFrame.MAGIC_HEAD;
        b[1] = XrFrame.VER;
        XrFrame.putU16(b, 2, mHeadSock != null ? XrFrame.FLAG_IMU_RUNNING : 0);
        XrFrame.putU32(b, 4, mHeadSeq++);
        XrFrame.putU32(b, 8, (int) android.os.SystemClock.uptimeMillis());
        XrFrame.putF32(b, 12, x);
        XrFrame.putF32(b, 16, y);
        XrFrame.putF32(b, 20, z);
        XrFrame.putF32(b, 24, w);
        // [28..31] 保留 0(预分配后从未写非 0)
        try {
            mHeadSock.send(mHeadPkt);
            mSentHead++;
            mLastHeadMs = android.os.SystemClock.uptimeMillis();
        } catch (Throwable t) {
            mErr++;
            if (mDownAtMs == 0) mDownAtMs = android.os.SystemClock.uptimeMillis();
        }
    }

    // —— 柄侧(GATT binder 线程调): VrController.Listener 四方法(P2 预留不发送) ——
    @Override public void onPose(float[] quat) { mPadSeq++; }   // 'P' 帧 P4 起组帧发送
    @Override public void onButton(int bit, boolean down) { mEvtSeq++; }
    @Override public void onTouch(int x, int y, boolean contact) { }
    @Override public void onState(String s) { }                 // 连接态不进桥(§5.2)

    /** P10: 原始 20B 帧直通到 runtime(127.0.0.1:42431)。
     *
     * 这里是纯搬运: 不做任何解析, 因为融合在 C 侧(cv10_ctrl_fusion.c)做,
     * 它需要 accel/mag 的原始 int16 计数。
     * hot path 零分配(复用 mRawBuf/mRawPkt), 与头侧 onHeadPose 同级要求。
     * 会话门控与 head 一致: 未 arm 时静默丢弃, 不让 GATT 线程做无用 syscall。 */
    @Override
    public void onRawFrame(byte[] frame, int len) {
        if (!mArmed || mRawPkt == null || len != 20) return;
        try {
            System.arraycopy(frame, 0, mRawBuf, 0, 20);
            mPadSock.send(mRawPkt);
            mSentRaw++;
        } catch (Throwable t) {
            mErr++;
            if (mDownAtMs == 0) mDownAtMs = android.os.SystemClock.uptimeMillis();
        }
    }

    // —— 诊断: 只读快照, xrstate 用(§5.2) ——
    public void dumpDiag(StringBuilder sb) {
        sb.append("armed=").append(mArmed)
                .append(" sentHead=").append(mSentHead)
                .append(" sentEvt=").append(mSentEvt)
                .append(" sentRaw=").append(mSentRaw)
                .append(" padSeq=").append(mPadSeq)
                .append(" err=").append(mErr)
                .append(" down=").append(mDownAtMs > 0 ? "yes" : "no")
                .append(" lastHeadMsAgo=")
                .append(mLastHeadMs > 0 ? android.os.SystemClock.uptimeMillis() - mLastHeadMs : -1);
    }
}
