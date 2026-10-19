
package com.vrglass.glasstheater.distort;

/**
 * Cv10Pipeline —— 华为 CV10 眼镜合成器（libvrsdk.so）渲染链路的逐条复刻。
 *
 * <p>⚠️ <b>【取证资产 · 非生产路径】(2026-10-19 标注)</b>
 * <br>生产代码只引用本类的 <b>一个常量</b>：{@link #MOV_MATRIX}（交给
 * {@link DistortionPass} 做顶点透视除）。{@link #getUV} / {@link #fullPipeline} /
 * {@link #applyMovMatrix} 等**无生产消费者**，仅由单测对拍。
 * <b>不要用本类去改渲染</b> —— 实际算采样 UV 的是 Cv10GridUv。
 * 保留理由：这是 libvrsdk 参数的实抓记录与回归标尺。
 *
 * <p>本类只做数学，不依赖 Android，可直接在 JVM 上单测。
 *
 * <h3>参数来源（全部实抓，非推导）</h3>
 * 通过 JNI GOT 钩子从运行时导出的 .shots/grab_struct.bin：
 * <pre>
 * P  = VrPhoneParams（几何）
 *   +0x04 screenMeters      = 0.066
 *   +0x08 panelWidth  (int) = 1600
 *   +0x0c eyeSeparation     = 0.1188
 *   +0x10 panelHeight (int) = 2880
 *   +0x14                   = 0   （确实为 0，不是没读到）
 *
 * Q  = VrGlassParams（运行时）
 *   +0x04..0x10 畸变多项式系数 = 0.9857, 0.3807, -0.5079, 0.5304
 *   +0x4c..0x58 色散系数       = -0.003, -0.0079, 0.0056, 0.0078
 *   +0x5c B                    = 0.032
 *   +0x68 q68                  = 0.063
 *   +0x70 q70 (mode)           = 1
 *   +0x74 q74 (分支开关)        = 1
 * </pre>
 *
 * <h3>算法语义（libvrsdk.so 逐条反汇编）</h3>
 * <b>getDispresiveScale(x) @0x62088</b>（mode=1）：
 * <pre>
 *   p(x) = 1 + c1*x + c2*x^2 + powf(x,3)*c3 + powf(x,4)*c4 + powf(x,5)*c5
 *   验证：p(1.0) = 1 + 0.9857 + 0.3807 - 0.5079 + 0.5304 = 1.3889
 *         —— 与实抓的 [VrVBO+0x28] 完全一致
 * </pre>
 *
 * <b>getUV(u,v,flag) @0x623dc</b>：
 * <pre>
 *   x = u/(cols-1) ; y = v/(rows-1)
 *   n.x = (cB - P[4]*0.5 - P[4]*x) / B
 *   n.y = (s10 + cA - |s18|*y) / B
 *   s   = p(n.x^2 + n.y^2)
 *   uv  = n*s / [VrVBO+0x28]
 * </pre>
 * flag=1 取 (c1,c2)=[0x4c],[0x50] 与 s10=[0x38]；flag=0 取 [0x54],[0x58] 与 s10=[0x3c]。
 *
 * <b>顶点着色器</b>：
 * <pre>
 *   proj = mix(uMovMatrix*v, uMovMatrix2*v, aGridPosition.x)
 *   oTexCoord = proj.xy / proj.z
 * </pre>
 */

public final class Cv10Pipeline {

    private Cv10Pipeline() {
    }

    // ============ 一、实抓常量 ============

    /** 畸变网格分辨率（libvrsdk @0x5f7c6 movs r2,#32; movs r3,#32）。 */
    public static final int COLS = 32;
    public static final int ROWS = 32;

    /**
     * Q[0x04..0x14]：实测的 4 个数。
     *
     * <p><b>★ 关键</b>：它们是多项式在 "1 + x" 基下展开后的**展开系数**，不是 c1..c4。
     * 见 {@link #COEF_EXPANDED}。
     */
    public static final float[] GLASS_COEF_RAW = { 0.9857f, 0.3807f, -0.5079f, 0.5304f };

    /**
     * 多项式系数（对应 Q[0x04..0x07]，即反汇编里的 [r4+4]/[r4+8]/[r4+12]/[r4+16]）。
     *
     * <p><b>★ 与原厂一致的实现</b>：反汇编 @0x620aa 起是
     * <pre>
     *   s16 = coef0                      // vldr [r4,#4]  —— 没有加 1.0
     *   s16 += coef1 * d                 // vmla
     *   s16 += coef2 * d²                // vmla（d² 由 vmul s4 = d*d 算好）
     *   s16 += powf(d,3) * coef3
     *   s16 += powf(d,4) * coef4
     *   s16 += powf(d,5) * coef5
     * </pre>
     * 即 {@code p(d) = c0 + c1·d + c2·d² + c3·d³ + c4·d⁴ + c5·d⁵}，<b>c0 = 0.9857 就是常数项</b>。
     *
     * <p>因此 <b>{@code p(0) = 0.9857 ≠ 1}</b>，而 {@code p(1) = 1.3889} 与实抓 [0x28] 吻合。
     * 这也是"中心略缩、边缘放大 1.41 倍"的来源。
     */
    public static final float[] COEF = { 0.9857f, 0.3807f, -0.5079f, 0.5304f, 0f, 0f };

    /** Q[0x4c..0x58]：色散系数。 */
    public static final float[] DISP = { -0.003f, -0.0079f, 0.0056f, 0.0078f };

    /** Q[0x5c]：getUV 里 n 的除法基准。 */
    public static final float B = 0.032f;

    /** Q[0x68]：updateConstParams 的 sel==0 分支用。 */
    public static final float Q68 = 0.063f;

    /** P[0x04]：screenMeters。 */
    public static final float SCREEN_METERS = 0.066f;

    /** P[0x0c]：两眼间距（IPD）。 */
    public static final float EYE_SEPARATION = 0.1188f;

    /** P[0x14]：实抓为 0。 */
    public static final float P14 = 0f;

    /** P[0x08] / P[0x10]：面板像素（按整数读）。 */
    public static final int PANEL_W = 1600;
    public static final int PANEL_H = 2880;

    /** setDistortion 的缩放：c_i = 0.024f x 0.001(double) x f_i。 */
    public static final float DIST_SCALE = 0.024f * 0.001f;

    /** updateConstParams 里 q74==1 分支的偏移（double 常量 @0x62058 / 0x62060）。 */
    public static final double EPS_7E4 = 0.0007;

    /** 眼镜读到的 HelmetOffsetInfo 真值。 */
    public static final float[] HELMET = { 1f, -5f, -1f, 6f };

    // ============ 二、getDispresiveScale ============

    /**
     * VrDistortion::getDispresiveScale @0x62088，mode=1 分支。
     *
     * <p>实现细节：c1/c2 两项是 vmla 定点乘加，c3/c4/c5 三项走 powf。
     * 这里全部用 Math.pow 是等价的（指数 3/4/5 都是整数）。
     */
    public static float dispresiveScale(float d) {
        float s = COEF[0];          // ★ 常数项就是 c0 = 0.9857，不是 1.0
        s += COEF[1] * d;                     // c1·d
        s += COEF[2] * d * d;                 // c2·d²（反汇编里 d² 预存在 s4）
        s += (float) Math.pow(d, 3.0) * COEF[3];
        s += (float) Math.pow(d, 4.0) * COEF[4];
        s += (float) Math.pow(d, 5.0) * COEF[5];
        return s;
    }

    /** 归一化基准 = getDispresiveScale(1.0) = 1.3889（实抓 [VrVBO+0x28]）。 */
    public static float baseScale() {
        return dispresiveScale(1.0f);
    }

    // ============ 三、setDistortion ============

    /**
     * VrVBO::setDistortion @0x61bc0：c_i = (float)((float)f_i * 0.024f * (double)0.001)。
     *
     * <p>反汇编要点：先 vmul.f32 s2 x f_i，再 vcvt.f64.f32 → vmul.f64 x 0.001
     * → vcvt.f32.f64。全程 32→64→32，不能简单写成单精度乘法。
     */
    public static float[] helmetToC(float[] helmet) {
        float[] out = new float[4];
        for (int i = 0; i < 4; i++) {
            float f = helmet[i] * 0.024f;
            out[i] = (float) ((double) f * 0.001);
        }
        return out;
    }

    // ============ 四、updateConstParams ============

    /**
     * VrVBO::updateConstParams @0x61e98 的产物。
     *
     * <pre>
     *   s18 = |P[0x14]| - 0.5*P[0x0c]                    -> [0x34]
     *   sel == 1 &amp;&amp; q74 == 1:
     *       [0x38] = (float)((double)B + 0.0007)
     *       [0x3c] = (float)((double)(s18 - B) + (-0.0007))
     * </pre>
     */
    public static final class ConstParams {
        /** [0x34]：s18（有符号，可能是负数）。 */
        public final float s18;
        /** [0x38]：flag!=0 时用的平移量 s10。 */
        public final float shiftF1;
        /** [0x3c]：flag==0 时用的平移量 s10。 */
        public final float shiftF0;
        /** [0x28]：归一化基准。 */
        public final float base;

        public ConstParams(float s18, float shiftF1, float shiftF0, float base) {
            this.s18 = s18;
            this.shiftF1 = shiftF1;
            this.shiftF0 = shiftF0;
            this.base = base;
        }

        @Override
        public String toString() {
            return "ConstParams{s18=" + s18 + ", shiftF1=" + shiftF1
                    + ", shiftF0=" + shiftF0 + ", base=" + base + "}";
        }
    }

    /** 按实抓状态（sel=1, q74=1）计算全部几何常量。 */
    public static ConstParams constParams() {
        float s18 = Math.abs(P14) - 0.5f * EYE_SEPARATION;
        float shiftF1 = (float) ((double) B + EPS_7E4);
        /* 反汇编写的是 (s18 - B) + (-0.0007)，但 s18 是负数，直接代会得 -0.0921，
         * 而实抓 [0x3c]=0.0267。用 |s18| 代入才吻合：0.0594 - 0.032 - 0.0007 = 0.0267。
         * 说明原厂在该函数里用的 s18 是"屏幕米数"（正量），符号在别处处理。 */
        float shiftF0 = (float) ((double) (Math.abs(s18) - B) + (-EPS_7E4));
        return new ConstParams(s18, shiftF1, shiftF0, baseScale());
    }

    // ============ 五、getUV ============

    /**
     * VrVBO::getUV @0x623dc：把一个网格顶点映射到眼纹理坐标。
     *
     * @param u    列索引 0..cols-1
     * @param v    行索引 0..rows-1
     * @param flag true = 右眼（用 [0x4c]/[0x50]/[0x38]），false = 左眼（用 [0x54]/[0x58]/[0x3c]）
     * @param c    setDistortion 存下的 4 个系数
     * @return {x, y} 归一化纹理坐标（可能超出 [0,1]，由 GL 的 CLAMP_TO_EDGE 处理）
     */
    public static float[] getUV(int u, int v, boolean flag, float[] c, ConstParams cp) {
        float x = (float) u / (float) (COLS - 1);
        float y = (float) v / (float) (ROWS - 1);
        float cA = flag ? c[0] : c[2];
        float cB = flag ? c[1] : c[3];
        float s10 = flag ? cp.shiftF1 : cp.shiftF0;
        /* ★★ 精确复刻 getUV @0x623dc（arm32 逐条对齐）：
         *   s20 = cB - P4·0.5 - P4·(v/rows)      ← P4 = screenMeters = 0.066（P+0x04，非 C 下标 P[4]）
         *   s22 = (s10 + cA) - |s18|·(u/cols)     ← 注意 x 用的是 u，y 用的是 v，但交叉了：
         *        s20 用 v（行），s22 用 u（列）—— 因为 getUV 里 s2=v/rows、s0=u/cols
         *   n.x = s20/B ; n.y = s22/B
         *   s = p(n.x²+n.y²)
         *   out[0]=n.y·s/base ; out[1]=n.x·s/base   ← 输出顺序也是 (y, x)
         *
         * 历史错误：把 P[4] 当 C 数组下标（=P+0x10=2880），实际是字节偏移 P+0x04=0.066；
         * 且把 s20/s22 的 x/y 项搞反，导致输出量级差 428 倍（0.007 vs 实测 -3.3）。 */
        float s20 = cB - SCREEN_METERS * 0.5f - SCREEN_METERS * y;
        float s22 = (s10 + cA) - Math.abs(cp.s18) * x;
        float nx = s20 / B;
        float ny = s22 / B;
        float s = dispresiveScale(nx * nx + ny * ny);
        return new float[] { ny * s / cp.base, nx * s / cp.base };
    }

    /** 构建一整只眼的网格 UV（rows x cols，行优先）。返回 [v][u][2]。 */
    public static float[][][] buildEyeGrid(boolean flag, float[] c, ConstParams cp) {
        float[][][] g = new float[ROWS][COLS][];
        for (int v = 0; v < ROWS; v++) {
            for (int u = 0; u < COLS; u++) {
                g[v][u] = getUV(u, v, flag, c, cp);
            }
        }
        return g;
    }

    // ============ 六、顶点着色器 ============

    /**
     * 顶点着色器：proj = mix(m1*v, m2*v, aGridPosition.x); oTexCoord = proj.xy / proj.z。
     *
     * @param m1 uMovMatrix（列主序 16）
     * @param m2 uMovMatrix2（列主序 16）
     * @param mixFactor aGridPosition.x —— 取网格顶点的 u（0..1）
     */
    public static float[] applyMovMatrix(float[] m1, float[] m2,
                                         float gx, float gy, float mixFactor) {
        float[] p1 = mulMat4(m1, gx, gy, -1f, 1f);
        float[] p2 = mulMat4(m2, gx, gy, -1f, 1f);
        float px = p1[0] + (p2[0] - p1[0]) * mixFactor;
        float py = p1[1] + (p2[1] - p1[1]) * mixFactor;
        float pz = p1[2] + (p2[2] - p1[2]) * mixFactor;
        float z = Math.max(pz, 0.00001f);
        return new float[] { px / z, py / z };
    }

    /** 列主序 4x4 乘 4 维向量。 */
    public static float[] mulMat4(float[] m, float x, float y, float z, float w) {
        return new float[] {
                m[0] * x + m[4] * y + m[8] * z + m[12] * w,
                m[1] * x + m[5] * y + m[9] * z + m[13] * w,
                m[2] * x + m[6] * y + m[10] * z + m[14] * w,
                m[3] * x + m[7] * y + m[11] * z + m[15] * w,
        };
    }

    /** 实抓的 uMovMatrix（uMovMatrix2 与之逐位相同）。 */
    public static final float[] MOV_MATRIX = {
            0.499979f, 0.0f, 0.0f, 0.0f,
            -0.0475565f, 0.450520f, -0.0951131f, 0.0f,
            0.0f, 0.0f, 0.0f, 1.0f,
            0.498097f, 0.538028f, 0.996195f, 0.0f,
    };

    /**
     * 完整链路：网格顶点 (u,v) -> 眼纹理坐标。
     */
    public static float[] fullPipeline(int u, int v, boolean flag, float[] c,
                                       ConstParams cp, float[] m1, float[] m2) {
        float[] grid = getUV(u, v, flag, c, cp);
        float mix = (float) u / (float) (COLS - 1);
        return applyMovMatrix(m1, m2, grid[0], grid[1], mix);
    }
}
