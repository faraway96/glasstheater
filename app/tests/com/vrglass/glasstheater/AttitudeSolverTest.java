package com.vrglass.glasstheater;

/**
 * VER-01 单元测试:AttitudeSolver(docs/02 Mahony 互补滤波;纯 JVM,无 android 依赖)。
 * 覆盖:恒等位姿 / 重力对正 / 陀螺积分 / 回正=identity(DES-01 3s 自动回正原语) /
 *      非法输入防御(NaN、dt 越界)。
 */
public class AttitudeSolverTest {
    private static final float D2R = (float) (Math.PI / 180.0);

    public static void main(String[] a) {
        AttitudeSolver s = new AttitudeSolver();

        // 1. 新建=恒等位姿 {x,y,z,w}
        float[] q = new float[4];
        s.getPose(q);
        T.closeVec("新建位姿=identity", q, new float[]{0, 0, 0, 1}, 1e-4f);
        T.ok("MIRROR 默认 0", AttitudeSolver.MIRROR == 0);

        // 2. 重力对正:静止,50 步收敛 → pitch/roll≈0。
        //    注: solver 自身按 Madgwick 系取 level=(0,0,1)(initFromAccelMag roll=atan2(ay,az));
        //    硬件 y=上(+1g) 与它的差由渲染端固定 A=Rx(-90°) 折算, 不属本类契约。
        for (int i = 0; i < 50; i++) s.update(0, 0, 0, 0, 0, 1, 0, 0, 0, 0.01f);
        float[] e = new float[3];
        s.getEulerDeg(e);
        T.close("静止水平 pitch≈0", e[1], 0, 2.0);
        T.close("静止水平 roll≈0", e[2], 0, 2.0);
        T.ok("欧拉角有限值", fin(e[0]) && fin(e[1]) && fin(e[2]));
        s.getPose(q);
        T.close("位姿归一化", T.norm(q), 1f, 1e-4f);

        // 3. 陀螺积分:绕 y(+10°/s, 1s) → yaw 变化 5~15°(符号不锚定), pitch/roll 不被带偏
        float yawBefore = e[0];
        for (int i = 0; i < 100; i++) s.update(0, 10f * D2R, 0, 0, 0, 1, 0, 0, 0, 0.01f);
        s.getEulerDeg(e);
        T.ok("陀螺积分 |Δyaw|∈[5°,15°] 实际Δ=" + (e[0] - yawBefore),
                Math.abs(e[0] - yawBefore) >= 5f && Math.abs(e[0] - yawBefore) <= 15f);
        T.close("积分期 pitch 仍≈0", e[1], 0, 3.0);

        // 4. 回正=identity(DES-01「视线=正前」原语)
        s.recenter();
        s.getPose(q);
        T.closeVec("回正后位姿=identity", q, new float[]{0, 0, 0, 1}, 1e-3f);

        // 5. 防御:NaN 输入被忽略,位姿不破坏
        s.update(Float.NaN, 0, 0, 0, 0, 1, 0, 0, 0, 0.01f);
        s.update(0, 0, 0, Float.NaN, 1, 0, 0, 0, 0, 0.01f);
        s.getPose(q);
        T.close("NaN 输入后位姿仍归一", T.norm(q), 1f, 1e-4f);
        // dt 越界(>0.1s)被忽略
        float[] qBefore = q.clone();
        s.update(0, 10f * D2R, 0, 0, 0, 1, 0, 0, 0, 0.2f);
        s.getPose(q);
        T.closeVec("dt>0.1 被忽略", q, qBefore, 1e-5f);

        System.exit(T.summary("AttitudeSolverTest"));
    }

    private static boolean fin(float v) { return !Float.isNaN(v) && !Float.isInfinite(v); }
}
