package com.vrglass.glasstheater.desk;

/**
 * 手柄射线(docs/07 §1-§3):qRotVec 前向 → 固定锚点起点 → 面板矩形求交。
 * 手柄体轴实测锁定(x=右,y=上,z=后, 右手系) → 指向 = q·(0,0,-1)。
 * 纯函数无状态, 可先手机触屏模拟方向单测(docs/07 §5)。
 */
public final class Ray {
    /** P2 固定起点(头系, GL +Y上/-Z前;docs/07 §2, P4 换臂模型) */
    public static final float AX = 0.15f, AY = -0.30f, AZ = -0.40f;
    /** 零分配常量:起点锚点(头系) / 体前向 */
    public static final float[] ANCHOR = {AX, AY, AZ};
    public static final float[] FORWARD = {0, 0, -1};
    /** 未命中时射线保留长度(米):只画短段, 不无限激光(docs/07 §4.1) */
    public static final float MISS_LEN = 0.60f;

    /** 哈密顿主动约定 q⊗v⊗q⁻¹(q=[x,y,z,w]) */
    public static float[] qRotVec(float[] q, float[] v) {
        float[] out = new float[3];
        qRotInto(q, v, out);
        return out;
    }

    /** 同上, 写入 out(零分配, 渲染热路径用) */
    public static void qRotInto(float[] q, float[] v, float[] out) {
        float x = q[0], y = q[1], z = q[2], w = q[3];
        float tx = 2f * (y * v[2] - z * v[1]);
        float ty = 2f * (z * v[0] - x * v[2]);
        float tz = 2f * (x * v[1] - y * v[0]);
        out[0] = v[0] + w * tx + (y * tz - z * ty);
        out[1] = v[1] + w * ty + (z * tx - x * tz);
        out[2] = v[2] + w * tz + (x * ty - y * tx);
    }

    /** 射线起点(世界系):头系锚点随头转,O = R(headQ)·A */
    public static float[] origin(float[] headQ) {
        return qRotVec(headQ, new float[]{AX, AY, AZ});
    }

    /** 射线方向(世界系):D = R(handleQ)·(0,0,-1) */
    public static float[] dir(float[] handleQ) {
        return qRotVec(handleQ, new float[]{0, 0, -1});
    }

    /** 命中结果 */
    public static class Hit {
        public Panel panel;
        public float t;          // 射线参数(米)
        public float u, v;       // 面板 UV(左上原点, 与位图方向一致)
        public float px, py, pz; // 世界命中点(光标贴面画)
    }

    /** 向量工具 */
    static float[] sub(float[] a, float[] b) { return new float[]{a[0]-b[0], a[1]-b[1], a[2]-b[2]}; }
    static float dot(float[] a, float[] b) { return a[0]*b[0] + a[1]*b[1] + a[2]*b[2]; }

    private Ray() { }
}
