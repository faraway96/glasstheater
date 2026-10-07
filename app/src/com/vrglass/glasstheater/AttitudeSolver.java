package com.vrglass.glasstheater;

/**
 * V2 姿态解算(docs/02 落地路径第 3 步):Mahony 互补滤波(重力校 pitch/roll 漂移,mag 校 yaw)→ 四元数。
 * 输入单位:gyro rad/s,accel g(仅用方向),mag µT(同上)。
 *
 * 约定推导(重要,改代码前先读):
 *   Mahony 原版代码以被动约定书写;换成标准哈密顿(主动)约定后,
 *   其内部 q 满足 v_body = R(q)^T · ẑ(ẑ=世界上方)⟹ q = head-in-world(P)。
 *   世界系 ẑ=重力反方向(上),右手系。
 * 输出显示位姿 Q = conj(P0) ⊗ P,P0=回正时刻的 P → 回正瞬间 Q=identity(巨幕正对前方)。
 * 渲染端再用固定 A=Rx(-90°) 把"世界上方=+ẑ"折到 GL 的 +Y(glass world)。
 *
 * IMU 轴向已实测锁定(2026-10-06 陀螺/加速度交叉验证):x=右,y=上(静止 +1g),z=后(沿视线),右手系。
 * 此系下渲染端共轭形式 G = A⊗Q⊗conj(A)(A=Rx(-90°))即正确,无需镜像;
 * MIRROR 保留为应急开关(默认 0)。
 */
public class AttitudeSolver {
    private static final float TWO_KP = 1.0f;   // 互补比例增益(原版 Kp=0.5)
    private static final float TWO_KI = 0.002f; // 积分=陀螺零偏估计器:静/动自学习,治 yaw 漂移
    private static final float IB_MAX = 0.02f;  // 零偏估计钳位(rad/s),防振动 windup
    private static final float MAG_GAIN = 0.0f; // ⚠️2026-10-06 实测:眼镜内磁场被整机搅乱(|m| 43~61µT
                                                // 随姿态 ±15% 摆动),磁基准自身在漂 → 转头时屏幕跟着
                                                // 移动+旋转。改纯 6 轴(yaw 靠陀螺+零偏估计,回正纠漂),
                                                // 磁椭球标定留 V2.5。

    /** 0=正常;1=输入 y 轴取反(修左手系/左右镜像) */
    public static volatile int MIRROR = 0;

    private float q0 = 1, q1, q2, q3;           // P: head-in-world (w,x,y,z)
    private float iBx, iBy, iBz;
    private boolean mStarted;
    private float r0 = 1, r1, r2, r3;           // P0 回正参考

    /** IMU 线程调用:推进一步 */
    public synchronized void update(float gx, float gy, float gz,
                                    float ax, float ay, float az,
                                    float mx, float my, float mz, float dt) {
        if (!(fin(gx) && fin(gy) && fin(gz) && fin(ax) && fin(ay) && fin(az))) return;
        if (dt <= 0 || dt > 0.1f) return;
        if (MIRROR != 0) { gy = -gy; ay = -ay; my = -my; }

        boolean useMag = fin(mx) && fin(my) && fin(mz)
                && (mx * mx + my * my + mz * mz) > 1f;

        if (!mStarted) {
            if (ax * ax + ay * ay + az * az > 0.09f) {
                initFromAccelMag(ax, ay, az, useMag ? mx : 0, useMag ? my : 0, useMag ? mz : 0);
                mStarted = true;
            } else return;
        }

        float recipNorm;
        float q0q0, q0q1, q0q2, q0q3, q1q1, q1q2, q1q3, q2q2, q2q3, q3q3;
        float hx, hy, bx, bz;
        float halfvx, halfvy, halfvz, halfwx = 0, halfwy = 0, halfwz = 0;
        float halfex = 0, halfey = 0, halfez = 0;
        float qa, qb, qc;

        // 加速度门限(§14):IMU 动态换量程时 |a| 会掉到 0.2-0.7g,
        // 此时不让 accel 参与重力修正(自动退化为纯陀螺积分, 不发散)
        float an2 = ax * ax + ay * ay + az * az;
        boolean accelTrusted = an2 > 0.81f && an2 < 1.21f;   // |a| ∈ 0.9..1.1g

        if (accelTrusted) {
            recipNorm = invSqrt(ax * ax + ay * ay + az * az);
            ax *= recipNorm; ay *= recipNorm; az *= recipNorm;

            q0q0 = q0 * q0; q0q1 = q0 * q1; q0q2 = q0 * q2; q0q3 = q0 * q3;
            q1q1 = q1 * q1; q1q2 = q1 * q2; q1q3 = q1 * q3;
            q2q2 = q2 * q2; q2q3 = q2 * q3; q3q3 = q3 * q3;

            // 估计的重力方向(body 系)= R(q)^T·ẑ
            halfvx = q1q3 - q0q2;
            halfvy = q0q1 + q2q3;
            halfvz = q0q0 - 0.5f + q3q3;

            // 误差 = 实测×估计 叉积(重力部分)
            halfex = ay * halfvz - az * halfvy;
            halfey = az * halfvx - ax * halfvz;
            halfez = ax * halfvy - ay * halfvx;

            if (useMag) {
                recipNorm = invSqrt(mx * mx + my * my + mz * mz);
                mx *= recipNorm; my *= recipNorm; mz *= recipNorm;

                // 地磁参考方向(投到世界水平面)
                hx = 2f * (mx * (0.5f - q2q2 - q3q3) + my * (q1q2 - q0q3) + mz * (q1q3 + q0q2));
                hy = 2f * (mx * (q1q2 + q0q3) + my * (0.5f - q1q1 - q3q3) + mz * (q2q3 - q0q1));
                bx = (float) Math.sqrt(hx * hx + hy * hy);
                bz = 2f * (mx * (q1q3 - q0q2) + my * (q2q3 + q0q1) + mz * (0.5f - q1q1 - q2q2));

                halfwx = bx * (0.5f - q2q2 - q3q3) + bz * (q1q3 - q0q2);
                halfwy = bx * (q1q2 - q0q3) + bz * (q0q1 + q2q3);
                halfwz = bx * (q1q3 + q0q2) + bz * (0.5f - q1q1 - q2q2);

                halfex += MAG_GAIN * (my * halfwz - mz * halfwy);
                halfey += MAG_GAIN * (mz * halfwx - mx * halfwz);
                halfez += MAG_GAIN * (mx * halfwy - my * halfwx);
            }

            if (TWO_KI > 0f) {
                iBx = clampI(iBx + TWO_KI * halfex * dt);
                iBy = clampI(iBy + TWO_KI * halfey * dt);
                iBz = clampI(iBz + TWO_KI * halfez * dt);
                gx += iBx; gy += iBy; gz += iBz;
            }
            gx += TWO_KP * halfex;
            gy += TWO_KP * halfey;
            gz += TWO_KP * halfez;
        }

        // 积分四元数微分方程
        float halfDt = 0.5f * dt;
        qa = q0; qb = q1; qc = q2;
        q0 += (-qb * gx - qc * gy - q3 * gz) * halfDt;
        q1 += (qa * gx + qc * gz - q3 * gy) * halfDt;
        q2 += (qa * gy - qb * gz + q3 * gx) * halfDt;
        q3 += (qa * gz + qb * gy - qc * gx) * halfDt;

        recipNorm = invSqrt(q0 * q0 + q1 * q1 + q2 * q2 + q3 * q3);
        q0 *= recipNorm; q1 *= recipNorm; q2 *= recipNorm; q3 *= recipNorm;
    }

    public synchronized void reset() {
        q0 = 1; q1 = q2 = q3 = 0;
        iBx = iBy = iBz = 0;
        r0 = 1; r1 = r2 = r3 = 0;
        mStarted = false;
    }

    /** 回正:当前朝向定义为正前方 */
    public synchronized void recenter() {
        r0 = q0; r1 = q1; r2 = q2; r3 = q3;
    }

    /** 输出显示位姿 out={x,y,z,w}:Q = conj(P0) ⊗ P(单位四元数,回正后=identity) */
    public synchronized void getPose(float[] out) {
        // conj(r)=(r0,-r1,-r2,-r3) ⊗ q
        float nx = r0 * q1 - r1 * q0 - r2 * q3 + r3 * q2;
        float ny = r0 * q2 - r2 * q0 - r3 * q1 + r1 * q3;
        float nz = r0 * q3 - r3 * q0 - r1 * q2 + r2 * q1;
        float nw = r0 * q0 + r1 * q1 + r2 * q2 + r3 * q3;
        float n = (float) Math.sqrt(nx * nx + ny * ny + nz * nz + nw * nw);
        if (n < 1e-6f) { out[0] = 0; out[1] = 0; out[2] = 0; out[3] = 1; return; }
        out[0] = nx / n; out[1] = ny / n; out[2] = nz / n; out[3] = nw / n;
    }

    /** 欧拉角(度),调试显示用,按实测体轴系(x右/y上/z后)分解:
     * 前向 f=R(Q)·(0,0,-1) → yaw=atan2(fx,-fz),pitch=asin(fy)(抬头为正);
     * 右向 r=R(Q)·(1,0,0) → roll=atan2(ry,√(rx²+rz²))(左耳下沉为正) */
    public synchronized void getEulerDeg(float[] out3) {
        float[] q = new float[4];
        getPose(q);
        float x = q[0], y = q[1], z = q[2], w = q[3];
        float fwx = -2f * (x * z + w * y);
        float fwy = -2f * (y * z - w * x);
        float fwz = -(1f - 2f * (x * x + y * y));
        float ry = 2f * (x * y + w * z);
        out3[0] = (float) Math.toDegrees(Math.atan2(fwx, -fwz));
        out3[1] = (float) Math.toDegrees(Math.asin(
                Math.max(-1f, Math.min(1f, fwy))));
        out3[2] = (float) Math.toDegrees(Math.atan2(ry,
                Math.sqrt(Math.max(1e-6f, 1f - ry * ry))));
    }

    /** 加速度(+磁力计)三元组快速初始化,Mahony 随后秒级收敛 */
    private void initFromAccelMag(float ax, float ay, float az, float mx, float my, float mz) {
        float roll = (float) Math.atan2(ay, az);
        float pitch = (float) Math.atan2(-ax, Math.sqrt(ay * ay + az * az));
        float yaw = 0;
        if (mx != 0 || my != 0 || mz != 0) {
            float cr = (float) Math.cos(roll), sr = (float) Math.sin(roll);
            float cp = (float) Math.cos(pitch), sp = (float) Math.sin(pitch);
            float myH = my * cr - mz * sr;
            float mxH = mx * cp + my * sr * sp + mz * cr * sp;
            yaw = (float) Math.atan2(-myH, mxH);
        }
        float cr = (float) Math.cos(roll / 2), sr = (float) Math.sin(roll / 2);
        float cp = (float) Math.cos(pitch / 2), sp = (float) Math.sin(pitch / 2);
        float cy = (float) Math.cos(yaw / 2), sy = (float) Math.sin(yaw / 2);
        q0 = cr * cp * cy + sr * sp * sy;
        q1 = sr * cp * cy - cr * sp * sy;
        q2 = cr * sp * cy + sr * cp * sy;
        q3 = cr * cp * sy - sr * sp * cy;
        float n = invSqrt(q0 * q0 + q1 * q1 + q2 * q2 + q3 * q3);
        q0 *= n; q1 *= n; q2 *= n; q3 *= n;
    }

    private static float invSqrt(float x) {
        return (float) (1.0 / Math.sqrt(x));
    }

    /** 零偏估计钳位,防振动/冲击导致的 windup */
    private static float clampI(float v) {
        return v > IB_MAX ? IB_MAX : (v < -IB_MAX ? -IB_MAX : v);
    }

    private static boolean fin(float v) { return !Float.isNaN(v) && !Float.isInfinite(v); }
}
