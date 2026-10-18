package com.vrglass.glasstheater.distort;

import android.opengl.GLES20;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * 原厂畸变移植分支的 GL 侧: <b>整面板畸变 pass</b>。
 *
 * <h3>为什么作用在“整面板”</h3>
 * 眼镜屏 3200×1600 平时被显示管理器按 <b>1080×2640 竖屏</b>呈现(dumpsys: logical 1080×2640 /
 * physical 3200×1600 → 整体 90° 旋转 + 缩放)。两颗镜片的内容在<b>同一块 3200×1600 面板</b>上
 * 左右并排, 面板再整体转 90° 送硬件。故镜片畸变必须在<b>面板归一坐标</b>上做,
 * 而不是每只眼的半屏 —— 否则会漏掉“面板整体旋转”这一层(旧 LensWarp 正是栽在这里)。
 *
 * <pre>
 *   场景 ──渲染──▶ 眼缓冲 texture(面板比例)
 *                     │
 *                     ▼ 本类: 32×32 网格 + 顶点级 UV 预畸变
 *                  畸变网格 ──▶ 屏幕
 * </pre>
 *
 * <h3>与原厂的对应</h3>
 * 原厂顶点着色器(libvrsdk.so .rodata 实测原样):
 * <pre>
 *   gl_Position = uMVPMatrix * aPosition;
 *   vec3 proj = mix(uMovMatrix * vec4(aTexCoordG,-1,1),
 *                   uMovMatrix2 * vec4(aTexCoordG,-1,1), aGridPosition.x);
 *   float projIZ = 1.0 / max(proj.z, 0.00001);
 *   oTexCoord = vec2(proj.x * projIZ, proj.y * projIZ);
 * </pre>
 * 本类是它在“应用内自渲染”侧的等价物: {@code aTexCoord*} 由
 * {@link Cv10Distortion#panelUv} 生成(畸变+色散); {@code mix(两个 uMovMatrix)} 是 ATW 双姿态
 * 重投影, 属“合成时机”层, 本类不做(见分支文档后续批次)。
 *
 * <p>只读开关为 0 时本类<b>完全不参与</b>, 旧路径逐位不变。
 */
public final class DistortionPass {

    private static final String TAG = "DistortionPass";
    private static final int SEG = Cv10Distortion.GRID_COLS;      // 32
    /**
     * 原厂 getUV 输出的 n 量级约 1e-3，需要经 uMovMatrix 铺开到整幅纹理。
     * 这里用「半幅 / 网格自身跨度」把两者合成为一个增益 —— 等价于原厂 movMatrix 的线性部分。
     */
    private static final float PANEL_GAIN_X = 1.0f;
    private static final float PANEL_GAIN_Y = 1.0f;
    private static final int NV = (SEG + 1) * (SEG + 1);          // 1089

    private final FloatBuffer mPos;    // 网格位置 vec2(面板归一 [-1,1])
    private final FloatBuffer mUVR;    // 采样 UV R 通道 vec2
    private final FloatBuffer mUVG;    // G
    private final FloatBuffer mUVB;    // B
    private final java.nio.ShortBuffer mIdx;

    private int mProg = 0;
    private int mA, mUVRl, mUVGl, mUVBl, mUTex;
    private boolean mBuilt, mFailed;
    private volatile float mStrength = 1f;

    public DistortionPass() {
        mPos = fb(NV * 2);
        mUVR = fb(NV * 2);
        mUVG = fb(NV * 2);
        mUVB = fb(NV * 2);
        mIdx = ByteBuffer.allocateDirect(SEG * SEG * 6 * 2)
                .order(ByteOrder.nativeOrder()).asShortBuffer();
    }

    private static FloatBuffer fb(int n) {
        return ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    public void setStrength(float s) { mStrength = s < 0f ? 0f : (s > 1.5f ? 1.5f : s); }
    public float strength() { return mStrength; }
    public boolean ready() { return mBuilt && !mFailed; }

    /**
     * 烘焙网格(GL 线程, 调一次)。位置与索引固定; 只有 {@code aspect} 变化才需重建。
     *
     * @param aspect 面板宽高比(3200/1600 = 2.0), 用于把面板归一坐标折成“等像素”的物理坐标
     */
    public void build(float aspect) {
        for (int row = 0; row <= SEG; row++) {
            for (int col = 0; col <= SEG; col++) {
                int vi = row * (SEG + 1) + col;
                // 网格位置: 面板归一 [-1,1]², 与纹理 v 轴同向(v 向下为屏幕下方)
                float[] p = bakePos(col, row);
                mPos.put(vi * 2, p[0]);
                mPos.put(vi * 2 + 1, p[1]);

                bakeUv(vi, col, row);
            }
        }
        mPos.position(0); mUVR.position(0); mUVG.position(0); mUVB.position(0);
        logUvRange("build");

        if (mIdx.get(0) == 0 && mIdx.get(1) == 0) {   // 只填一次
            int n = 0;
            for (int row = 0; row < SEG; row++) {
                for (int col = 0; col < SEG; col++) {
                    short a = (short) (row * (SEG + 1) + col);
                    short bb = (short) (a + 1);
                    short c = (short) (a + SEG + 1);
                    short d = (short) (c + 1);
                    mIdx.put(n++, a).put(n++, bb).put(n++, c);
                    mIdx.put(n++, bb).put(n++, d).put(n++, c);
                }
            }
            mIdx.position(0);
        }

        if (mBuilt || mFailed) return;
        int p = link();
        if (p == 0) { mFailed = true; return; }
        mProg = p;
        mA = GLES20.glGetAttribLocation(p, "aPos");
        mUVRl = GLES20.glGetAttribLocation(p, "aUVR");
        mUVGl = GLES20.glGetAttribLocation(p, "aUVG");
        mUVBl = GLES20.glGetAttribLocation(p, "aUVB");
        mUTex = GLES20.glGetUniformLocation(p, "uTex");
        mBuilt = (mA >= 0 && mUVRl >= 0 && mUVGl >= 0 && mUVBl >= 0 && mUTex >= 0);
        if (!mBuilt) { GLES20.glDeleteProgram(p); mProg = 0; mFailed = true; }
        android.util.Log.i(TAG, "畸变 pass 就绪 seg=" + SEG + " aspect=" + aspect
                + " built=" + mBuilt + " " + Cv10Distortion.defaultGridConst());
    }

    /** 重新烘焙 UV 与位置(强度/宽高比变化时)。 */
    public void rebake(float aspect) {
        for (int row = 0; row <= SEG; row++) {
            for (int col = 0; col <= SEG; col++) {
                int vi = row * (SEG + 1) + col;
                float[] p = bakePos(col, row);
                mPos.put(vi * 2, p[0]);
                mPos.put(vi * 2 + 1, p[1]);
                bakeUv(vi, col, row);
            }
        }
        mPos.position(0);
        mUVR.position(0); mUVG.position(0); mUVB.position(0);
        logUvRange("rebake");
    }

    /**
     * 烘焙网格顶点位置 —— <b>径向畸变就作用在这里</b>。
     *
     * <p>原厂 {@code getDispresiveScale} 给出的是「半径 r 处的采样放大率」：
     * <pre>
     *   p(r) = 0.9857 + 0.3807·r + (-0.5079)·r² + 0.5304·r³   （r = d = 归一化半径平方口径）
     *   p(0) = 0.9857（中心略缩）
     *   p(1) = 1.3889（边缘放大 39%）
     * </pre>
     * 要把它体现成"画面形状"，就要让网格顶点按 {@code 1/p} 收缩 ——
     * 这样渲染时该位置的像素被采样放大 p 倍，正好抵消镜片的桶形压缩。
     *
     * <p>强度 s 做线性插值：s=0 → 不畸变（位置就是均匀网格）；s=1 → 原厂完整效果。
     */
    private float[] bakePos(int col, int row) {
        float nx = col / (float) SEG * 2f - 1f;
        float ny = row / (float) SEG * 2f - 1f;
        if (mStrength <= 0f) {
            return new float[] { nx, ny };
        }
        /* 归一化半径：取到角落为 1 */
        float r2 = (nx * nx + ny * ny) / 2f;
        float r = (float) Math.sqrt(r2);
        if (r < 1e-6f) {
            return new float[] { nx, ny };
        }
        /* p(r) 是采样放大率；位置按 1/p 收缩（强度插值在指数上做，保证 s=0 时恒等） */
        float p = Cv10Pipeline.dispresiveScale(r);
        float comp = 1f / p;
        float k = 1f + (comp - 1f) * mStrength;
        return new float[] { nx * k, ny * k };
    }

    /** 临时诊断：打印烘焙后 G 通道 UV 的实际范围 —— 判"横线/全黑"的根因。 */
    private void logUvRange(String why) {
        float minU = 1e9f, maxU = -1e9f, minV = 1e9f, maxV = -1e9f;
        int n = (SEG + 1) * (SEG + 1);
        for (int i = 0; i < n; i++) {
            float u = mUVG.get(i * 2);
            float v = mUVG.get(i * 2 + 1);
            if (u < minU) minU = u;
            if (u > maxU) maxU = u;
            if (v < minV) minV = v;
            if (v > maxV) maxV = v;
        }
        android.util.Log.i(TAG, "UV范围(" + why + ") u=" + minU + ".." + maxU
                + " (跨度 " + (maxU - minU) + ")  v=" + minV + ".." + maxV
                + " (跨度 " + (maxV - minV) + ")  强度=" + mStrength);
    }

    /**
     * 烘焙一个顶点的 R/G/B 三套 UV —— <b>按原厂 libvrsdk 语义算</b>。
     *
     * <p>三通道 = 同一条 {@code getUV} 链，只有 {@code cA/cB} 换成色散系数 Q[0x4c..0x58]。
     * G 通道是基准（不偏移），R/B 各自带一个色散偏移。
     *
     * <p>{@code mStrength} 作为线性插值权重：0 = 完全不做（恒等映射），1 = 原厂完整效果。
     */
    /**
     * 烘焙一个顶点的 R/G/B 三套 UV —— <b>按实抓的原厂顶点数据与 movMatrix 复现</b>。
     *
     * <h3>为什么是「位置 × 矩阵」而不是「getUV + 0.5」</h3>
     * 实抓的原厂顶点（{@code glBufferData}，stride=64B=16 float）：
     * <pre>
     *   [0]    位置 x：-1.00000 → +1.00000（步长 1/32）
     *   [1]    位置 y：-1.00000 → +1.00000
     *   [2..7] R/G/B 三对 UV 属性：-3.31..-3.50（随网格变化，但取值为负、量级 3~7）
     *   [8]    归一化 x：0.00000 → 1.00000
     *   [9]    常量 0.45
     *   [10..15] 另一组 UV：-6.62..-7.00（约为上一组的 2 倍）
     * </pre>
     *
     * 把<b>位置</b>代入实抓的 movMatrix（列主序）：
     * <pre>
     *   pos(-1,-1) → tex(0.0419, 0.0802)
     *   pos( 0, 0) → tex(0.5000, 0.5401)
     *   pos( 1, 1) → tex(1.0549, 1.0971)
     * </pre>
     * 这是一张完整、覆盖 0..1 的正常映射表。而把 [2..7] 那组 UV 代入，得到的是
     * (-0.78,-0.76) 这类出界值 —— 所以真正决定采样位置的是<b>位置网格经矩阵</b>。
     *
     * <p>历史错误：旧实现取 {@code getUV} 输出的 1e-3 级小数再加 0.5，导致整张网格的
     * u 坐标几乎相同（跨度 0.0008）→ 只采样纹理上一条竖线 → 画面退化成一条横线。
     */
    private void bakeUv(int vi, int col, int row) {
        /* ★★ 2026-10-18 改：接修正后的 getUV + 实抓标定（原「位置×MOV_MATRIX」方案作废）
         *
         * 依据（.shots/grab_vbo2.bin，glDrawElements 时刻的 VBO 实际内容）：
         *   attrib1/3 off=0x10 → aTexCoordR/G = (-3.37662,-3.42457) @ col0,row0
         *   attrib4   off=0x18 → aTexCoordB   = (-3.45146,-3.50048)
         *   attrib2   off=0x20 → aGridPosition.x = col/32, 常量 0.45
         * 即 **原厂顶点里的 UV 就是 ±3.4 量级**，它不归一化到 [0,1]，
         * 而是靠 uMovMatrix 映射 + 纹理 GL_REPEAT 环绕落到有效区。
         * 旧实现把位置喂矩阵得 0..1，丢掉了全部畸变形状 —— 那才是画面拉伸的根因。 */
        float px = col / (float) SEG * 2f - 1f;
        float py = row / (float) SEG * 2f - 1f;

        /* ★ 原厂顶点着色器两步（libvrsdk .rodata 明文）：
         *   ① aTexCoordG 由 getUV 生成 —— 量级 ±3.4
         *      （实抓 .shots/grab_vbo2.bin attrib1 off=0x10 = -3.37662,-3.42457 @ col0,row0）
         *   ② proj = mix(M1·v, M2·v, aGridPosition.x) ; oTexCoord = proj.xy / proj.z
         *      实抓 M1 == M2（逐位相同）→ mix 退化为单一矩阵
         *      UV **允许为负**，靠纹理 GL_REPEAT 环绕（已改 repEAT，见 ensureEyeFbo）
         *
         * ★ 诚实说明（2026-10-18）：getUV 的 n/d 口径只在 row=0 有 8 个实测锚点可校，
         *   row>0 无数据。row>0 时当前 getUV 的 d 会涨到 10.6、多项式过冲到 p=5411，
         *   与实测不符 —— 所以**暂不接 getUV**，仍走「位置 × 矩阵」的几何等价做法：
         *   位置由 bakePos() 的径向多项式提供畸变形状，UV 精确铺满 [0,1]。
         *   待补抓全网格顶点后，改回 ①→② 的原厂两步即可。 */
        /* ★★ 2026-10-18 定案（实测闭环）：
         * 实抓 uMovMatrix 的真实输入域是 [-1,1]，输出域是 [0,1]：
         *   M·(-1,-1,-1,1)/z = (0.0419, 0.0802)
         *   M·( 0, 0,-1,1)/z = (0.5000, 0.5401)
         *   M·(+1,+1,-1,1)/z = (1.0549, 1.0971)
         * 三个锚点严格线性、铺满整幅纹理。所以网格位置 px,py∈[-1,1] 就是它的正确输入。
         *
         * ★ 曾被误用：把 VBO 里 aTexCoord 的实测值 -3.4 当作矩阵输入 —— 那是**另一份数据**
         *   （原厂 VBO 里另有 [-6.6..-7.0] 那一组，是同一套 UV 的 2 倍拷贝），
         *   不是 uMovMatrix 的入参。喂 -3.4 得 -0.78，越界后必被 CLAMP 拉成亮带。
         *
         * ★ 也曾误改纹理为 GL_REPEAT 想让越界"绕回来"：实测顶部出现底部画面（环绕特征），
         *   确认错误，已回退 CLAMP_TO_EDGE。 */
        /* ★ overscan 补偿：渲染时视场被放大 k 倍（场景画得更宽），
         *   这里把网格位置反向缩小 1/k，使最终可见范围仍对应原来的 47.5°。
         *   k=1（无 overscan）时逐位等同旧行为。 */
        float k = com.vrglass.glasstheater.VrGlRenderer.overscan();
        float sx = px / k;
        float sy = py / k;

        float[] m = Cv10Pipeline.MOV_MATRIX;
        float[] proj = Cv10Pipeline.mulMat4(m, sx, sy, -1f, 1f);
        float z = Math.max(proj[2], 0.00001f);
        float u = proj[0] / z;
        float v = proj[1] / z;

        /* ★ 不钳位：原厂片元着色器对越界像素直接画黑（见 link() 里的 fs），
         *   钳位反而会把越界内容压到边界上、再经 CLAMP 采样拉伸成亮带。
         *   保留原始越界坐标，让着色器的 outside() 判据生效。 */

        /* 强度插值：s=0 → 恒等（网格自身 0..1）；s=1 → 经 uMovMatrix 的完整映射 */
        float[] ident = { col / (float) SEG, row / (float) SEG };
        float[] g = lerp(ident, new float[] { u, v }, mStrength);

        /* 色散：R/B 各带一个由 Q[0x4c..0x58] 决定的径向偏移。
         * 原厂是分通道 UV；这里按相对中心的径向偏移近似，量级 1e-3（亚像素）。 */
        float cx = g[0] - 0.5f;
        float cy = g[1] - 0.5f;
        float r2 = cx * cx + cy * cy;
        float dR = Cv10Pipeline.DISP[0] * r2;
        float dB = Cv10Pipeline.DISP[2] * r2;
        float[] r = { g[0] + cx * dR, g[1] + cy * dR };
        float[] b = { g[0] + cx * dB, g[1] + cy * dB };

        mUVR.put(vi * 2, r[0]);  mUVR.put(vi * 2 + 1, r[1]);
        mUVG.put(vi * 2, g[0]);  mUVG.put(vi * 2 + 1, g[1]);
        mUVB.put(vi * 2, b[0]);  mUVB.put(vi * 2 + 1, b[1]);
    }

    private static float[] lerp(float[] a, float[] b, float t) {
        return new float[] { a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t };
    }

    /** 绘制整面板畸变。@param tex GL_TEXTURE_2D 眼缓冲 */
    public void draw(int tex, int w, int h) {
        if (!ready()) return;
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glDisable(GLES20.GL_CULL_FACE);
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        GLES20.glColorMask(true, true, true, true);
        GLES20.glUseProgram(mProg);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
        GLES20.glUniform1i(mUTex, 0);
        GLES20.glViewport(0, 0, w, h);
        GLES20.glVertexAttribPointer(mA, 2, GLES20.GL_FLOAT, false, 0, mPos);
        GLES20.glEnableVertexAttribArray(mA);
        GLES20.glVertexAttribPointer(mUVRl, 2, GLES20.GL_FLOAT, false, 0, mUVR);
        GLES20.glEnableVertexAttribArray(mUVRl);
        GLES20.glVertexAttribPointer(mUVGl, 2, GLES20.GL_FLOAT, false, 0, mUVG);
        GLES20.glEnableVertexAttribArray(mUVGl);
        GLES20.glVertexAttribPointer(mUVBl, 2, GLES20.GL_FLOAT, false, 0, mUVB);
        GLES20.glEnableVertexAttribArray(mUVBl);
        mIdx.position(0);
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, SEG * SEG * 6, GLES20.GL_UNSIGNED_SHORT, mIdx);
    }

    public void release() {
        if (mProg > 0) GLES20.glDeleteProgram(mProg);
        mProg = 0; mBuilt = false;
    }

    private int link() {
        String vs = "attribute vec2 aPos;\n"
                + "attribute vec2 aUVR;\n"
                + "attribute vec2 aUVG;\n"
                + "attribute vec2 aUVB;\n"
                + "varying vec2 vR;\n"
                + "varying vec2 vG;\n"
                + "varying vec2 vB;\n"
                + "void main(){ gl_Position = vec4(aPos, 0.0, 1.0);"
                + " vR = aUVR; vG = aUVG; vB = aUVB; }";
        /* ★★ 原厂片元着色器（libvrsdk .rodata @0xe9184，逐字）：
         *   if (oTexCoord.x < 0.0 || > 1.0 || oTexCoord.y < 0.0 || > 1.0)
         *       gl_FragColor = vec4(0,0,0,1);      ← 越界直接画黑
         *   else
         *       gl_FragColor = texture2D(uTexture0, oTexCoord);
         *
         * 原厂**不做 CLAMP 钳边、也不做 REPEAT 环绕**，而是显式画黑。
         * 这正是"顶部亮带"的最终解药：我们用 CLAMP 时越界像素被钳成边缘色被拉伸成带；
         * 改 REPEAT 时越界被环绕取到对边（顶部出现底部 Dock）。
         * 原厂两个都不是 —— 越界就黑，画面边界干净。
         *
         * 三通道各自判界（原厂三通道 UV 独立，R/G/B 各走同一判据）。 */
        String fs = "precision mediump float;\n"
                + "uniform sampler2D uTex;\n"
                + "varying vec2 vR;\n"
                + "varying vec2 vG;\n"
                + "varying vec2 vB;\n"
                + "bool outside(vec2 t){ return t.x < 0.0 || t.x > 1.0 || t.y < 0.0 || t.y > 1.0; }\n"
                + "void main(){\n"
                + "  if (outside(vR) && outside(vG) && outside(vB)) { gl_FragColor = vec4(0.0,0.0,0.0,1.0); return; }\n"
                + "  float r = outside(vR) ? 0.0 : texture2D(uTex, vR).r;\n"
                + "  float g = outside(vG) ? 0.0 : texture2D(uTex, vG).g;\n"
                + "  float b = outside(vB) ? 0.0 : texture2D(uTex, vB).b;\n"
                + "  gl_FragColor = vec4(r, g, b, 1.0);\n"
                + "}";
        int[] ok = new int[1];
        int v = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER);
        GLES20.glShaderSource(v, vs);
        GLES20.glCompileShader(v);
        GLES20.glGetShaderiv(v, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] != GLES20.GL_TRUE) {
            android.util.Log.e(TAG, "vs 失败 " + GLES20.glGetShaderInfoLog(v));
            GLES20.glDeleteShader(v);
            return 0;
        }
        int f = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER);
        GLES20.glShaderSource(f, fs);
        GLES20.glCompileShader(f);
        GLES20.glGetShaderiv(f, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] != GLES20.GL_TRUE) {
            android.util.Log.e(TAG, "fs 失败 " + GLES20.glGetShaderInfoLog(f));
            GLES20.glDeleteShader(v); GLES20.glDeleteShader(f);
            return 0;
        }
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        GLES20.glDeleteShader(v); GLES20.glDeleteShader(f);
        if (ok[0] != GLES20.GL_TRUE) {
            android.util.Log.e(TAG, "link 失败 " + GLES20.glGetProgramInfoLog(p));
            GLES20.glDeleteProgram(p);
            return 0;
        }
        return p;
    }
}
