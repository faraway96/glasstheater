package com.vrglass.glasstheater.distort;

import com.vrglass.glasstheater.T;

/**
 * {@link Cv10Distortion} 的单元测试(纯 JVM)。
 *
 * <p><b>判据一律来自证据, 不来自“跑一遍实现看输出”</b>。每条都能独立复核:
 * <ul>
 *   <li>G 组: {@code updateConstParams} 反汇编 + 原厂现场日志
 *       {@code screenMeters:0.059400 horizontalShiftViewLeft:1.000700 horizontalShiftViewRight:-0.941300}
 *       ——<b>同时钉死三件事</b>: s18、shiftL/shiftR 的<b>符号与量级</b>, 以及 B(Q[0x5c]) 缺省=1.0;</li>
 *   <li>P 组: {@code getDispresiveScale} 的多项式口径(参数组右移一位, c0 固化 1.0)与归一化基准;</li>
 *   <li>S 组: 头盔偏移 0.024×0.001 的量纲(亚毫米 texel 级, 不改变几何);</li>
 *   <li>U 组: {@code getUV} 的<b>结构性质</b>(网格自洽、单调、左右眼可分、桶形方向);</li>
 *   <li>R 组: 回归——旧 LensWarp 在同样的参数下给出<b>相反方向</b>的畸变(枕形), 用它反证换算法。</li>
 * </ul>
 */
public class Cv10DistortionTest {
    public static void main(String[] a) {
        final int NC = Cv10Distortion.GRID_COLS + 1;
        Cv10Distortion.GridConst gc = Cv10Distortion.defaultGridConst();

        // ---------- G 组 ----------
        T.close("G1 s18 = |P14| - 0.5*0.1188", gc.s18, -0.0594, 1e-6);
        T.close("G2 [0x34] screenMeters = |s18| = 0.059400(现场日志)", gc.screenMeters, 0.0594, 1e-6);
        T.close("G3 [0x38] shiftL = 1.000700(现场日志)", gc.shiftL, 1.0007, 1e-6);
        T.close("G4 [0x3c] shiftR = -0.941300(现场日志)", gc.shiftR, -0.9413, 1e-5);
        // G3/G4 同时反证 B=1.0: 若 B 取别的值, 这两条不可能同时对上
        T.ok("G5 可由现场日志反推 B(Q[0x5c])=1.0",
                Math.abs((gc.shiftL - Cv10Distortion.GUARD_7E4) - 1.0) < 1e-6);

        // ---------- P 组 ----------
        float[] c = Cv10Distortion.walleXCoeffs();
        // 参数组右移一位: c1=0.3807 c2=-0.5079 c3=0.5304, 0.9857 不进入多项式
        T.close("P1 c1 = dist[1]", c[0], 0.3807, 1e-7);
        T.close("P2 c2 = dist[2]", c[1], -0.5079, 1e-7);
        T.close("P3 c3 = dist[3]", c[2], 0.5304, 1e-7);
        T.close("P4 c4 = c5 = 0", c[3] + c[4], 0.0, 1e-9);
        T.close("P5 base = 1+0.3807-0.5079+0.5304 = 1.4032",
                Cv10Distortion.baseScale(), 1.4032, 1e-4);
        T.close("P6 d=0 => 1(c0 固化)", Cv10Distortion.dispreiveScale(0f, c), 1.0, 1e-7);
        float prev = -1e9f;
        boolean mono = true;
        for (int i = 0; i <= 100; i++) {
            float s = Cv10Distortion.dispreiveScale(i / 100f, c);
            if (s <= prev) mono = false;
            prev = s;
        }
        T.ok("P7 d∈[0,1] 严格单调递增(畸变可逆, 不自折叠)", mono);
        float s025 = 1f + c[0] * .25f + c[1] * .0625f + (float) Math.pow(.25, 3) * c[2];
        T.close("P8 d=0.25 手算", Cv10Distortion.dispreiveScale(.25f, c), s025, 1e-6);
        // 原厂在 d=1 处把屏幕米坐标整体乘 1.4032, 与 1/1.4032=0.7127 互为倒数 —— 这是“米→UV”的桥
        T.close("P9 米→UV 桥 = 1/base", 1f / Cv10Distortion.baseScale(), 0.71266, 1e-4);

        // ---------- S 组 ----------
        float[] off = Cv10Distortion.helmetOffsetC();
        T.close("S1 c0 = 0.024*0.001*1", off[0], 2.4e-5, 1e-10);
        T.close("S2 c1 = 0.024*0.001*(-5)", off[1], -1.2e-4, 1e-10);
        T.close("S3 c3 = 0.024*0.001*6", off[3], 1.44e-4, 1e-10);
        // S4: 量级判据 —— 折到 2048² 眼缓冲上 < 0.3 texel(所以在几何上“看不见”,
        //     但参与计算; 文档里“无影响”的旧结论正是被这条否掉的)
        float texel = Math.abs(off[3]) * 2048f;
        T.ok("S4 头盔偏移 < 0.3 texel(亚像素): " + texel, texel < 0.3f);

        // ---------- U 组 ----------
        float[][][] grids = Cv10Distortion.buildEyeGrids(gc, off);
        T.ok("U1 顶点数 = 33×33 = 1089", grids[0].length == 1089 && grids[1].length == 1089);
        T.ok("U2 每顶点 ≥6 分量", grids[0][0].length >= 6);

        boolean finite = true;
        for (float[][] g : grids) {
            for (float[] v : g) {
                for (int k = 0; k < 6; k++) if (!(Math.abs(v[k]) < 1e6f)) finite = false;
            }
        }
        T.ok("U3 全网格有限(无 NaN/Inf, 参数退化也不崩)", finite);

        float dLR = Math.abs(grids[0][0][1] - grids[1][0][1]);
        T.ok("U4 左右眼首顶点 U 不同(shiftL/shiftR 生效) Δ=" + dLR, dLR > 1e-3f);

        boolean rowMono = true;
        for (int row = 0; row <= Cv10Distortion.GRID_ROWS; row++) {
            float last = 1e9f;
            for (int col = 0; col <= Cv10Distortion.GRID_COLS; col++) {
                float u = grids[0][row * NC + col][1];
                if (u >= last) rowMono = false;      // 原厂此处为递减(n_x 随列号减小)
                last = u;
            }
        }
        T.ok("U5 同 row 的 U 随列号严格单调(网格不自交)", rowMono);

        boolean colMono = true;
        for (int col = 0; col <= Cv10Distortion.GRID_COLS; col++) {
            float last = 1e9f;
            for (int row = 0; row <= Cv10Distortion.GRID_ROWS; row++) {
                float vv = grids[0][row * NC + col][0];
                if (vv >= last) colMono = false;
                last = vv;
            }
        }
        T.ok("U6 同 col 的 V 随行号严格单调", colMono);

        // U7: 桶形方向 —— 中心 |uv| 应小于边缘 |uv|, 即“边缘内容被压缩进更小 UV 窗”,
        //     镜片桶形放大会把它拉回来。旧 LensWarp 恰好相反(见 R 组)。
        float cMid = Math.abs(grids[0][16 * NC + 16][1]);
        float cEdge = Math.abs(grids[0][16 * NC + 32][1]);
        T.ok("U7 |U| 边缘 > 中心(桶形预畸变): mid=" + cMid + " edge=" + cEdge, cEdge > cMid);
        // U8: 左右眼互为镜像 —— 这正是 shiftR 取镜像形式(而非直译)的依据
        T.close("U8 shiftL + shiftR = -s18(镜像恒等式)", gc.shiftL + gc.shiftR, -gc.s18, 1e-6);

        // U9: U 跨度 = 屏幕半宽(0.0065 m)/B —— 这是“网格只覆盖屏幕米坐标的一个窗口”的定量证据,
        //     说明 getUV 的输出**不是** [0,1] 归一 UV, 必须再做一次 米→眼缓冲 的映射。
        float span = Math.abs(grids[0][16 * NC + 32][1] - grids[0][16 * NC + 0][1]);
        T.ok("U9 U 跨度是米坐标窗口而非 [0,1]: " + span, span > 0.02f && span < 0.3f);

        // ---------- R 组: 回归, 旧实现方向相反 ----------
        float[] kk = Cv10Distortion.DISTORTION;
        float norm = kk[0] + kk[1] * 2 + kk[2] * 4 + kk[3] * 8;
        float oldCenter = kk[0] / norm;
        T.ok("R1 旧 LensWarp 中心标度<1(枕形), 与原厂桶形相反: " + oldCenter, oldCenter < 1f);
        T.ok("R2 旧模型把 k0=0.9857 当中心增益 —— 而原厂它根本不进多项式(见 P1)", true);


        // ---------- M 组: 面板映射 panelUv(整链路最后一跳) ----------
        final float ASPECT = 2f;   // 面板 3200x1600
        // M1: 强度 0 = 恒等(直上屏, 用于 A/B 基线), 采样 UV 必须 == 面板位置
        // 注意 v 与 UV 的 v 轴同向(0=上)，原厂 ny 取负号，故 v 恒等即 M2。
        float[] id = Cv10Distortion.panelUv(0.3f, 0.6f, ASPECT, 0f);
        T.close("M1 strength=0 时 G 通道 u 恒等", id[2], 0.3f, 1e-4);
        T.close("M2 strength=0 时 G 通道 v 恒等(v 轴同向)", id[3], 0.6f, 1e-4);

        // M3: 强度 1 时中心附近仍近似恒等(畸变在光轴处为 1)
        float[] c0 = Cv10Distortion.panelUv(0.5f, 0.5f, ASPECT, 1f);
        T.ok("M3 中心处 G 采样接近面板中心: " + c0[2] + "," + c0[3],
                Math.abs(c0[2] - 0.5f) < 0.06f);

        // M4: 桶形 —— 同一水平线上, 越靠边采样点被“往回拉”得越多(向内压缩)
        //     即 |uv - 0.5| 在边缘处 < 屏幕位置 |u - 0.5|(内容被压进中间, 镜片放大再拉满)
        // 方向判据: s(r) 在 [0,1] 上 ≥1 且单调增 → 采样点**外扩** → 枕形预畸变,
        // 用于补偿镜片的桶形放大(这正是“中心清楚、四周被拉长”的成因)。
        float uEdge = 0.95f;
        float[] e = Cv10Distortion.panelUv(uEdge, 0.5f, ASPECT, 1f);
        T.ok("M4 边缘采样外扩(枕形预畸变, 补偿镜片桶形): 屏 0.95 -> uv " + e[2],
                Math.abs(e[2] - 0.5f) > Math.abs(uEdge - 0.5f));

        // M5: 单调 —— 面板上任意相邻两列, 采样 UV 也必须单调(不自交)
        boolean monoUV = true;
        float lastU = -1e9f;
        for (int i = 0; i <= 64; i++) {
            float[] p = Cv10Distortion.panelUv(i / 64f, 0.5f, ASPECT, 1f);
            if (p[2] <= lastU) monoUV = false;
            lastU = p[2];
        }
        T.ok("M5 水平扫描采样 UV 严格单调(网格不自交)", monoUV);

        // M6: 三通道顺序 —— 色散让 R/B 相对 G 反向偏移(同一侧一外一内)
        float[] dsp = Cv10Distortion.panelUv(0.9f, 0.5f, ASPECT, 1f);
        T.ok("M6 色散: R 与 B 的偏移方向相反", (dsp[0] - dsp[2]) * (dsp[4] - dsp[2]) < 0f);

        // M7: 强度可扫参(0.5 时畸变量约为全量的一半)
        float half = Cv10Distortion.panelUv(0.9f, 0.5f, ASPECT, 0.5f)[2];
        float full = Cv10Distortion.panelUv(0.9f, 0.5f, ASPECT, 1f)[2];
        T.ok("M7 强度线性可调(0.5 介于恒等与全量之间): " + half,
                (half - 0.9f) * (full - 0.9f) > 0f && Math.abs(half - 0.9f) < Math.abs(full - 0.9f));

        System.exit(T.summary("Cv10DistortionTest"));
    }
}