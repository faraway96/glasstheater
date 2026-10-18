package com.vrglass.glasstheater.distort;

import com.vrglass.glasstheater.T;

/**
 * {@link Cv10GridUv} 的回归测试（纯 JVM）。
 *
 * <h3>判据的来源</h3>
 * 全部锚点取自运行时实抓的原厂畸形网格
 * （{@code .shots/grid_full.csv}，glBufferData 钩子导出的 1089 个顶点，
 * 每条 10 字段；原始记录见 docs/14）。
 *
 * <p><b>不是"跑一遍实现看输出"</b> —— 下面的期望值是抓包里的原始测量值，
 * 只是被抄进代码。任何实现改动若破坏了与实抓的吻合，立刻红灯。
 *
 * <h3>三组判据</h3>
 * <ul>
 *   <li>零点组：由常数直接推出的过零位置，与实测插值比对（与标定无关）</li>
 *   <li>抽样组：在 33x33 网格上取跨角、跨边、跨中心 11 个点，三通道 × 两分量</li>
 *   <li>形状组：桶形方向、单调性、色散次序 R 内 B 外</li>
 * </ul>
 */
public class Cv10GridUvTest {

    /** 从 .shots/grid_full.csv 抄出的实测锚点：{col, row, Rx, Ry, Gx, Gy, Bx, By}。 */
    private static final float[][] MEAS = {
            // 四角 —— 畸变最强，最能暴露形状错误
            {  0,  0, -3.309838f, -3.356846f, -3.376618f, -3.424573f, -3.451459f, -3.500478f },
            { 32,  0,  1.776274f, -2.212534f,  1.806974f, -2.250774f,  1.842052f, -2.294467f },
            {  0, 32, -3.208315f,  3.213459f, -3.272345f,  3.277592f, -3.344197f,  3.349559f },
            { 32, 32,  1.721607f,  2.117802f,  1.750988f,  2.153944f,  1.784616f,  2.195311f },
            // 中心行/列 —— 过零点附近，检验 su/sv 的常数项
            {  0, 16, -1.046073f, -0.006590f, -1.057998f, -0.006665f, -1.072562f, -0.006757f },
            { 16, 16, -0.067475f, -0.004576f, -0.067683f, -0.004590f, -0.068067f, -0.004616f },
            { 32, 16,  0.703329f, -0.005441f,  0.709346f, -0.005488f,  0.717159f, -0.005548f },
            { 16,  0, -0.100053f, -1.092435f, -0.101225f, -1.105232f, -0.102649f, -1.120782f },
            // 中间象限 —— 检验二维耦合（不可分离）
            { 16,  8, -0.072459f, -0.398031f, -0.072839f, -0.400122f, -0.073407f, -0.403241f },
            { 16, 24, -0.072266f,  0.387169f, -0.072638f,  0.389161f, -0.073196f,  0.392155f },
            {  8, 16, -0.428887f, -0.004944f, -0.431246f, -0.004971f, -0.434713f, -0.005011f },
    };

    public static void main(String[] a) {
        float[] uv = new float[6];

        // ---------- Z 组：从常数直接推出的过零点（与标定无关） ----------
        float cuZero = Cv10GridUv.vConst(true) / Cv10GridUv.P34;
        float cyZero = Cv10GridUv.wConst(true) / Cv10GridUv.P4;
        T.close("Z1 out_x 过零 cu 预言 = (s10+cA)/P34", cuZero, 0.5511995f, 2e-6f);
        T.close("Z2 out_y 过零 cy 预言 = (P4/2-cB)/P4", cyZero, 0.5031250f, 2e-6f);
        // 实测插值（1089 点网格，见 verify_getuv_physical.py）
        T.close("Z3 实测 out_x 过零 cu = 0.5512021", cuZero, 0.5512021f, 1e-5f);
        T.close("Z4 实测 out_y 过零 cy = 0.5031215", cyZero, 0.5031215f, 1e-5f);

        // ---------- P 组：与实测顶点的逐点对拍 ----------
        float worst = 0f;
        for (int i = 0; i < MEAS.length; i++) {
            float[] m = MEAS[i];
            int col = (int) m[0];
            int row = (int) m[1];
            Cv10GridUv.uv(col, row, true, uv);
            float e = 0f;
            e = Math.max(e, Math.abs(uv[0] - m[2]));   // R.x
            e = Math.max(e, Math.abs(uv[1] - m[3]));   // R.y
            e = Math.max(e, Math.abs(uv[2] - m[4]));   // G.x
            e = Math.max(e, Math.abs(uv[3] - m[5]));   // G.y
            e = Math.max(e, Math.abs(uv[4] - m[6]));   // B.x
            e = Math.max(e, Math.abs(uv[5] - m[7]));   // B.y
            if (e > worst) {
                worst = e;
            }
            T.ok("P" + (i + 1) + " col=" + col + " row=" + row
                    + "  实测 " + m[2] + "/" + m[3] + " " + m[4] + "/" + m[5]
                    + " " + m[6] + "/" + m[7]
                    + "  误差 " + e + " (<= 5e-3)", e <= 5e-3f);
        }
        T.ok("P12 11 个锚点全局最大误差 " + worst + " <= 5e-3", worst <= 5e-3f);

        // ---------- S 组：结构性质 ----------
        // S1 桶形：角点的 |out| 必须显著大于中心
        Cv10GridUv.uv(0, 0, true, uv);
        float corner = (uv[2] * uv[2] + uv[3] * uv[3]);
        Cv10GridUv.uv(16, 16, true, uv);
        float center = (uv[2] * uv[2] + uv[3] * uv[3]);
        T.ok("S1 角点模长 " + Math.sqrt(corner) + " > 中心 " + Math.sqrt(center), corner > center * 100f);

        // S2 中心必须落在 su/sv 的零点附近（±0.35 格以内）
        Cv10GridUv.uv(16, 16, true, uv);
        T.ok("S2 中心顶点接近零点（Gx=" + uv[2] + ", Gy=" + uv[3] + "）",
                Math.abs(uv[2]) < 0.15f && Math.abs(uv[3]) < 0.15f);

        // S3 色散次序：|B| > |G| > |R|（B 最外、R 最内），在强畸变角点检验
        Cv10GridUv.uv(0, 0, true, uv);
        float ar = Math.abs(uv[0]);
        float ag = Math.abs(uv[2]);
        float ab = Math.abs(uv[4]);
        T.ok("S3 色散次序 |B| " + ab + " > |G| " + ag + " > |R| " + ar,
                ab > ag && ag > ar);
        T.ok("S4 色散量级亚像素级（B-G 差 " + (ab - ag) + " < 0.1）", ab - ag < 0.1f);

        // S5 单调：沿中心行/列 out 必须单调（不能自折叠）
        boolean mono = true;
        float prev = -1e9f;
        for (int col = 0; col <= Cv10GridUv.COLS; col++) {
            Cv10GridUv.uv(col, 16, true, uv);
            if (uv[2] <= prev) {
                mono = false;
            }
            prev = uv[2];
        }
        T.ok("S5 沿中心行 out_x 严格单调（不自折叠）", mono);

        // S6 左右眼可分：左眼输出与右眼不同，但形状一致
        float[] l = new float[6];
        float[] r = new float[6];
        Cv10GridUv.uv(0, 0, false, l);
        Cv10GridUv.uv(0, 0, true, r);
        T.ok("S6 左右眼输出不同（左 " + l[2] + " vs 右 " + r[2] + "）", Math.abs(l[2] - r[2]) > 0.1f);
        // 但零点位置都落在 [0,32] 内 —— 这是原厂让两只眼都能铺满的前提
        float lz = Cv10GridUv.vConst(false) / Cv10GridUv.P34;
        T.ok("S7 左眼 out_x 过零 cu=" + lz + " 也落在 (0,1)", lz > 0f && lz < 1f);

        // S8 poly(1.0) 与实抓 [0x28] 一致
        T.close("S8 poly(1.0) = 1.3889", Cv10GridUv.poly(1f), 1.3889f, 1e-4f);

        System.exit(T.summary("Cv10GridUvTest"));
    }
}
