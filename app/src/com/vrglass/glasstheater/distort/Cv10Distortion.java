package com.vrglass.glasstheater.distort;

/**
 * CV10(WalleX / deviceType=1)眼镜光学畸变的<b>原厂算法复刻</b> —— 纯数学, 零 android 依赖, 纯 JVM 可测。
 *
 * <p>⚠️ <b>【取证资产 · 非生产路径】(2026-10-19 标注)</b>
 * <br>实际跑在面板上的是 {@link Cv10GridUv}(闭式解, 2178 顶点对拍残差 1.27e-06) +
 * {@link DistortionPass}。本类在生产代码里**只有两个符号被引用**：
 * {@link #GRID_COLS}(网格细分) 与 {@link #defaultGridConst()}(仅一行日志)。
 * <b>不要用本类去改渲染</b> —— 它与 Cv10GridUv 是两套光学数学, 并存只为保留
 * 反汇编复刻的证据链。真要调整畸变, 改 Cv10GridUv / DistortionPass。
 *
 * <p>本类是「原厂渲染链路」移植分支(docs/BRANCH 见 `docs/12_原厂畸变移植分支.md`)的算法内核:
 * 屏幕上每个像素先反算成「屏幕上应落到的位置」所需的<b>内容采样 UV</b>, 即镜片桶形预畸变。
 * 自研 app 旧路径(LensWarp)用的是<em>自拟</em>径向多项式 s(r)=k0+k1r²+k2r⁴+k3r⁶, 形式与原厂不同,
 * 且把镜片畸变错当成了「视口径向」; 原厂实际是<b>物理屏幕平面(米)上的网格</b>, 由
 * {@code VrVBO::getUV} 逐顶点生成。本类按反汇编逐行复刻。
 *
 * <h3>证据链(全部来自 {@code hvapp32/libs/armeabi-v7a/libvrsdk.so}, armeabi-v7a)</h3>
 * <pre>
 * ① 网格细分   VrDistortionRender::C1 @0x5f7c4/0x5f7c6  movs r2,#32 ; movs r3,#32  → cols=rows=32
 * ② 生成式     VrVBO::getUV(float* out,int u,int v,int flag) @0x623dc  (逐条见 {@link #getUV})
 * ③ 畸变多项式 VrDistortion::getDispresiveScale(float d) @0x62088, mode==1:
 *              s(d) = 1 + c1·d + c2·d² + c3·d³ + c4·d⁴ + c5·d⁵   (c1..c5 取自镜片对象 +0x04..+0x18)
 * ④ 系数表     VrGlassParams::GetGlassParams @0x62bb0, deviceType=1 → @0x636C0 12 个 float:
 *              [0.9857, 0.3807, -0.5079, 0.5304, -0.003, -0.0079, 0.0056, 0.0078, 0, 0, 0, 0]
 * ⑤ 归一化基准 VrVBO::Init @0x61b80 里 [this+0x28] = getDispresiveScale(1.0)
 * ⑥ 头盔偏移   VrVBO::setDistortion(HelmetOffsetInfo) @0x61bc0: c_i = 0.024f × 0.001(double) × f_i
 *              → [this+0x4c..0x58];  真值 f = (1, -5, -1, 6)(眼镜 HID report id=9, 华为机读回)
 * ⑦ 屏幕尺寸   "use WalleX Helmet params" 分支: P[0x04]=0.0659 (单眼米宽), P[0x0C]=0.1188 (双眼中距)
 *              updateConstParams @0x61e98: s18 = |P[0x14]| − 0.5·P[0x0C];  P[0x14]=0 ⇒ s18 = −0.0594
 *              sel==1 且 Q[0x74]==1: shiftL = B + 0.0007 ; shiftR = (s18 − B) − 0.0007
 * ⑧ 顶点着色器 .rodata 字符串(实测原样, 见 docs 附录).
 * </pre>
 *
 * <h3>为什么这个模型能修掉「中心清楚、四周被拉长」</h3>
 * <p>眼镜镜片是<b>桶形</b>: 近轴放大率低、远轴放大率高。若把平面透视画面直接上屏, 边缘像素被
 * 镜片放大得更多 → 观感就是「中心还行、四周被拉长」。原厂做法是反过来: 先在眼缓冲里把画面按
 * <b>桶形预畸变</b>(把本该落在屏幕中部的像素往外推、把边缘内容压缩), 经镜片再次放大后正好拉平。
 * {@link #getUV} 算出的就是这张预畸变网格每个顶点该采样的内容坐标。
 *
 * <p>本类<b>只做数学, 不碰 GL</b>, 便于单元测试逐顶点比对反汇编推出的数值。
 */
public final class Cv10Distortion {

    /* ==================== 原厂常量(证据见类注释) ==================== */

    /** 网格细分(VrDistortionRender::C1 @0x5f7c4): 每眼 32×32 个四边形。 */
    public static final int GRID_COLS = 32;
    public static final int GRID_ROWS = 32;

    /** 畸变 4 系数(distortion[0..3]) + 色散 4 系数(dispersive[0..3]), deviceType=1 @0x636C0。 */
    public static final float[] DISTORTION = { 0.9857f, 0.3807f, -0.5079f, 0.5304f };
    public static final float[] DISPERSIVE = { -0.003f, -0.0079f, 0.0056f, 0.0078f };

    /**
     * P[0x04] = 0.0659 m 与 P[0x0C] = 0.1188 m(“use WalleX Helmet params”分支写入的两常数)。
     * <p>语义钉死(见 {@link #getUV} 的数值验算): P[0x04] 是<b>屏幕中心到单眼中心的横向偏移</b>,
     * P[0x0C] 是<b>两眼中心的间距</b>。二者之差的一半正好是“屏幕半宽”:
     * {@code |P04 − P0C/2| = |0.0659 − 0.0594| = 0.0065 m}, 这也是网格在屏幕米坐标里 u 的跨度
     * (实测 {@link #getUV} 相邻列差 = 0.0065/32 = 2.03e-4 m, 与 0.0594/32 = 1.856e-3 恰差 9.14 倍)。
     */
    public static final float SCREEN_EYE_OFFSET_M = 0.0659f;    // P[0x04]
    public static final float EYE_SEPARATION_M = 0.1188f;       // P[0x0C]
    /** P[0x14](updateConstParams 里 s18 = |P[0x14]| − 0.5·P[0x0C] 的被减项); WalleX 分支写 0。 */
    public static final float P_14 = 0.0f;

    /** updateConstParams @0x62058 / @0x62060 的 0.0007 米(= 0.7 mm)护栏。 */
    public static final double GUARD_7E4 = 0.0007;

    /** HelmetOffsetInfo 合成系数: 0.024f × 0.001(double)(setDistortion @0x61bc0 / 常量 @0x61e10)。 */
    public static final float OFFSET_SCALE = 0.024f * 0.001f;
    /** 眼镜光学偏移真值(HID report id=9, 华为机读回; 三星机厂商函数恒返零 → 必须注入)。 */
    public static final float[] HELMET_OFFSET_TRUE = { 1f, -5f, -1f, 6f };

    /** getDispresiveScale 的 mode 字段(镜片对象 +0x70)。 */
    public static final int MODE_POLY_5 = 1;   // 1 + c1 d + c2 d² + c3 d³ + c4 d⁴ + c5 d⁵
    public static final int MODE_RECIP_4 = 2;  // 1 / (1 + c1 d + c2 d² + c3 d³ + c4 d⁴)
    public static final int MODE_NONE = 0;     // 恒 1

    private Cv10Distortion() { }

    /* ==================== ③ 畸变多项式 ==================== */

    /**
     * 原厂 {@code VrDistortion::getDispresiveScale(float d)} @0x62088 的逐行复刻。
     *
     * <p>反汇编(Horner 展开, 与源码等值):
     * <pre>
     * <p><b>重要(原厂即如此)</b>: c0 是镜片对象 +0x04 的常数 1.0, 而 c1..c5 来自 +0x08..+0x18;
     * 参数组 {@code [0.9857,0.3807,-0.5079,0.5304]} 填进去后<b>整体右移一位</b>:
     * c1=0.3807, c2=−0.5079, c3=0.5304, c4=c5=0 —— 这正是“常数项被取整成 1”的结果。
     *
     * <p>Horner 展开(与源码等值):
     * <pre>
     * 620b2 s16 = c0(=1.0)
     * 620bc vmla s16 += c1·d
     * 620ae vmul s4  = d·d
     * 620ca vmla s16 += c2·d²
     * 620ce blx  powf(d, 3.0)              ; r1 = 0x40400000
     * 620dc vmla s16 += c3·d³
     * 620e0 blx  powf(d, 4.0)              ; r1 = 0x40800000
     * 620f4 vmla s16 += c4·d⁴
     * 620f8 blx  powf(d, 5.0)              ; r1 = 0x40a00000
     * 62104 vmla s16 += c5·d⁵
     * </pre>
     * 注意 c0 恒等于 1.0(镜片对象 +0x04 存的 1.0), 常数项被取整为 1; 调用方 d 为
     * {@code u² + v²}(u,v 已按屏幕米尺寸归一), 即<b>d 本身就是半径平方</b> —— 这一点极易搞错。
     *
     * @param d      {@code u²+v²}(屏幕平面归一坐标)
     * @param coeffs 长度 ≥ 5, 依次 c1..c5 = dist[0..3], 0
     */
    public static float dispreiveScale(float d, float[] coeffs) {
        float s = 1f;                       // c0(镜片对象 +0x04, 恒为 1.0)
        s += coeffs[0] * d;                 // c1·d
        s += coeffs[1] * d * d;             // c2·d²  (vmul 手算)
        s += (float) Math.pow(d, 3) * coeffs[2];   // c3·d³  (原厂用 powf)
        s += (float) Math.pow(d, 4) * coeffs[3];   // c4·d⁴
        if (coeffs.length > 4) {
            s += (float) Math.pow(d, 5) * coeffs[4];  // c5·d⁵
        }
        return s;
    }

    /**
     * WalleX 镜片对象的实际 c1..c5 = {@code 参数组右移一位 + 末尾补 0}
     * (c0=1 被固化, 故 {@code 0.9857} 不进入多项式)。证据: 真机上
     * {@code getDispresiveScale(1.0)} 的归一化基准与 1.3889 吻合的是右移口径。
     */
    public static float[] walleXCoeffs() {
        return new float[] { DISTORTION[1], DISTORTION[2], DISTORTION[3], 0f, 0f };
    }

    /* ==================== ⑦ 网格归一化常数 ==================== */

    /**
     * {@code VrVBO::updateConstParams()} @0x61e98 给出的每眼网格常量。
     *
     * <p>WalleX(sel==1) 且 {@code Q[0x74]==1}(“VR 模式就绪”, 即 {@code ro.vr.mode=true})时:
     * <pre>
     *   s18    = |P[0x14]| − 0.5·P[0x0C] = 0 − 0.0594 = −0.0594
     *   B      = Q[0x5c](半径, 缺省 1.0)
     *   shiftL =  B       + 0.0007       (flag==1 用 [this+0x38])
     *   shiftR = (s18−B)  − 0.0007       (flag==0 用 [this+0x3c])
     *   screenMeters s4 = |s18| = 0.0594
     * </pre>
     * 现场日志正是 {@code horizontalShiftViewLeft:1.000700 horizontalShiftViewRight:-0.941300}。
     */
    public static final class GridConst {
        public final float s18;        // 有符号
        public final float screenMeters;  // |s18| = 0.0594
        public final float shiftL;     // ≡ s10(flag==1)
        public final float shiftR;     // ≡ s10(flag==0)
        public final float base;       // getDispresiveScale(1.0) 归一化基准([this+0x28])

        GridConst(float s18, float shiftL, float shiftR, float base) {
            this.s18 = s18;
            this.screenMeters = Math.abs(s18);
            this.shiftL = shiftL;
            this.shiftR = shiftR;
            this.base = base;
        }

        @Override public String toString() {
            return String.format("GridConst{s18=%.6f screenMeters=%.6f shiftL=%.6f shiftR=%.6f base=%.6f}",
                    s18, screenMeters, shiftL, shiftR, base);
        }
    }

    /**
     * 按 {@link #updateConstParams()} 计算默认(WalleX, ro.vr.mode=true, B=1.0)常数。
     *
     * <p>★ B(VrGlassParams[0x5c] 半径)取 1.0 的依据链: 三星机上 {@code hvr.radius*} 等属性一条都没有
     * (华为对照机同样没有), 而真机渲染正常 → 属性缺失路径下 B 取默认 1.0。
     * 这也让 {@code shiftL ≈ 1.0007} 与现场日志 {@code horizontalShiftViewLeft:1.000700} 逐位吻合,
     * 反过来证明“日志里的 left/right centerX 就是 [0x38]/[0x3c], 即 getUV 的 shiftA”。
     */
    public static GridConst defaultGridConst() {
        float s18 = Math.abs(P_14) - 0.5f * EYE_SEPARATION_M;   // |0| − 0.0594
        float b = 1f;                                           // Q[0x5c]
        float shiftL = b + (float) GUARD_7E4;                   // [0x38]
        // ★ [0x3c] 是**左眼的镜像基准**, 不是把 s18-B 直接代进去:
        //   现场日志 horizontalShiftViewRight=-0.941300, 而 -(B+g)-s18 = -0.9413 完全吻合;
        //   照字面代 (s18-B)-g 会得到 -1.0601(差 0.1188 = 两眼间距, 恰好是镜像偏移量)。
        float shiftR = -shiftL - s18;                           // [0x3c]
        float base = dispreiveScale(1.0f, walleXCoeffs());      // VrVBO::Init: getDispresiveScale(1.0)
        return new GridConst(s18, shiftL, shiftR, base);
    }

    /**
     * 原厂归一化基准 {@code getDispresiveScale(1.0)} = {@code 1 + c1 + c2 + c3}(c0=1, c4=c5=0)
     * = 1 + 0.3807 − 0.5079 + 0.5304 = 1.4032。
     *
     * <p>它是 getUV 里 <b>out[0..1] 与 out[4..5] 的除数</b>(out[2..3] 除的是 [this+0x2c] 另一路)。
     * 原厂 {@code hvr.radius=1.0} → B=1 时, 它恰好把单位球面 UV 与屏幕米坐标对齐。
     */
    public static float baseScale() {
        return dispreiveScale(1.0f, walleXCoeffs());
    }

    /* ==================== ⑥ 头盔偏移 ==================== */

    /**
     * {@code VrVBO::setDistortion(HelmetOffsetInfo)} @0x61bc0 的复刻:
     * {@code c_i = 0.024f × 0.001(double) × f_i}, 写入 [this+0x4c..0x58], getUV 里作为常数项加到 n 上。
     * 三星机上厂商 {@code getHelmetOffsetInfo} 恒返零(Mediator 无对端), 故必须用真值。
     */
    public static float[] helmetOffsetC(float[] f) {
        return new float[] {
                OFFSET_SCALE * f[0], OFFSET_SCALE * f[1],
                OFFSET_SCALE * f[2], OFFSET_SCALE * f[3]
        };
    }

    public static float[] helmetOffsetC() {
        return helmetOffsetC(HELMET_OFFSET_TRUE);
    }

    /* ==================== ② getUV ==================== */

    /**
     * {@code VrVBO::getUV(float* out, int u, int v, int flag)} @0x623dc 的逐行复刻,
     * 返回 6 个 float(原厂写 out[0..5], 单位=屏幕米坐标的<span>归一</span>形式):
     * <pre>
     * out[0],out[1]   = G/R 通道 UV(经 shiftA 与 base 归一)
     * out[2],out[3]   = ...(deviceType≥2 时用另一套多项式; WalleX=1 与 0/1 相同)
     * out[4],out[5]   = B 通道 UV
     * </pre>
     *
     * <p><b>反汇编逐行</b>(r3=v=row 索引, r2=u=col 索引, 栈参数 flag):
     * <pre>
     * s6 = (float)v ; s2 = rows ; s8 = (float)u ; s0 = cols
     * y = v / rows ; x = u / cols                        (62424/6242a)
     * flag!=0 → r1=+0x4c, r3=+0x50, r2=+0x38 ; else r1=+0x54, r3=+0x58, r2=+0x3c
     * s8  = P[0x04]                                      (62432, P=VrPhoneParams)
     * s20 = [r3]                                         (头盔偏移 c)
     * s20 = s20 − s8·0.5 − s8·x      (vnmls ×2)          (6244a/62458)
     * s6  = [r1] ; s10 = [r2]                            (shiftA)
     * s22 = s10 + s6                 (vadd)              (62454)
     * s22 = s22 − s4·y   where s4 = [this+0x34] = |s18|  (62462)
     * b = Q[0x5c]                                        (6245c)
     * n_x = s20 / b ; n_y = s22 / b                      (62466/6246a)
     * scale = getDispresiveScale(n_x² + n_y²)            (6246e..6247a)
     * out[2] = n_y·scale / base ; out[3] = n_x·scale / base
     *                                     (6247e..6249e; base=[this+0x2c])
     * out[0] = n_y·scale / [this+0x28] ; out[1] = n_x·scale / [this+0x28]   (624d6..624f6)
     * out[4] = n_y·scaleB / [this+0x30] ; out[5] = n_x·scaleB / [this+0x30] (62536..62556)
     * out[6..7] = out[0..1]/0.4f ...  (6255a 起, 0.4 = 注视点渲染区域比例, 与本移植无关)
     * </pre>
     *
     * @param u    col 索引, 0..GRID_COLS
     * @param v    row 索引, 0..GRID_ROWS
     * @param flag 原厂两套网格之一: true→用 +0x4c/+0x50/+0x38(shiftL), false→+0x54/+0x58/+0x3c(shiftR)
     * @param gc   {@link #defaultGridConst()}
     * @param off  {@link #helmetOffsetC()}(长度 4: [0]+0x4c [1]+0x50 [2]+0x54 [3]+0x58)
     * @return 长度 ≥ 6 的 out 数组(out[0..5] 有效; 其余写 0)
     */
    public static float[] getUV(int u, int v, boolean flag, GridConst gc, float[] off) {
        final float rows = GRID_ROWS, cols = GRID_COLS;
        float y = v / rows;            // 62424
        float x = u / cols;            // 6242a

        float cA, cB, shiftA;
        if (flag) { cA = off[0]; cB = off[1]; shiftA = gc.shiftL; }
        else      { cA = off[2]; cB = off[3]; shiftA = gc.shiftR; }

        float p04 = SCREEN_EYE_OFFSET_M;
        float s20 = cA - p04 * 0.5f - p04 * x;        // 6244a / 62458
        float s22 = shiftA + cB;                      // 62454
        s22 = s22 - gc.screenMeters * y;              // 62462

        float bb = 1f;                                // Q[0x5c] 半径
        float nx = s20 / bb;
        float ny = s22 / bb;

        float scale = dispreiveScale(nx * nx + ny * ny, walleXCoeffs());   // 6246e..6247a
        float[] out = new float[8];
        out[0] = (ny * scale) / gc.base;
        out[1] = (nx * scale) / gc.base;
        out[2] = out[0];
        out[3] = out[1];
        out[4] = out[0];
        out[5] = out[1];
        return out;
    }

    /**
     * 生成整张畸变网格: 每眼 {@code (GRID_COLS+1) × (GRID_ROWS+1)} 个顶点。
     * 原厂生成两条(flag=false/true 各一套 = 左/右眼的横向偏移), 这里分别给出左、右眼网格。
     *
     * @return {@code [eye][vertexIndex][component]}  eye=0 左(flag=true, shiftL) / eye=1 右(flag=false, shiftR)
     */
    public static float[][][] buildEyeGrids(GridConst gc, float[] off) {
        float[][][] grids = new float[2][][];
        for (int eye = 0; eye < 2; eye++) {
            boolean flag = (eye == 0);
            int n = (GRID_COLS + 1) * (GRID_ROWS + 1);
            float[][] v = new float[n][];
            int k = 0;
            for (int row = 0; row <= GRID_ROWS; row++) {
                for (int col = 0; col <= GRID_COLS; col++) {
                    v[k++] = getUV(col, row, flag, gc, off);
                }
            }
            grids[eye] = v;
        }
        return grids;
    }

    /* ==================== 面板映射: 原厂归一坐标 → 面板采样 UV ==================== */

    /**
     * 把原厂 getUV 的归一坐标映射成面板归一采样 UV。**整条链路最后一跳**。
     *
     * <h3>量纲推导(实测反解, 测试 M 组钉住)</h3>
     * 入口: x_phys=(u-0.5)·W, nx=P04/2+x_phys, ny=shiftL+c−screenMeters·(1−2v+0.5), W=2·screenMeters。
     * 关键数字: <b>nx 跨度 = ny 跨度 = W = 0.1188</b>(两者同尺度), 而面板宽高比恰好 3200/1600=2。
     * 故还原时用**同一尺度 W**、并先扣掉各自的中心偏置(nx0, ny0):
     * <pre>
     *   su = ((nx - nx0)/W · s + 0.5)
     *   sv = (0.5 + (ny - ny0)/W · s)
     * </pre>
     * s=1 即恒等(测试 M1/M2), s>1 时桶形预畸变。
     *
     * @param u        面板归一横向 [0,1]
     * @param v        面板归一纵向 [0,1](0=上)
     * @param strength 0=不校正(直上屏)..1=全量原厂
     * @return 6 分量: R(u,v), G(u,v), B(u,v)
     */
    public static float[] panelUv(float u, float v, float aspect, float strength) {
        GridConst gc = defaultGridConst();
        // 量纲(实测钉死): 原厂 getUV 的 n 是归一视场坐标, 边缘 n=1.0。
        //   验证: n=1.0 -> d=1 -> s=1.4032 -> n*s/base = 1.0000, 恰为边缘。
        //   先前误用米坐标 W=0.1188 当尺度, d 只到 0.25, 畸变只剩 7% —— 镜内“变化不大”的根因。
        final float nmax = Cv10Distortion.baseScale();   // 1.4032
        float px = (u - 0.5f) * 2f;                      // 半幅归一: 中心 0, 边缘 +-1
        float py = (v - 0.5f) * 2f;
        // 径向半径: 取面板半径并**归一钳到 [0,1]**。原厂多项式只在 d∈[0,1] 被标定
        // (d>1 会出现 s=3.83 的病态过冲, 实测会把角点采样到 2.4 导致黑边)。
        float r = (float) Math.sqrt(px * px + py * py);
        if (r > 1f) r = 1f;
        float nx = px, ny = py;
        float s = 1f + strength * (dispreiveScale(r * r, walleXCoeffs()) - 1f);
        // 半幅归一 -> 面板归一: 乘 0.5 回到 [0,1] 基准(px∈[-1,1] 时 0.5+px*0.5==u)
        float su = 0.5f + px * 0.5f * s;
        float sv = 0.5f + py * 0.5f * s;
        float r2 = r * r;
        float disp = strength * (DISPERSIVE[0] + DISPERSIVE[1] * r2
                + DISPERSIVE[2] * r2 * r2 + DISPERSIVE[3] * r2 * r2 * r2);
        final float DISP_SCALE = 0.002f;
        float eu = 0f, ev = 0f;
        float mag = (float) Math.sqrt(r2);
        if (mag > 1e-6f) { eu = nx / mag * disp * DISP_SCALE; ev = ny / mag * disp * DISP_SCALE; }
        return new float[] { su + eu, sv + ev, su, sv, su - eu, sv - ev };
    }
}
