package com.vrglass.glasstheater.xr;

/**
 * DES-07 §4.3: UDP 桥二进制定长帧协议——单一来源定义(壳侧 xr/XrFrame.java 常量 + 本类注释帧表;
 * runtime 侧 cv10 驱动逐字节对齐)。全部小端(LE); 版本字节 ver=1。
 *
 * 头帧 'I'(32B, 127.0.0.1:42430, 壳→runtime 严格单向, ≈200Hz):
 *   [0]u8 magic='I'(0x49)  [1]u8 ver=1  [2..3]u16 flags(bit0=IMU 在跑)
 *   [4..7]u32 seq  [8..11]u32 tMs(uptimeMillis)  [12..27]f32x4 qx,qy,qz,qw  [28..31]保留0
 *
 * 柄姿态帧 'P'(32B, 127.0.0.1:42431, 同布局, magic='P'(0x50)):
 *   f32x4 = VrController.Listener.onPose 的 {x,y,z,w}。无角速度字段(诚实边界, docs/00 §5.1)。
 *
 * 柄事件帧 'E'(16B, 127.0.0.1:42431, 事件驱动):
 *   [0]u8 magic='E'(0x45) [1]u8 ver=1 [2..3]u16 seq [4..7]u32 tMs
 *   [8]u8 kind(0=按键 1=触点 2=电量) [9]u8 kind0:bit / kind1:touchX / kind2:0
 *   [10]u8 kind0:down / kind1:touchY / kind2:batteryPct(0xFF=未知) [11]u8 kind1:contact 其余0
 *   [12..15]保留0
 *
 * P2 批(DES-07 §6 P2): 仅 'I' 头帧实发; 'P'/'E' 字段预留不发送(P4 打开)。
 * 本类只含常量与纯函数(手工 LE 写偏移), 禁 lambda 不适用; 无任何可变 static 字段。
 */
public final class XrFrame {
    /** 头帧端口(壳→runtime 单向; P1 netstat 无冲突【待验证】项, 冲突则双端常量同步改) */
    public static final int PORT_HEAD = 42430;
    /** 柄帧端口('P'/'E'; P4 启用) */
    public static final int PORT_PAD = 42431;

    public static final byte MAGIC_HEAD = (byte) 'I';   // 0x49
    public static final byte MAGIC_PAD = (byte) 'P';    // 0x50
    public static final byte MAGIC_EVT = (byte) 'E';    // 0x45

    public static final byte VER = 1;

    public static final int HEAD_LEN = 32;
    public static final int PAD_LEN = 32;
    public static final int EVT_LEN = 16;

    /** 头帧 flags bit0 = IMU 在跑 */
    public static final int FLAG_IMU_RUNNING = 1;

    /** 桥协议版本号(XR_PREPARE/握手再校验用; 不匹配=拒绝进入 reason=4, DES-07 §4.3) */
    public static final int PROTOCOL_VERSION = 1;

    private XrFrame() { }

    /** 小端写 u16(手工位移, Ffb4FrameParser.le16 同风格, 零分配) */
    public static void putU16(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xff);
        b[off + 1] = (byte) ((v >>> 8) & 0xff);
    }

    /** 小端写 u32 */
    public static void putU32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xff);
        b[off + 1] = (byte) ((v >>> 8) & 0xff);
        b[off + 2] = (byte) ((v >>> 16) & 0xff);
        b[off + 3] = (byte) ((v >>> 24) & 0xff);
    }

    /** 小端写 f32(Float.floatToIntBits 直拷, 无十进制往返) */
    public static void putF32(byte[] b, int off, float v) {
        putU32(b, off, Float.floatToIntBits(v));
    }
}
