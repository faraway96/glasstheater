package com.vrglass.hv32;

/**
 * 眼镜光学偏移（HelmetOffsetInfo）注入。
 *
 * 全链证据（libvrsdk.so 反汇编）：
 *   VRRenderWalleImpl::createTextureAndGeometry() @0x687fc
 *     → getHelmetOffsetInfo(16 字节出参) @0x67398
 *     → VrDistortionRender 构造(…, HelmetOffsetInfo 按值) @0x5f508
 *     → VrVBO::Init(HelmetOffsetInfo) @0x61b80
 *     → VrVBO::setDistortion(HelmetOffsetInfo) @0x61bc0
 *         c_i = 0.024f × 0.001d × f_i → 写进 VrDistortion+0x4c..0x58（参与建畸变网格）
 * 即这 16 字节**确实参与计算**（系数 2.4e-5，2048² 纹理上约 0.05~0.30 texel）。
 *
 * 厂商实现自身在无对端应答时把清零的缓冲原样吐回（真值靠 Mediator 消息回填），
 * 而 hwvr HID 子驱动只存在于华为内核 → 三星机上恒为全零。
 * 真值只能在华为机上从眼镜 HID 读（12d1:107e，report id=9，size=16）：
 *   <pre>00 00 80 3f | 00 00 a0 c0 | 00 00 80 bf | 00 00 c0 40</pre> = 1.0, -5.0, -1.0, 6.0
 * 因此把该真值作为默认行为注入。
 */
public final class HvHelmet {
    private HvHelmet() {
    }

    /** 华为机上从眼镜读到的真实光学偏移（4 个 float）。 */
    public static final float[] REAL = {1.0f, -5.0f, -1.0f, 6.0f};

    public static void load(String nativeLibraryDir) {
        System.load(nativeLibraryDir + "/libhvhelmet.so");
    }

    /** 安装 GOT 钩子。返回 0 = 成功，-1 dlopen 失败，-2 未找到 GOT 槽。 */
    public static native int nativeInstall();

    /**
     * 设定注入分量并开关。
     *
     * @param enable 0 = 关闭（走厂商原逻辑，用于 A/B 对照）；1 = 启用（默认）
     * @return 0 = 槽已挂钩；-1 = 槽未挂钩
     */
    public static native int nativeSetHelmetOffset(float a, float b, float c, float d, int enable);

    /** getHelmetOffsetInfo 被调用次数（>0 说明钩子挂对且厂商确实走这条链路）。 */
    public static native int nativeOffsetCalls();

    /** 当前是否启用注入（1/0）。 */
    public static native int nativeEnabled();
}
