package com.huawei.vrhandle;

/**
 * GlassTheater HV —— 华为 VR 位姿 JNI 桥（**类名/包名不可改**）。
 *
 * ⚠️⚠️ 关键约束（实证，2026-10-14）⚠️⚠️
 * 本类的**包名 + 类名必须逐字为 `com.huawei.vrhandle.VrPoseJni`**，
 * 因为 `libvrpose.so` 内**已实现同名 JNI 函数**（符号硬编码）：
 *
 *   Java_com_huawei_vrhandle_VrPoseJni_getHelmetPose
 *   Java_com_huawei_vrhandle_VrPoseJni_getPhonePose
 *   Java_com_huawei_vrhandle_VrPoseJni_getPhoneYaw
 *   Java_com_huawei_vrhandle_VrPoseJni_helmetPoseStart / helmetPoseStop
 *   Java_com_huawei_vrhandle_VrPoseJni_phonePoseStart  / phonePoseStop
 *
 * ⇒ **我们不需要写任何 JNI C 代码、不需要 NDK/CMake**：
 *    Java 侧声明同名类 + native 方法，`System.load` 之后即可直接调用。
 *    （这也解释了为何官方 `华为 VR 手柄` app 能用普通 app 形态跑通位姿链。）
 *
 * 来源：`华为VR 手柄 - v10.0.1.345` 的 `VrPoseJni.smali`（官方范例，逐字核对）。
 *
 * 加载顺序**必须严格**（官方 `<clinit>` 实证）：
 *   libMobileSensor → libWalleAlg → libWalleDev → libvrpose
 */
public final class VrPoseJni {

    private static final String TAG = "VrPoseJni";
    private static volatile boolean sLoaded;

    private VrPoseJni() { }

    /**
     * 按官方顺序加载四个库。
     *
     * @param libDir 库所在目录（APK 内为 applicationInfo.nativeLibraryDir；
     *               亦可为解压后的私有目录绝对路径）
     * @return 是否全部加载成功
     */
    public static synchronized boolean load(String libDir) {
        if (sLoaded) return true;
        String base = libDir.endsWith("/") ? libDir : (libDir + "/");
        String[] order = {
                "libMobileSensor.so",
                "libWalleAlg.so",
                "libWalleDev.so",
                "libvrpose.so",
        };
        try {
            for (int i = 0; i < order.length; i++) {
                System.load(base + order[i]);
                android.util.Log.i(TAG, "loaded " + order[i]);
            }
            sLoaded = true;
            return true;
        } catch (Throwable t) {
            android.util.Log.e(TAG, "load failed: " + t, t);
            return false;
        }
    }

    public static boolean isLoaded() { return sLoaded; }

    /* ---------------- native（由 libvrpose.so 实现，勿手写） ---------------- */

    /** 头显位姿。返回格式**待实测确认**（官方返回 float[]，元素含义未验证）。 */
    public static native float[] getHelmetPose();

    /** 手机位姿。 */
    public static native float[] getPhonePose();

    /** 手机偏航角（官方存在，语义待确认）。 */
    public static native float getPhoneYaw();

    public static native void helmetPoseStart();

    public static native void helmetPoseStop();

    public static native void phonePoseStart();

    public static native void phonePoseStop();
}
