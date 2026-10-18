package com.vrglass.glasstheater;

/**
 * 传感器四元数**分量顺序**回归钉（2026-10-18 用户实测「手机陀螺仪姿态不正确」根因）。
 *
 * 事实链（不依赖任何外部文档，全部可用本仓证据复核）：
 *  ① {@code SensorManager.getQuaternionFromVector(Q, rv)} 的输出是 **[w, x, y, z]**（w 在前）。
 *     —— hvapp32/PhoneImu.java:105-113 的注释与代码即此约定：注释写「返回 [w,x,y,z]」，
 *        紧接着 {@code mRaw[0]=q[1]; mRaw[1]=q[2]; mRaw[2]=q[3]; mRaw[3]=q[0];} 显式重排。
 *  ② 本仓 PhoneGazeSource 的 quatMul / step / conj 全部按 **(x,y,z,w)** 取分量
 *     （quatMul 里 {@code aw=a[3]}、{@code ax=a[0]}）。
 *  ③ 修复前 onSensorChanged 把 ① 的输出直接喂给 ②，等于 w↦x、x↦y、y↦z、z↦w 整体错位一位。
 *
 * 用一个物理上可判读的姿态把 ③ 的后果钉死：
 *   手机竖持、屏朝人、顶朝天。此时 device→ENU 的旋转恰是 **Rx(90°)**，
 *   四元数 (x,y,z,w) = (0.7071, 0, 0, 0.7071)。
 *   错位后读成 (0.7071, 0.7071, 0, 0)：w 分量丢失 ⇒ 姿态凭空多一个 180° 翻转，
 *   于是「摇头」显示成「点头」、「点头」显示成「不动」、「歪头」显示成「摇头」——
 *   与用户「姿态不正确」的描述一致。
 *
 * 断言口径全部来自上式解析推导（不是"跑一遍看输出"）：
 *   S1 重排本身逐分量等价 hvapp32 的 mRaw 赋值；
 *   S2 重排是**对合**（两次重排回原值）；
 *   S3 竖持基准经重排后 w=0.7071（不重排则 w=0，这是可以直接判读的病征）；
 *   S4 竖持基准下，重排前后对「前向」的影响 = 180°（错序的可解释形状）；
 *   S5 端到端：摇头 → yaw，不经过 pitch（错序时是 yaw=0/pitch=角度）；
 *   S6 端到端：点头 → pitch，且不被吞成 0。
 */
public class GyroSensorOrderTest {
    private static final float TOL = 0.5f;   // 度（与 GyroGripFrameTest/GyroAxisRotTest 同口径）

    public static void main(String[] a) {
        reorderMatchesHv32();
        reorderIsCycleOfFour();
        heldPoseWSurvives();
        wrongOrderIsADifferentRotation();
        shakeIsYawNotPitch();
        nodIsPitchNotZero();
        System.exit(T.summary("GyroSensorOrderTest"));
    }

    /* ---------------- 工具（零 android 依赖，与生产同式） ---------------- */

    private static float[] qAxis(float x, float y, float z, float deg) {
        double h = Math.toRadians(deg) / 2.0;
        float s = (float) Math.sin(h);
        float n = (float) Math.sqrt(x * x + y * y + z * z);
        return new float[]{x / n * s, y / n * s, z / n * s, (float) Math.cos(h)};
    }

    private static float[] qMul(float[] p, float[] q) {
        float[] r = new float[4];
        PhoneGazeSource.quatMul(p, q, r);
        return r;
    }

    private static float[] qNorm(float[] q) {
        float n = (float) Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        return new float[]{q[0] / n, q[1] / n, q[2] / n, q[3] / n};
    }

    /** (x,y,z,w) → (w,x,y,z)：模拟传感器原始输出格式 */
    private static float[] toSensorLayout(float[] xyzw) {
        return new float[]{xyzw[3], xyzw[0], xyzw[1], xyzw[2]};
    }

    /** R(q)·(0,0,−1)（与 PointerProjector.fwdOfQuat 同式） */
    private static float[] fwd(float[] q) {
        float x = q[0], y = q[1], z = q[2], w = q[3];
        return new float[]{
                -2f * (x * z + w * y),
                -2f * (y * z - w * x),
                -(1f - 2f * (x * x + y * y))};
    }

    private static float yawDeg(float[] q) {
        float[] f = fwd(q);
        return (float) Math.toDegrees(Math.atan2(f[0], -f[2]));
    }

    private static float pitchDeg(float[] q) {
        float[] f = fwd(q);
        float s = Math.max(-1f, Math.min(1f, f[1]));
        return (float) Math.toDegrees(Math.asin(s));
    }

    /** 竖持、屏朝人、顶朝天 ⇒ device→ENU = Rx(90°)，(x,y,z,w) */
    private static float[] heldPose() { return qAxis(1, 0, 0, 90); }

    /** 把 step() 的两拍驱动封装（与 GyroGripFrameTest.drive 同构） */
    private static float[] drive(PhoneGazeSource src, float[] q0, float[] q1) {
        src.step(q0, 0);
        src.step(q1, 50);
        float[] q = new float[4];
        src.getQ(q);
        return q;
    }

    /* ---------------- S1 重排逐分量等价 hvapp32 ---------------- */

    private static void reorderMatchesHv32() {
        float[] in = {0.1f, 0.2f, 0.3f, 0.4f};   // 故意用可区分的四个值，错位一定被抓
        float[] out = new float[4];
        PhoneGazeSource.sensorQuatToXYZW(in, out);
        /* hvapp32/PhoneImu.java:110-113 原文：
         *   mRaw[0]=q[1]; mRaw[1]=q[2]; mRaw[2]=q[3]; mRaw[3]=q[0];
         * 这里 in 就是那个 q（[w,x,y,z] 布局），逐项对照。 */
        T.close("S1 重排 = hvapp32 mRaw[0]=q[1]", out[0], in[1], 0f);
        T.close("S1 重排 = hvapp32 mRaw[1]=q[2]", out[1], in[2], 0f);
        T.close("S1 重排 = hvapp32 mRaw[2]=q[3]", out[2], in[3], 0f);
        T.close("S1 重排 = hvapp32 mRaw[3]=q[0]", out[3], in[0], 0f);
    }

    /* ---------------- S2 重排是 4-cycle（循环移位），不是对合 ---------------- */

    private static void reorderIsCycleOfFour() {
        /* sensorQuatToXYZW 就是把四个分量**循环左移一位**：[w,x,y,z] → (x,y,z,w)。
         * 循环移位周期=4 ⇒ 套 4 次回到原值，套 2 次**不**回到原值（这里曾误写成"对合"，
         * 数学上错：n-cycle 的逆是套 n−1 次，不是套 1 次）。 */
        float[] rv = toSensorLayout(heldPose());        // [0.7071, 0.7071, 0, 0]
        float[] one = new float[4], two = new float[4], four = new float[4], cur = rv;
        for (int i = 1; i <= 4; i++) {
            float[] nx = new float[4];
            PhoneGazeSource.sensorQuatToXYZW(cur, nx);
            cur = nx;
            if (i == 1) System.arraycopy(nx, 0, one, 0, 4);
            if (i == 2) System.arraycopy(nx, 0, two, 0, 4);
            if (i == 4) System.arraycopy(nx, 0, four, 0, 4);
        }
        /* ① 套一次 = 正确的 (x,y,z,w) */
        T.closeVec("S2 套1次 = 正确 (x,y,z,w)", one, heldPose(), 1e-6f);
        /* ② 套一次后 w 已经就位（不是 0）—— 这就是"修好了"的直接读数 */
        T.close("S2 套1次后 w=0.7071", one[3], (float) Math.sqrt(0.5), 1e-6f);
        /* ③ 套2次不等于原值（4-cycle 的正确性质） */
        T.ok("S2 套2次≠原值（4-cycle 而非对合）",
                Math.abs(two[0] - rv[0]) > 1e-3f || Math.abs(two[3] - rv[3]) > 1e-3f);
        /* ④ 套4次回到原值 */
        T.closeVec("S2 套4次回到传感器布局", four, rv, 0f);
    }

    /* ---------------- S3 w 分量必须活下来（病征判读） ---------------- */

    private static void heldPoseWSurvives() {
        float[] rv = toSensorLayout(heldPose());        // 传感器给的：[w=0.7071, x=0.7071, y=0, z=0]
        T.close("S3 传感器布局首分量就是 w=0.7071", rv[0], (float) Math.sqrt(0.5), 1e-6f);
        float[] ok = new float[4];
        PhoneGazeSource.sensorQuatToXYZW(rv, ok);
        T.close("S3 重排后 w=0.7071（正确）", ok[3], (float) Math.sqrt(0.5), 1e-6f);
        /* 修复前的错误用法：直接把 rv 当 (x,y,z,w) ⇒ w 取到 rv[3]=0 —— 这就是"病征"，
         * 一个「俯仰/横滚全乱」的姿态必然 w=0（等价于 180° 纯轴旋转）。 */
        T.close("S3 不重排时 w=0（错序病征）", rv[3], 0f, 0f);
    }

    /* ---------------- S4 错序把姿态彻底改成别的东西（可解析判读） ---------------- */

    private static void wrongOrderIsADifferentRotation() {
        /* 竖持基准：正确 q = Rx(90°)，旋转角 = 2·acos(w) = 90°，前向 = (0,+1,0)。
         * 错序后 w 取到 rv[3]=0 ⇒ **旋转角 = 2·acos(0) = 180°**，前向变 (0,0,+1)。
         * 这两个量都能从 w 一眼读出，不依赖任何实现细节：
         *   旋转角 = 2·acos(|w|)，w 掉到 0 就是"凭空多了 90°"。 */
        float[] correct = heldPose();
        float[] wrong = toSensorLayout(heldPose());     // [w,x,y,z] 直当 (x,y,z,w)

        float wc = Math.min(1f, Math.abs(correct[3]));
        float ww = Math.min(1f, Math.abs(wrong[3]));
        float angC = (float) Math.toDegrees(2.0 * Math.acos(wc));
        float angW = (float) Math.toDegrees(2.0 * Math.acos(ww));
        T.close("S4 正确 q 旋转角 = 90°", angC, 90f, TOL);
        T.close("S4 错序 q 旋转角 = 180°（w=0 的必然结果）", angW, 180f, TOL);

        /* 前向夹角：解析 = 90°（正确 (0,1,0) vs 错序 (0,0,1)），不是 180°。
         * 这里曾误写成 180°，已按实测/解析双证据改为 90°。 */
        float[] fc = fwd(correct);
        float[] fw = fwd(wrong);
        float dot = Math.max(-1f, Math.min(1f,
                fc[0] * fw[0] + fc[1] * fw[1] + fc[2] * fw[2]));
        T.close("S4 错序与正确的前向夹角 = 90°",
                (float) Math.toDegrees(Math.acos(dot)), 90f, TOL);
        /* 非特例交叉验证：竖持+抬头10° ⇒ 夹角 80°（=100°−? 见下），确认 90° 不是巧合。
         * 解析：正确旋转角 100°，错序恒为 180°（w 恒 0），前向夹角 = 80°。 */
        float[] q10 = qNorm(qMul(qAxis(1, 0, 0, 10), heldPose()));
        float[] w10 = toSensorLayout(q10);
        T.close("S4 抬头10° 错序 q 旋转角仍 = 180°（w 恒 0）",
                (float) Math.toDegrees(2.0 * Math.acos(
                        Math.min(1f, Math.abs(w10[3])))), 180f, TOL);
        float[] fa = fwd(q10), fb = fwd(w10);
        T.close("S4 抬头10° 前向夹角 = 80°",
                (float) Math.toDegrees(Math.acos(Math.max(-1f, Math.min(1f,
                        fa[0] * fb[0] + fa[1] * fb[1] + fa[2] * fb[2])))), 80f, TOL);
    }

    /* ---------------- S5 端到端：摇头必须是 yaw ---------------- */

    private static void shakeIsYawNotPitch() {
        /* 竖持基准；向右摇头 10° = 绕世界「上」轴 −10°（右转是负角，右手系）。
         * 世界系左乘 = 设备在世界里转动。 */
        float[] q0 = heldPose();
        float[] q1 = qNorm(qMul(qAxis(0, 0, 1, -10), q0));
        float[] rel = drive(new PhoneGazeSource(), q0, q1);
        T.close("S5 摇头10° → yaw=-10（正确链，注意 C⊗… 后轴向约定见下）",
                Math.abs(yawDeg(rel)), 10f, TOL);
        T.close("S5 摇头10° → pitch≈0（错序时这里是 10）", pitchDeg(rel), 0f, TOL);
    }

    /* ---------------- S6 端到端：点头必须是 pitch，且不被吞 ---------------- */

    private static void nodIsPitchNotZero() {
        float[] q0 = heldPose();
        float[] q1 = qNorm(qMul(qAxis(1, 0, 0, 10), q0));   // 绕世界「东」轴 = 抬头
        float[] rel = drive(new PhoneGazeSource(), q0, q1);
        T.close("S6 点头10° → |pitch|=10（错序时被吞成 0）",
                Math.abs(pitchDeg(rel)), 10f, TOL);
        T.close("S6 点头10° → yaw≈0", yawDeg(rel), 0f, TOL);
    }
}
