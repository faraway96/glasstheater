package com.vrglass.hv;

import android.app.Activity;

/**
 * `hvrInit` 契约实测入口（`EXP-HVPORT-2` 的实测部分）。
 *
 * 为什么需要它：华为 `libvrsdk.so` 的 59 个 `hvr*` C API **没有任何 JNI 导出**，
 * Java 无法直接调用。本类经 `libhvprobe.so`（`hvapp/jni/hvprobe.c`）做
 * `dlopen` + `dlsym` 转发 —— 这是唯一入口。
 *
 * 契约（静态取证结论，待本实测确认）：
 *   {@code int hvrInit(jobject activity);}   单参数 = Activity 的 raw jobject
 *
 * 分两阶段，避免静默崩溃（VD3 原则「提示不代操作」）：
 *   ① {@link #nativeResolve()}  —— 只解析符号，安全；
 *   ② {@link #nativeCallHvrInit(Activity)} —— 真调用，**仅由 UI 按钮触发**。
 */
public final class Probe {

    private Probe() {}

    static {
        System.loadLibrary("hvprobe");
    }

    /** 与 `hvprobe.c` 的 `kSymbols[]` **顺序严格一致**（位序即数组下标）。 */
    public static final String[] SYM_NAMES = {
        "hvrInit",                    // bit 0
        "hvrDeinit",                  // bit 1
        "hvrRenderStart",             // bit 2
        "hvrRenderSubmitFrame",       // bit 3
        "hvrGetHelmetInfo",           // bit 4
        "hvrTrackingStart",           // bit 5
        "hvrTrackingGetPosture",      // bit 6
        "hvrTrackingSetOrientation",  // bit 7
        "hvrSetProperty",             // bit 8
        "hvrGetProperty"              // bit 9
    };

    /**
     * 阶段 ①：dlopen `libvrsdk.so` + 解析全部关心符号。
     *
     * @return ≥0 → 符号命中位掩码；<0 → 胶水内部错误码（-1001 dlopen 失败）
     */
    public static native int nativeResolve();

    /**
     * 阶段 ②：真调 `hvrInit(activity)`。
     *
     * @return `hvrInit` 原始返回码；<0 → 胶水错误（-1003 未解析 / -1004 activity 为空）
     */
    public static native int nativeCallHvrInit(Activity activity);

    /**
     * Route D 探针：注入自算姿态（四元数 `[x,y,z,w]`，库输出格式实证）。
     * ⚠️ 签名尚未实测，仅作后续探索用。
     */
    public static native int nativeSetOrientation(float x, float y, float z, float w);

    /**
     * 结构体布局探针①：`hvrInit` → `hvrGetHelmetInfo(&buf)` → 把 buf 以 hex 打到 logcat。
     * @return `hvrGetHelmetInfo` 返回码（<0 为胶水错误）
     */
    public static native int nativeProbeHelmet(Activity activity);

    /**
     * 结构体布局探针②：`hvrInit` → `hvrSwapChainGetDefaultParams(&buf)` → dump。
     * @return 该调用返回码
     */
    public static native int nativeProbeSwapchain(Activity activity);

    /**
     * 完整链路（P4 正题）：
     * `hvrInit` → `ANativeWindow_fromSurface(surface)` → `hvrRenderStart(window)`
     * → `hvrSwapChainCreate` → `GetImage` → `BeginRenderView`。
     *
     * @param surface 眼镜 display 上的 Surface（由 app 的 Presentation 提供 —— Android 权限模型要求）
     * @return 0 表示走通
     */
    public static native int nativeFullChain(Activity activity, android.view.Surface surface);

    /** 把位掩码翻译成可读清单（Java 侧做，避免手写 JNI 函数表）。 */
    public static String describeMask(int mask) {
        StringBuilder sb = new StringBuilder();
        int hit = 0;
        for (int i = 0; i < SYM_NAMES.length; i++) {
            boolean ok = (mask & (1 << i)) != 0;
            if (ok) hit++;
            sb.append(ok ? "  ✓ " : "  ✗ ").append(SYM_NAMES[i]).append('\n');
        }
        sb.append("  命中 ").append(hit).append("/").append(SYM_NAMES.length);
        return sb.toString();
    }

    /** 胶水错误码 → 文字。 */
    public static String describeError(int code) {
        switch (code) {
            case -1001: return "dlopen(\"libvrsdk.so\") 失败（库未加载或 soname 不可见）";
            case -1002: return "dlsym 全部失败";
            case -1003: return "hvrInit 尚未解析，请先执行阶段①";
            case -1004: return "activity 为空";
            case -1005: return "hvrTrackingSetOrientation 尚未解析";
            default:    return "未知胶水错误";
        }
    }
}
