package com.vrglass.glasstheater.desk;

import android.graphics.Bitmap;
import android.opengl.GLES20;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * desk 包共用 GL 工具(GLES20, docs/06 选型):
 *  - 唯一普通纹理着色程序(aPos3/aUV, uMVP, uTex=sampler2D, uTint)——与视频 OES 程序
 *    (VrGlRenderer.buildProgram3)分程序, 按层分组不交错(docs/06 §7 状态泄漏对策)
 *  - Bitmap → GL 纹理
 *  - 跨线程延迟删除队列(LruCache 回收线程 ≠ GL 线程;DeskScene.drawEye 帧头统一消费)
 */
final class DeskGL {
    private static int sProg;
    private static int sAPos = -1, sAUV = -1, sUMVP = -1, sUTex = -1, sUTint = -1;
    private static int sProgOes;                        // ViewPanel 专用(samplerExternalOES)
    private static int sOPos = -1, sOUV = -1, sOMVP = -1, sOTex = -1, sOTint = -1;
    private static final List<Integer> sDeleteQ = new ArrayList<Integer>();

    /** 共享顶点缓冲:单位四边形 TRIANGLE_STRIP(pos3+uv2), 中心在原点 */
    static FloatBuffer unitQuad() {
        FloatBuffer fb = ByteBuffer.allocateDirect(20 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(new float[]{
                -0.5f, -0.5f, 0f, 0f, 1f,
                 0.5f, -0.5f, 0f, 1f, 1f,
                -0.5f,  0.5f, 0f, 0f, 0f,
                 0.5f,  0.5f, 0f, 1f, 0f}).position(0);
        return fb;
    }

    /** 惰性建程序;返回程序 id(0=失败, 调用方跳过绘制) */
    static synchronized int program() {
        if (sProg != 0) return sProg;
        String vs = "attribute vec3 aPos3;\n"
                + "attribute vec2 aUV;\n"
                + "uniform mat4 uMVP;\n"
                + "varying vec2 vTC;\n"
                + "void main(){ gl_Position = uMVP * vec4(aPos3,1.0); vTC = aUV; }";
        String fs = "precision mediump float;\n"
                + "uniform sampler2D uTex;\n"
                + "uniform vec4 uTint;\n"
                + "varying vec2 vTC;\n"
                + "void main(){ gl_FragColor = texture2D(uTex, vTC) * uTint; }";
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
        if (ok[0] == 0) { GLES20.glDeleteProgram(p); return 0; }
        sProg = p;
        sAPos = GLES20.glGetAttribLocation(p, "aPos3");
        sAUV = GLES20.glGetAttribLocation(p, "aUV");
        sUMVP = GLES20.glGetUniformLocation(p, "uMVP");
        sUTex = GLES20.glGetUniformLocation(p, "uTex");
        sUTint = GLES20.glGetUniformLocation(p, "uTint");
        return p;
    }

    static int attribPos() { return sAPos; }
    static int attribUV() { return sAUV; }
    static int uniformMVP() { return sUMVP; }
    static int uniformTex() { return sUTex; }
    static int uniformTint() { return sUTint; }

    /** OES 程序(ViewPanel 专用, 与 sampler2D 分程序防状态泄漏, docs/06 §7) */
    static synchronized int programOes() {
        if (sProgOes != 0) return sProgOes;
        String vs = "#extension GL_OES_EGL_image_external : require\n"
                + "attribute vec3 aPos3;\n"
                + "attribute vec2 aUV;\n"
                + "uniform mat4 uMVP;\n"
                + "uniform mat4 uST;\n"
                + "varying vec2 vTC;\n"
                + "void main(){ gl_Position = uMVP * vec4(aPos3,1.0);"
                + " vTC = (uST * vec4(aUV,0.0,1.0)).xy; }";
        String fs = "#extension GL_OES_EGL_image_external : require\n"
                + "precision mediump float;\n"
                + "uniform samplerExternalOES uTex;\n"
                + "uniform vec4 uTint;\n"
                + "varying vec2 vTC;\n"
                + "void main(){ gl_FragColor = texture2D(uTex, vTC) * uTint; }";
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
        if (ok[0] == 0) { GLES20.glDeleteProgram(p); return 0; }
        sProgOes = p;
        sOPos = GLES20.glGetAttribLocation(p, "aPos3");
        sOUV = GLES20.glGetAttribLocation(p, "aUV");
        sOMVP = GLES20.glGetUniformLocation(p, "uMVP");
        sOTex = GLES20.glGetUniformLocation(p, "uTex");
        sOTint = GLES20.glGetUniformLocation(p, "uTint");
        return p;
    }

    static int oesAttribPos() { return sOPos; }
    static int oesAttribUV() { return sOUV; }
    static int oesUniformMVP() { return sOMVP; }
    static int oesUniformTex() { return sOTex; }
    static int oesUniformTint() { return sOTint; }
    static int oesUniformST() { return GLES20.glGetUniformLocation(sProgOes, "uST"); }

    /** Bitmap → 预乘 alpha 纹理(GL_LINEAR + CLAMP)。失败返回 0。 */
    static synchronized int bitmapToTexture(Bitmap b) {
        if (b == null || b.isRecycled()) return 0;
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        if (t[0] == 0) return 0;
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0);
        return t[0];
    }

    /** 任意线程投递删除;GL 线程在 drawEye 帧头 consume() */
    static void deleteTextureLater(int tex) {
        if (tex == 0) return;
        synchronized (sDeleteQ) { sDeleteQ.add(tex); }
    }

    static synchronized void consumeDeletes() {
        synchronized (sDeleteQ) {
            for (Integer t : sDeleteQ) {
                try { GLES20.glDeleteTextures(1, new int[]{t}, 0); } catch (Throwable ignored) { }
            }
            sDeleteQ.clear();
        }
    }

    private DeskGL() { }
}
