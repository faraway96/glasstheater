package com.vrglass.hv;

import android.app.Activity;
import android.app.Presentation;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.huawei.vrhandle.VrPoseJni;

/**
 * GlassTheater HV —— 华为库移植验证 app（**独立于产品主线**）。
 *
 * 阶段目标（见 `docs/pm/design/DES-12_华为库移植独立App方案.md`）：
 *   P1：4 库打包 + 按序 System.load + JNI 桥          ← 本 Activity 验证
 *   P2：`IMUData`/`VrPosture` 结构体布局（未做）
 *   P3：眼镜 IMU → putImuData 适配（未做）
 *
 * **本版只做 P1**：验证「4 库能否加载 + JNI 能否绑上 + 位姿链能否启动」。
 * 不做渲染、不做 6DoF、不接 IMU（那是 P2/P3）。
 *
 * 纪律：**不改产品主线代码**；本 app 自成一体（独立包名/构建/签名）。
 */
public class MainActivity extends Activity {

    private static final String TAG = "GT-HV";
    private static final long POLL_MS = 500L;

    private TextView mLog;
    private Button mProbeBtn;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final StringBuilder mBuf = new StringBuilder();

    private long mPoseCount;

    private final Runnable mPoll = new Runnable() {
        @Override public void run() {
            pollPose();
            mMain.postDelayed(this, POLL_MS);
        }
    };

    @Override protected void onCreate(Bundle st) {
        super.onCreate(st);

        ScrollView sv = new ScrollView(this);
        mLog = new TextView(this);
        mLog.setTextSize(11f);
        mLog.setPadding(24, 24, 24, 24);
        sv.addView(mLog);

        // 阶段②按钮：真调 hvrInit。**默认禁用**，阶段①成功后启用；
        // 由用户显式点击（VD3 原则「提示不代操作」——不在 onCreate 里静默执行）。
        mProbeBtn = new Button(this);
        mProbeBtn.setText("▶ 阶段②：真调 hvrInit(activity) —— 有风险，见 logcat");
        mProbeBtn.setEnabled(false);
        mProbeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                callHvrInit();
            }
        });

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.addView(mProbeBtn);
        root.addView(sv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        log("GlassTheater HV — 华为库移植验证（P1：库加载 + JNI 桥）");
        log("包名: " + getPackageName());
        log("");

        String libDir;
        try {
            libDir = getApplicationInfo().nativeLibraryDir;
        } catch (Throwable t) {
            libDir = null;
        }
        log("nativeLibraryDir = " + libDir);
        log("");

        // ---- 步骤 1：加载 4 库（官方顺序）----
        if (libDir == null) {
            log("✗ 无法获取 nativeLibraryDir，无法加载");
            return;
        }
        log("加载 4 库（libMobileSensor → libWalleAlg → libWalleDev → libvrpose）...");
        boolean ok = VrPoseJni.load(libDir);
        log(ok ? "✓ 4 库全部加载成功" : "✗ 库加载失败（见 logcat）");
        if (!ok) return;

        // ---- 步骤 2：启动位姿链 ----
        log("");
        log("启动位姿链 helmetPoseStart() / phonePoseStart() ...");
        try {
            VrPoseJni.helmetPoseStart();
            log("✓ helmetPoseStart() 返回");
        } catch (Throwable t) {
            log("✗ helmetPoseStart 抛异常: " + t);
        }
        try {
            VrPoseJni.phonePoseStart();
            log("✓ phonePoseStart() 返回");
        } catch (Throwable t) {
            log("✗ phonePoseStart 抛异常: " + t);
        }

        // ---- 步骤 4：渲染链（P4 前置验证）----
        log("");
        log("--- P4 前置：libHvrApi 代理链 ---");
        probeHvrApi(libDir);

        // ---- 步骤 5：hvrInit 契约实测 · 阶段①（只解析符号，安全）----
        log("");
        log("--- hvrInit 契约实测 · 阶段①（dlopen + dlsym，不调用）---");
        try {
            int mask = Probe.nativeResolve();
            if (mask >= 0) {
                log(Probe.describeMask(mask));
                mProbeBtn.setEnabled(true);
                log("✓ 阶段① 通过 → 可点上方按钮执行阶段②（真调 hvrInit）");
            } else {
                log("✗ 阶段① 失败: " + Probe.describeError(mask) + " (code=" + mask + ")");
            }
        } catch (Throwable t) {
            log("✗ 阶段① 抛异常: " + t);
        }

        // 可选：显式传入 autoprobe=true 时自动执行阶段②（供无法点击 UI 的实测场景，
        // 如多屏/投屏导致输入与截图落到非目标屏）。默认**绝不**自动执行。
        try {
            if (getIntent() != null && getIntent().getBooleanExtra("autoprobe", false)) {
                log("");
                log("⚠ 检测到 autoprobe=true —— 3 秒后自动执行完整链路（显式请求）");
                mMain.postDelayed(new Runnable() {
                    @Override public void run() {
                        attachGlassPresentation();
                    }
                }, 3000L);
            }
        } catch (Throwable ignored) { }

        // ---- 步骤 3：轮询取位姿 ----
        log("");
        log("开始轮询位姿（每 " + POLL_MS + "ms）...");
        mMain.postDelayed(mPoll, POLL_MS);
    }

    /**
     * 探测 `libHvrApi` 代理链（P4 前置）。
     *
     * 机制（EXP-HVPORT-2 取证修正）：
     *   `JNI_OnLoad` **只打日志**（220B，无 dlopen、无 GetStaticMethodID）。
     *   `com.huawei.hvr.LibUpdateClient.getVrSdkLibPath(Context)` 的查找与
     *   `libvrsdk` 的 dlopen 发生在**首次调用某个 `hvr*` wrapper 时**（懒加载）。
     *
     * 本步骤只验证「库能否加载 + 宿主契约能否被找到」。
     *
     * ⚠️ 关于 `hvrInit`：其契约**已于 2026-10-14 解开**（`EXP-HVPORT-2`）：
     *   签名 `int hvrInit(jobject activity)`（单参数 = Activity 的 raw jobject，
     *   产品路径实证为 `UnityPlayer.currentActivity.GetRawObject()`）；
     *   且**不依赖华为服务进程**（渲染在调用者进程，见该报告 §4）。
     *   本方法**仍不调用**它 —— 因为调用需要 (a) 真 Activity 的 jobject、
     *   (b) GL 线程上的 EGL 上下文，且需 JNI 胶水（当前构建链无原生编译）。
     *   实测前请先解决胶水（见该报告 §6）。
     */
    private void probeHvrApi(String libDir) {
        // 先确保 libvrsdk 可被 dlopen（手动 System.load 一次，路径进 linker 命名空间）
        try {
            System.load(libDir.endsWith("/") ? libDir + "libvrsdk.so"
                                              : libDir + "/libvrsdk.so");
            log("✓ libvrsdk.so 加载成功");
        } catch (Throwable t) {
            log("✗ libvrsdk.so 加载失败: " + t);
        }
        try {
            System.load(libDir.endsWith("/") ? libDir + "libipcclient.so"
                                              : libDir + "/libipcclient.so");
            log("✓ libipcclient.so 加载成功");
        } catch (Throwable t) {
            log("✗ libipcclient.so 加载失败: " + t);
        }
        // 再加载代理层（它会在 JNI_OnLoad 里找 LibUpdateClient）
        try {
            System.load(libDir.endsWith("/") ? libDir + "libHvrApi.so"
                                              : libDir + "/libHvrApi.so");
            log("✓ libHvrApi.so 加载成功（代理层）");
        } catch (Throwable t) {
            log("✗ libHvrApi.so 加载失败: " + t);
        }
        // 华为自带的标准 OpenXR loader（导出完整 xr* API）—— 走标准路径就得用它
        try {
            System.load(libDir.endsWith("/") ? libDir + "libxr_loader.so"
                                              : libDir + "/libxr_loader.so");
            log("✓ libxr_loader.so 加载成功（华为 OpenXR loader）");
        } catch (Throwable t) {
            log("✗ libxr_loader.so 加载失败: " + t);
        }

        // 补齐运行时可能 dlopen 的库（缺失会让渲染资源分配失败）
        String[] EXTRA_LIBS = { "libc++_shared.so", "libyuv.so", "libHVRSDKServerApp.so" };
        for (int i = 0; i < EXTRA_LIBS.length; i++) {
            try {
                System.load(libDir.endsWith("/") ? libDir + EXTRA_LIBS[i]
                                                  : libDir + "/" + EXTRA_LIBS[i]);
                log("✓ " + EXTRA_LIBS[i]);
            } catch (Throwable t) {
                log("✗ " + EXTRA_LIBS[i] + ": " + t);
            }
        }
        // 主动验证宿主契约方法可被调用（不依赖 native）
        try {
            String p = com.huawei.hvr.LibUpdateClient.getVrSdkLibPath(this);
            log("✓ LibUpdateClient.getVrSdkLibPath() = " + p);
        } catch (Throwable t) {
            log("✗ getVrSdkLibPath 失败: " + t);
        }
    }

    /**
     * 阶段②：真调 `hvrInit(activity)`（由按钮触发）。
     *
     * 放工作线程（避免阻塞 UI）；JNI 在 native 方法入口会为该线程建立
     * `activity` 的 local ref，库内部若需跨线程持有会自行转 GlobalRef。
     *
     * ⚠️ 本调用可能使进程崩溃（`HvrFramework::Init` 会访问设备节点/服务，
     *    在非华为机上行为未知）—— 这是**故意**让用户显式触发的原因。
     */
    private void callHvrInit() {
        mProbeBtn.setEnabled(false);
        log("");
        log("--- hvrInit 契约实测 · 阶段②（真调用，可能崩）---");
        new Thread(new Runnable() {
            @Override public void run() {
                final int r;
                try {
                    r = Probe.nativeCallHvrInit(MainActivity.this);
                } catch (final Throwable t) {
                    mMain.post(new Runnable() {
                        @Override public void run() {
                            log("✗ 阶段② 抛异常: " + t);
                            mProbeBtn.setEnabled(true);
                        }
                    });
                    return;
                }
                mMain.post(new Runnable() {
                    @Override public void run() {
                        if (r >= 0) {
                            log("✓ hvrInit 返回 " + r + "（0 = 成功）");
                            log("  → P4 通路确认：下一步可做 hvrRenderStart + 交换链 → CV10");
                        } else {
                            log("✗ 胶水错误: " + Probe.describeError(r) + " (code=" + r + ")");
                        }
                        mProbeBtn.setEnabled(true);
                    }
                });
            }
        }, "hvprobe-call").start();
    }

    /** 写 OpenXR runtime manifest（华为 loader 靠它发现 libvrsdk） */
    private void writeRuntimeManifest() {
        try {
            String libDir = getApplicationInfo().nativeLibraryDir;
            String json = "{\"file_format_version\":\"1.0.0\",\"runtime\":{\"library_path\":\"" + libDir + "/libvrsdk.so\",\"name\":\"HuaweiXR\"}}";
            java.io.File f = new java.io.File(getFilesDir(), "android_runtime_manifest.json");
            java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
            fo.write(json.getBytes("UTF-8"));
            fo.close();
            log("✓ manifest: " + f.getAbsolutePath());
        } catch (Throwable e) { log("✗ manifest: " + e); }
    }

    /**
     * 找眼镜 display —— 精简自主线 `GlassDisplay.find()`（同一套识别规则，已被主线实测验证）：
     * 非默认屏 && 名字含 HUAWEI / AV03 / CV10（大小写不敏感）。
     */
    private Display findGlassDisplay() {
        try {
            DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            if (dm == null) return null;
            for (Display d : dm.getDisplays()) {
                if (d.getDisplayId() == Display.DEFAULT_DISPLAY) continue;
                String nm = d.getName();
                if (nm == null) continue;
                String u = nm.toUpperCase();
                if (u.contains("HUAWEI") || u.contains("AV03") || u.contains("CV10")) {
                    return d;
                }
            }
        } catch (Throwable t) {
            log("✗ findGlassDisplay: " + t);
        }
        return null;
    }

    /**
     * 在眼镜上建 `Presentation` + `SurfaceView`，Surface 就绪后交给 native 走完整链路。
     *
     * 为什么 Surface 必须由 app 提供：`GetVirtualDisplaySurface` 实测 `rc=1 / win=NULL`
     * —— 华为库只「取」不「造」，因为只有 app 才有权限在外部 display 上建 Surface
     * （Android 权限模型）。做法与主线 `GlassPresentation`（Presentation→CV10 已实测可用）一致。
     */
    private void attachGlassPresentation() {
        Display glass = findGlassDisplay();
        if (glass == null) {
            log("✗ 未找到眼镜 display（名字含 HUAWEI/AV03/CV10）");
            return;
        }
        writeRuntimeManifest();
        log("✓ 眼镜 display: id=" + glass.getDisplayId() + " name=" + glass.getName()
                + " " + glass.getWidth() + "x" + glass.getHeight());
        try {
            final Presentation pres = new Presentation(this, glass);
            SurfaceView sv = new SurfaceView(pres.getContext());
            sv.getHolder().addCallback(new SurfaceHolder.Callback() {
                @Override public void surfaceCreated(final SurfaceHolder h) {
                    final Surface s = h.getSurface();
                    log("✓ 眼镜 Surface 就绪: " + s);
                    new Thread(new Runnable() {
                        @Override public void run() {
                            final int rc;
                            try {
                                rc = Probe.nativeFullChain(MainActivity.this, s);
                            } catch (final Throwable t) {
                                mMain.post(new Runnable() {
                                    @Override public void run() {
                                        log("✗ nativeFullChain 异常: " + t);
                                    }
                                });
                                return;
                            }
                            mMain.post(new Runnable() {
                                @Override public void run() {
                                    log(rc == 0 ? "✓ 完整链路返回 0（全部步骤已执行）"
                                                : ("✗ 完整链路在中途返回 " + rc));
                                }
                            });
                        }
                    }, "hvprobe-fullchain").start();
                }
                @Override public void surfaceChanged(SurfaceHolder h, int fmt, int w, int hh) {
                    log("  surfaceChanged " + w + "x" + hh + " fmt=" + fmt);
                }
                @Override public void surfaceDestroyed(SurfaceHolder h) {
                    log("  surfaceDestroyed");
                }
            });
            pres.setContentView(sv);
            pres.show();
            log("✓ Presentation 已 show()（眼镜屏）");
        } catch (Throwable t) {
            log("✗ Presentation 失败: " + t);
        }
    }

    /**
     * 结构体布局探测链（保留：不需要眼镜 Surface 的静态探测）。
     *
     * `hvrInit` → `hvrGetHelmetInfo(&buf)` / `hvrSwapChainGetDefaultParams(&buf)`，
     * buf 以 hex 打到 logcat（tag=`hvprobe`）由开发者核查 ——
     * 目的是从「哪些偏移被写入 + 值是否像分辨率/FOV/版本」反推结构体布局
     * （已知这些 API 几乎全是单指针参数，见 `EXP-HVPORT-2` 的 arity 分析）。
     *
     * 屏幕只显示返回码（不解释语义，避免未证结论进事实源）。
     */
    private void runStructProbes() {
        new Thread(new Runnable() {
            @Override public void run() {
                final int a;
                final int b;
                try {
                    a = Probe.nativeProbeHelmet(MainActivity.this);
                    b = Probe.nativeProbeSwapchain(MainActivity.this);
                } catch (final Throwable t) {
                    mMain.post(new Runnable() {
                        @Override public void run() { log("✗ 结构体探测抛异常: " + t); }
                    });
                    return;
                }
                mMain.post(new Runnable() {
                    @Override public void run() {
                        log("✓ hvrGetHelmetInfo 返回 " + a + "（hex dump 见 logcat: adb logcat -s hvprobe）");
                        log("✓ hvrSwapChainGetDefaultParams 返回 " + b + "（同上）");
                    }
                });
            }
        }, "hvprobe-struct").start();
    }

    /** 取一次位姿并记录（**只读，不解释语义**——元素含义待 P2 结构体逆向确认）。 */
    private void pollPose() {
        mPoseCount++;
        float[] hp;
        try {
            hp = VrPoseJni.getHelmetPose();
        } catch (Throwable t) {
            log("✗ getHelmetPose 抛异常: " + t);
            return;
        }
        if (hp == null) {
            if (mPoseCount % 20 == 1) log("#" + mPoseCount + " getHelmetPose() = null");
        } else if (mPoseCount % 20 == 1 || hp.length > 0) {
            // 首几次全打，之后每 20 次打一次，避免刷屏
            log("#" + mPoseCount + " getHelmetPose() len=" + hp.length
                    + "  [" + fmt(hp) + "]");
        }

        // 手机位姿链**已活**（libMobileSensor 直读手机传感器，实证：
        //   MobileSensor: MinDelay, acc:2404, gyro:2404  ≈416Hz）
        // 头显位姿链需 /dev/hwvr1（华为内核 HID 节点，本机无）→ 恒单位四元数。
        try {
            float[] pp = VrPoseJni.getPhonePose();
            float yaw = VrPoseJni.getPhoneYaw();
            if (mPoseCount % 20 == 1) {
                log("#" + mPoseCount + " phone: pose=" + (pp == null ? "null" : fmt(pp))
                        + "  yaw=" + String.format("%.4f", yaw)
                        + " rad (" + String.format("%.2f", Math.toDegrees(yaw)) + "°)");
            }
        } catch (Throwable t) {
            log("✗ getPhonePose/getPhoneYaw 抛异常: " + t);
        }
    }

    private static String fmt(float[] a) {
        StringBuilder b = new StringBuilder();
        int n = Math.min(a.length, 8);
        for (int i = 0; i < n; i++) {
            if (i > 0) b.append(", ");
            b.append(String.format("%.4f", a[i]));
        }
        if (a.length > n) b.append(", ...(").append(a.length).append(")");
        return b.toString();
    }

    private void log(String s) {
        Log.i(TAG, s);
        mBuf.append(s).append('\n');
        if (mLog != null) mLog.setText(mBuf.toString());
    }

    @Override protected void onDestroy() {
        mMain.removeCallbacks(mPoll);
        try {
            if (VrPoseJni.isLoaded()) {
                VrPoseJni.helmetPoseStop();
                VrPoseJni.phonePoseStop();
            }
        } catch (Throwable ignored) { }
        super.onDestroy();
    }
}
