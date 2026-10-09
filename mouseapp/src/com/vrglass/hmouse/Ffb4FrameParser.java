package com.vrglass.hmouse;

/**
 * APP-MOUSE1: FFB4 20 字节手柄帧解析器 —— 自 GlassTheater Ffb4FrameParser(DEV-T2 批)搬运改包。
 *
 * 帧格式(docs/vrhandle_协议逆向.md §12.1 终审定标):
 *   [0]=按键掩码 0xc0|bit0扳机(6DoF 保留, 本手柄未接线恒 0) bit1触摸板接触/按压
 *      bit2音量− bit3音量+ bit4Home bit5返回
 *   [1]=磁力计轴A(8bit)  [2..7]=accel xyz int16 LE(1g≈32650, FS=±1g 实测)
 *   [8..13]=磁力计 xyz int16 LE(★§14.8 终审=磁力计, 非陀螺; 历史注释"gyro"作废)
 *   [14]=磁力计轴B(8bit)  [15]=触X [16]=触Y(0..255, 抬手≈0.2-0.3s 后清零=(0,0)哨兵)
 *   [17]=电量%  [18..19]=BE16 帧时间戳(10µs tick, 50/100Hz 随连接参数)
 *
 * 姿态来源(任务定案「accel+mag 融合」): 倾斜=加计绝对解(低通 0.25), 航向=倾斜补偿磁罗盘
 *   (低通 0.25, 回绕感知)——手柄帧无角速度, 气鼠模式消费逐帧姿态差(禁伪造角速度)。
 *
 * 相对 GlassTheater 原版的裁剪(独立 APP 语境, 可观察行为不变):
 *   - 去 torsoFollow(指向投影专用; 本 APP 气鼠=逐帧增量, 触摸板=零姿态, 均不需要);
 *   - 去 AXIS_PRESET 轴向贴片(本 APP 手柄姿态只用于光标增量, 方向标定收敛到消费端翻转常量);
 *   - 去 CAL_LOG 标定日志/诊断快照静态写口/启动陀螺零偏采样([8..13] 非陀螺, 零偏无意义)。
 * 保留: 触摸节流(沿必发, 移动 25ms/~40Hz)/按键沿判定/电量直出/dt>=8ms 姿态门。
 * 禁 lambda; 无新增 public static 可变字段(全部状态在 ParserState 实例内)。
 */
public final class Ffb4FrameParser {
    private Ffb4FrameParser() { }

    private static final float TILT_ALPHA = 0.25f;   // 加计低通系数(照搬原版)
    private static final float MAG_ALPHA = 0.25f;    // 磁航向低通系数(照搬原版)

    /** 可变解析状态(实例字段; binder 线程写/主线程经 getTilt 读, volatile 语义保持) */
    public static class ParserState {
        /* 按键沿 + 帧间节拍 */
        int mPrevKeys = -1;                 // -1=尚未收到首帧(不做沿检测)
        long mPrevTs;

        /* 触摸板追踪 */
        int mPrevTouchX = -1, mPrevTouchY = -1;
        boolean mPrevTouchOn = false;
        long mLastTouchSent;

        /* 倾斜姿态(加计绝对, 度)+回正参考; binder 写/主线程读 → volatile */
        volatile float mTiltPitch, mTiltRoll;   // 绝对倾斜(度, 平滑后): pitch 抬头+, roll 右倾+
        volatile float mPitch0, mRoll0;         // 回正参考
        boolean mTiltInit;

        /* 磁偏航(倾斜补偿罗盘, 度) */
        volatile float mYawAbs;                 // 绝对磁航向(度, 平滑后)
        volatile float mYaw0;                   // 回正参考
        boolean mYawInit;
    }

    /** 单帧解析输出(调用方复用同一实例, 零逐帧堆分配) */
    public static class Out {
        int keysChanged;            // 按键变化位掩码(bit0..5)
        int keys;                   // 本帧新掩码(取 down 电平用)
        boolean hasTouch;           // 本帧有触摸事件(沿 或 移动且过 25ms 节流)
        int touchX, touchY;         // 0..255
        boolean touchContact;
        boolean hasBattery;
        int batteryPct = -1;
        boolean poseReady;          // 首帧 or dt>=8ms → 应发姿态回调

        void reset() {
            keysChanged = 0;
            keys = 0;
            hasTouch = false;
            touchX = 0; touchY = 0;
            touchContact = false;
            hasBattery = false;
            batteryPct = -1;
            poseReady = false;
        }
    }

    /** 解析一帧。短帧(<14B)/null 静默返回, 不崩。nowMs=调用方注入的 uptimeMillis。 */
    public static void parse(byte[] b, ParserState st, long nowMs, Out out) {
        if (b == null || b.length < 14) return;
        out.reset();
        int keys = b[0] & 0xFF;

        // 触摸板触点: [15]=X [16]=Y(0..255; 抬手后保持约 0.2-0.3s 清零, (0,0)=空闲哨兵)
        if (b.length >= 17) {
            int tx = b[15] & 0xFF;
            int ty = b[16] & 0xFF;
            boolean tc = (tx != 0 || ty != 0);            // 轻触判定 = 坐标流
            boolean contactChanged = tc != st.mPrevTouchOn;
            // v1.2 鼠标语义(≥1 单位即发, 微增量平滑): 原 GlassTheater 指针语义
            // (≥2 单位+25ms)每步 ≥24px@12px增益、上限 40Hz, 实测笔记本式拖动有台阶感
            boolean moved = Math.abs(tx - st.mPrevTouchX) >= 1
                    || Math.abs(ty - st.mPrevTouchY) >= 1;
            st.mPrevTouchX = tx;
            st.mPrevTouchY = ty;
            st.mPrevTouchOn = tc;
            if (contactChanged || moved) {
                if (contactChanged || nowMs - st.mLastTouchSent >= 12) {   // ~80Hz;沿必发
                    st.mLastTouchSent = nowMs;
                    out.hasTouch = true;
                    out.touchX = tx;
                    out.touchY = ty;
                    out.touchContact = tc;
                }
            }
        }

        // 电量%: 帧[17] 原始值直出(变化去重归调用方)
        if (b.length >= 18) {
            out.hasBattery = true;
            out.batteryPct = b[17] & 0xFF;
        }

        // 按键上升/下降沿(bit0扳机/1触摸板按压/2音量-/3音量+/4Home/5返回)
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

        // accel(g)。[8..13]=磁力计原始计数(仅磁航向用, 不换算角速度)
        float ax = le16(b, 2) / 32650f;
        float ay = le16(b, 4) / 32650f;
        float az = le16(b, 6) / 32650f;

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
                float mx = le16(b, 8);
                float my = le16(b, 10);
                float mz = le16(b, 12);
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
                    st.mYawAbs += MAG_ALPHA * d;
                }
            }
        }

        if (st.mPrevTs == 0) {
            st.mPrevTs = nowMs;   // 首帧: 确立节拍基准
            out.poseReady = true;
            return;
        }
        float dtMs = nowMs - st.mPrevTs;
        st.mPrevTs = nowMs;
        if (dtMs < 8f) return;   // <8ms 无新信息(触摸沿/按键沿已即时置位)

        out.poseReady = true;
    }

    private static short le16(byte[] b, int off) {
        return (short) ((b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8));
    }
}
