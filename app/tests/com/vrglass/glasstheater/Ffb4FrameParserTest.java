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
        frameCountDt();
        tiltCompensatedYaw();
        biasRetired();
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
                && out.keysChanged == 0 && out.calLog == null);   // T3: biasJustDone 已随零偏退役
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

    /** F6 诊断快照: [8..13] 计数×量程 → dps, 加计 → g(T3: bias 通道已退役恒零) */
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

    /** F9 pose 节流(计数 dt 域, T2 对齐): 首帧恒发 / 计数小间隔(<8ms)抑制 / 计数间隔 ≥8ms 放行 */
    private static void poseThrottle() {
        Ffb4FrameParser.ParserState st = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out out = new Ffb4FrameParser.Out();
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 1), st, 1000, out);
        T.ok("F9 首帧 poseReady", out.poseReady);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 2), st, 1004, out);
        T.ok("F9 计数域 diff=1 tick(≈0.01ms)<8 抑制(uptime 4ms 不再进 dt)", !out.poseReady);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 900), st, 1012, out);
        T.ok("F9 计数域 diff=898 tick(≈9.02ms)≥8 放行", out.poseReady);
    }

    /**
     * T2(DEV-HANDLE-1)帧计数 dt 四联:
     * ①连续帧 dt 精确= tick 差(100Hz=996 / 50Hz=2002);②回绕序列(65530→2)unwrap 正确;
     * ③大间隔帧对(>16384 tick)丢帧对(无 pose)且次帧恢复;④uptime 注入 ±5ms 抖动不影响 dt 输出。
     * 附⑤: 8ms 门语义对齐(796 tick=7.99ms 拦 / 797 tick=8.00ms 放)。
     * dt 值经包内可见 mDtTicks 直接断言(与旧 F10 断 mBiasGx 同风格)。
     */
    private static void frameCountDt() {
        // ① 100Hz: 首帧只立基准 → 次帧 diff=996 tick(dt=10.000ms)且 poseReady
        Ffb4FrameParser.ParserState st = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out out = new Ffb4FrameParser.Out();
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 1000), st, 5000, out);
        T.ok("T2① 首帧只立基准(mPrevCnt=1000, 无 dt)",
                st.mPrevCnt == 1000 && st.mDtTicks == 0 && out.poseReady);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 1996), st, 5010, out);
        T.ok("T2① 100Hz: diff=996 tick 且 poseReady(dt=10.0ms)", st.mDtTicks == 996 && out.poseReady);
        // ① 50Hz 序列: diff=2002 tick(dt=20.1ms)
        Ffb4FrameParser.ParserState s5 = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out o5 = new Ffb4FrameParser.Out();
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 3000), s5, 6000, o5);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 5002), s5, 6020, o5);
        T.ok("T2① 50Hz: diff=2002 tick(dt=20.1ms)且 poseReady",
                s5.mDtTicks == 2002 && o5.poseReady);
        // ② 回绕: 65530 → 2 → 圆环差 8(≈0.08ms…<8ms 被窄门拦, 但 unwrap 值必为 8)
        Ffb4FrameParser.ParserState sw = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out ow = new Ffb4FrameParser.Out();
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 65530), sw, 7000, ow);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 2), sw, 7010, ow);
        T.ok("T2② 回绕 65530→2 unwrap=8 tick", sw.mDtTicks == 8);
        // ③ 丢帧保护: |diff|=16385>16384 → 本帧对无 pose 且只立基准;次帧恢复
        Ffb4FrameParser.ParserState sd = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out od = new Ffb4FrameParser.Out();
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 100), sd, 8000, od);
        T.ok("T2③ 基准帧 poseReady", od.poseReady);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 100 + 16385), sd, 8165, od);
        T.ok("T2③ |diff|=16385>16384 → 丢帧对(无 pose, mDtTicks=0)",
                !od.poseReady && sd.mDtTicks == 0);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 100 + 16385 + 996), sd, 8175, od);
        T.ok("T2③ 次帧恢复(996 tick → poseReady)", sd.mDtTicks == 996 && od.poseReady);
        // ④ uptime 抖动: 同计数差(996), nowMs ±5ms → mDtTicks 与 pose 行为完全一致
        Ffb4FrameParser.ParserState sj = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out oj = new Ffb4FrameParser.Out();
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 8000), sj, 9000, oj);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 8000 + 996), sj, 9005, oj);   // +5ms 抖动
        Ffb4FrameParser.ParserState sj2 = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out oj2 = new Ffb4FrameParser.Out();
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 8000), sj2, 9000, oj2);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 8000 + 996), sj2, 8995, oj2); // −5ms 抖动
        T.ok("T2④ uptime ±5ms 抖动: mDtTicks 均=996 且 pose 行为一致",
                sj.mDtTicks == 996 && sj2.mDtTicks == 996 && oj.poseReady && oj2.poseReady);
        // ⑤ 8ms 门语义对齐(计数域换算): 796 tick=7.9918ms 拦 / 797 tick=8.0018ms 放
        Ffb4FrameParser.ParserState sg = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out og = new Ffb4FrameParser.Out();
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 1), sg, 9500, og);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 1 + 796), sg, 9508, og);
        T.ok("T2⑤ 796 tick=7.99ms <8 抑制", !og.poseReady);
        parse(frame(0xC0, 0, 32650, 0, 0, 0, 0, 0, 0, 50, 1 + 796 + 797), sg, 9524, og);
        T.ok("T2⑤ 797 tick=8.00ms 放行", sg.mDtTicks == 797 && og.poseReady);
    }

    /**
     * T1(DEV-HANDLE-1)磁航向倾斜补偿改用平滑倾斜 — 黄金钉(期望值公式独立复算):
     * ① 静止 45° 倾斜帧流(ax=+23082, ay=-23082, az=0, 磁 m=(1000,0,0)) → yaw 解析解:
     *    up=(sin45,-cos45,0) → e=up×(0,0,-1)=(cos45,sin45) → mh=+707.1;
     *    azn=0 ⇒ north 竖直(0,0,-1), 磁无竖直分量 ⇒ mn=0 → yaw=atan2(+,0)=+90°。
     *    60 帧后 |mYawAbs-90|≤1e-3;另含「平放(ay=+1g)起步→45°」收敛相(非平凡路径同锚)。
     * ② 运动加速度污染(az 叠加 ∓0.25g 抖动 3 帧, 后回静止):
     *    旧实现(瞬时 axn/ayn/azn 重建)期望在测试内按旧式复算 + 同款 yaw 低通 0.25;
     *    新实现(平滑倾斜重建)峰偏移由 parser 实测。断言: 新峰偏移 < 30%·旧峰偏移(任务书阈值),
     *    且旧峰偏移>3°(扰动有效性)。偏移=扰动帧期间 max|yaw-90°|(恢复段不计)。
     */
    private static void tiltCompensatedYaw() {
        // ①a 静止 45° 帧流(100Hz 计数)
        Ffb4FrameParser.ParserState st = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out out = new Ffb4FrameParser.Out();
        long now = 10000;
        for (int i = 0; i < 60; i++) {
            parse(frame(0xC0, 23082, -23082, 0, 1000, 0, 0, 0, 0, 50, 4000 + 996 * i), st, now, out);
            now += 10;
        }
        T.close("T1① 静止 45°: 60 帧 yaw 收敛解析解 90°(±1e-3)", st.mYawAbs, 90f, 1e-3f);
        // ①b 平放起步(ay=+1g → yaw=-90)再 45°: 验证低通收敛(0.75^60·180≈5e-6)
        Ffb4FrameParser.ParserState s2 = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out o2 = new Ffb4FrameParser.Out();
        now = 20000;
        for (int i = 0; i < 5; i++) {
            parse(frame(0xC0, 0, 32650, 0, 1000, 0, 0, 0, 0, 50, 4000 + 996 * i), s2, now, o2);
            now += 10;
        }
        for (int i = 0; i < 60; i++) {
            parse(frame(0xC0, 23082, -23082, 0, 1000, 0, 0, 0, 0, 50, 4000 + 996 * (5 + i)), s2, now, o2);
            now += 10;
        }
        T.close("T1① 平放起步 60 帧 yaw 收敛 90°(±1e-3)", s2.mYawAbs, 90f, 1e-3f);

        // ② 污染对比: 10 帧静止 45° 基准 → 3 污染帧(az=-8162,+8162,+8162) → 10 恢复帧
        int[] azDist = {-8162, 8162, 8162};
        Ffb4FrameParser.ParserState sn = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out on = new Ffb4FrameParser.Out();
        now = 30000;
        for (int i = 0; i < 10; i++) {
            parse(frame(0xC0, 23082, -23082, 0, 1000, 0, 0, 0, 0, 50, 4000 + 996 * i), sn, now, on);
            now += 10;
        }
        float baseN = sn.mYawAbs;
        float peakN = 0f;
        for (int i = 0; i < 3; i++) {
            parse(frame(0xC0, 23082, -23082, azDist[i], 1000, 0, 0, 0, 0, 50, 4000 + 996 * (10 + i)),
                    sn, now, on);
            float dev = Math.abs(sn.mYawAbs - baseN);
            if (dev > peakN) peakN = dev;
            now += 10;
        }
        // 旧实现复算(已删代码的旧式: e/n 由瞬时 axn/ayn/azn 直建; yaw 低通 0.25/回绕同款)
        float axG = 23082f / VrController.ACCEL_LSB_PER_G;
        float ayG = -23082f / VrController.ACCEL_LSB_PER_G;
        float yawLp = 90f;   // 静止 45° 解析解基准
        float peakO = 0f;
        for (int i = 0; i < 3; i++) {
            float azG = azDist[i] / VrController.ACCEL_LSB_PER_G;
            float an = (float) Math.sqrt(axG * axG + ayG * ayG + azG * azG);
            float axn = axG / an, ayn = ayG / an, azn = azG / an;
            float ex = -ayn, ey = axn;
            float en = (float) Math.sqrt(ex * ex + ey * ey);
            ex /= en; ey /= en;
            float nx = ey * azn;   // mn 只吃 nx(m=(1000,0,0))
            float target = (float) Math.toDegrees(Math.atan2(1000f * ex, 1000f * nx));
            float d = target - yawLp;
            if (d > 180f) d -= 360f;
            if (d < -180f) d += 360f;
            yawLp += 0.25f * d;
            float dev = Math.abs(yawLp - 90f);
            if (dev > peakO) peakO = dev;
        }
        T.ok("T1② 旧实现污染峰偏移>3°(扰动有效性, 实测=" + peakO + "°)", peakO > 3f);
        T.ok("T1② 新实现峰偏移<30%·旧(" + peakN + "° vs " + peakO + "°)", peakN < 0.30f * peakO);
    }

    /**
     * F10(DEV-HANDLE-1 T3 改写)「静止零偏」退役回归钉:
     * [8..13] 实为三轴磁力计(docs/优化清单 §0 定案), 「陀螺零偏」语义不成立且扣减值无任何
     * 消费者——mBias* 七字段/BIAS_FRAMES/BIAS_MOVE_LSB/out.biasJustDone/sBiasDps 写点已于本批删除。
     * 用原 F10 输入序列钉住退役事实: ①姿态输出与删除前逐位一致(死代码实证, IEEE754 位型对照,
     * 基线采集自删除前 HEAD d06eafc, md5 092f919b9aca804153355ac134bd709b);
     * ②退役诊断通道 sBiasDps 恒零(getImuSnapshot 3 参签名保守保留, bias 位填零)。
     * (不再有零偏完成沿可断言——out.biasJustDone/mBiasDone 字段已删, 引用即编译失败。)
     */
    private static void biasRetired() {
        Ffb4FrameParser.ParserState st = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out out = new Ffb4FrameParser.Out();
        // 序列A: 大幅移动帧 + 150 静止帧 + 收尾帧(旧实现会在第 150 帧完成采样并扣减)
        parse(frame(0xC0, 0, 32650, 0, 1000, 0, 0, 0, 0, 50, 0), st, 900, out);
        T.ok("F10 移动帧位型=删除前基准(pitch:-0.0 roll:180 yaw:-90)",
                Float.floatToIntBits(st.mTiltPitch) == 0x80000000
                        && Float.floatToIntBits(st.mTiltRoll) == 0x43340000
                        && Float.floatToIntBits(st.mYawAbs) == 0xc2b40000);
        long now = 1000;
        for (int i = 0; i < 150; i++) {
            parse(frame(0xC0, 0, 32650, 0, 10, 0, 0, 0, 0, 50, i), st, now, out);
            now += 10;
        }
        T.ok("F10 150 静止帧后位型=删除前基准(退役无行为变化)",
                Float.floatToIntBits(st.mTiltPitch) == 0x00000000
                        && Float.floatToIntBits(st.mTiltRoll) == 0x43340000
                        && Float.floatToIntBits(st.mYawAbs) == 0xc2b40000);
        parse(frame(0xC0, 0, 32650, 0, 10, 0, 0, 0, 0, 50, 151), st, now, out);
        T.ok("F10 收尾帧位型仍=删除前基准",
                Float.floatToIntBits(st.mTiltPitch) == 0x00000000
                        && Float.floatToIntBits(st.mTiltRoll) == 0x43340000
                        && Float.floatToIntBits(st.mYawAbs) == 0xc2b40000);
        // 序列B(30 帧 60° 仰姿态): 对照删除前 pitch=0xc1efff84 roll=0x43340000
        Ffb4FrameParser.ParserState s2 = new Ffb4FrameParser.ParserState();
        Ffb4FrameParser.Out o2 = new Ffb4FrameParser.Out();
        long now2 = 5000;
        for (int i = 0; i < 30; i++) {
            parse(frame(0xC0, 0, 28276, 16325, 0, 1000, 0, 0, 0, 50, i), s2, now2, o2);
            now2 += 10;
        }
        T.ok("F10 60° 仰姿态序列位型=删除前基准",
                Float.floatToIntBits(s2.mTiltPitch) == 0xc1efff84
                        && Float.floatToIntBits(s2.mTiltRoll) == 0x43340000);
        // 退役诊断通道: 写点已删, 恒零(壳保留为不动 getImuSnapshot 3 参签名/测试页显示位)
        T.ok("F10 sBiasDps 退役通道恒零",
                VrController.sBiasDps[0] == 0f && VrController.sBiasDps[1] == 0f
                        && VrController.sBiasDps[2] == 0f);
        float[] g3 = new float[3], b3 = new float[3], a3 = new float[3];
        VrController.getImuSnapshot(g3, b3, a3);
        T.ok("F10 getImuSnapshot bias 位恒零(3 参签名保留)", b3[0] == 0f && b3[1] == 0f && b3[2] == 0f);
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
