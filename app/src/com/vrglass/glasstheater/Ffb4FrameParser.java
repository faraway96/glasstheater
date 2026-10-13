package com.vrglass.glasstheater;

/**
 * DEV-T2: FFB4 20 字节手柄帧解析器(自 VrController.onFrame 抽取, 零行为变化)。
 *
 * 帧格式(V3 活体实验定标, 与 VrController 头注同源; [8..13] 语义以 docs/优化清单 §0 定案为准):
 *   [0]=按键掩码 0xc0|bit0扳机 bit1触摸接触 bit2音量− bit3音量+ bit4Home bit5返回
 *   [1]=帧序号(磁力计辅助轴)  [2..7]=accel xyz int16 LE(1g≈32650, ±1g 会饱和)
 *   [8..13]=mag xyz int16 LE(三轴磁力计, 直出未标定)
 *   [14]=磁力计辅助轴(未知噪声)  [15]=触X  [16]=触Y(0..255, 抬手=(0,0)哨兵)
 *   [17]=电量%  [18..19]=BE16 帧计数(tick=10.04µs, 本文件 T2 用作 dt 唯一时间源)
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
    /* DEV-HANDLE-1 T3: BIAS_FRAMES/BIAS_MOVE_LSB 与 mBias* 家族已退役——[8..13] 实为三轴
     * 磁力计(非陀螺, docs/优化清单 §0 定案), 「静止零偏」扣的是磁场投影, 且扣减结果无任何
     * 消费者(倾斜链只吃 accel)。详见 docs/pm/reports/开发组_DEV-HANDLE-1_20261013.md T3 节。 */

    /* DEV-HANDLE-1 T2: 帧计数 dt 常量(优化清单 §1.3 定标, 100/50Hz 同一公式覆盖, 无帧率分支) */
    private static final float TICK_MS = 0.01004f;   // [18..19] 计数 tick=10.04µs → ms
    private static final float DT_MIN_MS = 1f;       // dt 钳位下限(计数重复/回绕抖动不出 0/负 dt)
    private static final float DT_MAX_MS = 100f;     // dt 钳位上限(断流后首帧不放大姿态步长)
    private static final int   CNT_WRAP_MAX = 16384; // 丢帧保护阈: |tick 差|>此=断流, 丢本帧对

    /** 可变解析状态(原 VrController 实例字段原样收编;跨线程读写语义不变):
     *  触摸板追踪态 / 按键沿参考 / 倾斜+磁航向姿态(volatile 六字段=binder 写/主线程读)。 */
    public static class ParserState {
        /* 按键沿 + 帧间 dt(原 mPrevKeys/mPrevTs) */
        int mPrevKeys = -1;                 // -1=尚未收到首帧(不做沿检测)
        long mPrevTs;                       // uptimeMs 基准(T2 后仅作: 重置哨兵 + <20B 短帧 dt 回退源;
                                            //  真实 20B 帧的 dt 改由帧计数给出, 触摸节流仍用 nowMs)

        /* DEV-HANDLE-1 T2: 帧计数 dt 态。[18..19] u16 BE, tick=10.04µs;
         * mPrevCnt=-1=尚未立基准(新会话首帧只立基准不出 dt);
         * mDtTicks=0 表示「本帧对不出有效 dt」=新会话首帧/丢帧对(|差|>16384)/计数重复;
         * 为负=计数回退(BLE 重排抖动), 钳到 DT_MIN_MS 拦截。 */
        int mPrevCnt = -1;
        int mDtTicks;

        /* 触摸板追踪(原 mPrevTouchX/Y/On/mLastTouchSent) */
        int mPrevTouchX = -1, mPrevTouchY = -1;
        boolean mPrevTouchOn = false;
        long mLastTouchSent;

        /* (DEV-HANDLE-1 T3 退役)原「启动静态零偏」mBias* 七字段已删: [8..13]=磁力计,
         *  零偏语义不成立且扣减值无消费者(优化清单 §1.1 / DEV-T2 抽取报告 §7.6)。 */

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
        /* (DEV-HANDLE-1 T3 退役)原 biasJustDone 零偏完成沿已删, 同上语义不成立。 */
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

        // (DEV-HANDLE-1 T2)帧计数 [18..19] u16 BE → 帧间 dt(≥20B 帧唯一时间源)。
        // 16bit 圆环差 + 回绕 fold(±65536 归到 [-32768,32767]);|差|>16384 tick=断流(丢帧保护):
        // 本帧对仅重立基准不出 dt(姿态与 torsoFollow 一并被 0-dt 门拦下), 次帧自然恢复。
        // 100/50Hz 同一公式覆盖(996/2002 tick), 不做帧率分支(优化清单 §1.3"自适应"仅指理解帧率)。
        boolean hasCnt = b.length >= 20;
        int cnt = 0;
        if (hasCnt) {
            cnt = ((b[18] & 0xFF) << 8) | (b[19] & 0xFF);
            if (st.mPrevCnt < 0) {
                st.mDtTicks = 0;                            // 新会话首帧: 只立基准不出 dt
            } else {
                int d = (cnt - st.mPrevCnt) & 0xFFFF;       // 16bit 圆环差(回绕序列 65530→2 ⇒ 8)
                if (d > 32767) d -= 65536;                  // fold → [-32768, 32767]
                st.mDtTicks = (d > CNT_WRAP_MAX || d < -CNT_WRAP_MAX) ? 0 : d;
            }
            st.mPrevCnt = cnt;
        } else {
            st.mDtTicks = 0;                                // <20B 畸形帧: 无计数, dt 门回退 uptimeMs
        }

        // accel(g);[8..13] 按 rad/s 量程换算(名字遗留, 实测=磁力计原始计数, 见下方诊断快照注)
        float ax = le16(b, 2) / VrController.ACCEL_LSB_PER_G;
        float ay = le16(b, 4) / VrController.ACCEL_LSB_PER_G;
        float az = le16(b, 6) / VrController.ACCEL_LSB_PER_G;
        float k = VrController.GYRO_DPS_PER_LSB * (float) Math.PI / 180f;
        float gx = le16(b, 8) * k;
        float gy = le16(b, 10) * k;
        float gz = le16(b, 12) * k;
        if (VrController.CAL_LOG) {
            out.calLog = "ts=" + cnt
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

        // 诊断快照([8..13] 原始计数换算): 定案=三轴磁力计而非陀螺(docs/优化清单 §0 数据事实
        // 基础: 磁铁静止实验/积分∝时间/姿态相关均值三重证据);sGyroDps 字段名遗留不改
        // (改名扩散到测试页/诊断 UI, 收益低), 语义=磁力计原始计数×量程换算。
        VrController.sGyroDps[0] = gx * RAD2DEG;
        VrController.sGyroDps[1] = gy * RAD2DEG;
        VrController.sGyroDps[2] = gz * RAD2DEG;
        VrController.sAccelG[0] = ax;
        VrController.sAccelG[1] = ay;
        VrController.sAccelG[2] = az;
        /* (DEV-HANDLE-1 T3 退役)原「启动静态零偏采样 + gx/gy/gz 扣减」段(旧 :177-200)整段删除:
         *  [8..13] 实为三轴磁力计, 「陀螺零偏」语义不成立;扣减产物无任何消费者(倾斜链只吃 accel,
         *  磁航向 :227-229 用 le16 原始直出)——纯死代码。删除前后同帧序列姿态输出逐位一致
         *  (回归钉 F10, 对照基线 md5 092f919b9aca804153355ac134bd709b)。 */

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
            // 磁偏航(DEV-HANDLE-1 T1): up 由平滑倾斜重建(本帧 mTiltPitch/mTiltRoll 已在上方低通
            // 更新, 此处消费的是本帧更新后的平滑值——时序自查 ✓), 运动加速度不再直进航向。
            // 公式来源=任务书定式(直接实现): 与 roll=atan2(axn,-ayn)/pitch=-atan2(azn,hypot)
            // 约定自洽(静止纯加计帧的重建值=旧 axn/ayn/azn 式, 既有钉不变);uy 取负与
            // 优化清单 §1.2 的唯一差异(清单式会 yaw 左右镜像, PM 已验算排除)。
            float pr = (float) Math.toRadians(st.mTiltRoll);
            float pp = (float) Math.toRadians(st.mTiltPitch);
            float cp = (float) Math.cos(pp);
            float ux =  cp * (float) Math.sin(pr);
            float uy = -cp * (float) Math.cos(pr);
            float uz = -(float) Math.sin(pp);
            // east = up×(0,0,-1) = (-uy, ux, 0); north = east×up
            float ex = -uy, ey = ux;
            float en = (float) Math.sqrt(ex * ex + ey * ey);
            if (en > 0.05f) {   // 重建后 en=|cos(pitch)|, 门限语义保留
                ex /= en; ey /= en;
                float nx = ey * uz, ny = -ex * uz, nz = ex * uy - ey * ux;   // east×up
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
        // 首帧判定=旧哨兵 mPrevTs==0(重置点三处与旧实现一致);<20B 帧不立计数基准,
        // 计数基准由首个 ≥20B 帧确立(mPrevCnt<0 → 只立基准不出 dt)。
        if (st.mPrevTs == 0) {
            // 首帧:确立回正参考(恒等通知路径, 与旧实现一致)
            st.mPrevTs = nowMs;
            out.poseReady = true;
            return;
        }
        // 帧间 dt: ≥20B 帧唯一时间源=帧计数×10.04µs(uptimeMs 抖动不再进姿态链, T2 单测④);
        // 0-dt(断流对/重复计数)不出姿态。<20B 畸形帧无计数 → 走旧 uptimeMs 语义(姿态照走,
        // 保 F5「16B 姿态照走」钉; 真实 20B 流不会走到此回退)。
        float dtMs;
        if (hasCnt) {
            if (st.mDtTicks == 0) return;   // 断流丢帧对/重复计数: 本帧不出姿态, 次帧恢复
            dtMs = st.mDtTicks * TICK_MS;
        } else {
            dtMs = nowMs - st.mPrevTs;
        }
        st.mPrevTs = nowMs;                 // 短帧回退源 + 重置哨兵(VrController 重置点已同步 mPrevCnt)
        if (dtMs < DT_MIN_MS) dtMs = DT_MIN_MS;   // 钳位 [1,100]ms(清单 §1.3;>16384 tick 已丢对)
        if (dtMs > DT_MAX_MS) dtMs = DT_MAX_MS;
        // <8ms 窄门(旧门语义对齐): 50Hz 帧距 20.1ms 通过;计数域重复帧已被 0-dt 拦截,
        // 此门继续拦「错拍但计数正常」的 <8ms 帧(与旧 uptime 门行为对齐)。
        if (dtMs < 8f) return;

        out.poseReady = true;    // 姿态经 getTilt 静态快照传递
    }

    /** 躯干跟随软回正: 参考角按角速度分档缓移(仅指向模式; 触摸拖动不受影响)。
     *  自 VrController.torsoFollow 原样搬运, 旋钮仍读 VrController 静态口。
     *  (DEV-HANDLE-1 T2)dt 同源同改: 计数 dt(TICK_MS·mDtTicks, 已钳 [1,100]ms);
     *  0-dt 帧(首帧/断流对/重复计数)在入口直接短路, 角速度分母不劣化。 */
    private static void torsoFollow(ParserState st, long nowMs) {
        if (!VrController.TORSO_FOLLOW || !st.mTiltInit || VrController.getPointerSrc() != 0) return;
        if (st.mDtTicks == 0) return;
        float dtS = st.mDtTicks * TICK_MS * 1e-3f;
        if (dtS < 0.001f || dtS > 0.5f) return;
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
