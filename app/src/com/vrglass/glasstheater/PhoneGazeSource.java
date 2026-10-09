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
 *
 * DEV-AXIS 屏幕旋转换轴(EXP-07 §3-3 可搬项, 阿西西 getScreenRotation 四分支同职能):
 *   旋转矢量在**设备自然竖屏系**报告,手机横握/翻转(Display rotation g=0..3)时
 *   「屏面上下左右」与设备 X/Y 轴错位——回正只吸收静态握姿,手势轴仍是自然系,
 *   rot≠0 时四方向呈 90° 族歪斜。修法=B(g)=R_z(−90°·g) 右乘传感器侧:
 *   qGL = C ⊗ qRV ⊗ B(g)(换轴在前), 回正 q0 在换轴后框架捕获(回正在后)——
 *   任意 g 下「 muzzle 指向屏面上方」手势恒映射指针上(内容轴锁定), g 切换自动重捕参考。
 *   四态映射表(虚拟竖屏轴→实机轴, 全为绕 +Z 真旋转): g0 恒等 / g1 −90° / g2 180° / g3 +90°。
 */
public class PhoneGazeSource implements SensorEventListener,
        android.hardware.display.DisplayManager.DisplayListener {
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
    private final float[] mQSwapped = new float[4];  // DEV-AXIS: B(g) 右乘暂存(quatMul 禁 alias)
    private final float[] mFwd = new float[3];
    private final float[] mEul = new float[2];
    private long mLastPushMs;
    private volatile int mRotIdx;                    // DEV-AXIS: Display rotation 0..3(主线程写/传感器线程读)
    private android.hardware.display.DisplayManager mDm;

    /** ENU→GL 世界系置换四元数 C=Rx(−90°): (x,y,z)↦(x,z,−y), 与旧方向链同一次置换 */
    private static final float[] Q_ENU2GL =
            {-0.70710678f, 0f, 0f, 0.70710678f};

    /**
     * DEV-AXIS: 屏幕旋转四分支换轴表 B(g)=R_z(−90°·g)(设备系绕 +Z 屏法向 in-plane 旋转,
     * {x,y,z,w};下标=Display.getRotation())。g1(横屏·顶边朝左)/g3(反向横屏·顶边朝右)
     * 各为 ±90° 真旋转, g2(反向竖屏)180°——虚拟竖屏轴→实机轴: X_v(上仰轴)→û×ẑ、
     * Y_v(左偏轴)→m̂×l̂(û=内容上/r̂=内容右/l̂=内容左, m̂=−ẑ muzzle), 四态均 proper rotation。
     * 表不可变;测试经 rotSwapQuat 只读访问。 */
    private static final float[][] ROT_SWAP = {
            {0f, 0f, 0f, 1f},                       // g0 竖屏: 恒等
            {0f, 0f, -0.70710678f, 0.70710678f},    // g1 横屏(顶左): R_z(−90°)
            {0f, 0f, -1f, 0f},                      // g2 反向竖屏: R_z(180°)
            {0f, 0f, -0.70710678f, -0.70710678f},   // g3 反向横屏(顶右): R_z(+90°)
    };

    /** 换轴四元数只读访问(包私有: GyroAxisRotTest 四态映射表钉子;返回表内引用, 勿改) */
    static float[] rotSwapQuat(int rotIdx) {
        return ROT_SWAP[rotIdx < 0 ? 0 : (rotIdx > 3 ? 3 : rotIdx)];
    }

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
        /* DEV-AXIS: 屏幕旋转换轴——DisplayListener 跟踪 rotation(免轮询), 切换即重捕参考 */
        try {
            mDm = (android.hardware.display.DisplayManager) ctx.getApplicationContext()
                    .getSystemService(Context.DISPLAY_SERVICE);
            if (mDm != null) {
                mDm.registerDisplayListener(this, null);   // null=主 looper
                updateRotIdx();
            }
        } catch (Throwable t) {
            mDm = null;   // 旋转跟踪降级为 rot0(行为=本批前), 传感器链不受影响
        }
        android.util.Log.i("PhoneGaze", "手机陀螺仪源启动(POINTER_SRC=2) rot=" + mRotIdx);
    }

    public synchronized void stop() {
        if (!mRunning) return;
        mRunning = false;
        if (mSm != null) mSm.unregisterListener(this);
        if (mDm != null) {
            try { mDm.unregisterDisplayListener(this); } catch (Throwable ignored) { }
            mDm = null;
        }
        mRotIdx = 0;   // 复位默认竖屏(下次 start 重读)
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
        step(mTmpQ, android.os.SystemClock.uptimeMillis(), mRotIdx);
    }

    /* ---- DEV-AXIS: 屏幕旋转跟踪(DisplayListener;主线程回调) ---- */

    @Override public void onDisplayAdded(int displayId) { }
    @Override public void onDisplayRemoved(int displayId) { }

    @Override public void onDisplayChanged(int displayId) {
        if (!mRunning || displayId != android.view.Display.DEFAULT_DISPLAY) return;
        int old = mRotIdx;
        updateRotIdx();
        if (mRotIdx != old) {
            /* 物理转机=重新握持: 旧参考不再成立, 自动重捕(换轴框架下四方向仍内容轴锁定) */
            recenter();
            android.util.Log.i("PhoneGaze", "屏幕旋转 " + old + "→" + mRotIdx + " 自动回正重捕");
        }
    }

    /** 读当前 Display rotation(0..3;异常/无显示回退旧值, 永不抛) */
    private void updateRotIdx() {
        try {
            android.view.Display d = mDm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
            if (d != null) {
                int r = d.getRotation();
                if (r >= 0 && r <= 3) mRotIdx = r;
            }
        } catch (Throwable ignored) { }
    }

    /** DEV-POINT 纯核(包私有, GyroGripFrameTest 时钟注入直驱;onSensorChanged 薄壳):
     *  旋转矢量四元数 → 持机回正系相对姿态 + 前向欧拉回显。零 android 依赖。 */
    void step(float[] qRv, long nowMs) {
        step(qRv, nowMs, 0);   // 默认竖屏 rot0(旧签名兼容, B=恒等零开销)
    }

    /** DEV-AXIS 带 rotIdx 纯核(GyroAxisRotTest 四态直驱): qGL = C ⊗ qRV ⊗ B(rotIdx)
     *  换轴在前;回正在后(q0 于换轴后框架捕获, see step 主体)。 */
    void step(float[] qRv, long nowMs, int rotIdx) {
        quatMul(Q_ENU2GL, qRv, mQGl);                  // qGL = C ⊗ qRV (device→GL 全姿态)
        if (rotIdx != 0) {
            quatMul(mQGl, rotSwapQuat(rotIdx), mQSwapped);   // ⊗ B(g): 屏幕旋转→轴向修正
            System.arraycopy(mQSwapped, 0, mQGl, 0, 4);
        }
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
