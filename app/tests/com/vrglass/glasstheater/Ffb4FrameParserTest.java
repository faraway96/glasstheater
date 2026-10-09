package com.vrglass.glasstheater;

import java.util.Arrays;

/**
 * DEV-T2 单元测试:Ffb4FrameParser(自 VrController.onFrame 抽取的 FFB4 20B 手柄帧解析)。
 * 目的=钉住抽取前后的解析行为(同输入同输出):
 *   短帧/空帧防御 · 首帧姿态路 · 按键沿 · 触摸沿+25ms 节流 · 电量透出 ·
 *   诊断快照换算 · 轴向预设重映射 · 倾斜低通 · dt<8ms 节流 · 启动零偏采样 · CAL_LOG 串。
 * 纯 JVM:parser 零 android 依赖, 时钟由测试注入 nowMs。
 */
public class Ffb4FrameParserTest {
    private static final float RAD2DEG = 180f / (float) Math.PI;
    private static int sSeq = 0;

    public static void main(String[] a) {
        boundaryFrames();
        firstFrameAndAttitude();
        keyEdges();
        touchEdgeAndThrottle();
        batteryAndShortVariants();
        diagnosticSnapshot();
        axisPresets();
        poseThrottle();
        biasSampling();
        calLogOffOn();

        System.exit(T.summary("Ffb4FrameParserTest"));
    }

    /* ---- 帧构造(格式见 Ffb4FrameParser 头注) ---- */
    private static byte[] frame(int keys, int ax, int ay, int az, int gx, int gy, int gz,
                                int tx, int ty, int batt, int cnt) {
        byte[] b = new byte[20];
        b[0] = (byte) keys;
        b[1] = (byte) (sSeq++ & 0xff);
        put16(b, 2, ax); put16(b, 4, ay); put16(b, 6, az);
        put16(b, 8, gx); put16(b, 10, gy); put16(b, 12, gz);
        b[14] = 0x55;                       // [14]=未知噪声
        b[15] = (byte) tx; b[16] = (byte) ty;
        b[17] = (byte) batt;
        b[18] = (byte) ((cnt >> 8) & 0xff); b[19] = (byte) (cnt & 0xff);   // BE16
        return b;
    }

    private static void put16(byte[] b, int off, int v) {
        b[off] = (byte) v; b[off + 1] = (byte) (v >> 8);   // int16 LE
    }

    private static void parse(byte[] b, Ffb4FrameParser.ParserState st, long nowMs,
                              Ffb4FrameParser.Out out) {
        Ffb4FrameParser.parse(b, st, nowMs, out);
    }

    /** F1 边界帧: null/空/13B → 不崩且无任何输出事件 */
    private static void boundaryFrames() {
        Ffb4FrameParser.ParserState st = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out out = new Ffb4FrameParser.Out();
        parse(null, st, 1000, out);
        T.ok("F1 null 帧不崩且无输出", !out.hasTouch && !out.hasBattery && !out.poseReady
                && out.keysChanged == 0 && out.calLog == null && !out.biasJustDone);
        parse(new byte[0], st, 1001, out);
        T.ok("F1 空帧不崩且无输出", !out.hasTouch && !out.hasBattery && !out.poseReady);
        parse(new byte[13], st, 1002, out);
        T.ok("F1 13B 短帧不崩且无输出", !out.hasTouch && !out.hasBattery && !out.poseReady);
        T.ok("F1 短帧不污染按键沿参考", st.mPrevKeys == -1 && st.mPrevTs == 0);
    }

    /** F2 首帧: poseReady(恒等通知路径) + 倾斜初始化(ay=1g → roll=180°, pitch=0) + 电量透出 */
    private static void firstFrameAndAttitude() {
        Ffb4FrameParser.ParserState st = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out out = new Ffb4FrameParser.Out();
        byte[] f = frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 57, 1);
        parse(f, st, 1000, out);
        T.ok("F2 首帧 poseReady", out.poseReady);
        T.ok("F2 首帧无按键沿(mPrevKeys=-1)", out.keysChanged == 0);
        T.ok("F2 首帧无触摸(0,0 哨兵)", !out.hasTouch);
        T.ok("F2 电量透出 pct=57", out.hasBattery && out.batteryPct == 57);
        T.close("F2 倾斜初始化 roll=180°", st.mTiltRoll, 180f, 0.5f);
        T.close("F2 倾斜初始化 pitch=0", st.mTiltPitch, 0f, 0.5f);
        T.ok("F2 回正参考=首帧姿态", st.mPitch0 == st.mTiltPitch && st.mRoll0 == st.mTiltRoll);
        T.ok("F2 磁航向初始化且=0", st.mYawInit && st.mYawAbs == 0f && st.mYaw0 == 0f);
        T.close("F2 诊断快照 accelY=1g", VrController.sAccelG[1], 1f, 1e-4f);
    }

    /** F3 按键沿: 按下/释放/无变化/多键同帧(keysChanged 位掩码 + keys 新电平) */
    private static void keyEdges() {
        Ffb4FrameParser.ParserState st = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out out = new Ffb4FrameParser.Out();
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 1), st, 1000, out);   // 首帧
        parse(frame(0xC1, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 2), st, 1010, out);   // 扳机按下
        T.ok("F3 扳机按下沿 bit0", out.keysChanged == 0x01 && (out.keys & 0x01) != 0);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 3), st, 1020, out);   // 释放
        T.ok("F3 扳机释放沿 bit0 电平=0", out.keysChanged == 0x01 && (out.keys & 0x01) == 0);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 4), st, 1030, out);   // 无变化
        T.ok("F3 无变化无沿", out.keysChanged == 0);
        parse(frame(0xD6, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 5), st, 1040, out);   // bit1+bit2+bit4 同帧
        T.ok("F3 多键同帧沿=bit1|bit2|bit4", out.keysChanged == 0x16);
        T.ok("F3 Home(bit4) 电平置位且在沿内", (out.keys & 0x10) != 0 && (out.keysChanged & 0x10) != 0);
    }

    /** F4 触摸: 接触沿必发 / <2px 抖动不发 / 25ms 节流 / 抬手(0,0) 沿 */
    private static void touchEdgeAndThrottle() {
        Ffb4FrameParser.ParserState st = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out out = new Ffb4FrameParser.Out();
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 1), st, 1000, out);
        T.ok("F4 初始(0,0) 无触摸事件", !out.hasTouch);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 100, 50, 50, 2), st, 1010, out);
        T.ok("F4 落笔沿必发 contact=1 @100,50",
                out.hasTouch && out.touchContact && out.touchX == 100 && out.touchY == 50);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 101, 50, 50, 3), st, 1020, out);
        T.ok("F4 1px 抖动(<2) 不发", !out.hasTouch);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 102, 50, 50, 4), st, 1030, out);
        T.ok("F4 累计 2px 仍<阈值 不发且 25ms 未到", !out.hasTouch);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 150, 50, 50, 5), st, 1060, out);
        T.ok("F4 移动≥2px 且距上次≥25ms → 发",
                out.hasTouch && out.touchX == 150 && out.touchContact);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 152, 50, 50, 6), st, 1070, out);
        T.ok("F4 25ms 内移动被节流", !out.hasTouch);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 7), st, 1080, out);
        T.ok("F4 抬手(0,0) 接触沿必发 contact=0", out.hasTouch && !out.touchContact);
    }

    /** F5 帧长变体: 17B(无电量)/19B(有电量)/16B(无触摸) 全不崩 */
    private static void batteryAndShortVariants() {
        Ffb4FrameParser.ParserState st = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out out = new Ffb4FrameParser.Out();
        parse(Arrays.copyOf(frame(0xC0, 0, 32650, 0, 0, 0, 0, 30, 40, 85, 1), 17), st, 1000, out);
        T.ok("F5 17B 有触摸无电量", out.hasTouch && !out.hasBattery);
        parse(Arrays.copyOf(frame(0xC0, 0, 32650, 0, 0, 0, 0, 31, 40, 85, 2), 19), st, 1010, out);
        T.ok("F5 19B 电量透出=85(触摸微移<2px 无沿)", out.hasBattery && out.batteryPct == 85 && !out.hasTouch);
        parse(Arrays.copyOf(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 85, 3), 16), st, 1020, out);
        T.ok("F5 16B 无触摸无电量且姿态照走", !out.hasTouch && !out.hasBattery && out.poseReady);
    }

    /** F6 诊断快照: [8..13] 计数×量程 → dps, 加计 → g(零偏未就绪时 sBiasDps 不写) */
    private static void diagnosticSnapshot() {
        Ffb4FrameParser.ParserState st = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out out = new Ffb4FrameParser.Out();
        parse(frame(0xC0, 0, 0, 32650, 1000, 2000, 3000, 0, 0, 50, 1), st, 1000, out);
        T.close("F6 gyroX=1000 计数换算 dps", VrController.sGyroDps[0],
                1000 * VrController.GYRO_DPS_PER_LSB, 0.05f);
        T.close("F6 gyroY=2000 计数换算 dps", VrController.sGyroDps[1],
                2000 * VrController.GYRO_DPS_PER_LSB, 0.05f);
        T.close("F6 gyroZ=3000 计数换算 dps", VrController.sGyroDps[2],
                3000 * VrController.GYRO_DPS_PER_LSB, 0.05f);
        T.close("F6 accelZ=1g", VrController.sAccelG[2], 1f, 1e-4f);
    }

    /** F7 轴向贴片预设: 预设 4(x/z 反号) 与 预设 1(y↔x, z 取反) 重映射; 测毕恢复 0 */
    private static void axisPresets() {
        int saved = VrController.AXIS_PRESET;
        try {
            Ffb4FrameParser.ParserState st = new Ffb4FrameParser.ParserState();
            Ffb4FrameParser.Out out = new Ffb4FrameParser.Out();
            VrController.AXIS_PRESET = 4;
            parse(frame(0xC0, 0, 0, 0, 1000, 0, 3000, 0, 0, 50, 1), st, 1000, out);
            T.ok("F7 预设4: x/z 反号 y 不变",
                    Math.abs(VrController.sGyroDps[0] + 1000 * VrController.GYRO_DPS_PER_LSB) < 0.05f
                            && Math.abs(VrController.sGyroDps[1]) < 0.05f
                            && Math.abs(VrController.sGyroDps[2] + 3000 * VrController.GYRO_DPS_PER_LSB) < 0.05f);
            VrController.AXIS_PRESET = 1;
            parse(frame(0xC0, 0, 0, 0, 1000, 2000, 3000, 0, 0, 50, 2), st, 1010, out);
            T.ok("F7 预设1: (gy,gx,-gz) 重映射",
                    Math.abs(VrController.sGyroDps[0] - 2000 * VrController.GYRO_DPS_PER_LSB) < 0.05f
                            && Math.abs(VrController.sGyroDps[1] - 1000 * VrController.GYRO_DPS_PER_LSB) < 0.05f
                            && Math.abs(VrController.sGyroDps[2] + 3000 * VrController.GYRO_DPS_PER_LSB) < 0.05f);
        } finally {
            VrController.AXIS_PRESET = saved;
        }
        T.ok("F7 AXIS_PRESET 已恢复 0", VrController.AXIS_PRESET == 0);
    }

    /** F9 pose 节流: 首帧必发 / dt<8ms 抑制 / dt>=8ms 放行 */
    private static void poseThrottle() {
        Ffb4FrameParser.ParserState st = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out out = new Ffb4FrameParser.Out();
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 1), st, 1000, out);
        T.ok("F9 首帧 poseReady", out.poseReady);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 2), st, 1004, out);
        T.ok("F9 dt=4ms <8 抑制", !out.poseReady);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 3), st, 1012, out);
        T.ok("F9 dt=8ms 放行", out.poseReady);
    }

    /** F10 启动零偏: 被移动帧重置采样 / 150 帧静止完成 / 完成后 gyro 诊断≈0 / 完成沿仅一帧 */
    private static void biasSampling() {
        Ffb4FrameParser.ParserState st = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out out = new Ffb4FrameParser.Out();
        float k = VrController.GYRO_DPS_PER_LSB * (float) Math.PI / 180f;   // 与 parser 同式
        parse(frame(0xC0, 0, 32650, 0, 1000, 0, 0, 0, 0, 50, 0), st, 900, out);
        T.ok("F10 大幅移动帧不完成采样且不崩", !out.biasJustDone && !st.mBiasDone);
        boolean doneSeen = false;
        long now = 1000;
        for (int i = 0; i < 150; i++) {
            parse(frame(0xC0, 0, 32650, 0, 10, 0, 0, 0, 0, 50, i), st, now, out);
            if (out.biasJustDone) doneSeen = true;
            now += 10;
        }
        T.ok("F10 第 150 帧完成采样(恰一次)", doneSeen && st.mBiasDone && st.mBiasN == 150);
        T.close("F10 零偏=10 计数均值(rad/s)", st.mBiasGx, 10 * k, 1e-6f);
        // 诊断快照写入点在零偏采样判定之前(原版同序): 完成帧当帧不写 sBiasDps, 次帧起同步
        parse(frame(0xC0, 0, 32650, 0, 10, 0, 0, 0, 0, 50, 151), st, now, out);
        T.ok("F10 完成后无重复完成沿", !out.biasJustDone);
        T.close("F10 次帧起 sBiasDps 同步(dps)", VrController.sBiasDps[0],
                st.mBiasGx * RAD2DEG, 1e-3f);
        // 诊断快照语义=未扣零偏原始 dps(gyro 区实测为磁力计), 零偏扣除只作用于姿态链路:
        T.close("F10 快照仍为未扣零偏原始值", VrController.sGyroDps[0],
                10 * VrController.GYRO_DPS_PER_LSB, 0.01f);
    }

    /** F11 CAL_LOG: 默认关不出串; 开时拼好标定串由调用方直发(测毕恢复) */
    private static void calLogOffOn() {
        Ffb4FrameParser.ParserState st = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out out = new Ffb4FrameParser.Out();
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 1), st, 1000, out);
        T.ok("F11 CAL_LOG 默认关: calLog=null", out.calLog == null);
        boolean saved = VrController.CAL_LOG;
        try {
            VrController.CAL_LOG = true;
            parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 2), st, 1010, out);
            T.ok("F11 CAL_LOG 开: 串以 ts= 起头含 g=/a= 段",
                    out.calLog != null && out.calLog.startsWith("ts=")
                            && out.calLog.contains(" g=") && out.calLog.contains(" a="));
        } finally {
            VrController.CAL_LOG = saved;
        }
        T.ok("F11 CAL_LOG 已恢复 false", !VrController.CAL_LOG);
    }
}
