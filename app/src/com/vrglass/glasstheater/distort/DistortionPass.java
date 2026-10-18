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
    /**
     * 烘焙网格顶点位置。
     *
     * <p><b>原厂是均匀网格，畸变全部在 UV 里。</b> 由实抓 VBO 直接证实
     * （{@code GenerateVertexBufForWalleX} @0x62220）：
     * <pre>
     *   posx = -1 + (2/cols)*col    严格线性
     *   posy = -1 + (2/rows)*row
     * </pre>
     * 2178 个实测顶点逐点吻合，没有任何畸变项。
     *
     * <p>旧实现把径向压缩放在位置上（{@code ny * 1/p(r)}）—— 那是拿"移动网格几何"
     * 去模拟"移动采样点"，两者不等价，网格会被拉变形。已删除。
     */
    private float[] bakePos(int col, int row) {
        return new float[] {
                col / (float) SEG * 2f - 1f,
                row / (float) SEG * 2f - 1f,
        };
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
    /**
     * 烘焙一个顶点的 R/G/B 三套采样 UV —— <b>原厂两步链路的直译</b>。
     *
     * <h3>第一步：getUV 生成 aTexCoord（量级 ±3.4，左右眼各一套）</h3>
     * 见 {@link Cv10GridUv}。已用 2178 个实抓顶点对拍到 1.3e-06（零自由参数）。
     * 关键点是<b>左右眼参数不同</b>：
     * <pre>
     *         s10       cA          cB
     *   左眼 0.0327   +4.125e-05  -2.0625e-04
     *   右眼 0.0267   -4.125e-05  +2.475e-04
     * </pre>
     * 之前用同一组参数跑两眼，是"越界、变形"的直接原因之一。
     *
     * <h3>第二步：顶点着色器把 aTexCoord 过 uMovMatrix 做透视除</h3>
     * <pre>
     *   proj = mix(uMovMatrix*v, uMovMatrix2*v, aGridPosition.x)   // v = (uv,-1,1)
     *   oTexCoord = proj.xy / proj.z
     * </pre>
     * 实抓 uMovMatrix == uMovMatrix2（逐位相同），mix 退化为单一矩阵。
     *
     * <p>超出 [0,1] 的顶点由片元着色器画黑（原厂 fs 原文），那是眼镜的圆形视野边界。
     */
    /**
     * 烘焙一个顶点的 R/G/B 三套采样 UV —— <b>原厂两步链路的直译</b>。
     *
     * <h3>第一步：getUV 生成 aTexCoord（量级 ±3.4，左右眼参数不同）</h3>
     * 见 {@link Cv10GridUv}，已用 2178 个实抓顶点对拍到 1.3e-06。
     *
     * <h3>第二步：顶点着色器过 uMovMatrix 做透视除</h3>
     * <pre>
     *   proj = mix(uMovMatrix*v, uMovMatrix2*v, aGridPosition.x)   // v=(uv,-1,1)
     *   oTexCoord = proj.xy / proj.z
     * </pre>
     *
     * <h3>第三步：单眼缩到半宽</h3>
     * 原厂把左右眼并排放在同一张 2× 宽的眼缓冲里，所以每只眼只占纹理的一半：
     * <pre>
     *   左眼：uv.x' = uv.x * 0.5
     *   右眼：uv.x' = uv.x * 0.5 + 0.5
     * </pre>
     * 本项目每眼单独一张正方 FBO（对齐原厂 2048²overscan），故不需要这一步；
     * 但 {@link #setSbsTarget(boolean)} 打开时按原厂语义缩到半宽。
     */
    private void bakeUv(int vi, int col, int row) {
        Cv10GridUv.uv(col, row, mEyeRight, sUv);

        float[] g = sTmpG;
        float[] r = sTmpR;
        float[] b = sTmpB;
        float[] m = Cv10Pipeline.MOV_MATRIX;
        float mixF = col / (float) SEG;
        Cv10GridUv.movMatrix(m, m, sUv[2], sUv[3], mixF, g);
        Cv10GridUv.movMatrix(m, m, sUv[0], sUv[1], mixF, r);
        Cv10GridUv.movMatrix(m, m, sUv[4], sUv[5], mixF, b);

        /* 单眼并排（原厂语义）：每眼占纹理一半 */
        if (mSbsTarget) {
            float off = mEyeRight ? 0.5f : 0f;
            g[0] = g[0] * 0.5f + off;
            r[0] = r[0] * 0.5f + off;
            b[0] = b[0] * 0.5f + off;
        }

        /* 强度插值：0 = 恒等网格（逐位等同旧路径），1 = 完整原厂畸变 */
        float[] ident = { col / (float) SEG, row / (float) SEG };
        float t = mStrength;
        float[] gr = lerp(ident, r, t);
        float[] gg = lerp(ident, g, t);
        float[] gb = lerp(ident, b, t);

        mUVR.put(vi * 2, gr[0]);  mUVR.put(vi * 2 + 1, gr[1]);
        mUVG.put(vi * 2, gg[0]);  mUVG.put(vi * 2 + 1, gg[1]);
        mUVB.put(vi * 2, gb[0]);  mUVB.put(vi * 2 + 1, gb[1]);
    }

    /** true = 右眼参数组（getUV 的 flag 分支）。 */
    private volatile boolean mEyeRight;

    public void setEyeRight(boolean right) {
        if (mEyeRight == right) {
            return;
        }
        mEyeRight = right;
        mRebakePending = true;
    }

    public boolean eyeRight() { return mEyeRight; }

    /** true = UV 按"左右眼并排在同一张纹理"缩到半宽（原厂 SBS 布局）。 */
    private volatile boolean mSbsTarget;

    public void setSbsTarget(boolean on) {
        if (mSbsTarget == on) {
            return;
        }
        mSbsTarget = on;
        mRebakePending = true;
    }

    /** 需要重烘焙（GL 线程消费）。 */
    public boolean consumeRebake() {
        if (!mRebakePending) {
            return false;
        }
        mRebakePending = false;
        return true;
    }

    private volatile boolean mRebakePending;

    private final float[] sUv = new float[6];
    private final float[] sTmpG = new float[2];
    private final float[] sTmpR = new float[2];
    private final float[] sTmpB = new float[2];

    private static float[] lerp(float[] a, float[] b, float t) {
        return new float[] { a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t };
    }

    /** 绘制整面板畸变。@param tex GL_TEXTURE_2D 眼缓冲 */
    /** 上屏区域（默认整幅；双通道时每眼各调一次并指定左右半幅）。 */
    private int mVpX, mVpY, mVpW, mVpH;

    public void setViewport(int x, int y, int w, int h) {
        mVpX = x;
        mVpY = y;
        mVpW = w;
        mVpH = h;
    }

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
        GLES20.glViewport(mVpX, mVpY, mVpW > 0 ? mVpW : w, mVpH > 0 ? mVpH : h);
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
