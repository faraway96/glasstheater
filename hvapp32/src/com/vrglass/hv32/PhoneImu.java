package com.vrglass.hv32;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.util.Log;

/**
 * 手机自带 IMU 姿态源（测试用：眼镜不在线时验证"跟头"链路）。
 *
 * 用 GAME_ROTATION_VECTOR（不含磁力计）：VR 3DoF 只需要相对姿态，
 * 磁力计在眼镜/手机被整机金属与线圈搅乱时反而会把 yaw 拽跑（产品侧实测结论）。
 * 输出四元数 (x,y,z,w)，语义与 ImuReader.getPose 一致：**相对回正零点的** 设备→世界。
 */
public final class PhoneImu implements SensorEventListener {
    private static final String TAG = "HV32-IMU-PHONE";

    private final SensorManager mSm;
    private Sensor mSensor;
    private volatile boolean mRunning;

    /** 最近一次原始四元数（设备→世界），顺序 x,y,z,w */
    private final float[] mRaw = {0f, 0f, 0f, 1f};
    private /** 回正零点（逆） */ final float[] mZeroInv = {0f, 0f, 0f, 1f};
    private final float[] mOut = {0f, 0f, 0f, 1f};
    private final float[] mTmp = new float[4];
    private volatile long mCount;
    private volatile long mLastMs;

    public PhoneImu(Context c) {
        mSm = (SensorManager) c.getSystemService(Context.SENSOR_SERVICE);
    }

    /** @return 人类可读状态 */
    public synchronized String start() {
        if (mRunning) {
            return "已在运行";
        }
        if (mSm == null) {
            return "无 SensorManager";
        }
        mSensor = mSm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        if (mSensor == null) {
            mSensor = mSm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        }
        if (mSensor == null) {
            return "本机无旋转矢量传感器";
        }
        mSm.registerListener(this, mSensor, SensorManager.SENSOR_DELAY_GAME);
        mRunning = true;
        Log.i(TAG, "手机 IMU 已启动: " + mSensor.getName() + " (" + mSensor.getType() + ")");
        return "已启动 " + mSensor.getName();
    }

    public synchronized void stop() {
        if (mSm != null && mRunning) {
            mSm.unregisterListener(this);
        }
        mRunning = false;
    }

    public boolean running() {
        return mRunning;
    }

    public long samples() {
        return mCount;
    }

    public long ageMs() {
        return android.os.SystemClock.uptimeMillis() - mLastMs;
    }

    /** 回正：把当前朝向记为零点（巨幕正前方）。 */
    public void recenter() {
        synchronized (mOut) {
            float[] q = new float[]{mRaw[0], mRaw[1], mRaw[2], mRaw[3]};
            conj(mZeroInv, q);
        }
        Log.i(TAG, "手机 IMU 已回正");
    }

    /** 取得回正后的姿态四元数 (x,y,z,w)。无样本时返回单位四元数。 */
    public void getPose(float[] out4) {
        synchronized (mOut) {
            if (mCount == 0) {
                out4[0] = 0f;
                out4[1] = 0f;
                out4[2] = 0f;
                out4[3] = 1f;
                return;
            }
            System.arraycopy(mOut, 0, out4, 0, 4);
        }
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        if (e.sensor.getType() != Sensor.TYPE_GAME_ROTATION_VECTOR
                && e.sensor.getType() != Sensor.TYPE_ROTATION_VECTOR) {
            return;
        }
        // Android 约定：rotation vector 表示「设备坐标 → 世界坐标」的旋转，
        // getQuaternionFromVector 返回 [w,x,y,z]。
        float[] q = mTmp;
        SensorManager.getQuaternionFromVector(q, e.values);
        synchronized (mOut) {
            mRaw[0] = q[1];
            mRaw[1] = q[2];
            mRaw[2] = q[3];
            mRaw[3] = q[0];   // w
            // out = conj(zero) ⊗ raw  （与 AttitudeSolver 的 Q=conj(P0)⊗P 同式）
            mul(mOut, mZeroInv, mRaw);
            mCount++;
            mLastMs = android.os.SystemClock.uptimeMillis();
        }
    }

    @Override
    public void onAccuracyChanged(Sensor s, int a) {
    }

    /* ---- 四元数工具（x,y,z,w 顺序）---- */

    private static void conj(float[] out, float[] q) {
        out[0] = -q[0];
        out[1] = -q[1];
        out[2] = -q[2];
        out[3] = q[3];
    }

    /** out = a ⊗ b（哈密顿积）。 */
    private static void mul(float[] out, float[] a, float[] b) {
        float ax = a[0], ay = a[1], az = a[2], aw = a[3];
        float bx = b[0], by = b[1], bz = b[2], bw = b[3];
        out[0] = aw * bx + ax * bw + ay * bz - az * by;
        out[1] = aw * by - ax * bz + ay * bw + az * bx;
        out[2] = aw * bz + ax * by - ay * bx + az * bw;
        out[3] = aw * bw - ax * bx - ay * by - az * bz;
    }
}
