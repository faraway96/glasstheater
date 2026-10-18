package com.vrglass.glasstheater.distort;

import com.vrglass.glasstheater.T;

/**
 * {@link Cv10GridUv} 的回归测试（纯 JVM）。
 *
 * <h3>判据来源</h3>
 * 全部锚点取自 {@code .shots/grid2.bin} —— 运行时 glBufferData 钩子导出的
 * <b>2178 个真实顶点</b>（左右眼各 1089）。不是"跑一遍实现看输出"。
 *
 * <h3>分组</h3>
 * <ul>
 *   <li>Z 组：由常数直接推出的过零点（与标定无关）</li>
 *   <li>L/R 组：左右眼各 11 个锚点，三通道 × 两分量</li>
 *   <li>S 组：结构性质（桶形方向、色散次序、左右眼差异、单调性）</li>
 * </ul>
 */
public class Cv10GridUvTest {

    /** 左眼实测锚点：{col, row, Rx, Ry, Gx, Gy, Bx, By}。 */
    private static final float[][] MEAS_L = {
            {  0,  0, -3.309838f, -3.356846f, -3.376618f, -3.424573f, -3.451459f, -3.500478f },
            { 32,  0,  1.776274f, -2.212534f,  1.806974f, -2.250774f,  1.842052f, -2.294467f },
            {  0, 32, -3.208315f,  3.213459f, -3.272345f,  3.277592f, -3.344197f,  3.349559f },
            { 32, 32,  1.721607f,  2.117802f,  1.750988f,  2.153944f,  1.784616f,  2.195311f },
            { 16, 16, -0.067475f, -0.004576f, -0.067683f, -0.004590f, -0.068066f, -0.004616f },
            {  0, 16, -1.046073f, -0.006590f, -1.057998f, -0.006665f, -1.072562f, -0.006757f },
            { 32, 16,  0.703329f, -0.005441f,  0.709346f, -0.005488f,  0.717159f, -0.005548f },
            { 16,  0, -0.100053f, -1.092435f, -0.101225f, -1.105232f, -0.102649f, -1.120782f },
            { 16, 32, -0.098056f,  1.057338f, -0.099184f,  1.069496f, -0.100559f,  1.084322f },
            {  8, 16, -0.428887f, -0.004944f, -0.431246f, -0.004971f, -0.434712f, -0.005011f },
            { 16,  8, -0.072459f, -0.398031f, -0.072839f, -0.400122f, -0.073407f, -0.403241f },
    };

    /** 右眼实测锚点。 */
    private static final float[][] MEAS_R = {
            {  0,  0, -1.716281f, -2.108594f, -1.745534f, -2.144534f, -1.779021f, -2.185676f },
            { 32,  0,  3.198389f, -3.199488f,  3.262152f, -3.263272f,  3.333712f, -3.334858f },
            {  0, 32, -1.781883f,  2.222278f, -1.812719f,  2.260735f, -1.847946f,  2.304668f },
            { 32, 32,  3.320219f,  3.371556f,  3.387280f,  3.439655f,  3.462430f,  3.515966f },
            { 16, 16,  0.067475f,  0.005491f,  0.067683f,  0.005508f,  0.068067f,  0.005539f },
            {  0, 16, -0.703333f,  0.006530f, -0.709351f,  0.006586f, -0.717164f,  0.006658f },
            { 32, 16,  1.046087f,  0.007908f,  1.058012f,  0.007998f,  1.072577f,  0.008108f },
            { 16,  0,  0.097864f, -1.053939f,  0.098987f, -1.066036f,  0.100358f, -1.080792f },
            { 16, 32,  0.100260f,  1.096059f,  0.101437f,  1.108922f,  0.102866f,  1.124547f },
            {  8, 16, -0.272412f,  0.005710f, -0.273527f,  0.005733f, -0.275350f,  0.005771f },
            { 16,  8,  0.072247f, -0.386087f,  0.072618f, -0.388069f,  0.073175f, -0.391051f },
    };

    public static void main(String[] a) {
        float[] uv = new float[6];

        // ---------- Z 组：由常数直接推出的过零点（与标定无关） ----------
        // getUV 的 su/sv 零点只依赖 s10/cA/cB/P34/P4，与 B、poly 无关。
        float suZeroL = (Cv10GridUv.L_S10 + Cv10GridUv.L_CA) / Cv10GridUv.P34;
        float svZeroL = (Cv10GridUv.P4 * 0.5f - Cv10GridUv.L_CB) / Cv10GridUv.P4;
        float suZeroR = (Cv10GridUv.R_S10 + Cv10GridUv.R_CA) / Cv10GridUv.P34;
        T.close("Z1 左眼 su 过零 cu", suZeroL, 0.5511995f, 2e-6f);
        T.close("Z2 左眼 sv 过零 cy", svZeroL, 0.5031250f, 2e-6f);
        // 右眼：(0.0267 + (-4.125e-5)) / 0.0594 = 0.4488005
        T.close("Z3 右眼 su 过零 cu", suZeroR, 0.4488005f, 2e-6f);

        // ---------- L 组 / R 组：与实测顶点逐点对拍 ----------
        check("L", MEAS_L, false, uv);
        check("R", MEAS_R, true, uv);

        // ---------- S 组：结构性质 ----------
        // S1 桶形：角点的 |uv| 远大于中心
        Cv10GridUv.uv(0, 0, false, uv);
        float corner = uv[2] * uv[2] + uv[3] * uv[3];
        Cv10GridUv.uv(16, 16, false, uv);
        float center = uv[2] * uv[2] + uv[3] * uv[3];
        T.ok("S1 角点模长 " + Math.sqrt(corner) + " 远大于中心 " + Math.sqrt(center),
                corner > center * 100f);

        // S2 中心顶点贴近 su/sv 零点
        Cv10GridUv.uv(16, 16, false, uv);
        T.ok("S2 中心顶点接近零点（Gx=" + uv[2] + ", Gy=" + uv[3] + "）",
                Math.abs(uv[2]) < 0.15f && Math.abs(uv[3]) < 0.15f);

        // S3 色散次序 |B| > |G| > |R|
        Cv10GridUv.uv(0, 0, false, uv);
        float ar = Math.abs(uv[0]);
        float ag = Math.abs(uv[2]);
        float ab = Math.abs(uv[4]);
        T.ok("S3 色散次序 |B| " + ab + " > |G| " + ag + " > |R| " + ar,
                ab > ag && ag > ar);
        T.ok("S4 色散量级亚像素（B-G 差 " + (ab - ag) + " < 0.1）", ab - ag < 0.1f);

        // S5 沿中心行严格单调（不自折叠）
        boolean mono = true;
        float prev = -1e9f;
        for (int col = 0; col <= Cv10GridUv.COLS; col++) {
            Cv10GridUv.uv(col, 16, false, uv);
            if (uv[2] <= prev) {
                mono = false;
            }
            prev = uv[2];
        }
        T.ok("S5 沿中心行 out_x 严格单调", mono);

        // S6 左右眼必须不同（flag 分支的 s10/cA/cB 各异）
        Cv10GridUv.uv(0, 0, false, uv);
        float gL = uv[2];
        Cv10GridUv.uv(0, 0, true, uv);
        float gR = uv[2];
        T.ok("S6 左右眼输出不同（左 " + gL + " vs 右 " + gR + "，差 "
                + Math.abs(gL - gR) + " > 1.0）", Math.abs(gL - gR) > 1.0f);

        // S7 两眼中心幅值相同、符号相反（实抓：±0.067475 / ±0.067683）
        Cv10GridUv.uv(16, 16, false, uv);
        float cL = uv[2];
        Cv10GridUv.uv(16, 16, true, uv);
        float cR = uv[2];
        T.close("S7 中心幅值 |左|=|右|", Math.abs(cL), Math.abs(cR), 1e-4f);
        T.ok("S8 中心符号相反", (cL < 0f) != (cR < 0f));

        // S9 poly(1.0) 与实抓 [0x28] 一致
        T.close("S9 poly(1.0) = 1.3889", Cv10GridUv.poly(1f), 1.3889f, 1e-4f);

        // S10 movMatrix：uMovMatrix == uMovMatrix2 时 mix 必须退化为单一矩阵
        float[] m = Cv10Pipeline.MOV_MATRIX;
        float[] o1 = new float[2];
        float[] o2 = new float[2];
        Cv10GridUv.movMatrix(m, m, -3.376618f, -3.424573f, 1.0f, o1);
        Cv10GridUv.movMatrix(m, m, -3.376618f, -3.424573f, 0.0f, o2);
        T.closeVec("S10 M1==M2 时 mix 退化（x）", o1, o2, 1e-6f);

        // S11 中心顶点经矩阵后落在画面中心附近（实抓矩阵的直接结论）
        float[] cen = new float[2];
        Cv10GridUv.uv(16, 16, false, uv);
        Cv10GridUv.movMatrix(m, m, uv[2], uv[3], 0.5f, cen);
        T.ok("S11 中心经矩阵 -> (" + cen[0] + ", " + cen[1] + ") 在 (0.4~0.6)",
                cen[0] > 0.4f && cen[0] < 0.6f && cen[1] > 0.4f && cen[1] < 0.6f);

        System.exit(T.summary("Cv10GridUvTest"));
    }

    private static void check(String tag, float[][] meas, boolean right, float[] uv) {
        float worst = 0f;
        int worstI = -1;
        for (int i = 0; i < meas.length; i++) {
            float[] m = meas[i];
            Cv10GridUv.uv((int) m[0], (int) m[1], right, uv);
            float e = 0f;
            e = Math.max(e, Math.abs(uv[0] - m[2]));
            e = Math.max(e, Math.abs(uv[1] - m[3]));
            e = Math.max(e, Math.abs(uv[2] - m[4]));
            e = Math.max(e, Math.abs(uv[3] - m[5]));
            e = Math.max(e, Math.abs(uv[4] - m[6]));
            e = Math.max(e, Math.abs(uv[5] - m[7]));
            if (e > worst) {
                worst = e;
                worstI = i;
            }
            T.ok(tag + (i + 1) + " col=" + (int) m[0] + " row=" + (int) m[1]
                    + " 误差 " + e + " (<= 5e-3)", e <= 5e-3f);
        }
        T.ok(tag + "12 " + meas.length + " 个锚点全局最大误差 " + worst + " <= 5e-3",
                worst <= 5e-3f);
    }
}
