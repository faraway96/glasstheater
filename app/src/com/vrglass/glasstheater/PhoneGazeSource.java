package com.vrglass.glasstheater;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;

/**
 * 手机陀螺仪控制源(docs/00 §2 POINTER_SRC=2, 回退主力):
 * TYPE_ROTATION_VECTOR(9 轴融合, 零漂) → 指针方向;回正记参考(面板按钮/触屏双指);
 * 确认=音量键/触屏轻点;不做自动降级(手动切换)。
 *
 * 方向链(docs/07 §1 同一前向数学):
 *   qGL = C ⊗ q_RV               C=Rx(−90°): ENU(x东,y北,z上)→GL(+X右/+Y上/−Z前),
 *                                与旧方向置换 c=(dx,dz,−dy) 逐分量等价,但保全姿态(roll 轴不丢)
 *   回正(DEV-POINT):  q_rel = conj(q0) ⊗ qGL   q0=回正刻全姿态(持机参考系)
 *   输出: R(q_rel)·(0,0,−1)=相对回正的指向;喂桌面射线(同契约)与 2D 投影。
 *
 * DEV-POINT 根因修复(用户实测「四方向整体旋转+45°」): 旧回正=方向差 deltaQuat(ref_dir→cur_dir
 * 最短弧),对持机横滚**全盲**——最短弧不含 roll 分量,屏幕「上」由世界轴定义,持机 in-plane
 * 夹角(横滚/横屏/斜握)直接成为响应图案的旋转角;修复后回正刻姿态即参考轴,任意握法
 * 四方向皆纯(定向断言见 GyroGripFrameTest, 偏差 ≤0.5° 机器口径/用户口径 ≤5°)。
 */
public class PhoneGazeSource implements SensorEventListener {
    public interface Sink { void onGaze(float[] qDelta, float yawDeg, float pitchDeg); }

    private SensorManager mSm;
    private Sink mSink;
    private volatile boolean mRunning;
    private boolean mRefInit;
    private final float[] mQ0 = new float[4];        // 回正刻全姿态(device→GL, 持机参考系)
    private final float[] mQ = {0, 0, 0, 1};         // 最近 q_rel(x,y,z,w), 锁内读写
    private final Object mLock = new Object();
    private final float[] mTmpQ = new float[4];
    private final float[] mQGl = new float[4];
    private final float[] mFwd = new float[3];
    private final float[] mEul = new float[2];
    private long mLastPushMs;

    /** ENU→GL 世界系置换四元数 C=Rx(−90°): (x,y,z)↦(x,z,−y), 与旧方向链同一次置换 */
    private static final float[] Q_ENU2GL =
            {-0.70710678f, 0f, 0f, 0.70710678f};

    /** 开关(服务在 POINTER_SRC==2 且桌面/待机在屏时调用) */
    public synchronized void start(Context ctx, Sink sink) {
        if (mRunning) return;
        mSm = (SensorManager) ctx.getApplicationContext()
                .getSystemService(Context.SENSOR_SERVICE);
        Sensor s = mSm != null
                ? mSm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) : null;
        if (s == null) {
            android.util.Log.w("PhoneGaze", "无 ROTATION_VECTOR 传感器, 手机源不可用");
            mSm = null;
            return;
        }
        mSink = sink;
        mRefInit = false;
        mRunning = true;
        mSm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME);
        android.util.Log.i("PhoneGaze", "手机陀螺仪源启动(POINTER_SRC=2)");
    }

    public synchronized void stop() {
        if (!mRunning) return;
        mRunning = false;
        if (mSm != null) mSm.unregisterListener(this);
        android.util.Log.i("PhoneGaze", "手机陀螺仪源停止");
    }

    /** 回正记参考:当前指向 → 新参考(面板按钮/触屏双指触发) */
    public void recenter() {
        synchronized (mLock) {
            mRefInit = false;
        }
    }

    /** 最近 qDelta 快照(桌面射线源) */
    public void getQ(float[] out4) {
        synchronized (mLock) { System.arraycopy(mQ, 0, out4, 0, 4); }
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        if (!mRunning || e.sensor.getType() != Sensor.TYPE_ROTATION_VECTOR) return;
        // 旋转矢量 → 四元数([x,y,z,w])
        SensorManager.getQuaternionFromVector(mTmpQ, e.values);
        step(mTmpQ, android.os.SystemClock.uptimeMillis());
    }

    /** DEV-POINT 纯核(包私有, GyroGripFrameTest 时钟注入直驱;onSensorChanged 薄壳):
     *  旋转矢量四元数 → 持机回正系相对姿态 + 前向欧拉回显。零 android 依赖。 */
    void step(float[] qRv, long nowMs) {
        quatMul(Q_ENU2GL, qRv, mQGl);                  // qGL = C ⊗ qRV (device→GL 全姿态)
        synchronized (mLock) {
            if (!mRefInit) {
                System.arraycopy(mQGl, 0, mQ0, 0, 4);  // 回正: 记全姿态(非仅方向)
                mRefInit = true;
                mQ[0] = 0; mQ[1] = 0; mQ[2] = 0; mQ[3] = 1;
                return;                                // 首帧只记参考(与旧 mRefInit 同序)
            }
            // q_rel = conj(q0) ⊗ qGL(单位四元数逆=共轭;哈密顿积展开)
            float x = -mQ0[0], y = -mQ0[1], z = -mQ0[2], w = mQ0[3];
            float ax = mQGl[0], ay = mQGl[1], az = mQGl[2], aw = mQGl[3];
            float rx = w * ax + x * aw + y * az - z * ay;
            float ry = w * ay - x * az + y * aw + z * ax;
            float rz = w * az + x * ay - y * ax + z * aw;
            float rw = w * aw - x * ax - y * ay - z * az;
            float n = (float) Math.sqrt(rx * rx + ry * ry + rz * rz + rw * rw);
            if (n > 1e-9f) {
                mQ[0] = rx / n; mQ[1] = ry / n; mQ[2] = rz / n; mQ[3] = rw / n;
            } else {
                mQ[0] = 0; mQ[1] = 0; mQ[2] = 0; mQ[3] = 1;
            }
        }
        if (nowMs - mLastPushMs < 16) return;          // ~60Hz 节流(传感器 100-200Hz, 原样)
        mLastPushMs = nowMs;
        float[] q = new float[4];
        synchronized (mLock) { System.arraycopy(mQ, 0, q, 0, 4); }
        // 前向欧拉单源(PointerProjector;与旧 atan2(fx,−fz)/asin(fy) 同式)
        PointerProjector.fwdOfQuat(q, mFwd);           // R(q_rel)·(0,0,−1)
        PointerProjector.eulerOfDir(mFwd, mEul);       // yaw 右+ / pitch 抬头+
        Sink s = mSink;
        if (s != null) s.onGaze(q, mEul[0], mEul[1]);
    }

    @Override public void onAccuracyChanged(Sensor s, int a) { }

    /** 哈密顿积(包私有: GyroGripFrameTest 场景四元数合成复用;a⊗b, out 不得与 a/b 同数组) */
    static void quatMul(float[] a, float[] b, float[] out) {
        float ax = a[0], ay = a[1], az = a[2], aw = a[3];
        float bx = b[0], by = b[1], bz = b[2], bw = b[3];
        out[0] = aw * bx + ax * bw + ay * bz - az * by;
        out[1] = aw * by - ax * bz + ay * bw + az * bx;
        out[2] = aw * bz + ax * by - ay * bx + az * bw;
        out[3] = aw * bw - ax * bx - ay * by - az * bz;
    }
}
