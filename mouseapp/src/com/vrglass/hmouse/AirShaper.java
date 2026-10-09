package com.vrglass.hmouse;

/**
 * APP-MOUSE1: 气鼠整形链 —— 照搬探索组 EXP-07 §1.1 字节码级还原的竞品「副屏·阿西西」
 * AirMouseController 相对增量链(黄金参数, 逐位一致):
 *
 *   dNorm   = Δangle(rad) / 0.34            (满幅角 0.34rad ≈ 19.5° = 半屏行程)
 *   smoothed += (dNorm − smoothed) × 0.34   (EMA α=0.34, 50Hz 时 τ≈59ms)
 *   shaped(s) = |s| ≤ 0.012 ? 0             (死区, 归一化域)
 *             : sign(s)·clamp((|s|−0.012)/0.988, 0, 1)
 *   out     = clamp(shaped, −1, 1) → ×半屏宽(高) × 速度档 {0.85,0.93,1.0,1.12,1.25}
 *
 * 与 GlassTheater GazeShaper(DEV-AXIS 批)的差异(诚实标注): GazeShaper 在「绝对位置域」
 * 且顺序为 死区→EMA→限幅;本类是 EXP-07 原生「帧间角差 delta 相对域」, 顺序 EMA→死区→限幅
 * (与任务书链式一致: Δangle→÷0.34rad→EMA(0.34)→死区0.012→限幅±1)。
 * 输入=手柄逐帧姿态差(rad)——帧内无角速度, 由消费端 getTilt 帧间差得到, 禁伪造角速度。
 * 纯函数核零 android 依赖;禁 lambda / 无静态可变字段。
 */
final class AirShaper {
    /** 满幅角(rad): 19.5° 手腕摆动 = 光标扫过半屏 */
    static final float FULL_ANGLE_RAD = 0.34f;
    /** EMA 平滑系数 */
    static final float EMA_ALPHA = 0.34f;
    /** 死区(归一化域, ≈0.4% 满幅) */
    static final float DEADZONE = 0.012f;

    private float mSmX, mSmY;   // EMA 状态(归一化域)

    /** 归零(回正/模式切换/断连时刻调用) */
    void reset() {
        mSmX = 0f;
        mSmY = 0f;
    }

    /** 逐步整形: in=帧间姿态差(rad);out2[0/1]=限幅输出(±1)。零堆分配(out 由调用方持有)。 */
    void step(float dRadX, float dRadY, float[] out2) {
        mSmX += (dRadX / FULL_ANGLE_RAD - mSmX) * EMA_ALPHA;
        mSmY += (dRadY / FULL_ANGLE_RAD - mSmY) * EMA_ALPHA;
        out2[0] = clamp1(deadzoneRescale(mSmX));
        out2[1] = clamp1(deadzoneRescale(mSmY));
    }

    /** 阿西西 shaped 原式(静态纯函数): |s|≤dz→0;否则 sign·clamp((|s|−dz)/(1−dz),0,1) */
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
