package com.vrglass.hv32;

/**
 * A+ 方案：把 vsync 心跳喂给华为运行时的 JNI 门面。
 *
 * 后面接的是 libhvsync.so —— 它 dlopen("libvrsdk.so") 并解析
 * HVR::setVsync(int64,int64)，最终写进 VRRenderVsync 的「最近 vsync 时间戳」，
 * 让 VRRenderWalleImpl::ThreadLoop 的 isVsyncWorking() 变真、开始产帧。
 */
public final class HvSyncNative {
    private HvSyncNative() {
    }

    /** 加载垫片（须在 libvrsdk.so 已加载之后调用，虽然 dlopen 自己也能加载）。 */
    public static void load(String nativeLibraryDir) {
        System.load(nativeLibraryDir + "/libhvsync.so");
    }

    /** 解析 HVR::setVsync。返回 0 = 成功，负数见 hvsync.c 注释。 */
    public static native int nativeInit();

    /**
     * 把 bionic 的 fdsan 错误级别从 FATAL 降到 WARN_ALWAYS。
     *
     * 必须的：华为栈的 EGL 原生围栏（sync_file）会占住 fd 0，Adreno 驱动随后
     * close(fd 0)，bionic fdsan 认为「fd 0 必须无主」→ 渲染线程直接 SIGABRT。
     * 走 android_fdsan_set_error_level()（API 30+ 公开 NDK API）降级，
     * 属于第三方库违规的官方处置方式。
     */
    public static native int nativeRelaxFdsan();

    /**
     * 喂一次 vsync 心跳。
     *
     * @param timestampNs 单调时钟时间戳（与 ClockTime::GetNanos 同域，Android 上是
     *                    CLOCK_MONOTONIC）。必须非微小值，否则运行时会走「重置」分支。
     * @param periodNs    vsync 周期，与 timestamp 同单位；运行时用它把两次间隔换算成帧数。
     */
    public static native void nativePushVsync(long timestampNs, long periodNs);

    // ══ 厂商姿态注入 API（hvrTracking*，见 jni/hvsync.c 注释）══
    /** hvrTrackingIsAvailable()；<0 表示符号未解析。 */
    public static native int nativeTrackAvailable();

    /** hvrTrackingStart()。 */
    public static native int nativeTrackStart();

    /** hvrTrackingStop()。 */
    public static native int nativeTrackStop();

    /** hvrTrackingSetOrientation(float[4] = x,y,z,w)：把姿态交回运行时 tracking 对象。 */
    public static native int nativeTrackSetOrientation(float x, float y, float z, float w);

    /** hvrTrackingResetYaw()：厂商自己的回正入口（厂商姿态模式下唯一有效的"回正"）。 */
    public static native int nativeTrackResetYaw();

    /** hvrTrackingSetPosition(float[3])。 */
    public static native int nativeTrackSetPosition(float x, float y, float z);

    /** hvrTrackingGetPosture()：结果落在 nativeTrackOut(i)。 */
    public static native int nativeTrackGetPosture();

    /** 读回上一次 nativeTrackGetPosture 的第 i 个 float（0..7）。 */
    public static native float nativeTrackOut(int i);

    // ══ 补最后一步：厂商 hvrInit(Activity) ══
    // hvrTrackingStart 内部第一件事是查 libvrsdk 里那个 bool（HvrApi.cpp:432 "Not initialized"），
    // 而唯一把它置 1 的就是 hvrInit。我们走的是 NativeLib.init → libxr_renderer 的 Xr 通道，
    // 这个 C 门面从未被调用 ⇒ 门恒关 ⇒ 厂商 tracking 永远 begin 不了。
    /** 读 hvrTrackingStart 的门：0=未初始化 1=已初始化；<0 = 取不到。 */
    public static native int nativeHvrInitFlag();

    /** 调厂商 hvrInit(activity)。activity 必须是 Activity 的 jobject（原样转交）。 */
    public static native int nativeHvrInit(Object activity);

    /** 再查一次门（hvrInit 内部就改它）。 */
    public static native int nativeHvrInited();
}
