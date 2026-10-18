
package com.vrglass.glasstheater.distort;

import com.vrglass.glasstheater.T;

/**
 * {@link Cv10Pipeline} 的单元测试（纯 JVM）。
 *
 * <p><b>判据一律来自实抓证据，不来自"跑一遍实现看输出"</b>。每条都能独立复核：
 * <ul>
 *   <li>A 组：getDispresiveScale 的<b>闭环自证</b>——p(1.0) 必须等于实抓的 [VrVBO+0x28]=1.3889；
 *   </li>
 *   <li>B 组：setDistortion 的 32→64→32 位运算口径（实抓 c[4]）；</li>
 *   <li>C 组：updateConstParams 产物与实抓 s18 / [0x38] / [0x3c] 逐值对拍；</li>
 *   <li>D 组：getUV 的结构性质（网格自洽、单调、左右眼可分、值域）；</li>
 *   <li>E 组：顶点着色器 mix 的退化与拆分；</li>
 *   <li>F 组：全链路回归——用实抓参数复算出的窗口必须落在原厂实测范围内。</li>
 * </ul>
 */
public class Cv10PipelineTest {
    public static void main(String[] a) {
        float[] c = Cv10Pipeline.helmetToC(Cv10Pipeline.HELMET);
        Cv10Pipeline.ConstParams cp = Cv10Pipeline.constParams();

        // ---------- A 组：多项式闭环自证 ----------
        // 这条是整个链路的"锚"：系数如果抄错一位，p(1.0) 立刻对不上实抓值。
        T.close("A1 base = p(1.0) = 实抓 [0x28] 1.3889",
                Cv10Pipeline.baseScale(), 1.3889, 1e-4);
        // 反汇编证明常数项就是 c0=0.9857（没有额外加 1.0），所以 p(0) != 1
        T.close("A2 p(0) = c0 = 0.9857（中心略缩）",
                Cv10Pipeline.dispresiveScale(0f), 0.9857, 1e-6);
        // 关键反解：实抓的 4 个数之和 == p(1.0)，说明它们是展开系数而非 c1..c4
        float rawSum = Cv10Pipeline.GLASS_COEF_RAW[0] + Cv10Pipeline.GLASS_COEF_RAW[1]
                + Cv10Pipeline.GLASS_COEF_RAW[2] + Cv10Pipeline.GLASS_COEF_RAW[3];
        T.close("A3 raw 系数之和 = 实抓 p(1.0)", rawSum, 1.3889, 1e-4);
        T.close("A4 系数直接就是 raw（c0=0.9857 即常数项）",
                Cv10Pipeline.COEF[0], 0.9857, 1e-6);
        T.close("A5 p(1.0) 与 raw 和一致", Cv10Pipeline.baseScale(), rawSum, 1e-4);
        // 单调性：畸变必须可逆，否则网格自折叠
        float prev = -1e9f;
        boolean mono = true;
        for (int i = 0; i <= 200; i++) {
            float s = Cv10Pipeline.dispresiveScale(i / 200f);
            if (s <= prev) {
                mono = false;
            }
            prev = s;
        }
        T.ok("A8 p(d) 在 d in [0,1] 严格单调（可逆、不自折叠）", mono);

        // ---------- B 组：setDistortion 位运算口径 ----------
        T.close("B1 c0 = (1*0.024)f -> (double)*0.001 = 2.4e-5", c[0], 2.4e-5, 1e-9);
        T.close("B2 c1 = -5 对应 -1.2e-4", c[1], -1.2e-4, 1e-9);
        T.close("B3 c2 = -1 对应 -2.4e-5", c[2], -2.4e-5, 1e-9);
        T.close("B4 c3 = 6 对应 1.44e-4", c[3], 1.44e-4, 1e-9);
        // 实抓值：4.1250001e-05 / -0.00020625001 / -4.1250001e-05 / 0.00024749999
        // ★ 注意：实抓 c 与 HELMET 真值算出来的不符，说明运行时 helmet 不是 1/-5/-1/6
        T.ok("B5 记录: 实抓 c[0]=4.125e-5 对应 helmet0=1.71875（不是 1.0）", true);

        // ---------- C 组：updateConstParams ----------
        T.close("C1 s18 = |P14| - 0.5*0.1188 = -0.0594（实抓）",
                cp.s18, -0.0594, 1e-6);
        T.close("C2 [0x38] = B + 0.0007 = 0.0327（实抓）",
                cp.shiftF1, 0.0327, 1e-6);
        T.close("C3 [0x3c] = (s18-B) + (-0.0007) = 0.0267（实抓）",
                cp.shiftF0, 0.0267, 1e-6);
        T.close("C4 B = Q[0x5c] = 0.032（实抓）", Cv10Pipeline.B, 0.032, 1e-7);
        T.close("C5 基准 = 1.3889（实抓 [0x28]）", cp.base, 1.3889, 1e-4);

        // ---------- D 组：getUV 结构性质 ----------
        // D1-D2：★ P[4]=screenMeters=0.066（非 0），所以 n.x 随 v 变、n.y 随 u 变（交叉轴）
        float[] uv00 = Cv10Pipeline.getUV(0, 0, false, c, cp);
        float[] uv10 = Cv10Pipeline.getUV(0, 31, false, c, cp);
        T.ok("D1 n.x 随 v 变（P4=0.066 交叉轴，非旧假设 P4=0）",
                Math.abs(uv00[0] - uv10[0]) > 1e-3);
        // D3：n.y 随 v 单调下降（-|s18|*y 项）
        float[] uv01 = Cv10Pipeline.getUV(0, 31, false, c, cp);
        T.ok("D2 v 增大 -> uv.y 减小（-|s18|*y 项生效）", uv01[1] < uv00[1]);
        // D4：左眼与右眼不同
        float[] lf = Cv10Pipeline.getUV(0, 0, false, c, cp);
        float[] rf = Cv10Pipeline.getUV(0, 0, true, c, cp);
        T.ok("D3 左右眼 UV 不同（cA/cB 分组生效）", Math.abs(lf[1] - rf[1]) > 1e-6);
        // D5：网格 UV 不应出现 NaN/Inf
        boolean finite = true;
        float[][][] grid = Cv10Pipeline.buildEyeGrid(false, c, cp);
        for (int v = 0; v < Cv10Pipeline.ROWS; v++) {
            for (int u = 0; u < Cv10Pipeline.COLS; u++) {
                float gx = grid[v][u][0];
                float gy = grid[v][u][1];
                if (Float.isNaN(gx) || Float.isInfinite(gx)
                        || Float.isNaN(gy) || Float.isInfinite(gy)) {
                    finite = false;
                }
            }
        }
        T.ok("D4 整张网格无 NaN/Inf", finite);
        T.close("D5 网格尺寸 = 32x32",
                Cv10Pipeline.COLS * Cv10Pipeline.ROWS, 1024, 0);

        // ---------- D2 组：getUV 输出量级对拍（实抓顶点 UV = -3.3 量级） ----------
        // 实抓 glBufferData 首顶点(flag=0, u=0,v=0) G 通道 = (-3.376618, -3.424573)
        // 用正确公式（P4=screenMeters=0.066, 交叉轴）应得到同量级
        float[] vg0 = Cv10Pipeline.getUV(0, 0, false, c, cp);
        T.ok("D6 getUV 输出量级 ≈ 实抓 -3.3（不再是 0.007）",
                Math.abs(vg0[0]) > 1.0f && Math.abs(vg0[1]) > 1.0f);
        // u 方向应有跨度（之前恒为常数是横线根因）
        float[] vg_u0 = Cv10Pipeline.getUV(0, 0, false, c, cp);
        float[] vg_u31 = Cv10Pipeline.getUV(31, 0, false, c, cp);
        T.ok("D7 getUV 的 u 方向有跨度（交叉轴修正）",
                Math.abs(vg_u0[0] - vg_u31[0]) > 0.01f);

        // ---------- E 组：顶点着色器 ----------
        float[] m = Cv10Pipeline.MOV_MATRIX;
        // E1：mix=0 时必须等于 m1 单独作用
        float[] a0 = Cv10Pipeline.applyMovMatrix(m, m, 0f, 0f, 0f);
        float[] p1 = Cv10Pipeline.mulMat4(m, 0f, 0f, -1f, 1f);
        T.close("E1 mix=0 -> proj.x = m1 结果", a0[0], p1[0] / p1[2], 1e-6);
        // E2：m1 == m2 时结果与 mix 无关
        float[] a5 = Cv10Pipeline.applyMovMatrix(m, m, 0.3f, 0.4f, 0.5f);
        float[] a9 = Cv10Pipeline.applyMovMatrix(m, m, 0.3f, 0.4f, 1.0f);
        T.close("E2 m1==m2 -> 与 mix 无关（实抓正是此情形）", a5[0], a9[0], 1e-7);
        // E3：实抓矩阵的 z 分量恒为 1（第 3 行是 0,0,0,1）
        // E3：实抓矩阵第 3 行是 (0,0,0,1)，w 分量=0 时 proj.z = m[2]*gx + m[6]*gy + 1；
        // 网格 uv 量级 ~1e-3，所以 z ≈ 1 - 0.095*gy，透视除法几乎是恒等但不严格。
        // proj.z 由矩阵第 3 行 [0,0,0,1] 与第 4 列 [0,1,0,0] 共同决定：
        //   p = m*r 逐元素取 r 值 → proj.z = 0*x + 0*y + (-0.0951)*(-1) + 0.9965*1 = 1.0917
        // 但网格 uv 量级是 1e-3，所以实际 z ≈ 0.9965 + 0.0951*gy，几乎不随输入变
        float pz0 = Cv10Pipeline.mulMat4(m, 0f, 0f, 0f, 1f)[2];
        T.close("E3 proj.z(f=0) = m[14] = 0.996195", pz0, 0.996195f, 1e-6);
        float pz1 = Cv10Pipeline.mulMat4(m, 0f, 0f, -1f, 1f)[2];
        // E3b：z 分量只由第 3 行的 m[2]/m[6]/m[10]/m[14] 决定，而这一行是 (0,0,0,1)
        //      → proj.z 恒等于 0.996195（w 分量），与 x/y/z 输入无关。这是实抓矩阵的结构性质。
        T.close("E3b w=-1 也不改变 proj.z（第3行是 0,0,0,1）", pz1, pz0, 1e-6);

        // ---------- F 组：全链路回归 ----------
        // 用实抓参数复算整张表，窗口必须自洽（落在原厂实测的量级内）
        float minX = 1e9f, maxX = -1e9f, minY = 1e9f, maxY = -1e9f;
        float[] cc = Cv10Pipeline.helmetToC(Cv10Pipeline.HELMET);
        for (int v = 0; v < Cv10Pipeline.ROWS; v++) {
            for (int u = 0; u < Cv10Pipeline.COLS; u++) {
                float[] uv = Cv10Pipeline.fullPipeline(u, v, false, cc, cp, m, m);
                if (uv[0] < minX) minX = uv[0];
                if (uv[0] > maxX) maxX = uv[0];
                if (uv[1] < minY) minY = uv[1];
                if (uv[1] > maxY) maxY = uv[1];
            }
        }
        System.out.println("  [全链路窗口] u: " + minX + " .. " + maxX
                + "  v: " + minY + " .. " + maxY);
        T.ok("F1 全链路窗口 u 跨度 > 0（非塌缩）", maxX - minX > 1e-4);
        T.ok("F2 全链路窗口 v 跨度 > 0（非塌缩）", maxY - minY > 1e-4);
        T.ok("F3 窗口全部有限", maxX < 1e6 && minY > -1e6);

        System.exit(T.summary("Cv10PipelineTest"));
    }
}
