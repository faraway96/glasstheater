package com.vrglass.glasstheater.desk;

import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.opengl.GLES20;
import android.opengl.Matrix;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;

/**
 * 环境球(docs/06 §1 第 1 层):48×24 段程序化球面, 只随视角旋转
 * (球心=用户头位, 位于无穷远 → 不随位移, 仅 V 旋转部分起作用)。
 * 向内贴图:索引绕序反转(背面朝外剔除保持默认);UV 经度 0..1, 纬度 0..1。
 *
 * **DEV-ASSET-CLEAN(2026-10-13)**:原贴图 `env/cam20_R_144.png`(华为逆向, 2048² 白色展馆照片)
 * 已随全部逆向素材清除。本类改为**程序化深空环境**(DES-06 §6-N2「深空档」路线):
 * {@link #buildDeepSpaceBitmap()} 用代码生成 1024×512 深空渐变 + 280 星点, 零素材文件。
 * 素材加载接口 {@link #loadBitmap(Bitmap)} 原样保留——将来接自有全景照片时仍从这一缝进入。
 * 球面几何(SEG_U/SEG_V/RADIUS/索引绕序/剥平移)与素材无关, 本次零改动。
 */
public class EnvSphere {
    private static final int SEG_U = 48, SEG_V = 24;
    private static final float RADIUS = 60f;         // far=200 内, 近似无穷远
    /**
     * U 镜像开关。**DEV-ASSET-CLEAN 已复位为 0**:
     * 原值 1 是按华为 cam20_R 实拍全景「实测校准」出来的镜像补偿(见旧注释)。
     * 素材清除后贴图由 {@link #buildDeepSpaceBitmap()} 在 UV 空间直接生成(经度 0 → 正前方 -Z,
     * 与 build() 的顶点映射同源), 无需任何镜像 → 复位 0。
     * 若将来换**自有全景照片**出现左右镜像, 改回 1 即可(单点开关, 无需改几何)。
     */
    public static volatile int UFLIP = 0;

    /** 程序化深空环境贴图规格(等距柱状 2:1;1024×512=2MB, 相对华为图 2048²=16MB 省 8×)。 */
    static final int TEX_W = 1024, TEX_H = 512;
    /** 星点数量(DES-06 §6-N2 定案量级 280)。 */
    static final int STAR_N = 280;
    /* 深空三档基准色:天顶近黑偏蓝 → 地平微亮(留一点空间层次) → 天底纯黑 */
    static final int COL_ZENITH  = 0xFF06070C;
    static final int COL_HORIZON = 0xFF14161F;
    static final int COL_NADIR   = 0xFF000000;

    private FloatBuffer mVtx, mUV;
    private ShortBuffer mIdx;
    private int mVtxN;
    private volatile int mTex;
    private final float[] mVP = new float[16];
    private final float[] mViewNoT = new float[16];

    public EnvSphere() {
        build();
    }

    /**
     * GL 线程装载环境(DES-06 §3.2 双轨制素材替换接口)。**DEV-ASSET-CLEAN**:
     * 原先读华为 cam20_R 贴图, 素材清除后改为程序化深空环境(零素材依赖, 永不失败)。
     * 形参 am 保留不删:调用点 DeskScene.ensureLoaded() 无需改动, 将来接自有全景图从此处进。
     */
    public boolean load(AssetManager am) {
        return loadProgrammatic();
    }

    /** 程序化深空环境装载(零素材;生成在 Java 堆, 上传后立即回收)。 */
    public boolean loadProgrammatic() {
        return loadBitmap(buildDeepSpaceBitmap());
    }

    /** 素材替换缝:任意 Bitmap 上球(自有全景图用;null/false 直通)。复用 DeskGL 单点纹理路径。 */
    public boolean loadBitmap(Bitmap b) {
        if (b == null) return false;
        int t = DeskGL.bitmapToTexture(b);
        b.recycle();
        if (t == 0) return false;
        int old = mTex;
        mTex = t;
        if (old != 0) DeskGL.deleteTextureLater(old);
        return true;
    }

    /* ================= 程序化深空环境生成(纯函数, 可单测) ================= */

    /**
     * 生成深空环境位图:垂直渐变(天顶→地平→天底) + 确定性星点。
     * 星点用固定种子 → 每次生成逐像素一致(可回归、可截图对照, 无需素材文件)。
     * 星点写 **alpha=255**、靠**混色实现变暗**而非半透明:EnvSphere.draw 关闭 GL_BLEND,
     * alpha 不参与合成, 半透明只会被预乘逻辑变暗出错;混色语义精确且与球面绘制一致。
     */
    static Bitmap buildDeepSpaceBitmap() {
        int[] px = new int[TEX_W * TEX_H];
        buildDeepSpacePixels(px, TEX_W, TEX_H);
        return Bitmap.createBitmap(px, TEX_W, TEX_H, Bitmap.Config.ARGB_8888);
    }

    /**
     * 深空像素生成(**纯函数**:只写 int[] 像素数组, 不碰 android.graphics)——
     * 便于纯 JVM 单测逐像素回归(见 app/tests/AssetCleanTest)。
     */
    static void buildDeepSpacePixels(int[] px, int w, int h) {
        for (int y = 0; y < h; y++) {
            int c = skyColor(y / (float) (h - 1));          // v:0=天顶 1=天底
            int row = y * w;
            for (int x = 0; x < w; x++) px[row + x] = c;
        }
        java.util.Random rnd = new java.util.Random(0x5EEDL);   // 固定种子=确定性
        for (int i = 0; i < STAR_N; i++) {
            int sx = rnd.nextInt(w);
            int sy = rnd.nextInt(h);
            float v = sy / (float) (h - 1);
            float up = 1f - v;                                    // 天顶方向权重
            float bright = (0.25f + 0.75f * rnd.nextFloat())
                    * (0.10f + 0.90f * up * up);                  // 越靠天顶越亮
            int tint = rnd.nextInt(3);
            int tr = 255, tg = 255, tb = 255;
            if (tint == 1) { tr = 200; tg = 216; tb = 255; }       // 冷白
            else if (tint == 2) { tr = 255; tg = 236; tb = 210; }  // 暖白
            int base = skyColor(v);
            int star = (0xFF << 24) | (tr << 16) | (tg << 8) | tb;
            int core = mix(base, star, clamp01(bright));
            int halo = mix(base, star, clamp01(bright * 0.30f));
            put(px, w, h, sx, sy, core);
            put(px, w, h, sx - 1, sy, halo);
            put(px, w, h, sx + 1, sy, halo);
            put(px, w, h, sx, sy - 1, halo);
            put(px, w, h, sx, sy + 1, halo);
        }
    }

    /** 纬度色:2 段线性渐变(天顶→地平 0.5→天底)。v 已钳到 [0,1]。 */
    static int skyColor(float v) {
        v = clamp01(v);
        if (v < 0.5f) return mix(COL_ZENITH, COL_HORIZON, v / 0.5f);
        return mix(COL_HORIZON, COL_NADIR, (v - 0.5f) / 0.5f);
    }

    /** 线性混色:t=0→a, t=1→b(逐通道, 含 alpha)。 */
    static int mix(int a, int b, float t) {
        t = clamp01(t);
        int aa = (a >>> 24) & 0xFF, ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
        int ba = (b >>> 24) & 0xFF, br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
        int ra = (int) (aa + (ba - aa) * t);
        int rr = (int) (ar + (br - ar) * t);
        int rg = (int) (ag + (bg - ag) * t);
        int rb = (int) (ab + (bb - ab) * t);
        return (ra << 24) | (rr << 16) | (rg << 8) | rb;
    }

    static float clamp01(float v) { return v < 0f ? 0f : (v > 1f ? 1f : v); }

    /** 写像素(越界安全:x 环回(经度无缝), y 越界丢弃)。 */
    private static void put(int[] px, int w, int h, int x, int y, int c) {
        if (y < 0 || y >= h) return;
        x = ((x % w) + w) % w;                 // 经度方向环回 → 全景接缝无缝
        px[y * w + x] = c;
    }

    private void build() {
        int cols = SEG_U + 1, rows = SEG_V + 1;
        mVtxN = cols * rows;
        mVtx = ByteBuffer.allocateDirect(mVtxN * 3 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        mUV = ByteBuffer.allocateDirect(mVtxN * 2 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        for (int r = 0; r < rows; r++) {
            float v = r / (float) SEG_V;                 // 0=天顶 1=天底
            float phi = v * (float) Math.PI;
            for (int c = 0; c < cols; c++) {
                float u = c / (float) SEG_U;
                float lon = u * 2f * (float) Math.PI;
                // OpenGL 右手系, 相机看 -Z:经度 0 对应 -Z(正前)
                float sx = (float) (Math.sin(phi) * Math.sin(lon));
                float sy = (float) Math.cos(phi);
                float sz = (float) (-Math.sin(phi) * Math.cos(lon));
                mVtx.put(RADIUS * sx).put(RADIUS * sy).put(RADIUS * sz);
                float uu = UFLIP != 0 ? 1f - u : u;
                mUV.put(uu).put(v);
            }
        }
        mVtx.position(0);
        mUV.position(0);
        int quadN = SEG_U * SEG_V;
        mIdx = ByteBuffer.allocateDirect(quadN * 6 * 2)
                .order(ByteOrder.nativeOrder()).asShortBuffer();
        for (int r = 0; r < SEG_V; r++) {
            for (int c = 0; c < SEG_U; c++) {
                int a = r * cols + c, b = a + 1, d = (r + 1) * cols + c, e = d + 1;
                // 从球内看需顺时针 → 用 (a,e,d) / (a,b,e) 反绕序
                mIdx.put((short) a).put((short) e).put((short) d);
                mIdx.put((short) a).put((short) b).put((short) e);
            }
        }
        mIdx.position(0);
    }

    /** 单眼绘制。view=相机视图矩阵(带平移, 平移对无穷远球无意义 → 剥掉)。 */
    public void draw(int vpX, int vpY, int vpW, int vpH, float[] proj, float[] view) {
        if (mTex == 0) return;
        int prog = DeskGL.program();
        if (prog == 0) return;
        // 剥平移:R(G)ᵀ 的 3 列基向量照抄, 平移列清零(球心即头位)
        System.arraycopy(view, 0, mViewNoT, 0, 16);
        mViewNoT[12] = 0; mViewNoT[13] = 0; mViewNoT[14] = 0;
        Matrix.multiplyMM(mVP, 0, proj, 0, mViewNoT, 0);

        GLES20.glViewport(vpX, vpY, vpW, vpH);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glUseProgram(prog);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mTex);
        GLES20.glUniform1i(DeskGL.uniformTex(), 0);
        GLES20.glUniformMatrix4fv(DeskGL.uniformMVP(), 1, false, mVP, 0);
        GLES20.glUniform4f(DeskGL.uniformTint(), 1f, 1f, 1f, 1f);
        GLES20.glUniform4f(DeskGL.uniformHover(), 0f, 0f, 0f, 0f);   // DES-06: 环境不参与 hover 掩码(uHover 程序级状态显式清零)
        GLES20.glVertexAttribPointer(DeskGL.attribPos(), 3, GLES20.GL_FLOAT, false, 0, mVtx);
        GLES20.glEnableVertexAttribArray(DeskGL.attribPos());
        GLES20.glVertexAttribPointer(DeskGL.attribUV(), 2, GLES20.GL_FLOAT, false, 0, mUV);
        GLES20.glEnableVertexAttribArray(DeskGL.attribUV());
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, mIdx.limit(),
                GLES20.GL_UNSIGNED_SHORT, mIdx);
    }
}
