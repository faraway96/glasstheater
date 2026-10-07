package com.vrglass.glasstheater;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;

/**
 * Shizuku 命令通道:newProcess 直连(ShizukuRunner 同款)。
 * 不用 UserService——无记录/spawn/30s 超时,server 自己 exec,天然稳定。
 */
public final class PermShellHolder {
    private static volatile moe.shizuku.server.IShizukuService sSvc;

    /** 取 IShizukuService(server binder),不可用返回 null */
    public static moe.shizuku.server.IShizukuService svc(Context ctx) {
        try {
            if (sSvc != null && sSvc.asBinder().isBinderAlive()) return sSvc;
            if (!pullBinder(ctx)) return null;
            IBinder b = rikka.shizuku.Shizuku.getBinder();
            if (b == null) return null;
            sSvc = moe.shizuku.server.IShizukuService.Stub.asInterface(b);
            return sSvc;
        } catch (Throwable t) {
            return null;
        }
    }

    /** server 进程内执行命令,返回 stdout(null=无输出或不可用) */
    public static String exec(Context ctx, String cmd) {
        try {
            moe.shizuku.server.IShizukuService svc = svc(ctx);
            if (svc == null) return null;
            moe.shizuku.server.IRemoteProcess p = svc.newProcess(
                    new String[]{"/system/bin/sh", "-c", cmd + "\n2>&1"}, null, null);
            java.io.InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(
                    p.getInputStream());
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            try { p.getErrorStream().close(); } catch (Exception ignored) { }
            p.waitFor();
            try { p.destroy(); } catch (Exception ignored) { }
            String out = bo.toString("UTF-8").trim();
            return out.isEmpty() ? null : out;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 拉取 binder(server 重启/冷启动后需要补拉) */
    public static boolean pullBinder(Context ctx) {
        try {
            if (rikka.shizuku.Shizuku.pingBinder()) return true;
            Bundle b = ctx.getContentResolver().call(
                    Uri.parse("content://moe.shizuku.privileged.api.shizuku"),
                    "getBinder", null, null);
            if (b != null) {
                Parcelable p = b.getParcelable(
                        "moe.shizuku.privileged.api.intent.extra.BINDER");
                if (p instanceof moe.shizuku.api.BinderContainer) {
                    IBinder binder = ((moe.shizuku.api.BinderContainer) p).binder;
                    if (binder != null) {
                        rikka.shizuku.Shizuku.onBinderReceived(binder, ctx.getPackageName());
                    }
                }
            }
        } catch (Throwable ignored) { }
        try {
            return rikka.shizuku.Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 通道可用(server 在 + 已授权) */
    public static boolean ready(Context ctx) {
        try {
            return rikka.shizuku.Shizuku.pingBinder()
                    && rikka.shizuku.Shizuku.checkSelfPermission()
                            == android.content.pm.PackageManager.PERMISSION_GRANTED
                    && svc(ctx) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    // ---- UserService(仅受信虚拟屏需要)——官方示例模式 ----
    private static rikka.shizuku.Shizuku.UserServiceArgs sUArgs;
    private static ServiceConnection sUConn;
    private static IShellService sUser;
    private static boolean sUBinding;
    private static long sUBindStart;
    private static Runnable sUOnReady;

    /** 官方模式:单例连接 + 单例 args;挂 15s 自动撤销旧记录重绑 */
    public static boolean bindUserService(Context ctx, Runnable onReady) {
        sUOnReady = onReady;
        if (sUser != null) { fireU(); return true; }
        try {
            if (!pullBinder(ctx)) return false;
            if (rikka.shizuku.Shizuku.checkSelfPermission()
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) return false;
            if (sUArgs == null) {
                // 官方示例参数形态;version 绑 APK 安装时间——
                // 重装后 version 变化,server 自动销毁旧服务换新代码
                int v = 1;
                try {
                    android.content.pm.PackageInfo pi = ctx.getPackageManager()
                            .getPackageInfo(ctx.getPackageName(), 0);
                    v = (int) (pi.lastUpdateTime / 60000);
                } catch (Throwable ignored) { }
                sUArgs = new rikka.shizuku.Shizuku.UserServiceArgs(
                        new ComponentName(ctx, ShellService.class))
                        .processNameSuffix("user_service")
                        .version(v).debuggable(false);
                android.util.Log.w("PermShellHolder", "userService version=" + v);
            }
            if (sUConn == null) {
                sUConn = new ServiceConnection() {
                    @Override public void onServiceConnected(ComponentName n, IBinder b) {
                        sUser = IShellService.Stub.asInterface(b);
                        sUBinding = false;
                        fireU();
                    }
                    @Override public void onServiceDisconnected(ComponentName n) {
                        sUser = null; sUBinding = false;
                    }
                    @Override public void onBindingDied(ComponentName n) {
                        sUser = null; sUBinding = false;
                    }
                };
            }
            if (sUBinding && System.currentTimeMillis() - sUBindStart > 15000) {
                unbindStaleUserService();   // 挂 15s+:撤销旧记录再绑
            }
            if (sUBinding) return true;
            sUBinding = true;
            sUBindStart = System.currentTimeMillis();
            rikka.shizuku.Shizuku.bindUserService(sUArgs, sUConn);
            return true;
        } catch (Throwable t) {
            sUBinding = false;
            return false;
        }
    }

    /** 撤销 server 侧旧记录(会触发 destroy/exit 杀掉旧进程) */
    public static void unbindStaleUserService() {
        try {
            sUser = null;
            sUBinding = false;
            if (sUArgs != null && sUConn != null) {
                rikka.shizuku.Shizuku.unbindUserService(sUArgs, sUConn, true);
            }
        } catch (Throwable ignored) { }
    }

    public static IShellService user() { return sUser; }

    private static void fireU() {
        Runnable r = sUOnReady;
        sUOnReady = null;
        if (r != null) r.run();
    }

    private PermShellHolder() { }
}
