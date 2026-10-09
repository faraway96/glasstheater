package com.vrglass.glasstheater.desk;

import android.graphics.Bitmap;
import android.opengl.EGL14;
import android.opengl.EGLContext;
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
    private static int sAPos = -1, sAUV = -1, sUMVP = -1, sUTex = -1, sUTint = -1, sUHover = -1;
    private static int sProgOes;                        // ViewPanel 专用(samplerExternalOES)
    private static int sOPos = -1, sOUV = -1, sOMVP = -1, sOTex = -1, sOTint = -1;
    private static final List<Integer> sDeleteQ = new ArrayList<Integer>();
    /** DEV-T1(R2): 当前程序缓存所属 EGLContext(EGLObjectHandle.equals 按原生句柄比对;
     *  注意 eglGetCurrentContext 每次返回新包装对象, 必须用 equals 而非引用比较) */
    private static EGLContext sCtx;

    /**
     * DEV-T1(R2): per-context 程序缓存换建。program/texture id 是 per-context(per share-group)
     * 资源——GlassService 桌面与 DeskPreviewActivity 预览各建独立 EGLContext(docs/06 §9.7),
     * 旧单例缓存在另一 context 下语义无效(花屏/空绘)。检测当前 context 与缓存归属不一致即整体
     * 作废重建; 旧 id 不跨 context 删(防误删新 context 复用的同名 id), 随旧 context 销毁由驱动回收
     * (本工程每个 VrGlRenderer context 以 EGL_NO_CONTEXT 独享 share group, 最后 context 销毁即全释放)。
     * GlassService 主路径(单活动 context)每次仅一次 handle 比对, 行为零变化; 预览路径经此处隔离。
     * 须在 DeskGL 类锁内调用(program/programOes/consumeDeletes 均 static synchronized)。
     */
    private static void ensureCtx() {
        EGLContext cur = EGL14.eglGetCurrentContext();
        if (cur == null || cur.equals(EGL14.EGL_NO_CONTEXT)) return;   // 无当前 context: 维持原状(GL 调用自会失败)
        if (sCtx != null && cur.equals(sCtx)) return;
        sProg = 0;
        sAPos = -1; sAUV = -1; sUMVP = -1; sUTex = -1; sUTint = -1; sUHover = -1;
        sProgOes = 0;
        sOPos = -1; sOUV = -1; sOMVP = -1; sOTex = -1; sOTint = -1;
        synchronized (sDeleteQ) { sDeleteQ.clear(); }   // 待删纹理属旧 context, 不跨 context 删
        sCtx = cur;
    }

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
        ensureCtx();                                    // DEV-T1(R2): context 换建检测
        if (sProg != 0) return sProg;
        String vs = "attribute vec3 aPos3;\n"
                + "attribute vec2 aUV;\n"
                + "uniform mat4 uMVP;\n"
                + "varying vec2 vTC;\n"
                + "void main(){ gl_Position = uMVP * vec4(aPos3,1.0); vTC = aUV; }";
        String fs = "precision mediump float;\n"
                + "uniform sampler2D uTex;\n"
                + "uniform vec4 uTint;\n"
                + "uniform vec4 uHover;\n"
                + "varying vec2 vTC;\n"
                + "void main(){\n"
                + "  vec4 c = texture2D(uTex, vTC) * uTint;\n"
                /*  DES-06 §3.1/§5-4 hover 琥珀 uniform(零重烘焙): 位图烘焙时描边 alpha=255、
                 *  其余内容 alpha≤240 —— uHover.a>0(hover/active)时 alpha≥0.98 的描边像素
                 *  整体换色为 uHover.rgb(gt_accent), 常态 uHover.a=0 本行不生效。 */
                + "  float m = step(0.98, c.a) * uHover.a;\n"
                + "  gl_FragColor = vec4(mix(c.rgb, uHover.rgb, m), max(c.a, m));\n"
                + "}";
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
        sUHover = GLES20.glGetUniformLocation(p, "uHover");
        return p;
    }

    static int attribPos() { return sAPos; }
    static int attribUV() { return sAUV; }
    static int uniformMVP() { return sUMVP; }
    static int uniformTex() { return sUTex; }
    static int uniformTint() { return sUTint; }
    static int uniformHover() { return sUHover; }

    /** OES 程序(ViewPanel 专用, 与 sampler2D 分程序防状态泄漏, docs/06 §7) */
    static synchronized int programOes() {
        ensureCtx();                                    // DEV-T1(R2): context 换建检测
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
        ensureCtx();                                    // DEV-T1(R2): 帧头先做 context 换建检测(队列已在换建时清空)
        synchronized (sDeleteQ) {
            for (Integer t : sDeleteQ) {
                try { GLES20.glDeleteTextures(1, new int[]{t}, 0); } catch (Throwable ignored) { }
            }
            sDeleteQ.clear();
        }
    }

    private DeskGL() { }
}
