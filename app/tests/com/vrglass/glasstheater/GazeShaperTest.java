package com.vrglass.glasstheater;

/**
 * DEV-AXIS 阿西西整形链黄金用例(GazeShaper;参数照抄 EXP-07 §1.1 字节码级还原):
 * 死区 0.012(含满幅重标定 ÷0.988)→ EMA α=0.34 → 限幅 ±1, 归一化切线域。
 * 阿西西对照值: shaped(s)=|s|≤0.012?0:sign·clamp((|s|−0.012)/0.988,0,1);sm+=(d−sm)×0.34。
 */
public class GazeShaperTest {
    private static final float EPS = 1e-4f;

    public static void main(String[] a) {
        deadzoneTable();
        emaConvergence();
        clampBound();
        deadzoneFirstOrder();
        resetClears();
        System.exit(T.summary("GazeShaperTest"));
    }

    /** B1 死区+重标定钉子(阿西西原式逐值) */
    private static void deadzoneTable() {
        T.close("B1 f(0)=0", GazeShaper.deadzoneRescale(0f), 0f, EPS);
        T.close("B1 f(0.012)=0(死区边界含)", GazeShaper.deadzoneRescale(0.012f), 0f, EPS);
        T.close("B1 f(-0.012)=0(负向含)", GazeShaper.deadzoneRescale(-0.012f), 0f, EPS);
        T.close("B1 f(0.02)=(0.008/0.988)", GazeShaper.deadzoneRescale(0.02f),
                0.008f / 0.988f, EPS);
        T.close("B1 f(0.5)=(0.488/0.988)", GazeShaper.deadzoneRescale(0.5f),
                0.488f / 0.988f, EPS);
        T.close("B1 f(-0.5)=-f(0.5)(奇对称)", GazeShaper.deadzoneRescale(-0.5f),
                -GazeShaper.deadzoneRescale(0.5f), EPS);
        T.close("B1 f(2)=1(满幅重标定封顶)", GazeShaper.deadzoneRescale(2f), 1f, EPS);
        T.close("B1 f(-2)=-1", GazeShaper.deadzoneRescale(-2f), -1f, EPS);
    }

    /** B2 EMA α=0.34 收敛: 恒定输入 k 步 → sm=D·(1−(1−α)^k) → D;首步=D·α */
    private static void emaConvergence() {
        GazeShaper s = new GazeShaper();
        float[] out = new float[2];
        float d = GazeShaper.deadzoneRescale(0.5f);       // ≈0.49393
        s.step(0.5f, 0f, out);
        T.close("B2 首步=D·α", out[0], d * GazeShaper.EMA_ALPHA, EPS);
        T.close("B2 首步 y 轴独立=0", out[1], 0f, EPS);
        for (int i = 0; i < 200; i++) s.step(0.5f, 0f, out);
        T.close("B2 200 步收敛→D", out[0], d, 1e-4f);
        T.close("B2 收敛值=阿西西对照(0.488/0.988)", out[0], 0.488f / 0.988f, 1e-4f);
    }

    /** B3 限幅 ±1: 大输入收敛值恰=±1, 且任意单步输出不越界 */
    private static void clampBound() {
        GazeShaper s = new GazeShaper();
        float[] out = new float[2];
        for (int i = 0; i < 200; i++) s.step(10f, -10f, out);
        T.close("B3 大输入收敛 +1", out[0], 1f, EPS);
        T.close("B3 大输入收敛 −1", out[1], -1f, EPS);
        boolean bound = true;
        GazeShaper t = new GazeShaper();
        for (int i = 0; i < 100 && bound; i++) {
            t.step((i % 7) * 0.7f - 2.1f, 3f - (i % 5) * 1.5f, out);
            bound = out[0] <= 1f && out[0] >= -1f && out[1] <= 1f && out[1] >= -1f;
        }
        T.ok("B3 随机扫输出恒 |out|≤1", bound);
    }

    /** B4 死区先行(任务定案顺序): 死区内输入反复进 EMA, 输出恒 0(中心静默带) */
    private static void deadzoneFirstOrder() {
        GazeShaper s = new GazeShaper();
        float[] out = new float[2];
        for (int i = 0; i < 100; i++) s.step(0.005f, -0.011f, out);
        T.close("B4 死区内 x 恒 0", out[0], 0f, EPS);
        T.close("B4 死区内 y 恒 0", out[1], 0f, EPS);
    }

    /** B5 reset 归零: 状态残留清除, 与首步语义一致(源启动/回正同拍契约) */
    private static void resetClears() {
        GazeShaper s = new GazeShaper();
        float[] out = new float[2];
        for (int i = 0; i < 50; i++) s.step(0.9f, 0.9f, out);
        s.reset();
        s.step(0.9f, 0.9f, out);
        float d = GazeShaper.deadzoneRescale(0.9f);
        T.close("B5 reset 后首步=新起 EMA", out[0], d * GazeShaper.EMA_ALPHA, EPS);
    }
}
