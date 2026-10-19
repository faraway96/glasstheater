package com.huawei.hvr;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * GlassTheater HV —— `libHvrApi` 的宿主契约实现（**类名/包名/方法签名不可改**）。
 *
 * ⚠️⚠️ 关键约束（实证，2026-10-14）⚠️⚠️
 * `libHvrApi.so` 是**代理层**（其源码路径 `HvrApiProxy.cpp` 泄漏于 strings）：
 * 它 `dlopen` 真正的实现（`libvrsdk.so`）并把 55 个 `hvr*` API 转发过去。
 * 它的 `JNI_OnLoad` 会去找 **`com.huawei.hvr.LibUpdateClient`** 类，并调用：
 *
 *     public static String getVrSdkLibPath(Context ctx)   ← 询问 libvrsdk 路径
 *
 * 实证 strings：
 *     "Enter JNI_OnLoad"
 *     "Can not find class LibUpdateClient"
 *     "com/huawei/hvr/LibUpdateClient"
 *     "(Landroid/content/Context;)Ljava/lang/String;"
 *     "getVrSdkLibPath"
 *     "Can not find getVrSdkLibPath method"
 *
 * **官方实现有两条分支**（读 `华为VR/smali/com/huawei/hvr/LibUpdateClient.smali` 逐行得出）：
 *   ①「Full app」：`createPackageContext("com.huawei.hvrsdkserverapp")` → 其 nativeLibraryDir
 *   ②「Not full app」：走 `getApplicationInfo().nativeLibraryDir` / `getDir("SdkLibs")`
 * **本机无 `com.huawei.hvrsdkserverapp` ⇒ 我们走分支②（官方明确支持的形态）。**
 *
 * 本类只实现「分支②」的最小语义：返回我们自己的 native 库目录。
 * 其余方法（runUpdate/loadSo/NotifyEvent 等）libHvrApi 未必调用，
 * 但为稳妥提供同名骨架（幂等/安全）。
 */
public final class LibUpdateClient {

    private static final String TAG = "LibUpdateCall";

    private final Context mCtx;

    public LibUpdateClient(Context context) {
        mCtx = context;
        Log.i(TAG, "LibUpdateClient constructed");
    }

    /**
     * ★ `libHvrApi` 找的就是这个方法。
     * 返回包含 `libvrsdk.so` 的目录（我们的 nativeLibraryDir）。
     *
     * 官方分支②逻辑：本机无 `com.huawei.hvrsdkserverapp` 时用它自己的库目录。
     */
    public static String getVrSdkLibPath(Context context) {
        if (context == null) {
            Log.e(TAG, "App context is null");
            return null;
        }
        // 优先：APK 内 native 库目录（lib/arm64-v8a 解压后）
        String dir = null;
        try {
            dir = context.getApplicationInfo().nativeLibraryDir;
        } catch (Throwable t) {
            Log.e(TAG, "nativeLibraryDir failed: " + t);
        }
        // 兜底：自解压目录（getDir("SdkLibs")），并确保 libvrsdk.so 在其中
        if (!hasVrSdk(dir)) {
            String alt = ensureSdkLibsDir(context);
            if (hasVrSdk(alt)) {
                Log.i(TAG, "Not full app → SdkLibs dir: " + alt);
                return alt;
            }
        }
        Log.i(TAG, "Not full app → nativeLibraryDir: " + dir);
        return dir;
    }

    private static boolean hasVrSdk(String dir) {
        if (dir == null) return false;
        return new File(dir, "libvrsdk.so").exists();
    }

    /**
     * 把 APK 内 `lib/<abi>/libvrsdk.so` 解到 `getDir("SdkLibs")`。
     * （对应官方的 `unzipApk`；本机 nativeLibraryDir 若已可用则不会走到这。）
     */
    private static String ensureSdkLibsDir(Context context) {
        File out = context.getDir("SdkLibs", Context.MODE_PRIVATE);
        String abi = "arm64-v8a";
        try {
            String[] abis = android.os.Build.SUPPORTED_ABIS;
            if (abis != null && abis.length > 0) abi = abis[0];
        } catch (Throwable ignored) { }

        String entry = "lib/" + abi + "/libvrsdk.so";
        File dest = new File(out, "libvrsdk.so");
        if (dest.exists()) return out.getAbsolutePath();

        ZipFile zip = null;
        InputStream in = null;
        FileOutputStream fos = null;
        try {
            zip = new ZipFile(context.getApplicationInfo().sourceDir);
            ZipEntry ze = zip.getEntry(entry);
            if (ze == null) {
                Log.e(TAG, "entry not found: " + entry);
                return out.getAbsolutePath();
            }
            in = zip.getInputStream(ze);
            fos = new FileOutputStream(dest);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            Log.i(TAG, "extracted " + entry + " → " + dest);
        } catch (Throwable t) {
            Log.e(TAG, "unzipApk failed: " + t);
        } finally {
            try { if (fos != null) fos.close(); } catch (Throwable ignored) { }
            try { if (in != null) in.close(); } catch (Throwable ignored) { }
            try { if (zip != null) zip.close(); } catch (Throwable ignored) { }
        }
        return out.getAbsolutePath();
    }

    /* ---------------- 官方同名方法的骨架（libHvrApi 未必调用） ---------------- */

    /** 官方语义：SDK 自更新。我们不自更新，直接返回 true（幂等安全）。 */
    public boolean runUpdate() {
        Log.i(TAG, "runUpdate (no-op for GlassTheater HV)");
        return true;
    }

    /** 官方语义：加载一个 so。用 System.load 的绝对路径形态。 */
    public static void loadSo(String path) {
        try {
            System.load(path);
            Log.i(TAG, "loadSo ok: " + path);
        } catch (Throwable t) {
            Log.e(TAG, "loadSo failed: " + path, t);
        }
    }

    /** 官方语义：向 native 注册类/事件（libHvrApi 需要时才会调）。 */
    public static void loadClass(int type, Object obj) {
        Log.i(TAG, "loadClass type=" + type);
    }

    public static void NotifyEvent(int what, long a, long b) {
        Log.i(TAG, "NotifyEvent what=" + what + " a=" + a + " b=" + b);
    }
}
