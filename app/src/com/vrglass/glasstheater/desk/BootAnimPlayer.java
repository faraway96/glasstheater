package com.vrglass.glasstheater.desk;

import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.opengl.GLES20;
import android.opengl.Matrix;

import java.nio.FloatBuffer;

/**
 * 开机动画(docs/06 §6 P4):boot_anim 168 帧序列(实测 800×160 条带帧), 流式解码上传。
 * 帧内存策略(docs/06 §7):inPreferredConfig RGBA_4444(≈256KB/帧), 只保留当前帧纹理。
 * 绘制:黑底居中条带;结束前 300ms 淡出;任意手柄键跳过;播完交还场景(面板渐入)。
 * 30fps × 168 帧 ≈ 5.6s(华为观感量级)。
 */
final class BootAnimPlayer {
    private static final String TAG = "BootAnim";
    private static final int FPS = 30;
    private static final long FADE_US = 300_000;   // 结尾淡出

    private final AssetManager mAm;
    private String[] mFrames;
    private int mCurrent = -1;
    private int mTex;
    private long mStartNs;
    private boolean mPlaying;
    private boolean mSkip;
    private FloatBuffer mQuad;

    BootAnimPlayer(AssetManager am) {
        mAm = am;
        mQuad = java.nio.ByteBuffer.allocateDirect(20 * 4)
                .order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();
    }

    /** GL 线程:准备帧清单(缺图则整体跳过) */
    void prepare() {
        if (mAm == null) return;
        mFrames = DeskAssets.listBootAnim(mAm);
        if (mFrames == null || mFrames.length == 0) mFrames = null;
    }

    void start() {
        if (mFrames == null) return;
        mPlaying = true;
        mSkip = false;
        mCurrent = -1;
        mStartNs = System.nanoTime();
    }

    boolean isActive() { return mPlaying; }

    boolean isDone() { return !mPlaying; }

    /** 任意确认键:跳过动画 */
    void skip() {
        if (mPlaying) {
            mSkip = true;
        }
    }

    /** GL 线程每帧:推进帧号并按需上传;结束(含淡出完)返回 false */
    boolean update() {
        if (!mPlaying) return false;
        long el = System.nanoTime() - mStartNs;
        int fps = mSkip ? 8 : FPS;                     // 跳过=快进
        int idx = (int) (el / (1_000_000_000L / fps));
        if (mSkip && idx < mFrames.length - 1) idx = mFrames.length - 1;
        if (idx >= mFrames.length) {                   // 帧完 → 淡出窗
            long over = el - (long) mFrames.length * 1_000_000_000L / FPS;
            if (over > FADE_US) {
                releaseTex();
                mPlaying = false;
                return false;
            }
            if (mCurrent != mFrames.length) showFrame(mFrames.length - 1);
            return true;
        }
        if (idx != mCurrent) showFrame(idx);
        return true;
    }

    /** 退出播放后释放最后一帧 */
    void releaseTex() {
        if (mTex != 0) {
            DeskGL.deleteTextureLater(mTex);
            mTex = 0;
        }
    }

    private void showFrame(int idx) {
        mCurrent = idx;
        Bitmap b = DeskAssets.readBitmap4444(mAm, mFrames[idx]);
        if (b == null) return;
        int old = mTex;
        mTex = DeskGL.bitmapToTexture(b);
        b.recycle();
        if (old != 0) DeskGL.deleteTextureLater(old);
    }

    /**
     * 全屏 2D 绘制(每眼一次):黑透明底(清屏即黑) + 居中条带(宽=眼宽 50%);
     * 结尾 300ms alpha 淡出。
     */
    void draw(int vpX, int vpY, int vpW, int vpH, int rollDeg) {
        if (mTex == 0) return;
        int prog = DeskGL.program();
        if (prog == 0) return;
        GLES20.glViewport(vpX, vpY, vpW, vpH);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glUseProgram(prog);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mTex);
        GLES20.glUniform1i(DeskGL.uniformTex(), 0);
        float alpha = 1f;
        if (mCurrent >= mFrames.length - 1) {          // 淡出窗
            long el = System.nanoTime() - mStartNs;
            long frameEnd = (long) mFrames.length * 1_000_000_000L / FPS;
            long over = el - frameEnd;
            if (over > 0) {
                alpha = 1f - Math.min(1f, over / (float) FADE_US);
            }
        }
        GLES20.glUniform4f(DeskGL.uniformTint(), 1f, 1f, 1f, alpha);
        // NDC 定标:条带宽=眼宽 50%(sx=1), 高按 5:1 条带比(sy=0.2·vpW/vpH)
        float sx = 1f, sy = 0.2f * vpW / (float) vpH;
        float[] m = new float[16];
        Matrix.setIdentityM(m, 0);
        Matrix.rotateM(m, 0, rollDeg, 0, 0, 1);          // 半屏物理旋转补偿(与视频墙 rL/rR 同规则)
        Matrix.scaleM(m, 0, sx * 1.5f, sy * 1.5f, 1);    // 旋转过扫, 防露角
        GLES20.glUniformMatrix4fv(DeskGL.uniformMVP(), 1, false, m, 0);
        mQuad.position(0);
        mQuad.put(new float[]{
                -0.5f, -0.5f, 0f, 0f, 1f,
                 0.5f, -0.5f, 0f, 1f, 1f,
                -0.5f,  0.5f, 0f, 0f, 0f,
                 0.5f,  0.5f, 0f, 1f, 0f}).position(0);
        GLES20.glVertexAttribPointer(DeskGL.attribPos(), 3, GLES20.GL_FLOAT, false, 20, mQuad);
        GLES20.glEnableVertexAttribArray(DeskGL.attribPos());
        GLES20.glVertexAttribPointer(DeskGL.attribUV(), 2, GLES20.GL_FLOAT,
                false, 20, mQuad.position(3));
        GLES20.glEnableVertexAttribArray(DeskGL.attribUV());
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        mQuad.position(0);
    }
}
