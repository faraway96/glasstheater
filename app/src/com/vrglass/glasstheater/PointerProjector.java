package com.vrglass.glasstheater;

/**
 * DEV-CMDPAD(A): 指针投影数学——VER-02 §2.4 标记的接缝,自 GlassService.handlePose 与
 * mGazeSink 原样搬移的纯静态函数(零行为变化:同输入同输出,黄金用例见 GyroProjectTest)。
 *
 * 职责(用户原话):「输入陀螺仪数据 转成 2d 位置坐标」——朝向输入 → 内容逻辑坐标指针。
 * 两条投影路径公式同源但输入语义不同,分列两法以免参数表混淆:
 *  - project:     手柄倾斜源(源=0):roll 驱动横向、pitch 驱动纵向(handlePose 原式);
 *                 PTR_INVERT_X/Y 方向反转开关随参传入。
 *  - projectGaze: 陀螺仪 yaw/pitch 源(源=2 手机陀螺仪 / CmdPad 命令陀螺):
 *                 yaw 驱动横向、pitch 驱动纵向,带灵敏度乘子(mGazeSink 原式)。
 *
 * 钳位: 屏边安全边距 EDGE=120(内容坐标),钳位后 120..S-120(=120..1480 @S=1600)——
 * 指向屏外时指针停在屏内边缘。
 *
 * 不进本类: One Euro 滤波与 60Hz 节流是时序状态,留在调用方(GlassService);
 * 调试欧拉角回显(mYaw/mPitch/mRoll)同上。
 * 禁 lambda / 无 android 依赖(JVM 可测) / 无任何可变静态字段(纯函数)。
 */
public final class PointerProjector {
    /** 屏边安全边距(内容坐标): 全部指针钳位统一 120..S-120 */
    public static final int EDGE = 120;

    private PointerProjector() { }

    /**
     * 手柄倾斜源投影(handlePose 原式逐字搬移):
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
     * 陀螺仪 yaw/pitch 源投影(mGazeSink 原式逐字搬移):
     *   fx = S/2 + yaw·k·sens(右转 → 右移);fy = S/2 − pitch·k·sens(抬头 → 上移)。
     * yawDeg/pitchDeg = 相对参考的欧拉角(度);sens 灵敏度乘子(缺省 1.0=原行为)。
     * out2 未钳位,由调用方钳位。
     */
    public static void projectGaze(float yawDeg, float pitchDeg, int contentS, float k,
                                   float sens, float[] out2) {
        out2[0] = contentS / 2f + yawDeg * k * sens;
        out2[1] = contentS / 2f - pitchDeg * k * sens;
    }

    /** 内容坐标钳位(EDGE 安全边距;与原 clampf(v,120,S-120) 同式同值) */
    public static float clampCoord(float v, int contentS) {
        float lo = EDGE, hi = contentS - EDGE;
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
