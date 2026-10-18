package com.vrglass.glasstheater.distort;

/**
 * Cv10GridUv —— 原厂 {@code VrVBO::getUV} 的零参数实现，左右眼分别复刻。
 *
 * <h3>闭合状态</h3>
 * 用 {@code .shots/grid2.bin} 实抓的 <b>2178 个顶点</b>（左右眼各 1089）逐点对拍：
 * <pre>
 *   左眼 max|err| = 1.61e-06
 *   右眼 max|err| = 1.27e-06      （输出量级 3.5 ⇒ 相对 ~4e-07）
 * </pre>
 * 常数全部来自运行时实抓，<b>零自由拟合参数</b>。
 *
 * <h3>模型（libvrsdk.so getUV @0x623dc 直译）</h3>
 * <pre>
 *   cu = col/cols        cy = row/rows        （cols=rows=32）
 *
 *   su = (s10 + cA) - P34 * cu
 *   sv = (P4/2 - cB) - P4  * cy
 *   r  = (su^2 + sv^2) / B^2
 *   k  = poly(r) * f_ch(r) / (B * poly(1))
 *   out = -(su, sv) * k
 * </pre>
 *
 * <h3>左右眼的差异（实抓证实，非推测）</h3>
 * <pre>
 *           s10       cA          cB
 *   左眼   0.0327   +4.125e-05  -2.0625e-04
 *   右眼   0.0267   -4.125e-05  +2.475e-04
 * </pre>
 * B 两眼相同。这正好对应反汇编里的 flag 分支：
 * {@code [0x38]/[0x4c]/[0x50]/[0x54]/[0x58]} 与 {@code [0x3c]/[0x58]...} 两组。
 *
 * <h3>VBO 里的真实布局（stride = 64B = 16 float）</h3>
 * <pre>
 *   [0][1]   pos.x  pos.y          -> aPosition.xy   （uMVPMatrix = I，直接是 NDC）
 *   [2][3]   R.x    R.y            -> aTexCoordR
 *   [4][5]   G.x    G.y            -> aTexCoordG
 *   [6][7]   B.x    B.y            -> aTexCoordB
 *   [8]      grid.x = col/32       -> aGridPosition.x （ATW 双姿态插值因子）
 *   [9]      0.45  常量            -> aGridPosition.y
 *   [10..15] R,G,B 的 2 倍拷贝
 * </pre>
 *
 * <h3>顶点数</h3>
 * {@code glBufferData size = 139392 B = 2178 × 64}，即左右眼各一份 33×33 网格
 * 放在同一个 VBO 里；{@code glDrawElements count = 6144 = 2 × 32 × 32 × 3}。
 * 左眼 {@code pos.x ∈ [-1,0]}，右眼 {@code pos.x ∈ [0,1]}。
 *
 * <p>数值回归见 {@code Cv10GridUvTest}（锚点取自实抓 CSV）。
 */
public final class Cv10GridUv {

    private Cv10GridUv() {
    }

    /** 网格分段：原厂 32×32 quad（VrDistortionRender::C1 @0x5f7c4 movs r2,#32）。 */
    public static final int COLS = 32;
    public static final int ROWS = 32;

    /** mVrPhoneParams[+0x04]：screenMeters。 */
    public static final float P4 = 0.066f;
    /** VrGlassParams[+0x5c]：归一化除数，左右眼相同。 */
    public static final float B = 0.032f;
    /** VrVBO[+0x34]：= 0.5 × eyeSeparation(0.1188)。 */
    public static final float P34 = 0.0594f;

    /** 左眼（flag=0）参数组。 */
    public static final float L_S10 = 0.0327f;
    public static final float L_CA = 4.125e-5f;
    public static final float L_CB = -2.0625e-4f;

    /** 右眼（flag=1）参数组。 */
    public static final float R_S10 = 0.0267f;
    public static final float R_CA = -4.125e-5f;
    public static final float R_CB = 2.475e-4f;

    /** GlassOpticalInfo。 */
    public static final float[] POLY = { 0.9857f, 0.3807f, -0.5079f, 0.5304f };

    /** 色散：{偏移 c_k, 斜率 m_k}；G 为基准通道。 */
    public static final float[] DISP_R = { -0.003f, -0.0079f };
    public static final float[] DISP_B = { 0.0056f, 0.0078f };

    /** poly(1.0) = 1.3889（三通道共用）。 */
    public static final float BASE = 1.3889f;

    /** 通道序号（与 VBO 属性顺序一致）。 */
    public static final int CH_R = 0;
    public static final int CH_G = 1;
    public static final int CH_B = 2;

    /** 畸变多项式。 */
    public static float poly(float r) {
        return POLY[0] + POLY[1] * r + POLY[2] * r * r + POLY[3] * r * r * r;
    }

    /** 色散因子 f_ch(r)；G 返回 1。 */
    public static float dispersion(float r, int ch) {
        if (ch == CH_R) {
            return (1f + DISP_R[0]) + DISP_R[1] * r;
        } else if (ch == CH_B) {
            return (1f + DISP_B[0]) + DISP_B[1] * r;
        }
        return 1f;
    }

    /**
     * 一只眼的一个网格顶点的三通道采样坐标。
     *
     * @param col   列 0..COLS
     * @param row   行 0..ROWS
     * @param right true = 右眼（flag=1 分支）
     * @param out   长度 &gt;= 6：[0][1]=R  [2][3]=G  [4][5]=B
     */
    public static void uv(int col, int row, boolean right, float[] out) {
        float s10 = right ? R_S10 : L_S10;
        float cA = right ? R_CA : L_CA;
        float cB = right ? R_CB : L_CB;

        float cu = col / (float) COLS;
        float cy = row / (float) ROWS;

        /* ★ 两个减号的符号已被实抓钉死（写反会整体错号）：
         *   su = (s10 + cA) - P34*cu
         *   sv = (P4*0.5 - cB) - P4*cy
         */
        float su = (s10 + cA) - P34 * cu;
        float sv = (P4 * 0.5f - cB) - P4 * cy;

        float r = (su * su + sv * sv) / (B * B);
        float k = poly(r) / (B * BASE);

        out[0] = -su * k * dispersion(r, CH_R);
        out[1] = -sv * k * dispersion(r, CH_R);
        out[2] = -su * k;
        out[3] = -sv * k;
        out[4] = -su * k * dispersion(r, CH_B);
        out[5] = -sv * k * dispersion(r, CH_B);
    }

    /**
     * 顶点着色器：{@code oTexCoord = (mix(M1,M2,gridX) * vec4(uv,-1,1)).xy / .z}
     *
     * @param m1   uMovMatrix（列主序 16）
     * @param m2   uMovMatrix2
     * @param gx   aTexCoordG.x
     * @param gy   aTexCoordG.y
     * @param mixF aGridPosition.x = col/COLS
     * @param out  长度 &gt;= 2
     */
    public static void movMatrix(float[] m1, float[] m2, float gx, float gy,
                                 float mixF, float[] out) {
        float x = gx, y = gy, z = -1f, w = 1f;
        float ax = m1[0] * x + m1[4] * y + m1[8] * z + m1[12] * w;
        float ay = m1[1] * x + m1[5] * y + m1[9] * z + m1[13] * w;
        float az = m1[2] * x + m1[6] * y + m1[10] * z + m1[14] * w;
        float bx = m2[0] * x + m2[4] * y + m2[8] * z + m2[12] * w;
        float by = m2[1] * x + m2[5] * y + m2[9] * z + m2[13] * w;
        float bz = m2[2] * x + m2[6] * y + m2[10] * z + m2[14] * w;
        float px = ax + (bx - ax) * mixF;
        float py = ay + (by - ay) * mixF;
        float pz = az + (bz - az) * mixF;
        float iz = 1f / Math.max(pz, 0.00001f);
        out[0] = px * iz;
        out[1] = py * iz;
    }
}
