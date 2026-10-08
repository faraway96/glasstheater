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
            // DEV-VD 实测定稿(2026-10-09, vdtool 扫描 + dumpsys FLAG_TRUSTED 证实):
            // 0x1481 = PUBLIC(1<<0) | TRUSTED(1<<7) | SHOULD_SHOW_SYSTEM_DECORATIONS(1<<10) | 1<<12。
            // 原 V2.5 组合在本 ROM 全部被拒,实测结论:
            //  · 1<<18 并非 TRUSTED(校验报「Public display must not be marked as
            //    SHOW_WHEN_LOCKED_INSECURE」);1<<7 才是 TRUSTED(dumpsys 证实)。
            //  · 1<<5(OWN_CONTENT_ONLY)/1<<6(CAN_SHOW_WITH_INSECURE_KEYGUARD) 与 PUBLIC
            //    组合触发同一校验拒绝 → 去除(PUBLIC 屏缺省即 own-content 行为)。
            int flags = android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | (1 << 7)   // TRUSTED(实测 dumpsys DisplayDeviceInfo FLAG_TRUSTED)
                    | (1 << 10)  // SHOULD_SHOW_SYSTEM_DECORATIONS
                    | (1 << 12);
            mDesk = dm.createVirtualDisplay("GlassDesk", w, h, dpi, s, flags);
            android.util.Log.i("ShellService", "trusted VD created: "
                    + (mDesk == null ? "null" : mDesk.getDisplay().getDisplayId()));
            return mDesk == null ? -1 : mDesk.getDisplay().getDisplayId();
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
