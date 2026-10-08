package com.vrglass.glasstheater.desk;

import android.opengl.GLES20;
import android.opengl.Matrix;

import java.nio.FloatBuffer;

/**
 * 世界空间面板(docs/06 §2 Panel):中心位置 + 偏航 + 尺寸 + 纹理。
 * 面板几何:单位四边形(DeskGL.unitQuad)经 scale(w,h) → rotY(yaw) → translate(pos);
 * 材质正面 = +Z(朝向原点用户, yaw 取偏航角)。P1 仅静态展示;rayHit 接口 P2 接入。
 */
public class Panel {
    /** hover/active 视觉态(P2 起由交互层写;P1 恒 NORMAL) */
    public static final int NORMAL = 0, HOVER = 1, ACTIVE = 2;

    public final float x, y, z;      // 中心(米, GL 世界: +X右 +Y上 -Z前)
    public final float w, h;         // 宽高(米)
    public final float yawDeg;       // 绕 Y 偏航(正=左面板朝右内)
    public final float pitchDeg;     // 绕 X 俯仰(正=面板上缘后仰/Dock 俯角朝上迎用户)
    private volatile int mState = NORMAL;

    private volatile int mTex;       // 主纹理(0=未就绪)
    private volatile float mAspect = 1f;   // 纹理宽高比(装载后校准)
    private final float[] mModel = new float[16];
    private final float[] mMVP = new float[16];
    private static final float[] sTintN = {0.85f, 0.85f, 0.85f, 0.92f};  // 常态:微暗底
    private static final float[] sTintH = {1.7f, 1.7f, 1.7f, 1.0f};      // hover:白描边×2 观感

    public Panel(float x, float y, float z, float w, float h, float yawDeg) {
        this(x, y, z, w, h, yawDeg, 0f);
    }

    public Panel(float x, float y, float z, float w, float h, float yawDeg, float pitchDeg) {
        this.x = x; this.y = y; this.z = z;
        this.w = w; this.h = h;
        this.yawDeg = yawDeg;
        this.pitchDeg = pitchDeg;
    }

    /** GL 线程装载纹理 */
    public void setTexture(int tex, int texW, int texH) {
        mTex = tex;
        if (tex > 0 && texH > 0) mAspect = texW / (float) texH;
    }

    public int getTexture() { return mTex; }
    public void setState(int s) { mState = s; }
    public int getState() { return mState; }

    /**
     * 单眼绘制(proj 与 V 由 DeskScene 每眼一次构建)。
     * 纹理纵横比按面板几何补齐:宽取 w, 高 = w/aspect(纹理未就绪跳过)。
     */
    public void draw(int vpX, int vpY, int vpW, int vpH, float[] proj, float[] view) {
        int tex = mTex;
        if (tex == 0) return;
        int prog = DeskGL.program();
        if (prog == 0) return;
        float hh = h, ww = w;
        if (mAspect > 0) ww = h * mAspect;          // 以 h 为准, 宽按纹理比(不拉伸)
        if (ww > w * 1.35f) { ww = w; hh = w / mAspect; }   // 超宽则以 w 为准

        Matrix.setIdentityM(mModel, 0);
        Matrix.translateM(mModel, 0, x, y, z);
        Matrix.rotateM(mModel, 0, yawDeg, 0, 1, 0);
        Matrix.rotateM(mModel, 0, pitchDeg, 1, 0, 0);
        Matrix.scaleM(mModel, 0, ww, hh, 1);
        Matrix.multiplyMM(mMVP, 0, view, 0, mModel, 0);
        Matrix.multiplyMM(mModel, 0, proj, 0, mMVP, 0);

        GLES20.glViewport(vpX, vpY, vpW, vpH);
        GLES20.glUseProgram(prog);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
        GLES20.glUniform1i(DeskGL.uniformTex(), 0);
        GLES20.glUniformMatrix4fv(DeskGL.uniformMVP(), 1, false, mModel, 0);
        float[] tint = mState == NORMAL ? sTintN : sTintH;
        GLES20.glUniform4f(DeskGL.uniformTint(), tint[0], tint[1], tint[2],
                mState == ACTIVE ? 1f : tint[3]);
        FloatBuffer fb = DeskGL.unitQuad();
        GLES20.glVertexAttribPointer(DeskGL.attribPos(), 3, GLES20.GL_FLOAT, false, 20, fb);
        GLES20.glEnableVertexAttribArray(DeskGL.attribPos());
        GLES20.glVertexAttribPointer(DeskGL.attribUV(), 2, GLES20.GL_FLOAT, false, 20, fb.position(3));
        GLES20.glEnableVertexAttribArray(DeskGL.attribUV());
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        fb.position(0);
    }
}
