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
    protected volatile float mAlphaMul = 1f;   // P4: 渐变乘子(组切换淡出/淡入;OES 子类读)

    private volatile int mTex;       // 主纹理(0=未就绪)
    private volatile boolean mOes;   // OES 模式(ViewPanel 子类)
    private volatile float mAspect = 1f;   // 纹理宽高比(装载后校准)
    /** 实际绘制宽/高(米, 按纹理纵横比校准;rayHit 与 UV 映射以此为几何) */
    private volatile float mDrawW, mDrawH;
    protected final float[] mModel = new float[16];   // draw 后 = 最终 MVP(子类读)
    private final float[] mMVP = new float[16];
    /*  DES-06 深色提纯: 明暗/描边全部烘焙进位图(底 #1C1C1E@88%+gt_divider 描边), tint 中性化。
     *  hover 视觉不再走白描边×2 亮度, 改 uHover 琥珀描边 uniform(DeskGL 掩码机制, 零重烘焙);
     *  OES 子类(ViewPanel)覆写 tintOf/hoverOn 保留自身观感。 */
    private static final float[] sTint = {1f, 1f, 1f, 1f};
    /** gt_accent #FF9D3F(DES-03 token) */
    protected static final float HOVER_R = 1f, HOVER_G = 0x9D / 255f, HOVER_B = 0x3F / 255f;

    public Panel(float x, float y, float z, float w, float h, float yawDeg) {
        this(x, y, z, w, h, yawDeg, 0f);
    }

    public Panel(float x, float y, float z, float w, float h, float yawDeg, float pitchDeg) {
        this.x = x; this.y = y; this.z = z;
        this.w = w; this.h = h;
        this.yawDeg = yawDeg;
        this.pitchDeg = pitchDeg;
    }

    /** GL 线程装载纹理(同时校准实际绘制尺寸) */
    public void setTexture(int tex, int texW, int texH) {
        mOes = false;
        mTex = tex;
        if (tex > 0 && texH > 0) mAspect = texW / (float) texH;
        calibrateDraw();
    }

    /** OES 模式(ViewPanel):纹理是 EXTERNAL_OES, updateTexImage 后流内容随宽高比固定 */
    public void setOesMode(int texW, int texH) {
        mOes = true;
        mTex = 1;   // 占位非 0, 真纹理 id 在 ViewPanel 内部自持
        if (texW > 0 && texH > 0) mAspect = texW / (float) texH;
        calibrateDraw();
    }

    private void calibrateDraw() {
        float ww = w, hh = h;
        if (mAspect > 0) ww = h * mAspect;          // 以 h 为准, 宽按纹理比(不拉伸)
        if (ww > w * 1.35f) { ww = w; hh = w / mAspect; }   // 超宽则以 w 为准
        mDrawW = ww;
        mDrawH = hh;
    }

    public boolean isOes() { return mOes; }

    /** P4: 渐变乘子(0=全透明, 1=常态;组切换淡出淡入) */
    public void setAlphaMul(float a) { mAlphaMul = a < 0f ? 0f : (a > 1f ? 1f : a); }
    public float alphaMul() { return mAlphaMul; }

    public int getTexture() { return mTex; }
    public void setState(int s) { mState = s; }
    public int getState() { return mState; }

    /* ---- 射线命中(docs/07 §3):本地轴与 draw() 同序 Ry(yaw)→Rx(pitch) ---- */

    /** 本地轴 out9 = U(0..2) / V(3..5) / N(6..8, 法线朝用户) */
    private void axes(float[] out9) {
        float ry = (float) Math.toRadians(yawDeg);
        float rp = (float) Math.toRadians(pitchDeg);
        float cy = (float) Math.cos(ry), sy = (float) Math.sin(ry);
        float cp = (float) Math.cos(rp), sp = (float) Math.sin(rp);
        // M = Ry·Rx;列 = M·(1,0,0)/(0,1,0)/(0,0,1)
        out9[0] = cy;      out9[1] = 0f;  out9[2] = -sy;        // U
        out9[3] = sy * sp; out9[4] = cp;  out9[5] = cy * sp;     // V
        out9[6] = sy * cp; out9[7] = -sp; out9[8] = cy * cp;     // N
    }

    /** 射线 vs 面板矩形(docs/07 §3)。命中 → 写入 hit 并返回 true;UV 左上原点。 */
    public boolean rayHit(float[] O, float[] D, Ray.Hit hit) {
        float dw = mDrawW, dh = mDrawH;
        if (dw <= 0f || dh <= 0f) return false;
        float[] ax = new float[9];
        axes(ax);
        float[] n = new float[]{ax[6], ax[7], ax[8]};
        float[] co = new float[]{x, y, z};
        float denom = Ray.dot(D, n);
        if (Math.abs(denom) < 1e-6f) return false;
        float t = Ray.dot(Ray.sub(co, O), n) / denom;
        if (t <= 0f) return false;
        float px = O[0] + D[0] * t, py = O[1] + D[1] * t, pz = O[2] + D[2] * t;
        float dx = px - x, dy = py - y, dz = pz - z;
        float du = dx * ax[0] + dy * ax[1] + dz * ax[2];
        float dv = dx * ax[3] + dy * ax[4] + dz * ax[5];
        float hu = dw / 2f, hv = dh / 2f;
        if (Math.abs(du) > hu || Math.abs(dv) > hv) return false;
        hit.panel = this;
        hit.t = t;
        hit.u = du / (2f * hu) + 0.5f;
        hit.v = 1f - (dv / (2f * hv) + 0.5f);
        hit.px = px; hit.py = py; hit.pz = pz;
        return true;
    }

    public float drawW() { return mDrawW; }
    public float drawH() { return mDrawH; }

    /** 模型→MVP(子类 OES 绘制复用);最终矩阵在 mModel */
    protected void computeMvp(float[] proj, float[] view) {
        Matrix.setIdentityM(mModel, 0);
        Matrix.translateM(mModel, 0, x, y, z);
        Matrix.rotateM(mModel, 0, yawDeg, 0, 1, 0);
        Matrix.rotateM(mModel, 0, pitchDeg, 1, 0, 0);
        Matrix.scaleM(mModel, 0, mDrawW, mDrawH, 1);
        Matrix.multiplyMM(mMVP, 0, view, 0, mModel, 0);
        Matrix.multiplyMM(mModel, 0, proj, 0, mMVP, 0);
    }

    /** 常态 tint(子类可覆写;ViewPanel OES 无烘焙描边, hover 走轻微提亮) */
    protected float[] tintOf() {
        return sTint;
    }

    /** hover 琥珀描边开关(uHover.a)。位图面板=true;ViewPanel 覆写 false(OES 无掩码位图)。 */
    protected boolean hoverOn() {
        return mState != NORMAL;
    }

    /**
     * 单眼绘制(proj 与 V 由 DeskScene 每眼一次构建)。
     * 几何 = setTexture 校准的 mDrawW/mDrawH(与 rayHit 一致)。
     */
    public void draw(int vpX, int vpY, int vpW, int vpH, float[] proj, float[] view) {
        int tex = mTex;
        if (tex == 0 || mOes) return;   // OES 由子类 ViewPanel 自绘
        int prog = DeskGL.program();
        if (prog == 0) return;
        computeMvp(proj, view);

        GLES20.glViewport(vpX, vpY, vpW, vpH);
        GLES20.glUseProgram(prog);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
        GLES20.glUniform1i(DeskGL.uniformTex(), 0);
        GLES20.glUniformMatrix4fv(DeskGL.uniformMVP(), 1, false, mModel, 0);
        float[] tint = tintOf();
        GLES20.glUniform4f(DeskGL.uniformTint(), tint[0], tint[1], tint[2],
                (mState == ACTIVE ? 1f : tint[3]) * mAlphaMul);
        GLES20.glUniform4f(DeskGL.uniformHover(), HOVER_R, HOVER_G, HOVER_B,
                hoverOn() ? 1f : 0f);   // DES-06 §5-4: hover 琥珀 uniform(着色器掩码换色, 零重烘焙)
        FloatBuffer fb = DeskGL.unitQuad();
        GLES20.glVertexAttribPointer(DeskGL.attribPos(), 3, GLES20.GL_FLOAT, false, 20, fb);
        GLES20.glEnableVertexAttribArray(DeskGL.attribPos());
        GLES20.glVertexAttribPointer(DeskGL.attribUV(), 2, GLES20.GL_FLOAT, false, 20, fb.position(3));
        GLES20.glEnableVertexAttribArray(DeskGL.attribUV());
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        fb.position(0);
    }
}
