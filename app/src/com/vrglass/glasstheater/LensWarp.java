package com.vrglass.glasstheater;

/**
 * DEV-DISTORT: 镜片畸变预校正参数中枢。
 * 形态=ImuReader 旋钮同款「静态宿主」(cmd 总线/诊断页/GL 渲染线程三方同源读 volatile);
 * 不往 VrGlRenderer 加 public static 可变字段(尊重 DEV-T1 刹车令)。写者只有 UI/cmd 线程(低频),
 * 读者 GL 渲染线程——volatile float/boolean 无撕裂, 与 AttitudeSolver.MIRROR 同模式。
 *
 * 模型(映射假设, 详见开发组_DEV-DISTORT 报告§2):
 *   径向多项式  s(r) = k0 + k1·r² + k2·r⁴ + k3·r⁶ ,  r = |ndc - 中心| (眼视口归一坐标)。
 *   上屏内容在 warp 顶点着色器按 s(r)/s(R) 预扭曲采样(R=该眼内容角点半径, 边角钉住→不扩 FOV、
 *   不动投影矩阵), 与 CV10 镜片的 pincushion 放大抵消。
 * 默认 k = Hmd.dll 11.0.0.105 出厂 distortion[0.9857, 0.3807, -0.5079, 0.5304](EXP-04 §1,
 * 两版交叉验证、无调用方覆盖), 按「四系数↔四幂次」直接映射; 精确幂次未还原(EXP-04 诚实声明),
 * 若映射有偏, 用 cmd distgrid 镜上对照网格 + distk 自标定纠偏。
 */
public final class LensWarp {
    /** 预校正总开关: 默认关。off=VrGlRenderer 走原 drawEye3d 路径, 与旧版逐位一致。 */
    private static volatile boolean sOn = false;
    /** 镜上对照网格(诊断/自标定): 上半=未校正原始格, 下半=预扭曲格。开时独占画面。 */
    private static volatile boolean sGrid = false;
    private static volatile float sK0 = 0.9857f;    // Hmd.dll 出厂值(EXP-04 §1, 2026-10-09)
    private static volatile float sK1 = 0.3807f;
    private static volatile float sK2 = -0.5079f;
    private static volatile float sK3 = 0.5304f;
    /** 畸变中心偏移(ndc, 0,0=视口正中; 镜片光轴偏时可调)。 */
    private static volatile float sCx = 0f, sCy = 0f;

    /* ---- 色散(色差预校正, docs/眼镜硬件既定事实-可移植参数.md §四) ----
     * 镜片对 R/G/B 折射率不同 → 边缘红蓝分离。预校正 = R/B 通道在 G 基准畸变多项式上
     * 各加一段偏移(色散 4 系数, 分通道增量), 让三色光经镜片折射后重新汇聚。
     * 原厂值(华为机上读回): -0.003002, -0.007897, 0.005604, 0.007792。
     * 默认关(零回归): off = 单通道采样, 逐位同旧。 */
    private static volatile boolean sDispersion = false;
    private static volatile float sD0 = -0.003002f, sD1 = -0.007897f, sD2 = 0.005604f, sD3 = 0.007792f;

    private LensWarp() { }

    /* ---- 只读(GL 渲染线程每帧调用, 必须零分配零锁) ---- */
    public static boolean enabled() { return sOn; }
    public static boolean grid() { return sGrid; }
    public static boolean dispersion() { return sDispersion; }
    public static float k0() { return sK0; }
    public static float k1() { return sK1; }
    public static float k2() { return sK2; }
    public static float k3() { return sK3; }
    public static float cx() { return sCx; }
    public static float cy() { return sCy; }
    public static float d0() { return sD0; }
    public static float d1() { return sD1; }
    public static float d2() { return sD2; }
    public static float d3() { return sD3; }

    /* ---- 写(cmd 总线/诊断页, 低频) ---- */
    public static void setEnabled(boolean on) { sOn = on; if (on) sGrid = false; }
    public static void setGrid(boolean g) { sGrid = g; }
    public static void setDispersion(boolean on) { sDispersion = on; }
    public static void setK(float k0, float k1, float k2, float k3) {
        sK0 = k0; sK1 = k1; sK2 = k2; sK3 = k3;
    }
    public static void setCenter(float cx, float cy) { sCx = cx; sCy = cy; }
    /** 恢复 Hmd.dll 出厂四参数 + 正中(开关态不动)。 */
    public static void resetFactory() {
        sK0 = 0.9857f; sK1 = 0.3807f; sK2 = -0.5079f; sK3 = 0.5304f;
        sCx = 0f; sCy = 0f;
    }
    /** 一行状态(cmd toast / 诊断页回显)。 */
    public static String state() {
        return String.format("畸变[%s 网格%s 色散%s k=%.4f,%.4f,%.4f,%.4f c=%.2f,%.2f]",
                sOn ? "开" : "关", sGrid ? "开" : "关", sDispersion ? "开" : "关",
                sK0, sK1, sK2, sK3, sCx, sCy);
    }
}
