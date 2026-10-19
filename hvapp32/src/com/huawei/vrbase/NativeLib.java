package com.huawei.vrbase;

import android.content.Context;
import android.view.Surface;

import com.huawei.vrbase.data.Pose;

import java.io.File;

/**
 * 复刻自 apk_work/vscreen 的 com.huawei.vrbase.NativeLib（jadx 反编译）。
 * 与原版差异：去掉 androidx 注解与 g0 日志依赖；loadSo 增加显式依赖预加载。
 *
 * libxr_renderer.so 的 JNI 符号是动态查找（Java_com_huawei_vrbase_NativeLib_*），
 * 因此本类的**包名 / 类名 / 方法名 / 签名必须逐字一致**。
 */
public class NativeLib {
    public static final int FRAME_PREPARE_RESULT_NOT_READY = 0;
    public static final int FRAME_PREPARE_RESULT_QUIT = -1;
    public static final int FRAME_PREPARE_RESULT_READY = 1;
    public static final int RENDER_TYPE_SINGLE_EYE = 1;
    public static final int RENDER_TYPE_VR_DEFAULT = 0;
    public static final int SIDE_LEFT = 0;
    public static final int SIDE_RIGHT = 1;
    public static final String SO_PATH = "libxr_renderer.so";
    private static final String TAG = "NativeLib";

    private NativeLib() {
    }

    public static native boolean exitNativeEnv();

    public static native void getHandlePose(Pose pose);

    public static native int init(Context context, Surface surface, int renderType, int size);

    public static native boolean isHandleAlive();

    public static native boolean isPhoneController();

    public static native void jumpVrLauncher();

    /** 按依赖序显式预加载：保证 libxr_loader 的 dlopen("libvrsdk.so") 命中同一份。 */
    private static final String[] PRELOAD = {
            "libc++_shared.so",
            "libyuv.so",
            "libvrpose.so",
            "libipcclient.so",
            "libvrsdk.so",
            "libvrunityplugin.so",
            "libWalleDev.so",
            "libMobileSensor.so",
            "libWalleAlg.so",
            "libipcserver.so",
            "libHVRSDKServerApp.so",
            "libxr_loader.so",
    };

    public static String loadSo(Context context) {
        String dir = context.getApplicationInfo().nativeLibraryDir;
        String path = dir + File.separator + SO_PATH;
        StringBuilder sb = new StringBuilder();
        for (String name : PRELOAD) {
            try {
                System.load(dir + File.separator + name);
                sb.append("+").append(name).append(' ');
            } catch (Throwable t) {
                sb.append("!").append(name).append('(').append(t.getClass().getSimpleName())
                        .append(':').append(t.getMessage()).append(") ");
            }
        }
        System.load(path);
        sb.append("+").append(SO_PATH);
        return sb.toString();
    }

    public static native void pollHandleEvent(HandleEvent handleEvent);

    public static native void prepareFrame();

    public static native void prepareSwapchain(Pose pose, float[] viewMatrix, float[] projMatrix, int eye);

    public static native int processSdkEvents();

    public static native void releaseSwapchain(int eye);

    public static native void requestExit(boolean exit);

    public static native void resetHandle(int side);

    public static native void resetHelmet();

    public static native void submitFrame();

    public static native boolean supportMultiview();
}
