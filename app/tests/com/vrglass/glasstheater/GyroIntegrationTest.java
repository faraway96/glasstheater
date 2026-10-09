package com.vrglass.glasstheater;

/**
 * DEV-CMDPAD(B) 单元测试:陀螺积分→空间坐标(用户原话:「输入陀螺仪的数据…空间坐标。
 * 验证算法正确性」)。对象=AttitudeSolver(docs/02 Mahony 互补滤波)+ImuReader 的
 * DEV-KNOB 头动外推(applyGyroExtrapolation,DEV-CMDPAD 放宽包私有直调)。
 *
 * 黄金值(ScratchProbe 实测本实现后钉死,非拍脑袋):
 *   z 轴 90°/s×1s(重力 (0,0,1) 与转轴同轴=物理一致) → roll 欧拉 89.94°,quat≈{0,0,.7071,.7071}
 *   y 轴 90°/s×1s(加速度计修正对抗横向旋转,稳态平衡)  → Δyaw −73.28°;0.5s → −40.10°(单调)
 *   x 轴 90°/s 至 45°(重力随转角旋转 (0,sinθ,cosθ))   → pitch 45.20°
 *   外推: identity+(0,ω,0) 4/8/16ms → yaw −0.36/−0.72/−1.44°(线性),与 solver 单步一致
 * 容差: 收敛类 ±5°(任务书);外推线性 ±0.05°;四元数分量 1e-3~1e-4。
 */
public class GyroIntegrationTest {
    private static final float D2R = (float) (Math.PI / 180.0);

    public static void main(String[] a) {
        zAxisConvergence();
        yAxisDirectionAndMonotonic();
        pitchWithRotatedGravity();
        recenterSemantics();
        extrapolationGuards();
        extrapolationDirectionAndLinearity();
        extrapolationRightMultiplyContract();
        System.exit(T.summary("GyroIntegrationTest"));
    }

    private static AttitudeSolver leveled() {
        AttitudeSolver s = new AttitudeSolver();
        for (int i = 0; i < 50; i++) s.update(0, 0, 0, 0, 0, 1, 0, 0, 0, 0.01f);   // 静止水平收敛
        return s;
    }

    private static float[] euler(AttitudeSolver s) {
        float[] e = new float[3];
        s.getEulerDeg(e);
        return e;
    }

    /** I1 黄金收敛:z 轴(转轴与重力同轴,纯积分无对抗)90°/s×1s → roll≈90°±5,其余≈0 */
    private static void zAxisConvergence() {
        AttitudeSolver s = leveled();
        for (int i = 0; i < 100; i++) s.update(0, 0, 90f * D2R, 0, 0, 1, 0, 0, 0, 0.01f);
        float[] e = euler(s);
        T.close("I1 z90°×1s → roll=89.94(±5)", e[2], 89.94f, 5.0);
        T.ok("I1 yaw 不被带偏(|y|≤5) 实际=" + e[0], Math.abs(e[0]) <= 5f);
        T.ok("I1 pitch 不被带偏(|p|≤5) 实际=" + e[1], Math.abs(e[1]) <= 5f);
        float[] q = new float[4];
        s.getPose(q);
        T.close("I1 四元数空间坐标: z 分量=0.7071", q[2], 0.7071f, 1e-3f);
        T.close("I1 四元数空间坐标: w 分量=0.7071", q[3], 0.7071f, 1e-3f);
        T.close("I1 归一化", T.norm(q), 1f, 1e-4f);
        T.closeVec("I1 半程单调: 0.5s → roll≈45(±5)", new float[]{eulerHalfZ(), 0, 0},
                new float[]{45f, 0, 0}, 5f);
    }

    /** I1 辅助: z 轴 0.5s 的 roll(独立 solver,防状态串扰) */
    private static float eulerHalfZ() {
        AttitudeSolver s = leveled();
        for (int i = 0; i < 50; i++) s.update(0, 0, 90f * D2R, 0, 0, 1, 0, 0, 0, 0.01f);
        return euler(s)[2];
    }

    /** I2 y 轴方向性与单调: +ω → Δyaw 负(实测约定);−ω 反号;脉冲越长幅度越大(非线性阻尼下仍单调) */
    private static void yAxisDirectionAndMonotonic() {
        AttitudeSolver sp = leveled();
        float before = euler(sp)[0];
        for (int i = 0; i < 100; i++) sp.update(0, 90f * D2R, 0, 0, 0, 1, 0, 0, 0, 0.01f);
        float dPlus = euler(sp)[0] - before;
        T.ok("I2 y+90°/s×1s → Δyaw=−73.28±7(方向锚定) 实际=" + dPlus,
                Math.abs(dPlus + 73.28f) <= 7f);
        AttitudeSolver sn = leveled();
        before = euler(sn)[0];
        for (int i = 0; i < 100; i++) sn.update(0, -90f * D2R, 0, 0, 0, 1, 0, 0, 0, 0.01f);
        float dMinus = euler(sn)[0] - before;
        T.ok("I2 反向输入 → 反号输出", dPlus * dMinus < 0);
        T.ok("I2 对称性 |Δ+|≈|Δ−|", Math.abs(Math.abs(dPlus) - Math.abs(dMinus)) <= 1f);
        AttitudeSolver sh = leveled();
        before = euler(sh)[0];
        for (int i = 0; i < 50; i++) sh.update(0, 90f * D2R, 0, 0, 0, 1, 0, 0, 0, 0.01f);
        float dHalf = euler(sh)[0] - before;
        T.ok("I2 单调: 0.5s(|Δ|=40.10) < 1s(|Δ|=73.28)", Math.abs(dHalf) < Math.abs(dPlus) - 10f);
    }

    /** I3 pitch 收敛: x 轴 90°/s 至 45°,重力随转角旋转 (0,sinθ,cosθ)(物理一致) → pitch=45±5 */
    private static void pitchWithRotatedGravity() {
        AttitudeSolver s = leveled();
        float th = 0;
        for (int i = 0; i < 50; i++) {
            th += 90f * D2R * 0.01f;
            s.update(90f * D2R, 0, 0, 0, (float) Math.sin(th), (float) Math.cos(th), 0, 0, 0, 0.01f);
        }
        float[] e = euler(s);
        T.close("I3 转至 45° → pitch=45.20(±5)", e[1], 45.20f, 5.0);
        T.ok("I3 yaw 不漂(|y|≤5) 实际=" + e[0], Math.abs(e[0]) <= 5f);
        T.ok("I3 roll 不漂(|r|≤5) 实际=" + e[2], Math.abs(e[2]) <= 5f);
    }

    /** I4 回正语义: 任意姿态回正 → 位姿=identity;此后姿态从新参考起算 */
    private static void recenterSemantics() {
        AttitudeSolver s = leveled();
        for (int i = 0; i < 100; i++) s.update(0, 90f * D2R, 0, 0, 0, 1, 0, 0, 0, 0.01f);
        s.recenter();
        float[] q = new float[4];
        s.getPose(q);
        T.closeVec("I4 回正后位姿=identity", q, new float[]{0, 0, 0, 1}, 1e-3f);
        float before = euler(s)[0];
        for (int i = 0; i < 50; i++) s.update(0, 90f * D2R, 0, 0, 0, 1, 0, 0, 0, 0.01f);
        float d = euler(s)[0] - before;
        T.ok("I4 回正后续转从新参考起算(Δ≠0 同号) 实际=" + d, d < -10f);
        s.reset();
        s.getPose(q);
        T.closeVec("I4 reset 归位 identity", q, new float[]{0, 0, 0, 1}, 1e-4f);
    }

    /** I5 外推防御: 静止保护/NaN/全零 → false 且 q 不变;dt=0 → true 但零位移 */
    private static void extrapolationGuards() {
        float[] q = {0, 0, 0, 1};
        T.ok("I5 静止(0.001<阈值0.02) → 不外推",
                !ImuReader.applyGyroExtrapolation(q, 0, 0.001f, 0, 0.008f));
        T.closeVec("I5 静止 q 不变", q, new float[]{0, 0, 0, 1}, 0f);
        T.ok("I5 NaN 角速度 → 不外推不崩",
                !ImuReader.applyGyroExtrapolation(q, Float.NaN, 0, 0, 0.008f));
        T.ok("I5 全零角速度 → 不外推",
                !ImuReader.applyGyroExtrapolation(q, 0, 0, 0, 0.008f));
        float w = 90f * D2R;
        T.ok("I5 dt=0 → 执行(true)但零位移",
                ImuReader.applyGyroExtrapolation(q, 0, w, 0, 0f));
        T.closeVec("I5 dt=0 q 不变", q, new float[]{0, 0, 0, 1}, 1e-6f);
    }

    /** I6 外推方向/线性: identity+(0,90°/s,0) → yaw 位移 4/8/16ms 线性且与 solver 单步同号同量 */
    private static void extrapolationDirectionAndLinearity() {
        float w = 90f * D2R;
        float[] q4 = {0, 0, 0, 1}, q8 = {0, 0, 0, 1}, q16 = {0, 0, 0, 1};
        T.ok("I6 4ms 执行", ImuReader.applyGyroExtrapolation(q4, 0, w, 0, 0.004f));
        T.ok("I6 8ms 执行", ImuReader.applyGyroExtrapolation(q8, 0, w, 0, 0.008f));
        T.ok("I6 16ms 执行", ImuReader.applyGyroExtrapolation(q16, 0, w, 0, 0.016f));
        float y4 = yawOf(q4), y8 = yawOf(q8), y16 = yawOf(q16);
        T.close("I6 8ms → yaw=−0.72°(黄金)", y8, -0.72f, 0.05f);
        T.ok("I6 线性: |16|≈2|8|≈4|4| 实际=" + y4 + "/" + y8 + "/" + y16,
                Math.abs(Math.abs(y16) - 2 * Math.abs(y8)) < 0.05f
                        && Math.abs(Math.abs(y8) - 2 * Math.abs(y4)) < 0.05f);
        T.ok("I6 单调: 4<8<16", Math.abs(y4) < Math.abs(y8) && Math.abs(y8) < Math.abs(y16));
        // 与 solver 单步一致(同约定锚证: 体轴右乘 ⟺ Mahony 积分一步)
        AttitudeSolver s = new AttitudeSolver();
        s.update(0, w, 0, 0, 0, 1, 0, 0, 0, 0.008f);
        float[] qs = new float[4];
        s.getPose(qs);
        T.closeVec("I6 外推≡solver 单步积分(8ms)", q8, qs, 1e-4f);
        // 非恒等位姿同轴推进: z 转 90° 后 +wz → 角度继续增长(90°→90.72°)
        float[] qz = {0, 0, 0.70710678f, 0.70710678f};
        float zBefore = axisAngleZ(qz);
        ImuReader.applyGyroExtrapolation(qz, 0, 0, w, 0.008f);
        T.close("I6 同轴推进 90°→90.72°", axisAngleZ(qz) - zBefore, 0.72f, 0.05f);
        T.close("I6 推进后仍归一", T.norm(qz), 1f, 1e-4f);
    }

    /** I7 右乘契约: 结果 ≡ q ⊗ Δq(体轴系右乘,类注释推导 Q̇=½Q⊗ω_body)——非平行轴下
     *  与左乘可区分,钉死「右乘」不被回归成世界系左乘 */
    private static void extrapolationRightMultiplyContract() {
        float[] q = {0, 0, 0.70710678f, 0.70710678f};   // 绕 z 90°
        float[] qIn = q.clone();
        float w = 90f * D2R, dt = 0.008f;
        T.ok("I7 执行外推", ImuReader.applyGyroExtrapolation(q, w, 0, 0, dt));
        // 参考实现: Δq=(ω̂·sin(|ω|dt/2), cos(|ω|dt/2)),右乘哈密顿积(与 VrGlRenderer.quatMul 同式)
        float h = 0.5f * w * dt;
        float ix = (float) Math.sin(h), iw = (float) Math.cos(h);
        float x = qIn[0], y = qIn[1], z = qIn[2], wq = qIn[3];
        float[] ref = {
                wq * ix + x * iw,
                wq * 0f - x * 0f + y * iw + z * ix,
                wq * 0f + x * 0f - y * ix + z * iw,
                wq * iw - x * ix - y * 0f - z * 0f};
        T.closeVec("I7 结果≡q⊗Δq(右乘)", q, ref, 1e-4f);
        T.close("I7 归一化", T.norm(q), 1f, 1e-5f);
    }

    /* ---- 测试内数学(qRotVec/yaw 与 AttitudeSolver.getEulerDeg 同式;仅测试用) ---- */

    private static float yawOf(float[] q) {
        float x = q[0], y = q[1], z = q[2], w = q[3];
        float fwx = -2f * (x * z + w * y);
        float fwz = -(1f - 2f * (x * x + y * y));
        return (float) Math.toDegrees(Math.atan2(fwx, -fwz));
    }

    private static float axisAngleZ(float[] q) {
        return (float) Math.toDegrees(2f * Math.atan2(q[2], q[3]));
    }
}
