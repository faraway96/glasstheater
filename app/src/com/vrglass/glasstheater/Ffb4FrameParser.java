package com.vrglass.glasstheater;

/**
 * DEV-T2: FFB4 20 字节手柄帧解析器(自 VrController.onFrame 抽取, 零行为变化)。
 *
 * 帧格式(V3 活体实验定标, 与 VrController 头注同源):
 *   [0]=按键掩码 0xc0|bit0扳机 bit1触摸接触 bit2音量− bit3音量+ bit4Home bit5返回
 *   [1]=帧序号  [2..7]=accel xyz int16 LE(1g≈32650)  [8..13]=gyro xyz int16 LE
 *   [14]=未知噪声  [15]=触X  [16]=触Y(0..255, 抬手=(0,0)哨兵)
 *   [17]=电量%  [18..19]=BE16 帧计数
 *
 * 设计约束(DEV-T2):
 *   - 纯 JVM:零 android.* 调用(时钟由调用方注入 nowMs;日志串写入 Out 由调用方直发),
 *     可被 tools/run_tests.sh 直接单测;
 *   - 解析状态全部收在 {@link ParserState}(实例字段, 不新增 public static 可变字段);
 *   - 同输入同输出:逐行搬运 VrController 原 onFrame 解析段, 不改任何判定/换算/顺序;
 *   - 输出经 {@link Out} 结构带回(调用方复用同一实例, 零逐帧堆分配), 传输与主线程分发仍归 VrController。
 *
 * V3 合流扩展点:新帧格式在此按帧头判别后并列一个 parseXxx 分支(见 docs/pm/reports/开发组_DEV-T2_20261009.md §5)。
 */
public final class Ffb4FrameParser {
    private Ffb4FrameParser() { }

    /* ---- 从 VrController 搬入的解析常量(值与原私有常量逐位一致) ---- */
    private static final float TILT_ALPHA = 0.25f;   // 加计低通系数
    private static final float RAD2DEG = 180f / (float) Math.PI;
    private static final int BIAS_FRAMES = 150;      // 启动零偏采样帧数(~1.5s @100Hz)
    private static final float BIAS_MOVE_LSB = 120f; // 原始计数总幅度超此=被移动,重启采样

    /** 可变解析状态(原 VrController 实例字段原样收编;跨线程读写语义不变):
     *  触摸板追踪态 / 按键沿参考 / 启动零偏采样 / 倾斜+磁航向姿态(volatile 六字段=binder 写/主线程读)。 */
    public static class ParserState {
        /* 按键沿 + 帧间 dt(原 mPrevKeys/mPrevTs) */
        int mPrevKeys = -1;                 // -1=尚未收到首帧(不做沿检测)
        long mPrevTs;                       // u32 10µs tick → 实为 uptimeMs 基准

        /* 触摸板追踪(原 mPrevTouchX/Y/On/mLastTouchSent) */
        int mPrevTouchX = -1, mPrevTouchY = -1;
        boolean mPrevTouchOn = false;
        long mLastTouchSent;

        /* 启动静态零偏自动扣除(原 mBias* 家族) */
        float mBiasGx, mBiasGy, mBiasGz;
        float mBiasSx, mBiasSy, mBiasSz;
        int mBiasN;
        boolean mBiasDone;

        /* 倾斜姿态(加计绝对)+回正参考;DEV-T1(B4/N1): binder 线程写(onFrame)/主线程读(getTilt) → 保持 volatile */
        volatile float mTiltPitch, mTiltRoll;   // 绝对倾斜(度, 平滑后)
        volatile float mPitch0, mRoll0;         // 回正参考(=躯干方向)
        boolean mTiltInit;
        float mTiltPitchPrev, mTiltRollPrev;    // 帧间差 → 角速度(torsoFollow)

        /* 磁偏航(倾斜补偿罗盘);DEV-T1(B4/N1) 同上 */
        volatile float mYawAbs;                 // 绝对磁航向(度, 平滑后)
        volatile float mYaw0;                   // 回正参考
        boolean mYawInit;
    }

    /** 单帧解析输出(调用方复用同一实例;字段包私有=仅同包 VrController/测试可见, 公开面最小)。 */
    public static class Out {
        /* 按键沿:keysChanged=变化位掩码(bit0..5), keys=本帧新掩码(取 down 电平用) */
        int keysChanged;
        int keys;
        /* 触摸事件(沿/移动且过 25ms 节流才置位) */
        boolean hasTouch;
        int touchX, touchY;
        boolean touchContact;
        /* 电量(帧[17];每帧都带原始值, 「变化才记」去重归调用方) */
        boolean hasBattery;
        int batteryPct = -1;
        /* 本帧应发姿态通知(首帧恒等 or dt>=8ms) */
        boolean poseReady;
        /* 启动零偏采样恰在本帧完成(日志由调用方直发, 保持原直发时序) */
        boolean biasJustDone;
        /* CAL_LOG 开时由 parser 拼好的标定日志串(原 tag "CalLog";调用方 Log.i) */
        String calLog;

        void reset() {
            keysChanged = 0;
            keys = 0;
            hasTouch = false;
            touchX = 0; touchY = 0;
            touchContact = false;
            hasBattery = false;
            batteryPct = -1;
            poseReady = false;
            biasJustDone = false;
            calLog = null;
        }
    }

    /** 解析一帧(原 VrController.onFrame 解析段逐行搬运;nowMs=调用方读得的 uptimeMillis)。
     *  短帧(<14B)/null 静默返回(与原 onFrame guard 同判据), 不崩。 */
    public static void parse(byte[] b, ParserState st, long nowMs, Out out) {
        if (b == null || b.length < 14) return;
        out.reset();
        int keys = b[0] & 0xFF;

        // 触摸板触点: [15]=X [16]=Y(0..255;终审定标, 抬手后保持约 0.2s 清零)
        if (b.length >= 17) {
            int tx = b[15] & 0xFF;   // X(左右滑扫掠实测)
            int ty = b[16] & 0xFF;   // Y(上下滑扫掠实测)
            // 轻触判定 = 坐标流(0,0=无触摸);bit1=按压(点击), 走按键沿
            boolean tc = (tx != 0 || ty != 0);
            boolean contactChanged = tc != st.mPrevTouchOn;
            boolean moved = Math.abs(tx - st.mPrevTouchX) >= 2
                    || Math.abs(ty - st.mPrevTouchY) >= 2;
            st.mPrevTouchX = tx;
            st.mPrevTouchY = ty;
            st.mPrevTouchOn = tc;
            if (contactChanged || moved) {
                if (contactChanged || nowMs - st.mLastTouchSent >= 25) {   // ~40Hz;沿必发
                    st.mLastTouchSent = nowMs;
                    out.hasTouch = true;
                    out.touchX = tx;
                    out.touchY = ty;
                    out.touchContact = tc;
                }
            }
        }

        // 电量%:帧[17](原始值直出, 变化判定/日志在调用方)
        if (b.length >= 18) {
            out.hasBattery = true;
            out.batteryPct = b[17] & 0xFF;
        }

        // 按键上升/下降沿(bit0=扳机/1=触摸板按压/2音量-/3音量+/4Home/5返回)
        if (st.mPrevKeys >= 0 && keys != st.mPrevKeys) {
            int diff = keys ^ st.mPrevKeys;
            for (int bit = 0; bit <= 5; bit++) {
                if ((diff & (1 << bit)) != 0) {
                    out.keysChanged |= (1 << bit);
                }
            }
        }
        st.mPrevKeys = keys;
        out.keys = keys;

        // accel(g)+ gyro(rad/s)
        float ax = le16(b, 2) / VrController.ACCEL_LSB_PER_G;
        float ay = le16(b, 4) / VrController.ACCEL_LSB_PER_G;
        float az = le16(b, 6) / VrController.ACCEL_LSB_PER_G;
        float k = VrController.GYRO_DPS_PER_LSB * (float) Math.PI / 180f;
        float gx = le16(b, 8) * k;
        float gy = le16(b, 10) * k;
        float gz = le16(b, 12) * k;
        if (VrController.CAL_LOG) {
            int tsRaw = ((b[18] & 0xFF) << 8) | (b[19] & 0xFF);
            out.calLog = "ts=" + tsRaw
                    + " g=" + gx + "," + gy + "," + gz
                    + " a=" + ax + "," + ay + "," + az;
        }

        // 轴向贴片预设(传感器轴→体轴 x右/y上/z后;全部为 det=+1 的 Proper Rotation)
        switch (VrController.AXIS_PRESET) {
            case 1: { float nx = gy,  ny = gx,  nz = -gz; gx = nx; gy = ny; gz = nz;
                      float mx = ay,  my = ax,  mz = -az; ax = mx; ay = my; az = mz; break; }
            case 2: { float nx = gx,  ny = gz,  nz = -gy; gx = nx; gy = ny; gz = nz;
                      float mx = ax,  my = az,  mz = -ay; ax = mx; ay = my; az = mz; break; }
            case 3: { float nx = gz,  ny = gy,  nz = -gx; gx = nx; gy = ny; gz = nz;
                      float mx = az,  my = ay,  mz = -ax; ax = mx; ay = my; az = mz; break; }
            case 4: { gx = -gx; gy = gy;  gz = -gz;  ax = -ax; ay = ay;  az = -az; break; }
            case 5: { float nx = -gy, ny = -gx, nz = -gz; gx = nx; gy = ny; gz = nz;
                      float mx = -ay, my = -ax, mz = -az; ax = mx; ay = my; az = mz; break; }
            default: break;
        }

        // 诊断快照([8..13] 原始计数; 实测=磁力计而非陀螺, 详见 docs)
        VrController.sGyroDps[0] = gx * RAD2DEG;
        VrController.sGyroDps[1] = gy * RAD2DEG;
        VrController.sGyroDps[2] = gz * RAD2DEG;
        VrController.sAccelG[0] = ax;
        VrController.sAccelG[1] = ay;
        VrController.sAccelG[2] = az;
        if (st.mBiasDone) {
            VrController.sBiasDps[0] = st.mBiasGx * RAD2DEG;
            VrController.sBiasDps[1] = st.mBiasGy * RAD2DEG;
            VrController.sBiasDps[2] = st.mBiasGz * RAD2DEG;
        }

        // 启动静态零偏采样:原始计数幅度小=静止;采满 150 帧(~1.5s)得均值零偏
        if (!st.mBiasDone) {
            float rx = le16(b, 8), ry = le16(b, 10), rz = le16(b, 12);
            if (Math.abs(rx) + Math.abs(ry) + Math.abs(rz) > BIAS_MOVE_LSB) {
                st.mBiasN = 0; st.mBiasSx = 0; st.mBiasSy = 0; st.mBiasSz = 0;   // 被移动,重新采样
            } else {
                st.mBiasSx += gx; st.mBiasSy += gy; st.mBiasSz += gz;
                st.mBiasN++;
            }
            if (st.mBiasN >= BIAS_FRAMES) {
                st.mBiasGx = st.mBiasSx / st.mBiasN;
                st.mBiasGy = st.mBiasSy / st.mBiasN;
                st.mBiasGz = st.mBiasSz / st.mBiasN;
                st.mBiasDone = true;
                out.biasJustDone = true;   // 日志由调用方直发(时序对齐原实现)
            }
        }
        gx -= st.mBiasGx; gy -= st.mBiasGy; gz -= st.mBiasGz;

        // 倾斜姿态解(加计绝对, 无积分): roll=atan2(ax,-ay) 右倾+, pitch=atan2(-az,hypot) 抬头+
        float an = (float) Math.sqrt(ax * ax + ay * ay + az * az);
        if (an > 0.2f) {
            float axn = ax / an, ayn = ay / an, azn = az / an;
            float roll = (float) Math.toDegrees(Math.atan2(axn, -ayn));
            float pitch = (float) Math.toDegrees(-Math.atan2(azn,
                    (float) Math.sqrt(axn * axn + ayn * ayn)));
            if (!st.mTiltInit) {
                st.mTiltPitch = pitch;
                st.mTiltRoll = roll;
                st.mPitch0 = pitch;
                st.mRoll0 = roll;
                st.mTiltPitchPrev = pitch;
                st.mTiltRollPrev = roll;
                st.mTiltInit = true;
            } else {
                st.mTiltPitch += TILT_ALPHA * (pitch - st.mTiltPitch);
                st.mTiltRoll += TILT_ALPHA * (roll - st.mTiltRoll);
            }
            // 磁偏航: up=normalize(accel), fwd=(0,0,-1); east=up×fwd, north=east×up
            float ex = -ayn, ey = axn;                    // up × (0,0,-1) = (-uy, ux, 0)
            float en = (float) Math.sqrt(ex * ex + ey * ey);
            if (en > 0.05f) {
                ex /= en; ey /= en;
                float nx = ey * azn, ny = -ex * azn, nz = ex * ayn - ey * axn;   // east×up
                float mx = le16(b, 8) * (VrController.MAG_INV_X != 0 ? -1f : 1f);
                float my = le16(b, 10) * (VrController.MAG_INV_Y != 0 ? -1f : 1f);
                float mz = le16(b, 12) * (VrController.MAG_INV_Z != 0 ? -1f : 1f);
                float mh = mx * ex + my * ey;             // 磁水平 east 分量
                float mn = mx * nx + my * ny + mz * nz;   // 磁水平 north 分量
                float yaw = (float) Math.toDegrees(Math.atan2(mh, mn));
                if (!st.mYawInit) {
                    st.mYawAbs = yaw;
                    st.mYaw0 = yaw;
                    st.mYawInit = true;
                } else {
                    float d = yaw - st.mYawAbs;           // 回绕感知低通
                    if (d > 180f) d -= 360f;
                    if (d < -180f) d += 360f;
                    st.mYawAbs += 0.25f * d;
                }
            }
        }
        torsoFollow(st, nowMs);
        if (st.mPrevTs == 0) {
            // 首帧:确立回正参考
            st.mPrevTs = nowMs;
            out.poseReady = true;
            return;
        }
        float dtMs = nowMs - st.mPrevTs;
        st.mPrevTs = nowMs;
        if (dtMs < 8f) return;   // <8ms 无新信息(触摸沿等已即时回调)

        out.poseReady = true;    // 姿态经 getTilt 静态快照传递
    }

    /** 躯干跟随软回正: 参考角按角速度分档缓移(仅指向模式; 触摸拖动不受影响)。
     *  自 VrController.torsoFollow 原样搬运, 旋钮仍读 VrController 静态口。 */
    private static void torsoFollow(ParserState st, long nowMs) {
        if (!VrController.TORSO_FOLLOW || !st.mTiltInit || VrController.getPointerSrc() != 0) return;
        float dtS = (nowMs - st.mPrevTs) * 1e-3f;
        if (dtS <= 0.001f || dtS > 0.5f) return;
        float dP = st.mTiltPitch - st.mTiltPitchPrev;
        float dR = st.mTiltRoll - st.mTiltRollPrev;
        float wDps = (float) (Math.sqrt(dP * dP + dR * dR) / dtS);   // 角速度 °/s
        st.mTiltPitchPrev = st.mTiltPitch;
        st.mTiltRollPrev = st.mTiltRoll;
        if (wDps >= VrController.TORSO_FAST_DPS) return;             // 快甩: 不跟随
        if (wDps < VrController.TORSO_DEADZONE_DPS) {
            // 静止(官方死区内): 参考指数靠拢当前倾斜 → 指针缓慢漂回中心
            float k = 1f - (float) Math.exp(-dtS / Math.max(0.3f, VrController.TORSO_STILL_TAU));
            st.mPitch0 += (st.mTiltPitch - st.mPitch0) * k;
            st.mRoll0 += (st.mTiltRoll - st.mRoll0) * k;
        } else {
            // 慢速重瞄准: 官方权重 clamp((ω−0.2)/45, 0, 0.1), 参考限速跟随
            float wRad = wDps * 0.0174533f;
            float w = Math.min(VrController.TORSO_WMAX, Math.max(0f, (wRad - 0.2f) / VrController.TORSO_DIV));
            float dPx = st.mTiltPitch - st.mPitch0, dRx = st.mTiltRoll - st.mRoll0;
            float dist = (float) Math.sqrt(dPx * dPx + dRx * dRx);
            if (dist > 0.5f) {
                float step = Math.min(w * dist, VrController.TORSO_MOVE_RATE * dtS);
                st.mPitch0 += dPx / dist * step;
                st.mRoll0 += dRx / dist * step;
            }
        }
    }

    private static short le16(byte[] b, int off) {
        return (short) ((b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8));
    }
}
