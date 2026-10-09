package com.vrglass.glasstheater;

/**
 * 指针投影数学——VER-02 §2.4 标记的接缝(DEV-CMDPAD(A) 自 GlassService 抽取;
 * DEV-POINT 按探索组 EXP-05 §A1.3/§A2.3 换切线透视模型并补方向/四元数纯函数)。
 *
 * 职责(用户原话):「输入陀螺仪数据 转成 2d 位置坐标」——朝向输入 → 内容逻辑坐标指针。
 * 路径分列:
 *  - project:         手柄倾斜源(源=0)2D 出口: roll 驱动横向、pitch 驱动纵向
 *                     (handlePose 原式, 倾斜摇杆语义, 本批未动, 黄金钉 G1..G6);
 *  - projectGaze:     yaw/pitch 源(源=2 手机陀螺仪 / CmdPad padgyro)**新默认=切线透视**
 *                     px=cx+f·tan(yaw)·sens, py=cy−f·tan(pitch)·sens(射线-平面求交 2D 特例,
 *                     修「越往边缘越追不上手」的线性欠射: 30° 欠 16%/39° 欠 26%, EXP-05 §A1.2);
 *  - projectGazeLinear: 旧线性角度缩放(原 mGazeSink 原式逐字保留, A/B 开关 projlin 档专用)。
 *
 * 钳位: 屏边安全边距 EDGE=120(内容坐标),钳位后 120..S-120(=120..1480 @S=1600)——
 * 指向屏外时指针停在屏内边缘(保留在调用方最后一步,几何纯净)。
 *
 * DEV-POINT 纯函数小族(全无状态, GyroProjectTest G7..G10 黄金钉):
 *  - fwdOfQuat/conjRotate/eulerOfDir: 2D 头系参考——世界系相对方向 conj(头Q) 变换到头框架
 *    (头动时指针在头固定的屏上钉住; 无 IMU 调用方退回世界系, EXP-05 §A1.3);
 *  - tiltToQuat: accel 倾斜+mag 航向 → 体轴四元数(解锁 3D 桌面手柄射线,
 *    与 getTilt 同语义同回正链, R(q)·(0,0,-1)=指向)。
 *
 * 不进本类: One Euro 滤波与 60Hz 节流是时序状态,留在调用方(GlassService);
 * 调试欧拉角回显(mYaw/mPitch/mRoll)同上。
 * 禁 lambda / 无 android 依赖(JVM 可测) / 无任何可变静态字段(纯函数)。
 */
public final class PointerProjector {
    /** 屏边安全边距(内容坐标): 全部指针钳位统一 120..S-120 */
    public static final int EDGE = 120;

    /**
     * DEV-POINT: 切线投影焦距(px) = (S/2)/tan(θ_h/2), θ_h=62°(巨幕水平角宽同参, EXP-05 §A1.2)
     * → f = 800/tan(31°) ≈ 1331.4px @S=1600。中心斜率 f·π/180 ≈ 23.2px/° 与旧 K=22 手感标定
     * 几乎重合(旧 K 即按中心手感调出),切换只改中高角度段(中心手感不变)。
     * 62° 语义: yaw=±31° 时指针恰落 0/1600 内容边(钳 120/1480),视野边界=钳位边界自洽。
     */
    public static final float FOCAL_PX = (float) (800.0 / Math.tan(Math.toRadians(31.0)));

    private PointerProjector() { }

    /**
     * 手柄倾斜源投影(handlePose 原式逐字搬移, DEV-POINT 未动):
     *   sx = invertX!=0 ? -1 : 1(作用于 roll);sy = invertY!=0 ? -1 : 1(作用于 pitch,
     *   2026-10-08 实测倾斜上下与十字相反,默认 invertY=1);
     *   fx = S/2 + roll·k(右倾 → 右移);fy = S/2 − pitch·k(俯仰 → 上下)。
     * pitchTilt/rollTilt = VrController.getTilt 原始度数(未乘反向系数)。
     * out2[0]=x(右+), out2[1]=y(下+);未钳位,由调用方 filter 后钳位(原序保留)。
     */
    public static void project(float pitchTilt, float rollTilt, int contentS, float k,
                               int invertX, int invertY, float[] out2) {
        float sx = invertX != 0 ? -1f : 1f;
        float sy = invertY != 0 ? -1f : 1f;
        float pitchDeg = pitchTilt * sy;    // 抬头+
        float rollDeg = rollTilt * sx;      // 右倾+
        out2[0] = contentS / 2f + rollDeg * k;    // 右倾 → 右移(滚转横向稳定)
        out2[1] = contentS / 2f - pitchDeg * k;   // 俯仰 → 上下
    }

    /**
     * DEV-POINT: yaw/pitch 源投影·新默认=切线透视(射线-平面求交 2D 特例, EXP-05 §A1.3):
     *   px = cx + f·tan(yaw)·sens;  py = cy − f·tan(pitch)·sens。
     * f = 焦距 px(FOCAL_PX);sens = **后置**像素乘子(灵敏度放求交之后,保几何纯净——
     * 「指哪打哪」的真值性,灵敏度不混入屏幕几何)。
     * 守卫: |θ| 钳 ±89.9°(tan 在 ±90° 发散;真值域 |θ|<89.9° 不受影响),
     * 出口仍由调用方钳 120..S-120。yawDeg 右转+ / pitchDeg 抬头+;out2 未钳位。
     */
    public static void projectGaze(float yawDeg, float pitchDeg, int contentS, float f,
                                   float sens, float[] out2) {
        out2[0] = contentS / 2f + f * tanClamped(yawDeg) * sens;
        out2[1] = contentS / 2f - f * tanClamped(pitchDeg) * sens;
    }

    /** 旧线性角度缩放(原 mGazeSink 原式逐字保留; A/B 开关 projlin 档专用, G10 黄金钉)。
     *  fx = S/2 + yaw·k·sens;fy = S/2 − pitch·k·sens。out2 未钳位。 */
    public static void projectGazeLinear(float yawDeg, float pitchDeg, int contentS, float k,
                                         float sens, float[] out2) {
        out2[0] = contentS / 2f + yawDeg * k * sens;
        out2[1] = contentS / 2f - pitchDeg * k * sens;
    }

    /** tan(θ°) 带 ±89.9° 守卫(近垂直发散护栏;θ 真值域内同 Math.tan 无差) */
    private static float tanClamped(float deg) {
        if (deg > 89.9f) deg = 89.9f;
        else if (deg < -89.9f) deg = -89.9f;
        return (float) Math.tan(Math.toRadians(deg));
    }

    /** 内容坐标钳位(EDGE 安全边距;与原 clampf(v,120,S-120) 同式同值) */
    public static float clampCoord(float v, int contentS) {
        float lo = EDGE, hi = contentS - EDGE;
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /* ---------------- DEV-POINT: 方向/四元数纯函数小族(全部无状态) ---------------- */

    /** 前向方向: out3 = R(q)·(0,0,−1)(GL: +X右 +Y上 −Z前; q={x,y,z,w}。展开式与
     *  PhoneGazeSource 前向欧拉同源)。 */
    public static void fwdOfQuat(float[] q, float[] out3) {
        float x = q[0], y = q[1], z = q[2], w = q[3];
        out3[0] = -2f * (x * z + w * y);
        out3[1] = -2f * (y * z - w * x);
        out3[2] = -(1f - 2f * (x * x + y * y));
    }

    /** 头系变换: v3 ← R(conj(q))·v3(原地改写)。q = 头系→世界系旋转({x,y,z,w});
     *  conj 取逆 ⟹ R(q)ᵀ·v = 世界方向在头框架的坐标。展开式结构与 desk.Ray.qRotVec 同源。 */
    public static void conjRotate(float[] q, float[] v3) {
        float x = -q[0], y = -q[1], z = -q[2], w = q[3];   // conj(q)
        float vx = v3[0], vy = v3[1], vz = v3[2];
        float tx = 2f * (y * vz - z * vy);
        float ty = 2f * (z * vx - x * vz);
        float tz = 2f * (x * vy - y * vx);
        v3[0] = vx + w * tx + (y * tz - z * ty);
        v3[1] = vy + w * ty + (z * tx - x * tz);
        v3[2] = vz + w * tz + (x * ty - y * tx);
    }

    /** 方向 → 欧拉(out2[0]=yaw° 右+, out2[1]=pitch° 抬头+; 与 PhoneGazeSource 前向欧拉同约定:
     *  yaw=atan2(dx,−dz), pitch=asin(dy)(钳 ±1))。 */
    public static void eulerOfDir(float[] d3, float[] out2) {
        out2[0] = (float) Math.toDegrees(Math.atan2(d3[0], -d3[2]));
        out2[1] = (float) Math.toDegrees(Math.asin(
                Math.max(-1f, Math.min(1f, d3[1]))));
    }

    /**
     * DEV-POINT(3D): 倾斜+磁航向 → 体轴四元数(GL 体轴 x右/y上/z后, 与 VrController.getTilt
     * 及 DeskScene 射线消费约定同数值系)。q = qy(−yaw) ⊗ qx(pitch) ⊗ qz(roll)
     * (先 roll 后 pitch 后 yaw;GL 右手系右手定则下「右转 yaw+ = 绕 Y 负向」故 Y 分量取 −yaw)。
     * 语义对齐: pitch 抬头+ / roll 右倾+ / yaw 磁航向右转+,均相对回正(度);
     * (0,0,0)→identity(回正即正前, 与 mPitch0/mYaw0 回正链天然兼容)。
     * 验证恒等式(G9 黄金钉): R(q)·(0,0,−1) = (sinψ·cosθ, sinθ, −cosψ·cosθ),roll 不改前向。
     */
    public static void tiltToQuat(float pitchDeg, float rollDeg, float yawDeg, float[] outQ4) {
        float hp = (float) Math.toRadians(pitchDeg) * 0.5f;   // 抬头+ 绕 +X
        float hr = (float) Math.toRadians(rollDeg) * 0.5f;    // 右倾+ 绕 +Z
        float hy = (float) Math.toRadians(yawDeg) * 0.5f;     // 右转+ 绕 −Y(取负)
        float cx = (float) Math.cos(hp), sx = (float) Math.sin(hp);
        float cz = (float) Math.cos(hr), sz = (float) Math.sin(hr);
        float cy = (float) Math.cos(hy), sy = (float) Math.sin(hy);
        // t = qy ⊗ qx,其中 qy=(0,−sy,0,cy), qx=(sx,0,0,cx)(哈密顿积展开)
        float tx = cy * sx, ty = -sy * cx, tz = sy * sx, tw = cy * cx;
        // q = t ⊗ qz,qz=(0,0,sz,cz)
        float qx = tx * cz + ty * sz;
        float qy = -tx * sz + ty * cz;
        float qz = tw * sz + tz * cz;
        float qw = tw * cz - tz * sz;
        float n = (float) Math.sqrt(qx * qx + qy * qy + qz * qz + qw * qw);
        if (n < 1e-9f) { outQ4[0] = 0; outQ4[1] = 0; outQ4[2] = 0; outQ4[3] = 1; return; }
        outQ4[0] = qx / n; outQ4[1] = qy / n; outQ4[2] = qz / n; outQ4[3] = qw / n;
    }
}
