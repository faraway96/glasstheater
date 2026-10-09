package com.vrglass.glasstheater;

import android.content.Context;

/**
 * 运行在 Shizuku server 进程(shell 身份)的命令执行器。
 * Shizuku server 以 Context 为唯一参构造本类,实例即 Binder(继承 Stub)。
 */
public class ShellService extends IShellService.Stub {
    private static final String TAG = "ShellService";
    static { android.util.Log.i(TAG, "static init 类已加载"); }

    @SuppressWarnings("unused")
    private Context mContext;

    /** 官方示例同时提供无参构造(API v13 前路径) */
    public ShellService() {
        android.util.Log.i(TAG, "ctor(无参)");
    }

    public ShellService(Context context) {
        android.util.Log.i(TAG, "ctor 被调用,实例化成功");
        mContext = context.getApplicationContext();
    }

    private android.hardware.display.VirtualDisplay mDesk;

    /** shell/root uid 持有 ADD_TRUSTED_DISPLAY:可建受信任屏,Activity 才允许落 */
    @Override public int createTrustedDisplay(android.view.Surface s, int w, int h, int dpi) {
        if (mDesk != null) { try { mDesk.release(); } catch (Exception ignored) { } mDesk = null; }
        try {
            // DisplayManager 校验「包名必须匹配调用方 uid」:
            // root 用 android 包,shell 用 com.android.shell(scrcpy 同款)
            String ownerPkg;
            try {
                ownerPkg = (android.system.Os.getuid() == 0) ? "android" : "com.android.shell";
            } catch (Throwable ignored) {
                ownerPkg = "com.android.shell";
            }
            android.content.Context octx;
            try {
                octx = mContext.createPackageContext(ownerPkg,
                        android.content.Context.CONTEXT_IGNORE_SECURITY);
            } catch (Throwable ignored) {
                octx = mContext;
            }
            android.hardware.display.DisplayManager dm =
                    (android.hardware.display.DisplayManager) octx.getSystemService(
                            android.content.Context.DISPLAY_SERVICE);
            // DEV-VD2 实测定稿(2026-10-09 返工, vdtool 扫描 + dumpsys 证实):
            // 铁律: 虚拟屏绝不允许自动镜像主屏 → OWN_CONTENT_ONLY 必须在场;无内容宁可黑屏。
            // 本 ROM 校验: PUBLIC(1<<0) 与 OWN_CONTENT_ONLY(1<<5)/CAN_SHOW_WITH_INSECURE_KEYGUARD(1<<6)
            // 组合会被拒("Public display must not be marked as SHOW_WHEN_LOCKED_INSECURE");
            // 1<<18 在此 ROM 亦非 TRUSTED。TRUSTED=1<<7(dumpsys DisplayDeviceInfo FLAG_TRUSTED 证实)。
            // 探测链(逐个尝试,返回首个成功):
            //  ① 0x14E0 = PRIVATE | OWN_CONTENT_ONLY(1<<5) | TRUSTED(1<<7) | SSSD(1<<10) | 1<<12
            //     —— 不镜像(dumpsys 证实 FLAG_OWN_CONTENT_ONLY 在场);private+trusted 可承载 Activity,
            //     且第三方应用"不可见此屏内容"(内容保护,防手机侧误投)。
            //  ② 0x1481 = PUBLIC | TRUSTED | SSSD | 1<<12 —— DEV-VD 首轮实测可承载;但空内容会被
            //     系统自动镜像主屏(用户实测复现的镜像问题),仅作 ① 被拒时的兜底,且合成层保证
            //     从建屏首拍起持续供帧(占位卡),把镜像窗口压到最小。
            int[] candidates = new int[]{
                    (1 << 5) | (1 << 7) | (1 << 10) | (1 << 12),        // ① 0x14E0 不镜像
                    android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                            | (1 << 7) | (1 << 10) | (1 << 12),         // ② 0x1481 兜底
            };
            for (int i = 0; i < candidates.length; i++) {
                int flags = candidates[i];
                try {
                    mDesk = dm.createVirtualDisplay("GlassDesk", w, h, dpi, s, flags);
                } catch (Throwable t) {
                    android.util.Log.w("ShellService", "flags=0x"
                            + Integer.toHexString(flags) + " 被拒: " + t);
                }
                if (mDesk != null) {
                    android.util.Log.i("ShellService", "trusted VD created: "
                            + mDesk.getDisplay().getDisplayId() + " flags=0x"
                            + Integer.toHexString(flags) + (i == 0 ? "(不镜像)" : "(兜底,可镜像)"));
                    return mDesk.getDisplay().getDisplayId();
                }
            }
            android.util.Log.w("ShellService", "createTrustedDisplay: 全部 flags 候选被拒");
            return -1;
        } catch (Throwable t) {
            android.util.Log.w("ShellService", "createTrustedDisplay fail", t);
            return -1;
        }
    }

    /** MANAGE_USB(shell) -> IUsbManager.grantDevicePermission; throws back on fail */
    @Override public void grantGlassUsb(android.hardware.usb.UsbDevice dev, int uid) {
        try {
            if (dev == null) throw new IllegalArgumentException("dev null");
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Object usb = sm.getMethod("getService", String.class).invoke(null, "usb");
            if (usb == null) throw new IllegalStateException("usb service null");
            Class<?> iusb = Class.forName("android.hardware.usb.IUsbManager");
            java.lang.reflect.Method gm = iusb.getMethod("grantDevicePermission",
                    android.hardware.usb.UsbDevice.class, int.class);
            gm.invoke(usb, dev, uid);
            android.util.Log.i("ShellService",
                    "grantGlassUsb uid=" + uid + " dev=" + dev.getDeviceName());
        } catch (Throwable t) {
            android.util.Log.w("ShellService", "grantGlassUsb fail: " + t);
            throw new RuntimeException(t);
        }
    }

    @Override public void destroyDisplay() {
        if (mDesk != null) { try { mDesk.release(); } catch (Exception ignored) { } mDesk = null; }
    }

    @Override public int getVersion() { return 1; }

    @Override public void destroy() { exit(); }

    /** 官方保留的 exit 方法 */
    @Override public void exit() {
        android.util.Log.i(TAG, "destroy/exit");
        System.exit(0);
    }

    @Override public String exec(String cmd) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", cmd});
            byte[] out = readAll(p.getInputStream());
            readAll(p.getErrorStream());
            p.waitFor();
            p.destroy();
            return out.length == 0 ? null : new String(out, "UTF-8");
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    private static byte[] readAll(java.io.InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return bo.toByteArray();
    }
}
