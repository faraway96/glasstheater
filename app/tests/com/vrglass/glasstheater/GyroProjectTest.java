package com.vrglass.glasstheater;

/**
 * 黄金用例:PointerProjector(陀螺→2D 投影 + 方向/四元数纯函数, VER-02 §2.4 接缝)。
 * DEV-CMDPAD(A) 钉抽取行为;DEV-POINT 按 EXP-05 §A1.3 换切线透视模型:
 *  - G1..G6: project(倾斜源线性, 本批未动)+clampCoord——原样保留全绿;
 *  - G7(重写): projectGaze 切线透视新期望(旧线性期望见本文件历史, G10 逐字保留为 legacy 钉);
 *  - G8(新): 头系参考纯函数(fwdOfQuat/conjRotate/eulerOfDir);
 *  - G9(新): tiltToQuat(3D 手柄四元数, R(q)·(0,0,-1)=(sinψcosθ,sinθ,−cosψcosθ) 恒等式);
 *  - G10(新): projectGazeLinear 旧路径黄金值(=DEV-CMDPAD 批 G7 原期望, A/B projlin 档钉)。
 * 数值容差 ±2%(黄金值)或文中标注;中心/钳位边界为精确断言。纯 JVM 零 android 依赖。
 *
 * 黄金值推导: 线性(S=1600,K=22): fx=800+roll·22, fy=800−pitch·22;
 * 切线(S=1600,f=1331.4=800/tan31°): fx=800+f·tan(yaw), fy=800−f·tan(pitch)。
 * 默认开关 invertX=0 / invertY=1(2026-10-08 实测上下反转,与 GlassService 同缺省)。
 */
public class GyroProjectTest {
    private static final int S = 1600;
    private static final float K = 22f;
    private static final float F = PointerProjector.FOCAL_PX;   // ≈1331.4(800/tan31°)

    public static void main(String[] a) {
        centerAndPurity();
        rollDirectionAndLinearity();
        pitchDirectionDefaultInvert();
        invertMirroring();
        clampBoundary();
        gazeProjectionTan();
        headFrameHelpers();
        tiltToQuatGolden();
        gazeLinearLegacy();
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

    /**
     * G7 projectGaze 切线透视(DEV-POINT 新模型, EXP-05 §A1.3): px=800+f·tan(yaw)·sens,
     * py=800−f·tan(pitch)·sens。灵敏度=求交后像素乘子(几何纯净);62° 视野边界=钳位边界自洽
     * (yaw=±31° → 恰 0/1600)。黄金值: f=1331.43, tan10°=0.176327→234.78, tan5°=0.0874886→116.47。
     */
    private static void gazeProjectionTan() {
        float[] g = new float[2];
        // G7.1 居中不变性: 零角 → 精确中心(与 f/sens 无关)
        PointerProjector.projectGaze(0f, 0f, S, F, 1f, g);
        T.close("G7.1 居中 x=800", g[0], 800f, 1e-4f);
        T.close("G7.1 居中 y=800", g[1], 800f, 1e-4f);
        PointerProjector.projectGaze(0f, 0f, S, 999f, 2f, g);
        T.close("G7.1 居中与 f/sens 无关", g[0] + g[1], 1600f, 1e-4f);
        // G7.2 切线黄金值: yaw10/pitch5 → (800+234.78, 800−116.47)=(1034.78, 683.53)(±0.5%)
        PointerProjector.projectGaze(10f, 5f, S, F, 1f, g);
        float x10 = g[0], y5 = g[1];
        T.close("G7.2 yaw10 → x=1034.78(切线, 旧线性 1020)", x10, 1034.78f, 0.005f * 1034.78f);
        T.close("G7.2 pitch5 → y=683.53(切线, 旧线性 690)", y5, 683.53f, 0.005f * 683.53f);
        // G7.3 欠射修正(EXP-05 §A1.2 表): 切线偏移 > 线性偏移, 30° 时 +16%/39° 时 +26%
        PointerProjector.projectGaze(30f, 0f, S, F, 1f, g);
        float off30 = g[0] - 800f;   // =768.68(旧线性 660)
        T.close("G7.3 yaw30 切线偏移 768.68", off30, 768.68f, 0.005f * 768.68f);
        T.close("G7.3 yaw30 切线/线性比 1.1646(+16%)", off30 / (30f * K), 1.1646f, 0.01f);
        PointerProjector.projectGaze(39f, 0f, S, F, 1f, g);
        float off39 = g[0] - 800f;   // =1078.09(旧线性 858)
        T.close("G7.3 yaw39 切线偏移 1078.09", off39, 1078.09f, 0.005f * 1078.09f);
        T.close("G7.3 yaw39 切线/线性比 1.2565(+26%)", off39 / (39f * K), 1.2565f, 0.01f);
        // G7.4 灵敏度=求交后像素乘子: offset(sens=2) == 2·offset(sens=1)(角度不被放大)
        PointerProjector.projectGaze(10f, 0f, S, F, 2f, g);
        T.close("G7.4 sens 后置: x2−800 == 2·234.78", g[0] - 800f, 2f * (x10 - 800f), 1e-2f);
        // G7.5 方向/单调性: yaw+ → x+, pitch+ → y−;扫描单调
        float[] g1 = new float[2], g2 = new float[2];
        PointerProjector.projectGaze(5f, 0f, S, F, 1f, g1);
        PointerProjector.projectGaze(-5f, 5f, S, F, 1f, g2);
        T.ok("G7.5 方向 yaw+→x+", g1[0] > 800f);
        T.ok("G7.5 方向 pitch+→y−", g2[1] < g1[1] && g1[1] == 800f);
        boolean mono = true;
        float prev = 800f;
        for (int d = 5; d <= 30; d += 5) {
            PointerProjector.projectGaze(d, 0f, S, F, 1f, g1);
            if (g1[0] <= prev) mono = false;
            prev = g1[0];
        }
        T.ok("G7.5 单调 yaw 5..30", mono);
        // G7.6 62° 视野边界=钳位边界: yaw=±31° → 恰 1600/0 → 钳 1480/120(含等号)
        PointerProjector.projectGaze(31f, 0f, S, F, 1f, g1);
        PointerProjector.projectGaze(-31f, 0f, S, F, 1f, g2);
        T.close("G7.6 yaw31 → x=1600(边界自洽)", g1[0], 1600f, 0.5f);
        T.close("G7.6 yaw31 钳 1480", PointerProjector.clampCoord(g1[0], S), 1480f, 1e-3f);
        T.close("G7.6 yaw−31 钳 120", PointerProjector.clampCoord(g2[0], S), 120f, 1e-3f);
        // G7.7 发散守卫: |θ|≥90° 输入有限不 NaN(tan 钳 ±89.9°), 出口钳边距
        // (内容 y 向下为正: pitch=−95° 朝下 → y 巨正 → 钳 1480 底边;pitch=+95° 抬头 → 钳 120 顶边)
        PointerProjector.projectGaze(95f, -95f, S, F, 1f, g1);
        float v = g1[0] + g1[1];
        T.ok("G7.7 θ=±95° 输出有限", !Float.isNaN(v) && !Float.isInfinite(v));
        T.close("G7.7 yaw=95° 钳 1480", PointerProjector.clampCoord(g1[0], S), 1480f, 1e-3f);
        T.close("G7.7 pitch=−95°(朝下) 钳 1480", PointerProjector.clampCoord(g1[1], S), 1480f, 1e-3f);
        PointerProjector.projectGaze(0f, 95f, S, F, 1f, g1);
        T.close("G7.7 pitch=+95°(抬头) 钳 120", PointerProjector.clampCoord(g1[1], S), 120f, 1e-3f);
    }

    /**
     * G8 头系参考纯函数(DEV-POINT, EXP-05 §A1.3): w = conj(头Q)·u。
     * 语义: 头右转 30°(h=qy(−30)) 手机不动(u=−Z) → w=conj(h)·u 指向头框架左 30°
     * (屏随头动, 指针在屏上左移);「指哪跟哪」联合旋转 u=R(h)·fwd → w=fwd(居中钉住)。
     */
    private static void headFrameHelpers() {
        float[] d = new float[3], e = new float[2];
        // G8.1 fwdOfQuat identity → (0,0,−1);conjRotate identity 不动向量
        PointerProjector.fwdOfQuat(new float[]{0, 0, 0, 1}, d);
        T.closeVec("G8.1 fwd(identity)=(0,0,-1)", d, new float[]{0, 0, -1}, 1e-6f);
        float[] v = new float[]{0.3f, -0.5f, 0.8f};
        PointerProjector.conjRotate(new float[]{0, 0, 0, 1}, v);
        T.closeVec("G8.1 conjRotate(identity) 不动", v, new float[]{0.3f, -0.5f, 0.8f}, 1e-6f);
        // G8.2 头右转 30°: h=qy(−30)=(0,−sin15,0,cos15) → w=(−sin30,0,−cos30), euler=(−30,0)
        float s15 = (float) Math.sin(Math.toRadians(15));
        float c15 = (float) Math.cos(Math.toRadians(15));
        PointerProjector.fwdOfQuat(new float[]{0, 0, 0, 1}, d);      // u=(0,0,−1)
        PointerProjector.conjRotate(new float[]{0, -s15, 0, c15}, d);
        T.closeVec("G8.2 头右30·手机不动 → w=(−sin30,0,−cos30)", d,
                new float[]{-(float) Math.sin(Math.toRadians(30)), 0,
                            -(float) Math.cos(Math.toRadians(30))}, 1e-5f);
        PointerProjector.eulerOfDir(d, e);
        T.close("G8.2 euler yaw=−30", e[0], -30f, 1e-3f);
        T.close("G8.2 euler pitch=0", e[1], 0f, 1e-3f);
        // G8.3 头抬头 20°: h=qx(20) → pitch(w)=−20(抬头后, 固定方向在头框架里偏下)
        PointerProjector.fwdOfQuat(new float[]{0, 0, 0, 1}, d);
        PointerProjector.conjRotate(new float[]{(float) Math.sin(Math.toRadians(10)), 0, 0,
                (float) Math.cos(Math.toRadians(10))}, d);
        PointerProjector.eulerOfDir(d, e);
        T.close("G8.3 头抬20·手机不动 → pitch=−20", e[1], -20f, 1e-3f);
        // G8.4 联合瞄准(指哪跟哪): u=R(h)·fwd → w=fwd → euler=(0,0) 居中
        float[] h = new float[]{0, -s15, 0, c15};
        PointerProjector.fwdOfQuat(h, d);                            // u=R(h)·fwd=(sin30,0,−cos30)
        PointerProjector.conjRotate(h, d);                           // w=conj(h)·u
        PointerProjector.eulerOfDir(d, e);
        T.close("G8.4 联合旋转回正 yaw=0", e[0], 0f, 1e-3f);
        T.close("G8.4 联合旋转回正 pitch=0", e[1], 0f, 1e-3f);
        // G8.5 欧拉/方向往返: tiltToQuat 组合角 → fwd → euler == 原角
        float[] q = new float[4];
        PointerProjector.tiltToQuat(20f, 0f, 30f, q);
        PointerProjector.fwdOfQuat(q, d);
        PointerProjector.eulerOfDir(d, e);
        T.close("G8.5 往返 yaw=30", e[0], 30f, 1e-3f);
        T.close("G8.5 往返 pitch=20", e[1], 20f, 1e-3f);
    }

    /**
     * G9 tiltToQuat(DEV-POINT 3D): q = qy(−yaw)⊗qx(pitch)⊗qz(roll)。
     * 恒等式: R(q)·(0,0,−1) = (sinψ·cosθ, sinθ, −cosψ·cosθ),roll 不改前向;
     * 回正语义: (0,0,0)→identity(与 mPitch0/mYaw0 回正链兼容)。
     */
    private static void tiltToQuatGolden() {
        float[] q = new float[4], d = new float[3];
        // G9.1 回正: 全零 → identity
        PointerProjector.tiltToQuat(0f, 0f, 0f, q);
        T.closeVec("G9.1 回正 identity", q, new float[]{0, 0, 0, 1}, 1e-6f);
        // G9.2 纯抬头 30° → fwd=(0, sin30, −cos30)(抬头即 +Y, 物理语义)
        PointerProjector.tiltToQuat(30f, 0f, 0f, q);
        PointerProjector.fwdOfQuat(q, d);
        T.closeVec("G9.2 pitch30 → fwd=(0,.5,−.866)", d,
                new float[]{0, 0.5f, -(float) Math.cos(Math.toRadians(30))}, 1e-4f);
        // G9.3 纯右转 90° → fwd=(1,0,0)(右转即 +X)
        PointerProjector.tiltToQuat(0f, 0f, 90f, q);
        PointerProjector.fwdOfQuat(q, d);
        T.closeVec("G9.3 yaw90 → fwd=(1,0,0)", d, new float[]{1, 0, 0}, 1e-4f);
        // G9.4 组合(ψ=30,θ=20,φ=25) → fwd=(sinψcosθ, sinθ, −cosψcosθ);‖q‖=1
        PointerProjector.tiltToQuat(20f, 25f, 30f, q);
        PointerProjector.fwdOfQuat(q, d);
        T.closeVec("G9.4 组合 fwd 恒等式", d, new float[]{
                (float) (Math.sin(Math.toRadians(30)) * Math.cos(Math.toRadians(20))),
                (float) Math.sin(Math.toRadians(20)),
                -(float) (Math.cos(Math.toRadians(30)) * Math.cos(Math.toRadians(20)))}, 1e-4f);
        T.close("G9.4 归一化 ‖q‖=1", T.norm(q), 1f, 1e-4f);
        // G9.5 roll 不改前向(绕视线轴自转)
        float[] q2 = new float[4], d2 = new float[3];
        PointerProjector.tiltToQuat(20f, 0f, 30f, q2);
        PointerProjector.fwdOfQuat(q2, d2);
        T.closeVec("G9.5 roll 不改前向", d, d2, 1e-5f);
    }

    /** G10 projectGazeLinear 旧路径黄金值(=DEV-CMDPAD 批 G7 原期望逐字保留, A/B projlin 档钉) */
    private static void gazeLinearLegacy() {
        float[] g = new float[2];
        PointerProjector.projectGazeLinear(10f, 5f, S, K, 1f, g);
        T.close("G10 lin yaw10/pitch5 → (1020,690) x", g[0], 1020f, 0.02f * 1020f);
        T.close("G10 lin yaw10/pitch5 → (1020,690) y(抬头→y−)", g[1], 690f, 0.02f * 690f);
        PointerProjector.projectGazeLinear(10f, 5f, S, K, 2f, g);
        T.close("G10 lin sens=2 线性 x=1240", g[0], 1240f, 0.02f * 1240f);
        PointerProjector.projectGazeLinear(0f, 0f, S, K, 1f, g);
        T.close("G10 lin 居中", g[0] + g[1], 1600f, 1e-4f);
        PointerProjector.projectGazeLinear(-31f, 0f, S, K, 1f, g);
        T.close("G10 lin 屏外钳 120", PointerProjector.clampCoord(g[0], S), 120f, 1e-3f);
    }
}
