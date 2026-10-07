package com.vrglass.vdtool;

import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;

/**
 * root 命令行虚拟屏工具(独立于任何 App):
 *   CLASSPATH=/data/local/tmp/vdtool.jar app_process /system/bin \
 *     com.vrglass.vdtool.VdTool create <w> <h>
 * 创建受信任 VD 并驻留打印帧计数;system context(uid 0,包名 android)。
 */
public class VdTool {
    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "create";
        if (cmd.equals("start")) {
            // scrcpy 同款:与建屏者同 uid/包名 + setLaunchDisplayId 启动
            int displayId = Integer.parseInt(args[1]);
            String pkg = args[2];
            String ctxPkg = args.length > 3 ? args[3] : null;
            Looper.prepareMainLooper();
            Context ctx = systemContext();
            if (android.system.Os.getuid() != 0 || ctxPkg != null) {
                String p = ctxPkg != null ? ctxPkg : "com.android.shell";
                ctx = ctx.createPackageContext(p,
                        Context.CONTEXT_IGNORE_SECURITY);
            }
            PackageManager pm = ctx.getPackageManager();
            Intent i = pm.getLaunchIntentForPackage(pkg);
            if (i == null) {
                System.out.println("NO_LAUNCH_INTENT " + pkg);
                return;
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ActivityOptions o = ActivityOptions.makeBasic();
            o.setLaunchDisplayId(displayId);
            ctx.startActivity(i, o.toBundle());
            System.out.println("STARTED displayId=" + displayId + " pkg=" + pkg);
            return;
        }
        int w = args.length > 1 ? Integer.parseInt(args[1]) : 1280;
        int h = args.length > 2 ? Integer.parseInt(args[2]) : 720;

        Looper.prepareMainLooper();
        HandlerThread ht = new HandlerThread("vdtool");
        ht.start();
        Handler handler = new Handler(ht.getLooper());

        final ImageReader reader = ImageReader.newInstance(w, h,
                android.graphics.PixelFormat.RGBA_8888, 3);
        final int[] frames = {0};
        reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            @Override public void onImageAvailable(ImageReader r) {
                try {
                    Image im = r.acquireLatestImage();
                    if (im != null) {
                        im.close();
                        frames[0]++;
                        if (frames[0] == 1 || frames[0] % 60 == 0) {
                            System.out.println("frames=" + frames[0]);
                        }
                    }
                } catch (Exception ignored) { }
            }
        }, handler);

        Context ctx = systemContext();
        String ownerPkg = args.length > 3 ? args[3] : null;
        if (android.system.Os.getuid() != 0 || ownerPkg != null) {
            String p = ownerPkg != null ? ownerPkg : "com.android.shell";
            ctx = ctx.createPackageContext(p, Context.CONTEXT_IGNORE_SECURITY);
        }
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        // scrcpy 同款 flags + 受信任位
        // 1<<6 = VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS:桌面装饰(Desk 容器/freeform)
        // 1<<7 = VIRTUAL_DISPLAY_FLAG_TRUSTED(@hide):受信任屏。需要 INTERNAL_SYSTEM_WINDOW 权限,
        //        uid 0(root)天然满足;非 root 会拒绝建屏,故仅在 root 下追加。
        boolean isRoot = android.system.Os.getuid() == 0;
        int flags;
        if (args.length > 4) {
            flags = (int) Long.parseLong(args[4], 16); // 显式 flags 覆盖(十六进制)
        } else {
            flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    | (1 << 6)
                    | (isRoot ? (1 << 7) : 0);
        }
        VirtualDisplay vd = dm.createVirtualDisplay("GlassDesk", w, h, 240,
                reader.getSurface(), flags);
        int id = vd == null ? -1 : vd.getDisplay().getDisplayId();
        System.out.println("VD_ID=" + id);
        System.out.println("uid=" + android.system.Os.getuid()
                + " pkg=" + ctx.getPackageName()
                + " flags=0x" + Integer.toHexString(flags)
                + " trusted=" + isRoot);
        Looper.loop();
    }

    /** root 专属:systemContext 的包名是 android,与 uid 0 匹配,过 DisplayManager 校验 */
    private static Context systemContext() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getDeclaredMethod("systemMain").invoke(null);
        Context sc = (Context) at.getDeclaredMethod("getSystemContext").invoke(thread);
        System.out.println("ctx=" + sc.getPackageName());
        return sc;
    }
}
