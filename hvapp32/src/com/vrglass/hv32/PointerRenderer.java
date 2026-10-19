package com.vrglass.hv32;

import android.opengl.GLES20;
import android.opengl.Matrix;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * 手柄指针的**射线 + 光标**绘制器。
 *
 * <p>按华为 VR 桌面 {@code HVRLinePointer} 的契约实现（见
 * {@code docs/华为VR桌面-手柄指针实现契约.md}）：
 * <pre>
 *   m_Line / m_LineRenderer        → 本类的线段绘制（GL_LINES）
 *   m_ObjForwardDir / m_ObjUpDir   → {@link #dirFromQuat} 的轴映射常量
 *   m_PointerIntersection          → {@link #raycastScreen}
 *   m_MeshRenderer / ShowCircle    → {@link #drawCursor} 的端点圆环
 *   m_MaxLineDistance              → {@link #MAX_LEN}
 * </pre>
 *
 * <p>★ 架构要点（与华为一致）：**指针独立于相机**。
 * 相机由头显姿态驱动，指针由手柄姿态驱动，两者互不接管。
 * 这样手柄乱指也不会把画面带出视野。
 */
final class PointerRenderer {

    /** 射线最大长度（米）—— 对应华为 m_MaxLineDistance。 */
    static final float MAX_LEN = 1.2f;

    /* ★ 轴映射 —— 对应华为 m_ObjForwardDir / m_ObjUpDir。
     *
     * 厂商 ctrl3Dof 输出的四元数是「相对重力+磁北」的姿态；射线取它的
     * **局部哪个轴**做前向，取决于厂商机体轴约定，**不能猜**（华为为此设了
     * 显式字段）。这里给出 6 个候选 + 符号，用实测扫定：
     *   0:+X 1:-X 2:+Y 3:-Y 4:+Z 5:-Z
     * 现场用 `set ptaxis <0..5>` 逐个试，看哪个让射线打在银幕上
     * （命中 uv 在 0..1 内且随手柄平滑移动）。 */
    static volatile int AXIS = 4;          // 默认 -Z

    static void setAxis(int a) {
        if (a >= 0 && a <= 5) {
            AXIS = a;
        }
    }

    static float[] forwardAxis() {
        switch (AXIS) {
            case 0:  return new float[]{ 1f,  0f,  0f};
            case 1:  return new float[]{-1f,  0f,  0f};
            case 2:  return new float[]{ 0f,  1f,  0f};
            case 3:  return new float[]{ 0f, -1f,  0f};
            case 4:  return new float[]{ 0f,  0f, -1f};
            default: return new float[]{ 0f,  0f,  1f};
        }
    }

    private int mProg;
    private int mAPos, mUMVP, mUColor;
    private FloatBuffer mBuf;
    /** 光标圆环三角扇顶点（预生成单位圆）。 */
    private FloatBuffer mCursorBuf;
    private static final int CURSOR_SEG = 24;

    private int mDrawn;

    boolean init() {
        String vs = "attribute vec3 aPos;\n"
                + "uniform mat4 uMVP;\n"
                + "void main(){ gl_Position = uMVP * vec4(aPos,1.0); }";
        String fs = "precision mediump float;\n"
                + "uniform vec4 uColor;\n"
                + "void main(){ gl_FragColor = uColor; }";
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
            GLES20.glDeleteProgram(p);
            return false;
        }
        GLES20.glDeleteShader(v);
        GLES20.glDeleteShader(f);
        mProg = p;
        mAPos = GLES20.glGetAttribLocation(p, "aPos");
        mUMVP = GLES20.glGetUniformLocation(p, "uMVP");
        mUColor = GLES20.glGetUniformLocation(p, "uColor");

        mBuf = ByteBuffer.allocateDirect(6 * 4 * 2).order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        // 光标：三角扇（中心 + 圆周）
        mCursorBuf = ByteBuffer.allocateDirect((CURSOR_SEG + 2) * 3 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        mCursorBuf.put(0f).put(0f).put(0f);
        for (int i = 0; i <= CURSOR_SEG; i++) {
            double a = 2 * Math.PI * i / CURSOR_SEG;
            mCursorBuf.put((float) Math.cos(a)).put((float) Math.sin(a)).put(0f);
        }
        mCursorBuf.position(0);
        return true;
    }

    /**
     * 由姿态四元数取射线方向（对应华为 m_ObjForwardDir 映射）。
     *
     * @param q     (x,y,z,w)，单位四元数
     * @param out3  输出世界方向（已归一化）
     */
    static void dirFromQuat(float[] q, float[] out3) {
        // v' = q * OBJ_FORWARD * q⁻¹（用旋转矩阵展开）
        float x = q[0], y = q[1], z = q[2], w = q[3];
        float[] fw = forwardAxis();
        float vx = fw[0], vy = fw[1], vz = fw[2];
        // t = 2 * (q_vec × v)
        float tx = 2f * (y * vz - z * vy);
        float ty = 2f * (z * vx - x * vz);
        float tz = 2f * (x * vy - y * vx);
        float rx = vx + w * tx + (y * tz - z * ty);
        float ry = vy + w * ty + (z * tx - x * tz);
        float rz = vz + w * tz + (x * ty - y * tx);
        float n = (float) Math.sqrt(rx * rx + ry * ry + rz * rz);
        if (n < 1e-6f) {
            out3[0] = 0f;
            out3[1] = 0f;
            out3[2] = -1f;
            return;
        }
        out3[0] = rx / n;
        out3[1] = ry / n;
        out3[2] = rz / n;
    }

    /**
     * 射线与银幕平面求交（对应华为 {@code RaycastAll} → {@code m_PointerIntersection}）。
     *
     * <p>银幕在世界 {@code z = -dist} 平面上，半宽 {@code halfW}、半高 {@code halfH}。
     *
     * @return true = 命中，命中的**归一化面板坐标**写入 outUV（0..1，超出即未命中）
     */
    static boolean raycastScreen(float[] origin, float[] dir,
                                 float halfW, float halfH, float dist,
                                 float[] outUV) {
        if (Math.abs(dir[2]) < 1e-6f) {
            return false;
        }
        float t = (-dist - origin[2]) / dir[2];
        if (t <= 0f || t > MAX_LEN * 4f) {
            return false;
        }
        float hx = origin[0] + t * dir[0];
        float hy = origin[1] + t * dir[1];
        if (Math.abs(hx) > halfW || Math.abs(hy) > halfH) {
            return false;
        }
        outUV[0] = (hx + halfW) / (2 * halfW);   // 0..1
        outUV[1] = (hy + halfH) / (2 * halfH);
        return true;
    }

    /** 取命中点世界坐标（供画光标用）。返回 false = 平行于银幕。 */
    static boolean hitPoint(float[] origin, float[] dir, float dist, float[] out3) {
        if (Math.abs(dir[2]) < 1e-6f) {
            return false;
        }
        float t = (-dist - origin[2]) / dir[2];
        out3[0] = origin[0] + t * dir[0];
        out3[1] = origin[1] + t * dir[1];
        out3[2] = origin[2] + t * dir[2];
        return true;
    }

    /** 画一条世界空间的线段（射线）。 */
    void drawRay(float[] projM, float[] viewM, float[] origin, float[] end,
                 float r, float g, float b, float a) {
        if (mProg == 0) {
            return;
        }
        mBuf.position(0);
        mBuf.put(origin[0]).put(origin[1]).put(origin[2]);
        mBuf.put(end[0]).put(end[1]).put(end[2]);
        mBuf.position(0);
        emit(projM, viewM, mBuf, 2, GLES20.GL_LINES, r, g, b, a);
    }

    /** 画端点光标（对应华为 {@code ShowCircle} / ReticleController）。 */
    void drawCursor(float[] projM, float[] viewM, float[] at,
                    float scale, float r, float g, float b, float a) {
        if (mProg == 0) {
            return;
        }
        // 光标朝向银幕平面（法向 z），故直接用单位圆铺在 z=0 再平移到 at
        mCursorBuf.position(0);
        float[] p = new float[(CURSOR_SEG + 2) * 3];
        for (int i = 0; i < CURSOR_SEG + 2; i++) {
            p[i * 3] = at[0] + mCursorBuf.get(i * 3) * scale;
            p[i * 3 + 1] = at[1] + mCursorBuf.get(i * 3 + 1) * scale;
            p[i * 3 + 2] = at[2];
        }
        FloatBuffer fb = ByteBuffer.allocateDirect(p.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(p).position(0);
        emit(projM, viewM, fb, CURSOR_SEG + 2, GLES20.GL_TRIANGLE_FAN, r, g, b, a);
    }

    private void emit(float[] projM, float[] viewM, FloatBuffer fb, int n, int mode,
                      float r, float g, float b, float a) {
        float[] mvp = new float[16];
        Matrix.multiplyMM(mvp, 0, projM, 0, viewM, 0);
        GLES20.glUseProgram(mProg);
        GLES20.glUniformMatrix4fv(mUMVP, 1, false, mvp, 0);
        GLES20.glUniform4f(mUColor, r, g, b, a);
        GLES20.glEnableVertexAttribArray(mAPos);
        GLES20.glVertexAttribPointer(mAPos, 3, GLES20.GL_FLOAT, false, 0, fb);
        GLES20.glDrawArrays(mode, 0, n);
        GLES20.glDisableVertexAttribArray(mAPos);
        mDrawn++;
    }

    /** 当前绘制次数（诊断用，证明"真的画了"）。 */
    int drawn() {
        return mDrawn;
    }
}
