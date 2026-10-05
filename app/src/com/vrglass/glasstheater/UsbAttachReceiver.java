package com.vrglass.glasstheater;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.util.Log;

/** 眼镜插入 → 自动拉起接管服务(manifest 级, 无需 App 曾被打开) */
public class UsbAttachReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        Log.i("GlassService", "USB 事件: " + action);
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
            UsbDevice d = (UsbDevice) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (d != null && d.getVendorId() == 0x12d1) {
                Log.i("GlassService", "眼镜插入 vid=" + Integer.toHexString(d.getVendorId())
                        + " pid=" + Integer.toHexString(d.getProductId()) + " → 启动服务");
                GlassService.start(context);
            }
        }
    }
}
