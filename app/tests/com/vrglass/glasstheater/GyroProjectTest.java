package com.vrglass.glasstheater;

/**
 * DEV-CMDPAD(A) 黄金用例:PointerProjector(自 GlassService.handlePose/mGazeSink 抽取的
 * 陀螺→2D 投影,VER-02 §2.4 接缝)。目的=钉住抽取前后行为(同输入同输出)+用户原话
 * 「验证算法正确性」: 已知朝向 → 2D 坐标的方向正确性/单调性/线性/钳位边界。
 * 数值容差 ±2%(线性黄金值);中心/钳位边界为精确断言。纯 JVM 零 android 依赖。
 *
 * 黄金值推导(S=1600, K=22): fx=800+roll·22, fy=800−pitch·22;
 * 默认开关 invertX=0 / invertY=1(2026-10-08 实测上下反转,与 GlassService 同缺省)。
 */
public class GyroProjectTest {
    private static final int S = 1600;
    private static final float K = 22f;

    public static void main(String[] a) {
        centerAndPurity();
        rollDirectionAndLinearity();
        pitchDirectionDefaultInvert();
        invertMirroring();
        clampBoundary();
        gazeProjection();
        System.exit(T.summary("GyroProjectTest"));
    }

    /** G1 居中不变性:零朝向 → 精确屏中心,且与 K/开关取值无关;纯函数无漂移(重调逐位同) */
    private static void centerAndPurity() {
        float[] o = new float[2];
        PointerProjector.project(0f, 0f, S, K, 0, 1, o);
        T.close("G1 居中 x=800", o[0], 800f, 1e-5f);
        T.close("G1 居中 y=800", o[1], 800f, 1e-5f);
        PointerProjector.project(0f, 0f, S, 137f, 1, 0, o);   // 换 K/开关仍居中
        T.close("G1 居中与 K/开关无关 x", o[0], 800f, 1e-5f);
        T.close("G1 居中与 K/开关无关 y", o[1], 800f, 1e-5f);
        float[] o2 = new float[2];
        PointerProjector.project(17f, -23f, S, K, 0, 1, o);
        PointerProjector.project(17f, -23f, S, K, 0, 1, o2);  // 纯函数:同输入两次逐位同
        T.closeVec("G1 纯函数无隐藏状态", o, o2, 0f);
    }

    /** G2/G3 右倾方向与线性:roll+ → x+(右倾右移);x=800+22·roll(±2%);单调;纵向不动 */
    private static void rollDirectionAndLinearity() {
        float[] o10 = new float[2], o30 = new float[2], o0 = new float[2];
        PointerProjector.project(0f, 0f, S, K, 0, 1, o0);
        PointerProjector.project(0f, 10f, S, K, 0, 1, o10);
        PointerProjector.project(0f, 30f, S, K, 0, 1, o30);
        T.close("G2 roll=30 → x=1460(±2%)", o30[0], 800f + 30f * K, 0.02f * (800f + 30f * K));
        T.close("G2 roll=30 → y 不动=800", o30[1], 800f, 1e-4f);
        T.ok("G3 单调 roll 0<10<30", o0[0] < o10[0] && o10[0] < o30[0]);
        T.ok("G3 纵向不随 roll 漂移", Math.abs(o10[1] - 800f) < 1e-4 && Math.abs(o30[1] - 800f) < 1e-4);
        // 线性扫描:多点 ±2% 全过(黄金线性,非仅端点)
        boolean lin = true;
        for (int r = -35; r <= 35; r += 5) {
            PointerProjector.project(0f, r, S, K, 0, 1, o10);
            float want = 800f + r * K;
            if (Math.abs(o10[0] - want) > 0.02f * Math.abs(want)) lin = false;
        }
        T.ok("G3 线性扫描 roll∈[-35,35] 步5 全 ±2%", lin);
        // 位移对称性:±roll 等距中心两侧
        PointerProjector.project(0f, -30f, S, K, 0, 1, o10);
        T.close("G3 ±30 位移对称", Math.abs(o30[0] - 800f), Math.abs(o10[0] - 800f), 1e-3f);
    }

    /** G4 pitch 方向(默认 invertY=1, 2026-10-08 实测反转语义):抬头(+pitch) → y+(十字向下);单调 */
    private static void pitchDirectionDefaultInvert() {
        float[] o0 = new float[2], o5 = new float[2], o20 = new float[2];
        PointerProjector.project(0f, 0f, S, K, 0, 1, o0);
        PointerProjector.project(5f, 0f, S, K, 0, 1, o5);
        PointerProjector.project(20f, 0f, S, K, 0, 1, o20);
        T.close("G4 pitch=20(默认反转) → y=1240(±2%)", o20[1], 800f + 20f * K, 0.02f * (800f + 20f * K));
        T.close("G4 pitch=20 → x 不动=800", o20[0], 800f, 1e-4f);
        T.ok("G4 单调 pitch 0<5<20(默认反转)", o0[1] < o5[1] && o5[1] < o20[1]);
        // invertY=0(关反转):抬头 → y−(十字向上),黄金 360
        PointerProjector.project(20f, 0f, S, K, 0, 0, o20);
        T.close("G4 invertY=0: pitch=20 → y=360(±2%)", o20[1], 800f - 20f * K, 0.02f * (800f - 20f * K));
    }

    /** G5 开关镜像:invertX/invertY 翻转 = 中心对称(位移等大反号),黄金 140/360 */
    private static void invertMirroring() {
        float[] nx = new float[2], ix = new float[2];
        PointerProjector.project(0f, 30f, S, K, 0, 1, nx);
        PointerProjector.project(0f, 30f, S, K, 1, 1, ix);
        T.close("G5 invertX=1: roll30 → x=140", ix[0], 140f, 0.02f * 140f);
        T.close("G5 x 镜像等大", Math.abs(ix[0] - 800f), Math.abs(nx[0] - 800f), 1e-3f);
        PointerProjector.project(20f, 0f, S, K, 0, 0, ix);
        T.close("G5 invertY=0: pitch20 → y=360", ix[1], 360f, 0.02f * 360f);
    }

    /** G6 钳位边界:指向屏外 → 钳 120..1480 生效(边界含等号);idempotent;gaze 路径同款 */
    private static void clampBoundary() {
        float[] o = new float[2];
        PointerProjector.project(0f, 40f, S, K, 0, 1, o);      // 800+880=1680 → 1480
        T.close("G6 roll=40 屏外 → x 钳 1480", PointerProjector.clampCoord(o[0], S), 1480f, 1e-4f);
        PointerProjector.project(0f, -40f, S, K, 0, 1, o);     // −80 → 120
        T.close("G6 roll=−40 屏外 → x 钳 120", PointerProjector.clampCoord(o[0], S), 120f, 1e-4f);
        PointerProjector.project(40f, 0f, S, K, 0, 1, o);      // 默认反转:800+880 → 1480
        T.close("G6 pitch=40(默认反转) → y 钳 1480", PointerProjector.clampCoord(o[1], S), 1480f, 1e-4f);
        T.close("G6 边界值 1480 含等号", PointerProjector.clampCoord(1480f, S), 1480f, 0f);
        T.close("G6 边界值 120 含等号", PointerProjector.clampCoord(120f, S), 120f, 0f);
        T.close("G6 边界内值不动 800", PointerProjector.clampCoord(800f, S), 800f, 0f);
        T.close("G6 幂等 clamp(clamp(x))", PointerProjector.clampCoord(PointerProjector.clampCoord(-7f, S), S), 120f, 0f);
        T.ok("G6 EDGE 常量=120(全管线单一来源)", PointerProjector.EDGE == 120);
        // 抽取前管线等价: project → (滤波位) → clamp ≡ 旧 clampf(raw,120,S-120)
        PointerProjector.project(0f, 30.909f, S, K, 0, 1, o);  // 1480/22≈30.909 恰在钳位沿
        T.close("G6 钳位沿 30.909° → 1480", PointerProjector.clampCoord(o[0], S), 1480f, 0.5f);
    }

    /** G7 projectGaze(手机陀螺仪/CmdPad 路径): yaw+ → x+, pitch+(抬头) → y−;sens 线性;钳位 */
    private static void gazeProjection() {
        float[] g = new float[2];
        PointerProjector.projectGaze(10f, 5f, S, K, 1f, g);
        T.close("G7 gaze yaw10/pitch5 → (1020,690) x", g[0], 1020f, 0.02f * 1020f);
        T.close("G7 gaze yaw10/pitch5 → (1020,690) y(抬头→y−)", g[1], 690f, 0.02f * 690f);
        PointerProjector.projectGaze(10f, 5f, S, K, 2f, g);
        T.close("G7 sens=2 线性 x=1240", g[0], 1240f, 0.02f * 1240f);
        T.close("G7 sens=2 线性 y=580", g[1], 580f, 0.02f * 580f);
        PointerProjector.projectGaze(0f, 0f, S, K, 1f, g);
        T.close("G7 gaze 居中", g[0] + g[1], 1600f, 1e-4f);
        // 方向: yaw+ → x+;pitch+ → y−(gaze 路径无反转开关,抬头即上移)
        float[] g1 = new float[2], g2 = new float[2];
        PointerProjector.projectGaze(5f, 0f, S, K, 1f, g1);
        PointerProjector.projectGaze(-5f, 5f, S, K, 1f, g2);
        T.ok("G7 方向 yaw+→x+", g1[0] > 800f);
        T.ok("G7 方向 pitch+→y−", g2[1] < g1[1] && g1[1] == 800f);
        // 钳位联动:yaw=−31 → 118 → 120(yaw=+31 → 1482 → 1480)
        PointerProjector.projectGaze(-31f, 0f, S, K, 1f, g1);
        PointerProjector.projectGaze(31f, 0f, S, K, 1f, g2);
        T.close("G7 gaze 屏外钳 120", PointerProjector.clampCoord(g1[0], S), 120f, 1e-3f);
        T.close("G7 gaze 屏外钳 1480", PointerProjector.clampCoord(g2[0], S), 1480f, 1e-3f);
    }
}
