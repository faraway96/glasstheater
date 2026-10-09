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
 * 环境球(docs/06 §1 第 1 层):48×24 段程序化球面, cam20_R 贴图, 只随视角旋转
 * (球心=用户头位, 位于无穷远 → 不随位移, 仅 V 旋转部分起作用)。
 * 向内贴图:索引绕序反转(背面朝外剔除保持默认);UV 经度 0..1, 纬度 0..1。
 * 实测若全景左右镜像, 调 UFLIP。
 */
public class EnvSphere {
    private static final int SEG_U = 48, SEG_V = 24;
    private static final float RADIUS = 60f;         // far=200 内, 近似无穷远
    public static volatile int UFLIP = 1;            // 1=镜像 U(华为图实测校准用)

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
     * GL 线程装载环境图(assets 单点;失败返回 false=纯黑空间, 不致命)。
     * DES-06 §3.2 双轨制: 素材替换接口=L4 下 loadBitmap(Bitmap)——P1「深空」自绘档
     * 与版权替换都从这一缝进入, 现状仍加载 cam20_R(存量保留)。
     */
    public boolean load(AssetManager am) {
        return loadBitmap(DeskAssets.readBitmapScaled(am, DeskAssets.ENV_SPHERE, 2048));
    }

    /** 素材替换缝:任意 Bitmap 上球(P1 环境档用;null/false 直通)。复用 DeskGL 单点纹理路径。 */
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
