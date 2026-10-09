package com.vrglass.glasstheater;

/**
 * DEV-POINT 四方向定向黄金用例(用户实测「四方向整体旋转+45°」回归钉):
 * PhoneGazeSource.step 纯核(时钟注入直驱, 零 android 依赖)——持机回正系全姿态相对
 * q_rel = conj(q0) ⊗ (C ⊗ q_RV)。
 *
 * 场景构造(ENU 世界, 旋转矢量系): q_base=Rx(90°)(屏背=北/顶=天/右=东);
 * 横滚握法 q0=q_base⊗Rz_dev(roll);手势=回正姿态右乘本机轴旋转(⊗Rx_dev=上仰/⊗Ry_dev=偏航)。
 *
 * 旧方向差路径对照值(python 数值推导, deltaQuat 已随本修复删除):
 *   横滚45 上仰10° → OLD(yaw −7.11, pitch +7.05) = 偏轴 45.3°(=用户症状「向上→变右上」);
 *   航向45 上仰10° → OLD(−0.44, +7.05) —— 航向偏移仅二阶漂移,横滚才是主因(PM 假设修正)。
 * 新全姿态路径: 任意握法四方向皆纯;机器口径偏差 ≤0.5°(TOL), 用户口径 ≤5°(报告 §10)。
 */
public class GyroGripFrameTest {
    private static final float TOL = 0.5f;   // 定向断言容差(度)
    private static final float[] FWD = {0, 0, -1};

    public static void main(String[] a) {
        recenterIdentity();
        canonicalNoRoll();
        roll45UpIsPureUp();        // THE 回归钉
        roll45PanIsPureYaw();
        rollAboutPointingStable();
        elevationRecenter();
        heading45Grip();
        fourDirectionSweep();
        recenterRecaptures();
        System.exit(T.summary("GyroGripFrameTest"));
    }

    private static float[] qAxis(float x, float y, float z, float deg) {
        double h = Math.toRadians(deg) / 2.0;
        float s = (float) Math.sin(h);
        float n = (float) Math.sqrt(x * x + y * y + z * z);
        return new float[]{x / n * s, y / n * s, z / n * s, (float) Math.cos(h)};
    }

    private static float[] qBase() { return qAxis(1, 0, 0, 90); }          // 屏背=北
    private static float[] gripRoll(float rollDeg) {                       // 横滚握法
        float[] q = new float[4];
        PhoneGazeSource.quatMul(qBase(), qAxis(0, 0, 1, rollDeg), q);
        return q;
    }
    private static float[] gesture(float[] q0, float ax, float ay, float az, float deg) {
        float[] q = new float[4];
        PhoneGazeSource.quatMul(q0, qAxis(ax, ay, az, deg), q);            // 本机轴手势
        return q;
    }

    /** step 两拍后取欧拉(yaw/pitch) */
    private static float[] drive(PhoneGazeSource src, float[] q0, float[] q1) {
        src.step(q0, 0);
        src.step(q1, 50);                                                  // 过 16ms 节流
        float[] qRel = new float[4];
        src.getQ(qRel);
        float[] fwd = new float[3], eul = new float[2];
        PointerProjector.fwdOfQuat(qRel, fwd);
        PointerProjector.eulerOfDir(fwd, eul);
        return new float[]{eul[0], eul[1]};
    }

    /** 响应方向相对期望方向的偏轴角(度): acos(dot) */
    private static float devDeg(float[] qRel, float[] qGestureExpected) {
        float[] fa = new float[3], fe = new float[3];
        PointerProjector.fwdOfQuat(qRel, fa);
        PointerProjector.fwdOfQuat(qGestureExpected, fe);
        float dot = fa[0] * fe[0] + fa[1] * fe[1] + fa[2] * fe[2];
        dot = Math.max(-1f, Math.min(1f, dot));
        return (float) Math.toDegrees(Math.acos(dot));
    }

    /** G1 回正恒等: 首帧只记参考, q_rel=identity(回正即中心, 与旧 mRefInit 同契约) */
    private static void recenterIdentity() {
        PhoneGazeSource src = new PhoneGazeSource();
        src.step(qBase(), 0);
        float[] q = new float[4];
        src.getQ(q);
        T.closeVec("G1 回正 identity", q, new float[]{0, 0, 0, 1}, 1e-6f);
    }

    /** G2 规范握法(无横滚)回归守卫: 上仰→纯 pitch+, 偏航→纯 yaw−(与旧链在 identity 参考下同值) */
    private static void canonicalNoRoll() {
        float[] e = drive(new PhoneGazeSource(), qBase(), gesture(qBase(), 1, 0, 0, 10));
        T.close("G2 规范握法 上仰10 → yaw≈0", e[0], 0f, TOL);
        T.close("G2 规范握法 上仰10 → pitch=+10", e[1], 10f, TOL);
        float[] p = drive(new PhoneGazeSource(), qBase(), gesture(qBase(), 0, 1, 0, 10));
        T.close("G2 规范握法 左偏10 → yaw=−10", p[0], -10f, TOL);
        T.close("G2 规范握法 左偏10 → pitch≈0", p[1], 0f, TOL);
    }

    /** G3 回归钉(用户症状): 横滚45 握法上仰10° 必须纯上。旧方向差路径=(−7.11,+7.05) 偏轴45.3° */
    private static void roll45UpIsPureUp() {
        float[] q0 = gripRoll(45);
        float[] e = drive(new PhoneGazeSource(), q0, gesture(q0, 1, 0, 0, 10));
        T.close("G3 横滚45 上仰10 → yaw≈0(无 x 漂移)", e[0], 0f, TOL);
        T.close("G3 横滚45 上仰10 → pitch=+10", e[1], 10f, TOL);
    }

    /** G4 横滚45 握法偏航必须纯 yaw。旧路径=(−7.11,−7.05) 对角 */
    private static void roll45PanIsPureYaw() {
        float[] q0 = gripRoll(45);
        float[] e = drive(new PhoneGazeSource(), q0, gesture(q0, 0, 1, 0, 10));
        T.close("G4 横滚45 左偏10 → yaw=−10", e[0], -10f, TOL);
        T.close("G4 横滚45 左偏10 → pitch≈0", e[1], 0f, TOL);
    }

    /** G5 绕指向轴横滚不动光标(前向不变;与旧链一致, 钉住不回退) */
    private static void rollAboutPointingStable() {
        float[] q0 = gripRoll(45);
        float[] e = drive(new PhoneGazeSource(), q0, gesture(q0, 0, 0, 1, 15));
        T.close("G5 指向轴横滚 → yaw 不动", e[0], 0f, 0.2f);
        T.close("G5 指向轴横滚 → pitch 不动", e[1], 0f, 0.2f);
    }

    /** G6 回正刻带俯仰(指向屏在头上方): 再上仰仍纯 pitch(旧链无横滚时也纯, 覆盖保平) */
    private static void elevationRecenter() {
        float[] q0 = gesture(qBase(), 1, 0, 0, 30);
        float[] e = drive(new PhoneGazeSource(), q0, gesture(q0, 1, 0, 0, 10));
        T.close("G6 仰角30回正 再仰10 → yaw≈0", e[0], 0f, TOL);
        T.close("G6 仰角30回正 再仰10 → pitch=+10", e[1], 10f, TOL);
    }

    /** G7 航向45 握法(PM 假设场景): 新路径纯(旧路径上仰仅 −0.44° 二阶漂——航向非主因的实证) */
    private static void heading45Grip() {
        float[] q0 = new float[4];
        PhoneGazeSource.quatMul(qAxis(0, 0, 1, -45), qBase(), q0);
        float[] e = drive(new PhoneGazeSource(), q0, gesture(q0, 1, 0, 0, 10));
        T.close("G7 航向45 上仰10 → yaw≈0", e[0], 0f, TOL);
        T.close("G7 航向45 上仰10 → pitch=+10", e[1], 10f, TOL);
    }

    /** G8 四方向定向断言(用户口径 ≤5° 的机器口径 0.5°): 横滚45 握法 上/下/左/右 各 10°,
     *  响应方向相对期望方向偏轴角 ≤TOL——比黄金数值更贴近用户感知。 */
    private static void fourDirectionSweep() {
        float[][] gestures = {
                {1, 0, 0, 10}, {1, 0, 0, -10},      // 上 / 下
                {0, 1, 0, 10}, {0, 1, 0, -10},      // 左 / 右
        };
        String[] names = {"上", "下", "左", "右"};
        float[] q0 = gripRoll(45);
        for (int i = 0; i < gestures.length; i++) {
            float[] q1 = gesture(q0, gestures[i][0], gestures[i][1], gestures[i][2], gestures[i][3]);
            PhoneGazeSource src = new PhoneGazeSource();
            src.step(q0, 0);
            src.step(q1, 50);
            float[] qRel = new float[4];
            src.getQ(qRel);
            float[] qExp = new float[4];
            PhoneGazeSource.quatMul(new float[]{0, 0, 0, 1},
                    qAxis(gestures[i][0], gestures[i][1], gestures[i][2], gestures[i][3]), qExp);
            T.ok("G8 四方向「" + names[i] + "」10° 偏轴 ≤" + TOL + "°",
                    devDeg(qRel, qExp) <= TOL);
        }
    }

    /** G9 回正重捕: 手势后 recenter, 下一帧重新记参考回 identity(双指/面板回正链契约) */
    private static void recenterRecaptures() {
        PhoneGazeSource src = new PhoneGazeSource();
        float[] q0 = gripRoll(45);
        src.step(q0, 0);
        src.step(gesture(q0, 1, 0, 0, 20), 50);
        src.recenter();
        src.step(gesture(q0, 1, 0, 0, 20), 120);   // 同姿态=新参考
        float[] q = new float[4];
        src.getQ(q);
        T.closeVec("G9 回正重捕 identity", q, new float[]{0, 0, 0, 1}, 1e-6f);
    }
}
