package com.vrglass.glasstheater;

import android.app.PendingIntent;
import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;

/**
 * 眼镜 USB(IMU 12d1:107E)授权单一入口(ARCH-1④, VER-02 §2.7/B3 收敛):
 * 找设备 → 已授权 → Shizuku 静默(PermShellHolder 通道) → 系统弹窗兜底,四步只此一处
 * (反射 IUsbManager.grantDevicePermission 仍唯一封装在 ShellService.grantGlassUsb)。
 *
 * 宿主差异经参数与 Host 回调注入,行为逐点对齐原实现:
 *  - 弹窗 PendingIntent(action/接收器/requestCode)由各页自建原样传入;
 *  - toast/refresh 等宿主 UX 留在各页 Host 回调内;
 *  - GlassService 的「本插拔会话只弹一次」冷却留在其 Host 内(实例标志作用域不变)。
 * B3 定案差异(唯一有意行为变化, 报告§4): GlassPlayActivity 原只走系统弹窗,统一后
 * 同样先试 Shizuku 静默——Shizuku 就绪时巨幕页不再多弹一次窗(VER-02 §2.1 L2 原始诉求)。
 * 禁 lambda 无三方库。
 */
public final class GlassUsbGranter {
    /** ensure 结果码 */
    public static final int NO_DEVICE = 0;          // 眼镜 IMU 未插入
    public static final int ALREADY_GRANTED = 1;    // 已授权
    public static final int SILENT_GRANTED = 2;     // Shizuku 静默授权成功
    public static final int DIALOG_SENT = 3;        // 系统弹窗已发起(等宿主接收器回调)
    public static final int DIALOG_REFUSED = 4;     // 宿主拒绝本次弹窗(如冷却期)
    public static final int DIALOG_FAILED = 5;      // 弹窗发起异常

    /** 宿主回调(全部主线程调用;实现方可空实现不需要的分支) */
    public interface Host {
        /** Shizuku 静默授权成功(宿主可提示/刷新 UI) */
        void onSilentGranted();
        /** 需系统弹窗;宿主自行 requestPermission 后返回 true;返回 false=拒绝本次发送 */
        boolean onDialogNeeded(UsbManager um, UsbDevice d, PendingIntent pi);
        /** onDialogNeeded 抛出时回调(宿主已可自行 catch,此口仅兜底) */
        void onDialogSendFailed(Throwable t);
    }

    private GlassUsbGranter() { }

    /** 眼镜 IMU USB 设备(12d1:107E);无则 null(与 ImuReader.findDevice 同一规则) */
    public static UsbDevice findGlassImu(UsbManager um) {
        return ImuReader.findDevice(um);
    }

    /** 眼镜 IMU 是否已授权(未插入=false) */
    public static boolean isGranted(Context c) {
        try {
            UsbManager um = (UsbManager) c.getSystemService(Context.USB_SERVICE);
            UsbDevice d = ImuReader.findDevice(um);
            return d != null && um.hasPermission(d);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 单一入口。dialogPi=宿主自建弹窗回调(action/接收器各页不同);host 可为 null
     *  (静默路径照走,弹窗环节跳过返回 DIALOG_REFUSED)。 */
    public static int ensure(Context c, PendingIntent dialogPi, Host host) {
        UsbManager um = (UsbManager) c.getSystemService(Context.USB_SERVICE);
        UsbDevice d = ImuReader.findDevice(um);
        if (d == null) return NO_DEVICE;
        if (um.hasPermission(d)) return ALREADY_GRANTED;
        try {   // Shizuku 静默授权优先(shell uid 持 MANAGE_USB, 2026-10-08 实测)
            IShellService sh = PermShellHolder.user();
            if (sh == null) PermShellHolder.bindUserService(c, null);
            sh = PermShellHolder.user();
            if (sh != null) {
                sh.grantGlassUsb(d, android.os.Process.myUid());
                if (um.hasPermission(d)) {
                    android.util.Log.i("GlassUsbGranter", "IMU 权限: Shizuku 静默授权");
                    if (host != null) host.onSilentGranted();
                    return SILENT_GRANTED;
                }
            }
        } catch (Throwable t) {
            android.util.Log.w("GlassUsbGranter", "IMU 静默授权失败, 走弹窗: " + t);
        }
        if (host == null) return DIALOG_REFUSED;
        try {
            if (host.onDialogNeeded(um, d, dialogPi)) return DIALOG_SENT;
            return DIALOG_REFUSED;
        } catch (Throwable t) {
            android.util.Log.w("GlassUsbGranter", "IMU 权限请求失败 " + t);
            if (host != null) host.onDialogSendFailed(t);
            return DIALOG_FAILED;
        }
    }
}
