package com.vrglass.glasstheater;

/**
 * DEV-AXIS 四态屏幕旋转换轴黄金用例(EXP-07 §3-3 阿西西 getScreenRotation 同职能落地):
 * PhoneGazeSource.step(q, t, rotIdx) 纯核——qGL = C ⊗ qRV ⊗ B(g), B(g)=R_z(−90°·g)。
 *
 * 场景构造沿用 GyroGripFrameTest(ENU 世界, q_base=Rx(90°) 屏背=北/顶=天/右=东);
 * 「内容轴」手势表(实机设备轴, 由 û×ẑ / m̂×l̂ 推导, 报告 §换轴映射表):
 *   g0 竖屏:        上仰=+X,  左偏=+Y
 *   g1 横屏(顶左):   上仰=−Y,  左偏=+X
 *   g2 反向竖屏:     上仰=−X,  左偏=−Y
 *   g3 反向横屏(顶右): 上仰=+Y,  左偏=−X
 * 不变式: 换轴后四态对「内容上/下/左/右」手势的欧拉响应逐位一致(g0 语义),
 * 偏轴 ≤0.5°(TOL);另钉 B 表轴向映射与中途切 g 的内容轴锁定。
 */
public class GyroAxisRotTest {
    private static final float TOL = 0.5f;   // 度

    public static void main(String[] a) {
        swapTableAxes();
        fourStatesFourDirections();
        midStreamRotationContentLock();
        rot0EqualsLegacy();
        System.exit(T.summary("GyroAxisRotTest"));
    }

    private static float[] qAxis(float x, float y, float z, float deg) {
        double h = Math.toRadians(deg) / 2.0;
        float s = (float) Math.sin(h);
        float n = (float) Math.sqrt(x * x + y * y + z * z);
        return new float[]{x / n * s, y / n * s, z / n * s, (float) Math.cos(h)};
    }

    private static float[] qBase() { return qAxis(1, 0, 0, 90); }   // 屏背=北/顶=天/右=东

    private static float[] qMul(float[] p, float[] q) {
        float[] r = new float[4];
        PhoneGazeSource.quatMul(p, q, r);
        return r;
    }

    /** q 旋转向量 v3(自主实现, T 断言零依赖): v' = q⊗v⊗conj(q) */
    private static float[] rotVec(float[] q, float[] v) {
        float[] qv = {v[0], v[1], v[2], 0f};
        float[] t = qMul(q, qv);
        float[] qc = {-q[0], -q[1], -q[2], q[3]};
        float[] r = qMul(t, qc);
        return new float[]{r[0], r[1], r[2]};
    }

    /** 各 g 的「内容上/左」实机轴表(推导见类注释;B·X_v=上仰轴, B·Y_v=左偏轴) */
    private static final float[][] AXIS_UP = {
            {1, 0, 0}, {0, -1, 0}, {-1, 0, 0}, {0, 1, 0}};
    private static final float[][] AXIS_LEFT = {
            {0, 1, 0}, {1, 0, 0}, {0, -1, 0}, {-1, 0, 0}};

    /** A1 换轴表轴向映射钉子: B(g)·X_v=内容上仰轴, B(g)·Y_v=内容左偏轴(四态逐一) */
    private static void swapTableAxes() {
        for (int g = 0; g < 4; g++) {
            float[] b = PhoneGazeSource.rotSwapQuat(g);
            T.closeVec("A1 g=" + g + " B·X_v=上仰轴", rotVec(b, new float[]{1, 0, 0}),
                    AXIS_UP[g], 1e-5f);
            T.closeVec("A1 g=" + g + " B·Y_v=左偏轴", rotVec(b, new float[]{0, 1, 0}),
                    AXIS_LEFT[g], 1e-5f);
        }
    }

    /** 单步进并取欧拉(step 一次, 从 getQ 读 q_rel) */
    private static float[] drive1(PhoneGazeSource src, float[] q, long tMs, int g) {
        src.step(q, tMs, g);
        float[] qRel = new float[4];
        src.getQ(qRel);
        float[] fwd = new float[3], eul = new float[2];
        PointerProjector.fwdOfQuat(qRel, fwd);
        PointerProjector.eulerOfDir(fwd, eul);
        return eul;
    }

    /** 两拍回正+手势 → 欧拉(回正帧 g 系下捕获参考) */
    private static float[] drive(PhoneGazeSource src, float[] q0, float[] q1, int g) {
        src.step(q0, 0, g);
        return drive1(src, q1, 50, g);
    }

    /** A2 四态×四方向纯度(核心不变式): 每态在各自内容轴手势下, 响应恒为 g0 语义
     *  (上=(0,+10) 下=(0,−10) 左=(−10,0) 右=(+10,0)), 偏差 ≤TOL——内容轴锁定。 */
    private static void fourStatesFourDirections() {
        String[] gName = {"竖屏", "横屏顶左", "反向竖屏", "反向横屏顶右"};
        String[] dName = {"上", "下", "左", "右"};
        float[][] want = {{0, 10}, {0, -10}, {-10, 0}, {10, 0}};   // {yaw, pitch}
        for (int g = 0; g < 4; g++) {
            for (int d = 0; d < 4; d++) {
                float[] axis;
                if (d == 0) axis = AXIS_UP[g];
                else if (d == 1) axis = negate(AXIS_UP[g]);
                else if (d == 2) axis = AXIS_LEFT[g];
                else axis = negate(AXIS_LEFT[g]);
                float[] q0 = qBase();
                float[] q1 = qMul(q0, qAxis(axis[0], axis[1], axis[2], 10));
                float[] e = drive(new PhoneGazeSource(), q0, q1, g);
                T.close("A2 g=" + g + "(" + gName[g] + ") 「" + dName[d] + "」10° → yaw",
                        e[0], want[d][0], TOL);
                T.close("A2 g=" + g + "(" + gName[g] + ") 「" + dName[d] + "」10° → pitch",
                        e[1], want[d][1], TOL);
            }
        }
    }

    private static float[] negate(float[] v) { return new float[]{-v[0], -v[1], -v[2]}; }

    /** A3 中途切 g(不回正): 基点跳变属预期(旧参考编码旧握姿;实机由 onDisplayChanged
     *  自动重捕兜住)。此处钉真实不变式——内容上仰手势的**相对旋转** conj(qRelB)⊗qRelA
     *  = B⁻¹δB 恒为虚拟纯上(fwd=(0,sin10°,−cos10°) → 欧拉(0,+10)), 与回正时刻无关。 */
    private static void midStreamRotationContentLock() {
        PhoneGazeSource src = new PhoneGazeSource();
        src.step(qBase(), 0, 0);                       // g0 回正
        src.step(qBase(), 50, 1);                      // 切 g1, 同姿态 → 基点(允许跳变)
        float[] qRelB = new float[4];
        src.getQ(qRelB);
        float[] au = AXIS_UP[1];
        src.step(qMul(qBase(), qAxis(au[0], au[1], au[2], 10)), 100, 1);   // g1 内容上仰
        float[] qRelA = new float[4];
        src.getQ(qRelA);
        float[] cb = {-qRelB[0], -qRelB[1], -qRelB[2], qRelB[3]};
        float[] rel = qMul(cb, qRelA);                 // 相对旋转 = B⁻¹δB
        float[] fwd = new float[3], eul = new float[2];
        PointerProjector.fwdOfQuat(rel, fwd);
        PointerProjector.eulerOfDir(fwd, eul);
        T.close("A3 切 g 不回正 内容上仰相对旋转 yaw≈0", eul[0], 0f, TOL);
        T.close("A3 切 g 不回正 内容上仰相对旋转 pitch=+10", eul[1], 10f, TOL);
    }

    /** A4 rot0 与旧链逐位等价: step(q,t,0) ≡ step(q,t)(B=恒等零开销路径回归钉) */
    private static void rot0EqualsLegacy() {
        float[] q0 = qBase();
        float[] q1 = qMul(q0, qAxis(1, 0, 0, 10));
        PhoneGazeSource a = new PhoneGazeSource();
        a.step(q0, 0);
        a.step(q1, 50);
        PhoneGazeSource b = new PhoneGazeSource();
        b.step(q0, 0, 0);
        b.step(q1, 50, 0);
        float[] qa = new float[4], qb = new float[4];
        a.getQ(qa);
        b.getQ(qb);
        T.closeVec("A4 rot0 二签名逐位一致", qb, qa, 1e-7f);
    }
}
