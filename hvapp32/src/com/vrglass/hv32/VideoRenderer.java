package com.vrglass.hv32;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * 真实内容：把 MediaPlayer 解码帧经 SurfaceTexture(OES) 贴进华为眼睛 swapchain。
 *
 * 链路：MediaPlayer --解码--> Surface(SurfaceTexture) --updateTexImage--> OES 纹理
 *       --本类 quad 着色器--> 华为 eye FBO(fbo=1/2, 2048²) --submitFrame--> 合成器 --> 镜片
 *
 * 几何：世界锚定巨幕 —— quad 放在 z=-dist 的世界坐标平面上，尺寸按视频宽高比在视场内取最大，
 *       MVP = 厂商投影 × (头姿 × 厂商 view)。好处：不拉伸、双眼天然有视差、头一动就看别处。
 *       （旧版是 NDC 全屏 + 拉伸填满，几何比例失真，已废弃。）
 *
 * 为什么用 OES 而不是普通 2D 纹理：MediaPlayer 只能输出到 Surface，走 SurfaceTexture
 * 就必须用 samplerExternalOES —— 与原厂 VrGlRenderer 同一套约定。
 */
public class VideoRenderer {
    private static final String TAG = "HV32-VID";

    private final Context mCtx;
    private final String mPath;

    private MediaPlayer mPlayer;
    private SurfaceTexture mST;
    private Surface mSurface;
    private int mTex;

    private int mProg;
    private int mAPos, mAUV, mUMVP, mUST;
    private final float[] mSTMat = new float[16];
    private final float[] mMVP = new float[16];

    private FloatBuffer mPosBuf;
    /** eye==0（厂商 SIDE_LEFT=左眼）UV。 */
    private FloatBuffer mUVBuf;
    /** eye==1（厂商 SIDE_RIGHT=右眼）UV：与 mUVBuf 只差 mRotEye1（两块面板安装朝向相差 180°）。 */
    private FloatBuffer mUVBuf1;

    /** 眼睛纹理里内容的朝向（0/90/180/270，顺时针为正），由 MainActivity 按输出路径设定。 */
    private volatile int mRot = 0;
    private volatile int mRotEye1 = 0;

    private volatile boolean mOk;
    private int mVideoW, mVideoH;
    private long mDrawn;
    private String mErr = "";
    private long mLastLog;

    public VideoRenderer(Context c, String path) {
        mCtx = c;
        mPath = path;
    }

    public boolean ok() {
        return mOk;
    }

    public void setRot(int deg) {
        mRot = ((deg % 360) + 360) % 360;
        buildUV();
    }

    public void setRotEye1(int deg) {
        mRotEye1 = ((deg % 360) + 360) % 360;
        buildUV();
    }

    public String status() {
        return "video=" + mVideoW + "x" + mVideoH + " drawn=" + mDrawn
                + " rot=" + mRot + "/" + mRotEye1 + (mOk ? "" : (" ERR=" + mErr));
    }

    /** 视频宽高比（未知时按 16:9）。 */
    public float aspect() {
        return (mVideoW > 0 && mVideoH > 0) ? mVideoW / (float) mVideoH : 16f / 9f;
    }

    /** 按给定旋转角生成四个角的 UV（顺序与 mPosBuf 的 BL,BR,TL,TR 对应）。 */
    private void fillUV(FloatBuffer buf, int rot) {
        if (buf == null) {
            return;
        }
        float[][] uv = {{0, 0}, {1, 0}, {0, 1}, {1, 1}};
        float[][] out = new float[4][2];
        for (int k = 0; k < 4; k++) {
            float u = uv[k][0], v = uv[k][1];
            float ru, rv;
            switch (((rot % 360) + 360) % 360) {
                case 90:  ru = 1 - v; rv = u;     break;
                case 180: ru = 1 - u; rv = 1 - v; break;
                case 270: ru = v;     rv = 1 - u; break;
                default:  ru = u;     rv = v;     break;
            }
            out[k][0] = ru;
            out[k][1] = rv;
        }
        buf.clear();
        for (float[] p : out) {
            buf.put(p[0]);
            buf.put(p[1]);
        }
        buf.position(0);
    }

    /** 重建双眼 UV 缓冲：eye0 用 mRot，eye1 用 mRot+mRotEye1。 */
    private void buildUV() {
        fillUV(mUVBuf, mRot);
        fillUV(mUVBuf1, mRot + mRotEye1);
    }

    /** 必须在 GL 上下文已 current 的线程上调用。 */
    public boolean start() {
        try {
            mProg = buildProgram();
            if (mProg == 0) {
                mErr = "着色器链接失败";
                return false;
            }
            mAPos = GLES20.glGetAttribLocation(mProg, "aPos");
            mAUV = GLES20.glGetAttribLocation(mProg, "aUV");
            mUMVP = GLES20.glGetUniformLocation(mProg, "uMVP");
            mUST = GLES20.glGetUniformLocation(mProg, "uST");

            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            mTex = t[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTex);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            mST = new SurfaceTexture(mTex);
            mSurface = new Surface(mST);

            mPlayer = new MediaPlayer();
            mPlayer.setDataSource(mPath);
            mPlayer.setSurface(mSurface);
            mPlayer.setLooping(true);
            mPlayer.prepare();          // 本地文件，同步准备可接受
            mVideoW = mPlayer.getVideoWidth();
            mVideoH = mPlayer.getVideoHeight();
            mPlayer.start();

            mPosBuf = ByteBuffer.allocateDirect(4 * 3 * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            mUVBuf = ByteBuffer.allocateDirect(4 * 2 * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            mUVBuf1 = ByteBuffer.allocateDirect(4 * 2 * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            buildUV();
            Matrix.setIdentityM(mSTMat, 0);

            mOk = true;
            Log.i(TAG, "视频已就绪: " + mPath + " " + mVideoW + "x" + mVideoH
                    + " dur=" + mPlayer.getDuration() + "ms");
            return true;
        } catch (Throwable e) {
            mErr = e.toString();
            Log.e(TAG, "视频启动失败: " + Log.getStackTraceString(e));
            release();
            return false;
        }
    }

    /** 每帧调一次（GL 线程）。 */
    public void updateTex() {
        if (!mOk || mST == null) {
            return;
        }
        try {
            mST.updateTexImage();
            mST.getTransformMatrix(mSTMat);
        } catch (Throwable e) {
            if (mDrawn < 3) {
                Log.w(TAG, "updateTexImage 失败: " + e);
            }
        }
    }

    /**
     * 画单眼：世界锚定巨幕。
     *
     * 与旧版（NDC 全屏 + 拉伸填满）的区别：① 用**厂商给的投影矩阵**决定视场，
     * ② 用调用方合成的 view（= 头姿 × 厂商 view）决定朝向，③ quad 放在 z=-d 的世界坐标上、
     * 尺寸按视频宽高比算且在视场内取最大 → 不再拉伸、两眼天然有视差。
     *
     * @param vx,vy,vw,vh 该眼的 GL viewport（prepareSwapchain 设好的）
     * @param projM       厂商投影矩阵
     * @param viewM       调用方 view 矩阵（含头姿）
     * @param halfW,halfH 银幕半宽/半高（世界单位，已按宽高比适配）
     * @param dist        银幕距离（世界单位，z = -dist）
     * @param eye         厂商约定 0=SIDE_LEFT 1=SIDE_RIGHT（决定用哪套 UV）
     */
    public void drawEye(int vx, int vy, int vw, int vh, float[] projM, float[] viewM,
                        float halfW, float halfH, float dist, int mode, int eye) {
        if (!mOk) {
            return;
        }
        GLES20.glViewport(vx, vy, vw, vh);
        /* ★★ 关键：华为模块在同一个 GL 上下文里留着自己的状态。
         *   glClear 不受这些状态影响（所以纯色块一直可见），
         *   但画 quad 会受 → 背面剔除/深度/混合/裁剪/写掩码任意一项都能让整块 quad 消失。
         *   这里全部显式复位，不依赖调用方。 */
        GLES20.glDisable(GLES20.GL_CULL_FACE);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        GLES20.glDisable(GLES20.GL_STENCIL_TEST);
        GLES20.glColorMask(true, true, true, true);
        GLES20.glDepthMask(false);
        GLES20.glUseProgram(mProg);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(mProg, "uTex"), 0);
        GLES20.glUniformMatrix4fv(mUST, 1, false, mSTMat, 0);

        mPosBuf.position(0);
        if (mode == 1) {
            // 旧行为（对照用）：NDC 全屏 + 拉伸填满，忽略厂商 view/proj
            Matrix.setIdentityM(mMVP, 0);
            mPosBuf.put(new float[]{
                    -1f, -1f, 0f,
                    1f, -1f, 0f,
                    -1f, 1f, 0f,
                    1f, 1f, 0f});
        } else {
            // 世界锚定银幕：MVP = 厂商投影 × (头姿 × 厂商 view)，quad 在 z=-dist 的平面上
            Matrix.multiplyMM(mMVP, 0, projM, 0, viewM, 0);
            mPosBuf.put(new float[]{
                    -halfW, -halfH, -dist,
                    halfW, -halfH, -dist,
                    -halfW, halfH, -dist,
                    halfW, halfH, -dist});
        }
        mPosBuf.position(0);
        GLES20.glUniformMatrix4fv(mUMVP, 1, false, mMVP, 0);

        GLES20.glVertexAttribPointer(mAPos, 3, GLES20.GL_FLOAT, false, 0, mPosBuf);
        GLES20.glEnableVertexAttribArray(mAPos);
        GLES20.glVertexAttribPointer(mAUV, 2, GLES20.GL_FLOAT, false, 0,
                (eye == 1) ? mUVBuf1 : mUVBuf);
        GLES20.glEnableVertexAttribArray(mAUV);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        mDrawn++;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - mLastLog >= 10000) {
            mLastLog = now;
            Log.i(TAG, "视频绘制 " + mVideoW + "x" + mVideoH
                    + " 累计=" + mDrawn + " vp=" + vx + "," + vy + "," + vw + "," + vh
                    + " glErr=" + GLES20.glGetError());
        }
    }

    public void release() {
        mOk = false;
        try {
            if (mPlayer != null) {
                mPlayer.stop();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (mPlayer != null) {
                mPlayer.release();
            }
        } catch (Throwable ignored) {
        }
        mPlayer = null;
        try {
            if (mSurface != null) {
                mSurface.release();
            }
        } catch (Throwable ignored) {
        }
        mSurface = null;
        try {
            if (mST != null) {
                mST.release();
            }
        } catch (Throwable ignored) {
        }
        mST = null;
        if (mTex != 0) {
            GLES20.glDeleteTextures(1, new int[]{mTex}, 0);
            mTex = 0;
        }
        if (mProg != 0) {
            GLES20.glDeleteProgram(mProg);
            mProg = 0;
        }
    }

    private static int buildProgram() {
        String vs = "attribute vec3 aPos;\n"
                + "attribute vec2 aUV;\n"
                + "uniform mat4 uMVP;\n"
                + "uniform mat4 uST;\n"
                + "varying vec2 vTC;\n"
                + "void main(){ gl_Position = uMVP * vec4(aPos,1.0);"
                + " vTC = (uST * vec4(aUV,0.0,1.0)).xy; }";
        String fs = "#extension GL_OES_EGL_image_external : require\n"
                + "precision mediump float;\n"
                + "uniform samplerExternalOES uTex;\n"
                + "varying vec2 vTC;\n"
                + "void main(){ vec4 c = texture2D(uTex, vTC);"
                + " gl_FragColor = vec4(c.rgb, 1.0); }";
        int v = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER);
        GLES20.glShaderSource(v, vs);
        GLES20.glCompileShader(v);
        int f = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER);
        GLES20.glShaderSource(f, fs);
        GLES20.glCompileShader(f);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] != GLES20.GL_TRUE) {
            Log.e(TAG, "program link 失败: " + GLES20.glGetProgramInfoLog(p)
                    + " | vs:" + GLES20.glGetShaderInfoLog(v)
                    + " | fs:" + GLES20.glGetShaderInfoLog(f));
            GLES20.glDeleteProgram(p);
            p = 0;
        }
        GLES20.glDeleteShader(v);
        GLES20.glDeleteShader(f);
        return p;
    }
}
