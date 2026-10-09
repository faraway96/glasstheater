package com.vrglass.glasstheater;

/**
 * DEV-AXIS: 模拟·指针(T4/SRC=2)阿西西整形链——死区 0.012 → EMA α=0.34 → 限幅 ±1。
 * 参数照抄竞品「副屏·阿西西」v1.1.9 AirMouseController(探索组 EXP-07 §1.1 字节码级还原):
 *   shaped(s) = |s| ≤ 0.012 ? 0 : sign(s)·clamp((|s|−0.012)/0.988, 0, 1);smoothed += (d−smoothed)×0.34。
 * 作用域(任务定案): 叠加在切线投影之后、归一化域(n=像素偏移/f, ±1=半屏行程),
 *   仅 GlassService.mGazeSink 手机陀螺仪路径;CmdPad padgyro 测试驱动不整形
 *   (单发命令需直达落点, 免 EMA 拖尾: 单命令一步只走 α=34% 即停)。
 * 与阿西西原链的差异(诚实标注): 原链在「帧间角差 delta」相对域(EMA 在死区前);
 *   本链在绝对位置域按任务书顺序 死区→EMA→限幅——死区=中心静默带(0.012·f≈16px@f=1331),
 *   EMA=固定 α 低通(~60Hz 时时间常数≈49ms), 限幅=满幅护栏(sens>1 时 tan 可超 ±1)。
 * 纯函数核零 android 依赖(JVM 可测);禁 lambda / 无静态可变字段。
 */
final class GazeShaper {
    /** 阿西西死区(归一化域, ≈0.4% 满幅) */
    static final float DEADZONE = 0.012f;
    /** 阿西西 EMA 平滑系数 */
    static final float EMA_ALPHA = 0.34f;

    private float mSmX, mSmY;                        // EMA 状态(±1 域)

    /** 归零(源启动/回正时刻调用, 与 OneEuro.reset 同拍) */
    void reset() {
        mSmX = 0f;
        mSmY = 0f;
    }

    /** 逐步整形: in=归一化切线偏移(投影后);out2[0/1]=限幅输出(±1)。
     *  顺序=死区(含满幅重标定)→EMA→限幅。零堆分配(out 由调用方持有)。 */
    void step(float nx, float ny, float[] out2) {
        mSmX += (deadzoneRescale(nx) - mSmX) * EMA_ALPHA;
        mSmY += (deadzoneRescale(ny) - mSmY) * EMA_ALPHA;
        out2[0] = clamp1(mSmX);
        out2[1] = clamp1(mSmY);
    }

    /** 阿西西 shaped 原式(静态纯函数, 测试直驱): |s|≤dz→0;否则 sign·clamp((|s|−dz)/(1−dz),0,1) */
    static float deadzoneRescale(float s) {
        float a = s < 0f ? -s : s;
        if (a <= DEADZONE) return 0f;
        float v = (a - DEADZONE) / (1f - DEADZONE);
        if (v > 1f) v = 1f;
        return s < 0f ? -v : v;
    }

    private static float clamp1(float v) {
        return v > 1f ? 1f : (v < -1f ? -1f : v);
    }
}
