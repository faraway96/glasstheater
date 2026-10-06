package com.vrglass.glasstheater;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** GL 双视口渲染器: 输入=MediaPlayer SurfaceTexture, 输出=眼镜屏 Surface
 *  模式: 0=平铺 1=SBS-A(左半区逆90/右半区顺90) 2=SBS-B(反向) */
public class VrGlRenderer {
    public interface Host { void onInputSurface(Surface s); }

    private volatile Thread mThread;
    private volatile boolean mRunning;
    private volatile Surface mPendingOut;
    private volatile int mVideoW, mVideoH;
    private volatile int mMode = 1;
    private volatile boolean mFill;
    private volatile int mMirror = 0;   /* 0原始 1居中方大 2旋转铺满 */
    private volatile float mScale = 1.0f; /* 画面占比, 往后推=调小 */
    private volatile boolean mFrameDirty = true;
    private volatile Surface mInput;
    private volatile Host mHost;
    private final Object mLock = new Object();
    private android.os.HandlerThread mCbThread;

    public void start(Surface out, Host host) {
        mHost = host;
        mPendingOut = out;
        mRunning = true;
        mFrameDirty = true;
        Thread t = new Thread(new Runnable() { @Override public void run() { loop(); } }, "VrGl");
        mThread = t;
        t.start();
    }

    public void stop() {
        mRunning = false;
        kick();
        Thread t = mThread;
        mThread = null;
        if (t != null) {
            t.interrupt();
            try { t.join(1000); } catch (InterruptedException ignored) { }
        }
        if (mCbThread != null) {
            mCbThread.quitSafely();
            mCbThread = null;
        }
    }

    public Surface getInputSurface() { return mInput; }

    public void setVideoSize(int w, int h) { mVideoW = w; mVideoH = h; mFrameDirty = true; kick(); }
    public void setMode(int m) { mMode = m; mFrameDirty = true; kick(); }
    public void setFill(boolean f) { mFill = f; mFrameDirty = true; kick(); }
    public void setMirrorMode(int m) { mMirror = m; mFrameDirty = true; kick(); }
    public void setScale(float f) { mScale = f; mFrameDirty = true; kick(); }

    private void kick() { synchronized (mLock) { mLock.notifyAll(); } }

    private void loop() {
        EGLDisplay disp = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(disp, ver, 0, ver, 1)) return;
        int[] cfgAttr = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE};
        int[] num = new int[1];
        EGLConfig[] cfg = new EGLConfig[1];
        EGL14.eglChooseConfig(disp, cfgAttr, 0, cfg, 0, 1, num, 0);
        if (num[0] == 0) return;
        int[] ctxAttr = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        EGLContext ctx = EGL14.eglCreateContext(disp, cfg[0], EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
        if (ctx == EGL14.EGL_NO_CONTEXT) return;
        EGLSurface eglOut = EGL14.eglCreateWindowSurface(disp, cfg[0], mPendingOut, new int[]{EGL14.EGL_NONE}, 0);
        if (eglOut == EGL14.EGL_NO_SURFACE) return;
        if (!EGL14.eglMakeCurrent(disp, eglOut, eglOut, ctx)) return;

        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0]);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        mCbThread = new android.os.HandlerThread("VrGlCb");
        mCbThread.start();
        android.os.Handler cbh = new android.os.Handler(mCbThread.getLooper());
        SurfaceTexture st = new SurfaceTexture(tex[0]);
        st.setDefaultBufferSize(1280, 720);
        Surface in = new Surface(st);
        mInput = in;
        Host host = mHost;
        if (host != null) host.onInputSurface(in);

        int prog = buildProgram();
        int aPos = GLES20.glGetAttribLocation(prog, "aPos");
        int uXform = GLES20.glGetUniformLocation(prog, "uXform");
        int uCrop = GLES20.glGetUniformLocation(prog, "uCrop");
        int uST = GLES20.glGetUniformLocation(prog, "uST");
        int uTex = GLES20.glGetUniformLocation(prog, "uTex");

        final Object frameLock = new Object();
        st.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
            @Override public void onFrameAvailable(SurfaceTexture s) {
                mFrameDirty = true;
                synchronized (frameLock) { frameLock.notifyAll(); }
            }
        }, cbh);
        float[] xform = new float[16];
        long lastRender = 0;
        int lastW = 0, lastH = 0;

        while (mRunning) {
            synchronized (frameLock) {
                try { frameLock.wait(50); } catch (InterruptedException ignored) { }
            }
            if (!mRunning) break;
            long nowN = System.nanoTime();
            if (nowN - lastRender > 100_000_000L) mFrameDirty = true;  /* 100ms 兜底 */
            if (!mFrameDirty) continue;
            lastRender = nowN;
            try {
                st.updateTexImage();
            } catch (Exception e) {
                continue;
            }
            mFrameDirty = false;
            st.getTransformMatrix(xform);

            int[] sz = new int[2];
            EGL14.eglQuerySurface(disp, eglOut, EGL14.EGL_WIDTH, sz, 0);
            EGL14.eglQuerySurface(disp, eglOut, EGL14.EGL_HEIGHT, sz, 1);
            int W = sz[0], H = sz[1];
            int vw = mVideoW > 0 ? mVideoW : 1280;
            int vh = mVideoH > 0 ? mVideoH : 720;
            int mode = mMode;
            int mirror = mMirror;

            /* VirtualDisplay 不会自己改缓冲尺寸 → 必须跟随 */
            if (vw != lastW || vh != lastH) {
                try { st.setDefaultBufferSize(vw, vh); } catch (Exception ignored) { }
                lastW = vw; lastH = vh;
                mFrameDirty = true;
            }
            /* 裁切窗(uv)与有效内容尺寸 */
            float cx0 = 0f, cy0 = 0f, cx1 = 1f, cy1 = 1f;
            int rotX = 0;
            int vw2 = vw, vh2b = vh;
            if (mirror == 1 && vh > vw) {           /* 居中方大: 裁中央正方形 */
                float frac = vw / (float) vh;
                cy0 = (1f - frac) / 2f;
                cy1 = 1f - cy0;
                vh2b = vw;                           /* 方形内容 */
            }
            if (mirror == 2) rotX = 90;              /* 旋转铺满 */

            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glUseProgram(prog);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0]);
            GLES20.glUniform1i(uTex, 0);
            GLES20.glUniformMatrix4fv(uST, 1, false, xform, 0);

            GLES20.glUniform4f(uCrop, cx0, cy0, cx1, cy1);
            if (mode == 0) {
                drawViewport(aPos, uXform, 0, 0, W, H, vw2, vh2b, rotX, mFill, mScale);
            } else {
                int rL = ((mode == 1) ? -90 : 90) + rotX;
                int rR = ((mode == 1) ? 90 : -90) + rotX;
                drawViewport(aPos, uXform, 0, 0, W / 2, H, vw2, vh2b, rL, mFill, mScale);
                drawViewport(aPos, uXform, W / 2, 0, W / 2, H, vw2, vh2b, rR, mFill, mScale);
            }
            EGL14.eglSwapBuffers(disp, eglOut);
        }

        try { st.setOnFrameAvailableListener(null); } catch (Exception ignored) { }
        try { in.release(); st.release(); } catch (Exception ignored) { }
        mInput = null;
        GLES20.glDeleteProgram(prog);
        GLES20.glDeleteTextures(1, tex, 0);
        EGL14.eglMakeCurrent(disp, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroySurface(disp, eglOut);
        EGL14.eglDestroyContext(disp, ctx);
    }

    private static void drawViewport(int aPos, int uXform,
            int vx, int vy, int vpw, int vph, int contW, int contH, int rotDeg, boolean fill, float scale) {
        GLES20.glViewport(vx, vy, vpw, vph);
        boolean noRot = (rotDeg % 180 == 0);
        float effW = noRot ? contW : contH;
        float effH = noRot ? contH : contW;
        float s = fill ? Math.max(vpw / effW, vph / effH) : Math.min(vpw / effW, vph / effH);
        float kx = contW * s / vpw * scale;
        float ky = contH * s / vph * scale;
        float[] m = new float[16];
        Matrix.setIdentityM(m, 0);
        Matrix.rotateM(m, 0, rotDeg, 0, 0, 1);
        Matrix.scaleM(m, 0, kx, ky, 1);
        GLES20.glUniformMatrix4fv(uXform, 1, false, m, 0);

        FloatBuffer fb = ByteBuffer.allocateDirect(32)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, fb);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private static int buildProgram() {
        String vs = "attribute vec2 aPos;\n"
                + "uniform mat4 uXform;\n"
                + "uniform mat4 uST;\n"
                + "uniform vec4 uCrop;\n"
                + "varying vec2 vTC;\n"
                + "void main(){ gl_Position = uXform * vec4(aPos,0.0,1.0);"
                + " vTC = (uST * vec4(mix(uCrop.xy, uCrop.zw, aPos*0.5+0.5),0.0,1.0)).xy; }";
        String fs = "#extension GL_OES_EGL_image_external : require\n"
                + "precision mediump float;\n"
                + "uniform samplerExternalOES uTex;\n"
                + "varying vec2 vTC;\n"
                + "void main(){ gl_FragColor = texture2D(uTex, vTC); }";
        int[] ok = new int[1];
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
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        GLES20.glDeleteShader(v);
        GLES20.glDeleteShader(f);
        return p;
    }
}
