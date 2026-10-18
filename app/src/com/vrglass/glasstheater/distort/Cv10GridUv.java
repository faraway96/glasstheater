package com.vrglass.glasstheater.distort;

/**
 * Cv10GridUv —— 原厂 {@code VrVBO::getUV} 的**零参数闭合实现**。
 *
 * <h3>为什么单独一个类</h3>
 * {@link Cv10Pipeline#getUV} 是按反汇编"逐条抄指令"写的，但其中几个字段
 * （{@code [r5+0x5c]} 的 B、{@code [r5+0x34]} 的 P34、{@code s10} 的正负）
 * 在指令层看不出语义，历史上反复解错。本类用另一条路径重建同一个函数：
 * <b>只用实抓常数的语义量</b>，并用 1089 个实测顶点做回归。
 *
 * <h3>模型（已用全量实测闭合，最大误差 2.05e-06）</h3>
 * <pre>
 *   cu = col / cols                 cy = row / rows
 *
 *   su = V   - P34 * cu             V   = s10 + cA  = 0.032741250
 *   sv = W   - P4  * cy             W   = P4/2 - cB = 0.033206250
 *   r  = (su^2 + sv^2) / B^2
 *
 *   poly(r) = 0.9857 + 0.3807 r - 0.5079 r^2 + 0.5304 r^3
 *   f_k(r)  = (1 + c_k) + m_k r       （色散；G 通道 f=1）
 *
 *   out_k = -(su, sv) * poly(r) * f_k(r) / (B * poly(1))
 * </pre>
 *
 * <h3>常数全部来自运行时实抓，无一从网格拟合</h3>
 * <table>
 *   <tr><th>量</th><th>值</th><th>来源</th></tr>
 *   <tr><td>P4</td><td>0.066</td><td>mVrPhoneParams[+0x04] screenMeters</td></tr>
 *   <tr><td>B</td><td>0.032</td><td>VrGlassParams[+0x5c]</td></tr>
 *   <tr><td>P34</td><td>0.0594</td><td>VrVBO[+0x34] = 0.5*eyeSeparation(0.1188)</td></tr>
 *   <tr><td>s10</td><td>0.0327</td><td>VrVBO[+0x38] = B + 0.0007</td></tr>
 *   <tr><td>cA / cB</td><td>4.125e-5 / -2.0625e-4</td><td>VrVBO::setDistortion c[0]/c[1]</td></tr>
 *   <tr><td>poly</td><td>0.9857, 0.3807, -0.5079, 0.5304</td><td>GlassOpticalInfo</td></tr>
 *   <tr><td>色散</td><td>-0.003, -0.0079, 0.0056, 0.0078</td><td>VrGlassParams[+0x4c..0x58]</td></tr>
 * </table>
 *
 * <h3>两条与标定无关的独立验证</h3>
 * <pre>
 *   out_x = 0  ⇔  cu = V/P34 = 0.5511995   实测 0.5512021（差 2.6e-06）
 *   out_y = 0  ⇔  cy = W/P4  = 0.5031250   实测 0.5031215（差 3.5e-06）
 * </pre>
 * 过零点由常数直接决定（比值里 B、poly 全被约掉），两条同时命中说明常数语义没错。
 *
 * <p>该类的数值由 {@code Cv10GridUvTest} 用实测 CSV 的抽样点做回归。
 */
public final class Cv10GridUv {

    private Cv10GridUv() {
    }

    /** 网格分段：原厂 32x32 quad（VrDistortionRender::C1 @0x5f7c4 movs r2,#32）。 */
    public static final int COLS = 32;
    public static final int ROWS = 32;

    /** mVrPhoneParams[+0x04]：screenMeters。 */
    public static final float P4 = 0.066f;
    /** VrGlassParams[+0x5c]：getUV 的归一化除数。 */
    public static final float B = 0.032f;
    /** VrVBO[+0x34]：= 0.5 * eyeSeparation(0.1188)。 */
    public static final float P34 = 0.0594f;
    /** VrVBO[+0x38]（flag=1 分支）：= B + 0.0007。 */
    public static final float S10 = 0.0327f;
    /** VrVBO[+0x3c]（flag=0 分支）。 */
    public static final float S10_L = 0.0267f;
    /** VrVBO::setDistortion 的 c[0..3]（实抓）。 */
    public static final float CA = 4.125e-5f;
    public static final float CB = -2.0625e-4f;
    public static final float CA_L = -4.125e-5f;
    public static final float CB_L = 2.475e-4f;

    /** GlassOpticalInfo。 */
    public static final float[] POLY = { 0.9857f, 0.3807f, -0.5079f, 0.5304f };

    /** 色散：(偏移 c_k, 斜率 m_k)。G 为基准通道，反汇编里 ds1 不带偏移项。 */
    public static final float[] DISP_R = { -0.003f, -0.0079f };
    public static final float[] DISP_B = { 0.0056f, 0.0078f };

    /** poly(1.0) = 1.3889（三通道共用的归一化基准）。 */
    public static final float BASE = 1.3889f;

    /** su / sv 的常量项。 */
    public static float vConst(boolean right) {
        return right ? (S10 + CA) : (S10_L + CA_L);
    }

    public static float wConst(boolean right) {
        return P4 * 0.5f - (right ? CB : CB_L);
    }

    /** 畸变多项式。 */
    public static float poly(float r) {
        return POLY[0] + POLY[1] * r + POLY[2] * r * r + POLY[3] * r * r * r;
    }

    /** 色散因子 f_k(r)；G 返回 1。 */
    public static float dispersion(float r, int ch) {
        if (ch == 0) {
            return (1f + DISP_R[0]) + DISP_R[1] * r;
        } else if (ch == 2) {
            return (1f + DISP_B[0]) + DISP_B[1] * r;
        }
        return 1f;
    }

    /**
     * 一个网格顶点的三通道采样坐标。
     *
     * @param col   列 0..COLS
     * @param row   行 0..ROWS
     * @param right true = 右眼（flag=1 分支）
     * @param out   长度 &gt;= 6：[0][1]=R  [2][3]=G  [4][5]=B
     */
    public static void uv(int col, int row, boolean right, float[] out) {
        float cu = col / (float) COLS;
        float cy = row / (float) ROWS;
        float su = vConst(right) - P34 * cu;
        float sv = wConst(right) - P4 * cy;
        float r = (su * su + sv * sv) / (B * B);
        float p = poly(r) / (B * BASE);
        out[0] = -su * p * dispersion(r, 0);
        out[1] = -sv * p * dispersion(r, 0);
        out[2] = -su * p;
        out[3] = -sv * p;
        out[4] = -su * p * dispersion(r, 2);
        out[5] = -sv * p * dispersion(r, 2);
        /* G 是基准通道；R/B 各乘一个 1 次色散因子。 */
        out[2] = -su * p;
        out[3] = -sv * p;
    }
}
