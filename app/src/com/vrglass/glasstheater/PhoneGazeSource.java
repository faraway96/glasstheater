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
 *   d = R(q_rv)·(0,0,-1)          手机系前向(取景框握持: 屏背指向目标)
 *   c = ENU→GL 置换(d)            x↦x, z↦y, y↦-z(右手系保持, GL +Y上/-Z前)
 *   回正: c0=首次 c;之后输出 q_delta = rot(c0 → c), 喂给桌面射线与 2D 指针
 *   (c0≈(0,0,-1) 时 R(q_delta)·(0,0,-1)=c, 与手柄源同一出口)。
 */
public class PhoneGazeSource implements SensorEventListener {
    public interface Sink { void onGaze(float[] qDelta, float yawDeg, float pitchDeg); }

    private SensorManager mSm;
    private Sink mSink;
    private volatile boolean mRunning;
    private boolean mRefInit;
    private final float[] mRef = new float[3];       // 回正参考方向(GL 系)
    private final float[] mQ = {0, 0, 0, 1};         // 最近 qDelta(x,y,z,w), 锁内读写
    private final Object mLock = new Object();
    private final float[] mTmpV = new float[3];
    private final float[] mTmpQ = new float[4];
    private long mLastPushMs;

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
        float qx = mTmpQ[0], qy = mTmpQ[1], qz = mTmpQ[2], qw = mTmpQ[3];
        // d = R(q)·(0,0,-1)(手机系 → ENU 世界)
        float tx = 2f * (qy * -1f - qz * 0f);
        float ty = 2f * (qz * 0f - qx * -1f);
        float tz = 2f * (qx * 0f - qy * 0f);
        float dx = 0f + qw * tx + (qy * tz - qz * ty);
        float dy = 0f + qw * ty + (qz * tx - qx * tz);
        float dz = -1f + qw * tz + (qx * ty - qy * tx);
        // ENU → GL 置换(x, z, -y)
        float cx = dx, cy = dz, cz = -dy;

        synchronized (mLock) {
            if (!mRefInit) {
                mRef[0] = cx; mRef[1] = cy; mRef[2] = cz;
                mRefInit = true;
                mQ[0] = 0; mQ[1] = 0; mQ[2] = 0; mQ[3] = 1;
                return;
            }
            mTmpV[0] = cx; mTmpV[1] = cy; mTmpV[2] = cz;
            deltaQuat(mRef, mTmpV, mQ);   // qDelta: R(qDelta)·ref = c
        }
        // ~60Hz 节流推流(传感器 100-200Hz)
        long now = android.os.SystemClock.uptimeMillis();
        if (now - mLastPushMs < 16) return;
        mLastPushMs = now;
        float[] q = new float[4];
        synchronized (mLock) { System.arraycopy(mQ, 0, q, 0, 4); }
        // 前向欧拉(与 DeskActivity 同约定):取 R(qDelta)·(0,0,-1)
        float fx = -2f * (q[0] * q[2] + q[3] * q[1]);
        float fy = -2f * (q[1] * q[2] - q[3] * q[0]);
        float fz = -(1f - 2f * (q[0] * q[0] + q[1] * q[1]));
        float yawDeg = (float) Math.toDegrees(Math.atan2(fx, -fz));
        float pitchDeg = (float) Math.toDegrees(Math.asin(
                Math.max(-1f, Math.min(1f, fy))));
        Sink s = mSink;
        if (s != null) s.onGaze(q, yawDeg, pitchDeg);
    }

    @Override public void onAccuracyChanged(Sensor s, int a) { }

    /** 单位四元数 q 使 R(q)·a = b(两方向最短弧;docs/07 qRotVec 的逆问题) */
    private static void deltaQuat(float[] a, float[] b, float[] outQ) {
        float dot = a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
        float ax = a[1] * b[2] - a[2] * b[1];
        float ay = a[2] * b[0] - a[0] * b[2];
        float az = a[0] * b[1] - a[1] * b[0];
        // q = [cross(a,b), 1+dot] 归一化(a,b 单位且 ≠ 反向)
        float w = 1f + dot;
        float n = (float) Math.sqrt(ax * ax + ay * ay + az * az + w * w);
        if (n < 1e-6f) {   // 反向(180°):任取垂直轴
            float px = Math.abs(a[0]) < 0.9f ? 1f : 0f;
            float py = px == 0f && Math.abs(a[1]) < 0.9f ? 1f : 0f;
            float pz = (px == 0f && py == 0f) ? 1f : 0f;
            float cx = a[1] * pz - a[2] * py;
            float cy = a[2] * px - a[0] * pz;
            float cz = a[0] * py - a[1] * px;
            float nn = (float) Math.sqrt(cx * cx + cy * cy + cz * cz);
            outQ[0] = cx / nn; outQ[1] = cy / nn; outQ[2] = cz / nn; outQ[3] = 0f;
            return;
        }
        outQ[0] = ax / n; outQ[1] = ay / n; outQ[2] = az / n; outQ[3] = w / n;
    }
}
