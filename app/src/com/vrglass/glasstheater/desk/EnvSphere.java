package com.vrglass.glasstheater.desk;

import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.opengl.GLES20;
import android.opengl.Matrix;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;

/**
 * 环境球(docs/06 §1 第 1 层):48×24 段球面, 只随视角旋转
 * (球心=用户头位, 位于无穷远 → 不随位移, 仅 V 旋转部分起作用)。
 * 向内贴图:索引绕序反转(背面朝外剔除保持默认);UV 经度 0..1, 纬度 0..1。
 *
 * <h3>背景贴图来源(2026-10-19 改为离线生成 + 素材加载)</h3>
 * 原为 {@code buildDeepSpacePixels()} 在**手机端**逐像素程序化生成(1024×512 / 280 星)。
 * 两个问题:①分辨率不足以支撑 47.5° 视场(视野内仅 135px, 放大 11.8 倍 → 星点糊成光斑);
 * ②每次冷启动都要重算。
 *
 * <p>现改为**离线工具生成一次, 运行时只加载**:
 * <pre>
 *   生成: java tools/StarfieldGen.java assets_vr/env/starmap.png 4096 2048
 *   打包: build.sh -A assets_vr → APK assets/env/starmap.png
 *   加载: {@link #load(AssetManager)} 读这张 PNG
 * </pre>
 * 生成器**完全不在 App 运行时里**——本类只做"读图 + 上球", 零生成成本。
 * 4K 贴图在视野内有 540px(放大 3.0 倍), 星点仍是干净圆点。
 *
 * <p>素材替换缝 {@link #loadBitmap(Bitmap)} 保留:换成自有全景照片时仍从这一缝进入。
 * 球面几何(SEG_U/SEG_V/RADIUS/索引绕序/剥平移)与素材无关。
 */
public class EnvSphere {
    private static final int SEG_U = 48, SEG_V = 24;
    private static final float RADIUS = 60f;         // far=200 内, 近似无穷远

    /** 背景贴图在 APK assets 里的路径(build.sh 把 assets_vr/ 的内容落到 assets/ 根)。 */
    public static final String TEX_ASSET = "env/starmap.png";

    /**
     * U 镜像开关。**默认 0**:
     * 离线生成的贴图在 UV 空间直接按"经度 0 → 正前方 -Z"绘制, 与 {@link #build()} 的
     * 顶点映射同源, 无需镜像。若将来换**自有全景照片**出现左右镜像, 改回 1 即可
     * (单点开关, 无需改几何)。
     */
    public static volatile int UFLIP = 0;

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
     * GL 线程装载环境贴图(从 APK assets 读离线生成的星空图)。
     *
     * <p>形参 am 保留: 调用点 DeskScene.ensureLoaded() 无需改动。
     * 读不到/解码失败时返回 false, 本球不绘制(调用方画面只剩内容, 不会崩)。
     */
    public boolean load(AssetManager am) {
        if (am == null) return false;
        Bitmap b = null;
        try {
            b = BitmapFactory.decodeStream(am.open(TEX_ASSET));
        } catch (Throwable t) {
            android.util.Log.w("EnvSphere", "环境贴图读取失败: " + TEX_ASSET, t);
        }
        if (b == null) {
            android.util.Log.w("EnvSphere", "环境贴图缺失: " + TEX_ASSET
                    + "(跑 tools/StarfieldGen.java 生成)");
            return false;
        }
        return loadBitmap(b);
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

    /** 贴图是否已就绪(诊断/自测只读)。 */
    public boolean ready() { return mTex != 0; }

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
