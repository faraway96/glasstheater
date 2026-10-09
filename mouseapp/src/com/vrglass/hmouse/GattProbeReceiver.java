package com.vrglass.hmouse;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * APP-MOUSE1: GATT 探针广播入口(exported;白名单动作+数值钳位, 与 CmdMouseReceiver 同纪律)。
 * 动机(用户指令 2026-10-10): 逐通道验证手柄 GATT 特征作用——未知特征 efe23fde/fdf、
 * 标准 BAS 2a19/HID 1812 族、ffb4 只读快照。
 * 安全轨: 白名单特征表+数值索引寻址(0..6);写仅限 PROBE_WRITABLE 且 ≤8 字节;
 * 233827e4 命令通道与 OTA 不在表内。全部 I/O 落 logcat HMouseGATT。
 * 用法:
 *   adb shell am broadcast -a com.vrglass.hmouse.HMPROBE_DUMP  -n com.vrglass.hmouse/.GattProbeReceiver
 *   adb shell am broadcast -a com.vrglass.hmouse.HMPROBE_READ  --ei idx 0 -n com.vrglass.hmouse/.GattProbeReceiver
 *   adb shell am broadcast -a com.vrglass.hmouse.HMPROBE_SUB   --ei idx 4 --ei on 1 -n com.vrglass.hmouse/.GattProbeReceiver
 *   adb shell am broadcast -a com.vrglass.hmouse.HMPROBE_WRITE --ei idx 3 --ei len 1 --ei b0 1 -n com.vrglass.hmouse/.GattProbeReceiver
 */
public class GattProbeReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        String a = i != null ? i.getAction() : null;
        VrController v = VrController.inst();
        if (v == null) {
            Log.i("HMouseGATT", "PROBE 丢弃: 手柄单例未初始化(本次开机未连接过)");
            return;
        }
        if ("com.vrglass.hmouse.HMPROBE_DUMP".equals(a)) {
            v.probeDump();
        } else if ("com.vrglass.hmouse.HMPROBE_READ".equals(a)) {
            v.probeRead(clamp(i.getIntExtra("idx", 0), 0, 8));
        } else if ("com.vrglass.hmouse.HMPROBE_SUB".equals(a)) {
            v.probeSub(clamp(i.getIntExtra("idx", 0), 0, 8), i.getIntExtra("on", 1) != 0);
        } else if ("com.vrglass.hmouse.HMPROBE_BOND".equals(a)) {
            v.probeBond();
        } else if ("com.vrglass.hmouse.HMPROBE_WRITE".equals(a)) {
            int len = clamp(i.getIntExtra("len", 1), 1, 8);
            int[] b = new int[8];
            for (int k = 0; k < 8; k++) b[k] = clamp(i.getIntExtra("b" + k, 0), 0, 255);
            v.probeWrite(clamp(i.getIntExtra("idx", 0), 0, 8), len, b);
        }
        /* 白名单外动作静默忽略 */
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
